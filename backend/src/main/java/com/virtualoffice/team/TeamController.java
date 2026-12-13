package com.virtualoffice.team;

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

/** Nhóm chỉ owner xem và sửa (thiết kế mục 9, FR-1.1). */
@RestController
class TeamController {
    private final Teams teams;
    private final Workspaces workspaces;
    private final Permissions permissions;

    TeamController(Teams teams, Workspaces workspaces, Permissions permissions) {
        this.teams = teams;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    private UUID ownerWorkspace(Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return cu.workspaceId();
    }

    @GetMapping("/api/teams")
    List<Teams.Team> list(@AuthenticationPrincipal Jwt jwt) {
        // Member cũng được xem nhóm (chỉ đọc) vì member được giao yêu cầu cho một nhóm (FR-3.1); sửa vẫn chỉ owner.
        return teams.list(CurrentUser.from(jwt, workspaces).workspaceId());
    }

    @GetMapping("/api/teams/{id}")
    Teams.Team get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return teams.get(CurrentUser.from(jwt, workspaces).workspaceId(), id);
    }

    @PostMapping("/api/teams")
    @ResponseStatus(HttpStatus.CREATED)
    Teams.Team create(@AuthenticationPrincipal Jwt jwt, @RequestBody Teams.TeamInput in) {
        return teams.create(ownerWorkspace(jwt), in);
    }

    @PutMapping("/api/teams/{id}")
    Teams.Team update(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Teams.TeamInput in) {
        return teams.update(ownerWorkspace(jwt), id, in);
    }

    @DeleteMapping("/api/teams/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archive(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        teams.archive(ownerWorkspace(jwt), id);
    }
}
