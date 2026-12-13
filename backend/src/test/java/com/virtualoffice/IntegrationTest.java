package com.virtualoffice;

import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "app.jwt-secret=test-jwt-secret-0123456789abcdef0123456789",
        "app.internal-token=test-internal-token-0123456789abcdef0123",
        "app.admin-email=admin@example.com",
        "app.admin-password=password123",
        "app.master-key=MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=",
        // Không test nào được gọi Telegram thật; chỉ TelegramApiTest bật poller và trỏ vào server giả.
        "app.telegram.api-base=http://127.0.0.1:9", "app.telegram.poller-enabled=false",
        // Báo cáo sáng theo giờ thật sẽ chen tin vào outbox của test khác; ReportApiTest gọi scan với thời điểm cố định.
        "app.morning-report-enabled=false"})
@ImportTestcontainers(IntegrationTest.class)
abstract class IntegrationTest {
    @ServiceConnection
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @LocalServerPort int port;
    @Autowired protected JdbcClient db;
    @Autowired com.virtualoffice.auth.LoginRateLimiter limiter;

    @org.junit.jupiter.api.BeforeEach void resetLoginLimiter() {
        limiter.reset();
    }

    protected RestClient http() {
        return RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(s -> true, (req, res) -> { }).build();
    }

    protected ResponseEntity<String> get(String path, String token) {
        return http().get().uri(path).headers(h -> bearer(h, token)).retrieve().toEntity(String.class);
    }

    protected ResponseEntity<String> post(String path, Object body, String token) {
        return http().post().uri(path).headers(h -> bearer(h, token)).body(body).retrieve().toEntity(String.class);
    }

    protected ResponseEntity<String> exchange(org.springframework.http.HttpMethod method, String path, Object body, String token, Object workspace) {
        var req = http().method(method).uri(path).headers(h -> {
            bearer(h, token);
            if (workspace != null) h.set("X-Workspace-Id", workspace.toString());
        });
        return (body == null ? req : req.body(body)).retrieve().toEntity(String.class);
    }

    protected ResponseEntity<String> postInternal(String path, Object body) {
        return http().post().uri(path).header("X-Internal-Token", "test-internal-token-0123456789abcdef0123")
                .body(body).retrieve().toEntity(String.class);
    }

    protected String login() {
        var res = post("/api/auth/login", java.util.Map.of("email", "admin@example.com", "password", "password123"), null);
        return com.jayway.jsonpath.JsonPath.read(res.getBody(), "$.token");
    }

    protected String expiredToken() {
        var key = new javax.crypto.spec.SecretKeySpec(
                "test-jwt-secret-0123456789abcdef0123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256");
        var now = java.time.Instant.now();
        var claims = org.springframework.security.oauth2.jwt.JwtClaimsSet.builder().subject(java.util.UUID.randomUUID().toString())
                .issuedAt(now.minusSeconds(7200)).expiresAt(now.minusSeconds(3600)).build();
        var params = org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
                org.springframework.security.oauth2.jwt.JwsHeader.with(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256).build(), claims);
        return new org.springframework.security.oauth2.jwt.NimbusJwtEncoder(new com.nimbusds.jose.jwk.source.ImmutableSecret<>(key))
                .encode(params).getTokenValue();
    }

    private static void bearer(HttpHeaders h, String token) {
        if (token != null) h.setBearerAuth(token);
    }
}
