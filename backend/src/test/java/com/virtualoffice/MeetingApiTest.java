package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

class MeetingApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    String owner, member;
    UUID ws;
    String workflowId, teamId;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "meet-test"), owner).getBody(), "$.id"));
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('meet-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        for (var a : List.of(List.of("mlead", "Lead"), List.of("mdev", "Dev"), List.of("mqa", "QA")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", List.of(
                meeting(Map.of()), Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of()))), owner);
        assertThat(wf.getStatusCode().value()).as(wf.getBody()).isEqualTo(201);
        workflowId = JsonPath.read(wf.getBody(), "$.id");
        var team = call(HttpMethod.POST, "/api/teams",
                Map.of("name", "T", "leader", "mlead", "members", List.of("mdev", "mqa"), "workflowId", workflowId), owner);
        assertThat(team.getStatusCode().value()).as(team.getBody()).isEqualTo(201);
        teamId = JsonPath.read(team.getBody(), "$.id");
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'meet-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'meet-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'meet-test'").update();
        db.sql("DELETE FROM users WHERE email = 'meet-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    private static Map<String, Object> meeting(Map<String, Object> extra) {
        var options = new java.util.HashMap<String, Object>(Map.of("roundsDefault", 1, "roundsMax", 2));
        options.putAll(extra);
        return Map.of("id", "m", "type", "meeting", "label", "Họp", "options", options);
    }

    // Bước cuối là noop (như RequirementApiTest): thấy rõ yêu cầu đi tiếp sau họp. noop không qua được API nên ghi thẳng phiên bản mới.
    private void pinSteps(Map<String, Object> meetingStep) {
        String steps = JsonPath.parse(List.of(meetingStep, Map.of("id", "n", "type", "noop", "label", "Sau họp", "options", Map.of()))).jsonString();
        int next = db.sql("SELECT max(version) + 1 FROM workflow_versions WHERE workflow_id = ?").param(UUID.fromString(workflowId))
                .query(Integer.class).single();
        db.sql("INSERT INTO workflow_versions (workflow_id, version, steps) VALUES (?, ?, CAST(? AS jsonb))")
                .params(UUID.fromString(workflowId), next, steps).update();
    }

    private UUID requirement() {
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", teamId, "title", "Làm trang đăng nhập", "body", "Chi tiết"), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private UUID meetingOf(UUID req) {
        return db.sql("SELECT id FROM meetings WHERE requirement_id = ?").param(req).query(UUID.class).single();
    }

    private UUID liveTask(UUID req) {
        return db.sql("SELECT id FROM tasks WHERE requirement_id = ? AND finished_at IS NULL").param(req).query(UUID.class).single();
    }

    private String agentOf(UUID task) {
        return db.sql("SELECT a.slug FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE t.id = ?").param(task).query(String.class).single();
    }

    private String schemaOf(UUID task) {
        return db.sql("SELECT config_snapshot->>'outputSchema' FROM agent_executions WHERE task_id = ?").param(task).query(String.class).single();
    }

    private String inputOf(UUID task) {
        return db.sql("SELECT input FROM tasks WHERE id = ?").param(task).query(String.class).single();
    }

    private String status(UUID meeting) {
        return db.sql("SELECT status FROM meetings WHERE id = ?").param(meeting).query(String.class).single();
    }

    private int agentTurns(UUID meeting) {
        return db.sql("SELECT count(*) FROM meeting_turns WHERE meeting_id = ? AND speaker_agent_id IS NOT NULL").param(meeting)
                .query(Integer.class).single();
    }

    private String requirementDetail(UUID req) {
        return call(HttpMethod.GET, "/api/requirements/" + req, null, owner).getBody();
    }

    // Giả lập worker như RequirementApiTest: nhận việc bằng cách ghi thẳng, báo kết quả qua endpoint thật.
    private void complete(UUID task, Object result) {
        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-meet', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        var res = postInternal("/internal/executions/" + exec + "/events",
                Map.of("workerId", "w-meet", "type", "TASK_COMPLETED", "payload", Map.of("result", result)));
        assertThat(res.getStatusCode().value()).isEqualTo(202);
    }

    /** Lượt agent đang chờ phải là của {@code slug}; trả lời rồi trả về task đó. */
    private UUID speak(UUID req, String slug, String text) {
        UUID task = liveTask(req);
        assertThat(agentOf(task)).isEqualTo(slug);
        assertThat(schemaOf(task)).isEqualTo("meeting_turn");
        complete(task, Map.of("text", text));
        return task;
    }

    private void close(UUID req, boolean needMoreRounds) {
        UUID task = liveTask(req);
        assertThat(agentOf(task)).isEqualTo("mlead");
        assertThat(schemaOf(task)).isEqualTo("meeting_close");
        complete(task, Map.of("summary", "Tóm tắt", "decisions", List.of("Quyết định 1"), "needMoreRounds", needMoreRounds));
    }

    private int events(String type) {
        return db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = ?").params(ws, type).query(Integer.class).single();
    }

    @Test void roundsRunInOrderWithOwnerTurnAndStopAtRoundsMax() {
        pinSteps(meeting(Map.of()));
        UUID req = requirement();
        UUID m = meetingOf(req);
        String detail = call(HttpMethod.GET, "/api/meetings/" + m, null, owner).getBody();
        assertThat(JsonPath.<List<String>>read(detail, "$.participants")).containsExactly("mlead", "mdev", "mqa");
        assertThat(JsonPath.<String>read(detail, "$.agenda")).contains("Làm trang đăng nhập");
        assertThat(JsonPath.<String>read(detail, "$.status")).isEqualTo("running");
        assertThat(events("MEETING_STARTED")).isEqualTo(1);

        speak(req, "mlead", "Leader mở đầu");
        var said = call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "  Owner muốn thêm đăng nhập Google  "), owner);
        assertThat(said.getStatusCode().value()).as(said.getBody()).isEqualTo(201);
        assertThat(JsonPath.<String>read(said.getBody(), "$.text")).isEqualTo("Owner muốn thêm đăng nhập Google");
        assertThat(db.sql("SELECT text FROM requirement_messages WHERE requirement_id = ? AND author_user_id IS NOT NULL").param(req)
                .query(String.class).list()).containsExactly("Trong cuộc họp: Owner muốn thêm đăng nhập Google");
        // Lượt kế (đã tạo trước khi owner nói) không thấy; lượt sau nữa phải thấy cả lời leader lẫn lời owner.
        speak(req, "mdev", "Dev đồng ý");
        String next = inputOf(liveTask(req));
        assertThat(next).contains("Leader mở đầu", "Owner muốn thêm đăng nhập Google", "Owner ", "Dev đồng ý", "<transcript", "</transcript>");
        speak(req, "mqa", "QA lo test");

        // Hết roundsDefault (1): leader đóng họp; lúc này owner không nói chen được.
        assertThat(status(m)).isEqualTo("closing");
        assertThat(call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "muộn rồi"), owner).getStatusCode().value()).isEqualTo(409);
        close(req, true);
        assertThat(status(m)).isEqualTo("running");
        assertThat(db.sql("SELECT round FROM meetings WHERE id = ?").param(m).query(Integer.class).single()).isEqualTo(2);
        speak(req, "mlead", "Vòng 2 leader");
        speak(req, "mdev", "Vòng 2 dev");
        speak(req, "mqa", "Vòng 2 qa");
        // Đã tới roundsMax (2): xin thêm vòng cũng kết thúc.
        close(req, true);
        assertThat(status(m)).isEqualTo("ended");
        assertThat(agentTurns(m)).isEqualTo(6).isLessThanOrEqualTo(3 * 2);
        detail = call(HttpMethod.GET, "/api/meetings/" + m, null, owner).getBody();
        assertThat(JsonPath.<String>read(detail, "$.summary")).isEqualTo("Tóm tắt");
        assertThat(JsonPath.<List<String>>read(detail, "$.decisions")).containsExactly("Quyết định 1");
        assertThat(JsonPath.<List<Integer>>read(detail, "$.turns[*].seq")).containsExactly(1, 2, 3, 4, 5, 6, 7);
        assertThat(JsonPath.<List<String>>read(detail, "$.turns[*].speaker")).containsExactly("mlead", null, "mdev", "mqa", "mlead", "mdev", "mqa");
        assertThat(events("MEETING_TURN")).isEqualTo(7);
        assertThat(events("MEETING_ENDED")).isEqualTo(1);

        // Yêu cầu sang bước sau họp.
        assertThat(JsonPath.<Integer>read(requirementDetail(req), "$.stepIndex")).isEqualTo(1);
        assertThat(schemaOf(liveTask(req))).isEqualTo("noop");
        assertThat(call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "xong rồi"), owner).getStatusCode().value()).isEqualTo(409);
    }

    @Test void rolesPickOnlyMatchingMembers() {
        pinSteps(meeting(Map.of("roles", List.of("qa"), "agendaHint", "Kế hoạch test")));
        UUID req = requirement();
        String detail = call(HttpMethod.GET, "/api/meetings/" + meetingOf(req), null, owner).getBody();
        assertThat(JsonPath.<List<String>>read(detail, "$.participants")).containsExactly("mlead", "mqa");
        assertThat(JsonPath.<String>read(detail, "$.agenda")).isEqualTo("Kế hoạch test");
        speak(req, "mlead", "Leader");
        speak(req, "mqa", "QA");
        assertThat(schemaOf(liveTask(req))).isEqualTo("meeting_close");
    }

    @Test void cancellingTheRequirementCancelsTheMeetingAndPendingTurn() {
        pinSteps(meeting(Map.of()));
        UUID req = requirement();
        UUID m = meetingOf(req);
        speak(req, "mlead", "Leader");
        UUID pending = liveTask(req);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + req + "/cancel", null, owner).getStatusCode().value()).isEqualTo(200);
        assertThat(status(m)).isEqualTo("cancelled");
        assertThat(db.sql("SELECT ended_at IS NOT NULL FROM meetings WHERE id = ?").param(m).query(Boolean.class).single()).isTrue();
        assertThat(db.sql("SELECT status FROM tasks WHERE id = ?").param(pending).query(String.class).single()).isEqualTo("cancelled");
        assertThat(db.sql("SELECT payload->>'status' FROM workspace_events WHERE workspace_id = ? AND type = 'MEETING_ENDED'")
                .param(ws).query(String.class).single()).isEqualTo("cancelled");
        assertThat(call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "còn ai không"), owner).getStatusCode().value()).isEqualTo(409);
    }

    @Test void turnCapBlocksInsteadOfCreatingMoreTasks() {
        pinSteps(meeting(Map.of()));
        UUID req = requirement();
        UUID m = meetingOf(req);
        // Lượt "lọt" từ đâu đó (vd sửa tay DB): đã có 5 lượt agent, lượt của leader là thứ 6 = 3 người × roundsMax 2.
        UUID dev = db.sql("SELECT id FROM agents WHERE workspace_id = ? AND slug = 'mdev'").param(ws).query(UUID.class).single();
        for (int i = 1; i <= 5; i++)
            db.sql("INSERT INTO meeting_turns (meeting_id, round, seq, speaker_agent_id, text) VALUES (?, 2, ?, ?, 'x')")
                    .params(m, 100 + i, dev).update();
        speak(req, "mlead", "Leader");
        assertThat(JsonPath.<String>read(requirementDetail(req), "$.status")).isEqualTo("blocked");
        assertThat(JsonPath.<String>read(requirementDetail(req), "$.history[-1].reason")).contains("trần 6 lượt");
        assertThat(db.sql("SELECT count(*) FROM tasks WHERE requirement_id = ?").param(req).query(Integer.class).single()).isEqualTo(1);
    }

    @Test void memberWatchesButCannotSpeak() {
        pinSteps(meeting(Map.of()));
        UUID req = requirement();
        UUID m = meetingOf(req);
        assertThat(call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "cho tôi nói"), member).getStatusCode().value()).isEqualTo(403);
        assertThat(call(HttpMethod.GET, "/api/meetings/" + m, null, member).getStatusCode().value()).isEqualTo(200);
        var list = call(HttpMethod.GET, "/api/requirements/" + req + "/meetings", null, member);
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[*].id")).containsExactly(m.toString());
        assertThat(call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", " "), owner).getStatusCode().value()).isEqualTo(400);
        assertThat(call(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "x".repeat(2001)), owner).getStatusCode().value()).isEqualTo(400);
        // Workspace khác: không thấy.
        String other = JsonPath.read(post("/api/workspaces", Map.of("name", "meet-test"), owner).getBody(), "$.id");
        assertThat(exchange(HttpMethod.GET, "/api/meetings/" + m, null, owner, other).getStatusCode().value()).isEqualTo(404);
        assertThat(exchange(HttpMethod.POST, "/api/meetings/" + m + "/turns", Map.of("text", "hi"), owner, other).getStatusCode().value()).isEqualTo(404);
        assertThat(exchange(HttpMethod.GET, "/api/requirements/" + req + "/meetings", null, owner, other).getStatusCode().value()).isEqualTo(404);
    }
}
