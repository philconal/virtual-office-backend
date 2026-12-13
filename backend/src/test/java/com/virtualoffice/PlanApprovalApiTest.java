package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.requirement.RequirementEngine;
import com.virtualoffice.telegram.Telegram;
import java.util.HashMap;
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

/**
 * Plan và duyệt (VIRT-62; FR-6.1–6.5). Tin Telegram đi thẳng vào {@link Telegram#handle} (poller tắt trong test); tin ra đọc ở
 * {@code telegram_outbox}. Task điều phối được hoàn thành bằng kết quả đúng schema như worker thật trả.
 */
class PlanApprovalApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    @Autowired Telegram telegram;
    @Autowired RequirementEngine engine;
    String owner, member;
    UUID ws, ownerId, secondOwnerId, connection;
    String teamId;
    static final long CHAT = 778_001;
    long update = 1, message = 1;
    int plans = 0;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "plan-test"), owner).getBody(), "$.id"));
        ownerId = db.sql("SELECT user_id FROM workspace_members WHERE workspace_id = ? AND role = 'owner'").param(ws).query(UUID.class).single();
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('plan-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        secondOwnerId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('plan-o2@x.com', 'x', 'o2') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(ws, secondOwnerId).update();
        for (var a : List.of(List.of("plead", "Lead"), List.of("pdev", "Dev")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        connection = db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta) VALUES (?, 'telegram', 'Bot', '\\x00', '{"username": "b"}')
                RETURNING id""").param(ws).query(UUID.class).single();
        db.sql("INSERT INTO telegram_links (user_id, workspace_id, chat_id) VALUES (?, ?, ?)").params(ownerId, ws, CHAT).update();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'plan-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'plan-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'plan-test'").update();
        db.sql("DELETE FROM users WHERE email IN ('plan-m@x.com', 'plan-o2@x.com')").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    private static Map<String, Object> step(String id, String type, Map<String, Object> options) {
        return Map.of("id", id, "type", type, "label", "Bước " + id, "options", options);
    }

    /** Nhóm với quy trình [trước..., plan, approval(maxRejections), report]; tới report (task báo cáo của leader) = đã qua duyệt. */
    private void team(boolean withMeeting, int maxRejections) {
        var steps = new java.util.ArrayList<Map<String, Object>>();
        if (withMeeting) steps.add(step("m", "meeting", Map.of("roundsDefault", 1, "roundsMax", 1)));
        steps.add(step("p", "plan", Map.of("template", "software")));
        steps.add(step("a", "approval", Map.of("maxRejections", maxRejections)));
        steps.add(step("r", "report", Map.of()));
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", steps), owner);
        assertThat(wf.getStatusCode().value()).as(wf.getBody()).isEqualTo(201);
        var res = call(HttpMethod.POST, "/api/teams", Map.of("name", "Core", "leader", "plead", "members", List.of("pdev"),
                "workflowId", JsonPath.read(wf.getBody(), "$.id")), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        teamId = JsonPath.read(res.getBody(), "$.id");
    }

    private UUID requirement() {
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", teamId, "title", "Ví điện tử", "body", "Thêm ví"), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private UUID liveTask(UUID req) {
        return db.sql("SELECT id FROM tasks WHERE requirement_id = ? AND finished_at IS NULL").param(req).query(UUID.class).single();
    }

    private String input(UUID task) {
        return db.sql("SELECT input FROM tasks WHERE id = ?").param(task).query(String.class).single();
    }

    /** Hoàn thành task điều phối đang chạy bằng kết quả đúng schema của nó; trả về tên schema. */
    private String finishLive(UUID req) {
        UUID task = liveTask(req);
        String schema = db.sql("SELECT config_snapshot->>'outputSchema' FROM agent_executions WHERE task_id = ?").param(task).query(String.class).single();
        String result = switch (schema) {
            case "meeting_turn" -> "{\"text\": \"Đồng ý\"}";
            case "meeting_close" -> "{\"summary\": \"Chốt dùng ví nội bộ\", \"decisions\": [\"Nhánh feat/wallet\"], \"needMoreRounds\": false}";
            case "plan" -> "{\"summary\": \"Plan v" + (++plans) + "\", \"details\": \"Chi tiết\", \"architecture\": \"Service ví\", "
                    + "\"branches\": [\"feat/wallet\"], \"tasks\": [\"API ví\"]}";
            default -> throw new IllegalStateException(schema);
        };
        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-plan', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        var res = postInternal("/internal/executions/" + exec + "/events",
                Map.of("workerId", "w-plan", "type", "TASK_COMPLETED", "payload", Map.of("result", result)));
        assertThat(res.getStatusCode().value()).isEqualTo(202);
        return schema;
    }

    private String detail(UUID id) {
        return call(HttpMethod.GET, "/api/requirements/" + id, null, owner).getBody();
    }

    private ResponseEntity<String> decide(UUID id, String decision, String text, String token) {
        var body = new HashMap<String, Object>(Map.of("decision", decision));
        if (text != null) body.put("text", text);
        return call(HttpMethod.POST, "/api/requirements/" + id + "/plan/decision", body, token);
    }

    private List<Map<String, Object>> outbox() {
        return db.sql("SELECT id, text, reply_markup::text AS markup, ref::text AS ref FROM telegram_outbox WHERE workspace_id = ? ORDER BY id")
                .param(ws).query().listOfRows();
    }

    private String lastReply() {
        return (String) outbox().getLast().get("text");
    }

    private void press(String data) {
        telegram.handle(connection, ws, Map.of("update_id", update++, "callback_query", Map.of("id", "cb" + update, "data", data,
                "message", Map.of("message_id", 60_000 + message++, "chat", Map.of("id", CHAT, "type", "private")))));
    }

    private void replyTo(long outboxId, String text) {
        long botMessage = 50_000 + outboxId;
        db.sql("UPDATE telegram_outbox SET status = 'sent', telegram_message_id = ? WHERE id = ?").params(botMessage, outboxId).update();
        telegram.handle(connection, ws, Map.of("update_id", update++, "message", Map.of("message_id", 10_000 + message++,
                "chat", Map.of("id", CHAT, "type", "private"), "text", text, "reply_to_message", Map.of("message_id", botMessage))));
    }

    private long events(String type) {
        return db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = ?").params(ws, type).query(Long.class).single();
    }

    @Test void planGoesToOwnersAndIsApprovedOnTheWeb() {
        team(false, 3);
        UUID id = requirement();
        assertThat(input(liveTask(id))).contains("plan kỹ thuật", "architecture");
        assertThat(finishLive(id)).isEqualTo("plan");
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("waiting_owner");
        assertThat(JsonPath.<String>read(d, "$.plan.summary")).isEqualTo("Plan v1");
        var sent = outbox().getLast();
        assertThat((String) sent.get("text")).contains("Plan chờ duyệt", "Plan v1");
        assertThat(JsonPath.<List<String>>read((String) sent.get("markup"), "$.inline_keyboard[0][*].text")).containsExactly("Duyệt", "Từ chối", "Góp ý");
        assertThat(JsonPath.<String>read((String) sent.get("markup"), "$.inline_keyboard[0][0].callback_data")).isEqualTo("p:" + id + ":0:a");
        assertThat(events("PLAN_SUBMITTED")).isEqualTo(1);

        assertThat(decide(id, "APPROVE", null, member).getStatusCode().value()).isEqualTo(403);
        assertThat(decide(id, "COMMENT", null, owner).getStatusCode().value()).isEqualTo(400);
        var ok = decide(id, "APPROVE", null, owner);
        assertThat(ok.getStatusCode().value()).as(ok.getBody()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(ok.getBody(), "$.stepIndex")).isEqualTo(2);
        assertThat(decide(id, "APPROVE", null, owner).getStatusCode().value()).isEqualTo(409);
        // Nút Telegram bấm sau khi đã duyệt trên web: "đã có người quyết định" (FR-6.3).
        press("p:" + id + ":0:r");
        assertThat(lastReply()).startsWith("Đã có người quyết định");
        assertThat(events("PLAN_DECIDED")).isEqualTo(1);
        assertThat(db.sql("SELECT payload->>'via' FROM workspace_events WHERE workspace_id = ? AND type = 'PLAN_DECIDED'").param(ws)
                .query(String.class).single()).isEqualTo("web");
    }

    @Test void twoOwnersDecidingAtOnceProduceOneDecision() throws Exception {
        team(false, 3);
        UUID id = requirement();
        finishLive(id);
        var barrier = new CyclicBarrier(2);
        var a = CompletableFuture.supplyAsync(() -> { await(barrier); return engine.decide(ws, id, ownerId, RequirementEngine.Decision.APPROVE, null, "web", 0); });
        var b = CompletableFuture.supplyAsync(() -> { await(barrier); return engine.decide(ws, id, secondOwnerId, RequirementEngine.Decision.REJECT, null, "web", 0); });
        assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(RequirementEngine.Answer.OK, RequirementEngine.Answer.NOT_WAITING);
        assertThat(events("PLAN_DECIDED")).isEqualTo(1);
        assertThat(db.sql("SELECT count(*) FROM requirement_messages WHERE requirement_id = ? AND kind = 'decision'").param(id)
                .query(Long.class).single()).isEqualTo(1);
    }

    private static void await(CyclicBarrier b) {
        try {
            b.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test void rejectionsRewriteThePlanAndTheThirdOneStopsAndAsksTheOwner() {
        team(false, 3);
        UUID id = requirement();
        finishLive(id);
        long planMessage = (Long) outbox().getLast().get("id");

        // 1: góp ý bằng reply vào tin plan → leader viết lại, thấy plan cũ + góp ý.
        replyTo(planMessage, "Thêm kiểm thử tải");
        assertThat(lastReply()).isEqualTo("Đã gửi góp ý, leader sẽ viết lại plan.");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isZero();
        assertThat(input(liveTask(id))).contains("Plan đã gửi", "Plan v1", "Góp ý cho plan: Thêm kiểm thử tải");
        finishLive(id);

        // Nút của plan v1 (lần 0) không quyết được plan v2 (lần 1).
        press("p:" + id + ":0:a");
        assertThat(lastReply()).startsWith("Đã có người quyết định");
        // 2: từ chối bằng nút đúng lần.
        press("p:" + id + ":1:r");
        assertThat(lastReply()).isEqualTo("Đã từ chối plan, leader sẽ viết lại.");
        finishLive(id);
        // 3: lần thứ maxRejections → dừng, hỏi owner.
        assertThat(decide(id, "REJECT", "Vẫn chưa ổn", owner).getStatusCode().value()).isEqualTo(200);
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("waiting_owner");
        assertThat(JsonPath.<Integer>read(d, "$.rejections")).isEqualTo(3);
        assertThat(JsonPath.<List<String>>read(d, "$.history[*].event")).contains("plan_stuck");
        var ask = outbox().getLast();
        assertThat((String) ask.get("text")).contains("đã bị từ chối 3 lần");
        assertThat(JsonPath.<List<String>>read((String) ask.get("markup"), "$.inline_keyboard[0][*].text")).containsExactly("Làm lại từ họp", "Huỷ yêu cầu");
        assertThat(db.sql("SELECT count(*) FROM tasks WHERE requirement_id = ? AND finished_at IS NULL").param(id).query(Long.class).single()).isZero();
        assertThat(decide(id, "APPROVE", null, owner).getStatusCode().value()).isEqualTo(409);

        // Sửa yêu cầu bằng reply → về plan, số lần từ chối về 0.
        replyTo((Long) ask.get("id"), "Chỉ cần ví nội bộ, bỏ thẻ ngân hàng");
        assertThat(lastReply()).isEqualTo("Đã ghi yêu cầu sửa, leader sẽ viết lại plan.");
        assertThat(JsonPath.<Integer>read(detail(id), "$.rejections")).isZero();
        assertThat(input(liveTask(id))).contains("Sửa yêu cầu: Chỉ cần ví nội bộ, bỏ thẻ ngân hàng");
    }

    @Test void stuckRequirementCanBeCancelledFromTelegram() {
        team(false, 1);
        UUID id = requirement();
        finishLive(id);
        press("p:" + id + ":0:r");
        press("p:" + id + ":0:x");
        assertThat(lastReply()).isEqualTo("Đã huỷ yêu cầu.");
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("cancelled");
    }

    @Test void restartGoesBackToTheMeetingAndThePlanSeesItsConclusions() {
        team(true, 1);
        UUID id = requirement();
        // Họp 1 vòng: leader, dev, rồi leader đóng họp.
        assertThat(List.of(finishLive(id), finishLive(id), finishLive(id))).containsExactly("meeting_turn", "meeting_turn", "meeting_close");
        assertThat(input(liveTask(id))).contains("Kết luận họp", "Chốt dùng ví nội bộ", "Nhánh feat/wallet");
        finishLive(id);
        press("p:" + id + ":0:r");
        press("p:" + id + ":0:m");
        assertThat(lastReply()).isEqualTo("Nhóm sẽ họp lại từ đầu.");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isZero();
        assertThat(db.sql("SELECT status FROM meetings WHERE requirement_id = ? ORDER BY started_at").param(id).query(String.class).list())
                .containsExactly("ended", "running");
    }
}
