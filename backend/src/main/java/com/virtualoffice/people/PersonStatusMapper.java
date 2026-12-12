package com.virtualoffice.people;

import com.virtualoffice.connection.MicrosoftGateway.BusySlot;
import com.virtualoffice.connection.MicrosoftGateway.Presence;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Chuẩn hoá presence + rảnh/bận Graph về 8 trạng thái của FR-11.6 (bảng ở docs/microsoft-365-spike.md mục 2–3). */
final class PersonStatusMapper {
    static final Set<String> STATUSES = Set.of("available", "busy", "in_meeting", "dnd", "away", "offline",
            "out_of_office", "unknown");

    record Busy(Instant busyUntil, Instant nextBusyAt) { }

    private PersonStatusMapper() { }

    static String availability(Presence p) {
        if (p == null) return "unknown";
        if (p.outOfOffice() || "OutOfOffice".equalsIgnoreCase(p.activity())) return "out_of_office";
        return switch (p.availability() == null ? "" : p.availability()) {
            case "InAMeeting", "Presenting" -> "in_meeting";
            case "DoNotDisturb", "Focusing" -> "dnd";
            case "Busy", "InACall" -> "busy";
            case "Available" -> "available";
            case "Away", "BeRightBack" -> "away";
            case "Offline" -> "offline";
            default -> "unknown";
        };
    }

    /**
     * busyUntil = hết khối liền nhau các mục busy/oof đang diễn ra lúc now; nextBusyAt = đầu mục busy/oof kế tiếp sau
     * khối đó. tentative / workingElsewhere / free không tính là bận.
     */
    static Busy busy(List<BusySlot> slots, Instant now) {
        var hard = slots.stream().filter(s -> s.status() != null)
                .filter(s -> s.status().equalsIgnoreCase("busy") || s.status().equalsIgnoreCase("oof"))
                .filter(s -> s.end().isAfter(now)).sorted(Comparator.comparing(BusySlot::start)).toList();
        Instant until = null;
        Instant cursor = now;
        for (var s : hard) {
            if (s.start().isAfter(cursor)) break;
            if (s.end().isAfter(cursor)) cursor = s.end();
            until = cursor;
        }
        Instant after = until == null ? now : until;
        Instant next = hard.stream().map(BusySlot::start).filter(t -> t.isAfter(after)).findFirst().orElse(null);
        return new Busy(until, next);
    }
}
