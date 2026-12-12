package com.virtualoffice;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.virtualoffice.auth.TokenService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

class CorsKitTest extends IntegrationTest {
    static final String WEB = "https://office.example";
    static final Path KIT = kit();

    @Autowired TokenService tokens;

    static Path kit() {
        try {
            var dir = Files.createTempDirectory("kit");
            Files.writeString(dir.resolve("layout.json"), "{\"shell\":\"x\"}");
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("app.kit-dir", KIT::toString);
        r.add("app.cors-origins", () -> WEB + ", https://other.example");
    }

    ResponseEntity<String> preflight(String origin) {
        return http().options().uri("/api/agents/x")
                .header(HttpHeaders.ORIGIN, origin)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "PUT")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type,if-match,x-workspace-id")
                .retrieve().toEntity(String.class);
    }

    @Test void preflightFromWebOriginAllowsApiHeaders() {
        var res = preflight(WEB);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getHeaders().getAccessControlAllowOrigin()).isEqualTo(WEB);
        assertThat(res.getHeaders().getAccessControlAllowHeaders())
                .containsExactlyInAnyOrder("authorization", "content-type", "if-match", "x-workspace-id");
        assertThat(res.getHeaders().getAccessControlAllowCredentials()).isFalse();
    }

    @Test void preflightFromUnknownOriginIsRejected() {
        var res = preflight("https://evil.example");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(res.getHeaders().getAccessControlAllowOrigin()).isNull();
    }

    // trình duyệt chỉ cho web đọc 401 (để đăng xuất) khi response có Access-Control-Allow-Origin
    @Test void unauthorizedApiResponseCarriesCorsHeader() {
        var res = http().get().uri("/api/me").header(HttpHeaders.ORIGIN, WEB).retrieve().toEntity(String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(res.getHeaders().getAccessControlAllowOrigin()).isEqualTo(WEB);
    }

    WebSocketSession ws(String origin) throws Exception {
        UUID admin = db.sql("SELECT id FROM users WHERE email = 'admin@example.com'").query(UUID.class).single();
        UUID workspace = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        var headers = new WebSocketHttpHeaders();
        headers.setOrigin(origin);
        return new StandardWebSocketClient().execute(new TextWebSocketHandler(), headers,
                URI.create("ws://localhost:" + port + "/ws?token=" + tokens.issue(admin).token() + "&workspace=" + workspace))
                .get(5, SECONDS);
    }

    @Test void webSocketOnlyFromCorsOrigins() throws Exception {
        ws(WEB).close();
        assertThatThrownBy(() -> ws("https://evil.example")).isInstanceOf(ExecutionException.class).hasStackTraceContaining("403");
    }

    @Test void kitIsPublicCachedAndCrossOrigin() {
        var res = http().get().uri("/kit/layout.json").header(HttpHeaders.ORIGIN, WEB).retrieve().toEntity(String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).isEqualTo("{\"shell\":\"x\"}");
        assertThat(res.getHeaders().getCacheControl()).isEqualTo("max-age=300");
        assertThat(res.getHeaders().getAccessControlAllowOrigin()).isEqualTo(WEB);
        assertThat(http().get().uri("/kit/missing.json").retrieve().toEntity(String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
