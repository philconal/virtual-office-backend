package com.virtualoffice.execution;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import com.virtualoffice.task.Tasks;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class InternalController {
    record WorkerIn(@NotBlank String workerId) { }

    record EventIn(@NotBlank String workerId, @NotBlank String type, Map<String, Object> payload) { }

    record ApprovalIn(@NotBlank String workerId, @NotBlank String tool, Map<String, Object> args) { }

    record ChildIn(@NotBlank String workerId, @NotNull UUID parentExecutionId, @NotBlank String agentId, @NotBlank String text) { }

    private final ExecutionQueue queue;
    private final Tasks tasks;
    private final Approvals approvals;

    InternalController(ExecutionQueue queue, Tasks tasks, Approvals approvals) {
        this.approvals = approvals;
        this.queue = queue;
        this.tasks = tasks;
    }

    @PostMapping("/internal/executions/claim")
    ResponseEntity<ExecutionQueue.Claimed> claim(@Valid @RequestBody WorkerIn in) {
        return queue.claim(in.workerId()).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/internal/executions/{id}/heartbeat")
    ResponseEntity<Map<String, Boolean>> heartbeat(@PathVariable UUID id, @Valid @RequestBody WorkerIn in) {
        return queue.heartbeat(id, in.workerId()) ? ResponseEntity.ok(Map.of("cancel", true)) : ResponseEntity.noContent().build();
    }

    @PostMapping("/internal/executions/{id}/events")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, String> event(@PathVariable UUID id, @Valid @RequestBody EventIn in) {
        return Map.of("eventId", queue.record(id, in.workerId(), in.type(), in.payload() == null ? Map.of() : in.payload()));
    }

    @PostMapping("/internal/executions/{id}/approvals")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> approval(@PathVariable UUID id, @Valid @RequestBody ApprovalIn in) {
        return Map.of("approvalId", approvals.request(id, in.workerId(), in.tool(), in.args()));
    }

    @PostMapping("/internal/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> createTask(@Valid @RequestBody ChildIn in) {
        return Map.of("taskId", tasks.createChild(in.parentExecutionId(), in.workerId(), in.agentId(), in.text()));
    }

    @GetMapping("/internal/tasks/{id}")
    Tasks.Status task(@PathVariable UUID id) {
        return tasks.status(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no task " + id));
    }
}
