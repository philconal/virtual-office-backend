package com.virtualoffice.workspace;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Members {
    public record Member(UUID userId, String email, String displayName, String role, OffsetDateTime joinedAt) { }

    private final JdbcClient db;

    Members(JdbcClient db) {
        this.db = db;
    }

    public void requireOwner(UUID ws, UUID userId) {
        boolean owner = db.sql("SELECT EXISTS (SELECT 1 FROM workspace_members WHERE workspace_id = ? AND user_id = ? AND role = 'owner')")
                .params(ws, userId).query(Boolean.class).single();
        if (!owner) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Bạn không có quyền thực hiện thao tác này");
    }

    public List<Member> list(UUID ws) {
        return db.sql("""
                SELECT u.id AS user_id, u.email, u.display_name, m.role, m.joined_at
                FROM workspace_members m JOIN users u ON u.id = m.user_id
                WHERE m.workspace_id = ? ORDER BY m.joined_at, u.id""").param(ws).query(Member.class).list();
    }

    @Transactional
    public void changeRole(UUID ws, UUID actor, UUID userId, String role) {
        requireOwner(ws, actor);
        if (!role.equals("owner") && !role.equals("member"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "role phải là owner hoặc member");
        guardLastOwner(ws, userId, !role.equals("owner"));
        db.sql("UPDATE workspace_members SET role = ? WHERE workspace_id = ? AND user_id = ?").params(role, ws, userId).update();
    }

    @Transactional
    public void remove(UUID ws, UUID actor, UUID userId) {
        requireOwner(ws, actor);
        guardLastOwner(ws, userId, true);
        db.sql("DELETE FROM workspace_members WHERE workspace_id = ? AND user_id = ?").params(ws, userId).update();
    }

    private void guardLastOwner(UUID ws, UUID userId, boolean losesOwnership) {
        db.sql("SELECT 1 FROM workspaces WHERE id = ? FOR UPDATE").param(ws).query(Integer.class).single();
        String current = db.sql("SELECT role FROM workspace_members WHERE workspace_id = ? AND user_id = ?")
                .params(ws, userId).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Không có thành viên này"));
        long owners = db.sql("SELECT count(*) FROM workspace_members WHERE workspace_id = ? AND role = 'owner'")
                .param(ws).query(Long.class).single();
        if (current.equals("owner") && losesOwnership && owners == 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Không thể hạ quyền hoặc xoá owner cuối cùng");
    }
}
