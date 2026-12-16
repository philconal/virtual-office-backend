package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.virtualoffice.auth.TokenService;
import com.virtualoffice.requirement.MorningReport;
import java.time.Instant;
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
import org.springframework.test.context.TestPropertySource;

/**
 * Báo cáo cuối và báo cáo sáng (VIRT-71; FR-8.6, FR-10.1–10.2). Tin ra đọc ở {@code telegram_outbox} (poller tắt trong test);
 * báo cáo sáng quét ở thời điểm cố định (năm 2030) nên không phụ thuộc giờ thật.
 */
@TestPropertySource(properties = "app.web-url=https://office.test/")
class ReportApiTest extends IntegrationTest {
    @Autowired TokenService tokens;
    @Autowired MorningReport morning;
    String owner, member;
    UUID ws;
    static final long CHAT = 779_001;
    // 12:30 UTC = 19:30 ở Hồ Chí Minh, 07:30 ở New York (cùng ngày 15/01).
    static final Instant NOON = Instant.parse("2030-01-15T12:30:00Z");

    @BeforeEach void setUp() {
        clean();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "report-test"), owner).getBody(), "$.id"));
        UUID ownerId = db.sql("SELECT user_id FROM workspace_members WHERE workspace_id = ? AND role = 'owner'").param(ws).query(UUID.class).single();
        UUID memberId = db.sql("INSERT INTO users (email, password_hash, display_name) VALUES ('report-m@x.com', 'x', 'm') RETURNING id")
                .query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'member')").params(ws, memberId).update();
        member = tokens.issue(memberId).token();
        for (var a : List.of(List.of("rlead", "Lead"), List.of("rdev", "Dev")))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, ?, 'robot', 'p', 'demo', 0.5)""").params(ws, a.get(0), "Agent " + a.get(0), a.get(1)).update();
        db.sql("""
                INSERT INTO connections (workspace_id, kind, name, credentials, meta) VALUES (?, 'telegram', 'Bot', '\\x00', '{"username": "b"}')""")
                .param(ws).update();
        db.sql("INSERT INTO telegram_links (user_id, workspace_id, chat_id) VALUES (?, ?, ?)").params(ownerId, ws, CHAT).update();
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM agent_executions WHERE task_id IN (SELECT id FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'report-test'))").update();
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'report-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'report-test'").update();
        db.sql("DELETE FROM users WHERE email = 'report-m@x.com'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body) {
        return exchange(m, path, body, owner, ws);
    }

    private static Map<String, Object> step(String id, String type) {
        return Map.of("id", id, "type", type, "label", "Bước " + id, "options", Map.of());
    }

    private String team(String name, List<Map<String, Object>> steps) {
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", name, "steps", steps));
        assertThat(wf.getStatusCode().value()).as(wf.getBody()).isEqualTo(201);
        var res = call(HttpMethod.POST, "/api/teams", Map.of("name", name, "leader", "rlead", "members", List.of("rdev"),
                "workflowId", JsonPath.read(wf.getBody(), "$.id")));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.id");
    }

    private UUID requirement(String team, String title) {
        var res = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", team, "title", title, "body", "Thêm ví"));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private UUID liveTask(UUID req, String slug, String schema) {
        return db.sql("""
                SELECT t.id FROM tasks t JOIN agents a ON a.id = t.agent_id JOIN agent_executions e ON e.task_id = t.id
                WHERE t.requirement_id = ? AND t.finished_at IS NULL AND a.slug = ? AND e.config_snapshot->>'outputSchema' IS NOT DISTINCT FROM ?""")
                .params(req, slug, schema).query(UUID.class).single();
    }

    private void complete(UUID task, String result) {
        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-rp', claimed_at = now(), attempts = attempts + 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        assertThat(postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-rp", "type", "TASK_COMPLETED",
                "payload", Map.of("result", result))).getStatusCode().value()).isEqualTo(202);
    }

    /** Chia một phần cho rdev, rdev làm xong: yêu cầu tới bước report. */
    private UUID atReportStep() {
        UUID id = requirement(team("Core", List.of(step("as", "assign"), step("r", "report"))), "Ví");
        complete(liveTask(id, "rlead", "split"), """
                {"parts": [{"title": "API ví", "details": "", "role": null, "agent": "rdev", "dueInHours": 2, "needsPerson": false}]}""");
        complete(liveTask(id, "rdev", null), "Đã làm API nạp tiền");
        return id;
    }

    private String detail(UUID id) {
        return call(HttpMethod.GET, "/api/requirements/" + id, null).getBody();
    }

    private long events(String type) {
        return db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = ?").params(ws, type).query(Long.class).single();
    }

    private List<String> outbox(String kind) {
        return db.sql("SELECT text FROM telegram_outbox WHERE workspace_id = ? AND ref->>'kind' = ? ORDER BY id").params(ws, kind)
                .query(String.class).list();
    }

    private ResponseEntity<String> setDigest(Object hour, String zone, String token) {
        var body = new java.util.HashMap<String, Object>();
        body.put("hour", hour);
        body.put("timeZone", zone);
        return exchange(HttpMethod.PUT, "/api/workspaces/" + ws + "/digest", body, token, null);
    }

    @Test void theLeadersReportIsStoredSentToOwnersAndClosesTheRequirement() {
        UUID id = atReportStep();
        UUID task = liveTask(id, "rlead", "report");
        assertThat(db.sql("SELECT input FROM tasks WHERE id = ?").param(task).query(String.class).single())
                .contains("schema \"report\"", "API ví (rdev, done): Đã làm API nạp tiền");

        complete(task, """
                {"summary": "Đã có ví nạp tiền", "parts": [{"title": "API ví", "agent": "rdev", "status": "done", "result": "API nạp tiền"}],
                 "unfinished": ["Rút tiền: chưa có cổng thanh toán"]}""");
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("done");
        assertThat(JsonPath.<String>read(d, "$.finishedAt")).isNotNull();
        assertThat(JsonPath.<String>read(d, "$.report.summary")).isEqualTo("Đã có ví nạp tiền");
        assertThat(JsonPath.<List<String>>read(d, "$.report.unfinished")).containsExactly("Rút tiền: chưa có cổng thanh toán");
        assertThat(outbox("report")).singleElement().satisfies(t -> assertThat(t).contains("Báo cáo cuối yêu cầu \"Ví\"",
                "Đã có ví nạp tiền", "- API ví (rdev, done): API nạp tiền", "Chưa xong:\n1. Rút tiền: chưa có cổng thanh toán"));
        assertThat(events("REPORT_SENT")).isEqualTo(1);
        var messages = call(HttpMethod.GET, "/api/requirements/" + id + "/messages", null).getBody();
        assertThat(JsonPath.<List<String>>read(messages, "$[?(@.kind == 'report')].author")).containsExactly("rlead");
    }

    @Test void anInvalidReportBlocksTheRequirement() {
        UUID id = atReportStep();
        complete(liveTask(id, "rlead", "report"), "{\"summary\": \"Thiếu phần việc\", \"unfinished\": []}");
        String d = detail(id);
        assertThat(JsonPath.<String>read(d, "$.status")).isEqualTo("blocked");
        assertThat(JsonPath.<String>read(d, "$.history[-1].reason")).contains("schema report", "parts");
        assertThat(JsonPath.<Object>read(d, "$.report")).isNull();
        assertThat(outbox("report")).isEmpty();
        assertThat(events("REPORT_SENT")).isZero();
    }

    @Test void theTimeZoneDecidesWhetherTheMorningReportIsDue() {
        assertThat(setDigest(8, "America/New_York", owner).getStatusCode().value()).isEqualTo(200);
        morning.scan(NOON); // 07:30 ở New York: chưa tới giờ
        assertThat(outbox("morning_report")).isEmpty();

        assertThat(setDigest(8, "Asia/Ho_Chi_Minh", owner).getStatusCode().value()).isEqualTo(200);
        morning.scan(NOON); // 19:30 ở Hồ Chí Minh
        assertThat(outbox("morning_report")).singleElement().satisfies(t -> assertThat(t).startsWith("Báo cáo sáng 15/01/2030"));

        // Đổi về New York, tới 08:30 cùng ngày 15/01 ở đó: buổi sáng này đã gửi rồi, không gửi lại; sáng hôm sau thì gửi.
        assertThat(setDigest(8, "America/New_York", owner).getStatusCode().value()).isEqualTo(200);
        morning.scan(NOON.plusSeconds(3600));
        assertThat(outbox("morning_report")).hasSize(1);
        morning.scan(NOON.plusSeconds(25 * 3600));
        assertThat(outbox("morning_report")).hasSize(2).last().satisfies(t -> assertThat(t).startsWith("Báo cáo sáng 16/01/2030"));
    }

    @Test void twoInstancesScanningAtOnceSendOneReportAndOnlyOncePerDay() throws Exception {
        var barrier = new CyclicBarrier(2);
        var a = CompletableFuture.runAsync(() -> { await(barrier); morning.scan(NOON); });
        var b = CompletableFuture.runAsync(() -> { await(barrier); morning.scan(NOON); });
        CompletableFuture.allOf(a, b).get();
        assertThat(outbox("morning_report")).hasSize(1);
        morning.scan(NOON.plusSeconds(3600));
        assertThat(outbox("morning_report")).hasSize(1);
        assertThat(db.sql("SELECT last_report_date::text FROM workspaces WHERE id = ?").param(ws).query(String.class).single())
                .isEqualTo("2030-01-15");
    }

    @Test void aDayWithNothingOpenSendsOneLine() {
        String t = team("Core", List.of(step("as", "assign"), step("r", "report")));
        UUID cancelled = requirement(t, "Đã huỷ");
        assertThat(call(HttpMethod.POST, "/api/requirements/" + cancelled + "/cancel", null).getStatusCode().value()).isEqualTo(200);
        morning.scan(NOON);
        assertThat(outbox("morning_report")).containsExactly("Báo cáo sáng 15/01/2030: không có việc đang chạy.");
    }

    @Test void teamLabelDoesNotRepeatNhom() {
        assertThat(com.virtualoffice.requirement.MorningReport.teamLabel("Nhóm A")).isEqualTo("Nhóm A");
        assertThat(com.virtualoffice.requirement.MorningReport.teamLabel("Core")).isEqualTo("Nhóm Core");
    }

    @Test void aPlanWaitingForApprovalComesWithItsLink() {
        UUID id = requirement(team("Core", List.of(step("p", "plan"), step("a", "approval"), step("r", "report"))), "Ví");
        complete(liveTask(id, "rlead", "plan"), """
                {"summary": "Plan ví", "details": "Chi tiết", "architecture": null, "branches": [], "tasks": []}""");
        assertThat(JsonPath.<String>read(detail(id), "$.status")).isEqualTo("waiting_owner");
        // Người thật của nhóm (FR-11.8): giờ theo múi giờ báo cáo (mặc định Asia/Ho_Chi_Minh, UTC+7).
        UUID conn = db.sql("INSERT INTO connections (workspace_id, kind, name, credentials) VALUES (?, 'microsoft', 'M365', '\\x00') RETURNING id")
                .param(ws).query(UUID.class).single();
        db.sql("""
                INSERT INTO person_links (agent_id, workspace_id, connection_id, aad_object_id, email, display_name, consent, consent_token_hash, consent_expires_at)
                SELECT id, workspace_id, ?, 'oid-rdev', 'rdev@x.com', 'Lan', 'accepted', 'h-rdev', now() + interval '1 day' FROM agents WHERE workspace_id = ? AND slug = 'rdev'""")
                .params(conn, ws).update();
        db.sql("INSERT INTO person_status (agent_id, availability, busy_until) SELECT id, 'in_meeting', '2026-12-13T10:00:00Z' FROM agents WHERE workspace_id = ? AND slug = 'rdev'")
                .param(ws).update();
        morning.scan(NOON);
        assertThat(outbox("morning_report")).singleElement().satisfies(t -> assertThat(t).contains("Nhóm Core (leader rlead):",
                "- \"Ví\": bước 2/3 Bước a (chờ owner)", "Chờ owner: duyệt plan — https://office.test/#/requirements/" + id,
                "Người thật: Lan đang họp tới 17:00"));
    }

    @Test void onlyTheOwnerReadsAndChangesTheReportTime() {
        var get = exchange(HttpMethod.GET, "/api/workspaces/" + ws + "/digest", null, owner, null);
        assertThat(get.getStatusCode().value()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(get.getBody(), "$.hour")).isEqualTo(8);
        assertThat(JsonPath.<String>read(get.getBody(), "$.timeZone")).isEqualTo("Asia/Ho_Chi_Minh");

        var put = setDigest(6, " Europe/Paris ", owner);
        assertThat(put.getStatusCode().value()).as(put.getBody()).isEqualTo(200);
        assertThat(JsonPath.<String>read(put.getBody(), "$.timeZone")).isEqualTo("Europe/Paris");
        get = exchange(HttpMethod.GET, "/api/workspaces/" + ws + "/digest", null, owner, null);
        assertThat(JsonPath.<Integer>read(get.getBody(), "$.hour")).isEqualTo(6);
        assertThat(JsonPath.<String>read(get.getBody(), "$.timeZone")).isEqualTo("Europe/Paris");

        assertThat(setDigest(7, "Asia/Tokyo", member).getStatusCode().value()).isEqualTo(403);
        assertThat(exchange(HttpMethod.GET, "/api/workspaces/" + ws + "/digest", null, member, null).getStatusCode().value()).isEqualTo(403);
        for (String bad : List.of("Mars/Olympus", "+07:00", "GMT+7"))
            assertThat(setDigest(7, bad, owner).getStatusCode().value()).as(bad).isEqualTo(400);
        assertThat(setDigest(24, "Asia/Tokyo", owner).getStatusCode().value()).isEqualTo(400);
        assertThat(setDigest(null, "Asia/Tokyo", owner).getStatusCode().value()).isEqualTo(400);
        assertThat(JsonPath.<Integer>read(exchange(HttpMethod.GET, "/api/workspaces/" + ws + "/digest", null, owner, null).getBody(), "$.hour"))
                .isEqualTo(6);
    }

    private static void await(CyclicBarrier b) {
        try {
            b.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
