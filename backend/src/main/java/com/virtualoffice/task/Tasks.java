package com.virtualoffice.task;

import com.virtualoffice.agent.Agents;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class Tasks {
    public record TaskView(UUID id, String agentId, String input, String status, String result, String error,
            OffsetDateTime createdAt, OffsetDateTime finishedAt) { }

    private final JdbcClient db;
    private final Agents agents;

    Tasks(JdbcClient db, Agents agents) {
        this.db = db;
        this.agents = agents;
    }

    @Transactional
    public UUID create(UUID workspaceId, UUID userId, String slug, String text) {
        var agent = agents.find(workspaceId, slug)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no agent " + slug));
        UUID taskId = db.sql("INSERT INTO tasks (workspace_id, agent_id, created_by, input) VALUES (?, ?, ?, ?) RETURNING id")
                .params(workspaceId, agent.id(), userId, text).query(UUID.class).single();
        db.sql("""
                INSERT INTO agent_executions (task_id, agent_id, config_snapshot)
                SELECT :t, id, jsonb_build_object('name', name, 'systemPrompt', system_prompt, 'model', model,
                  'temperature', temperature, 'tools', tools, 'version', version)
                FROM agents WHERE id = :a""")
                .param("t", taskId).param("a", agent.id()).update();
        return taskId;
    }

    public List<TaskView> list(UUID workspaceId, String slug, int limit) {
        return db.sql("""
                SELECT t.id, a.slug AS agent_id, t.input, t.status, t.result, t.error, t.created_at, t.finished_at
                FROM tasks t JOIN agents a ON a.id = t.agent_id
                WHERE t.workspace_id = :w AND (CAST(:s AS text) IS NULL OR a.slug = :s)
                ORDER BY t.created_at DESC, t.id LIMIT :l""")
                .param("w", workspaceId).param("s", slug).param("l", limit).query(TaskView.class).list();
    }
}
