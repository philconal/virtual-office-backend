package com.virtualoffice.workspace;

import com.virtualoffice.auth.CurrentUser;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class Permissions {
    public enum Action { MANAGE_AGENTS, MANAGE_CONNECTIONS, MANAGE_MEMBERS, CANCEL_ANY_TASK }

    private final JdbcClient db;

    Permissions(JdbcClient db) {
        this.db = db;
    }

    public static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Bạn không có quyền thực hiện thao tác này");
    }

    public void require(CurrentUser u, Action a) {
        if (!u.role().equals("owner")) throw denied();
    }

    public void requireCancel(CurrentUser u, UUID taskId) {
        if (!startedBy(u, taskId)) require(u, Action.CANCEL_ANY_TASK);
    }

    public boolean canDecide(CurrentUser u, UUID approvalId) {
        if (u.role().equals("owner")) return true;
        return db.sql("SELECT e.task_id FROM agent_approvals p JOIN agent_executions e ON e.id = p.execution_id WHERE p.id = ?")
                .param(approvalId).query(UUID.class).optional().map(t -> startedBy(u, t)).orElse(false);
    }

    private boolean startedBy(CurrentUser u, UUID taskId) {
        return db.sql("""
                WITH RECURSIVE up AS (
                  SELECT id, parent_task_id, created_by FROM tasks WHERE id = ?
                  UNION ALL SELECT t.id, t.parent_task_id, t.created_by FROM tasks t JOIN up ON t.id = up.parent_task_id)
                SELECT created_by FROM up WHERE parent_task_id IS NULL""")
                .param(taskId).query(UUID.class).optional().map(u.userId()::equals).orElse(false);
    }
}
