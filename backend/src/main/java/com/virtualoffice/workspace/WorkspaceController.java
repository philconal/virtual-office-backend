package com.virtualoffice.workspace;

import com.virtualoffice.auth.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WorkspaceController {
    record WorkspaceIn(@NotBlank @Size(max = 100) String name) { }

    private final Workspaces workspaces;

    WorkspaceController(Workspaces workspaces) {
        this.workspaces = workspaces;
    }

    @GetMapping("/api/workspaces")
    List<Workspaces.Workspace> list(@AuthenticationPrincipal Jwt jwt) {
        return workspaces.listFor(UUID.fromString(jwt.getSubject()));
    }

    @PostMapping("/api/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    Workspaces.Workspace create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody WorkspaceIn in) {
        return workspaces.create(UUID.fromString(jwt.getSubject()), in.name().strip());
    }
}
