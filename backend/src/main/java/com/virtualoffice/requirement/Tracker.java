package com.virtualoffice.requirement;

import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.task.Tasks;
import com.virtualoffice.telegram.Telegram;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tracker luật (thiết kế D5, mục 6; FR-8.2–8.4, NFR-2). Mỗi phút dựng danh sách vấn đề đang có từ trạng thái tổng quát (không
 * đọc biên bản, kết quả, nội dung tin nhắn), mở cảnh báo cho vấn đề mới và đóng cảnh báo của vấn đề đã hết. Chạy trên mọi
 * instance: index duy nhất của cảnh báo đang mở để đúng một instance chèn được, và chỉ instance đó tạo task cho leader. Không
 * tự hành động: leader quyết (task {@code alert_decision}), tracker chỉ thực hiện quyết định đó.
 */
@Service
public class Tracker {
    private static final Logger log = LoggerFactory.getLogger(Tracker.class);

    static final Map<String, String> LABEL = Map.of(
            "part_failed", "Phần việc lỗi hoặc bị huỷ",
            "part_overdue", "Phần việc quá hạn",
            "agent_stalled", "Agent mất kết nối giữa chừng (task phải chạy lại)",
            "meeting_turn_waiting", "Lượt họp chờ quá 15 phút vì agent đang bận",
            "approval_waiting", "Chờ owner duyệt \"Hỏi trước\" quá 4 giờ",
            "budget", "Workspace đã hết hạn mức tháng",
            "person_unavailable", "Người thật cần cho bước chưa sẵn sàng quá hạn bước",
            "step_blocked", "Bước bị chặn vì task của bước lỗi");

    /**
     * Mọi vấn đề hiện có: (yêu cầu, phần việc hoặc null, loại, mô tả ngắn). Chỉ yêu cầu đang chạy hoặc chờ owner; yêu cầu đã
     * kết thúc thì cảnh báo của nó tự đóng ở lượt quét sau.
     */
    private static final String PROBLEMS = """
            WITH live AS (SELECT id, workspace_id, step_state FROM requirements WHERE status IN ('active', 'waiting_owner', 'waiting_person'))
            SELECT l.id AS requirement_id, p.id AS part_id, 'part_failed' AS kind,
              '"' || p.title || '" (' || coalesce(a.slug, '?') || '): ' || p.status AS detail
            FROM live l JOIN requirement_parts p ON p.requirement_id = l.id LEFT JOIN agents a ON a.id = p.agent_id
            WHERE p.status IN ('failed', 'cancelled')
            UNION ALL
            SELECT l.id, p.id, 'part_overdue', '"' || p.title || '" (' || coalesce(a.slug, '?') || ') quá hạn từ '
              || to_char(p.due_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI') || ' UTC'
            FROM live l JOIN requirement_parts p ON p.requirement_id = l.id LEFT JOIN agents a ON a.id = p.agent_id
            WHERE p.status IN ('running', 'waiting_person') AND p.due_at < now()
            UNION ALL
            SELECT DISTINCT ON (l.id, p.id) l.id, p.id, 'agent_stalled', coalesce(a.slug, '?') || ' mất heartbeat, task đang chờ chạy lại'
            FROM live l JOIN tasks t ON t.requirement_id = l.id JOIN agent_executions e ON e.task_id = t.id
              JOIN agents a ON a.id = t.agent_id LEFT JOIN requirement_parts p ON p.task_id = t.id
            WHERE e.status = 'queued' AND e.attempts > 0
            UNION ALL
            SELECT l.id, NULL, 'meeting_turn_waiting', 'Lượt của ' || a.slug || ' chờ từ ' || to_char(t.created_at AT TIME ZONE 'UTC', 'HH24:MI') || ' UTC'
            FROM live l JOIN meetings m ON m.requirement_id = l.id AND m.status = 'running'
              JOIN tasks t ON t.id = CAST(l.step_state->>'taskId' AS uuid) JOIN agent_executions e ON e.task_id = t.id
              JOIN agents a ON a.id = t.agent_id
            WHERE e.status = 'queued' AND t.created_at < now() - interval '15 minutes'
            UNION ALL
            SELECT DISTINCT ON (l.id) l.id, NULL, 'approval_waiting', a.slug || ' chờ duyệt công cụ ' || ap.tool
            FROM live l JOIN tasks t ON t.requirement_id = l.id JOIN agent_executions e ON e.task_id = t.id
              JOIN agent_approvals ap ON ap.execution_id = e.id JOIN agents a ON a.id = t.agent_id
            WHERE ap.status = 'pending' AND ap.created_at < now() - interval '4 hours'
            UNION ALL
            SELECT r.id, NULL, 'person_unavailable', (r.step_state->'person'->>'agent') || ' ' || coalesce(r.step_state->'person'->>'availability', '?')
              || ' từ ' || to_char(r.updated_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI') || ' UTC'
            FROM requirements r JOIN workflow_versions v ON v.id = r.workflow_version_id
            WHERE r.status = 'waiting_person' AND v.steps->r.step_index->'options'->>'dueInHours' IS NOT NULL
              AND r.updated_at < now() - make_interval(hours => (v.steps->r.step_index->'options'->>'dueInHours')::int)
            UNION ALL
            SELECT l.id, NULL, 'budget', 'Đã dùng ' || s.spent || ' / ' || w.monthly_budget_usd || ' USD tháng này'
            FROM live l JOIN workspaces w ON w.id = l.workspace_id
              JOIN LATERAL (SELECT coalesce(sum(cost_usd), 0)::numeric(10,2) AS spent FROM usage_records u
                            WHERE u.workspace_id = w.id AND u.created_at >= date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC') s ON true
            WHERE s.spent >= w.monthly_budget_usd
            UNION ALL
            SELECT r.id, NULL, 'step_blocked', coalesce(r.history->-1->>'reason', 'không rõ lý do')
            FROM requirements r WHERE r.status = 'blocked'""";

    private final JdbcClient db;
    private final RequirementEngine engine;
    private final Tasks tasks;
    private final ExecutionQueue queue;
    private final Telegram telegram;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final String webUrl;

    Tracker(JdbcClient db, RequirementEngine engine, Tasks tasks, ExecutionQueue queue, Telegram telegram, JsonMapper json,
            PlatformTransactionManager tm, @Value("${app.web-url:}") String webUrl) {
        this.db = db;
        this.webUrl = webUrl.endsWith("/") ? webUrl.substring(0, webUrl.length() - 1) : webUrl;
        this.json = json;
        this.engine = engine;
        this.tasks = tasks;
        this.queue = queue;
        this.telegram = telegram;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void scheduled() {
        try {
            scan();
        } catch (RuntimeException e) {
            log.warn("Tracker scan failed, retrying next minute", e);
        }
    }

    /** Một lượt quét: đóng cảnh báo hết vấn đề, mở cảnh báo mới. Trả số cảnh báo instance này mở. */
    public int scan() {
        return tx.execute(s -> {
            db.sql("""
                    UPDATE tracker_alerts a SET resolved_at = now() WHERE resolved_at IS NULL AND NOT EXISTS (
                      SELECT 1 FROM (""" + PROBLEMS + """
                    ) p WHERE p.requirement_id = a.requirement_id AND p.part_id IS NOT DISTINCT FROM a.part_id AND p.kind = a.kind)""").update();
            int opened = 0;
            for (var p : db.sql(PROBLEMS).query().listOfRows()) {
                var row = db.sql("""
                        INSERT INTO tracker_alerts (requirement_id, part_id, kind, detail) VALUES (?, ?, ?, ?)
                        ON CONFLICT DO NOTHING RETURNING id""")
                        .params(p.get("requirement_id"), p.get("part_id"), p.get("kind"), p.get("detail")).query(UUID.class).optional();
                if (row.isEmpty()) continue; // đã có cảnh báo mở (instance khác hoặc lượt trước): không báo lại (FR-8.3)
                open(row.get(), (UUID) p.get("requirement_id"), (UUID) p.get("part_id"), (String) p.get("kind"), (String) p.get("detail"));
                opened++;
            }
            return opened;
        });
    }

    private void open(UUID alertId, UUID requirementId, UUID partId, String kind, String detail) {
        var r = db.sql("""
                SELECT r.workspace_id, r.title, r.team_id, l.slug AS leader, l.archived_at IS NULL AS leader_active
                FROM requirements r JOIN teams t ON t.id = r.team_id JOIN agents l ON l.id = t.leader_agent_id WHERE r.id = ?""")
                .param(requirementId).query().singleRow();
        UUID ws = (UUID) r.get("workspace_id");
        String leader = (String) r.get("leader");
        var payload = new java.util.HashMap<String, Object>(Map.of("alertId", alertId.toString(), "requirementId", requirementId.toString(),
                "kind", kind, "label", LABEL.get(kind), "detail", detail));
        if (partId != null) payload.put("partId", partId.toString());
        queue.publishWorkspace(ws, "TRACKER_ALERT", leader, payload);
        if (kind.equals("step_blocked")) {
            // Leader không có action nào gỡ được bước bị chặn (reassign/drop/split cần phần việc): hỏi thẳng owner, một lần.
            // ponytail: owner chỉ huỷ được; thêm action "chạy lại bước" khi cần gỡ chặn mà không huỷ.
            askOwner(ws, requirementId, "Yêu cầu \"" + r.get("title") + "\" bị chặn: " + detail + ". Xem và huỷ yêu cầu"
                    + (webUrl.isEmpty() ? " trên web." : ": " + webUrl + "/#/requirements/" + requirementId));
            record(alertId, Map.of("action", "ask_owner", "reason", "Tracker hỏi owner trực tiếp: leader không gỡ được bước bị chặn",
                    "applied", true));
            return;
        }
        if (!(Boolean) r.get("leader_active")) return; // không có ai quyết: cảnh báo vẫn hiện trong timeline
        var candidates = db.sql("""
                SELECT a.slug || ' (' || a.role || ')' FROM team_members m JOIN agents a ON a.id = m.agent_id
                WHERE m.team_id = ? AND a.archived_at IS NULL ORDER BY a.slug""").param(r.get("team_id")).query(String.class).list();
        String input = "Tracker cảnh báo: " + LABEL.get(kind) + ".\nChi tiết: " + detail + "\nYêu cầu: " + r.get("title")
                + "\nNgười trong nhóm (giao lại cho ai): " + (candidates.isEmpty() ? "(không có)" : String.join(", ", candidates))
                + "\n\nChọn đúng một action: wait (chờ), reassign (giao lại phần việc cho agent khác, ghi agent), split (bỏ phần này và chia lại),"
                + " drop (bỏ phần này), ask_owner (hỏi owner). reason: lý do ngắn. Hệ thống không tự thử lại."
                + " Trả kết quả là một object JSON theo schema \"alert_decision\".";
        UUID task = tasks.createForRequirement(ws, requirementId, leader, input, Map.of("outputSchema", "alert_decision"));
        db.sql("UPDATE tracker_alerts SET task_id = ? WHERE id = ?").params(task, alertId).update();
    }

    /** Task quyết định của leader xong: thực hiện đúng quyết định đó (FR-8.4). */
    @TransactionalEventListener
    public void onTaskFinished(ExecutionQueue.TaskFinished e) {
        try {
            tx.executeWithoutResult(s -> decide(e.taskId()));
        } catch (RuntimeException ex) {
            log.warn("Applying the leader's alert decision failed", ex);
        }
    }

    void decide(UUID taskId) {
        var found = db.sql("""
                SELECT a.id, a.requirement_id, a.part_id, a.kind, a.detail, t.status, t.result, r.workspace_id, r.title
                FROM tracker_alerts a JOIN tasks t ON t.id = a.task_id JOIN requirements r ON r.id = a.requirement_id
                WHERE a.task_id = ? AND a.decision IS NULL FOR UPDATE OF a""").param(taskId).query().listOfRows();
        if (found.isEmpty()) return;
        var a = found.get(0);
        UUID alert = (UUID) a.get("id"), req = (UUID) a.get("requirement_id"), part = (UUID) a.get("part_id");
        Map<String, Object> out;
        try {
            if (!"completed".equals(a.get("status"))) throw new IllegalArgumentException("task quyết định " + a.get("status"));
            out = engine.parseOutput((String) a.get("result"), "alert_decision");
        } catch (IllegalArgumentException ex) {
            // Không có quyết định hợp lệ: ghi lại, cảnh báo vẫn mở (không báo lại, không tự retry).
            record(alert, Map.of("action", "invalid", "reason", ex.getMessage()));
            return;
        }
        String action = (String) out.get("action"), reason = (String) out.get("reason");
        String agent = out.get("agent") instanceof String s && !s.isBlank() ? s.strip() : null;
        boolean done = switch (action) {
            case "reassign" -> part != null && agent != null && engine.reassignPart(req, part, agent);
            case "drop" -> part != null && engine.dropPart(req, part, false, reason);
            case "split" -> part != null && engine.dropPart(req, part, true, reason);
            case "ask_owner" -> {
                askOwner((UUID) a.get("workspace_id"), req, "Leader cần owner quyết về yêu cầu \"" + a.get("title") + "\": "
                        + LABEL.get((String) a.get("kind")) + " (" + a.get("detail") + "). " + reason);
                yield true;
            }
            case "wait" -> true;
            default -> false;
        };
        var decision = new java.util.HashMap<String, Object>(Map.of("action", action, "reason", reason, "applied", done));
        if (agent != null) decision.put("agent", agent);
        record(alert, decision);
    }

    private void askOwner(UUID ws, UUID req, String text) {
        engine.message(req, "out", null, null, "question", text, null);
        telegram.sendToOwners(ws, text, null, Map.of("requirementId", req.toString(), "kind", "alert"));
    }

    private void record(UUID alert, Map<String, Object> decision) {
        db.sql("UPDATE tracker_alerts SET decision = CAST(? AS jsonb) WHERE id = ?")
                .params(json.writeValueAsString(decision), alert).update();
    }

    public record Alert(UUID id, UUID partId, String kind, String label, String detail, Map<String, Object> decision,
            OffsetDateTime openedAt, OffsetDateTime resolvedAt) { }

    /** Cảnh báo của yêu cầu, mới trước (trang yêu cầu, FR-3.4). */
    @SuppressWarnings("unchecked")
    public List<Alert> alerts(UUID requirementId) {
        return db.sql("SELECT id, part_id, kind, detail, CAST(decision AS text) AS decision, opened_at, resolved_at FROM tracker_alerts "
                + "WHERE requirement_id = ? ORDER BY opened_at DESC").param(requirementId)
                .query((rs, n) -> new Alert(rs.getObject("id", UUID.class), rs.getObject("part_id", UUID.class), rs.getString("kind"),
                        LABEL.get(rs.getString("kind")), rs.getString("detail"),
                        rs.getString("decision") == null ? null : (Map<String, Object>) json.readValue(rs.getString("decision"), Map.class),
                        rs.getObject("opened_at", OffsetDateTime.class), rs.getObject("resolved_at", OffsetDateTime.class))).list();
    }
}
