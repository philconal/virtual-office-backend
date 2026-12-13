package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

class AgentTaskApiTest extends IntegrationTest {
    @Autowired TokenService tokens;

    private ResponseEntityHolder create(String agent, String text, String token) {
        return new ResponseEntityHolder(post("/api/agents/" + agent + "/tasks", Map.of("text", text), token));
    }

    private record ResponseEntityHolder(org.springframework.http.ResponseEntity<String> res) {
        HttpStatus status() { return HttpStatus.valueOf(res.getStatusCode().value()); }
        UUID taskId() { return UUID.fromString(JsonPath.read(res.getBody(), "$.taskId")); }
    }

    @Test void listsSeededAgentsIdle() {
        var body = get("/api/agents", login()).getBody();
        assertThat(JsonPath.<List<String>>read(body, "$[*].id")).containsExactly("assistant", "coding", "research", "tracker");
        assertThat(JsonPath.<List<String>>read(body, "$[*].status")).containsOnly("idle");
        assertThat(JsonPath.<String>read(body, "$[0].avatar")).isEqualTo("robot");
    }

    @Test void createTaskQueuesWithSnapshot() {
        var r = create("coding", "Đọc README và tóm tắt", login());
        assertThat(r.status()).isEqualTo(HttpStatus.ACCEPTED);
        UUID id = r.taskId();
        assertThat(db.sql("SELECT status FROM tasks WHERE id = ?").param(id).query(String.class).single()).isEqualTo("queued");
        assertThat(db.sql("SELECT input FROM tasks WHERE id = ?").param(id).query(String.class).single())
                .isEqualTo("Đọc README và tóm tắt");
        var snap = db.sql("SELECT config_snapshot::text FROM agent_executions WHERE task_id = ?").param(id)
                .query(String.class).single();
        assertThat(JsonPath.<String>read(snap, "$.model")).isEqualTo("ollama:qwen3");
        assertThat(JsonPath.<List<String>>read(snap, "$.tools[*].name")).contains("read_file");
        assertThat(JsonPath.<Integer>read(snap, "$.version")).isEqualTo(1);
        assertThat(JsonPath.<String>read(snap, "$.name")).isEqualTo("Coding Agent");
        assertThat(JsonPath.<String>read(snap, "$.systemPrompt")).startsWith("You are the Coding Agent");
        assertThat(JsonPath.<Number>read(snap, "$.temperature").doubleValue()).isEqualTo(0.2);
        assertThat(db.sql("SELECT status FROM agent_executions WHERE task_id = ?").param(id).query(String.class).single())
                .isEqualTo("queued");
    }

    @Test void textLimits() {
        String token = login();
        assertThat(create("coding", "   ", token).status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(create("coding", "ệ".repeat(20000), token).status()).isEqualTo(HttpStatus.ACCEPTED);
        var over = create("coding", "ệ".repeat(20001), token);
        assertThat(over.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(JsonPath.<String>read(over.res().getBody(), "$.error")).isNotBlank();
    }

    @Test void malformedJsonIs400() {
        var res = http().post().uri("/api/agents/coding/tasks").headers(h -> h.setBearerAuth(login()))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body("{").retrieve().toEntity(String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).isNotBlank();
    }

    @Test void unknownAgentIs404() {
        var r = create("nope", "hi", login());
        assertThat(r.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(JsonPath.<String>read(r.res().getBody(), "$.error")).isEqualTo("no agent nope");
    }

    @Test void otherWorkspaceAgentIs404() {
        UUID user = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('u2@example.com', 'x', 'u2') RETURNING id")
                .query(UUID.class).single();
        UUID ws = db.sql("INSERT INTO workspaces (name) VALUES ('ws2') RETURNING id").query(UUID.class).single();
        try {
            db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(ws, user).update();
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, 'coding', 'C2', 'r', 'robot', 'p', 'm', 0.5)""").param(ws).update();
            String t2 = tokens.issue(user).token();
            assertThat(JsonPath.<List<String>>read(get("/api/agents", t2).getBody(), "$[*].name")).containsExactly("C2");
            UUID task2 = create("coding", "workspace two", t2).taskId();
            assertThat(db.sql("SELECT workspace_id FROM tasks WHERE id = ?").param(task2).query(UUID.class).single()).isEqualTo(ws);
            assertThat(create("assistant", "x", t2).status()).isEqualTo(HttpStatus.NOT_FOUND);
            var adminTasks = get("/api/tasks?limit=200", login()).getBody();
            assertThat(JsonPath.<List<String>>read(adminTasks, "$[*].input")).doesNotContain("workspace two");
        } finally {
            db.sql("DELETE FROM workspaces WHERE id = ?").param(ws).update();
            db.sql("DELETE FROM users WHERE id = ?").param(user).update();
        }
    }

    @Test void listsTasksNewestFirst() {
        String token = login();
        create("research", "first-listed", token);
        create("research", "second-listed", token);
        var body = get("/api/tasks?agent=research", token).getBody();
        var inputs = JsonPath.<List<String>>read(body, "$[*].input");
        assertThat(inputs.indexOf("second-listed")).isLessThan(inputs.indexOf("first-listed")).isNotNegative();
        assertThat(JsonPath.<String>read(body, "$[0].agentId")).isEqualTo("research");
        assertThat(JsonPath.<String>read(body, "$[0].status")).isEqualTo("queued");
        assertThat(JsonPath.<String>read(body, "$[0].createdAt")).isNotBlank();

        for (int i = 0; i < 201; i++) create("research", "bulk" + i, token);
        assertThat(JsonPath.<List<?>>read(get("/api/tasks?limit=500", token).getBody(), "$")).hasSize(200);
        assertThat(JsonPath.<List<?>>read(get("/api/tasks?limit=2", token).getBody(), "$")).hasSize(2);
    }
}
