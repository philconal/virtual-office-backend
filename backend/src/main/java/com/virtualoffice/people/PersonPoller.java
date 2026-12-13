package com.virtualoffice.people;

import com.virtualoffice.connection.Connections;
import com.virtualoffice.connection.MicrosoftGateway;
import com.virtualoffice.connection.MicrosoftGateway.BusySlot;
import com.virtualoffice.connection.MicrosoftGateway.Presence;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Poll Microsoft 365 cho các liên kết đã đồng ý: presence mỗi 60 s theo lô 650, lịch rảnh/bận mỗi 5 phút theo lô 20
 * (tuần tự, Outlook chỉ cho 4 request song song mỗi mailbox). Chỉ một instance poll mỗi lượt nhờ advisory lock.
 */
@Component
public class PersonPoller {
    private static final Logger log = LoggerFactory.getLogger(PersonPoller.class);
    private static final int PRESENCE_BATCH = 650;
    private static final int SCHEDULE_BATCH = 20;
    private static final Duration CALENDAR_EVERY = Duration.ofMinutes(5);
    private static final Duration CALENDAR_AHEAD = Duration.ofHours(8);

    private record Person(UUID agentId, UUID workspaceId, UUID connectionId, String objectId, String email,
            Instant busyUntil, Instant nextBusyAt) { }

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Connections connections;
    private final MicrosoftGateway microsoft;
    private final PersonStatuses statuses;
    private volatile Instant lastCalendar = Instant.EPOCH;

    PersonPoller(JdbcClient db, TransactionTemplate tx, Connections connections, MicrosoftGateway microsoft,
            PersonStatuses statuses) {
        this.db = db;
        this.tx = tx;
        this.connections = connections;
        this.microsoft = microsoft;
        this.statuses = statuses;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    void scheduled() {
        try {
            pollAt(Instant.now());
        } catch (RuntimeException e) {
            log.warn("Person status poll failed: {}", e.toString());
        }
    }

    /**
     * shortcut: giữ một transaction (và một connection DB) suốt lượt poll để advisory lock xact tự nhả khi xong hoặc khi
     * instance chết; lượt poll gồm vài request ≤ 10 s mỗi cái. Nếu số kết nối Microsoft lớn, chuyển sang lease theo hàng.
     */
    public void pollAt(Instant now) {
        boolean calendar = Duration.between(lastCalendar, now).compareTo(CALENDAR_EVERY) >= 0;
        Boolean ran = tx.execute(s -> {
            if (!db.sql("SELECT pg_try_advisory_xact_lock(hashtext('people-poller'))").query(Boolean.class).single())
                return false;
            var people = db.sql("""
                    SELECT p.agent_id, p.workspace_id, p.connection_id, p.aad_object_id AS object_id, p.email,
                           s.busy_until, s.next_busy_at
                    FROM person_links p LEFT JOIN person_status s ON s.agent_id = p.agent_id
                    WHERE p.consent = 'accepted'""")
                    .query((rs, i) -> new Person(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                            rs.getObject(3, UUID.class), rs.getString(4).toLowerCase(), rs.getString(5).toLowerCase(),
                            rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant(),
                            rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant())).list();
            var byConnection = people.stream().collect(Collectors.groupingBy(Person::connectionId));
            byConnection.forEach((connectionId, group) -> pollConnection(group, calendar, now));
            return true;
        });
        if (Boolean.TRUE.equals(ran) && calendar) lastCalendar = now;
    }

    private void pollConnection(List<Person> group, boolean calendar, Instant now) {
        var first = group.getFirst();
        var app = connections.microsoftApp(first.workspaceId(), first.connectionId()).orElse(null);
        // Provider giả: trạng thái đổi tay trên web, poller không đụng.
        if (app == null || app.fake()) return;
        Map<String, Presence> presence = new HashMap<>();
        boolean presenceOk = true;
        try {
            for (int i = 0; i < group.size(); i += PRESENCE_BATCH)
                presence.putAll(microsoft.presences(app, group.subList(i, Math.min(group.size(), i + PRESENCE_BATCH))
                        .stream().map(Person::objectId).toList()));
        } catch (RuntimeException e) {
            presenceOk = false;
            log.warn("Presence poll failed for connection {}: {}", first.connectionId(), e.getClass().getSimpleName());
        }
        Map<String, PersonStatusMapper.Busy> busy = new HashMap<>();
        if (calendar) {
            for (int i = 0; i < group.size(); i += SCHEDULE_BATCH) {
                var batch = group.subList(i, Math.min(group.size(), i + SCHEDULE_BATCH));
                try {
                    var slots = microsoft.schedules(app, batch.stream().map(Person::email).toList(), now, now.plus(CALENDAR_AHEAD));
                    for (var p : batch) {
                        List<BusySlot> mine = slots.get(p.email());
                        if (mine == null) continue;
                        busy.put(p.email(), PersonStatusMapper.busy(mine, now));
                    }
                } catch (RuntimeException e) {
                    log.warn("Calendar poll failed for connection {}: {}", first.connectionId(), e.getClass().getSimpleName());
                }
            }
        }
        for (var p : group) {
            // Không đọc được thì "không rõ", không giữ trạng thái cũ đã sai.
            String availability = presenceOk ? PersonStatusMapper.availability(presence.get(p.objectId())) : "unknown";
            var b = busy.get(p.email());
            Instant until = b != null ? b.busyUntil() : stillAhead(p.busyUntil(), now);
            Instant next = b != null ? b.nextBusyAt() : stillAhead(p.nextBusyAt(), now);
            var pr = presence.get(p.objectId());
            statuses.set(p.workspaceId(), p.agentId(), availability, pr == null ? null : pr.activity(), until, next);
        }
    }

    private static Instant stillAhead(Instant t, Instant now) {
        return t != null && t.isAfter(now) ? t : null;
    }
}
