package com.virtualoffice.auth;

import com.virtualoffice.workspace.Workspaces;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

public record CurrentUser(UUID userId, UUID workspaceId) {
    public static CurrentUser from(Jwt jwt, Workspaces ws) {
        UUID userId = UUID.fromString(jwt.getSubject());
        var w = ws.firstFor(userId).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Người dùng chưa có workspace"));
        return new CurrentUser(userId, w.id());
    }
}
