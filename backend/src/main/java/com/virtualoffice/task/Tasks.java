package com.virtualoffice.task;

import com.virtualoffice.agent.Agents;
import com.virtualoffice.team.Teams;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class Tasks {
    public record TaskView(UUID id, String agentId, String input, String status, String result, String error,
            OffsetDateTime createdAt, OffsetDateTime finishedAt) { }

    private final JdbcClient db;
    private final Agents agents;
    private final Teams teams;
    private final JsonMapper json;

    Tasks(JdbcClient db, Agents agents, Teams teams, JsonMapper json) {
        this.db = db;
        this.agents = agents;
        this.teams = teams;
        this.json = json;
    }

    public record Status(String status, String result, String error) { }

    @Transactional
    public UUID create(UUID workspaceId, UUID userId, String slug, String text) {
        return insert(workspaceId, userId, null, slug, text, null, Map.of());
    }

    /**
     * Task điều phối của một yêu cầu (VIRT-57): gắn {@code requirement_id} và nối thêm {@code extra} (vd {@code outputSchema})
     * vào snapshot. Không có @Transactional riêng: chạy trong transaction của bộ máy, cùng lúc với việc ghi bước.
     */
    public UUID createForRequirement(UUID workspaceId, UUID requirementId, String slug, String text, Map<String, Object> extra) {
        return insert(workspaceId, null, null, slug, text, requirementId, extra);
    }

    @Transactional
    public UUID createChild(UUID parentExecutionId, String workerId, String slug, String text) {
        var row = db.sql("""
                SELECT t.id, t.workspace_id, a.slug FROM agent_executions e
                JOIN tasks t ON t.id = e.task_id JOIN agents a ON a.id = t.agent_id
                WHERE e.id = ? AND e.status = 'running' AND e.worker_id = ? AND e.cancel_requested_at IS NULL
                FOR UPDATE OF e""")
                .params(parentExecutionId, workerId).query().listOfRows();
        if (row.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "parent execution is not running for this worker");
        UUID parentTask = (UUID) row.get(0).get("id");
        if (slug.equals(row.get(0).get("slug"))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "cannot delegate to self");
        int depth = db.sql("""
                WITH RECURSIVE up AS (
                  SELECT id, parent_task_id, 0 AS d FROM tasks WHERE id = ?
                  UNION ALL SELECT t.id, t.parent_task_id, up.d + 1 FROM tasks t JOIN up ON t.id = up.parent_task_id)
                SELECT max(d) FROM up""").param(parentTask).query(Integer.class).single();
        if (depth >= 2) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "delegation depth limit is 2");
        return insert((UUID) row.get(0).get("workspace_id"), null, parentTask, slug, text, null, Map.of());
    }

    public Optional<Status> status(UUID taskId) {
        return db.sql("SELECT status, result, error FROM tasks WHERE id = ?").param(taskId).query(Status.class).optional();
    }

    private UUID insert(UUID workspaceId, UUID userId, UUID parentTaskId, String slug, String text, UUID requirementId,
            Map<String, Object> extra) {
        var agent = agents.find(workspaceId, slug)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no agent " + slug));
        db.sql("SELECT id FROM agents WHERE id = ? AND archived_at IS NULL FOR SHARE").param(agent.id()).query(UUID.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no agent " + slug));
        UUID taskId = db.sql("""
                INSERT INTO tasks (workspace_id, agent_id, created_by, parent_task_id, input, requirement_id) VALUES (?, ?, ?, ?, ?, ?)
                RETURNING id""")
                .params(workspaceId, agent.id(), userId, parentTaskId, text, requirementId).query(UUID.class).single();
        var snapshotExtra = new HashMap<>(leaderExtra(agent.id()));
        snapshotExtra.putAll(extra);
        db.sql("""
                INSERT INTO agent_executions (task_id, agent_id, config_snapshot)
                SELECT :t, id, jsonb_build_object('name', name, 'systemPrompt', system_prompt, 'model', model,
                  'temperature', temperature, 'tools', tools, 'version', version, 'maxSteps', max_steps,
                  'delegates', (SELECT coalesce(jsonb_agg(o.slug ORDER BY o.slug), '[]') FROM agents o
                                WHERE o.workspace_id = agents.workspace_id AND o.id <> agents.id AND o.archived_at IS NULL))
                  || CAST(:extra AS jsonb)
                FROM agents WHERE id = :a""")
                .param("t", taskId).param("a", agent.id()).param("extra", json.writeValueAsString(snapshotExtra)).update();
        return taskId;
    }

    // Leader biết nhóm mình theo vai trò (FR-1.3); agent không lead nhóm nào giữ snapshot y như trước, không có khoá teams.
    private Map<String, Object> leaderExtra(UUID agentId) {
        var led = teams.ledBy(agentId);
        return led.isEmpty() ? Map.of() : Map.of("teams", led);
    }

    public List<TaskView> list(UUID workspaceId, String slug, int limit, Instant before, UUID beforeId) {
        return db.sql("""
                SELECT t.id, a.slug AS agent_id, t.input, t.status, t.result, t.error, t.created_at, t.finished_at
                FROM tasks t JOIN agents a ON a.id = t.agent_id
                WHERE t.workspace_id = :w AND (CAST(:s AS text) IS NULL OR a.slug = :s)
                  AND (CAST(:b AS timestamptz) IS NULL OR t.created_at < :b
                       OR (t.created_at = :b AND t.id < CAST(:bi AS uuid)))
                ORDER BY t.created_at DESC, t.id DESC LIMIT :l""")
                .param("w", workspaceId).param("s", slug).param("b", before == null ? null : Timestamp.from(before)).param("bi", beforeId).param("l", limit).query(TaskView.class).list();
    }
}
