package com.virtualoffice.requirement;

import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.task.Tasks;
import com.virtualoffice.telegram.Telegram;
import com.virtualoffice.telegram.TelegramHandler;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Câu hỏi trạng thái (FR-8.5, thiết kế D5): agent Tracker trả lời bằng lời, chỉ từ {@link StatusOverview}. Trên web owner
 * hỏi Tracker như mọi agent (giao task); trên Telegram, tin thường không thuộc luồng nào khác là câu hỏi cho Tracker, câu
 * trả lời reply vào đúng tin đó khi task xong.
 */
@RestController
public class StatusQuestions {
    public static final String TRACKER = "tracker";
    static final String TOOL = "status_overview";

    private final JdbcClient db;
    private final StatusOverview overview;
    private final Tasks tasks;
    private final Telegram telegram;

    StatusQuestions(JdbcClient db, StatusOverview overview, Tasks tasks, Telegram telegram) {
        this.db = db;
        this.overview = overview;
        this.tasks = tasks;
        this.telegram = telegram;
    }

    /** Tool {@code status_overview} của worker: chỉ execution đang chạy của agent có tool này mới đọc được, và chỉ workspace của nó. */
    @GetMapping("/internal/status-overview")
    StatusOverview.Overview get(@RequestParam UUID executionId, @RequestParam String workerId) {
        var ws = db.sql("""
                SELECT t.workspace_id FROM agent_executions e JOIN tasks t ON t.id = e.task_id
                WHERE e.id = ? AND e.status = 'running' AND e.worker_id = ?
                  AND e.config_snapshot->'tools' @> CAST('[{"name": "status_overview"}]' AS jsonb)""")
                .params(executionId, workerId).query(UUID.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "execution cannot read the status overview"));
        return overview.of(ws);
    }

    /** Sau mọi handler khác: tin thường (không phải lệnh, không reply vào tin của bot có ngữ cảnh) là câu hỏi cho Tracker. */
    @Component
    @Order(100)
    static class Ask implements TelegramHandler {
        private final JdbcClient db;
        private final Tasks tasks;
        private final Telegram telegram;

        Ask(JdbcClient db, Tasks tasks, Telegram telegram) {
            this.db = db;
            this.tasks = tasks;
            this.telegram = telegram;
        }

        @Override
        public boolean handle(Inbound in) {
            if (in.text() == null || in.text().isBlank() || in.text().startsWith("/") || !in.ref().isEmpty()) return false;
            boolean active = db.sql("SELECT EXISTS (SELECT 1 FROM agents WHERE workspace_id = ? AND slug = ? AND archived_at IS NULL)")
                    .params(in.workspaceId(), TRACKER).query(Boolean.class).single();
            if (!active) {
                telegram.reply(in, "Workspace chưa có agent Tracker nên chưa trả lời được câu hỏi trạng thái.", null, null);
                return true;
            }
            UUID task = tasks.create(in.workspaceId(), in.userId(), TRACKER, in.text().strip());
            db.sql("INSERT INTO status_questions (task_id, workspace_id, user_id, chat_id, message_id) VALUES (?, ?, ?, ?, ?)")
                    .params(task, in.workspaceId(), in.userId(), in.chatId(), in.messageId()).update();
            return true;
        }
    }

    @TransactionalEventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onTaskFinished(ExecutionQueue.TaskFinished e) {
        var rows = db.sql("""
                DELETE FROM status_questions q USING tasks t WHERE q.task_id = ? AND t.id = q.task_id
                RETURNING q.workspace_id, q.user_id, q.chat_id, q.message_id, t.status, t.result""").param(e.taskId()).query().listOfRows();
        if (rows.isEmpty()) return;
        var r = rows.get(0);
        String text = "completed".equals(r.get("status")) && r.get("result") != null ? (String) r.get("result")
                : "Tracker chưa trả lời được (" + r.get("status") + "). Hỏi lại sau ít phút.";
        // Owner đã gỡ liên kết hoặc đổi chat thì không gửi: chỉ trả lời đúng chat còn liên kết đã hỏi.
        boolean linked = db.sql("SELECT EXISTS (SELECT 1 FROM telegram_links WHERE workspace_id = ? AND user_id = ? AND chat_id = ?)")
                .params(r.get("workspace_id"), r.get("user_id"), r.get("chat_id")).query(Boolean.class).single();
        if (linked)
            telegram.reply(new TelegramHandler.Inbound((UUID) r.get("workspace_id"), (UUID) r.get("user_id"), (Long) r.get("chat_id"),
                    (Long) r.get("message_id"), null, null, null, Map.of()), text, null, null);
    }
}
