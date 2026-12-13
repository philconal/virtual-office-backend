package com.virtualoffice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.virtualoffice.connection.Crypto;
import com.virtualoffice.telegram.Telegram;
import com.virtualoffice.telegram.TelegramHandler;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/** Telegram với server Bot API giả (JDK HttpServer): không gọi Telegram thật. */
@ExtendWith(OutputCaptureExtension.class)
class TelegramApiTest extends IntegrationTest {
    /** Bot API giả: update xếp theo token, ghi lại mọi lệnh gửi, đếm số getUpdates chạy cùng lúc của mỗi token. */
    static final class FakeTelegram {
        record Call(String token, String method, Map<String, Object> body) { }

        final HttpServer server;
        final JsonMapper json = JsonMapper.builder().build();
        final Map<String, List<Map<String, Object>>> updates = new ConcurrentHashMap<>();
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final Map<String, AtomicInteger> inflight = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> maxInflight = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> polls = new ConcurrentHashMap<>();
        final Map<String, Boolean> failSendOnce = new ConcurrentHashMap<>();
        final AtomicLong ids = new AtomicLong(1000);

        FakeTelegram() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", this::handle);
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void push(String token, Map<String, Object> update) {
            var u = new LinkedHashMap<>(update);
            u.put("update_id", ids.incrementAndGet());
            updates.computeIfAbsent(token, k -> new CopyOnWriteArrayList<>()).add(u);
        }

        List<Map<String, Object>> sent(String token, long chatId) {
            return calls.stream().filter(c -> c.token().equals(token) && c.method().equals("sendMessage")
                    && ((Number) c.body().get("chat_id")).longValue() == chatId).map(Call::body).toList();
        }

        @SuppressWarnings("unchecked")
        private void handle(HttpExchange ex) throws IOException {
            String path = ex.getRequestURI().getPath();
            String token = path.substring(4, path.lastIndexOf('/'));
            String method = path.substring(path.lastIndexOf('/') + 1);
            byte[] raw = ex.getRequestBody().readAllBytes();
            Map<String, Object> body = raw.length == 0 ? Map.of() : json.readValue(raw, Map.class);
            if (method.equals("sendMessage") && failSendOnce.remove(token) != null) {
                reply(ex, 500, Map.of("ok", false, "error_code", 500, "description", "boom"));
                return;
            }
            calls.add(new Call(token, method, body));
            Object result;
            switch (method) {
                case "getMe" -> {
                    if (token.contains(":bad")) { // token ngẫu nhiên là hex, có thể chứa "bad" ở giữa
                        reply(ex, 401, Map.of("ok", false, "error_code", 401, "description", "Unauthorized"));
                        return;
                    }
                    result = Map.of("id", 1, "is_bot", true, "username", "vo_test_bot");
                }
                case "getUpdates" -> {
                    int now = inflight.computeIfAbsent(token, k -> new AtomicInteger()).incrementAndGet();
                    maxInflight.computeIfAbsent(token, k -> new AtomicInteger()).accumulateAndGet(now, Math::max);
                    polls.computeIfAbsent(token, k -> new AtomicInteger()).incrementAndGet();
                    try {
                        long offset = ((Number) body.getOrDefault("offset", 0)).longValue();
                        long deadline = System.currentTimeMillis() + ((Number) body.getOrDefault("timeout", 0)).longValue() * 1000;
                        List<Map<String, Object>> out;
                        do {
                            out = updates.getOrDefault(token, List.of()).stream()
                                    .filter(u -> ((Number) u.get("update_id")).longValue() >= offset).toList();
                            if (!out.isEmpty()) break;
                            sleep(50);
                        } while (System.currentTimeMillis() < deadline);
                        result = out;
                    } finally {
                        inflight.get(token).decrementAndGet();
                    }
                }
                case "sendMessage" -> {
                    result = Map.of("message_id", ids.incrementAndGet(), "chat", Map.of("id", body.get("chat_id")));
                }
                default -> result = true;
            }
            reply(ex, 200, Map.of("ok", true, "result", result));
        }

        private void reply(HttpExchange ex, int status, Object body) throws IOException {
            byte[] out = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (var os = ex.getResponseBody()) {
                os.write(out);
            }
        }

        private static void sleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static final FakeTelegram fake = new FakeTelegram();
    static final List<TelegramHandler.Inbound> routed = new CopyOnWriteArrayList<>();

    @DynamicPropertySource static void telegram(DynamicPropertyRegistry r) {
        r.add("app.telegram.api-base", fake::base);
        r.add("app.telegram.poller-enabled", () -> "true");
        r.add("app.telegram.poll-timeout", () -> "1");
    }

    /** Handler mẫu như task sau sẽ đăng ký: nhận bấm nút và tin "route-me", còn lại để bot trả lời hướng dẫn. */
    @TestConfiguration static class Handlers {
        @Bean TelegramHandler routeMe() {
            return in -> {
                if (in.callbackData() == null && !"route-me".equals(in.text())) return false;
                routed.add(in);
                return true;
            };
        }
    }

    @Autowired Telegram telegram;
    @Autowired Crypto crypto;
    @Autowired ApplicationContext context;
    String owner;
    UUID ws;
    String token;
    long chatId;
    long nextMessage = 1;

    @BeforeEach void setUp() {
        clean();
        routed.clear();
        owner = login();
        ws = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "tg-test"), owner).getBody(), "$.id"));
        token = "7" + ThreadLocalRandom.current().nextInt(100000, 999999) + ":" + UUID.randomUUID().toString().replace("-", "");
        chatId = ThreadLocalRandom.current().nextLong(7_000_000_000L, 8_000_000_000L);
    }

    @AfterEach void clean() {
        db.sql("DELETE FROM tasks WHERE workspace_id IN (SELECT id FROM workspaces WHERE name = 'tg-test')").update();
        db.sql("DELETE FROM workspaces WHERE name = 'tg-test'").update();
    }

    private ResponseEntity<String> call(HttpMethod m, String path, Object body) {
        return exchange(m, path, body, owner, ws);
    }

    private UUID createBot(String botToken) {
        var res = call(HttpMethod.POST, "/api/connections", Map.of("kind", "telegram", "name", "Bot", "token", botToken));
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(res.getBody(), "$.id"));
    }

    private String linkCode() {
        var res = call(HttpMethod.POST, "/api/telegram/link-code", null);
        assertThat(res.getStatusCode().value()).as(res.getBody()).isEqualTo(201);
        return JsonPath.read(res.getBody(), "$.code");
    }

    private void say(long chat, String text) {
        fake.push(token, Map.of("message", Map.of("message_id", nextMessage++, "chat", Map.of("id", chat, "type", "private"), "text", text)));
    }

    private void link() {
        link(linkCode());
    }

    private void link(String code) {
        say(chatId, "/start " + code);
        await().atMost(Duration.ofSeconds(10)).until(() -> db.sql("SELECT count(*) FROM telegram_links WHERE workspace_id = ?")
                .param(ws).query(Integer.class).single() == 1);
        await().atMost(Duration.ofSeconds(10)).until(() -> !fake.sent(token, chatId).isEmpty()); // lời chào đã đi
    }

    private long offset(UUID bot) {
        return db.sql("SELECT coalesce((meta->>'offset')::bigint, 0) FROM connections WHERE id = ?").param(bot).query(Long.class).single();
    }

    private long lastUpdateId() {
        return lastUpdateId(token);
    }

    private long lastUpdateId(String botToken) {
        var list = fake.updates.get(botToken);
        return ((Number) list.get(list.size() - 1).get("update_id")).longValue();
    }

    @Test void createValidatesTokenWithGetMeAndKeepsOnePerWorkspace() {
        var bad = call(HttpMethod.POST, "/api/connections", Map.of("kind", "telegram", "name", "Bot", "token", "123:bad" + "x".repeat(30)));
        assertThat(bad.getStatusCode().value()).isEqualTo(400);
        assertThat(JsonPath.<String>read(bad.getBody(), "$.error")).isEqualTo("Token Telegram không hợp lệ");
        // Token sai định dạng không được ghép vào URL gọi đi.
        int before = fake.calls.size();
        assertThat(call(HttpMethod.POST, "/api/connections", Map.of("kind", "telegram", "name", "B", "token", "1:abc/../x")).getStatusCode().value())
                .isEqualTo(400);
        assertThat(fake.calls).hasSize(before);

        UUID id = createBot(token);
        byte[] cred = db.sql("SELECT credentials FROM connections WHERE id = ?").param(id).query(byte[].class).single();
        assertThat(new String(cred, StandardCharsets.ISO_8859_1)).doesNotContain(token);
        assertThat(crypto.decrypt(cred)).isEqualTo(token);
        var list = call(HttpMethod.GET, "/api/connections", null).getBody();
        assertThat(list).doesNotContain(token).contains("vo_test_bot");

        var second = call(HttpMethod.POST, "/api/connections", Map.of("kind", "telegram", "name", "B2", "token", token + "b"));
        assertThat(second.getStatusCode().value()).isEqualTo(409);
    }

    @Test void linkCodeNeedsBot() {
        assertThat(call(HttpMethod.POST, "/api/telegram/link-code", null).getStatusCode().value()).isEqualTo(409);
    }

    @Test void linkFlowEndToEnd(CapturedOutput output) {
        UUID bot = createBot(token);
        assertThat(JsonPath.<Boolean>read(call(HttpMethod.GET, "/api/telegram/link", null).getBody(), "$.linked")).isFalse();
        String code = linkCode();
        assertThat(code).matches("[A-Z2-9]{6}");
        assertThat(db.sql("SELECT count(*) FROM telegram_link_codes WHERE workspace_id = ? AND code_hash = ?").params(ws, code)
                .query(Integer.class).single()).as("chỉ lưu băm").isZero();

        fake.failSendOnce.put(token, true); // lời chào lần đầu hỏng: phải gửi lại, và log lỗi không lộ token/chat_id
        say(chatId, "/start " + code.toLowerCase());
        // Hỏng lần đầu thì lùi 5 s chứ không thử lại mỗi giây (5 giây chập mạng không được làm tin thành failed).
        await().atMost(Duration.ofSeconds(10)).until(() -> db.sql("SELECT attempts FROM telegram_outbox WHERE workspace_id = ?")
                .param(ws).query(Integer.class).list().contains(1));
        assertThat(db.sql("SELECT bool_and(next_attempt_at > now() + interval '3 seconds') FROM telegram_outbox WHERE workspace_id = ? AND status = 'pending'")
                .param(ws).query(Boolean.class).single()).isTrue();
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == 1);
        assertThat((String) fake.sent(token, chatId).get(0).get("text")).startsWith("Đã liên kết Telegram");
        var status = call(HttpMethod.GET, "/api/telegram/link", null).getBody();
        assertThat(JsonPath.<Boolean>read(status, "$.linked")).isTrue();
        assertThat(JsonPath.<String>read(status, "$.botUsername")).isEqualTo("vo_test_bot");
        assertThat(db.sql("SELECT payload->>'via' FROM workspace_events WHERE workspace_id = ? AND type = 'TELEGRAM_LINKED'")
                .param(ws).query(String.class).single()).isEqualTo("telegram");

        // Lệnh không handler nào nhận và /help: trả lời hướng dẫn tiếng Việt, reply vào đúng tin (tin thường là câu hỏi cho Tracker).
        say(chatId, "/xin-chao");
        say(chatId, "/help");
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == 3);
        assertThat(fake.sent(token, chatId).subList(1, 3)).allSatisfy(m -> assertThat((String) m.get("text")).contains("/help"));
        assertThat(fake.sent(token, chatId).get(2)).containsKey("reply_parameters");

        // Tin ra cho owner có nút + ref; reply và bấm nút quay về handler kèm ref của tin đó.
        int queued = telegram.sendToOwners(ws, "Plan chờ duyệt", List.of(List.of(new Telegram.Button("Duyệt", "plan:ok"))),
                Map.of("requirementId", "r-1"));
        assertThat(queued).isEqualTo(1);
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == 4);
        var plan = fake.sent(token, chatId).get(3);
        assertThat(JsonPath.<String>read(plan, "$.reply_markup.inline_keyboard[0][0].callback_data")).isEqualTo("plan:ok");
        long botMessage = db.sql("SELECT telegram_message_id FROM telegram_outbox WHERE workspace_id = ? AND text = 'Plan chờ duyệt' AND status = 'sent'")
                .param(ws).query(Long.class).single();
        fake.push(token, Map.of("message", Map.of("message_id", nextMessage++, "chat", Map.of("id", chatId, "type", "private"),
                "text", "route-me", "reply_to_message", Map.of("message_id", botMessage))));
        fake.push(token, Map.of("callback_query", Map.of("id", "cb1", "data", "plan:ok",
                "message", Map.of("message_id", botMessage, "chat", Map.of("id", chatId, "type", "private")))));
        await().atMost(Duration.ofSeconds(10)).until(() -> routed.size() == 2);
        assertThat(routed.get(0).replyToMessageId()).isEqualTo(botMessage);
        assertThat(routed.get(0).ref()).containsEntry("requirementId", "r-1");
        assertThat(routed.get(1).callbackData()).isEqualTo("plan:ok");
        assertThat(routed.get(1).ref()).containsEntry("requirementId", "r-1");
        assertThat(routed).allSatisfy(in -> assertThat(in.userId()).isNotNull());
        await().atMost(Duration.ofSeconds(5)).until(() -> fake.calls.stream().anyMatch(c -> c.method().equals("answerCallbackQuery")
                && "cb1".equals(c.body().get("callback_query_id"))));
        await().atMost(Duration.ofSeconds(5)).until(() -> offset(bot) == lastUpdateId() + 1);

        assertThat(call(HttpMethod.DELETE, "/api/telegram/link", null).getStatusCode().value()).isEqualTo(204);
        assertThat(JsonPath.<Boolean>read(call(HttpMethod.GET, "/api/telegram/link", null).getBody(), "$.linked")).isFalse();
        assertThat(db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = 'TELEGRAM_UNLINKED'")
                .param(ws).query(Integer.class).single()).isEqualTo(1);
        assertThat(telegram.sendToOwners(ws, "không ai nhận", null, null)).isZero();

        // NFR-3: lỗi gửi đã được log, nhưng không có token hay chat_id.
        assertThat(output.getOut()).contains("send failed").doesNotContain(token).doesNotContain(String.valueOf(chatId));
    }

    @Test void expiredAndReusedCodesAreRejectedSilently() {
        UUID bot = createBot(token);
        String code = linkCode();
        link(code);
        // Mã đã dùng: chat khác gửi lại không liên kết được, không được trả lời.
        long other = chatId + 1;
        say(other, "/start " + code);
        // Mã hết hạn.
        String expired = linkCode();
        db.sql("UPDATE telegram_link_codes SET expires_at = now() - interval '1 minute' WHERE workspace_id = ?").param(ws).update();
        long third = chatId + 2;
        say(third, "/start " + expired);
        await().atMost(Duration.ofSeconds(10)).until(() -> offset(bot) == lastUpdateId() + 1);
        assertThat(db.sql("SELECT chat_id FROM telegram_links WHERE workspace_id = ?").param(ws).query(Long.class).list()).containsExactly(chatId);
        assertThat(fake.sent(token, other)).isEmpty();
        assertThat(fake.sent(token, third)).isEmpty();
        assertThat(db.sql("SELECT count(*) FROM telegram_link_codes WHERE workspace_id = ?").param(ws).query(Integer.class).single())
                .as("mã hết hạn cũng bị huỷ khi dùng").isZero();
    }

    @Test void strangersAndGroupChatsAreIgnored() {
        UUID bot = createBot(token);
        link();
        long stranger = chatId + 10;
        say(stranger, "cho tôi xem plan");
        say(stranger, "/help");
        // Owner đã liên kết nhưng nói trong nhóm chat: cũng bỏ qua.
        fake.push(token, Map.of("message", Map.of("message_id", nextMessage++, "chat", Map.of("id", chatId, "type", "group"), "text", "/help")));
        await().atMost(Duration.ofSeconds(10)).until(() -> offset(bot) == lastUpdateId() + 1);
        assertThat(fake.sent(token, stranger)).isEmpty();
        // Chỉ có lời chào lúc liên kết, không có trả lời cho tin trong nhóm.
        await().pollDelay(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(3)).until(() -> true);
        assertThat(fake.sent(token, chatId)).hasSize(1);
        assertThat(telegram.sendToOwners(ws, "chỉ owner", null, null)).isEqualTo(1);
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == 2);

        // Owner đã liên kết ở workspace này nhắn cho bot của workspace khác: ở đó là người lạ.
        UUID ws2 = UUID.fromString(JsonPath.read(post("/api/workspaces", Map.of("name", "tg-test"), owner).getBody(), "$.id"));
        String token2 = token + "2";
        assertThat(exchange(HttpMethod.POST, "/api/connections", Map.of("kind", "telegram", "name", "Bot2", "token", token2), owner, ws2)
                .getStatusCode().value()).isEqualTo(201);
        UUID bot2 = db.sql("SELECT id FROM connections WHERE workspace_id = ? AND kind = 'telegram'").param(ws2).query(UUID.class).single();
        fake.push(token2, Map.of("message", Map.of("message_id", 1, "chat", Map.of("id", chatId, "type", "private"), "text", "/help")));
        await().atMost(Duration.ofSeconds(10)).until(() -> offset(bot2) == lastUpdateId(token2) + 1);
        assertThat(fake.sent(token2, chatId)).isEmpty();

        // Owner bị hạ xuống member: liên kết còn nhưng không thao tác được, cũng không nhận tin nữa.
        db.sql("UPDATE workspace_members SET role = 'member' WHERE workspace_id = ?").param(ws).update();
        say(chatId, "/help");
        await().atMost(Duration.ofSeconds(10)).until(() -> offset(bot) == lastUpdateId() + 1);
        await().pollDelay(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(3)).until(() -> true);
        assertThat(fake.sent(token, chatId)).hasSize(2);
        assertThat(telegram.sendToOwners(ws, "không còn là owner", null, null)).isZero();
    }

    @Test void anUpdateIsHandledOnceEvenIfDeliveredTwice() {
        UUID bot = createBot(token);
        link();
        var poller = poller(context);
        poller.stop();
        try {
            // Như lúc chuyển giao lock: hai thread cùng nhận một update. Offset có điều kiện để chỉ một lần có hiệu lực.
            long id = fake.ids.incrementAndGet();
            var update = Map.<String, Object>of("update_id", id,
                    "message", Map.of("message_id", 99, "chat", Map.of("id", chatId, "type", "private"), "text", "/help"));
            telegram.handle(bot, ws, update);
            telegram.handle(bot, ws, update);
            assertThat(offset(bot)).isEqualTo(id + 1);
            assertThat(db.sql("SELECT count(*) FROM telegram_outbox WHERE workspace_id = ? AND reply_to_message_id = 99")
                    .param(ws).query(Integer.class).single()).isEqualTo(1);
        } finally {
            poller.start();
        }
    }

    @Test void ownerReplyToMeetingMessageSpeaksInMeeting() {
        createBot(token);
        link();
        for (String slug : List.of("tglead", "tgdev"))
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature)
                    VALUES (?, ?, ?, 'Dev', 'robot', 'p', 'demo', 0.5)""").params(ws, slug, "Agent " + slug).update();
        var wf = call(HttpMethod.POST, "/api/workflows", Map.of("name", "Flow", "steps", List.of(
                Map.of("id", "m", "type", "meeting", "label", "Họp", "options", Map.of("roundsDefault", 1, "roundsMax", 1)),
                Map.of("id", "r", "type", "report", "label", "Báo cáo", "options", Map.of()))));
        var team = call(HttpMethod.POST, "/api/teams", Map.of("name", "T", "leader", "tglead", "members", List.of("tgdev"),
                "workflowId", JsonPath.read(wf.getBody(), "$.id")));
        var req = call(HttpMethod.POST, "/api/requirements", Map.of("teamId", JsonPath.read(team.getBody(), "$.id"), "title", "Họp thử", "body", "x"));
        assertThat(req.getStatusCode().value()).as(req.getBody()).isEqualTo(201);
        UUID meeting = db.sql("SELECT id FROM meetings WHERE workspace_id = ?").param(ws).query(UUID.class).single();

        // Chờ dòng outbox đã ghi 'sent' chứ không chờ fake nhận tin: poller ghi DB sau khi gọi API (CI từng đọc trước lúc ghi).
        long botMessage = await().atMost(Duration.ofSeconds(10)).until(() -> db.sql(
                "SELECT telegram_message_id FROM telegram_outbox WHERE workspace_id = ? AND ref->>'meetingId' = ? AND status = 'sent'")
                .params(ws, meeting.toString()).query(Long.class).optional().orElse(null), java.util.Objects::nonNull);
        int before = fake.sent(token, chatId).size();
        fake.push(token, Map.of("message", Map.of("message_id", nextMessage++, "chat", Map.of("id", chatId, "type", "private"),
                "text", "Nhớ làm cả bản mobile", "reply_to_message", Map.of("message_id", botMessage))));
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == before + 1);
        assertThat((String) fake.sent(token, chatId).get(before).get("text")).isEqualTo("Đã ghi vào cuộc họp");
        assertThat(db.sql("SELECT text FROM meeting_turns WHERE meeting_id = ? AND speaker_user_id IS NOT NULL").param(meeting)
                .query(String.class).single()).isEqualTo("Nhớ làm cả bản mobile");
        assertThat(db.sql("SELECT count(*) FROM workspace_events WHERE workspace_id = ? AND type = 'MEETING_TURN'").param(ws)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test void unlinkDropsMessagesNotYetSent() {
        createBot(token);
        link();
        var poller = poller(context);
        poller.stop();
        try {
            assertThat(telegram.sendToOwners(ws, "chưa kịp gửi", null, null)).isEqualTo(1);
            assertThat(call(HttpMethod.DELETE, "/api/telegram/link", null).getStatusCode().value()).isEqualTo(204);
            assertThat(db.sql("SELECT count(*) FROM telegram_outbox WHERE workspace_id = ? AND status = 'pending'")
                    .param(ws).query(Integer.class).single()).isZero();
        } finally {
            poller.start();
        }
    }

    @Test void onlyOneInstancePollsABotAndTheOtherTakesOver() {
        var b = new SpringApplicationBuilder(VirtualOfficeApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(), "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--app.jwt-secret=test-jwt-secret-0123456789abcdef0123456789",
                "--app.internal-token=test-internal-token-0123456789abcdef0123",
                "--app.admin-email=admin@example.com", "--app.admin-password=password123",
                "--app.master-key=MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=",
                "--app.telegram.api-base=" + fake.base(), "--app.telegram.poller-enabled=true", "--app.telegram.poll-timeout=1");
        var poller = poller(context);
        try {
            UUID bot = createBot(token);
            link();
            // Vài vòng long polling (1 s) với hai instance cùng chạy: không lúc nào có hai getUpdates của bot này.
            await().atMost(Duration.ofSeconds(15)).until(() -> fake.polls.getOrDefault(token, new AtomicInteger()).get() >= 6);
            assertThat(fake.maxInflight.get(token).get()).isEqualTo(1);
            assertThat(fake.sent(token, chatId)).as("update được xử lý đúng một lần").hasSize(1);
            assertThat(db.sql("SELECT pg_try_advisory_lock(hashtext('telegram:' || ?))").param(bot.toString()).query(Boolean.class).single())
                    .as("lock đang do một instance giữ").isFalse();

            // Instance này dừng (như deploy): instance kia nhận bot, update mới vẫn được trả lời.
            poller.stop();
            int polled = fake.polls.get(token).get();
            say(chatId, "/help");
            await().atMost(Duration.ofSeconds(15)).until(() -> fake.sent(token, chatId).size() == 2);
            assertThat(fake.polls.get(token).get()).isGreaterThan(polled);
            assertThat(fake.maxInflight.get(token).get()).isEqualTo(1);
        } finally {
            b.close();
            poller.start();
        }
    }

    @Test void outboxSurvivesRestart() {
        createBot(token);
        link();
        var poller = poller(context);
        poller.stop();
        try {
            assertThat(telegram.sendToOwners(ws, "Báo cáo cuối", null, Map.of())).isEqualTo(1);
            await().pollDelay(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).until(() -> true);
            assertThat(fake.sent(token, chatId)).hasSize(1); // chỉ lời chào; poller đang tắt nên tin còn trong hàng đợi
        } finally {
            poller.start();
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == 2);
        await().pollDelay(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).until(() -> true);
        assertThat(fake.sent(token, chatId)).hasSize(2);
        assertThat((String) fake.sent(token, chatId).get(1).get("text")).isEqualTo("Báo cáo cuối");
        assertThat(db.sql("SELECT status FROM telegram_outbox WHERE workspace_id = ? AND text = 'Báo cáo cuối'").param(ws)
                .query(String.class).single()).isEqualTo("sent");
    }

    @Test void plainTextIsAStatusQuestionForTheTrackerAnsweredAsAReply() {
        createBot(token);
        link();
        int before = fake.sent(token, chatId).size();
        long asked = nextMessage;
        say(chatId, "nhóm Core đang ở đâu");
        UUID task = await().atMost(Duration.ofSeconds(10)).until(() -> db.sql("""
                SELECT t.id FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE t.workspace_id = ? AND a.slug = 'tracker'""")
                .param(ws).query(UUID.class).optional().orElse(null), java.util.Objects::nonNull);
        assertThat(db.sql("SELECT input FROM tasks WHERE id = ?").param(task).query(String.class).single()).isEqualTo("nhóm Core đang ở đâu");
        assertThat(fake.sent(token, chatId)).hasSize(before); // chưa trả lời gì cho tới khi Tracker xong

        UUID exec = db.sql("""
                UPDATE agent_executions SET status = 'running', worker_id = 'w-tg', claimed_at = now(), attempts = 1
                WHERE task_id = ? RETURNING id""").param(task).query(UUID.class).single();
        assertThat(postInternal("/internal/executions/" + exec + "/events", Map.of("workerId", "w-tg", "type", "TASK_COMPLETED",
                "payload", Map.of("result", "Nhóm Core: không có việc đang chạy."))).getStatusCode().value()).isEqualTo(202);
        await().atMost(Duration.ofSeconds(10)).until(() -> fake.sent(token, chatId).size() == before + 1);
        var answer = fake.sent(token, chatId).get(before);
        assertThat((String) answer.get("text")).isEqualTo("Nhóm Core: không có việc đang chạy.");
        assertThat(answer.get("reply_parameters").toString()).contains("message_id=" + asked);
        assertThat(db.sql("SELECT count(*) FROM status_questions WHERE workspace_id = ?").param(ws).query(Long.class).single()).isZero();
    }

    private static SmartLifecycle poller(ApplicationContext ctx) {
        return (SmartLifecycle) ctx.getBean("telegramPoller");
    }
}
