package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.execution.ExecutionQueue;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

class CancelApiTest extends IntegrationTest {
    @Autowired ExecutionQueue queue;

    @BeforeEach @AfterEach void clean() {
        db.sql("DELETE FROM agent_approvals").update();
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
    }

    private UUID task(String agent) {
        return UUID.fromString(JsonPath.read(post("/api/agents/" + agent + "/tasks", Map.of("text", "go"), login()).getBody(), "$.taskId"));
    }

    private UUID claim(String worker) {
        return UUID.fromString(JsonPath.read(postInternal("/internal/executions/claim", Map.of("workerId", worker)).getBody(), "$.executionId"));
    }

    private ResponseEntity<String> cancel(UUID task) {
        return post("/api/tasks/" + task + "/cancel", Map.of(), login());
    }

    private ResponseEntity<String> heartbeat(UUID exec, String worker) {
        return postInternal("/internal/executions/" + exec + "/heartbeat", Map.of("workerId", worker));
    }

    private ResponseEntity<String> send(UUID exec, String worker, String type, Map<String, Object> payload) {
        return postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", worker, "type", type, "payload", payload));
    }

    private String status(UUID task) {
        return db.sql("SELECT status FROM tasks WHERE id = ?").param(task).query(String.class).single();
    }

    private List<String> types(UUID task) {
        return db.sql("""
                SELECT ev.type FROM execution_events ev JOIN agent_executions e ON e.id = ev.execution_id
                WHERE e.task_id = ? ORDER BY ev.id""").param(task).query(String.class).list();
    }

    private String agentStatus(String slug) {
        return JsonPath.<List<String>>read(get("/api/agents", login()).getBody(), "$[?(@.id=='" + slug + "')].status").get(0);
    }

    @Test void cancelQueued() {
        UUID t = task("coding");
        var res = cancel(t);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(res.getBody(), "$.status")).isEqualTo("cancelled");
        assertThat(status(t)).isEqualTo("cancelled");
        assertThat(db.sql("SELECT status FROM agent_executions WHERE task_id = ?").param(t).query(String.class).single()).isEqualTo("cancelled");
        assertThat(types(t)).containsExactly("TASK_CANCELLED");
        assertThat(agentStatus("coding")).isEqualTo("idle");
        assertThat(postInternal("/internal/executions/claim", Map.of("workerId", "w1")).getStatusCode().value()).isEqualTo(204);
    }

    @Test void cancelWaitingRejectsApproval() {
        UUID t = task("coding");
        UUID exec = claim("w1");
        UUID approval = UUID.fromString(JsonPath.read(postInternal("/internal/executions/" + exec + "/approvals",
                Map.of("workerId", "w1", "tool", "github.x", "args", Map.of())).getBody(), "$.approvalId"));
        assertThat(cancel(t).getStatusCode().value()).isEqualTo(200);
        var row = db.sql("SELECT status, reason FROM agent_approvals WHERE id = ?").param(approval).query().singleRow();
        assertThat(row.get("status")).isEqualTo("rejected");
        assertThat(row.get("reason")).isEqualTo("task cancelled");
        assertThat(status(t)).isEqualTo("cancelled");
        assertThat(types(t)).containsSubsequence("APPROVAL_REQUESTED", "APPROVAL_DECIDED", "TASK_CANCELLED", "AGENT_STATUS_CHANGED");
        assertThat(agentStatus("coding")).isEqualTo("idle");
        assertThat(post("/api/approvals/" + approval, Map.of("decision", "approve"), login()).getStatusCode().value()).isEqualTo(409);
    }

    @Test void cancelRunningViaHeartbeat() {
        UUID t = task("coding");
        UUID exec = claim("w1");
        assertThat(heartbeat(exec, "w1").getStatusCode().value()).isEqualTo(204);
        var res = cancel(t);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(res.getBody(), "$.status")).isEqualTo("cancelling");
        assertThat(status(t)).isEqualTo("running");
        var beat = heartbeat(exec, "w1");
        assertThat(beat.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(beat.getBody(), "$.cancel")).isTrue();
        assertThat(send(exec, "w1", "TASK_CANCELLED", Map.of()).getStatusCode().value()).isEqualTo(202);
        assertThat(status(t)).isEqualTo("cancelled");
        assertThat(types(t)).containsSubsequence("TASK_STARTED", "TASK_CANCELLED", "AGENT_STATUS_CHANGED");
        assertThat(agentStatus("coding")).isEqualTo("idle");
    }

    @Test void forcedAfterSixtySeconds() {
        UUID t = task("coding");
        UUID exec = claim("w1");
        cancel(t);
        queue.sweepExpiredLeases();
        assertThat(status(t)).isEqualTo("running");
        db.sql("UPDATE agent_executions SET cancel_requested_at = now() - interval '61 seconds' WHERE id = ?").param(exec).update();
        queue.sweepExpiredLeases();
        assertThat(status(t)).isEqualTo("cancelled");
        assertThat(types(t)).contains("TASK_CANCELLED");
        assertThat(agentStatus("coding")).isEqualTo("idle");
    }

    @Test void cancelCascadesToChildren() {
        UUID parent = task("assistant");
        UUID pe = claim("w1");
        UUID running = UUID.fromString(JsonPath.read(postInternal("/internal/tasks",
                Map.of("workerId", "w1", "parentExecutionId", pe, "agentId", "coding", "text", "sub")).getBody(), "$.taskId"));
        UUID queued = UUID.fromString(JsonPath.read(postInternal("/internal/tasks",
                Map.of("workerId", "w1", "parentExecutionId", pe, "agentId", "research", "text", "sub")).getBody(), "$.taskId"));
        UUID re = claim("w2");
        assertThat(cancel(parent).getStatusCode().value()).isEqualTo(200);
        assertThat(status(parent)).isEqualTo("running");
        assertThat(status(queued)).isEqualTo("cancelled");
        assertThat(status(running)).isEqualTo("running");
        assertThat(JsonPath.<Boolean>read(heartbeat(pe, "w1").getBody(), "$.cancel")).isTrue();
        assertThat(JsonPath.<Boolean>read(heartbeat(re, "w2").getBody(), "$.cancel")).isTrue();
        var child = postInternal("/internal/tasks", Map.of("workerId", "w1", "parentExecutionId", pe, "agentId", "coding", "text", "late"));
        assertThat(child.getStatusCode().value()).isEqualTo(409);
    }

    @Test void completeAndCancelRace() {
        UUID done = task("coding");
        UUID exec = claim("w1");
        assertThat(send(exec, "w1", "TASK_COMPLETED", Map.of("result", "ok")).getStatusCode().value()).isEqualTo(202);
        assertThat(cancel(done).getStatusCode().value()).isEqualTo(409);
        assertThat(status(done)).isEqualTo("completed");

        UUID t = task("coding");
        UUID e2 = claim("w1");
        cancel(t);
        db.sql("UPDATE agent_executions SET cancel_requested_at = now() - interval '61 seconds' WHERE id = ?").param(e2).update();
        queue.sweepExpiredLeases();
        assertThat(send(e2, "w1", "TASK_COMPLETED", Map.of("result", "late")).getStatusCode().value()).isEqualTo(409);
        assertThat(status(t)).isEqualTo("cancelled");
        assertThat(db.sql("SELECT result FROM tasks WHERE id = ?").param(t).query(String.class).optional()).isEmpty();
    }

    @Test void finishedTaskIs409() {
        UUID t = task("coding");
        cancel(t);
        assertThat(cancel(t).getStatusCode().value()).isEqualTo(409);
        UUID failed = task("research");
        UUID exec = claim("w1");
        send(exec, "w1", "TASK_FAILED", Map.of("error", "boom"));
        assertThat(cancel(failed).getStatusCode().value()).isEqualTo(409);
        assertThat(cancel(UUID.randomUUID()).getStatusCode().value()).isEqualTo(404);
    }

    @Test void cancelRequestedSurvivesLeaseExpiry() {
        UUID t = task("coding");
        UUID exec = claim("w1");
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '121 seconds' WHERE id = ?").param(exec).update();
        cancel(t);
        queue.sweepExpiredLeases();
        assertThat(status(t)).isEqualTo("cancelled");
        assertThat(postInternal("/internal/executions/claim", Map.of("workerId", "w2")).getStatusCode().value()).isEqualTo(204);
    }
}
