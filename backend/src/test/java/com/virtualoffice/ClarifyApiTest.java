package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.telegram.Telegram;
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

/**
 * Bước làm rõ (VIRT-61; FR-4.1–4.3, FR-9.5, FR-9.6). Tin Telegram đi thẳng vào {@link Telegram#handle} (poller tắt trong test),
 * tin ra đọc ở {@code telegram_outbox}: không gọi Telegram thật.
 */
class ClarifyApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    @Autowired Telegram telegram;
    String owner, member;
    UUID ws, ownerId, connection;
    String workflowId, teamId;
    static final long CHAT = 777_001;
    long update = 1, message = 1;

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "clarify-test"), owner).getBody(), "$.id"));
        ownerId = db.sql("SELECT user_id FROM workspace_members WHERE workspace_id = ? AND role = 'owner'").param(ws).query(UUID.class).single();
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('clar-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        for (var a : List.of(List.of("clead", "Lead"), List.of("cdev", "Dev")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        workflowId = workflow(2);
        var res = call(HttpMethod.POST, "/api/teams", Map.of("name", "Web App", "leader", "clead", "members", List.of("cdev"), "workflowId", workflowId), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        teamId = JsonPath.read(res.getBody(), "$.id");
        // Bot + owner đã liên kết, ghi thẳng (luồng liên kết đã có test riêng ở TelegramApiTest).
        connection = db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta) VALUES (?, 'telegram', 'Bot', '\\x00', '{"username": "b"}')
                RETURNING id""").param(ws).query(UUID.class).single();
        db.sql("INSERT INTO telegram_links (user_id, workspace_id, chat_id) VALUES (?, ?, ?)").params(ownerId, ws, CHAT).update();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'clarify-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'clarify-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'clarify-test'").update();
        db.sql("DELETE FROM users WHERE email = 'clar-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body, String token) {
        return exchange(m, path, body, token, ws);
    }

    // clarify → plan → report: plan chưa có nhánh chạy (VIRT-62) nên yêu cầu dừng ở bước 2 = bằng chứng đã qua bước làm rõ.
    private String workflow(int maxRounds) {
        var steps = List.of(
                Map.of("id", "c", "type", "clarify", "label", "Làm rõ", "options", Map.of("maxRounds", maxRounds)),
                Map.of("id", "p", "type", "plan", "label", "Plan", "options", Map.of()),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of()));
        var res = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", steps), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private UUID requirement() {
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", teamId, "title", "Trang đăng nhập", "body", "Chi tiết"), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private UUID liveTask(UUID req) {
        return db.sql("SELECT id FROM tasks WHERE requirement_id = ? AND finished_at IS NULL").param(req).query(UUID.class).single();
    }

    private String input(UUID task) {
        return db.sql("SELECT input FROM tasks WHERE id = ?").param(task).query(String.class).single();
    }

    private void complete(UUID task, String result) {
        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-clar', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        var res = postInternal("/internal/executions/" + exec + "/events",
                Map.of("workerId", "w-clar", "type", "TASK_COMPLETED", "payload", Map.of("result", result)));
        assertThat(res.getStatusCode().value()).isEqualTo(202);
    }

    private String detail(UUID id) {
        return call(HttpMethod.GET, "/api/requirements/" + id, null, owner).getBody();
    }

    private String messages(UUID id, String token) {
        var res = call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null, token);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private List<Map<String, Object>> outbox() {
        return db.sql("SELECT id, text, ref::text AS ref, reply_to_message_id FROM telegram_outbox WHERE workspace_id = ? ORDER BY id")
                .param(ws).query().listOfRows();
    }

    /** Owner gửi tin vào bot; replyTo = tin của bot mà owner reply (giả lập bot đã gửi tin outbox đó với message_id này). */
    private void ownerSays(String text, Long replyToOutbox, long chat) {
        var msg = new HashMap<String, Object>(Map.of("message_id", 10_000 + message++, "chat", Map.of("id", chat, "type", "private"), "text", text));
        if (replyToOutbox != null) {
            long botMessage = 50_000 + replyToOutbox;
            db.sql("UPDATE telegram_outbox SET status = 'sent', telegram_message_id = ? WHERE id = ?").params(botMessage, replyToOutbox).update();
            msg.put("reply_to_message", Map.of("message_id", botMessage));
        }
        telegram.handle(connection, ws, Map.of("update_id", update++, "message", msg));
    }

    @Test void asksOwnersWaitsAndContinuesWithTheWebAnswer() {
        UUID id = requirement();
        UUID first = liveTask(id);
        String snap = db.sql("SELECT config_snapshot::text FROM agent_executions WHERE task_id = ?").param(first).query(String.class).single();
        assertThat(JsonPath.<String>read(snap, "$.outputSchema")).isEqualTo("clarify");

        complete(first, "{\"questions\": [\"Đăng nhập bằng Google hay email?\"], \"ready\": false}");
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("waiting_owner");
        assertThat(JsonPath.<List<String>>read(messages(id, member), "$[*].kind")).containsExactly("question");
        var out = outbox();
        assertThat(out).hasSize(1);
        assertThat((String) out.get(0).get("text")).contains("1. Đăng nhập bằng Google hay email?");
        assertThat(JsonPath.<Integer>read((String) out.get(0).get("ref"), "$.round")).isEqualTo(1);
        assertThat(db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = 'REQUIREMENT_WAITING_OWNER'")
                .param(ws).query(Integer.class).single()).isEqualTo(1);

        assertThat(call(HttpMethod.POST, "/api/requirements/" + id + "/messages", Map.of("text", "Google"), member).getStatusCode().value()).isEqualTo(403);
        var answered = call(HttpMethod.POST, "/api/requirements/" + id + "/messages", Map.of("text", "  Google  "), owner);
        assertThat(answered.getStatusCode().value()).as(answered.getBody()).isEqualTo(201);
        assertThat(JsonPath.<List<String>>read(answered.getBody(), "$[*].kind")).containsExactly("question", "answer");
        assertThat(JsonPath.<String>read(answered.getBody(), "$[1].text")).isEqualTo("Google");
        // Câu thứ hai (owner khác, bấm hai lần) không còn gì để trả lời.
        assertThat(call(HttpMethod.POST, "/api/requirements/" + id + "/messages", Map.of("text", "Email"), owner).getStatusCode().value()).isEqualTo(409);

        UUID second = liveTask(id);
        assertThat(second).isNotEqualTo(first);
        assertThat(input(second)).contains("Leader hỏi", "Đăng nhập bằng Google hay email?", "Owner trả lời", "Google");
        assertThat(db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = 'REQUIREMENT_STEP_CHANGED' AND payload->>'via' = 'web'")
                .param(ws).query(Integer.class).single()).isEqualTo(1);

        complete(second, "{\"questions\": [], \"ready\": true}");
        String d = detail(id);
        assertThat(JsonPath.<Integer>read(d, "$.stepIndex")).isEqualTo(1); // sang plan (chưa chạy được nên bị chặn)
        assertThat(JsonPath.<List<String>>read(d, "$.history[*].event")).contains("waiting_owner", "answered", "step_completed");
    }

    @Test void stopsAskingAfterMaxRoundsAndGoesOnWithANote() {
        String one = workflow(1);
        call(HttpMethod.PUT, "/api/teams/" + teamId, Map.of("name", "Web App", "leader", "clead", "members", List.of("cdev"), "workflowId", one), owner);
        UUID id = requirement();
        complete(liveTask(id), "{\"questions\": [\"Màu gì?\"], \"ready\": false}");
        call(HttpMethod.POST, "/api/requirements/" + id + "/messages", Map.of("text", "Xanh"), owner);
        complete(liveTask(id), "{\"questions\": [\"Cỡ chữ bao nhiêu?\"], \"ready\": false}");
        assertThat(JsonPath.<Integer>read(detail(id), "$.stepIndex")).isEqualTo(1);
        assertThat(JsonPath.<List<String>>read(messages(id, owner), "$[*].kind")).containsExactly("question", "answer", "note");
        assertThat(JsonPath.<String>read(messages(id, owner), "$[2].text")).contains("Còn chưa rõ", "Cỡ chữ bao nhiêu?");
        assertThat(outbox()).hasSize(1); // vòng thứ hai không hỏi owner nữa
    }

    @Test void telegramReplyAnswersOnceAndStrangersAndOldRoundsDoNot() {
        UUID id = requirement();
        complete(liveTask(id), "{\"questions\": [\"Ngân sách?\"], \"ready\": false}");
        long question = (Long) outbox().get(0).get("id");

        ownerSays("10 triệu", question, 999_999); // người lạ reply đúng tin: bỏ qua
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("waiting_owner");

        ownerSays("10 triệu", question, CHAT);
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("active");
        assertThat(JsonPath.<List<String>>read(messages(id, owner), "$[*].text")).contains("10 triệu");
        assertThat(db.sql("SELECT telegram_message_id IS NOT NULL FROM requirement_messages WHERE requirement_id = ? AND kind = 'answer'")
                .param(id).query(Boolean.class).single()).isTrue();
        assertThat(outbox().getLast().get("text")).isEqualTo("Đã ghi câu trả lời, leader sẽ xem lại yêu cầu.");

        // Vòng 2 hỏi tiếp; reply muộn vào câu hỏi vòng 1 không được tính cho vòng 2.
        complete(liveTask(id), "{\"questions\": [\"Hạn chót?\"], \"ready\": false}");
        ownerSays("Thứ sáu", question, CHAT);
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("waiting_owner");
        assertThat(outbox().getLast().get("text")).asString().contains("đã có người trả lời");
    }

    @Test void newCommandFilesARequirementForTheNamedTeam() {
        ownerSays("/new web app Trang thanh toán\nThêm ví điện tử", null, CHAT);
        var list = call(HttpMethod.GET, "/api/requirements", null, owner).getBody();
        assertThat(JsonPath.<List<String>>read(list, "$[*].title")).containsExactly("Trang thanh toán");
        assertThat(JsonPath.<String>read(list, "$[0].body")).isEqualTo("Trang thanh toán\nThêm ví điện tử");
        String id = JsonPath.read(list, "$[0].id");
        assertThat(JsonPath.<List<String>>read(messages(UUID.fromString(id), owner), "$[*].text")).contains("Giao yêu cầu qua Telegram");
        assertThat(outbox().getLast().get("text")).isEqualTo("Đã giao yêu cầu \"Trang thanh toán\" cho nhóm Web App.");

        ownerSays("/new Nhóm khác làm gì đó", null, CHAT);
        assertThat(outbox().getLast().get("text")).asString().contains("Không tìm thấy nhóm", "Các nhóm: Web App");
        ownerSays("/new Web App", null, CHAT);
        assertThat(outbox().getLast().get("text")).asString().startsWith("Cách giao yêu cầu");
        assertThat(JsonPath.<List<String>>read(call(HttpMethod.GET, "/api/requirements", null, owner).getBody(), "$[*].id")).hasSize(1);
    }

    @Test void savingAWorkflowThatATeamCannotStaffIsRejected() {
        var steps = List.of(
                Map.of("id", "c", "type", "clarify", "label", "Làm rõ", "options", Map.of()),
                Map.of("id", "qa", "type", "review", "label", "QA", "options", Map.of("roles", List.of("QA"))));
        var res = call(HttpMethod.PUT, "/api/workflows/" + workflowId, Map.of("name", "Flow", "steps", steps), owner);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(400);
        assertThat(JsonPath.<String>read(res.getBody(), "$.error")).contains("nhóm \"Web App\"", "QA");
        assertThat(JsonPath.<Integer>read(res.getBody(), "$.stepIndex")).isEqualTo(1);
    }
}
