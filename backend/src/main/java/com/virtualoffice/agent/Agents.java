package com.virtualoffice.agent;

import com.virtualoffice.connection.Connections;
import com.virtualoffice.connection.GithubGateway;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class Agents {
    public record AgentView(String id, String name, String role, String avatar, String status, String deskSeat, String avatarColor) { }

    public record AgentRow(UUID id, String slug, String name, String role, String avatar, String systemPrompt,
            String model, BigDecimal temperature, String tools, int version, String avatarColor, String deskSeat, int maxSteps) { }

    public record ToolConfig(String name, String approval, UUID connection) { }

    public record ToolsView(String id, int version, List<ToolConfig> tools) { }

    private static final Set<String> BUILTINS = ToolCatalog.BUILTIN.stream().map(ToolCatalog.Builtin::name).collect(Collectors.toSet());

    private final JdbcClient db;
    private final Connections connections;
    private final JsonMapper json;

    Agents(JdbcClient db, Connections connections, JsonMapper json) {
        this.db = db;
        this.connections = connections;
        this.json = json;
    }

    @Transactional
    public ToolsView setTools(UUID workspaceId, String slug, List<ToolConfig> in) {
        var agent = find(workspaceId, slug).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no agent " + slug));
        var out = validateTools(workspaceId, in);
        int version = db.sql("UPDATE agents SET tools = CAST(:t AS jsonb), version = version + 1, updated_at = now() WHERE id = :i RETURNING version")
                .param("t", json.writeValueAsString(out)).param("i", agent.id()).query(Integer.class).single();
        return new ToolsView(slug, version, out);
    }

    public List<ToolConfig> validateTools(UUID workspaceId, List<ToolConfig> in) {
        var out = new ArrayList<ToolConfig>();
        var names = new HashSet<String>();
        for (var t : in) {
            if (t == null || t.name() == null || t.name().isBlank())
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "thiếu tên tool");
            if (!names.add(t.name())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tool trùng: " + t.name());
            if (t.approval() != null && !t.approval().equals("auto") && !t.approval().equals("ask"))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "approval không hợp lệ cho tool " + t.name());
            boolean readOnly = true;
            if (t.name().startsWith("github.")) {
                if (t.connection() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tool " + t.name() + " cần connection");
                List<GithubGateway.ToolInfo> catalog;
                try {
                    catalog = connections.catalog(workspaceId, t.connection());
                } catch (ResponseStatusException e) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "connection không hợp lệ cho tool " + t.name());
                }
                var info = catalog.stream().filter(c -> c.name().equals(t.name().substring("github.".length()))).findFirst();
                if (info.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "không có tool " + t.name() + " trong connection");
                readOnly = info.get().readOnly();
            } else if (!BUILTINS.contains(t.name())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tool không tồn tại: " + t.name());
            } else if (t.connection() != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tool " + t.name() + " không dùng connection");
            }
            out.add(new ToolConfig(t.name(), t.approval() != null ? t.approval() : readOnly ? "auto" : "ask", t.connection()));
        }
        return out;
    }

    public List<AgentView> list(UUID workspaceId) {
        return views(workspaceId, null);
    }

    public AgentView view(UUID workspaceId, String slug) {
        return views(workspaceId, slug).get(0);
    }

    private List<AgentView> views(UUID workspaceId, String slug) {
        return db.sql("""
                SELECT a.slug AS id, a.name, a.role, a.avatar, a.desk_seat, a.avatar_color,
                  CASE WHEN EXISTS (SELECT 1 FROM agent_executions e WHERE e.agent_id = a.id AND e.status = 'running') THEN 'working'
                       WHEN EXISTS (SELECT 1 FROM agent_executions e WHERE e.agent_id = a.id AND e.status = 'waiting_approval') THEN 'waiting'
                       ELSE 'idle' END AS status
                FROM agents a WHERE a.workspace_id = :w AND a.archived_at IS NULL AND (CAST(:s AS text) IS NULL OR a.slug = :s)
                ORDER BY a.slug""")
                .param("w", workspaceId).param("s", slug).query(AgentView.class).list();
    }

    public Optional<AgentRow> find(UUID workspaceId, String slug) {
        return db.sql("""
                SELECT id, slug, name, role, avatar, system_prompt, model, temperature, tools::text AS tools, version,
                  avatar_color, desk_seat, max_steps
                FROM agents WHERE workspace_id = :w AND slug = :s AND archived_at IS NULL""")
                .param("w", workspaceId).param("s", slug).query(AgentRow.class).optional();
    }

    public Map<String, String> statuses(UUID workspaceId) {
        Map<String, String> out = new LinkedHashMap<>();
        list(workspaceId).forEach(a -> out.put(a.id(), a.status()));
        return out;
    }
}
