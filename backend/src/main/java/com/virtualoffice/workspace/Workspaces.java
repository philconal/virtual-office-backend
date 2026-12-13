package com.virtualoffice.workspace;

import com.virtualoffice.workflow.Workflows;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class Workspaces {
    public record Workspace(UUID id, String name, String role) { }

    private static final String MINE = """
            SELECT w.id, w.name, m.role FROM workspaces w JOIN workspace_members m ON m.workspace_id = w.id
            WHERE m.user_id = :u""";

    private final JdbcClient db;
    private final SeedData seed;
    private final Workflows workflows;

    Workspaces(JdbcClient db, SeedData seed, Workflows workflows) {
        this.db = db;
        this.seed = seed;
        this.workflows = workflows;
    }

    public List<Workspace> listFor(UUID userId) {
        return db.sql(MINE + " ORDER BY m.joined_at, w.id").param("u", userId).query(Workspace.class).list();
    }

    public Optional<Workspace> select(UUID userId, String requested) {
        if (requested == null || requested.isBlank()) return listFor(userId).stream().findFirst();
        try {
            return db.sql(MINE + " AND w.id = :w").param("u", userId).param("w", UUID.fromString(requested.strip()))
                    .query(Workspace.class).optional();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Transactional
    public Workspace create(UUID userId, String name) {
        UUID id = db.sql("INSERT INTO workspaces (name) VALUES (?) RETURNING id").param(name).query(UUID.class).single();
        db.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'owner')").params(id, userId).update();
        seed.seedAgents(id);
        workflows.seedTemplates(id);
        return new Workspace(id, name, "owner");
    }

    public void setBudget(UUID id, BigDecimal usd) {
        db.sql("UPDATE workspaces SET monthly_budget_usd = ? WHERE id = ?").params(usd, id).update();
    }

    /** Giờ (0–23) và múi giờ IANA của báo cáo sáng (FR-8.6). */
    public record Digest(int hour, String timeZone) { }

    public Digest digest(UUID id) {
        return db.sql("SELECT report_hour AS hour, report_time_zone AS time_zone FROM workspaces WHERE id = ?").param(id)
                .query(Digest.class).single();
    }

    /** Job báo cáo đổi múi giờ trong SQL ({@code AT TIME ZONE}): tên Java nhận mà Postgres không biết thì cả lượt quét hỏng. */
    public boolean knownTimeZone(String zone) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM pg_timezone_names WHERE name = ?)").param(zone).query(Boolean.class).single();
    }

    public void setDigest(UUID id, Digest d) {
        db.sql("UPDATE workspaces SET report_hour = ?, report_time_zone = ? WHERE id = ?").params(d.hour(), d.timeZone(), id).update();
    }
}
