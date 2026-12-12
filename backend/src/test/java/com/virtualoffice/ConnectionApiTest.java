package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.connection.Crypto;
import com.virtualoffice.connection.GithubGateway;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

class ConnectionApiTest extends IntegrationTest {
    static class StubGateway implements GithubGateway {
        volatile boolean unauthorized;
        volatile boolean failLogin;
        volatile boolean failTools;

        public String login(String token) {
            if (failLogin) throw HttpClientErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "boom", null, null, null);
            if (unauthorized) throw HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "no", null, null, null);
            return "octo";
        }

        public List<ToolInfo> tools(String token) {
            if (failTools) throw new IllegalStateException("down");
            return List.of(new ToolInfo("get_file_contents", "read", true), new ToolInfo("create_pull_request_review", "write", false));
        }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary StubGateway stubGateway() { return new StubGateway(); }
    }

    @Autowired StubGateway stub;
    @Autowired Crypto crypto;

    @BeforeEach void resetStub() {
        stub.unauthorized = false;
        stub.failLogin = false;
        stub.failTools = false;
    }

    private org.springframework.http.ResponseEntity<String> create(String token) {
        return post("/api/connections", Map.of("kind", "github", "name", "main", "token", token), login());
    }

    @Test void createStoresEncryptedTokenAndCatalog() {
        stub.unauthorized = false;
        var res = create("ghp_secret1");
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        UUID id = UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
        byte[] cred = db.sql("SELECT credentials FROM connections WHERE id = ?").param(id).query(byte[].class).single();
        assertThat(new String(cred, StandardCharsets.ISO_8859_1)).doesNotContain("ghp_");
        assertThat(crypto.decrypt(cred)).isEqualTo("ghp_secret1");
        assertThat(cred).hasSize(12 + "ghp_secret1".length() + 16);
        assertThat(db.sql("SELECT meta->>'login' FROM connections WHERE id = ?").param(id).query(String.class).single()).isEqualTo("octo");
        assertThat(db.sql("SELECT jsonb_array_length(tool_catalog) FROM connections WHERE id = ?").param(id).query(Integer.class).single()).isEqualTo(2);
        assertThat(db.sql("SELECT tool_catalog->0->>'readOnly' FROM connections WHERE id = ?").param(id).query(String.class).single()).isEqualTo("true");
    }

    @Test void invalidTokenIs400() {
        stub.unauthorized = true;
        var res = create("ghp_bad");
        stub.unauthorized = false;
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isEqualTo("Token GitHub không hợp lệ");
    }

    @Test void listNeverReturnsToken() {
        stub.unauthorized = false;
        create("ghp_hidden123");
        var body = get("/api/connections", login()).getBody();
        assertThat(body).doesNotContain("ghp_hidden123").doesNotContain("credentials");
        assertThat(JsonPath.<Integer>read(body, "$[0].toolCount")).isEqualTo(2);
        assertThat(JsonPath.<String>read(body, "$[0].meta.login")).isEqualTo("octo");
    }

    @Test void deleteInUseIs409() {
        stub.unauthorized = false;
        String token = login();
        UUID id = UUID.fromString(JsonPath.read(create("ghp_inuse").getBody(), "$.id"));
        String original = db.sql("SELECT tools::text FROM agents WHERE slug = 'research'").query(String.class).single();
        db.sql("UPDATE agents SET tools = jsonb_build_array(jsonb_build_object('name', 'github.get_file_contents', 'connection', CAST(? AS text))) WHERE slug = 'research'")
                .param(id.toString()).update();
        try {
            assertThat(http().delete().uri("/api/connections/" + id).headers(h -> h.setBearerAuth(token)).retrieve().toBodilessEntity()
                    .getStatusCode().value()).isEqualTo(409);
        } finally {
            db.sql("UPDATE agents SET tools = CAST(? AS jsonb) WHERE slug = 'research'").param(original).update();
        }
        assertThat(http().delete().uri("/api/connections/" + id).headers(h -> h.setBearerAuth(token)).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(204);
    }

    private UUID foreignConnection() {
        UUID ws2 = db.sql("INSERT INTO workspaces (name) VALUES (?) RETURNING id").param("ws-" + UUID.randomUUID()).query(UUID.class).single();
        return db.sql("INSERT INTO connections (workspace_id, kind, name, credentials) VALUES (?, 'github', 'x', ?) RETURNING id")
                .params(ws2, crypto.encrypt("ghp_other")).query(UUID.class).single();
    }

    @Test void otherWorkspaceDeleteAndRefreshAre404() {
        UUID id = foreignConnection();
        String token = login();
        assertThat(http().delete().uri("/api/connections/" + id).headers(h -> h.setBearerAuth(token)).retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(404);
        assertThat(post("/api/connections/" + id + "/refresh", Map.of(), token).getStatusCode().value()).isEqualTo(404);
        assertThat(db.sql("SELECT count(*) FROM connections WHERE id = ?").param(id).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void refreshReplacesCatalog() {
        UUID id = UUID.fromString(JsonPath.read(create("ghp_refresh").getBody(), "$.id"));
        db.sql("UPDATE connections SET tool_catalog = '[]' WHERE id = ?").param(id).update();
        assertThat(post("/api/connections/" + id + "/refresh", Map.of(), login()).getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT jsonb_array_length(tool_catalog) FROM connections WHERE id = ?").param(id).query(Integer.class).single()).isEqualTo(2);
    }

    @Test void upstreamFailuresAre502WithoutLeakingToken() {
        stub.failLogin = true;
        var login = create("ghp_leak1");
        assertThat(login.getStatusCode().value()).isEqualTo(502);
        assertThat(JsonPath.<String>read(login.getBody(), "$.error")).isEqualTo("Không lấy được thông tin GitHub");
        stub.failLogin = false;
        stub.failTools = true;
        var tools = create("ghp_leak2");
        assertThat(tools.getStatusCode().value()).isEqualTo(502);
        assertThat(JsonPath.<String>read(tools.getBody(), "$.error")).isEqualTo("Không lấy được danh sách tool GitHub");
        assertThat(login.getBody() + tools.getBody()).doesNotContain("ghp_");
    }
}
