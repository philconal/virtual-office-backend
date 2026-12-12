package com.virtualoffice.people;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.auth.LoginRateLimiter;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class PeopleController {
    record LinkIn(@NotNull UUID connectionId, @NotBlank @Email String email) { }

    record FakeStatusIn(@NotBlank String availability, java.time.Instant busyUntil) { }

    private static final String COOKIE = "vo_consent";
    private static final String COOKIE_PATH = "/api/people/consent";

    private final People people;
    private final PersonStatuses statuses;
    private final Workspaces workspaces;
    private final Permissions permissions;
    private final LoginRateLimiter limiter;
    private final String publicApiUrl;
    private final String webUrl;

    PeopleController(People people, PersonStatuses statuses, Workspaces workspaces, Permissions permissions, LoginRateLimiter limiter,
            @Value("${app.public-api-url:}") String publicApiUrl, @Value("${app.web-url:}") String webUrl) {
        this.people = people;
        this.statuses = statuses;
        this.workspaces = workspaces;
        this.permissions = permissions;
        this.limiter = limiter;
        this.publicApiUrl = strip(publicApiUrl);
        this.webUrl = strip(webUrl);
    }

    private CurrentUser owner(Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return cu;
    }

    @PostMapping("/api/agents/{slug}/person")
    @ResponseStatus(HttpStatus.CREATED)
    People.Linked link(@AuthenticationPrincipal Jwt jwt, @PathVariable String slug, @Valid @RequestBody LinkIn in) {
        var cu = owner(jwt);
        return people.link(cu.workspaceId(), cu.userId(), slug, in.connectionId(), in.email());
    }

    @GetMapping("/api/agents/{slug}/person")
    People.LinkView get(@AuthenticationPrincipal Jwt jwt, @PathVariable String slug) {
        return people.get(owner(jwt).workspaceId(), slug);
    }

    @PostMapping("/api/agents/{slug}/person/consent-link")
    Map<String, String> renew(@AuthenticationPrincipal Jwt jwt, @PathVariable String slug) {
        return Map.of("consentUrl", people.renewLink(owner(jwt).workspaceId(), slug));
    }

    @DeleteMapping("/api/agents/{slug}/person")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlink(@AuthenticationPrincipal Jwt jwt, @PathVariable String slug) {
        people.unlink(owner(jwt).workspaceId(), slug);
    }

    /** Trạng thái hiện tại của mọi người thật đã đồng ý; ai trong workspace cũng xem được (hiện trên văn phòng). */
    @GetMapping("/api/people/status")
    java.util.List<PersonStatuses.StatusView> statuses(@AuthenticationPrincipal Jwt jwt) {
        return statuses.list(CurrentUser.from(jwt, workspaces).workspaceId());
    }

    @PutMapping("/api/agents/{slug}/person/fake-status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void fakeStatus(@AuthenticationPrincipal Jwt jwt, @PathVariable String slug, @Valid @RequestBody FakeStatusIn in) {
        people.setFakeStatus(owner(jwt).workspaceId(), slug, in.availability(), in.busyUntil());
    }

    // --- Công khai: trang đồng ý của chính người thật ---

    @GetMapping("/api/people/consent/{token}")
    People.ConsentPeek peek(@PathVariable String token) {
        return people.peek(token);
    }

    /** Điều hướng toàn trang (không phải XHR) để cookie gắn trình duyệt là first-party trên host API. */
    @GetMapping("/api/people/consent/{token}/start")
    ResponseEntity<Void> start(@PathVariable String token, @RequestParam String action, HttpServletRequest http) {
        limiter.check(limiter.clientIp(http), "consent:" + token);
        var s = people.start(token, action, redirectUri());
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(s.authorizeUrl()))
                .header(HttpHeaders.SET_COOKIE, cookie(s.browserBinding(), Duration.ofMinutes(10)).toString()).build();
    }

    @GetMapping("/api/people/consent/callback")
    ResponseEntity<Void> callback(@RequestParam String state, @RequestParam(required = false) String code,
            @CookieValue(name = COOKIE, required = false) String binding) {
        var done = people.finish(state, code, binding, redirectUri());
        String back = web() + "/#/consent/" + done.consentToken() + "?result="
                + URLEncoder.encode(done.result(), StandardCharsets.UTF_8);
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(back))
                .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    private ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(redirectUri().startsWith("https://"))
                .sameSite("Lax").path(COOKIE_PATH).maxAge(maxAge).build();
    }

    private String redirectUri() {
        if (publicApiUrl.isEmpty())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chưa cấu hình APP_PUBLIC_API_URL");
        return publicApiUrl + "/api/people/consent/callback";
    }

    private String web() {
        if (webUrl.isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chưa cấu hình APP_WEB_URL");
        return webUrl;
    }

    private static String strip(String url) {
        url = url == null ? "" : url.strip();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
