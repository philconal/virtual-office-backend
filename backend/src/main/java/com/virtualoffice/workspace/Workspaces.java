package com.virtualoffice.workspace;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class Workspaces {
    public record Workspace(UUID id, String name) { }

    private final JdbcClient db;

    Workspaces(JdbcClient db) {
        this.db = db;
    }

    public Optional<Workspace> firstFor(UUID userId) {
        return db.sql("""
                SELECT w.id, w.name FROM workspaces w JOIN workspace_members m ON m.workspace_id = w.id
                WHERE m.user_id = :u ORDER BY m.joined_at LIMIT 1""")
                .param("u", userId).query(Workspace.class).optional();
    }
}
