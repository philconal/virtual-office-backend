package com.virtualoffice.telegram;

import com.virtualoffice.execution.ExecutionQueue;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Telegram của workspace (thiết kế mục 7): liên kết owner bằng mã một lần, tin ra qua hàng đợi {@code telegram_outbox}
 * (poller gửi), tin vào từ owner đã liên kết chuyển cho {@link TelegramHandler}.
 */
@Service
public class Telegram {
    /** Nút inline; {@code data} quay về handler qua {@link TelegramHandler.Inbound#callbackData()}. */
    public record Button(String text, String data) {
        public Button {
            // Giới hạn của Telegram: callback_data quá 64 byte thì sendMessage bị từ chối, tin nằm lại hàng đợi tới lúc failed.
            if (data == null || data.isEmpty() || data.getBytes(StandardCharsets.UTF_8).length > 64)
                throw new IllegalArgumentException("callback data must be 1-64 bytes");
        }
    }

    public record LinkCode(String code, OffsetDateTime expiresAt, String botUsername) { }

    public record LinkStatus(boolean linked, OffsetDateTime linkedAt, String botUsername) { }

    static final String HELP = """
            Đây là bot Virtual Office của workspace. Leader sẽ gửi câu hỏi, plan và báo cáo cho bạn ở đây; \
            muốn trả lời thì reply vào đúng tin đó. Hỏi tiến độ thì nhắn bình thường (vd "nhóm A đang ở đâu"), Tracker sẽ trả lời. \
            Gõ /help để xem lại hướng dẫn này.""";

    // Không có 0/O, 1/I/L: owner gõ lại mã bằng tay trên điện thoại.
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    // Giới hạn sendMessage là 4096 ký tự; quá thì Telegram từ chối mãi, nên cắt trước khi vào hàng đợi.
    private static final int MAX_TEXT = 4000;

    private final JdbcClient db;
    private final ExecutionQueue queue;
    private final JsonMapper json;
    private final ObjectProvider<TelegramHandler> handlers;
    private final SecureRandom random = new SecureRandom();

    Telegram(JdbcClient db, ExecutionQueue queue, JsonMapper json, ObjectProvider<TelegramHandler> handlers) {
        this.db = db;
        this.queue = queue;
        this.json = json;
        this.handlers = handlers;
    }

    // ---- API cho task khác ----

    /**
     * Xếp tin cho mọi owner đã liên kết của workspace. Gọi trong transaction của người gọi thì tin chỉ đi khi commit.
     *
     * @param buttons hàng nút inline, {@code null} nếu không có
     * @param ref     ngữ cảnh trả lại cho handler khi owner reply/bấm nút vào tin này, {@code null} nếu không cần
     * @return số tin đã xếp (0 khi workspace chưa có bot hoặc chưa owner nào liên kết)
     */
    public int sendToOwners(UUID workspaceId, String text, List<List<Button>> buttons, Map<String, Object> ref) {
        return db.sql("""
                INSERT INTO telegram_outbox (workspace_id, chat_id, text, reply_markup, ref)
                SELECT l.workspace_id, l.chat_id, :text, CAST(:markup AS jsonb), CAST(:ref AS jsonb)
                FROM telegram_links l
                JOIN workspace_members m ON m.workspace_id = l.workspace_id AND m.user_id = l.user_id AND m.role = 'owner'
                WHERE l.workspace_id = :w
                  AND EXISTS (SELECT 1 FROM connections c WHERE c.workspace_id = l.workspace_id AND c.kind = 'telegram')""")
                .param("w", workspaceId).param("text", clip(text)).param("markup", markup(buttons))
                .param("ref", json.writeValueAsString(ref == null ? Map.of() : ref)).update();
    }

    /** Trả lời đúng chat của tin vào, dạng reply vào tin đó. */
    public void reply(TelegramHandler.Inbound in, String text, List<List<Button>> buttons, Map<String, Object> ref) {
        db.sql("""
                INSERT INTO telegram_outbox (workspace_id, chat_id, text, reply_markup, reply_to_message_id, ref)
                VALUES (:w, :c, :text, CAST(:markup AS jsonb), :r, CAST(:ref AS jsonb))""")
                .param("w", in.workspaceId()).param("c", in.chatId()).param("text", clip(text)).param("markup", markup(buttons))
                .param("r", in.messageId()).param("ref", json.writeValueAsString(ref == null ? Map.of() : ref)).update();
    }

    // ---- Liên kết (FR-9.2) ----

    LinkCode issueLinkCode(UUID workspaceId, UUID userId) {
        String bot = botUsername(workspaceId);
        if (bot == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "Workspace chưa có bot Telegram");
        var code = new StringBuilder();
        for (int i = 0; i < 6; i++) code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        // Mỗi owner chỉ còn một mã sống; dọn luôn mã hết hạn để bảng không phình.
        db.sql("DELETE FROM telegram_link_codes WHERE expires_at < now() OR (user_id = ? AND workspace_id = ?)")
                .params(userId, workspaceId).update();
        var expiresAt = db.sql("""
                INSERT INTO telegram_link_codes (code_hash, user_id, workspace_id, expires_at)
                VALUES (?, ?, ?, now() + interval '10 minutes') RETURNING expires_at""")
                .params(hash(code.toString()), userId, workspaceId).query(OffsetDateTime.class).single();
        return new LinkCode(code.toString(), expiresAt, bot);
    }

    LinkStatus linkStatus(UUID workspaceId, UUID userId) {
        var at = db.sql("SELECT linked_at FROM telegram_links WHERE user_id = ? AND workspace_id = ?")
                .params(userId, workspaceId).query(OffsetDateTime.class).optional();
        return new LinkStatus(at.isPresent(), at.orElse(null), botUsername(workspaceId));
    }

    @Transactional
    void unlink(UUID workspaceId, UUID userId) {
        var chat = db.sql("DELETE FROM telegram_links WHERE user_id = ? AND workspace_id = ? RETURNING chat_id")
                .params(userId, workspaceId).query(Long.class).optional();
        if (chat.isEmpty()) return;
        // Tin chưa gửi cho chat này không đi nữa: owner vừa gỡ liên kết thì không còn nhận nội dung của workspace.
        db.sql("DELETE FROM telegram_outbox WHERE workspace_id = ? AND chat_id = ? AND status = 'pending'")
                .params(workspaceId, chat.get()).update();
        queue.publishWorkspace(workspaceId, "TELEGRAM_UNLINKED", null, Map.of("userId", userId.toString(), "via", "web"));
    }

    private String botUsername(UUID workspaceId) {
        return db.sql("SELECT meta->>'username' FROM connections WHERE workspace_id = ? AND kind = 'telegram'")
                .param(workspaceId).query(String.class).optional().orElse(null);
    }

    // ---- Tin vào (chỉ poller gọi, mỗi update một transaction) ----

    /**
     * Đẩy offset (lưu trong {@code connections.meta}) qua update này nếu chưa qua. Gọi trong {@link #handle} thì offset và
     * mọi thứ handler ghi cùng commit: sập giữa chừng thì update được xử lý lại từ đầu, không nửa vời; hai thread lỡ cùng
     * nhận một update (lúc chuyển giao lock, Postgres đã nhả lock mà instance cũ chưa biết) thì khoá dòng + điều kiện
     * này để đúng một thread xử lý.
     */
    boolean advanceOffset(UUID connectionId, long updateId) {
        return db.sql("""
                UPDATE connections SET meta = jsonb_set(meta, '{offset}', to_jsonb(CAST(:next AS bigint)))
                WHERE id = :id AND coalesce((meta->>'offset')::bigint, 0) <= :u""")
                .param("next", updateId + 1).param("id", connectionId).param("u", updateId).update() > 0;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public void handle(UUID connectionId, UUID workspaceId, Map<String, Object> update) {
        if (!advanceOffset(connectionId, ((Number) update.get("update_id")).longValue())) return;
        var message = (Map<String, Object>) update.get("message");
        var callback = (Map<String, Object>) update.get("callback_query");
        var chatMessage = message != null ? message : callback != null ? (Map<String, Object>) callback.get("message") : null;
        if (chatMessage == null || !(chatMessage.get("chat") instanceof Map<?, ?> chat)) return;
        // Chỉ chat riêng: trong nhóm chat thì ai trong nhóm cũng nói được thay owner.
        if (!"private".equals(chat.get("type"))) return;
        long chatId = ((Number) chat.get("id")).longValue();
        String text = message == null ? null : (String) message.get("text");
        if (text != null && text.startsWith("/start ")) {
            link(workspaceId, chatId, ((Number) message.get("message_id")).longValue(), text.substring(7).strip());
            return;
        }
        var user = db.sql("""
                SELECT l.user_id FROM telegram_links l
                JOIN workspace_members m ON m.workspace_id = l.workspace_id AND m.user_id = l.user_id AND m.role = 'owner'
                WHERE l.workspace_id = ? AND l.chat_id = ?""").params(workspaceId, chatId).query(UUID.class).optional();
        // Người lạ (hoặc owner đã bị hạ quyền): bỏ qua, không trả lời gì để không lộ bot đang phục vụ ai (FR-9.3).
        if (user.isEmpty()) return;
        Long replyTo = message != null && message.get("reply_to_message") instanceof Map<?, ?> r
                ? ((Number) r.get("message_id")).longValue() : null;
        long messageId = ((Number) chatMessage.get("message_id")).longValue();
        Long botMessage = callback != null ? Long.valueOf(messageId) : replyTo;
        var in = new TelegramHandler.Inbound(workspaceId, user.get(), chatId, messageId, text, replyTo,
                callback == null ? null : (String) callback.get("data"), botMessage == null ? Map.of() : ref(workspaceId, chatId, botMessage));
        if (!"/help".equals(text))
            for (var h : (Iterable<TelegramHandler>) handlers.orderedStream()::iterator)
                if (h.handle(in)) return;
        reply(in, HELP, null, null);
    }

    /** {@code /start <mã>}: mã sai, hết hạn hoặc đã dùng thì im lặng như người lạ. */
    private void link(UUID workspaceId, long chatId, long messageId, String code) {
        // Xoá ngay khi đọc: mã dùng đúng một lần kể cả khi hết hạn, hai update cùng mã chỉ một cái lấy được dòng.
        var row = db.sql("DELETE FROM telegram_link_codes WHERE code_hash = ? AND workspace_id = ? RETURNING user_id, expires_at > now() AS valid")
                .params(hash(code.toUpperCase()), workspaceId).query().listOfRows();
        if (row.isEmpty() || !(Boolean) row.get(0).get("valid")) return;
        UUID userId = (UUID) row.get(0).get("user_id");
        boolean owner = db.sql("SELECT EXISTS (SELECT 1 FROM workspace_members WHERE workspace_id = ? AND user_id = ? AND role = 'owner')")
                .params(workspaceId, userId).query(Boolean.class).single();
        if (!owner) return;
        // Chat này trước đó của owner khác (đổi người dùng điện thoại): người mới giữ, người cũ mất liên kết.
        db.sql("DELETE FROM telegram_links WHERE workspace_id = ? AND chat_id = ? AND user_id <> ?").params(workspaceId, chatId, userId).update();
        db.sql("""
                INSERT INTO telegram_links (user_id, workspace_id, chat_id) VALUES (?, ?, ?)
                ON CONFLICT (user_id, workspace_id) DO UPDATE SET chat_id = EXCLUDED.chat_id, linked_at = now()""")
                .params(userId, workspaceId, chatId).update();
        queue.publishWorkspace(workspaceId, "TELEGRAM_LINKED", null, Map.of("userId", userId.toString(), "via", "telegram"));
        reply(new TelegramHandler.Inbound(workspaceId, userId, chatId, messageId, null, null, null, Map.of()),
                "Đã liên kết Telegram với Virtual Office. " + HELP, null, null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> ref(UUID workspaceId, long chatId, long telegramMessageId) {
        return db.sql("SELECT ref::text FROM telegram_outbox WHERE workspace_id = ? AND chat_id = ? AND telegram_message_id = ? ORDER BY id DESC LIMIT 1")
                .params(workspaceId, chatId, telegramMessageId).query(String.class).optional()
                .map(s -> (Map<String, Object>) json.readValue(s, Map.class)).orElse(Map.of());
    }

    private String markup(List<List<Button>> buttons) {
        if (buttons == null || buttons.isEmpty()) return null;
        var rows = buttons.stream().map(row -> row.stream().map(b -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("text", b.text());
            m.put("callback_data", b.data());
            return m;
        }).toList()).toList();
        return json.writeValueAsString(Map.of("inline_keyboard", rows));
    }

    private static String clip(String text) {
        return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT - 1) + "…";
    }

    private static String hash(String code) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
