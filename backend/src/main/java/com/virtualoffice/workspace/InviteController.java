package com.virtualoffice.workspace;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.auth.LoginRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class InviteController {
    record InviteIn(@NotBlank @Email String email, @NotBlank @Pattern(regexp = "owner|member") String role) { }

    private final Invites invites;
    private final Workspaces workspaces;
    private final Permissions permissions;
    private final LoginRateLimiter limiter;

    InviteController(Invites invites, Workspaces workspaces, Permissions permissions, LoginRateLimiter limiter) {
        this.invites = invites;
        this.workspaces = workspaces;
        this.permissions = permissions;
        this.limiter = limiter;
    }

    @PostMapping("/api/members/invites")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, String> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody InviteIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return Map.of("inviteUrl", invites.create(cu.workspaceId(), cu.userId(), in.email(), in.role()));
    }

    @GetMapping("/api/invites/{token}")
    Invites.InvitePeek peek(@PathVariable String token) {
        return invites.peek(token);
    }

    @PostMapping("/api/invites/{token}/accept")
    Invites.Accepted accept(@PathVariable String token, @RequestBody Invites.AcceptInput in, HttpServletRequest http) {
        limiter.check(limiter.clientIp(http), "invite:" + token);
        return invites.accept(token, in);
    }
}
