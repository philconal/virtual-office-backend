package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

/** Chia việc, làm việc song song, review (VIRT-67; FR-7.1–7.4). Task được hoàn thành qua endpoint worker thật. */
class PartsApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    String owner, member;
    UUID ws;
    String teamId;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "parts-test"), owner).getBody(), "$.id"));
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('parts-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        for (var a : List.of(List.of("klead", "Lead"), List.of("kdev1", "Dev"), List.of("kdev2", "Dev"), List.of("kqa", "QA")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        var steps = List.of(
                Map.of("id", "as", "type", "assign", "label", "Chia việc", "options", Map.of("deadlineHours", 4)),
                Map.of("id", "qa", "type", "review", "label", "QA", "options", Map.of("roles", List.of("QA"))),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of()));
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", steps), owner);
        assertThat(wf.getStatusCode().value()).as(wf.getBody()).isEqualTo(201);
        var res = call(HttpMethod.POST, "/api/teams", Map.of("name", "Core", "leader", "klead", "members", List.of("kdev1", "kdev2", "kqa"),
                "workflowId", JsonPath.read(wf.getBody(), "$.id")), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        teamId = JsonPath.read(res.getBody(), "$.id");
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'parts-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'parts-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'parts-test'").update();
        db.sql("DELETE FROM users WHERE email = 'parts-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    private UUID requirement() {
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", teamId, "title", "Ví điện tử", "body", "Thêm ví"), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    /** Task chưa xong của yêu cầu: slug người nhận → task id. */
    private Map<String, UUID> live(UUID req) {
        var out = new java.util.TreeMap<String, UUID>();
        db.sql("SELECT a.slug, t.id FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE t.requirement_id = ? AND t.finished_at IS NULL")
                .param(req).query((rs, n) -> out.put(rs.getString(1), rs.getObject(2, UUID.class))).list();
        return out;
    }

    private String schemaOf(UUID task) {
        return db.sql("SELECT config_snapshot->>'outputSchema' FROM agent_executions WHERE task_id = ?").param(task).query(String.class)
                .optional().orElse(null);
    }

    private String input(UUID task) {
        return db.sql("SELECT input FROM tasks WHERE id = ?").param(task).query(String.class).single();
    }

    private void finish(UUID task, String type, Map<String, Object> payload) {
        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-parts', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        var res = postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-parts", "type", type, "payload", payload));
        assertThat(res.getStatusCode().value()).isEqualTo(202);
    }

    private void complete(UUID task, String result) {
        finish(task, "TASK_COMPLETED", Map.of("result", result));
    }

    private String detail(UUID id) {
        return call(HttpMethod.GET, "/api/requirements/" + id, null, owner).getBody();
    }

    private long events(String type) {
        return db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = ?").params(ws, type).query(Long.class).single();
    }

    private static final String SPLIT = """
            {"parts": [
              {"title": "API ví", "details": "REST", "role": "Dev", "agent": null, "dueInHours": 2, "needsPerson": false},
              {"title": "Màn hình ví", "details": "UI", "role": "dev", "agent": null, "dueInHours": 2, "needsPerson": false},
              {"title": "Tài liệu", "details": "", "role": null, "agent": "klead", "dueInHours": 1, "needsPerson": false}]}""";

    @Test void partsRunInParallelThenQaReviewsAndPasses() {
        UUID id = requirement();
        UUID splitTask = live(id).get("klead");
        assertThat(schemaOf(splitTask)).isEqualTo("split");
        assertThat(input(splitTask)).contains("kdev1: Dev", "kqa: QA", "klead: leader");
        complete(splitTask, SPLIT);

        // Hai phần cùng vai trò Dev đi tới hai người khác nhau, chạy song song; task phần việc là task thường (không schema).
        var parts = live(id);
        assertThat(parts.keySet()).containsExactly("kdev1", "kdev2", "klead");
        assertThat(schemaOf(parts.get("kdev1"))).isNull();
        assertThat(input(parts.get("kdev1"))).contains("Phần việc của bạn: ", "Hạn: 2 giờ");
        var list = call(HttpMethod.GET, "/api/requirements/" + id + "/parts", null, member);
        assertThat(list.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(list.getBody(), "$[*].status")).containsOnly("running");
        OffsetDateTime due = OffsetDateTime.parse(JsonPath.read(list.getBody(), "$[?(@.title == 'API ví')].dueAt").toString().replaceAll("[\\[\\]\"]", ""));
        assertThat(Duration.between(OffsetDateTime.now(), due).toMinutes()).isBetween(110L, 121L);
        assertThat(events("PART_ASSIGNED")).isEqualTo(3);

        complete(parts.get("kdev1"), "Xong API ví");
        complete(parts.get("kdev2"), "Xong màn hình");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isZero(); // còn một phần chạy
        complete(parts.get("klead"), "Xong tài liệu");
        assertThat(events("PART_FINISHED")).isEqualTo(3);
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/parts", null, owner).getBody(), "$[*].result"))
                .contains("Xong API ví");

        // Review: QA nhận task review thấy kết quả các phần.
        UUID review = live(id).get("kqa");
        assertThat(schemaOf(review)).isEqualTo("review");
        assertThat(input(review)).contains("Xong API ví", "Xong màn hình");
        complete(review, "{\"passed\": true, \"issues\": []}");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isEqualTo(2);
    }

    @Test void reviewIssuesGoBackToTheLeaderWhoReworksThenAccepts() {
        UUID id = requirement();
        complete(live(id).get("klead"), "{\"parts\": [{\"title\": \"API\", \"details\": \"\", \"role\": null, \"agent\": \"kdev1\", \"dueInHours\": 2, \"needsPerson\": false}]}");
        complete(live(id).get("kdev1"), "Xong API");
        complete(live(id).get("kqa"), "{\"passed\": false, \"issues\": [\"Thiếu test\"]}");

        UUID decision = live(id).get("klead");
        assertThat(schemaOf(decision)).isEqualTo("split");
        assertThat(input(decision)).contains("Cần xử lý", "Thiếu test", "parts rỗng để chấp nhận");
        complete(decision, "{\"parts\": [{\"title\": \"Viết test\", \"details\": \"\", \"role\": null, \"agent\": \"kdev2\", \"dueInHours\": 1, \"needsPerson\": false}]}");
        complete(live(id).get("kdev2"), "Đã thêm test");

        // Vòng review 2 vẫn chưa đạt; leader chấp nhận kết quả (parts rỗng) → đi tiếp.
        UUID review2 = live(id).get("kqa");
        assertThat(input(review2)).contains("Đã thêm test");
        complete(review2, "{\"passed\": false, \"issues\": [\"Thiếu log\"]}");
        complete(live(id).get("klead"), "{\"parts\": []}");
        String d = detail(id);
        assertThat(JsonPath.<Integer>read(d, "$.stepIndex")).isEqualTo(2);
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null, owner).getBody(), "$[*].text"))
                .anySatisfy(t -> assertThat(t).contains("Thiếu log")).contains("Leader chấp nhận kết quả hiện tại sau review");
    }

    @Test void aFailedPartHoldsTheStepForTheTracker() {
        UUID id = requirement();
        complete(live(id).get("klead"), SPLIT);
        var parts = live(id);
        complete(parts.get("kdev1"), "Xong");
        finish(parts.get("kdev2"), "TASK_FAILED", Map.of("error", "model lỗi"));
        complete(parts.get("klead"), "Xong");
        // Không chặn, không tự giao lại (D5): đứng ở bước chia việc chờ leader quyết qua cảnh báo tracker (VIRT-69).
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("active");
        assertThat(JsonPath.<Integer>read(d, "$.stepIndex")).isZero();
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/parts", null, owner).getBody(), "$[*].status"))
                .containsExactlyInAnyOrder("done", "failed", "done");
    }

    @Test void anUnknownAssigneeBlocksBeforeAnyPartIsCreated() {
        UUID id = requirement();
        complete(live(id).get("klead"), """
                {"parts": [{"title": "A", "details": "", "role": "Dev", "agent": null, "dueInHours": 1, "needsPerson": false},
                           {"title": "B", "details": "", "role": "Designer", "agent": "ghost", "dueInHours": 1, "needsPerson": false}]}""");
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("blocked");
        assertThat(JsonPath.<String>read(d, "$.history[-1].reason")).contains("\"B\"", "ghost");
        assertThat(db.sql("SELECT count(*) FROM requirement_parts WHERE requirement_id = ?").param(id).query(Long.class).single()).isZero();
    }

    @Test void cancellingCancelsRunningParts() {
        UUID id = requirement();
        complete(live(id).get("klead"), SPLIT);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + id + "/cancel", null, owner).getStatusCode().value()).isEqualTo(200);
        assertThat(db.sql("SELECT DISTINCT status FROM requirement_parts WHERE requirement_id = ?").param(id).query(String.class).list())
                .containsExactly("cancelled");
        assertThat(live(id)).isEmpty();
    }
}
