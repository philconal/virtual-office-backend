package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.workspace.SeedData;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

class AuthTest extends IntegrationTest {
    @Autowired SeedData seed;

    static Map<String, String> creds(String email, String password) {
        return Map.of("email", email, "password", password);
    }

    @Test void loginReturnsToken() {
        var res = post("/api/auth/login", creds("admin@example.com", "password123"), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(JsonPath.<String>read(res.getBody(), "$.token")).isNotBlank();
        assertThat(Instant.parse(JsonPath.read(res.getBody(), "$.expiresAt")))
                .isAfter(Instant.now().plusSeconds(11 * 3600));
    }

    @Test void loginIsCaseInsensitiveOnEmail() {
        assertThat(post("/api/auth/login", creds("Admin@Example.com", "password123"), null).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test void wrongPasswordIs401() {
        var res = post("/api/auth/login", creds("admin@example.com", "nope-nope"), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isEqualTo("Sai email hoặc mật khẩu");
    }

    @Test void unknownEmailIs401SameMessage() {
        var res = post("/api/auth/login", creds("nobody@example.com", "password123"), null);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isEqualTo("Sai email hoặc mật khẩu");
    }

    @Test void apiNeedsToken() {
        assertThat(get("/api/me", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/me", "garbage").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test void expiredTokenIs401() {
        assertThat(get("/api/me", expiredToken()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test void realErrorStatusesSurviveSecurity() {
        var wrongType = http().post().uri("/internal/executions/claim")
                .header("X-Internal-Token", "test-internal-token-0123456789abcdef0123")
                .contentType(org.springframework.http.MediaType.TEXT_PLAIN).body("x").retrieve().toEntity(String.class);
        assertThat(wrongType.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat((String) JsonPath.read(wrongType.getBody(), "$.error")).isNotBlank();
        var missing = get("/api/nope", login());
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((String) JsonPath.read(missing.getBody(), "$.error")).isNotBlank();
    }

    @Test void meReturnsWorkspace() {
        var res = get("/api/me", login());
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(JsonPath.<String>read(res.getBody(), "$.email")).isEqualTo("admin@example.com");
        assertThat(JsonPath.<String>read(res.getBody(), "$.workspace.name")).isEqualTo("Văn phòng của tôi");
    }

    @Test void seedRanOnceWithTheDefaultAgents() throws Exception {
        seed.run(null);
        assertThat(db.sql("SELECT count(*) FROM users").query(Integer.class).single()).isEqualTo(1);
        assertThat(db.sql("""
                SELECT a.slug FROM agents a JOIN workspace_members m ON m.workspace_id = a.workspace_id
                JOIN users u ON u.id = m.user_id WHERE u.email = 'admin@example.com' ORDER BY a.slug""").query(String.class).list())
                .isEqualTo(List.of("assistant", "coding", "research", "tracker"));
    }

    @Test void internalNeedsToken() {
        assertThat(post("/internal/executions/claim", Map.of("workerId", "w"), null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
