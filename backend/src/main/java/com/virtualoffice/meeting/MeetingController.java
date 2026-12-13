package com.virtualoffice.meeting;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.requirement.Requirements;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Owner và member xem cuộc họp; chỉ owner nói (SRS mục 2, FR-5.4). */
@RestController
class MeetingController {
    record TurnIn(@NotBlank @Size(max = Meetings.MAX_OWNER_TEXT) String text) {
        TurnIn {
            text = text == null ? null : text.strip();
        }
    }

    private final Meetings meetings;
    private final Requirements requirements;
    private final Workspaces workspaces;
    private final Permissions permissions;

    MeetingController(Meetings meetings, Requirements requirements, Workspaces workspaces, Permissions permissions) {
        this.meetings = meetings;
        this.requirements = requirements;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    @GetMapping("/api/meetings/{id}")
    Meetings.Meeting get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return meetings.get(CurrentUser.from(jwt, workspaces).workspaceId(), id);
    }

    @GetMapping("/api/requirements/{id}/meetings")
    List<Meetings.Meeting> list(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        UUID ws = CurrentUser.from(jwt, workspaces).workspaceId();
        requirements.get(ws, id); // 404 cho yêu cầu của workspace khác, thay vì một danh sách rỗng
        return meetings.list(ws, id);
    }

    @PostMapping("/api/meetings/{id}/turns")
    @ResponseStatus(HttpStatus.CREATED)
    Meetings.Turn say(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody TurnIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireOwner(cu);
        return meetings.ownerTurn(cu.workspaceId(), id, cu.userId(), in.text());
    }
}
