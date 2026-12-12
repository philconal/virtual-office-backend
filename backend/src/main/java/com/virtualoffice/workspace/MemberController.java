package com.virtualoffice.workspace;

import com.virtualoffice.auth.CurrentUser;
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

    MemberController(Members members, Workspaces workspaces) {
        this.members = members;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/members")
    List<Members.Member> list(@AuthenticationPrincipal Jwt jwt) {
        var cu = CurrentUser.from(jwt, workspaces);
        members.requireOwner(cu.workspaceId(), cu.userId());
        return members.list(cu.workspaceId());
    }

    @PatchMapping("/api/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changeRole(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID userId, @Valid @RequestBody RoleIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        members.changeRole(cu.workspaceId(), cu.userId(), userId, in.role());
    }

    @DeleteMapping("/api/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID userId) {
        var cu = CurrentUser.from(jwt, workspaces);
        members.remove(cu.workspaceId(), cu.userId(), userId);
    }
}
