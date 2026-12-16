package com.virtualoffice.requirement;

import com.virtualoffice.telegram.Telegram;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Báo cáo sáng (FR-8.6, thiết kế mục 6): mỗi ngày một lần, ở giờ và múi giờ của workspace, gửi mọi owner đã liên kết. Chỉ dựng
 * từ {@link StatusOverview} (không đọc nội dung yêu cầu, kết quả). Chạy trên mọi instance: ngày gửi được nhận bằng một UPDATE có
 * điều kiện, cùng transaction với tin gửi đi, nên đúng một instance gửi và gửi lỗi thì phút sau gửi lại (NFR-2).
 */
@Service
public class MorningReport {
    private static final Logger log = LoggerFactory.getLogger(MorningReport.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final Map<String, String> STATUS = Map.of("active", "đang chạy", "waiting_owner", "chờ owner",
            "waiting_person", "chờ người thật", "blocked", "bị chặn");

    /**
     * Tới giờ và chưa gửi cho ngày địa phương hôm nay. So {@code <} chứ không {@code <>}: đổi sang múi giờ chậm hơn thì ngày
     * địa phương lùi lại, không được gửi lần hai cho cùng buổi sáng.
     */
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("HH:mm");
    static final Map<String, String> AVAILABILITY = Map.of("available", "sẵn sàng", "busy", "bận", "in_meeting", "đang họp",
            "dnd", "không làm phiền", "away", "vắng", "offline", "ngoại tuyến", "out_of_office", "nghỉ phép", "unknown", "không rõ");
    private static final String DUE = """
            (w.last_report_date IS NULL OR w.last_report_date < CAST(CAST(:now AS timestamptz) AT TIME ZONE w.report_time_zone AS date))
            AND extract(hour FROM CAST(:now AS timestamptz) AT TIME ZONE w.report_time_zone) >= w.report_hour""";

    private final JdbcClient db;
    private final StatusOverview overview;
    private final Telegram telegram;
    private final TransactionTemplate tx;
    private final String webUrl;
    private final boolean enabled;

    MorningReport(JdbcClient db, StatusOverview overview, Telegram telegram, PlatformTransactionManager tm,
            @Value("${app.web-url:}") String webUrl, @Value("${app.morning-report-enabled:true}") boolean enabled) {
        this.db = db;
        this.overview = overview;
        this.telegram = telegram;
        this.webUrl = webUrl.endsWith("/") ? webUrl.substring(0, webUrl.length() - 1) : webUrl;
        this.enabled = enabled;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void scheduled() {
        if (!enabled) return;
        try {
            scan(Instant.now());
        } catch (RuntimeException e) {
            log.warn("Morning report scan failed, retrying next minute", e);
        }
    }

    /** Một lượt quét ở thời điểm {@code now}; trả số workspace instance này đã nhận gửi. Lỗi một workspace không chặn cái khác. */
    public int scan(Instant now) {
        var at = now.atOffset(ZoneOffset.UTC);
        int sent = 0;
        for (UUID ws : db.sql("SELECT w.id FROM workspaces w WHERE " + DUE).param("now", at).query(UUID.class).list()) {
            try {
                if (Boolean.TRUE.equals(tx.execute(s -> send(ws, at)))) sent++;
            } catch (RuntimeException e) {
                log.warn("Morning report for workspace {} failed, retrying next minute", ws, e);
            }
        }
        return sent;
    }

    private boolean send(UUID ws, OffsetDateTime now) {
        // Instance kia đang giữ dòng thì câu này chờ nó commit rồi xét lại điều kiện: chỉ một bên nhận được ngày.
        var claimed = db.sql("UPDATE workspaces w SET last_report_date = CAST(CAST(:now AS timestamptz) AT TIME ZONE w.report_time_zone AS date) "
                + "WHERE w.id = :w AND " + DUE + " RETURNING w.last_report_date")
                .param("now", now).param("w", ws).query(LocalDate.class).optional();
        if (claimed.isEmpty()) return false;
        var day = claimed.get();
        telegram.sendToOwners(ws, text(ws, day), null, Map.of("kind", "morning_report", "date", day.toString()));
        return true;
    }

    private java.time.ZoneId zone(UUID ws) {
        return java.time.ZoneId.of(db.sql("SELECT report_time_zone FROM workspaces WHERE id = ?").param(ws).query(String.class).single());
    }

    /** "Nhóm A" giữ nguyên, "Core" thành "Nhóm Core" (VIRT-83). */
    public static String teamLabel(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).startsWith("nhóm") ? name : "Nhóm " + name;
    }

    private String text(UUID ws, LocalDate day) {
        var b = new StringBuilder("Báo cáo sáng " + DAY.format(day));
        int open = 0;
        for (var t : overview.of(ws).teams()) {
            if (t.requirements().isEmpty()) continue;
            b.append("\n\n").append(teamLabel(t.name())).append(" (leader ").append(t.leader()).append("):");
            for (var r : t.requirements()) {
                open++;
                b.append("\n- \"").append(r.title()).append("\": bước ").append(r.stepNumber()).append('/').append(r.stepCount())
                        .append(' ').append(r.step()).append(" (").append(STATUS.getOrDefault(r.status(), r.status())).append(')');
                if (r.meeting() != null) b.append(", đang họp vòng ").append(r.meeting().round()).append('/').append(r.meeting().rounds());
                if (r.partsTotal() > 0) b.append(", phần việc xong ").append(r.partsDone()).append('/').append(r.partsTotal());
                if (r.waitingOwnerFor() != null) {
                    b.append("\n  Chờ owner: ").append(r.waitingOwnerFor());
                    if (!webUrl.isEmpty()) b.append(" — ").append(webUrl).append("/#/requirements/").append(r.id());
                }
                if (!r.alerts().isEmpty()) b.append("\n  Cảnh báo: ").append(String.join("; ", r.alerts()));
            }
            // Người thật của nhóm (FR-11.8): chỉ trạng thái và giờ, theo múi giờ báo cáo của workspace.
            var people = t.people().stream().map(p -> p.name() + " " + AVAILABILITY.getOrDefault(p.availability(), p.availability())
                    + (p.busyUntil() == null || p.availability().equals("available") ? ""
                            : " tới " + HOUR.format(p.busyUntil().atZoneSameInstant(zone(ws))))).toList();
            if (!people.isEmpty()) b.append("\n  Người thật: ").append(String.join("; ", people));
        }
        return open == 0 ? "Báo cáo sáng " + DAY.format(day) + ": không có việc đang chạy." : b.toString();
    }
}
