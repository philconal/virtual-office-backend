package com.virtualoffice.connection;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ConnectionController {
    // Microsoft: token = client secret, kèm tenantId và clientId.
    // fake = provider giả cho demo (chỉ khi APP_PEOPLE_FAKE=true): không cần token thật.
    record ConnectionIn(@NotBlank String kind, @NotBlank String name, @NotBlank String token, String tenantId,
            String clientId, Boolean fake) {
        ConnectionIn {
            name = name == null ? null : name.strip();
            token = token == null ? null : token.strip();
        }

        @Override
        public String toString() {
            return "ConnectionIn[kind=" + kind + ", name=" + name + "]";
        }
    }

    private final Connections connections;
    private final Workspaces workspaces;
    private final Permissions permissions;

    ConnectionController(Connections connections, Workspaces workspaces, Permissions permissions) {
        this.connections = connections;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    private CurrentUser owner(Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return cu;
    }

    @PostMapping("/api/connections")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ConnectionIn in) {
        var cu = owner(jwt);
        if ("microsoft".equals(in.kind()))
            return Map.of("id", Boolean.TRUE.equals(in.fake())
                    ? connections.createFakeMicrosoft(cu.workspaceId(), cu.userId(), in.name())
                    : connections.createMicrosoft(cu.workspaceId(), cu.userId(), in.name(), in.tenantId(), in.clientId(), in.token()));
        return Map.of("id", connections.create(cu.workspaceId(), cu.userId(), in.kind(), in.name(), in.token()));
    }

    @GetMapping("/api/connections")
    List<Connections.ConnectionView> list(@AuthenticationPrincipal Jwt jwt) {
        return connections.list(CurrentUser.from(jwt, workspaces).workspaceId());
    }

    @DeleteMapping("/api/connections/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        connections.delete(owner(jwt).workspaceId(), id);
    }

    @PostMapping("/api/connections/{id}/refresh")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void refresh(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        connections.refresh(owner(jwt).workspaceId(), id);
    }
}
