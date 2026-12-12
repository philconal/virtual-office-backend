package com.virtualoffice.event;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.workspace.Workspaces;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class EventController {
    private final EventQueries events;
    private final Workspaces workspaces;

    EventController(EventQueries events, Workspaces workspaces) {
        this.events = events;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/tasks/{id}/events")
    List<OfficeEvent> task(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestParam(defaultValue = "false") boolean children,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "500") int limit) {
        return events.forTask(CurrentUser.from(jwt, workspaces).workspaceId(), id, children, after, Math.max(1, Math.min(limit, 1000)));
    }

    @GetMapping("/api/events")
    List<OfficeEvent> feed(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String before,
            @RequestParam(defaultValue = "50") int limit) {
        return events.feed(CurrentUser.from(jwt, workspaces).workspaceId(), before, Math.max(1, Math.min(limit, 200)));
    }
}
