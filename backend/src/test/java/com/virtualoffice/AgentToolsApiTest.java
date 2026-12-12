package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.connection.Crypto;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

class AgentToolsApiTest extends IntegrationTest {
    @Autowired Crypto crypto;

    private static final String CATALOG = """
            [{"name":"get_file_contents","description":"r","readOnly":true},{"name":"create_pull_request_review","description":"w","readOnly":false}]""";

    @BeforeEach @AfterEach void reset() {
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
        db.sql("UPDATE agents SET tools = '[{\"name\":\"read_file\",\"approval\":\"auto\"}]', version = 1 WHERE slug = 'research'").update();
        db.sql("DELETE FROM connections").update();
    }

    private UUID connection(UUID workspace, byte[] credentials) {
        return db.sql("INSERT INTO connections (workspace_id, kind, name, credentials, tool_catalog) VALUES (?, 'github', 'c', ?, CAST(? AS jsonb)) RETURNING id")
                .params(workspace, credentials, CATALOG).query(UUID.class).single();
    }

    private UUID workspace() {
        return db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
    }

    private ResponseEntity<String> put(List<Map<String, Object>> tools) {
        return http().put().uri("/api/agents/research/tools").headers(h -> h.setBearerAuth(login())).body(tools)
                .retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> claim() {
        post("/api/agents/research/tasks", Map.of("text", "go"), login());
        return postInternal("/internal/executions/claim", Map.of("workerId", "w1"));
    }

    @Test void assignsGithubToolsWithDefaults() {
        UUID c = connection(workspace(), crypto.encrypt("ghp_a"));
        var res = put(List.of(Map.of("name", "github.get_file_contents", "connection", c.toString()),
                Map.of("name", "github.create_pull_request_review", "connection", c.toString()),
                Map.of("name", "read_file")));
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(res.getBody(), "$.tools[*].approval")).containsExactly("auto", "ask", "auto");
        assertThat(JsonPath.<Integer>read(res.getBody(), "$.version")).isEqualTo(2);
        assertThat(db.sql("SELECT version FROM agents WHERE slug = 'research'").query(Integer.class).single()).isEqualTo(2);
    }

    @Test void rejectsUnknownOrForeignTool() {
        UUID c = connection(workspace(), crypto.encrypt("ghp_a"));
        UUID ws2 = db.sql("INSERT INTO workspaces (name) VALUES ('ws2') RETURNING id").query(UUID.class).single();
        try {
            UUID foreign = connection(ws2, crypto.encrypt("ghp_b"));
            var nope = put(List.of(Map.of("name", "github.nope", "connection", c.toString())));
            assertThat(nope.getStatusCode().value()).isEqualTo(400);
            assertThat(JsonPath.<String>read(nope.getBody(), "$.error")).contains("github.nope");
            var other = put(List.of(Map.of("name", "github.get_file_contents", "connection", foreign.toString())));
            assertThat(other.getStatusCode().value()).isEqualTo(400);
            assertThat(JsonPath.<String>read(other.getBody(), "$.error")).contains("github.get_file_contents");
            assertThat(put(List.of(Map.of("name", "github.get_file_contents"))).getStatusCode().value()).isEqualTo(400);
            assertThat(put(List.of(Map.of("name", "bogus"))).getStatusCode().value()).isEqualTo(400);
            assertThat(put(List.of(Map.of("name", "read_file", "approval", "maybe"))).getStatusCode().value()).isEqualTo(400);
            assertThat(db.sql("SELECT version FROM agents WHERE slug = 'research'").query(Integer.class).single()).isEqualTo(1);
        } finally {
            db.sql("DELETE FROM connections WHERE workspace_id = ?").param(ws2).update();
            db.sql("DELETE FROM workspaces WHERE id = ?").param(ws2).update();
        }
    }

    @Test void claimIncludesOnlyReferencedTokens() {
        UUID a = connection(workspace(), crypto.encrypt("ghp_a"));
        UUID b = connection(workspace(), crypto.encrypt("ghp_b"));
        assertThat(put(List.of(Map.of("name", "github.get_file_contents", "connection", a.toString()))).getStatusCode().value()).isEqualTo(200);
        var res = claim();
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(res.getBody(), "$.connections").keySet()).containsExactly(a.toString());
        assertThat(JsonPath.<String>read(res.getBody(), "$.connections['" + a + "'].token")).isEqualTo("ghp_a");
        assertThat(JsonPath.<String>read(res.getBody(), "$.connections['" + a + "'].kind")).isEqualTo("github");
        assertThat(JsonPath.<Object>read(res.getBody(), "$.resume")).isNull();
        assertThat(res.getBody()).doesNotContain("ghp_b");
        assertThat(db.sql("SELECT config_snapshot::text FROM agent_executions").query(String.class).single()).doesNotContain("ghp_");
        assertThat(db.sql("SELECT payload::text FROM execution_events").query(String.class).list()).noneMatch(p -> p.contains("ghp_"));
    }

    @Test void claimFailsCleanlyWhenKeyChanged() {
        UUID c = connection(workspace(), new byte[40]);
        assertThat(put(List.of(Map.of("name", "github.get_file_contents", "connection", c.toString()))).getStatusCode().value()).isEqualTo(200);
        assertThat(claim().getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT status FROM tasks").query(String.class).single()).isEqualTo("failed");
        assertThat(db.sql("SELECT error FROM tasks").query(String.class).single()).isEqualTo("cannot decrypt connection");
        assertThat(db.sql("SELECT status FROM agent_executions").query(String.class).single()).isEqualTo("failed");
        assertThat(db.sql("SELECT type FROM execution_events ORDER BY id").query(String.class).list())
                .containsExactly("TASK_FAILED", "AGENT_STATUS_CHANGED");
        assertThat(JsonPath.<List<String>>read(get("/api/agents", login()).getBody(), "$[?(@.id=='research')].status")).containsExactly("idle");
    }
}
