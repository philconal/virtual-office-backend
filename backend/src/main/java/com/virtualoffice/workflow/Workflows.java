package com.virtualoffice.workflow;

import com.virtualoffice.team.Teams;
import com.virtualoffice.workflow.WorkflowSteps.Step;
import java.sql.ResultSet;
import java.sql.SQLException;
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
public class Workflows {
    public record WorkflowInput(String name, List<Step> steps) { }

    /** Quy trình kèm phiên bản mới nhất; {@code versionId} là id yêu cầu sẽ ghim (FR-2.3). */
    public record Workflow(UUID id, String name, OffsetDateTime archivedAt, UUID versionId, int version, List<Step> steps) { }

    public record Version(UUID id, int version, List<Step> steps, UUID createdBy, OffsetDateTime createdAt) { }

    private record Template(String name, List<Step> steps) { }

    // Mẫu là dữ liệu, không phải code riêng: owner sửa được như mọi quy trình (sửa = phiên bản mới của bản sao trong workspace).
    private static final List<Template> TEMPLATES = List.of(
            new Template("Software feature", List.of(
                    new Step("clarify", "clarify", "Làm rõ yêu cầu với owner", Map.of()),
                    new Step("meeting", "meeting", "Họp nhóm: kiến trúc, nhánh, task", Map.of("agendaHint", "Kiến trúc, nhánh, danh sách task")),
                    new Step("plan", "plan", "Viết plan kỹ thuật", Map.of("template", "software")),
                    new Step("approval", "approval", "Owner duyệt plan", Map.of()),
                    new Step("assign", "assign", "Chia việc theo vai trò", Map.of()),
                    new Step("review", "review", "QA kiểm tra kết quả", Map.of("roles", List.of("QA"))),
                    new Step("report", "report", "Báo cáo cuối cho owner", Map.of()))),
            new Template("Business request", List.of(
                    new Step("clarify", "clarify", "Làm rõ yêu cầu với owner", Map.of()),
                    new Step("meeting", "meeting", "Họp nhóm", Map.of()),
                    new Step("plan", "plan", "Viết plan", Map.of()),
                    new Step("approval", "approval", "Owner duyệt plan", Map.of()),
                    new Step("assign", "assign", "Chia việc theo vai trò", Map.of()),
                    new Step("report", "report", "Báo cáo cuối cho owner", Map.of()))));

    private static final TypeReference<List<Step>> STEPS = new TypeReference<>() { };

    private static final String LATEST = """
            SELECT w.id, w.name, w.archived_at, v.id AS version_id, v.version, v.steps FROM workflows w
            JOIN LATERAL (SELECT id, version, steps FROM workflow_versions WHERE workflow_id = w.id ORDER BY version DESC LIMIT 1) v ON true
            WHERE w.workspace_id = ?""";

    private final JdbcClient db;
    private final JsonMapper json;

    Workflows(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    public List<Workflow> list(UUID ws) {
        return db.sql(LATEST + " AND w.archived_at IS NULL ORDER BY w.created_at, w.id").param(ws).query(this::workflow).list();
    }

    /** Cả quy trình đã lưu trữ vẫn xem được, vì yêu cầu cũ có thể còn ghim phiên bản của nó. */
    public Workflow get(UUID ws, UUID id) {
        return db.sql(LATEST + " AND w.id = ?").params(ws, id).query(this::workflow).optional().orElseThrow(() -> notFound(id));
    }

    @Transactional
    public Workflow create(UUID ws, UUID user, WorkflowInput in) {
        String name = name(in);
        var steps = WorkflowSteps.validate(in.steps());
        UUID id = db.sql("INSERT INTO workflows (workspace_id, name) VALUES (?, ?) RETURNING id").params(ws, name).query(UUID.class).single();
        insertVersion(id, 1, steps, user);
        return get(ws, id);
    }

    /** Lưu = thêm phiên bản mới; không có câu UPDATE nào trên workflow_versions (FR-2.2). */
    @Transactional
    public Workflow update(UUID ws, UUID user, UUID id, WorkflowInput in) {
        String name = name(in);
        var steps = WorkflowSteps.validate(in.steps());
        // Khoá dòng quy trình để hai lần lưu cùng lúc nhận số phiên bản liên tiếp thay vì đụng UNIQUE.
        db.sql("SELECT id FROM workflows WHERE id = ? AND workspace_id = ? AND archived_at IS NULL FOR UPDATE")
                .params(id, ws).query(UUID.class).optional().orElseThrow(() -> notFound(id));
        // Phiên bản mới thành phiên bản mọi nhóm đang dùng quy trình này chạy: nhóm thiếu người cho bước mới (vd thêm review(QA)
        // mà nhóm không có QA) thì yêu cầu kế tiếp của nhóm bị 400, nên chặn ngay lúc lưu, chỉ đúng nhóm và bước.
        for (var team : db.sql("SELECT id, name FROM teams WHERE workflow_id = ? AND archived_at IS NULL ORDER BY name").param(id).query().listOfRows()) {
            var roles = db.sql("""
                    SELECT a.role FROM team_members m JOIN agents a ON a.id = m.agent_id
                    WHERE m.team_id = ? AND a.archived_at IS NULL""").param(team.get("id")).query(String.class).list();
            Teams.requireStaffed(steps, roles, "nhóm \"" + team.get("name") + "\": ");
        }
        int next = db.sql("SELECT max(version) + 1 FROM workflow_versions WHERE workflow_id = ?").param(id).query(Integer.class).single();
        db.sql("UPDATE workflows SET name = ? WHERE id = ?").params(name, id).update();
        insertVersion(id, next, steps, user);
        return get(ws, id);
    }

    /**
     * Nhóm đang dùng quy trình thì không lưu trữ được (409): nhóm sẽ không chạy được yêu cầu nào. Khoá dòng quy trình trước,
     * rồi mới đếm nhóm ở câu lệnh sau, để nhóm đang lưu (giữ FOR SHARE trên dòng này) commit xong thì mới được đếm.
     */
    @Transactional
    public void archive(UUID ws, UUID id) {
        db.sql("SELECT id FROM workflows WHERE id = ? AND workspace_id = ? AND archived_at IS NULL FOR UPDATE")
                .params(id, ws).query(UUID.class).optional().orElseThrow(() -> notFound(id));
        var used = db.sql("SELECT name FROM teams WHERE workflow_id = ? AND archived_at IS NULL ORDER BY name").param(id)
                .query(String.class).list();
        if (!used.isEmpty())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Quy trình đang được nhóm dùng: " + String.join(", ", used));
        db.sql("UPDATE workflows SET archived_at = now() WHERE id = ?").param(id).update();
    }

    public List<Version> versions(UUID ws, UUID id) {
        get(ws, id);
        return db.sql("SELECT id, version, steps, created_by, created_at FROM workflow_versions WHERE workflow_id = ? ORDER BY version DESC")
                .param(id).query((rs, n) -> new Version(rs.getObject("id", UUID.class), rs.getInt("version"), steps(rs),
                        rs.getObject("created_by", UUID.class), rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    /** Hai mẫu cho một workspace mới (FR-2.5). Gọi trong transaction tạo workspace. */
    public void seedTemplates(UUID ws) {
        for (var t : TEMPLATES) {
            UUID id = db.sql("INSERT INTO workflows (workspace_id, name) VALUES (?, ?) RETURNING id").params(ws, t.name()).query(UUID.class).single();
            insertVersion(id, 1, WorkflowSteps.validate(t.steps()), null);
        }
    }

    /**
     * Bù mẫu cho workspace có từ trước phase 9, chạy mỗi lần khởi động. Chỉ xét workspace chưa từng có quy trình nào, nên
     * owner đã lưu trữ mẫu thì mẫu không mọc lại. Khoá advisory để hai instance khởi động cùng lúc không seed đôi.
     */
    @Transactional
    public int seedMissingTemplates() {
        db.sql("SELECT pg_advisory_xact_lock(hashtext('seed-workflow-templates'))").query().listOfRows();
        var missing = db.sql("SELECT id FROM workspaces w WHERE NOT EXISTS (SELECT 1 FROM workflows f WHERE f.workspace_id = w.id)")
                .query(UUID.class).list();
        missing.forEach(this::seedTemplates);
        return missing.size();
    }

    private void insertVersion(UUID workflow, int version, List<Step> steps, UUID user) {
        db.sql("INSERT INTO workflow_versions (workflow_id, version, steps, created_by) VALUES (?, ?, CAST(? AS jsonb), ?)")
                .params(workflow, version, json.writeValueAsString(steps), user).update();
    }

    private Workflow workflow(ResultSet rs, int n) throws SQLException {
        return new Workflow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("archived_at", OffsetDateTime.class),
                rs.getObject("version_id", UUID.class), rs.getInt("version"), steps(rs));
    }

    private List<Step> steps(ResultSet rs) throws SQLException {
        return json.readValue(rs.getString("steps"), STEPS);
    }

    private static String name(WorkflowInput in) {
        String name = in.name() == null ? "" : in.name().strip();
        if (name.isEmpty() || name.length() > 80) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name: 1–80 ký tự");
        return name;
    }

    private static ResponseStatusException notFound(UUID id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "no workflow " + id);
    }
}
