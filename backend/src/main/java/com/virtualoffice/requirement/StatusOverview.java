package com.virtualoffice.requirement;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Dữ liệu trạng thái tổng quát (FR-8.1) cho agent Tracker và báo cáo sáng: chỉ bước, vòng họp, việc chờ owner, đếm phần
 * việc, cảnh báo mở, người thật bận tới mấy giờ. Cố ý không có body, plan, biên bản, kết quả, tin nhắn: thêm trường ở đây
 * nghĩa là Tracker đọc được nó, nên {@code StatusOverviewTest} liệt kê đúng các khoá cho phép.
 */
@Service
public class StatusOverview {
    public record Overview(List<Team> teams) { }

    public record Team(String name, String leader, List<Item> requirements, List<Person> people) { }

    public record Item(UUID id, String title, String status, int stepNumber, int stepCount, String step, String stepType,
            Meeting meeting, String waitingOwnerFor, int partsDone, int partsTotal, List<String> alerts) { }

    public record Meeting(int round, int rounds) { }

    public record Person(String agent, String name, String availability, OffsetDateTime busyUntil) { }

    private final JdbcClient db;

    StatusOverview(JdbcClient db) {
        this.db = db;
    }

    public Overview of(UUID ws) {
        var items = db.sql("""
                SELECT r.id, r.team_id, r.title, r.status, r.step_index + 1 AS step_number, jsonb_array_length(v.steps) AS step_count,
                  v.steps->r.step_index->>'label' AS step, v.steps->r.step_index->>'type' AS step_type,
                  m.round, m.rounds_default,
                  (SELECT count(*) FROM requirement_parts p WHERE p.requirement_id = r.id AND p.status = 'done') AS parts_done,
                  (SELECT count(*) FROM requirement_parts p WHERE p.requirement_id = r.id AND p.status <> 'dropped') AS parts_total,
                  (SELECT coalesce(array_agg(a.kind ORDER BY a.opened_at), '{}') FROM tracker_alerts a
                   WHERE a.requirement_id = r.id AND a.resolved_at IS NULL) AS alerts
                FROM requirements r JOIN workflow_versions v ON v.id = r.workflow_version_id
                LEFT JOIN meetings m ON m.requirement_id = r.id AND m.step_index = r.step_index AND m.status IN ('running', 'closing')
                WHERE r.workspace_id = ? AND r.status NOT IN ('done', 'cancelled') ORDER BY r.created_at""")
                .param(ws).query((rs, n) -> new Object[] {rs.getObject("team_id", UUID.class), new Item(rs.getObject("id", UUID.class),
                        rs.getString("title"), rs.getString("status"), rs.getInt("step_number"), rs.getInt("step_count"),
                        rs.getString("step"), rs.getString("step_type"),
                        rs.getObject("round") == null ? null : new Meeting(rs.getInt("round"), rs.getInt("rounds_default")),
                        waitingFor(rs.getString("status"), rs.getString("step_type")), rs.getInt("parts_done"), rs.getInt("parts_total"),
                        List.of((String[]) rs.getArray("alerts").getArray()).stream().map(Tracker.LABEL::get).toList())})
                .list();
        var people = db.sql("""
                SELECT m.team_id, a.slug, l.display_name, coalesce(s.availability, 'unknown') AS availability, s.busy_until
                FROM team_members m JOIN agents a ON a.id = m.agent_id JOIN person_links l ON l.agent_id = a.id AND l.consent = 'accepted'
                LEFT JOIN person_status s ON s.agent_id = a.id
                JOIN teams t ON t.id = m.team_id WHERE t.workspace_id = ? ORDER BY a.slug""")
                .param(ws).query((rs, n) -> new Object[] {rs.getObject("team_id", UUID.class), new Person(rs.getString("slug"),
                        rs.getString("display_name"), rs.getString("availability"), rs.getObject("busy_until", OffsetDateTime.class))})
                .list();
        var teams = db.sql("""
                SELECT t.id, t.name, l.slug FROM teams t JOIN agents l ON l.id = t.leader_agent_id
                WHERE t.workspace_id = ? AND t.archived_at IS NULL ORDER BY t.name""")
                .param(ws).query((rs, n) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return new Team(rs.getString("name"), rs.getString("slug"),
                            items.stream().filter(i -> id.equals(i[0])).map(i -> (Item) i[1]).toList(),
                            people.stream().filter(p -> id.equals(p[0])).map(p -> (Person) p[1]).toList());
                }).list();
        return new Overview(teams);
    }

    private static String waitingFor(String status, String stepType) {
        if (!"waiting_owner".equals(status)) return null;
        return switch (stepType) {
            case "clarify" -> "trả lời câu hỏi làm rõ";
            case "approval" -> "duyệt plan";
            default -> "quyết định của owner";
        };
    }
}
