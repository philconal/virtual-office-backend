package com.virtualoffice.people;

import com.virtualoffice.event.EventHub;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Trạng thái hiện tại của người thật: chỉ một dòng mỗi agent, không lịch sử (NFR-5). */
@Component
public class PersonStatuses {
    public record StatusView(String agentId, String availability, OffsetDateTime busyUntil, OffsetDateTime nextBusyAt,
            OffsetDateTime updatedAt) { }

    private record Current(String availability, Instant busyUntil) { }

    private final JdbcClient db;
    private final EventHub hub;

    PersonStatuses(JdbcClient db, EventHub hub) {
        this.db = db;
        this.hub = hub;
    }

    /**
     * Ghi trạng thái; chỉ khi liên kết đang accepted (người đó vừa tạm dừng/rút lại giữa lúc poll thì không ghi lại).
     * Phát PERSON_STATUS_CHANGED khi trạng thái hoặc giờ hết bận đổi. Trả true nếu đã ghi.
     */
    public boolean set(UUID workspaceId, UUID agentId, String availability, String activity, Instant busyUntil,
            Instant nextBusyAt) {
        if (!PersonStatusMapper.STATUSES.contains(availability)) throw new IllegalArgumentException(availability);
        var before = db.sql("SELECT availability, busy_until FROM person_status WHERE agent_id = ?").param(agentId)
                .query((rs, i) -> new Current(rs.getString(1),
                        rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant())).optional().orElse(null);
        int n = db.sql("""
                INSERT INTO person_status (agent_id, availability, activity, busy_until, next_busy_at, updated_at)
                SELECT :a, :av, :ac, :bu, :nb, now() FROM person_links WHERE agent_id = :a AND consent = 'accepted'
                ON CONFLICT (agent_id) DO UPDATE SET availability = EXCLUDED.availability, activity = EXCLUDED.activity,
                    busy_until = EXCLUDED.busy_until, next_busy_at = EXCLUDED.next_busy_at, updated_at = now()""")
                .param("a", agentId).param("av", availability).param("ac", activity)
                .param("bu", ts(busyUntil)).param("nb", ts(nextBusyAt)).update();
        if (n == 0) return false;
        if (before == null || !before.availability().equals(availability) || !Objects.equals(before.busyUntil(), busyUntil))
            publish(workspaceId, agentId, availability, busyUntil);
        return true;
    }

    /** Gọi sau khi đã xoá trạng thái (tạm dừng, rút lại, gỡ liên kết): web về hiển thị bình thường (FR-11.10). */
    public void cleared(UUID workspaceId, UUID agentId) {
        publish(workspaceId, agentId, null, null);
    }

    public List<StatusView> list(UUID workspaceId) {
        return db.sql("""
                SELECT a.slug AS agent_id, s.availability, s.busy_until, s.next_busy_at, s.updated_at
                FROM person_status s JOIN person_links p ON p.agent_id = s.agent_id JOIN agents a ON a.id = s.agent_id
                WHERE p.workspace_id = ? AND p.consent = 'accepted' ORDER BY a.slug""")
                .param(workspaceId).query(StatusView.class).list();
    }

    private void publish(UUID workspaceId, UUID agentId, String availability, Instant until) {
        String slug = db.sql("SELECT slug FROM agents WHERE id = ?").param(agentId).query(String.class).optional().orElse(null);
        if (slug == null) return;
        var payload = new HashMap<String, Object>();
        payload.put("agentId", slug);
        payload.put("status", availability);
        payload.put("until", until == null ? null : until.toString());
        hub.announceTransient(workspaceId, "PERSON_STATUS_CHANGED", slug, payload);
    }

    private static java.sql.Timestamp ts(Instant t) {
        return t == null ? null : java.sql.Timestamp.from(t);
    }
}
