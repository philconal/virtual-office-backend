package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.task.Tasks;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

class DelegationApiTest extends IntegrationTest {
    @Autowired Tasks tasks;

    @BeforeEach @AfterEach void clean() {
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
    }

    private UUID workspace() {
        return db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
    }

    private UUID claimed(String slug, String worker) {
        UUID u = db.sql("SELECT id FROM users LIMIT 1").query(UUID.class).single();
        tasks.create(workspace(), u, slug, "x");
        return UUID.fromString(JsonPath.read(postInternal("/internal/executions/claim", Map.of("workerId", worker)).getBody(), "$.executionId"));
    }

    private ResponseEntity<String> delegate(UUID parent, String worker, String agent) {
        return postInternal("/internal/tasks", Map.of("workerId", worker, "parentExecutionId", parent, "agentId", agent, "text", "sub"));
    }

    private UUID taskId(ResponseEntity<String> res) {
        return UUID.fromString(JsonPath.read(res.getBody(), "$.taskId"));
    }

    private UUID claimTask(UUID task, String worker) {
        var res = postInternal("/internal/executions/claim", Map.of("workerId", worker));
        assertThat(JsonPath.<String>read(res.getBody(), "$.taskId")).isEqualTo(task.toString());
        return UUID.fromString(JsonPath.read(res.getBody(), "$.executionId"));
    }

    @Test void childTaskQueuedWithParent() {
        UUID parent = claimed("assistant", "w1");
        var res = delegate(parent, "w1", "coding");
        assertThat(res.getStatusCode().value()).isEqualTo(201);
        var row = db.sql("SELECT parent_task_id, created_by, workspace_id, status FROM tasks WHERE id = ?")
                .param(taskId(res)).query().singleRow();
        assertThat(row.get("parent_task_id")).isEqualTo(
                db.sql("SELECT task_id FROM agent_executions WHERE id = ?").param(parent).query(UUID.class).single());
        assertThat(row.get("created_by")).isNull();
        assertThat(row.get("workspace_id")).isEqualTo(workspace());
        assertThat(row.get("status")).isEqualTo("queued");
        assertThat(delegate(parent, "w1", "nope").getStatusCode().value()).isEqualTo(404);
        assertThat(db.sql("SELECT config_snapshot->'delegates' FROM agent_executions WHERE task_id = ?").param(taskId(res))
                .query(String.class).single()).isEqualTo("[\"assistant\", \"research\", \"tracker\"]");
    }

    @Test void childStaysInParentWorkspace() {
        UUID other = db.sql("INSERT INTO workspaces (name) VALUES ('other') RETURNING id").query(UUID.class).single();
        db.sql("""
                INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                VALUES (?, 'coding', 'X', 'r', 'robot', 'p', 'demo', 0.5)""").param(other).update();
        UUID parent = claimed("assistant", "w1");
        UUID child = taskId(delegate(parent, "w1", "coding"));
        assertThat(db.sql("SELECT workspace_id FROM tasks WHERE id = ?").param(child).query(UUID.class).single()).isEqualTo(workspace());
        assertThat(db.sql("SELECT count(*) FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE a.workspace_id = ?")
                .param(other).query(Integer.class).single()).isZero();
        db.sql("DELETE FROM workspaces WHERE id = ?").param(other).update();
    }

    @Test void snapshotListsDelegates() {
        claimed("assistant", "w1");
        assertThat(db.sql("SELECT config_snapshot->'delegates' FROM agent_executions").query(String.class).single())
                .isEqualTo("[\"coding\", \"research\", \"tracker\"]");
    }

    @Test void cannotDelegateToSelf() {
        UUID parent = claimed("assistant", "w1");
        assertThat(delegate(parent, "w1", "assistant").getStatusCode().value()).isEqualTo(400);
    }

    @Test void depthLimitIsTwo() {
        UUID root = claimed("assistant", "w1");
        UUID child = claimTask(taskId(delegate(root, "w1", "coding")), "w2");
        UUID grandchild = claimTask(taskId(delegate(child, "w2", "research")), "w3");
        assertThat(delegate(grandchild, "w3", "coding").getStatusCode().value()).isEqualTo(400);
    }

    @Test void parentMustBeRunningByWorker() {
        UUID parent = claimed("assistant", "w1");
        assertThat(delegate(parent, "w2", "coding").getStatusCode().value()).isEqualTo(409);
        postInternal("/internal/executions/" + parent + "/events", Map.of("workerId", "w1", "type", "TASK_COMPLETED", "payload", Map.of("result", "ok")));
        assertThat(delegate(parent, "w1", "coding").getStatusCode().value()).isEqualTo(409);
    }

    @Test void getTaskStatus() {
        UUID parent = claimed("assistant", "w1");
        UUID child = taskId(delegate(parent, "w1", "coding"));
        assertThat(JsonPath.<String>read(getInternal("/internal/tasks/" + child).getBody(), "$.status")).isEqualTo("queued");
        UUID exec = claimTask(child, "w2");
        postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w2", "type", "TASK_COMPLETED", "payload", Map.of("result", "done")));
        var body = getInternal("/internal/tasks/" + child).getBody();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("completed");
        assertThat(JsonPath.<String>read(body, "$.result")).isEqualTo("done");
        assertThat(getInternal("/internal/tasks/" + UUID.randomUUID()).getStatusCode().value()).isEqualTo(404);
    }

    private ResponseEntity<String> getInternal(String path) {
        return http().get().uri(path).header("X-Internal-Token", "test-internal-token-0123456789abcdef0123")
                .retrieve().toEntity(String.class);
    }
}
