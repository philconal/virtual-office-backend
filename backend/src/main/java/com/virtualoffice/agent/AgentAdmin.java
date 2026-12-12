package com.virtualoffice.agent;

import com.virtualoffice.execution.ExecutionQueue;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentAdmin {
    public record AgentInput(String name, String role, String avatar, String avatarColor, String systemPrompt, String model,
            BigDecimal temperature, String deskSeat, Integer maxSteps, List<Agents.ToolConfig> tools) { }

    public record AgentDetail(String id, String name, String role, String avatar, String avatarColor, String systemPrompt,
            String model, BigDecimal temperature, String deskSeat, int maxSteps, List<Agents.ToolConfig> tools, int version) { }

    private static final Pattern MODEL = Pattern.compile("^(demo|ollama:[\\w.:-]+|anthropic:[\\w.-]+)$");
    private static final Pattern SEAT = Pattern.compile("^workspace-\\d{1,3}$");
    private static final Pattern COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final String STALE = "Agent đã được sửa ở nơi khác, tải lại";

    private final JdbcClient db;
    private final Agents agents;
    private final ExecutionQueue queue;
    private final JsonMapper json;

    AgentAdmin(JdbcClient db, Agents agents, ExecutionQueue queue, JsonMapper json) {
        this.db = db;
        this.agents = agents;
        this.queue = queue;
        this.json = json;
    }

    public AgentDetail get(UUID ws, String slug) {
        return detail(agents.find(ws, slug).orElseThrow(() -> notFound(slug)));
    }

    @Transactional
    public AgentDetail create(UUID ws, AgentInput in) {
        var v = validate(ws, null, in);
        var taken = new HashSet<>(db.sql("SELECT slug FROM agents WHERE workspace_id = ?").param(ws).query(String.class).list());
        String slug = Slugs.of(in.name().strip(), taken);
        try {
            db.sql("""
                    INSERT INTO agents (workspace_id, slug, name, role, avatar, system_prompt, model, temperature, tools,
                      avatar_color, desk_seat, max_steps)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)""")
                    .params(ws, slug, v.name(), v.role(), v.avatar(), v.systemPrompt(), v.model(), v.temperature(),
                            json.writeValueAsString(v.tools()), v.avatarColor(), v.deskSeat(), v.maxSteps()).update();
        } catch (DuplicateKeyException e) {
            throw duplicate(e);
        }
        publish(ws, "AGENT_CREATED", slug);
        return get(ws, slug);
    }

    @Transactional
    public AgentDetail update(UUID ws, String slug, long ifMatch, AgentInput in) {
        var row = db.sql("SELECT id, version FROM agents WHERE workspace_id = ? AND slug = ? AND archived_at IS NULL FOR UPDATE")
                .params(ws, slug).query().listOfRows().stream().findFirst().orElseThrow(() -> notFound(slug));
        if (((Integer) row.get("version")).longValue() != ifMatch) throw new ResponseStatusException(HttpStatus.CONFLICT, STALE);
        var v = validate(ws, slug, in);
        try {
            db.sql("""
                    UPDATE agents SET name = ?, role = ?, avatar = ?, system_prompt = ?, model = ?, temperature = ?,
                      tools = CAST(? AS jsonb), avatar_color = ?, desk_seat = ?, max_steps = ?, version = version + 1, updated_at = now()
                    WHERE id = ?""")
                    .params(v.name(), v.role(), v.avatar(), v.systemPrompt(), v.model(), v.temperature(),
                            json.writeValueAsString(v.tools()), v.avatarColor(), v.deskSeat(), v.maxSteps(), row.get("id")).update();
        } catch (DuplicateKeyException e) {
            throw duplicate(e);
        }
        publish(ws, "AGENT_UPDATED", slug);
        return get(ws, slug);
    }

    @Transactional
    public void archive(UUID ws, String slug) {
        var a = db.sql("SELECT id FROM agents WHERE workspace_id = ? AND slug = ? AND archived_at IS NULL FOR UPDATE")
                .params(ws, slug).query(UUID.class).optional().orElseThrow(() -> notFound(slug));
        boolean busy = db.sql("SELECT EXISTS (SELECT 1 FROM agent_executions WHERE agent_id = ? AND status IN ('queued', 'running', 'waiting_approval'))")
                .param(a).query(Boolean.class).single();
        if (busy)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Agent đang làm việc, chưa thể xoá");
        db.sql("UPDATE agents SET archived_at = now() WHERE id = ?").param(a).update();
        queue.publishWorkspace(ws, "AGENT_DELETED", slug, Map.of());
    }

    private void publish(UUID ws, String type, String slug) {
        queue.publishWorkspace(ws, type, slug, Map.of("agent", agents.view(ws, slug)));
    }

    private AgentInput validate(UUID ws, String self, AgentInput in) {
        String name = in.name() == null ? "" : in.name().strip();
        field(!name.isEmpty() && name.length() <= 60, "name", "name: 1–60 ký tự");
        String role = in.role() == null ? "" : in.role();
        field(role.length() <= 120, "role", "role: tối đa 120 ký tự");
        String prompt = in.systemPrompt() == null ? "" : in.systemPrompt();
        field(!prompt.isBlank() && prompt.length() <= 20000, "systemPrompt", "systemPrompt: 1–20000 ký tự");
        String model = in.model();
        field(model != null && MODEL.matcher(model).matches(), "model", "model: không đúng mẫu demo | ollama:<tên> | anthropic:<tên>");
        BigDecimal temp = in.temperature() == null ? new BigDecimal("0.2") : in.temperature();
        field(temp.signum() >= 0 && temp.compareTo(BigDecimal.ONE) <= 0, "temperature", "temperature: 0–1");
        int steps = in.maxSteps() == null ? 12 : in.maxSteps();
        field(steps >= 1 && steps <= 50, "maxSteps", "maxSteps: 1–50");
        String avatar = in.avatar() == null ? "human" : in.avatar();
        field(avatar.equals("human") || avatar.equals("robot"), "avatar", "avatar: human hoặc robot");
        String color = in.avatarColor() == null ? "#8fa8c8" : in.avatarColor();
        field(COLOR.matcher(color).matches(), "avatarColor", "avatarColor: cần dạng #rrggbb");
        String seat = in.deskSeat();
        if (seat != null) {
            field(SEAT.matcher(seat).matches(), "deskSeat", "deskSeat: cần dạng workspace-<n>");
            boolean used = db.sql("""
                    SELECT EXISTS (SELECT 1 FROM agents WHERE workspace_id = ? AND desk_seat = ? AND archived_at IS NULL
                      AND (CAST(? AS text) IS NULL OR slug <> ?))""")
                    .params(ws, seat, self, self).query(Boolean.class).single();
            field(!used, "deskSeat", "deskSeat: bàn " + seat + " đã có agent khác");
        }
        List<Agents.ToolConfig> tools;
        try {
            tools = agents.validateTools(ws, in.tools() == null ? List.of() : in.tools());
        } catch (ResponseStatusException e) {
            throw new ResponseStatusException(e.getStatusCode(), "tools: " + e.getReason());
        }
        for (var t : tools) {
            field(!t.name().equals("web_search") || model.startsWith("anthropic:"), "tools", "tools: web_search chỉ dùng được với model anthropic");
            if (t.name().equals("delegate")) {
                boolean other = db.sql("""
                        SELECT EXISTS (SELECT 1 FROM agents WHERE workspace_id = ? AND archived_at IS NULL
                          AND (CAST(? AS text) IS NULL OR slug <> ?))""")
                        .params(ws, self, self).query(Boolean.class).single();
                field(other, "tools", "tools: delegate cần ít nhất một agent khác đang hoạt động");
            }
        }
        return new AgentInput(name, role, avatar, color, prompt, model, temp, seat, steps, tools);
    }

    private AgentDetail detail(Agents.AgentRow r) {
        return new AgentDetail(r.slug(), r.name(), r.role(), r.avatar(), r.avatarColor(), r.systemPrompt(), r.model(),
                r.temperature(), r.deskSeat(), r.maxSteps(), json.readValue(r.tools(), new TypeReference<List<Agents.ToolConfig>>() { }),
                r.version());
    }

    private static void field(boolean ok, String name, String message) {
        if (!ok) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException notFound(String slug) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "no agent " + slug);
    }

    private static ResponseStatusException duplicate(DuplicateKeyException e) {
        boolean seat = e.getMessage() != null && e.getMessage().contains("desk_seat");
        return new ResponseStatusException(seat ? HttpStatus.BAD_REQUEST : HttpStatus.CONFLICT,
                seat ? "deskSeat: bàn đã có agent khác" : "Agent bị trùng, thử lại");
    }
}
