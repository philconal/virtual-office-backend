package com.virtualoffice.workflow;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Quy trình chỉ owner xem và sửa (thiết kế mục 9: REST mặc định là owner). */
@RestController
class WorkflowController {
    private final Workflows workflows;
    private final Workspaces workspaces;
    private final Permissions permissions;

    WorkflowController(Workflows workflows, Workspaces workspaces, Permissions permissions) {
        this.workflows = workflows;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    private CurrentUser owner(Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return cu;
    }

    @GetMapping("/api/workflows")
    List<Workflows.Workflow> list(@AuthenticationPrincipal Jwt jwt) {
        return workflows.list(owner(jwt).workspaceId());
    }

    @GetMapping("/api/workflows/{id}")
    Workflows.Workflow get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return workflows.get(owner(jwt).workspaceId(), id);
    }

    @GetMapping("/api/workflows/{id}/versions")
    List<Workflows.Version> versions(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return workflows.versions(owner(jwt).workspaceId(), id);
    }

    @PostMapping("/api/workflows")
    @ResponseStatus(HttpStatus.CREATED)
    Workflows.Workflow create(@AuthenticationPrincipal Jwt jwt, @RequestBody Workflows.WorkflowInput in) {
        var cu = owner(jwt);
        return workflows.create(cu.workspaceId(), cu.userId(), in);
    }

    @PutMapping("/api/workflows/{id}")
    Workflows.Workflow update(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Workflows.WorkflowInput in) {
        var cu = owner(jwt);
        return workflows.update(cu.workspaceId(), cu.userId(), id, in);
    }

    @DeleteMapping("/api/workflows/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archive(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        workflows.archive(owner(jwt).workspaceId(), id);
    }
}
