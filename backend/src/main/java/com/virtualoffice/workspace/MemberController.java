package com.virtualoffice.workspace;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.event.EventHub;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MemberController {
    record RoleIn(@NotBlank String role) { }

    private final Members members;
    private final Workspaces workspaces;
    private final Permissions permissions;
    private final EventHub hub;

    MemberController(Members members, Workspaces workspaces, Permissions permissions, EventHub hub) {
        this.members = members;
        this.workspaces = workspaces;
        this.permissions = permissions;
        this.hub = hub;
    }

    @GetMapping("/api/members")
    List<Members.Member> list(@AuthenticationPrincipal Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.require(cu, Permissions.Action.MANAGE_MEMBERS);
        return members.list(cu.workspaceId());
    }

    @PatchMapping("/api/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changeRole(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID userId, @Valid @RequestBody RoleIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.require(cu, Permissions.Action.MANAGE_MEMBERS);
        members.changeRole(cu.workspaceId(), userId, in.role());
    }

    @DeleteMapping("/api/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID userId) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.require(cu, Permissions.Action.MANAGE_MEMBERS);
        members.remove(cu.workspaceId(), userId);
        hub.disconnect(cu.workspaceId(), userId);
    }
}
