package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.requirement.Tracker;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Trạng thái tổng quát cho agent Tracker (VIRT-70; FR-8.1, FR-8.5). */
class StatusOverviewApiTest extends IntegrationTest {
    /** Mọi khoá overview được phép có (FR-8.1). Thêm khoá = Tracker đọc thêm dữ liệu: phải là trạng thái, không phải nội dung. */
    static final Set<String> ALLOWED = Set.of("teams", "name", "leader", "requirements", "people", "id", "title", "status", "stepNumber",
            "stepCount", "step", "stepType", "meeting", "round", "rounds", "waitingOwnerFor", "partsDone", "partsTotal", "alerts", "agent",
            "availability", "busyUntil");

    @Autowired Tracker tracker;
    @Autowired JsonMapper json;
    String owner;
    UUID ws;
    String teamId;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "status-test"), owner).getBody(), "$.id"));
        for (var a : List.of("slead", "sdev"))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, 'Dev', 'robot', 'p', 'demo', 0.5)""").params(ws, a, "Agent " + a).update();
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", List.of(
                Map.of("id", "as", "type", "assign", "label", "Chia việc", "options", Map.of()),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of()))));
        var team = call(HttpMethod.POST, "/api/teams", Map.of("name", "Core", "leader", "slead", "members", List.of("sdev"),
                "workflowId", JsonPath.read(wf.getBody(), "$.id")));
        assertThat(team.getStatusCode().value()).as(team.getBody()).isEqualTo(201);
        teamId = JsonPath.read(team.getBody(), "$.id");
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name LIKE 'status-test%'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name LIKE 'status-test%')").update();
        db.sql("DELETE FROM workspaces WHERE name LIKE 'status-test%'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body) {
        return exchange(m, path, body, owner, ws);
    }

    /** Execution của một task giao cho {@code slug}, đã được worker {@code w-st} nhận. */
    private UUID running(UUID workspace, String slug) {
        UUID task = UUID.fromString(JsonPath.read(exchange(HttpMethod.POST, "/api/agents/" + slug + "/tasks", Map.of("text", "nhóm Core sao rồi"),
                owner, workspace).getBody(), "$.taskId"));
        return db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-st', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
    }

    private ResponseEntity<String> overview(UUID exec, String worker) {
        return http().get().uri("/internal/status-overview?executionId=" + exec + "&workerId=" + worker)
                .header("X-Internal-Token", "test-internal-token-0123456789abcdef0123").retrieve().toEntity(String.class);
    }

    private static void keys(JsonNode n, Set<String> out) {
        if (n.isObject()) n.properties().forEach(e -> { out.add(e.getKey()); keys(e.getValue(), out); });
        else if (n.isArray()) n.forEach(c -> keys(c, out));
    }

    @Test void overviewHasOnlyStatusKeysAndNoContent() {
        var req = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", teamId, "title", "Ví điện tử", "body", "BÍ MẬT trong body"));
        UUID id = UUID.fromString(JsonPath.read(req.getBody(), "$.id"));
        UUID split = db.sql("SELECT CAST(step_state->>'taskId' AS uuid) FROM requirements WHERE id = ?").param(id).query(UUID.class).single();
        UUID exec = db.sql("UPDATE agent_executions SET status = 'running', worker_id = 'w-st', claimed_at = now(), attempts = 1 WHERE task_id = ? RETURNING id")
                .param(split).query(UUID.class).single();
        postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-st", "type", "TASK_COMPLETED", "payload", Map.of("result", """
                {"parts": [{"title": "API", "details": "CHI TIẾT", "role": null, "agent": "sdev", "dueInHours": 1, "needsPerson": false},
                           {"title": "UI", "details": "", "role": null, "agent": "sdev", "dueInHours": 1, "needsPerson": false}]}""")));
        UUID part = db.sql("SELECT task_id FROM requirement_parts WHERE requirement_id = ? AND title = 'API'").param(id).query(UUID.class).single();
        UUID partExec = db.sql("UPDATE agent_executions SET status = 'running', worker_id = 'w-st', claimed_at = now(), attempts = 1 WHERE task_id = ? RETURNING id")
                .param(part).query(UUID.class).single();
        postInternal("/internal/executions/" + partExec + "/events", Map.of("workerId", "w-st", "type", "TASK_COMPLETED",
                "payload", Map.of("result", "KẾT QUẢ phần API")));
        db.sql("UPDATE requirement_parts SET due_at = now() - interval '1 minute' WHERE requirement_id = ? AND title = 'UI'").param(id).update();
        tracker.scan();

        var res = overview(running(ws, "tracker"), "w-st");
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        var found = new HashSet<String>();
        keys(json.readTree(res.getBody()), found);
        assertThat(ALLOWED).containsAll(found);
        assertThat(res.getBody()).doesNotContain("BÍ MẬT", "CHI TIẾT", "KẾT QUẢ");
        String item = "$.teams[?(@.name == 'Core')].requirements[0]";
        assertThat(JsonPath.<List<Object>>read(res.getBody(), item + ".step")).containsExactly("Chia việc");
        assertThat(JsonPath.<List<Object>>read(res.getBody(), item + ".partsDone")).containsExactly(1);
        assertThat(JsonPath.<List<Object>>read(res.getBody(), item + ".partsTotal")).containsExactly(2);
        assertThat(JsonPath.<List<Object>>read(res.getBody(), item + ".alerts[0]")).containsExactly("Phần việc quá hạn");
    }

    @Test void onlyARunningExecutionWithTheToolReadsItsOwnWorkspace() {
        assertThat(overview(running(ws, "sdev"), "w-st").getStatusCode().value()).isEqualTo(403); // agent không có tool
        UUID exec = running(ws, "tracker");
        assertThat(overview(exec, "w-other").getStatusCode().value()).isEqualTo(403);
        UUID other = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "status-test-2"), owner).getBody(), "$.id"));
        var res = overview(running(other, "tracker"), "w-st");
        assertThat(JsonPath.<List<String>>read(res.getBody(), "$.teams[*].name")).doesNotContain("Core");
    }

    @Test void trackerIsSeededWithOnlyTheStatusTool() {
        var agent = call(HttpMethod.GET, "/api/agents/tracker", null);
        assertThat(agent.getStatusCode().value()).as(agent.getBody()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(agent.getBody(), "$.tools[*].name")).containsExactly("status_overview");
        assertThat(JsonPath.<String>read(agent.getBody(), "$.avatar")).isEqualTo("robot");
    }
}
