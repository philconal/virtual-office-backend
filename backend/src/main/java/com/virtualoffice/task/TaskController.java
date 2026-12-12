package com.virtualoffice.task;

import com.virtualoffice.auth.CurrentUser;
import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.workspace.Permissions;
import com.virtualoffice.workspace.Workspaces;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TaskController {
    record TaskIn(@NotBlank @Size(max = 20000) String text) {
        TaskIn {
            text = text == null ? null : text.strip();
        }
    }

    private final Tasks tasks;
    private final ExecutionQueue queue;
    private final Workspaces workspaces;
    private final Permissions permissions;

    TaskController(Tasks tasks, ExecutionQueue queue, Workspaces workspaces, Permissions permissions) {
        this.queue = queue;
        this.tasks = tasks;
        this.workspaces = workspaces;
        this.permissions = permissions;
    }

    @PostMapping("/api/agents/{id}/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, UUID> create(@AuthenticationPrincipal Jwt jwt, @PathVariable String id, @Valid @RequestBody TaskIn in) {
        var cu = CurrentUser.from(jwt, workspaces);
        return Map.of("taskId", tasks.create(cu.workspaceId(), cu.userId(), id, in.text()));
    }

    @PostMapping("/api/tasks/{id}/cancel")
    Map<String, String> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        var cu = CurrentUser.from(jwt, workspaces);
        permissions.requireCancel(cu, id);
        return Map.of("taskId", id.toString(), "status", queue.cancel(cu.workspaceId(), id));
    }

    @GetMapping("/api/tasks")
    List<Tasks.TaskView> list(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String agent,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) Instant before,
            @RequestParam(required = false) UUID beforeId) {
        return tasks.list(CurrentUser.from(jwt, workspaces).workspaceId(), agent, Math.max(1, Math.min(limit, 200)), before, beforeId);
    }
}
