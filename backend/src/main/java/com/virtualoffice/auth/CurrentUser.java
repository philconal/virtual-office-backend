package com.virtualoffice.auth;

import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

public record CurrentUser(UUID userId, UUID workspaceId, String role) {
    public static CurrentUser from(Jwt jwt, Workspaces ws) {
        UUID userId = UUID.fromString(jwt.getSubject());
        var req = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        String header = req.getHeader("X-Workspace-Id");
        String requested = header == null ? req.getParameter("workspace") : header;
        var w = ws.select(userId, requested).orElseThrow(() -> requested == null
                ? new ResponseStatusException(HttpStatus.FORBIDDEN, "Người dùng chưa có workspace") : Permissions.denied());
        return new CurrentUser(userId, w.id(), w.role());
    }
}
