package com.virtualoffice.agent;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class AgentAdminController {
    private final AgentAdmin admin;
    private final Workspaces workspaces;
    private final Permissions permissions;

    AgentAdminController(AgentAdmin admin, Workspaces workspaces, Permissions permissions) {
        this.admin = admin;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    private UUID ws(Jwt jwt) {
        return CurrentUser.from(jwt, workspaces).workspaceId();
    }

    private UUID owned(Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.require(cu, Permissions.Action.MANAGE_AGENTS);
        return cu.workspaceId();
    }

    @GetMapping("/api/agents/{id}")
    AgentAdmin.AgentDetail get(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        return admin.get(ws(jwt), id);
    }

    @PostMapping("/api/agents")
    ResponseEntity<AgentAdmin.AgentDetail> create(@AuthenticationPrincipal Jwt jwt, @RequestBody AgentAdmin.AgentInput in) {
        return ResponseEntity.status(HttpStatus.CREATED).body(admin.create(owned(jwt), in));
    }

    @PutMapping("/api/agents/{id}")
    AgentAdmin.AgentDetail update(@AuthenticationPrincipal Jwt jwt, @PathVariable String id,
            @RequestHeader(value = "If-Match", required = false) String ifMatch, @RequestBody AgentAdmin.AgentInput in) {
        var workspace = owned(jwt);
        long version;
        try {
            version = Long.parseLong(ifMatch.replace("\"", "").strip());
        } catch (NumberFormatException | NullPointerException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "If-Match: cần số version");
        }
        return admin.update(workspace, id, version, in);
    }

    @DeleteMapping("/api/agents/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archive(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
        admin.archive(owned(jwt), id);
    }
}
