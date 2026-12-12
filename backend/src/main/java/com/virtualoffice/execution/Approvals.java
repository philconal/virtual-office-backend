package com.virtualoffice.execution;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class Approvals {
    public record ApprovalView(UUID id, String agentId, UUID taskId, String tool, JsonNode args, String argsPreview,
            OffsetDateTime createdAt) { }

    private static final int PREVIEW = 2000;

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final ExecutionQueue queue;
    private final JsonMapper json;

    Approvals(JdbcClient db, PlatformTransactionManager tm, ExecutionQueue queue, JsonMapper json) {
        this.db = db;
        this.tx = new TransactionTemplate(tm);
        this.queue = queue;
        this.json = json;
    }

    public UUID request(UUID executionId, String workerId, String tool, Map<String, Object> args) {
        var events = new ArrayList<ExecutionQueue.Stored>();
        String raw = json.writeValueAsString(args == null ? Map.of() : args);
        UUID id = tx.execute(s -> {
            boolean paused = db.sql("""
                    UPDATE agent_executions SET status = 'waiting_approval', worker_id = NULL, claimed_at = NULL, attempts = 0
                    WHERE id = ? AND status = 'running' AND worker_id = ? AND cancel_requested_at IS NULL""")
                    .params(executionId, workerId).update() == 1;
            if (!paused) {
                boolean exists = db.sql("SELECT EXISTS (SELECT 1 FROM agent_executions WHERE id = ?)")
                        .param(executionId).query(Boolean.class).single();
                throw new ResponseStatusException(exists ? HttpStatus.CONFLICT : HttpStatus.NOT_FOUND,
                        exists ? "execution is not running for this worker" : "no execution " + executionId);
            }
            UUID approvalId = db.sql("INSERT INTO agent_approvals (execution_id, tool, args) VALUES (?, ?, CAST(? AS jsonb)) RETURNING id")
                    .params(executionId, tool, raw).query(UUID.class).single();
            var payload = new LinkedHashMap<String, Object>();
            payload.put("approvalId", approvalId.toString());
            payload.put("tool", tool);
            payload.put("argsPreview", preview(raw));
            if (raw.length() <= PREVIEW) payload.put("args", args == null ? Map.of() : args);
            queue.emit(events, executionId, "APPROVAL_REQUESTED", payload);
            queue.emit(events, executionId, "AGENT_STATUS_CHANGED", Map.of("status", "waiting"));
            return approvalId;
        });
        queue.publish(events);
        return id;
    }

    public void decide(UUID workspaceId, UUID userId, UUID approvalId, String decision, String reason) {
        if (!decision.equals("approve") && !decision.equals("reject"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "decision phải là approve hoặc reject");
        var events = new ArrayList<ExecutionQueue.Stored>();
        tx.executeWithoutResult(s -> {
            db.sql("""
                    SELECT e.id FROM agent_approvals p JOIN agent_executions e ON e.id = p.execution_id
                    JOIN agents a ON a.id = e.agent_id WHERE p.id = ? AND a.workspace_id = ? FOR UPDATE OF e""")
                    .params(approvalId, workspaceId).query(UUID.class).optional();
            var executionId = db.sql("""
                    UPDATE agent_approvals p SET status = :st, reason = :r, decided_by = :u, decided_at = now()
                    FROM agent_executions e JOIN agents a ON a.id = e.agent_id
                    WHERE p.id = :i AND e.id = p.execution_id AND a.workspace_id = :w AND p.status = 'pending'
                    RETURNING p.execution_id""")
                    .param("st", decision.equals("approve") ? "approved" : "rejected").param("r", reason).param("u", userId)
                    .param("i", approvalId).param("w", workspaceId).query(UUID.class).optional();
            if (executionId.isEmpty()) {
                boolean exists = db.sql("""
                        SELECT EXISTS (SELECT 1 FROM agent_approvals p JOIN agent_executions e ON e.id = p.execution_id
                                       JOIN agents a ON a.id = e.agent_id WHERE p.id = ? AND a.workspace_id = ?)""")
                        .params(approvalId, workspaceId).query(Boolean.class).single();
                throw new ResponseStatusException(exists ? HttpStatus.CONFLICT : HttpStatus.NOT_FOUND,
                        exists ? "approval đã được quyết định" : "no approval " + approvalId);
            }
            db.sql("UPDATE agent_executions SET status = 'queued' WHERE id = ? AND status = 'waiting_approval'")
                    .param(executionId.get()).update();
            queue.emit(events, executionId.get(), "APPROVAL_DECIDED", Map.of("approvalId", approvalId.toString(), "decision", decision));
        });
        queue.publish(events);
    }

    public List<ApprovalView> pending(UUID workspaceId) {
        return db.sql("""
                SELECT p.id, a.slug, e.task_id, p.tool, p.args::text AS args, p.created_at
                FROM agent_approvals p JOIN agent_executions e ON e.id = p.execution_id JOIN agents a ON a.id = e.agent_id
                WHERE a.workspace_id = ? AND p.status = 'pending' ORDER BY p.created_at, p.id""")
                .param(workspaceId).query((rs, i) -> {
                    JsonNode args = json.readTree(rs.getString("args"));
                    String compact = args.toString();
                    return new ApprovalView(rs.getObject("id", UUID.class), rs.getString("slug"), rs.getObject("task_id", UUID.class),
                            rs.getString("tool"), compact.length() <= PREVIEW ? args : null, preview(compact),
                            rs.getObject("created_at", OffsetDateTime.class));
                }).list();
    }

    private static String preview(String compact) {
        return compact.length() <= PREVIEW ? compact : compact.substring(0, PREVIEW);
    }
}
