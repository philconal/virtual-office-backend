package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

class CorsKitTest extends IntegrationTest {
    static final String WEB = "https://office.example";
    static final Path KIT = kit();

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
