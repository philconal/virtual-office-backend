package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.agent.Agents;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.task.Tasks;
import com.virtualoffice.team.Teams;
import com.virtualoffice.workflow.Workflows;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

class TeamApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    @Autowired Tasks tasks;
    @Autowired Agents agents;
    @Autowired Workflows workflows;
    String owner, member;
    UUID ws, ownerId;
    String workflowId;

    // Workspace và agent riêng (vai trò ngắn để khớp nhãn roles), không phụ thuộc dữ liệu test khác dùng chung Postgres.
    @BeforeEach void setUp() {
        clean();
        owner = login();
        ownerId = db.sql("SELECT id FROM users WHERE email = 'admin@example.com'").query(UUID.class).single();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "team-test"), owner).getBody(), "$.id"));
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('team-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        for (var a : List.of(List.of("lead", "Lead"), List.of("lead2", "Lead"), List.of("dev", "Dev"), List.of("qa", "qa"), List.of("gone", "QA")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        db.sql("UPDATE agents SET archived_at = now() WHERE workspace_id = ? AND slug = 'gone'").param(ws).update();
        workflowId = workflow(List.of(step("m", "meeting", Map.of("roles", List.of("QA"))), step("p", "plan", Map.of()),
                step("r", "report", Map.of())));
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'team-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'team-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'team-test'").update();
        db.sql("DELETE FROM users WHERE email = 'team-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    private static Map<String, Object> step(String id, String type, Map<String, Object> options) {
        return Map.of("id", id, "type", type, "label", "Bước " + id, "options", options);
    }

    private String workflow(List<Map<String, Object>> steps) {
        var res = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", steps), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private Map<String, Object> team(String name, String leader, List<String> members, String wf) {
        var m = new HashMap<String, Object>();
        m.put("name", name);
        m.put("leader", leader);
        m.put("members", members);
        m.put("workflowId", wf);
        return m;
    }

    private String create(String name, String leader, List<String> members) {
        var res = call(HttpMethod.POST, "/api/teams", team(name, leader, members, workflowId), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private String snapshot(String slug) {
        UUID task = tasks.create(ws, ownerId, slug, "x");
        return db.sql("SELECT config_snapshot::text FROM agent_executions WHERE task_id = ?").param(task).query(String.class).single();
    }

    @Test void agentCanBeInTwoTeamsAndLeaderNeedNotBeMember() {
        String a = create("Alpha", "lead", List.of("dev", "qa"));
        String b = create("Beta", "lead2", List.of("qa", "dev", "qa"));
        var list = call(HttpMethod.GET, "/api/teams", null, owner).getBody();
        assertThat(JsonPath.<List<String>>read(list, "$[*].id")).containsExactly(a, b);
        assertThat(JsonPath.<List<String>>read(list, "$[0].members")).containsExactly("dev", "qa");
        assertThat(JsonPath.<List<String>>read(list, "$[1].members")).containsExactly("dev", "qa");
        assertThat(JsonPath.<String>read(list, "$[0].leader")).isEqualTo("lead");

        var put = call(HttpMethod.PUT, "/api/teams/" + a, team("Alpha 2", "dev", List.of("qa"), workflowId), owner);
        assertThat(put.getStatusCode().value()).as(put.getBody()).isEqualTo(200);
        assertThat(JsonPath.<String>read(put.getBody(), "$.leader")).isEqualTo("dev");
        assertThat(JsonPath.<List<String>>read(put.getBody(), "$.members")).containsExactly("qa");
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/teams/" + b, null, owner).getBody(), "$.members"))
                .containsExactly("dev", "qa");
    }

    @Test void invalidReferencesReturn400() {
        String otherWs = JsonPath.read(post("/api/workspaces", Map.of("name", "team-test"), owner).getBody(), "$.id");
        String foreignWf = JsonPath.read(exchange(HttpMethod.GET, "/api/workflows", null, owner, otherWs).getBody(), "$[0].id");
        String archivedWf = workflow(List.of(step("p", "plan", Map.of())));
        assertThat(call(HttpMethod.DELETE, "/api/workflows/" + archivedWf, null, owner).getStatusCode().value()).isEqualTo(204);
        for (var body : List.of(team("X", "nope", List.of("qa"), workflowId), team("X", null, List.of("qa"), workflowId),
                team("X", "lead", List.of("gone"), workflowId), team("X", "lead", List.of("qa"), foreignWf),
                team("X", "lead", List.of("qa"), archivedWf), team("X", "lead", List.of("qa"), null), team(" ", "lead", List.of("qa"), workflowId)))
            assertThat(call(HttpMethod.POST, "/api/teams", body, owner).getStatusCode().value()).as(body.toString()).isEqualTo(400);
        assertThat(JsonPath.<List<?>>read(call(HttpMethod.GET, "/api/teams", null, owner).getBody(), "$")).isEmpty();
    }

    @Test void unstaffableWorkflowReturns400WithStep() {
        var res = call(HttpMethod.POST, "/api/teams", team("X", "lead", List.of("dev"), workflowId), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(400);
        assertThat(JsonPath.<Integer>read(res.getBody(), "$.stepIndex")).isZero();
        assertThat(JsonPath.<String>read(res.getBody(), "$.stepId")).isEqualTo("m");
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).contains("QA");

        String assign = workflow(List.of(step("p", "plan", Map.of()), step("a", "assign", Map.of())));
        res = call(HttpMethod.POST, "/api/teams", team("X", "lead", List.of(), assign), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(400);
        assertThat(JsonPath.<String>read(res.getBody(), "$.stepId")).isEqualTo("a");
        // Quy trình không có bước cần thành viên: nhóm chỉ có leader vẫn hợp lệ.
        String solo = workflow(List.of(step("p", "plan", Map.of()), step("r", "report", Map.of())));
        assertThat(call(HttpMethod.POST, "/api/teams", team("Solo", "lead", List.of(), solo), owner).getStatusCode().value()).isEqualTo(201);
    }

    @Test void archivingWorkflowInUseReturns409() {
        String id = create("Alpha", "lead", List.of("qa"));
        var res = call(HttpMethod.DELETE, "/api/workflows/" + workflowId, null, owner);
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).contains("Alpha");
        assertThat(call(HttpMethod.DELETE, "/api/teams/" + id, null, owner).getStatusCode().value()).isEqualTo(204);
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/teams", null, owner).getBody(), "$[*].id")).doesNotContain(id);
        assertThat(call(HttpMethod.DELETE, "/api/workflows/" + workflowId, null, owner).getStatusCode().value()).isEqualTo(204);
    }

    // Bảng requirements chưa có (VIRT-57): ghi đè đúng hàm kiểm để chứng minh archive trả 409 và không lưu trữ.
    @Test void archivingTeamWithRunningRequirementsReturns409() {
        UUID id = UUID.fromString(create("Alpha", "lead", List.of("qa")));
        var busy = new Teams(db, agents, workflows) {
            @Override public boolean hasRunningRequirements(UUID teamId) {
                return true;
            }
        };
        assertThatThrownBy(() -> busy.archive(ws, id)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        assertThat(db.sql("SELECT archived_at IS NULL FROM teams WHERE id = ?").param(id).query(Boolean.class).single()).isTrue();
    }

    @Test void rosterInLeaderSnapshotOnly() {
        String a = create("Alpha", "lead", List.of("qa", "dev"));
        String snap = snapshot("lead");
        assertThat(JsonPath.<String>read(snap, "$.teams[0].name")).isEqualTo("Alpha");
        assertThat(JsonPath.<List<String>>read(snap, "$.teams[0].roster[*].slug")).containsExactly("dev", "qa");
        assertThat(JsonPath.<List<String>>read(snap, "$.teams[0].roster[*].role")).containsExactly("Dev", "qa");
        assertThat(JsonPath.<List<String>>read(snap, "$.teams[0].roster[*].name")).containsExactly("Agent dev", "Agent qa");
        assertThat(snap).contains("\"personStatus\": null");
        // Thành viên không phải leader: snapshot không có khoá teams, các khoá cũ giữ nguyên.
        String dev = snapshot("dev");
        assertThat(dev).doesNotContain("\"teams\"").contains("\"delegates\"");
        assertThat(call(HttpMethod.DELETE, "/api/teams/" + a, null, owner).getStatusCode().value()).isEqualTo(204);
        assertThat(snapshot("lead")).doesNotContain("\"teams\"");
    }

    @Test void memberGets403() {
        String id = create("Alpha", "lead", List.of("qa"));
        var body = team("X", "lead", List.of("qa"), workflowId);
        for (var res : List.of(call(HttpMethod.GET, "/api/teams", null, member),
                call(HttpMethod.GET, "/api/teams/" + id, null, member),
                call(HttpMethod.POST, "/api/teams", body, member),
                call(HttpMethod.PUT, "/api/teams/" + id, body, member),
                call(HttpMethod.DELETE, "/api/teams/" + id, null, member)))
            assertThat(res.getStatusCode().value()).isEqualTo(403);
    }
}
