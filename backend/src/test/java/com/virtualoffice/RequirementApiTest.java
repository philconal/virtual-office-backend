package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.requirement.RequirementEngine;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

class RequirementApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    @Autowired RequirementEngine engine;
    String owner, member;
    UUID ws;
    String workflowId, teamId;

    private static final String NOOP_STEPS = """
            [{"id": "a", "type": "noop", "label": "Bước A", "options": {}}, {"id": "b", "type": "noop", "label": "Bước B", "options": {}}]""";

    // Workspace, user và agent riêng, không dựa vào dữ liệu của test khác trên Postgres dùng chung.
    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "req-test"), owner).getBody(), "$.id"));
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('req-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        for (var a : List.of(List.of("rlead", "Lead"), List.of("rdev", "Dev")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        workflowId = workflow(List.of(step("p", "plan"), step("r", "report")));
        teamId = team(workflowId);
        // "noop" không có trong menu bước nên API không lưu được: ghi thẳng phiên bản 2 (mới nhất) như cách duy nhất có quy trình noop.
        db.sql("INSERT INTO workflow_versions (workflow_id, version, steps) VALUES (?, 2, CAST(? AS jsonb))")
                .params(UUID.fromString(workflowId), NOOP_STEPS).update();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'req-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'req-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'req-test'").update();
        db.sql("DELETE FROM users WHERE email = 'req-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    private static Map<String, Object> step(String id, String type) {
        return Map.of("id", id, "type", type, "label", "Bước " + id, "options", Map.of());
    }

    private String workflow(List<Map<String, Object>> steps) {
        var res = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", steps), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private String team(String wf) {
        var res = call(HttpMethod.POST, "/api/teams", Map.of("name", "T", "leader", "rlead", "members", List.of("rdev"), "workflowId", wf), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private ResponseEntity<String> create(String team, String token) {
        return call(HttpMethod.POST, "/api/requirements", Map.of("teamId", team, "title", "Làm trang đăng nhập", "body", "Chi tiết"), token);
    }

    private UUID requirement(String token) {
        var res = create(teamId, token);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private String detail(UUID id) {
        var res = call(HttpMethod.GET, "/api/requirements/" + id, null, owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private List<UUID> tasks(UUID req) {
        return db.sql("SELECT id FROM tasks WHERE requirement_id = ? ORDER BY created_at, id").param(req).query(UUID.class).list();
    }

    private UUID liveTask(UUID req) {
        return db.sql("SELECT id FROM tasks WHERE requirement_id = ? AND finished_at IS NULL").param(req).query(UUID.class).single();
    }

    // Giả lập worker: nhận việc (ghi thẳng, vì claim lấy execution cũ nhất toàn hệ thống) rồi báo kết quả qua endpoint thật.
    private UUID claim(UUID task) {
        return db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-req', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
    }

    private ResponseEntity<String> report(UUID exec, String type, Map<String, Object> payload) {
        return postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-req", "type", type, "payload", payload));
    }

    private void complete(UUID task, Object result) {
        assertThat(report(claim(task), "TASK_COMPLETED", Map.of("result", result)).getStatusCode().value()).isEqualTo(202);
    }

    // "Bộ máy sập": task xong trong DB nhưng không có ai nghe (không qua ExecutionQueue, không có sự kiện TaskFinished).
    private void completeWhileEngineDown(UUID task, String result) {
        db.sql("UPDATE agent_executions SET status = 'completed', finished_at = now() WHERE task_id = ?").param(task).update();
        db.sql("UPDATE tasks SET status = 'completed', result = ?, finished_at = now() WHERE id = ?").params(result, task).update();
    }

    private List<String> history(UUID id) {
        return JsonPath.read(detail(id), "$.history[*].event");
    }

    private List<String> events() {
        return db.sql("SELECT type || ':' || (payload->>'status') || ':' || (payload->>'stepIndex') FROM workspace_events "
                + "WHERE workspace_id = ? AND type LIKE 'REQUIREMENT_%' ORDER BY id").param(ws).query(String.class).list();
    }

    @Test void walksTwoNoopStepsToDone() {
        UUID id = requirement(owner);
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("active");
        assertThat(JsonPath.<Integer>read(d, "$.stepIndex")).isZero();
        assertThat(JsonPath.<List<String>>read(d, "$.steps[*].type")).containsExactly("noop", "noop");
        UUID first = liveTask(id);
        String snap = db.sql("SELECT config_snapshot::text FROM agent_executions WHERE task_id = ?").param(first).query(String.class).single();
        assertThat(JsonPath.<String>read(snap, "$.outputSchema")).isEqualTo("noop");
        assertThat(db.sql("SELECT a.slug FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE t.id = ?").param(first).query(String.class).single())
                .isEqualTo("rlead");

        complete(first, "Xong rồi:\n```json\n{\"ok\": true}\n```");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isEqualTo(1);
        UUID second = liveTask(id);
        assertThat(second).isNotEqualTo(first);

        complete(second, Map.of("ok", true)); // worker trả object JSON thay vì chuỗi cũng được
        d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("done");
        assertThat(JsonPath.<Integer>read(d, "$.stepIndex")).isEqualTo(2);
        assertThat(JsonPath.<String>read(d, "$.finishedAt")).isNotNull();
        assertThat(history(id)).containsExactly("created", "step_started", "step_completed", "step_started", "step_completed", "done");
        assertThat(JsonPath.<List<String>>read(d, "$.history[*].stepId")).containsExactly("a", "a", "b", "b", "b");
        assertThat(tasks(id)).containsExactly(first, second);
        assertThat(events()).containsExactly("REQUIREMENT_CREATED:active:0", "REQUIREMENT_STEP_CHANGED:active:1", "REQUIREMENT_STEP_CHANGED:done:2");
    }

    @Test void restartMidStepNeitherRepeatsNorSkips() {
        UUID id = requirement(owner);
        UUID first = liveTask(id);
        engine.sweep(); // task còn chạy: quét không tạo thêm task nào
        assertThat(tasks(id)).containsExactly(first);

        completeWhileEngineDown(first, "{\"ok\": true}");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isZero();
        engine.sweep();
        engine.sweep();
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isEqualTo(1);
        assertThat(tasks(id)).hasSize(2);
        assertThat(history(id)).containsExactly("created", "step_started", "step_completed", "step_started");
    }

    @Test void doubleCompletionAdvancesOnce() throws Exception {
        UUID id = requirement(owner);
        UUID first = liveTask(id);
        UUID exec = claim(first);
        assertThat(report(exec, "TASK_COMPLETED", Map.of("result", "{\"ok\": true}")).getStatusCode().value()).isEqualTo(202);
        assertThat(report(exec, "TASK_COMPLETED", Map.of("result", "{\"ok\": true}")).getStatusCode().value()).isEqualTo(409);

        // Hai instance cùng nhận "task xong" của một bước chưa ai xử lý: chỉ một lần chuyển bước.
        UUID second = liveTask(id);
        completeWhileEngineDown(second, "{\"ok\": true}");
        var barrier = new CyclicBarrier(3);
        Runnable finish = () -> {
            try {
                barrier.await();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            engine.onTaskFinished(new ExecutionQueue.TaskFinished(second));
        };
        var a = CompletableFuture.runAsync(finish);
        var b = CompletableFuture.runAsync(finish);
        var c = CompletableFuture.runAsync(() -> {
            try {
                barrier.await();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            engine.sweep();
        });
        CompletableFuture.allOf(a, b, c).get();
        engine.onTaskFinished(new ExecutionQueue.TaskFinished(first));
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("done");
        assertThat(history(id)).containsExactly("created", "step_started", "step_completed", "step_started", "step_completed", "done");
        assertThat(tasks(id)).hasSize(2);
    }

    @Test void invalidResultBlocks() {
        UUID notJson = requirement(owner);
        complete(liveTask(notJson), "Tôi đã làm xong bước này.");
        String d = detail(notJson);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("blocked");
        assertThat(JsonPath.<Integer>read(d, "$.stepIndex")).isZero();
        assertThat(JsonPath.<String>read(d, "$.history[-1].reason")).contains("không phải JSON");

        UUID wrongShape = requirement(owner);
        complete(liveTask(wrongShape), "{\"ok\": \"yes\"}");
        assertThat(JsonPath.<String>read(detail(wrongShape), "$.history[-1].reason")).contains("\"ok\"");

        UUID failed = requirement(owner);
        assertThat(report(claim(liveTask(failed)), "TASK_FAILED", Map.of("error", "model down")).getStatusCode().value()).isEqualTo(202);
        assertThat(JsonPath.<String>read(detail(failed), "$.history[-1].reason")).contains("model down");
        assertThat(events()).contains("REQUIREMENT_STEP_CHANGED:blocked:0");

        // Bị chặn thì quét không tự chạy lại (không retry tự động, D5).
        engine.sweep();
        assertThat(tasks(failed)).hasSize(1);
    }

    @Test void stepTypesNotImplementedYetBlockWithReason() {
        // Mọi loại trong menu đã chạy được: loại lạ chỉ có khi ghi thẳng phiên bản (vd dữ liệu từ phiên bản backend mới hơn).
        String wf = workflow(List.of(step("r", "report")));
        String unknownTeam = team(wf);
        db.sql("INSERT INTO workflow_versions (workflow_id, version, steps) VALUES (?, 2, CAST(? AS jsonb))")
                .params(UUID.fromString(wf), "[{\"id\": \"d\", \"type\": \"dance\", \"label\": \"Nhảy\", \"options\": {}}]").update();
        var res = create(unknownTeam, owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        assertThat(JsonPath.<String>read(res.getBody(), "$.status")).isEqualTo("blocked");
        assertThat(JsonPath.<String>read(res.getBody(), "$.history[-1].reason")).contains("\"dance\"");
        assertThat(tasks(UUID.fromString(JsonPath.read(res.getBody(), "$.id")))).isEmpty();
    }

    @Test void staffingIsRecheckedWhenRequirementStarts() {
        String wf = workflow(List.of(Map.of("id", "m", "type", "meeting", "label", "Họp", "options", Map.of("roles", List.of("Dev"))),
                step("r", "report")));
        String t = team(wf);
        // Lưu quy trình đã kiểm theo nhóm (VIRT-61), nhưng thành viên có thể bị lưu trữ sau đó: lúc tạo yêu cầu phải kiểm lại.
        db.sql("UPDATE agents SET archived_at = now() WHERE workspace_id = ? AND slug = 'rdev'").param(ws).update();
        var res = create(t, owner);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(JsonPath.<String>read(res.getBody(), "$.stepId")).isEqualTo("m");
    }

    @Test void cancelCancelsLiveTasks() {
        UUID queued = requirement(owner);
        UUID task = liveTask(queued);
        var res = call(HttpMethod.POST, "/api/requirements/" + queued + "/cancel", null, owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        assertThat(JsonPath.<String>read(res.getBody(), "$.status")).isEqualTo("cancelled");
        assertThat(db.sql("SELECT status FROM tasks WHERE id = ?").param(task).query(String.class).single()).isEqualTo("cancelled");
        assertThat(history(queued)).containsExactly("created", "step_started", "cancelled");

        UUID running = requirement(owner);
        UUID exec = claim(liveTask(running));
        assertThat(call(HttpMethod.POST, "/api/requirements/" + running + "/cancel", null, owner).getStatusCode().value()).isEqualTo(200);
        assertThat(db.sql("SELECT cancel_requested_at IS NOT NULL FROM agent_executions WHERE id = ?").param(exec).query(Boolean.class).single()).isTrue();
        // Worker dừng rồi báo huỷ: yêu cầu giữ nguyên "cancelled", không thành "blocked".
        assertThat(report(exec, "TASK_CANCELLED", Map.of()).getStatusCode().value()).isEqualTo(202);
        assertThat(JsonPath.<String>read(detail(running), "$.status")).isEqualTo("cancelled");
        assertThat(tasks(running)).hasSize(1);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + running + "/cancel", null, owner).getStatusCode().value()).isEqualTo(409);
        assertThat(events()).contains("REQUIREMENT_STEP_CHANGED:cancelled:0");
    }

    @Test void archivingTeamWithRunningRequirementReturns409() {
        UUID id = requirement(owner);
        var res = call(HttpMethod.DELETE, "/api/teams/" + teamId, null, owner);
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + id + "/cancel", null, owner).getStatusCode().value()).isEqualTo(200);
        assertThat(call(HttpMethod.DELETE, "/api/teams/" + teamId, null, owner).getStatusCode().value()).isEqualTo(204);
        assertThat(create(teamId, owner).getStatusCode().value()).isEqualTo(400);
    }

    @Test void memberPermissions() {
        UUID mine = requirement(member);
        UUID owners = requirement(owner);
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements", null, member).getBody(), "$[*].id"))
                .containsExactlyInAnyOrder(mine.toString(), owners.toString());
        assertThat(call(HttpMethod.GET, "/api/requirements/" + owners, null, member).getStatusCode().value()).isEqualTo(200);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + owners + "/cancel", null, member).getStatusCode().value()).isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + mine + "/cancel", null, member).getStatusCode().value()).isEqualTo(200);
        assertThat(call(HttpMethod.POST, "/api/requirements/" + owners + "/cancel", null, owner).getStatusCode().value()).isEqualTo(200);
        // Workspace khác: không thấy.
        String other = JsonPath.read(post("/api/workspaces", Map.of("name", "req-test"), owner).getBody(), "$.id");
        assertThat(exchange(HttpMethod.GET, "/api/requirements/" + mine, null, owner, other).getStatusCode().value()).isEqualTo(404);
        assertThat(call(HttpMethod.POST, "/api/requirements", Map.of("teamId", teamId, "title", " ", "body", "x"), member)
                .getStatusCode().value()).isEqualTo(400);
    }
}
