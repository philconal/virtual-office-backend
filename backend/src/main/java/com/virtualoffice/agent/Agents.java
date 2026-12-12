package com.virtualoffice.agent;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class Agents {
    public record AgentView(String id, String name, String role, String avatar, String status) { }

    public record AgentRow(UUID id, String slug, String name, String role, String avatar, String systemPrompt,
            String model, BigDecimal temperature, String tools, int version) { }

    private final JdbcClient db;

    Agents(JdbcClient db) {
        this.db = db;
    }

    public List<AgentView> list(UUID workspaceId) {
        return db.sql("""
                SELECT a.slug AS id, a.name, a.role, a.avatar,
                  CASE WHEN EXISTS (SELECT 1 FROM agent_executions e WHERE e.agent_id = a.id AND e.status = 'running')
                       THEN 'working' ELSE 'idle' END AS status
                FROM agents a WHERE a.workspace_id = :w ORDER BY a.slug""")
                .param("w", workspaceId).query(AgentView.class).list();
    }

    public Optional<AgentRow> find(UUID workspaceId, String slug) {
        return db.sql("""
                SELECT id, slug, name, role, avatar, system_prompt, model, temperature, tools::text AS tools, version
                FROM agents WHERE workspace_id = :w AND slug = :s""")
                .param("w", workspaceId).param("s", slug).query(AgentRow.class).optional();
    }

    public Map<String, String> statuses(UUID workspaceId) {
        Map<String, String> out = new LinkedHashMap<>();
        list(workspaceId).forEach(a -> out.put(a.id(), a.status()));
        return out;
    }
}
