package com.virtualoffice.requirement;

import com.virtualoffice.execution.ExecutionQueue;
import com.virtualoffice.team.Teams;
import com.virtualoffice.workflow.WorkflowSteps.Step;
import com.virtualoffice.workflow.Workflows;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Service
public class Requirements {
    /** {@code steps} là các bước của phiên bản đã ghim; {@code history} là lịch sử bước, cũ trước (FR-3.2). */
    public record Requirement(UUID id, UUID teamId, String teamName, String title, String body, String status, int stepIndex,
            UUID workflowVersionId, List<Step> steps, List<Map<String, Object>> history, UUID createdBy,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime finishedAt, Map<String, Object> plan, int rejections,
            // Người thật của bước hiện tại (FR-11.8): trạng thái sống + cổng của bước ({@code gate}); null khi bước không cần người.
            Map<String, Object> person, Map<String, Object> report) { }

    private static final TypeReference<List<Step>> STEPS = new TypeReference<>() { };
    private static final TypeReference<List<Map<String, Object>>> HISTORY = new TypeReference<>() { };
    private static final TypeReference<Map<String, Object>> PLAN = new TypeReference<>() { };

    private static final String SELECT = """
            SELECT r.id, r.team_id, t.name AS team_name, r.title, r.body, r.status, r.step_index, r.workflow_version_id,
              CAST(v.steps AS text) AS steps, CAST(r.history AS text) AS history, r.created_by, r.created_at, r.updated_at, r.finished_at,
              CAST(r.plan AS text) AS plan, r.rejections,
              (SELECT CAST(jsonb_build_object('agent', a.slug, 'name', l.display_name, 'availability', coalesce(s.availability, 'unknown'),
                        'busyUntil', s.busy_until, 'gate', r.step_state->'person') AS text)
               FROM agents a JOIN person_links l ON l.agent_id = a.id AND l.consent = 'accepted' LEFT JOIN person_status s ON s.agent_id = a.id
               WHERE a.workspace_id = r.workspace_id AND a.slug = r.step_state->'person'->>'agent') AS person,
              CAST(r.report AS text) AS report
            FROM requirements r JOIN teams t ON t.id = r.team_id JOIN workflow_versions v ON v.id = r.workflow_version_id
            WHERE r.workspace_id = ?""";

    private final JdbcClient db;
    private final JsonMapper json;
    private final Teams teams;
    private final Workflows workflows;
    private final RequirementEngine engine;
    private final ExecutionQueue queue;

    Requirements(JdbcClient db, JsonMapper json, Teams teams, Workflows workflows, RequirementEngine engine, ExecutionQueue queue) {
        this.db = db;
        this.json = json;
        this.teams = teams;
        this.workflows = workflows;
        this.engine = engine;
        this.queue = queue;
    }

    /**
     * FR-3.1. Khoá dòng nhóm FOR SHARE: lưu trữ nhóm (khoá FOR UPDATE rồi hỏi hasRunningRequirements) phải chờ yêu cầu này
     * commit, nên không lọt yêu cầu mới vào nhóm vừa lưu trữ. Bước đầu được khởi động trong cùng transaction: yêu cầu và
     * task đầu tiên cùng có hoặc cùng không.
     */
    @Transactional
    public Requirement create(UUID ws, UUID user, UUID teamId, String title, String body) {
        var team = db.sql("""
                SELECT t.workflow_id, l.slug AS leader FROM teams t JOIN agents l ON l.id = t.leader_agent_id
                WHERE t.id = ? AND t.workspace_id = ? AND t.archived_at IS NULL FOR SHARE OF t""")
                .params(teamId, ws).query().listOfRows();
        if (team.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "teamId: không có nhóm đang hoạt động " + teamId);
        var wf = workflows.get(ws, (UUID) team.get(0).get("workflow_id"));
        // Quy trình có thể đã sửa (phiên bản mới) hoặc thành viên đã bị lưu trữ sau khi lưu nhóm: kiểm lại trên đúng phiên bản sẽ ghim.
        Teams.requireStaffed(wf.steps(), teams.roster(teamId).stream().map(Teams.RosterEntry::role).toList());
        String created = json.writeValueAsString(List.of(Map.of("at", Instant.now().toString(), "event", "created", "byUserId", user)));
        UUID id = db.sql("""
                INSERT INTO requirements (workspace_id, team_id, workflow_version_id, title, body, created_by, history)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb)) RETURNING id""")
                .params(ws, teamId, wf.versionId(), title, body, user, created).query(UUID.class).single();
        queue.publishWorkspace(ws, "REQUIREMENT_CREATED", (String) team.get(0).get("leader"), Map.of(
                "requirementId", id.toString(), "teamId", teamId.toString(), "title", title, "status", "active", "stepIndex", 0,
                "createdBy", user.toString()));
        engine.drive(id);
        return get(ws, id);
    }

    /** Một dòng hội thoại yêu cầu; {@code author} là slug leader (tin ra) hoặc tên owner (tin vào). */
    public record Message(UUID id, String direction, String kind, String text, UUID authorUserId, String author, OffsetDateTime createdAt) { }

    /** Hội thoại owner ↔ leader của yêu cầu, cũ trước (FR-3.4); 404 nếu yêu cầu không thuộc workspace. */
    public List<Message> messages(UUID ws, UUID id) {
        get(ws, id);
        return db.sql("""
                SELECT m.id, m.direction, m.kind, m.text, m.author_user_id, coalesce(a.slug, u.display_name) AS author, m.created_at
                FROM requirement_messages m LEFT JOIN agents a ON a.id = m.author_agent_id LEFT JOIN users u ON u.id = m.author_user_id
                WHERE m.requirement_id = ? ORDER BY m.created_at, m.id""").param(id).query(Message.class).list();
    }

    /** Phần việc của yêu cầu và kết quả (FR-3.4, FR-7.2). */
    public record Part(UUID id, String title, String details, String agent, String status, String result, OffsetDateTime dueAt,
            OffsetDateTime createdAt, OffsetDateTime finishedAt) { }

    public List<Part> parts(UUID ws, UUID id) {
        get(ws, id);
        return db.sql("""
                SELECT p.id, p.title, p.details, a.slug AS agent, p.status, p.result, p.due_at, p.created_at, p.finished_at
                FROM requirement_parts p LEFT JOIN agents a ON a.id = p.agent_id WHERE p.requirement_id = ? ORDER BY p.created_at, p.title""")
                .param(id).query(Part.class).list();
    }

    public List<Requirement> list(UUID ws) {
        return db.sql(SELECT + " ORDER BY r.created_at DESC, r.id DESC LIMIT 200").param(ws).query(this::requirement).list();
    }

    public Requirement get(UUID ws, UUID id) {
        return db.sql(SELECT + " AND r.id = ?").params(ws, id).query(this::requirement).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no requirement " + id));
    }

    private Requirement requirement(ResultSet rs, int n) throws SQLException {
        return new Requirement(rs.getObject("id", UUID.class), rs.getObject("team_id", UUID.class), rs.getString("team_name"),
                rs.getString("title"), rs.getString("body"), rs.getString("status"), rs.getInt("step_index"),
                rs.getObject("workflow_version_id", UUID.class), json.readValue(rs.getString("steps"), STEPS),
                json.readValue(rs.getString("history"), HISTORY), rs.getObject("created_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class),
                rs.getString("plan") == null ? null : json.readValue(rs.getString("plan"), PLAN), rs.getInt("rejections"),
                rs.getString("person") == null ? null : json.readValue(rs.getString("person"), PLAN),
                rs.getString("report") == null ? null : json.readValue(rs.getString("report"), PLAN));
    }
}
