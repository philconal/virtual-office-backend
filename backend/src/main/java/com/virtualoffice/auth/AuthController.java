package com.virtualoffice.auth;

import com.virtualoffice.workspace.Workspaces;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class AuthController {
    record LoginRequest(@NotBlank String email, @NotBlank String password) { }
    record UserRow(UUID id, String passwordHash) { }

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final TokenService tokens;
    private final Workspaces workspaces;
    private final LoginRateLimiter limiter;
    private final String dummyHash;

    AuthController(JdbcClient db, PasswordEncoder encoder, TokenService tokens, Workspaces workspaces, LoginRateLimiter limiter) {
        this.db = db;
        this.encoder = encoder;
        this.tokens = tokens;
        this.workspaces = workspaces;
        this.limiter = limiter;
        this.dummyHash = encoder.encode("dummy");
    }

    @PostMapping("/api/auth/login")
    TokenService.Token login(@Valid @RequestBody LoginRequest req, HttpServletRequest http) {
        String email = req.email().strip().toLowerCase();
        String ip = limiter.clientIp(http);
        limiter.check(ip, email);
        var user = db.sql("SELECT id, password_hash FROM users WHERE email = :e")
                .param("e", email).query(UserRow.class).optional();
        boolean ok = encoder.matches(req.password(), user.map(UserRow::passwordHash).orElse(dummyHash));
        if (user.isEmpty() || !ok)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sai email hoặc mật khẩu");
        limiter.succeeded(ip, email);
        return tokens.issue(user.get().id());
    }

    @GetMapping("/api/me")
    Map<String, Object> me(@AuthenticationPrincipal Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        var u = db.sql("SELECT email, display_name FROM users WHERE id = :id").param("id", cu.userId())
                .query((rs, i) -> Map.of("email", rs.getString(1), "displayName", rs.getString(2))).single();
        var all = workspaces.listFor(cu.userId());
        var w = all.stream().filter(x -> x.id().equals(cu.workspaceId())).findFirst().orElseThrow();
        return Map.of("email", u.get("email"), "displayName", u.get("displayName"), "workspace", w, "workspaces", all);
    }
}
