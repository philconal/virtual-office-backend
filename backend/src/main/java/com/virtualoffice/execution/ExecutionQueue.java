package com.virtualoffice.execution;

import com.virtualoffice.connection.Connections;
import com.virtualoffice.event.EventHub;
import com.virtualoffice.event.OfficeEvent;
import com.virtualoffice.usage.Usage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ExecutionQueue {
    public record Resume(UUID approvalId, String decision, String reason) { }

    public record Claimed(UUID executionId, UUID taskId, UUID workspaceId, String agentId, String input, Map<String, Object> config,
            Map<String, Connections.Secret> connections, Resume resume) { }

    record Stored(UUID workspaceId, OfficeEvent event) { }

    /**
     * Task vừa kết thúc (xong, lỗi, huỷ) theo bất kỳ đường nào. Phát trong transaction ghi kết quả; người nghe dùng
     * {@code @TransactionalEventListener} nên chỉ nhận sau khi commit. Mất sự kiện (sập giữa commit và người nghe) thì job
     * quét của người nghe phải bù, đừng coi sự kiện này là chắc chắn tới.
     */
    public record TaskFinished(UUID taskId) { }

    private static final Set<String> WORKER_TYPES = Set.of(
            "AGENT_MESSAGE", "AGENT_TOOL_STARTED", "AGENT_TOOL_COMPLETED", "TASK_COMPLETED", "TASK_FAILED", "TASK_CANCELLED");

    private static final Logger log = LoggerFactory.getLogger(ExecutionQueue.class);

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final EventHub hub;
    private final JsonMapper json;
    private final Connections connections;
    private final Usage usage;
    private final ApplicationEventPublisher publisher;

    ExecutionQueue(JdbcClient db, PlatformTransactionManager tm, EventHub hub, JsonMapper json, Connections connections, Usage usage,
            ApplicationEventPublisher publisher) {
        this.publisher = publisher;
        this.connections = connections;
        this.usage = usage;
        this.db = db;
        this.tx = new TransactionTemplate(tm);
        this.hub = hub;
        this.json = json;
    }

    @SuppressWarnings("unchecked")
    public Optional<Claimed> claim(String workerId) {
        var events = new ArrayList<Stored>();
        Claimed claimed;
        try {
            claimed = tx.execute(s -> {
                var rows = db.sql("""
                        UPDATE agent_executions e SET status = 'running', attempts = attempts + 1, worker_id = :worker, claimed_at = now()
                        WHERE e.id = (
                          SELECT q.id FROM agent_executions q
                          WHERE q.status = 'queued' AND q.cancel_requested_at IS NULL
                            AND NOT EXISTS (SELECT 1 FROM agent_executions r WHERE r.agent_id = q.agent_id AND r.status IN ('running', 'waiting_approval'))
                            AND NOT (q.attempts = 0 AND NOT EXISTS (SELECT 1 FROM agent_approvals p WHERE p.execution_id = q.id)
                              AND q.config_snapshot->>'model' LIKE 'anthropic:%' AND EXISTS (
                              SELECT 1 FROM tasks t JOIN workspaces w ON w.id = t.workspace_id WHERE t.id = q.task_id
                                AND w.monthly_budget_usd <= (SELECT coalesce(sum(u.cost_usd), 0) FROM usage_records u WHERE u.workspace_id = w.id
                                  AND u.created_at >= date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')))
                          ORDER BY q.created_at
                          FOR UPDATE SKIP LOCKED
                          LIMIT 1)
                        RETURNING e.id, e.task_id, e.config_snapshot::text AS config""")
                        .param("worker", workerId).query().listOfRows();
                if (rows.isEmpty()) return null;
                var row = rows.get(0);
                UUID id = (UUID) row.get("id");
                UUID taskId = (UUID) row.get("task_id");
                db.sql("UPDATE tasks SET status = 'running' WHERE id = ?").param(taskId).update();
                var t = db.sql("SELECT t.workspace_id, t.input, a.slug FROM tasks t JOIN agents a ON a.id = t.agent_id WHERE t.id = ?")
                        .param(taskId).query().singleRow();
                UUID workspaceId = (UUID) t.get("workspace_id");
                Map<String, Object> config;
                Map<String, Connections.Secret> secrets = new HashMap<>();
                try {
                    config = json.readValue((String) row.get("config"), Map.class);
                    var ids = new HashSet<UUID>();
                    var tools = (List<Map<String, Object>>) config.get("tools");
                    if (tools != null)
                        for (var tool : tools)
                            if (tool.get("connection") != null) ids.add(UUID.fromString((String) tool.get("connection")));
                    var found = connections.secrets(workspaceId, ids);
                    if (found.size() != ids.size()) throw new IllegalStateException("connection not found");
                    found.forEach((k, v) -> secrets.put(k.toString(), v));
                    if (String.valueOf(config.get("model")).startsWith("anthropic:"))
                        connections.anthropicKey(workspaceId).ifPresent(k -> secrets.put("anthropic", k));
                } catch (RuntimeException e) {
                    String error = Set.of("cannot decrypt connection", "connection not found").contains(e.getMessage())
                            ? e.getMessage() : "invalid execution config";
                    finish(id, List.of("running"), "failed", "error", error);
                    emit(events, id, "TASK_FAILED", Map.of("error", error));
                    emit(events, id, "AGENT_STATUS_CHANGED", Map.of("status", "idle"));
                    return null;
                }
                Resume resume = db.sql("""
                        UPDATE agent_approvals SET resumed_at = now()
                        WHERE id = (SELECT p.id FROM agent_approvals p
                                    WHERE p.execution_id = ? AND p.status <> 'pending' AND p.resumed_at IS NULL
                                    ORDER BY p.decided_at DESC LIMIT 1)
                        RETURNING id, status, reason""").param(id)
                        .query((rs, i) -> new Resume(rs.getObject("id", UUID.class),
                                rs.getString("status").equals("approved") ? "approve" : "reject", rs.getString("reason")))
                        .optional().orElse(null);
                emit(events, id, "AGENT_STATUS_CHANGED", Map.of("status", "working"));
                if (resume == null) emit(events, id, "TASK_STARTED", Map.of("input", t.get("input")));
                return new Claimed(id, taskId, workspaceId, (String) t.get("slug"), (String) t.get("input"),
                        config, secrets, resume);
            });
        } catch (DuplicateKeyException e) {
            return Optional.empty();
        }
        publish(events);
        return Optional.ofNullable(claimed);
    }

    public String record(UUID executionId, String workerId, String type, Map<String, Object> payload) {
        if (!WORKER_TYPES.contains(type)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "type not allowed: " + type);
        var events = new ArrayList<Stored>();
        String eventId = tx.execute(s -> {
            touch(executionId, workerId);
            String id = emit(events, executionId, type, payload);
            String status = switch (type) {
                case "TASK_COMPLETED" -> "completed";
                case "TASK_FAILED" -> "failed";
                case "TASK_CANCELLED" -> "cancelled";
                default -> null;
            };
            if (status != null) {
                String column = status.equals("completed") ? "result" : "error";
                finish(executionId, List.of("running"), status, column, payload.get(column));
                emit(events, executionId, "AGENT_STATUS_CHANGED", Map.of("status", "idle"));
                if (payload.get("usage") != null) recordUsage(executionId, events.get(0).workspaceId(), payload.get("usage"));
            }
            return id;
        });
        publish(events);
        return eventId;
    }

    private void recordUsage(UUID executionId, UUID ws, Object raw) {
        Usage.UsagePayload u;
        try {
            u = json.convertValue(raw, Usage.UsagePayload.class);
        } catch (RuntimeException e) {
            log.warn("Ignoring malformed usage for execution {}", executionId);
            return;
        }
        usage.record(executionId, ws, u).ifPresent(p -> publishWorkspace(ws, "BUDGET_EXCEEDED", null, p));
    }

    @Scheduled(fixedDelay = 30_000)
    public void sweepExpiredLeases() {
        var events = new ArrayList<Stored>();
        tx.executeWithoutResult(s -> {
            for (var r : db.sql("""
                    SELECT id FROM agent_executions
                    WHERE status = 'running' AND cancel_requested_at IS NOT NULL
                      AND (cancel_requested_at < now() - interval '60 seconds' OR claimed_at < now() - interval '120 seconds')
                    FOR UPDATE""").query().listOfRows()) {
                UUID id = (UUID) r.get("id");
                if (finish(id, List.of("running"), "cancelled", "error", null)) cancelled(events, id);
            }
            for (var r : db.sql("""
                    UPDATE agent_executions SET status = 'queued', worker_id = NULL, claimed_at = NULL
                    WHERE status = 'running' AND attempts < 3 AND claimed_at < now() - interval '120 seconds'
                    RETURNING id, task_id""").query().listOfRows()) {
                db.sql("UPDATE tasks SET status = 'queued' WHERE id = ?").param(r.get("task_id")).update();
                emit(events, (UUID) r.get("id"), "AGENT_STATUS_CHANGED", Map.of("status", "idle"));
            }
            for (var r : db.sql("""
                    SELECT id FROM agent_executions
                    WHERE status = 'running' AND attempts >= 3 AND claimed_at < now() - interval '120 seconds'
                    FOR UPDATE""").query().listOfRows()) {
                UUID id = (UUID) r.get("id");
                String error = "worker lease expired";
                finish(id, List.of("running"), "failed", "error", error);
                emit(events, id, "TASK_FAILED", Map.of("error", error));
                emit(events, id, "AGENT_STATUS_CHANGED", Map.of("status", "idle"));
            }
        });
        publish(events);
    }

    public boolean touch(UUID executionId, String workerId) {
        var cancel = db.sql("""
                UPDATE agent_executions SET claimed_at = now() WHERE id = ? AND status = 'running' AND worker_id = ?
                RETURNING cancel_requested_at IS NOT NULL""")
                .params(executionId, workerId).query(Boolean.class).optional();
        if (cancel.isEmpty()) {
            boolean exists = db.sql("SELECT EXISTS (SELECT 1 FROM agent_executions WHERE id = ?)")
                    .param(executionId).query(Boolean.class).single();
            throw new ResponseStatusException(exists ? HttpStatus.CONFLICT : HttpStatus.NOT_FOUND,
                    exists ? "execution is not running for this worker" : "no execution " + executionId);
        }
        return cancel.get();
    }

    private boolean finish(UUID executionId, List<String> from, String status, String column, Object value) {
        var taskId = db.sql("UPDATE agent_executions SET status = :s, finished_at = now() WHERE id = :i AND status IN (:f) RETURNING task_id")
                .param("s", status).param("i", executionId).param("f", from).query(UUID.class).optional();
        // Kết quả dạng object/array (task điều phối trả JSON theo outputSchema) lưu thành JSON, không phải Map.toString().
        String text = value == null ? null : value instanceof String str ? str : json.writeValueAsString(value);
        taskId.ifPresent(t -> {
            db.sql("UPDATE tasks SET status = ?, " + column + " = ?, finished_at = now() WHERE id = ?").params(status, text, t).update();
            publisher.publishEvent(new TaskFinished(t));
        });
        return taskId.isPresent();
    }

    private void cancelled(List<Stored> events, UUID executionId) {
        emit(events, executionId, "TASK_CANCELLED", Map.of());
        emit(events, executionId, "AGENT_STATUS_CHANGED", Map.of("status", "idle"));
    }

    public String cancel(UUID workspaceId, UUID taskId) {
        var events = new ArrayList<Stored>();
        String status = tx.execute(s -> {
            UUID root = db.sql("""
                    SELECT e.id FROM tasks t JOIN agent_executions e ON e.task_id = t.id
                    WHERE t.id = ? AND t.workspace_id = ? FOR UPDATE OF e""")
                    .params(taskId, workspaceId).query(UUID.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no task " + taskId));
            if (!cancelOne(events, root)) throw new ResponseStatusException(HttpStatus.CONFLICT, "task already finished");
            db.sql("""
                    WITH RECURSIVE tree AS (
                      SELECT id, 1 AS depth FROM tasks WHERE parent_task_id = :t
                      UNION ALL SELECT c.id, tree.depth + 1 FROM tasks c JOIN tree ON c.parent_task_id = tree.id)
                    SELECT e.id FROM tree JOIN agent_executions e ON e.task_id = tree.id ORDER BY tree.depth""")
                    .param("t", taskId).query(UUID.class).list().forEach(id -> cancelOne(events, id));
            return db.sql("SELECT status FROM tasks WHERE id = ?").param(taskId).query(String.class).single();
        });
        publish(events);
        return status.equals("cancelled") ? status : "cancelling";
    }

    private boolean cancelOne(List<Stored> events, UUID id) {
        if (finish(id, List.of("queued"), "cancelled", "error", null)) {
            emit(events, id, "TASK_CANCELLED", Map.of());
            return true;
        }
        if (finish(id, List.of("waiting_approval"), "cancelled", "error", null)) {
            for (UUID approval : db.sql("""
                    UPDATE agent_approvals SET status = 'rejected', reason = 'task cancelled', decided_at = now()
                    WHERE execution_id = ? AND status = 'pending' RETURNING id""").param(id).query(UUID.class).list())
                emit(events, id, "APPROVAL_DECIDED", Map.of("approvalId", approval.toString(), "decision", "reject"));
            cancelled(events, id);
            return true;
        }
        return db.sql("UPDATE agent_executions SET cancel_requested_at = coalesce(cancel_requested_at, now()) WHERE id = ? AND status = 'running'")
                .param(id).update() == 1;
    }

    String emit(List<Stored> out, UUID executionId, String type, Map<String, Object> payload) {
        var row = db.sql("""
                WITH ins AS (INSERT INTO execution_events (execution_id, type, payload) VALUES (:e, :t, CAST(:p AS jsonb))
                             RETURNING id, created_at)
                SELECT ins.id, ins.created_at, a.slug, e.task_id, a.workspace_id
                FROM ins, agent_executions e JOIN agents a ON a.id = e.agent_id WHERE e.id = :e""")
                .param("e", executionId).param("t", type).param("p", json.writeValueAsString(payload)).query().singleRow();
        String eventId = row.get("id").toString();
        out.add(new Stored((UUID) row.get("workspace_id"), new OfficeEvent(eventId, type, (String) row.get("slug"),
                row.get("task_id").toString(), ((java.sql.Timestamp) row.get("created_at")).toInstant().toString(), payload)));
        return eventId;
    }

    public void publishWorkspace(UUID workspaceId, String type, String slug, Map<String, Object> payload) {
        var row = db.sql("""
                INSERT INTO workspace_events (workspace_id, type, agent_slug, payload) VALUES (:w, :t, :s, CAST(:p AS jsonb))
                RETURNING id, created_at""")
                .param("w", workspaceId).param("t", type).param("s", slug).param("p", json.writeValueAsString(payload)).query().singleRow();
        var event = new OfficeEvent("w" + row.get("id"), type, slug, null,
                ((java.sql.Timestamp) row.get("created_at")).toInstant().toString(), payload);
        if (TransactionSynchronizationManager.isActualTransactionActive())
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    hub.publish(workspaceId, event);
                }
            });
        else hub.publish(workspaceId, event);
    }

    void publish(List<Stored> events) {
        events.forEach(s -> hub.publish(s.workspaceId(), s.event()));
    }
}
