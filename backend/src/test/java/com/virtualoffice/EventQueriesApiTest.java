package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EventQueriesApiTest extends IntegrationTest {
    @BeforeEach @AfterEach void clean() {
        db.sql("DELETE FROM workspace_events").update();
        db.sql("DELETE FROM execution_events").update();
        db.sql("DELETE FROM agent_executions").update();
        db.sql("DELETE FROM tasks").update();
    }

    private UUID createTask(String agent, String token) {
        return UUID.fromString(JsonPath.read(post("/api/agents/" + agent + "/tasks", Map.of("text", "go"), token).getBody(), "$.taskId"));
    }

    private UUID claim(String worker) {
        return UUID.fromString(JsonPath.read(postInternal("/internal/executions/claim", Map.of("workerId", worker)).getBody(), "$.executionId"));
    }

    private void send(UUID exec, String worker, String type, Map<String, Object> payload) {
        postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", worker, "type", type, "payload", payload));
    }

    @Test void taskEventsInOrder() {
        String token = login();
        UUID task = createTask("coding", token);
        UUID exec = claim("w1");
        send(exec, "w1", "AGENT_MESSAGE", Map.of("text", "hi"));
        send(exec, "w1", "AGENT_TOOL_STARTED", Map.of("tool", "read_file"));
        send(exec, "w1", "TASK_COMPLETED", Map.of("result", "done"));
        var body = get("/api/tasks/" + task + "/events", token).getBody();
        assertThat(JsonPath.<List<String>>read(body, "$[*].type")).containsExactly(
                "AGENT_STATUS_CHANGED", "TASK_STARTED", "AGENT_MESSAGE", "AGENT_TOOL_STARTED", "TASK_COMPLETED", "AGENT_STATUS_CHANGED");
        assertThat(JsonPath.<String>read(body, "$[1].agentId")).isEqualTo("coding");
        assertThat(JsonPath.<String>read(body, "$[1].taskId")).isEqualTo(task.toString());
        assertThat(JsonPath.<String>read(body, "$[2].payload.text")).isEqualTo("hi");
        var rest = get("/api/tasks/" + task + "/events?after=" + JsonPath.<String>read(body, "$[2].eventId") + "&limit=1", token).getBody();
        assertThat(JsonPath.<List<String>>read(rest, "$[*].type")).containsExactly("AGENT_TOOL_STARTED");
    }

    @Test void childEventsOnRequest() {
        String token = login();
        UUID parent = createTask("assistant", token);
        UUID pe = claim("w1");
        UUID child = UUID.fromString(JsonPath.read(postInternal("/internal/tasks",
                Map.of("workerId", "w1", "parentExecutionId", pe, "agentId", "coding", "text", "sub")).getBody(), "$.taskId"));
        claim("w2");
        var alone = get("/api/tasks/" + parent + "/events", token).getBody();
        var merged = get("/api/tasks/" + parent + "/events?children=true", token).getBody();
        assertThat(JsonPath.<List<String>>read(alone, "$[*].taskId")).containsOnly(parent.toString());
        assertThat(JsonPath.<List<String>>read(merged, "$[*].taskId")).contains(parent.toString(), child.toString());
        assertThat(JsonPath.<List<String>>read(merged, "$[*].agentId")).contains("coding");
    }

    @Test void workspaceFeedPaginates() {
        String token = login();
        UUID ws = db.sql("SELECT id FROM workspaces ORDER BY created_at LIMIT 1").query(UUID.class).single();
        db.sql("INSERT INTO workspace_events (workspace_id, type, agent_slug) SELECT ?, 'AGENT_CREATED', 'a' || g FROM generate_series(1, 250) g")
                .param(ws).update();
        createTask("coding", token);
        claim("w1");
        var first = get("/api/events?limit=500", token).getBody();
        assertThat(JsonPath.<List<String>>read(first, "$[*].eventId")).hasSize(200);
        var ids = new HashSet<>(JsonPath.<List<String>>read(first, "$[*].eventId"));
        var second = get("/api/events?limit=200&before=" + JsonPath.<String>read(first, "$[199].eventId"), token).getBody();
        var rest = JsonPath.<List<String>>read(second, "$[*].eventId");
        assertThat(rest).hasSize(52).doesNotContainAnyElementsOf(ids);
        assertThat(JsonPath.<List<String>>read(second, "$[*].type")).contains("AGENT_CREATED");
        assertThat(JsonPath.<List<String>>read(first, "$[*].eventId")).anyMatch(i -> !i.startsWith("w"));
        assertThat(get("/api/events?before=nope", token).getStatusCode().value()).isEqualTo(400);
    }

    @Test void foreignTaskIs404() {
        UUID other = db.sql("INSERT INTO workspaces (name) VALUES ('other') RETURNING id").query(UUID.class).single();
        UUID agent = db.sql("""
                INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                VALUES (?, 'x', 'X', 'r', 'robot', 'p', 'demo', 0.5) RETURNING id""").param(other).query(UUID.class).single();
        UUID task = db.sql("INSERT INTO tasks (workspace_id, agent_id, input) VALUES (?, ?, 'i') RETURNING id")
                .params(other, agent).query(UUID.class).single();
        assertThat(get("/api/tasks/" + task + "/events", login()).getStatusCode().value()).isEqualTo(404);
        db.sql("DELETE FROM workspaces WHERE id = ?").param(other).update();
    }

    @Test void tasksBeforeCursor() {
        String token = login();
        createTask("coding", token);
        UUID second = createTask("coding", token);
        var all = get("/api/tasks", token).getBody();
        String created = JsonPath.read(all, "$[0].createdAt");
        var older = get("/api/tasks?before=" + created, token).getBody();
        assertThat(JsonPath.<List<String>>read(older, "$[*].id")).hasSize(1).doesNotContain(second.toString());
    }

    @Test void tasksCursorKeepsSameTimestamp() {
        String token = login();
        for (int i = 0; i < 3; i++) createTask("coding", token);
        db.sql("UPDATE tasks SET created_at = '2026-01-01T00:00:00Z'").update();
        var first = get("/api/tasks?limit=2", token).getBody();
        var rest = get("/api/tasks?before=" + JsonPath.<String>read(first, "$[1].createdAt") + "&beforeId=" + JsonPath.<String>read(first, "$[1].id"), token).getBody();
        var ids = new HashSet<>(JsonPath.<List<String>>read(first, "$[*].id"));
        ids.addAll(JsonPath.<List<String>>read(rest, "$[*].id"));
        assertThat(ids).hasSize(3);
    }
}
