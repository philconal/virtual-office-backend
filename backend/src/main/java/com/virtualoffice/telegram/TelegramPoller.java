package com.virtualoffice.telegram;

import com.virtualoffice.connection.Crypto;
import com.virtualoffice.connection.TelegramClient;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Long polling {@code getUpdates} cho bot của mọi workspace và gửi {@code telegram_outbox} (thiết kế mục 7, D6, NFR-2).
 * Một instance chỉ poll bot mà nó giữ được {@code pg_try_advisory_lock(hashtext('telegram:<id>'))}. Mọi lock nằm trên MỘT
 * kết nối riêng của instance (lock theo phiên): kết nối chết thì Postgres nhả hết lock và instance khác nhận bot. Khoảng
 * chồng lúc chuyển giao (instance cũ chưa biết mình mất lock) không gây trùng: offset có điều kiện trong
 * {@link Telegram#handle} và khoá dòng của {@code telegram_outbox} khi gửi.
 * Thread "telegram-poller" giữ kết nối lock, mỗi giây: kiểm kết nối, nhận bot mới, nhả bot đã xoá, gửi hàng đợi.
 * Mỗi bot đang giữ có một thread long polling riêng.
 */
@Component
class TelegramPoller implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(TelegramPoller.class);
    // Gửi hỏng bấy nhiêu lần (lùi dần, tổng ~7 phút) thì bỏ (failed) để một tin hỏng không chặn mãi các tin sau của workspace.
    private static final int MAX_ATTEMPTS = 5;

    private final class Bot {
        final UUID id;
        final UUID workspaceId;
        // Giải mã khi nhận bot; không có toString in token.
        final String token;
        Thread thread;

        Bot(UUID id, UUID workspaceId, String token) {
            this.id = id;
            this.workspaceId = workspaceId;
            this.token = token;
        }
    }

    private final DataSource dataSource;
    private final JdbcClient db;
    private final Crypto crypto;
    private final TelegramClient api;
    private final Telegram telegram;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final int pollTimeout;
    private final boolean enabled;
    private final Map<UUID, Bot> bots = new ConcurrentHashMap<>();
    private volatile boolean running;
    private Thread supervisor;

    TelegramPoller(DataSource dataSource, JdbcClient db, Crypto crypto, TelegramClient api, Telegram telegram, JsonMapper json,
            PlatformTransactionManager tm, @Value("${app.telegram.poll-timeout}") int pollTimeout, @Value("${app.telegram.poller-enabled}") boolean enabled) {
        this.dataSource = dataSource;
        this.db = db;
        this.crypto = crypto;
        this.api = api;
        this.telegram = telegram;
        this.json = json;
        this.tx = new TransactionTemplate(tm);
        this.pollTimeout = pollTimeout;
        this.enabled = enabled;
    }

    @Override
    public synchronized void start() {
        if (!enabled || running) return;
        running = true;
        supervisor = Thread.ofPlatform().name("telegram-poller").daemon().start(this::supervise);
    }

    /** Chờ thread dừng hẳn: lúc trả về, lock đã nhả và instance khác nhận được bot ngay. */
    @Override
    public synchronized void stop() {
        if (!running) return;
        running = false;
        supervisor.interrupt();
        try {
            supervisor.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void supervise() {
        while (running) {
            try (Connection lock = dataSource.getConnection()) {
                try {
                    while (running) {
                        tick(lock);
                        Thread.sleep(1000);
                    }
                } finally {
                    // Dừng thread poll TRƯỚC khi nhả lock, để instance khác không poll chồng lúc chuyển giao.
                    releaseAll();
                    // Kết nối về pool vẫn sống (cùng phiên) nên lock không tự nhả: nhả tay.
                    try (var st = lock.createStatement()) {
                        st.execute("SELECT pg_advisory_unlock_all()");
                    } catch (SQLException ignored) {
                        // kết nối đã chết thì phiên đã hết, lock đã nhả
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (!running) return;
                log.warn("Telegram poller lost its lock connection, retrying: {}", e.getClass().getSimpleName());
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void tick(Connection lock) throws SQLException {
        var current = new LinkedHashMap<UUID, UUID>();
        db.sql("SELECT id, workspace_id FROM connections WHERE kind = 'telegram'")
                .query((rs, i) -> current.put(rs.getObject("id", UUID.class), rs.getObject("workspace_id", UUID.class))).list();
        try (var st = lock.createStatement()) {
            st.execute("SELECT 1"); // kết nối lock chết thì ném ở đây, kể cả khi không có bot mới cần khoá
        }
        for (var b : List.copyOf(bots.values()))
            if (!current.containsKey(b.id) || !b.thread.isAlive()) release(lock, b);
        for (var e : current.entrySet())
            if (!bots.containsKey(e.getKey()) && advisory(lock, "pg_try_advisory_lock", e.getKey())) acquire(lock, e.getKey(), e.getValue());
        drain();
    }

    private void acquire(Connection lock, UUID id, UUID workspaceId) throws SQLException {
        String token;
        try {
            token = crypto.decrypt(db.sql("SELECT credentials FROM connections WHERE id = ?").param(id).query(byte[].class).single());
        } catch (RuntimeException e) {
            // MASTER_KEY đổi hoặc kết nối vừa bị xoá: nhả lock, lần quét sau thử lại.
            log.warn("Telegram connection {} unusable: {}", id, e.getClass().getSimpleName());
            advisory(lock, "pg_advisory_unlock", id);
            return;
        }
        var bot = new Bot(id, workspaceId, token);
        bot.thread = Thread.ofVirtual().name("telegram-" + id).start(() -> poll(bot));
        bots.put(id, bot);
    }

    private void release(Connection lock, Bot b) throws SQLException {
        stopThread(b);
        bots.remove(b.id);
        advisory(lock, "pg_advisory_unlock", b.id);
    }

    private void releaseAll() {
        bots.values().forEach(this::stopThread);
        bots.clear();
    }

    private void stopThread(Bot b) {
        b.thread.interrupt();
        try {
            b.thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean advisory(Connection lock, String fn, UUID id) throws SQLException {
        try (var ps = lock.prepareStatement("SELECT " + fn + "(hashtext('telegram:' || ?))")) {
            ps.setString(1, id.toString());
            try (var rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void poll(Bot b) {
        long backoff = 1000;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                long offset = db.sql("SELECT coalesce((meta->>'offset')::bigint, 0) FROM connections WHERE id = ?")
                        .param(b.id).query(Long.class).single();
                var updates = (List<Map<String, Object>>) api.call(b.token, "getUpdates",
                        Map.of("offset", offset, "timeout", pollTimeout, "allowed_updates", List.of("message", "callback_query")));
                backoff = 1000;
                for (var u : updates == null ? List.<Map<String, Object>>of() : updates) {
                    long updateId = ((Number) u.get("update_id")).longValue();
                    try {
                        // Offset đi cùng transaction của handle: xử lý đúng một lần, restart không xử lý lại update đã xong.
                        telegram.handle(b.id, b.workspaceId, u);
                    } catch (RuntimeException e) {
                        // Đang dừng (lỗi do bị ngắt): giữ offset để instance nhận bot sau xử lý lại update này.
                        if (Thread.currentThread().isInterrupted()) return;
                        // Bỏ qua update lỗi thay vì kẹt mãi ở nó; không log nội dung (có chat_id, lời owner).
                        log.warn("Telegram update {} of connection {} failed: {}", updateId, b.id, TelegramClient.describe(e));
                        telegram.advanceOffset(b.id, updateId);
                    }
                    if (u.get("callback_query") instanceof Map<?, ?> cb) answerCallback(b, cb.get("id"));
                }
            } catch (RuntimeException e) {
                if (!running || Thread.currentThread().isInterrupted()) return;
                log.warn("Telegram getUpdates failed for connection {}: {}", b.id, TelegramClient.describe(e));
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
                backoff = Math.min(backoff * 2, 30_000);
            }
        }
    }

    // Tắt vòng xoay chờ trên nút của owner; lỗi ở đây không ảnh hưởng gì nên chỉ bỏ qua.
    private void answerCallback(Bot b, Object callbackId) {
        try {
            api.call(b.token, "answerCallbackQuery", Map.of("callback_query_id", callbackId));
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Gửi tin đang chờ của các bot instance này giữ, theo thứ tự id. Một tin lỗi thì dừng workspace đó tới lượt sau để
     * không gửi lệch thứ tự. Mỗi tin gửi trong transaction giữ khoá dòng tới khi ghi 'sent': lúc chuyển giao lock (Postgres
     * đã nhả lock của instance cũ mà nó chưa biết) hai instance không gửi trùng một tin. Sập giữa lúc Telegram nhận và lúc
     * commit thì tin đi lại một lần (at-least-once, Bot API không có khoá chống trùng).
     * ponytail: gửi tuần tự trên thread quét; nhiều workspace đông tin thì tách thread gửi theo bot.
     */
    private void drain() {
        if (bots.isEmpty()) return;
        var byWorkspace = new LinkedHashMap<UUID, Bot>();
        bots.values().forEach(b -> byWorkspace.put(b.workspaceId, b));
        var pending = db.sql("""
                SELECT id, workspace_id, next_attempt_at <= now() AS due FROM telegram_outbox
                WHERE status = 'pending' AND workspace_id IN (:ws) ORDER BY id LIMIT 100""")
                .param("ws", byWorkspace.keySet()).query().listOfRows();
        Set<Object> stalled = new HashSet<>();
        for (var p : pending) {
            if (!running) return;
            // Tin đầu chưa tới giờ thử lại thì cả workspace chờ: tin sau không được vượt lên trước.
            if (!(Boolean) p.get("due")) stalled.add(p.get("workspace_id"));
            if (stalled.contains(p.get("workspace_id"))) continue;
            var bot = byWorkspace.get((UUID) p.get("workspace_id"));
            if (Boolean.FALSE.equals(tx.execute(s -> send(bot, (Long) p.get("id"))))) stalled.add(p.get("workspace_id"));
        }
    }

    /** @return {@code false} khi gửi hỏng (dừng workspace tới lượt sau) */
    @SuppressWarnings("unchecked")
    private boolean send(Bot bot, long id) {
        // Chờ khoá nếu instance khác đang gửi đúng tin này; nó commit 'sent' thì điều kiện status loại tin ra.
        var found = db.sql("""
                SELECT chat_id, text, reply_markup::text AS markup, reply_to_message_id FROM telegram_outbox
                WHERE id = ? AND status = 'pending' FOR UPDATE""").param(id).query().listOfRows();
        if (found.isEmpty()) return true;
        var row = found.get(0);
        var body = new LinkedHashMap<String, Object>();
        body.put("chat_id", row.get("chat_id"));
        body.put("text", row.get("text"));
        if (row.get("markup") != null) body.put("reply_markup", json.readValue((String) row.get("markup"), Map.class));
        if (row.get("reply_to_message_id") != null)
            body.put("reply_parameters", Map.of("message_id", row.get("reply_to_message_id"), "allow_sending_without_reply", true));
        try {
            var sent = (Map<String, Object>) api.call(bot.token, "sendMessage", body);
            db.sql("UPDATE telegram_outbox SET status = 'sent', attempts = attempts + 1, telegram_message_id = ?, sent_at = now() WHERE id = ?")
                    .params(((Number) sent.get("message_id")).longValue(), id).update();
            return true;
        } catch (RuntimeException e) {
            if (!running) return false; // bị ngắt vì đang dừng: không tính là một lần gửi hỏng
            String error = TelegramClient.describe(e);
            log.warn("Telegram outbox {} send failed: {}", id, error);
            db.sql("""
                    UPDATE telegram_outbox SET attempts = attempts + 1, last_error = ?,
                      next_attempt_at = now() + make_interval(secs => 5 * power(4, attempts)),
                      status = CASE WHEN attempts + 1 >= ? THEN 'failed' ELSE status END
                    WHERE id = ?""").params(error, MAX_ATTEMPTS, id).update();
            return false;
        }
    }
}
