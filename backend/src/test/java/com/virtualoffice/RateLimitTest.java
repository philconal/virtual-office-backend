package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "app.trusted-proxies=127.0.0.1,::1,0:0:0:0:0:0:0:1")
class RateLimitTest extends IntegrationTest {
    private HttpStatus login(String email, String password, String forwardedFor) {
        var res = http().post().uri("/api/auth/login")
                .headers(h -> { if (forwardedFor != null) h.add("X-Forwarded-For", forwardedFor); })
                .body(Map.of("email", email, "password", password)).retrieve().toEntity(String.class);
        return HttpStatus.valueOf(res.getStatusCode().value());
    }

    @Test void eleventhLoginIs429() {
        for (int i = 0; i < 10; i++)
            assertThat(login("admin@example.com", "wrong-" + i, null)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login("admin@example.com", "password123", null)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test void successfulLoginsAreNotCounted() {
        for (int i = 0; i < 15; i++)
            assertThat(login("admin@example.com", "password123", null)).isEqualTo(HttpStatus.OK);
        for (int i = 0; i < 10; i++)
            assertThat(login("admin@example.com", "wrong-" + i, null)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login("admin@example.com", "password123", null)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test void limitPerEmailAcrossIps() {
        for (int i = 0; i < 10; i++)
            assertThat(login("victim@example.com", "wrong", "198.51.100." + i)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login("victim@example.com", "wrong", "198.51.100.99")).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test void limitPerIpAcrossEmails() {
        for (int i = 0; i < 10; i++)
            assertThat(login("u" + i + "@example.com", "wrong", "198.51.100.7")).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(login("other@example.com", "wrong", "198.51.100.7")).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test void eleventhInviteAcceptIs429() {
        for (int i = 0; i <= 10; i++) {
            var res = http().post().uri("/api/invites/{t}/accept", "bad-token").body(Map.of("password", "password123"))
                    .retrieve().toEntity(String.class);
            assertThat(res.getStatusCode().value()).isEqualTo(i < 10 ? 404 : 429);
        }
    }

    @Test void spoofedForwardedForIgnored() {
        var limiter = new com.virtualoffice.auth.LoginRateLimiter(
                new AppProperties("x".repeat(32), "x".repeat(32), null, null, null, null, null, java.util.List.of("10.0.0.0/8")));
        var direct = new org.springframework.mock.web.MockHttpServletRequest();
        direct.setRemoteAddr("203.0.113.5");
        direct.addHeader("X-Forwarded-For", "1.2.3.4");
        assertThat(limiter.clientIp(direct)).isEqualTo("203.0.113.5");
        var proxied = new org.springframework.mock.web.MockHttpServletRequest();
        proxied.setRemoteAddr("10.1.2.3");
        proxied.addHeader("X-Forwarded-For", "6.6.6.6, 203.0.113.9, 10.9.9.9");
        assertThat(limiter.clientIp(proxied)).isEqualTo("203.0.113.9");
    }
}
