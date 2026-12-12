package com.virtualoffice.event;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class EventQueries {
    private final JdbcClient db;
    private final JsonMapper json;

    EventQueries(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    @SuppressWarnings("unchecked")
    private RowMapper<OfficeEvent> mapper() {
        return (rs, i) -> new OfficeEvent(rs.getString("event_id"), rs.getString("type"), rs.getString("agent"), rs.getString("task"),
                rs.getTimestamp("ts").toInstant().toString(), json.readValue(rs.getString("payload"), Map.class));
    }

    public java.util.Optional<OfficeEvent> byId(UUID workspaceId, String eventId) {
        boolean ws = eventId.startsWith("w");
        long id = Long.parseLong(ws ? eventId.substring(1) : eventId);
        return db.sql(ws ? """
                SELECT 'w' || id AS event_id, type, agent_slug AS agent, CAST(NULL AS text) AS task, created_at AS ts, CAST(payload AS text) AS payload
                FROM workspace_events WHERE id = :id AND workspace_id = :w""" : """
                SELECT CAST(ev.id AS text) AS event_id, ev.type, a.slug AS agent, CAST(e.task_id AS text) AS task,
                       ev.created_at AS ts, CAST(ev.payload AS text) AS payload
                FROM execution_events ev JOIN agent_executions e ON e.id = ev.execution_id JOIN agents a ON a.id = e.agent_id
                WHERE ev.id = :id AND a.workspace_id = :w""")
                .param("id", id).param("w", workspaceId).query(mapper()).optional();
    }

    public List<OfficeEvent> forTask(UUID workspaceId, UUID taskId, boolean children, long after, int limit) {
        if (!db.sql("SELECT EXISTS (SELECT 1 FROM tasks WHERE id = ? AND workspace_id = ?)").params(taskId, workspaceId)
                .query(Boolean.class).single())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no task " + taskId);
        return db.sql("""
                WITH RECURSIVE tree AS (
                  SELECT id FROM tasks WHERE id = :t
                  UNION ALL SELECT c.id FROM tasks c JOIN tree ON c.parent_task_id = tree.id WHERE :children)
                SELECT CAST(ev.id AS text) AS event_id, ev.type, a.slug AS agent, CAST(e.task_id AS text) AS task,
                       ev.created_at AS ts, CAST(ev.payload AS text) AS payload
                FROM execution_events ev JOIN agent_executions e ON e.id = ev.execution_id JOIN agents a ON a.id = e.agent_id
                WHERE e.task_id IN (SELECT id FROM tree) AND ev.id > :after
                ORDER BY ev.id LIMIT :l""")
                .param("t", taskId).param("children", children).param("after", after).param("l", limit).query(mapper()).list();
    }

    public List<OfficeEvent> feed(UUID workspaceId, String before, int limit) {
        String cursor = "";
        Map<String, Object> p = new HashMap<>(Map.of("w", workspaceId, "l", limit));
        if (before != null) {
            boolean ws = before.startsWith("w");
            String id = ws ? before.substring(1) : before;
            long n;
            try {
                n = Long.parseLong(id);
            } catch (NumberFormatException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "before phải là eventId");
            }
            Instant ts = db.sql(ws ? "SELECT created_at FROM workspace_events WHERE id = ? AND workspace_id = ?"
                            : """
                            SELECT ev.created_at FROM execution_events ev JOIN agent_executions e ON e.id = ev.execution_id
                            JOIN agents a ON a.id = e.agent_id WHERE ev.id = ? AND a.workspace_id = ?""")
                    .params(n, workspaceId).query(Timestamp.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no event " + before)).toInstant();
            cursor = "WHERE (ts, src, id) < (:ts, :src, :id)";
            p.put("ts", Timestamp.from(ts));
            p.put("src", ws ? 0 : 1);
            p.put("id", n);
        }
        return db.sql("""
                SELECT * FROM (
                  SELECT ev.created_at AS ts, 1 AS src, ev.id, CAST(ev.id AS text) AS event_id, ev.type, a.slug AS agent,
                         CAST(e.task_id AS text) AS task, CAST(ev.payload AS text) AS payload
                  FROM execution_events ev JOIN agent_executions e ON e.id = ev.execution_id JOIN agents a ON a.id = e.agent_id
                  WHERE a.workspace_id = :w
                  UNION ALL
                  SELECT created_at, 0, id, 'w' || id, type, agent_slug, NULL, CAST(payload AS text)
                  FROM workspace_events WHERE workspace_id = :w) f
                """ + cursor + " ORDER BY ts DESC, src DESC, id DESC LIMIT :l")
                .params(p).query(mapper()).list();
    }
}
