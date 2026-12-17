package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.requirement.Tracker;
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

/** Tracker (VIRT-69; FR-8.2–8.4, NFR-2): mỗi vấn đề đúng một cảnh báo, leader quyết, tracker thực hiện, không tự thử lại. */
class TrackerApiTest extends IntegrationTest {
    @Autowired Tracker tracker;
    String owner;
    UUID ws;
    String teamId, meetingTeamId;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "tracker-test"), owner).getBody(), "$.id"));
        for (var a : List.of(List.of("tlead", "Lead"), List.of("tdev1", "Dev"), List.of("tdev2", "Dev")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        teamId = team("Core", List.of(Map.of("id", "as", "type", "assign", "label", "Chia việc", "options", Map.of()),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of())));
        meetingTeamId = team("Họp", List.of(Map.of("id", "m", "type", "meeting", "label", "Họp", "options", Map.of())));
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'tracker-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'tracker-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'tracker-test'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body) {
        return exchange(m, path, body, owner, ws);
    }

    private String team(String name, List<Map<String, Object>> steps) {
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", name, "steps", steps));
        assertThat(wf.getStatusCode().value()).as(wf.getBody()).isEqualTo(201);
        var res = call(HttpMethod.POST, "/api/teams", Map.of("name", name, "leader", "tlead", "members", List.of("tdev1", "tdev2"),
                "workflowId", JsonPath.read(wf.getBody(), "$.id")));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private UUID requirement(String team) {
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", team, "title", "Ví", "body", "Thêm ví"));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private UUID liveTask(UUID req, String slug, String schema) {
        return db.sql("""
                SELECT t.id FROM tasks t JOIN agents a ON a.id = t.agent_id JOIN agent_executions e ON e.task_id = t.id
                WHERE t.requirement_id = ? AND t.finished_at IS NULL AND a.slug = ? AND e.config_snapshot->>'outputSchema' IS NOT DISTINCT FROM ?""")
                .params(req, slug, schema).query(UUID.class).single();
    }

    private void finish(UUID task, String type, Map<String, Object> payload) {
        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-tr', claimed_at = now(), attempts = attempts + 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        assertThat(postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-tr", "type", type, "payload", payload))
                .getStatusCode().value()).isEqualTo(202);
    }

    private void complete(UUID task, String result) {
        finish(task, "TASK_COMPLETED", Map.of("result", result));
    }

    /** Chia hai phần cho hai dev, phần của tdev2 lỗi. */
    private UUID withFailedPart() {
        UUID id = requirement(teamId);
        complete(liveTask(id, "tlead", "split"), """
                {"parts": [{"title": "API", "details": "", "role": null, "agent": "tdev1", "dueInHours": 2, "needsPerson": false},
                           {"title": "UI", "details": "", "role": null, "agent": "tdev2", "dueInHours": 2, "needsPerson": false}]}""");
        finish(liveTask(id, "tdev2", null), "TASK_FAILED", Map.of("error", "model lỗi"));
        return id;
    }

    private List<Map<String, Object>> alerts(UUID req) {
        return db.sql("SELECT kind, resolved_at IS NULL AS open, CAST(decision AS text) AS decision, task_id FROM tracker_alerts WHERE requirement_id = ? ORDER BY opened_at")
                .param(req).query().listOfRows();
    }

    private String detail(UUID id) {
        return call(HttpMethod.GET, "/api/requirements/" + id, null).getBody();
    }

    @Test void aFailedPartAlertsTheLeaderOnceAndReassignRunsItAgain() {
        UUID id = withFailedPart();
        tracker.scan();
        tracker.scan();
        assertThat(alerts(id)).singleElement().satisfies(a -> assertThat(a.get("kind")).isEqualTo("part_failed"));
        assertThat(db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = 'TRACKER_ALERT'").param(ws).query(Long.class).single())
                .isEqualTo(1);
        UUID decision = liveTask(id, "tlead", "alert_decision");
        String input = db.sql("SELECT input FROM tasks WHERE id = ?").param(decision).query(String.class).single();
        assertThat(input).contains("Phần việc lỗi", "\"UI\" (tdev2)", "tdev1 (Dev)");

        complete(decision, "{\"action\": \"reassign\", \"agent\": \"tdev1\", \"reason\": \"tdev1 làm được\"}");
        assertThat(JsonPath.<Boolean>read((String) alerts(id).get(0).get("decision"), "$.applied")).isTrue();
        UUID redo = db.sql("""
                SELECT t.id FROM requirement_parts p JOIN tasks t ON t.id = p.task_id JOIN agents a ON a.id = p.agent_id
                WHERE p.requirement_id = ? AND p.title = 'UI' AND p.status = 'running' AND a.slug = 'tdev1'""").param(id).query(UUID.class).single();
        tracker.scan();
        assertThat(alerts(id).get(0).get("open")).isEqualTo(false); // vấn đề đã hết → cảnh báo đóng

        complete(db.sql("SELECT task_id FROM requirement_parts WHERE requirement_id = ? AND title = 'API'").param(id).query(UUID.class).single(),
                "Xong API");
        complete(redo, "Xong UI");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isEqualTo(1);
    }

    @Test void dropLetsTheStepGoOnAndSplitAsksTheLeaderToSplitAgain() {
        UUID id = withFailedPart();
        tracker.scan();
        complete(liveTask(id, "tlead", "alert_decision"), "{\"action\": \"drop\", \"agent\": null, \"reason\": \"không cần UI\"}");
        complete(liveTask(id, "tdev1", null), "Xong API");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isEqualTo(1);

        UUID other = withFailedPart();
        tracker.scan();
        complete(liveTask(other, "tlead", "alert_decision"), "{\"action\": \"split\", \"agent\": null, \"reason\": \"UI quá lớn\"}");
        String split = db.sql("SELECT input FROM tasks WHERE id = ?").param(liveTask(other, "tlead", "split")).query(String.class).single();
        assertThat(split).contains("Chia lại phần \"UI\": UI quá lớn");
    }

    @Test void waitKeepsTheAlertOpenWithoutAlertingAgain() {
        UUID id = withFailedPart();
        tracker.scan();
        complete(liveTask(id, "tlead", "alert_decision"), "{\"action\": \"wait\", \"agent\": null, \"reason\": \"để mai\"}");
        tracker.scan();
        assertThat(alerts(id)).singleElement().satisfies(a -> {
            assertThat(a.get("open")).isEqualTo(true);
            assertThat((String) a.get("decision")).contains("wait");
        });
        // ask_owner ghi câu hỏi vào hội thoại yêu cầu (Telegram: chỉ khi có owner liên kết).
        db.sql("UPDATE tracker_alerts SET resolved_at = now() WHERE requirement_id = ?").param(id).update();
        tracker.scan();
        complete(liveTask(id, "tlead", "alert_decision"), "{\"action\": \"ask_owner\", \"agent\": null, \"reason\": \"cần owner chọn\"}");
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null).getBody(), "$[*].text"))
                .anySatisfy(t -> assertThat(t).contains("Leader cần owner quyết", "cần owner chọn"));
    }

    @Test void aBlockedStepAsksTheOwnerOnceAndClosesWhenCancelled() {
        UUID id = requirement(meetingTeamId);
        UUID turn = db.sql("SELECT id FROM tasks WHERE requirement_id = ? AND finished_at IS NULL").param(id).query(UUID.class).single();
        finish(turn, "TASK_FAILED", Map.of("error", "model 'x' not found"));
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("blocked");
        tracker.scan();
        tracker.scan();
        assertThat(alerts(id)).singleElement().satisfies(a -> {
            assertThat(a.get("kind")).isEqualTo("step_blocked");
            assertThat(a.get("task_id")).isNull(); // không giao leader: leader không gỡ được bước bị chặn
            assertThat((String) a.get("decision")).contains("ask_owner");
        });
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null).getBody(), "$[*].text"))
                .singleElement().satisfies(t -> assertThat(t).contains("bị chặn", "model 'x' not found"));
        assertThat(call(HttpMethod.POST, "/api/requirements/" + id + "/cancel", null).getStatusCode().is2xxSuccessful()).isTrue();
        tracker.scan();
        assertThat(alerts(id)).singleElement().satisfies(a -> assertThat(a.get("open")).isEqualTo(false));
    }

    @Test void eachKindOfProblemGetsOneAlert() {
        UUID id = requirement(teamId);
        complete(liveTask(id, "tlead", "split"), """
                {"parts": [{"title": "API", "details": "", "role": null, "agent": "tdev1", "dueInHours": 2, "needsPerson": false},
                           {"title": "UI", "details": "", "role": null, "agent": "tdev2", "dueInHours": 2, "needsPerson": false}]}""");
        db.sql("UPDATE requirement_parts SET due_at = now() - interval '1 minute' WHERE requirement_id = ? AND title = 'API'").param(id).update();
        UUID ui = liveTask(id, "tdev2", null);
        // tdev2 mất heartbeat: execution bị đưa lại hàng đợi sau khi đã chạy.
        db.sql("UPDATE agent_executions SET attempts = 1 WHERE task_id = ?").param(ui).update();
        UUID exec = db.sql("SELECT id FROM agent_executions WHERE task_id = ?").param(liveTask(id, "tdev1", null)).query(UUID.class).single();
        db.sql("INSERT INTO agent_approvals (execution_id, tool, created_at) VALUES (?, 'shell', now() - interval '5 hours')").param(exec).update();
        db.sql("UPDATE workspaces SET monthly_budget_usd = 0 WHERE id = ?").param(ws).update();
        UUID meeting = requirement(meetingTeamId);
        db.sql("UPDATE tasks SET created_at = now() - interval '20 minutes' WHERE requirement_id = ?").param(meeting).update();

        tracker.scan();
        tracker.scan();
        assertThat(alerts(id).stream().map(a -> a.get("kind")).toList())
                .containsExactlyInAnyOrder("part_overdue", "agent_stalled", "approval_waiting", "budget");
        assertThat(alerts(meeting).stream().map(a -> a.get("kind")).toList()).containsExactlyInAnyOrder("meeting_turn_waiting", "budget");
        assertThat(alerts(id)).allSatisfy(a -> assertThat(a.get("task_id")).isNotNull());
        var api = call(HttpMethod.GET, "/api/requirements/" + id + "/alerts", null);
        assertThat(JsonPath.<List<String>>read(api.getBody(), "$[*].label")).contains("Phần việc quá hạn", "Workspace đã hết hạn mức tháng");
    }

    @Test void twoInstancesScanningAtOnceOpenOneAlert() throws Exception {
        UUID id = withFailedPart();
        var barrier = new CyclicBarrier(2);
        var a = CompletableFuture.supplyAsync(() -> { await(barrier); return tracker.scan(); });
        var b = CompletableFuture.supplyAsync(() -> { await(barrier); return tracker.scan(); });
        assertThat(a.get() + b.get()).isEqualTo(1);
        assertThat(alerts(id)).hasSize(1);
        assertThat(db.sql("""
                SELECT count(*) FROM tasks t JOIN agent_executions e ON e.task_id = t.id
                WHERE t.requirement_id = ? AND e.config_snapshot->>'outputSchema' = 'alert_decision'""").param(id).query(Long.class).single())
                .isEqualTo(1);
    }

    private static void await(CyclicBarrier b) {
        try {
            b.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
