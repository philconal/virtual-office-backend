package com.virtualoffice.team;

import com.virtualoffice.agent.Agents;
import com.virtualoffice.workflow.WorkflowSteps;
import com.virtualoffice.workflow.WorkflowSteps.Step;
import com.virtualoffice.workflow.Workflows;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Teams {
    /** Đầu vào API: agent ghi bằng slug như mọi API agent khác; {@code members} là toàn bộ danh sách mới (thay hẳn). */
    public record TeamInput(String name, String leader, List<String> members, UUID workflowId) { }

    public record Team(UUID id, String name, String leader, List<String> members, UUID workflowId, OffsetDateTime archivedAt) { }

    /**
     * Một dòng danh bạ cho leader (FR-1.3). {@code personStatus} luôn null tới VIRT-76 (người thật qua Microsoft 365): giữ sẵn
     * khoá để worker và web không phải đổi hình dạng khi có dữ liệu.
     */
    public record RosterEntry(String name, String slug, String role, String personStatus) { }

    /** Nhóm mà một agent đang lead, kèm danh bạ; đi vào snapshot task của leader. */
    public record LedTeam(UUID id, String name, List<RosterEntry> roster) { }

    static final int MAX_MEMBERS = 50;

    // Bước cần người thật sự ngồi vào: họp, chia việc, review (review không ghi roles = cả nhóm review).
    private static final Set<String> NEEDS_MEMBERS = Set.of("meeting", "assign", "review");

    private static final String SELECT = """
            SELECT t.id, t.name, l.slug AS leader, t.workflow_id, t.archived_at,
              ARRAY(SELECT a.slug FROM team_members m JOIN agents a ON a.id = m.agent_id
                    WHERE m.team_id = t.id AND a.archived_at IS NULL ORDER BY a.slug) AS members
            FROM teams t JOIN agents l ON l.id = t.leader_agent_id
            WHERE t.workspace_id = ?""";

    private final JdbcClient db;
    private final Agents agents;
    private final Workflows workflows;

    public Teams(JdbcClient db, Agents agents, Workflows workflows) {
        this.db = db;
        this.agents = agents;
        this.workflows = workflows;
    }

    public List<Team> list(UUID ws) {
        return db.sql(SELECT + " AND t.archived_at IS NULL ORDER BY t.created_at, t.id").param(ws).query(this::team).list();
    }

    public Team get(UUID ws, UUID id) {
        return db.sql(SELECT + " AND t.id = ?").params(ws, id).query(this::team).optional().orElseThrow(() -> notFound(id));
    }

    @Transactional
    public Team create(UUID ws, TeamInput in) {
        var v = validate(ws, in);
        UUID id = db.sql("INSERT INTO teams (workspace_id, name, leader_agent_id, workflow_id) VALUES (?, ?, ?, ?) RETURNING id")
                .params(ws, v.name, v.leader, in.workflowId()).query(UUID.class).single();
        insertMembers(id, v.members);
        return get(ws, id);
    }

    @Transactional
    public Team update(UUID ws, UUID id, TeamInput in) {
        db.sql("SELECT id FROM teams WHERE id = ? AND workspace_id = ? AND archived_at IS NULL FOR UPDATE")
                .params(id, ws).query(UUID.class).optional().orElseThrow(() -> notFound(id));
        var v = validate(ws, in);
        db.sql("UPDATE teams SET name = ?, leader_agent_id = ?, workflow_id = ? WHERE id = ?")
                .params(v.name, v.leader, in.workflowId(), id).update();
        db.sql("DELETE FROM team_members WHERE team_id = ?").param(id).update();
        insertMembers(id, v.members);
        return get(ws, id);
    }

    /**
     * FR-1.4. Khoá dòng nhóm trước khi kiểm: tạo yêu cầu khoá cùng dòng này (FOR SHARE, Requirements.create) nên "kiểm rồi
     * lưu trữ" không lọt một yêu cầu tạo chen giữa.
     */
    @Transactional
    public void archive(UUID ws, UUID id) {
        db.sql("SELECT id FROM teams WHERE id = ? AND workspace_id = ? AND archived_at IS NULL FOR UPDATE")
                .params(id, ws).query(UUID.class).optional().orElseThrow(() -> notFound(id));
        if (hasRunningRequirements(id))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Nhóm còn yêu cầu đang chạy, hãy chờ xong hoặc huỷ trước khi lưu trữ");
        db.sql("UPDATE teams SET archived_at = now() WHERE id = ?").param(id).update();
    }

    /** Nhóm còn yêu cầu chưa kết thúc không? Yêu cầu bị chặn hay đang chờ vẫn tính: phải huỷ trước khi lưu trữ nhóm. */
    public boolean hasRunningRequirements(UUID teamId) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM requirements WHERE team_id = ? AND status NOT IN ('done', 'cancelled'))")
                .param(teamId).query(Boolean.class).single();
    }

    /** Danh bạ một nhóm: thành viên còn hoạt động, theo slug (FR-1.3). */
    public List<RosterEntry> roster(UUID teamId) {
        return db.sql("""
                SELECT a.name, a.slug, a.role, CAST(NULL AS text) AS person_status
                FROM team_members m JOIN agents a ON a.id = m.agent_id
                WHERE m.team_id = ? AND a.archived_at IS NULL ORDER BY a.slug""")
                .param(teamId).query(RosterEntry.class).list();
    }

    /** Các nhóm chưa lưu trữ mà agent này lead; rỗng với agent không lead nhóm nào. */
    public List<LedTeam> ledBy(UUID agentId) {
        return db.sql("SELECT id, name FROM teams WHERE leader_agent_id = ? AND archived_at IS NULL ORDER BY created_at, id")
                .param(agentId).query((rs, n) -> new LedTeam(rs.getObject("id", UUID.class), rs.getString("name"),
                        roster(rs.getObject("id", UUID.class))))
                .list();
    }

    /**
     * Quy trình chạy được với nhóm này không: bước họp/chia việc/review cần ít nhất một thành viên, và mỗi nhãn trong
     * {@code roles} phải khớp vai trò (không phân biệt hoa thường) của ít nhất một thành viên. Lỗi trả 400 chỉ đúng bước,
     * cùng hình dạng lỗi với lúc lưu quy trình. VIRT-57 gọi lại lúc tạo yêu cầu, vì quy trình có thể đã sửa sau khi lưu nhóm.
     */
    public static void requireStaffed(List<Step> steps, List<String> memberRoles) {
        requireStaffed(steps, memberRoles, "");
    }

    /** @param who tiền tố của câu lỗi khi kiểm cho nhóm khác nhóm đang sửa (vd lúc lưu quy trình) */
    public static void requireStaffed(List<Step> steps, List<String> memberRoles, String who) {
        Set<String> roles = memberRoles.stream().map(r -> r.strip().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (NEEDS_MEMBERS.contains(s.type()) && memberRoles.isEmpty())
                throw new WorkflowSteps.InvalidStep(i, s.id(), who + "nhóm chưa có thành viên nào cho bước " + s.type());
            if (s.options() != null && s.options().get("roles") instanceof List<?> wanted)
                for (Object label : wanted)
                    if (!roles.contains(label.toString().strip().toLowerCase(Locale.ROOT)))
                        throw new WorkflowSteps.InvalidStep(i, s.id(), who + "không có thành viên nào có vai trò \"" + label + "\"");
        }
    }

    private record Valid(String name, UUID leader, List<UUID> members) { }

    private Valid validate(UUID ws, TeamInput in) {
        String name = in.name() == null ? "" : in.name().strip();
        if (name.isEmpty() || name.length() > 80) throw bad("name: 1–80 ký tự");
        UUID leader = agent(ws, in.leader(), "leader").id();
        var slugs = new LinkedHashSet<>(in.members() == null ? List.<String>of() : in.members());
        if (slugs.size() > MAX_MEMBERS) throw bad("members: tối đa " + MAX_MEMBERS + " agent");
        var members = new ArrayList<UUID>();
        var roles = new ArrayList<String>();
        for (String slug : slugs) {
            var a = agent(ws, slug, "members");
            members.add(a.id());
            roles.add(a.role());
        }
        if (in.workflowId() == null) throw bad("workflowId: bắt buộc");
        // FOR SHARE: lưu trữ quy trình (khoá FOR UPDATE rồi mới đếm nhóm) phải chờ nhóm này commit, nên không lọt nhóm mới.
        db.sql("SELECT id FROM workflows WHERE id = ? AND workspace_id = ? AND archived_at IS NULL FOR SHARE")
                .params(in.workflowId(), ws).query(UUID.class).optional()
                .orElseThrow(() -> bad("workflowId: không có quy trình đang dùng được " + in.workflowId()));
        requireStaffed(workflows.get(ws, in.workflowId()).steps(), roles);
        return new Valid(name, leader, members);
    }

    // Agents.find đã lọc workspace và archived_at, nên agent workspace khác hay đã lưu trữ đều là "không có".
    private Agents.AgentRow agent(UUID ws, String slug, String field) {
        return agents.find(ws, slug).orElseThrow(() -> bad(field + ": không có agent " + slug));
    }

    private void insertMembers(UUID team, List<UUID> members) {
        for (UUID m : members) db.sql("INSERT INTO team_members (team_id, agent_id) VALUES (?, ?)").params(team, m).update();
    }

    private Team team(ResultSet rs, int n) throws SQLException {
        return new Team(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("leader"),
                Arrays.asList((String[]) rs.getArray("members").getArray()), rs.getObject("workflow_id", UUID.class),
                rs.getObject("archived_at", OffsetDateTime.class));
    }

    private static ResponseStatusException bad(String msg) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, msg);
    }

    private static ResponseStatusException notFound(UUID id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "no team " + id);
    }
}
