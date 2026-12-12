package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.task.Tasks;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

class ExecutionQueueTest extends IntegrationTest {
    @Autowired Tasks tasks;
    @Autowired ExecutionQueue queue;

    @BeforeEach void clean() {
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
    }

    private UUID task(String slug, String text) {
        UUID w = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        UUID u = db.sql("SELECT id FROM users LIMIT 1").query(UUID.class).single();
        return tasks.create(w, u, slug, text);
    }

    private ResponseEntity<String> claim(String worker) {
        return postInternal("/internal/executions/claim", Map.of("workerId", worker));
    }

    private UUID claimed(String worker) {
        return UUID.fromString(JsonPath.read(claim(worker).getBody(), "$.executionId"));
    }

    private ResponseEntity<String> event(UUID id, String worker, String type, Map<String, Object> payload) {
        return postInternal("/internal/executions/" + id + "/events", Map.of("workerId", worker, "type", type, "payload", payload));
    }

    private ResponseEntity<String> heartbeat(UUID id, String worker) {
        return postInternal("/internal/executions/" + id + "/heartbeat", Map.of("workerId", worker));
    }

    private String exec(UUID id, String col) {
        return db.sql("SELECT " + col + "::text FROM agent_executions WHERE id = ?").param(id).query(String.class).single();
    }

    private String taskCol(UUID task, String col) {
        return db.sql("SELECT " + col + "::text FROM tasks WHERE id = ?").param(task).query(String.class).single();
    }

    private UUID taskOf(UUID execution) {
        return db.sql("SELECT task_id FROM agent_executions WHERE id = ?").param(execution).query(UUID.class).single();
    }

    @Test void claimsOldestQueuedAndMarksRunning() {
        UUID research = task("research", "r");
        task("coding", "c");
        var res = claim("w1");
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<String>read(res.getBody(), "$.taskId")).isEqualTo(research.toString());
        assertThat(JsonPath.<String>read(res.getBody(), "$.agentId")).isEqualTo("research");
        assertThat(JsonPath.<String>read(res.getBody(), "$.input")).isEqualTo("r");
        assertThat(JsonPath.<String>read(res.getBody(), "$.config.systemPrompt")).isNotBlank();
        UUID id = UUID.fromString(JsonPath.read(res.getBody(), "$.executionId"));
        assertThat(exec(id, "status")).isEqualTo("running");
        assertThat(exec(id, "attempts")).isEqualTo("1");
        assertThat(exec(id, "worker_id")).isEqualTo("w1");
        assertThat(taskCol(research, "status")).isEqualTo("running");
    }

    @Test void noClaimWhileAgentBusy() {
        task("coding", "a");
        task("coding", "b");
        assertThat(claim("w1").getStatusCode().value()).isEqualTo(200);
        assertThat(claim("w2").getStatusCode().value()).isEqualTo(204);
    }

    @Test void concurrentClaimsSameAgent() throws Exception {
        task("coding", "a");
        task("coding", "b");
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> { go.await(); return claim("w1").getStatusCode().value(); });
            var f2 = pool.submit(() -> { go.await(); return claim("w2").getStatusCode().value(); });
            go.countDown();
            assertThat(List.of(f1.get(), f2.get())).containsExactlyInAnyOrder(200, 204);
        }
    }

    @Test void emptyQueueIs204() {
        assertThat(claim("w1").getStatusCode().value()).isEqualTo(204);
    }

    @Test void workerEventsAreStored() {
        task("coding", "a");
        UUID id = claimed("w1");
        var res = event(id, "w1", "AGENT_MESSAGE", Map.of("text", "Xin chào"));
        assertThat(res.getStatusCode().value()).isEqualTo(202);
        assertThat(JsonPath.<String>read(res.getBody(), "$.eventId")).isNotBlank();
        assertThat(db.sql("SELECT type FROM execution_events WHERE execution_id = ? ORDER BY id").param(id)
                .query(String.class).list()).containsExactly("AGENT_STATUS_CHANGED", "TASK_STARTED", "AGENT_MESSAGE");
    }

    @Test void rejectsServerOnlyTypes() {
        task("coding", "a");
        UUID id = claimed("w1");
        assertThat(event(id, "w1", "SNAPSHOT", Map.of()).getStatusCode().value()).isEqualTo(400);
        assertThat(event(id, "w1", "TASK_STARTED", Map.of()).getStatusCode().value()).isEqualTo(400);
        var blank = postInternal("/internal/executions/" + id + "/heartbeat", Map.of("workerId", " "));
        assertThat(blank.getStatusCode().value()).isEqualTo(400);
    }

    @Test void otherWorkerIs409() {
        task("coding", "a");
        UUID id = claimed("w1");
        assertThat(event(id, "w2", "AGENT_MESSAGE", Map.of("text", "x")).getStatusCode().value()).isEqualTo(409);
        assertThat(heartbeat(id, "w2").getStatusCode().value()).isEqualTo(409);
    }

    @Test void completeFinishesTask() {
        UUID t = task("coding", "a");
        UUID id = claimed("w1");
        assertThat(event(id, "w1", "TASK_COMPLETED", Map.of("result", "Xong")).getStatusCode().value()).isEqualTo(202);
        assertThat(taskCol(t, "status")).isEqualTo("completed");
        assertThat(taskCol(t, "result")).isEqualTo("Xong");
        assertThat(taskCol(t, "finished_at")).isNotNull();
        assertThat(exec(id, "status")).isEqualTo("completed");
        assertThat(JsonPath.<List<String>>read(get("/api/agents", login()).getBody(), "$[?(@.id=='coding')].status"))
                .containsExactly("idle");
        assertThat(event(id, "w1", "AGENT_MESSAGE", Map.of("text", "x")).getStatusCode().value()).isEqualTo(409);
        assertThat(heartbeat(id, "w1").getStatusCode().value()).isEqualTo(409);
    }

    @Test void failFinishesTask() {
        UUID t = task("coding", "a");
        UUID id = claimed("w1");
        event(id, "w1", "TASK_FAILED", Map.of("error", "boom"));
        assertThat(taskCol(t, "status")).isEqualTo("failed");
        assertThat(taskCol(t, "error")).isEqualTo("boom");
        assertThat(exec(id, "status")).isEqualTo("failed");
    }

    @Test void heartbeatRefreshesLease() {
        task("coding", "a");
        UUID id = claimed("w1");
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '100 seconds' WHERE id = ?").param(id).update();
        assertThat(heartbeat(id, "w1").getStatusCode().value()).isEqualTo(204);
        assertThat(db.sql("SELECT claimed_at > now() - interval '5 seconds' FROM agent_executions WHERE id = ?")
                .param(id).query(Boolean.class).single()).isTrue();
    }

    @Test void expiredLeaseIsRequeued() {
        UUID t = task("coding", "a");
        UUID id = claimed("w1");
        db.sql("UPDATE agent_executions SET claimed_at = now() - interval '10 minutes' WHERE id = ?").param(id).update();
        queue.sweepExpiredLeases();
        assertThat(exec(id, "status")).isEqualTo("queued");
        assertThat(taskCol(t, "status")).isEqualTo("queued");
        assertThat(claimed("w2")).isEqualTo(id);
        assertThat(exec(id, "attempts")).isEqualTo("2");
    }

    @Test void expiredLeaseFailsAfterThreeAttempts() {
        UUID t = task("coding", "a");
        UUID id = claimed("w1");
        db.sql("UPDATE agent_executions SET attempts = 3, claimed_at = now() - interval '10 minutes' WHERE id = ?")
                .param(id).update();
        queue.sweepExpiredLeases();
        assertThat(exec(id, "status")).isEqualTo("failed");
        assertThat(taskCol(t, "status")).isEqualTo("failed");
        assertThat(taskCol(t, "error")).isEqualTo("worker lease expired");
        assertThat(db.sql("SELECT type FROM execution_events WHERE execution_id = ? ORDER BY id DESC LIMIT 2").param(id)
                .query(String.class).list()).containsExactly("AGENT_STATUS_CHANGED", "TASK_FAILED");
    }

    @Test void unknownExecutionIs404() {
        UUID id = UUID.randomUUID();
        assertThat(heartbeat(id, "w1").getStatusCode().value()).isEqualTo(404);
        assertThat(event(id, "w1", "AGENT_MESSAGE", Map.of()).getStatusCode().value()).isEqualTo(404);
    }
}
