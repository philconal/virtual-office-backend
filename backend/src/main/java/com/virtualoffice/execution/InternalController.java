package com.virtualoffice.execution;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class InternalController {
    record WorkerIn(@NotBlank String workerId) { }

    record EventIn(@NotBlank String workerId, @NotBlank String type, Map<String, Object> payload) { }

    private final ExecutionQueue queue;

    InternalController(ExecutionQueue queue) {
        this.queue = queue;
    }

    @PostMapping("/internal/executions/claim")
    ResponseEntity<ExecutionQueue.Claimed> claim(@Valid @RequestBody WorkerIn in) {
        return queue.claim(in.workerId()).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/internal/executions/{id}/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void heartbeat(@PathVariable UUID id, @Valid @RequestBody WorkerIn in) {
        queue.heartbeat(id, in.workerId());
    }

    @PostMapping("/internal/executions/{id}/events")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, String> event(@PathVariable UUID id, @Valid @RequestBody EventIn in) {
        return Map.of("eventId", queue.record(id, in.workerId(), in.type(), in.payload() == null ? Map.of() : in.payload()));
    }
}
