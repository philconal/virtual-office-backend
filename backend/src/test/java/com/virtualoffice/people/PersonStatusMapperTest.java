package com.virtualoffice.people;

import static org.assertj.core.api.Assertions.assertThat;

import com.virtualoffice.connection.MicrosoftGateway.BusySlot;
import com.virtualoffice.connection.MicrosoftGateway.Presence;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PersonStatusMapperTest {
    static final Instant NOW = Instant.parse("2026-12-13T09:00:00Z");

    static Instant at(String hhmm) {
        return Instant.parse("2026-12-13T" + hhmm + ":00Z");
    }

    @Test void everyGraphAvailabilityMaps() {
        var expected = Map.ofEntries(
                Map.entry("Available", "available"), Map.entry("Busy", "busy"), Map.entry("InACall", "busy"),
                Map.entry("InAMeeting", "in_meeting"), Map.entry("Presenting", "in_meeting"),
                Map.entry("DoNotDisturb", "dnd"), Map.entry("Focusing", "dnd"), Map.entry("Away", "away"),
                Map.entry("BeRightBack", "away"), Map.entry("Offline", "offline"),
                Map.entry("PresenceUnknown", "unknown"), Map.entry("SomethingNew", "unknown"));
        expected.forEach((graph, ours) ->
                assertThat(PersonStatusMapper.availability(new Presence(graph, graph, false))).as(graph).isEqualTo(ours));
        assertThat(PersonStatusMapper.availability(null)).isEqualTo("unknown");
        assertThat(PersonStatusMapper.availability(new Presence(null, null, false))).isEqualTo("unknown");
    }

    @Test void outOfOfficeWins() {
        assertThat(PersonStatusMapper.availability(new Presence("Available", "Available", true))).isEqualTo("out_of_office");
        assertThat(PersonStatusMapper.availability(new Presence("Offline", "OutOfOffice", false))).isEqualTo("out_of_office");
    }

    @Test void busyUntilFollowsTheCurrentBlock() {
        var slots = List.of(
                new BusySlot("busy", at("08:30"), at("09:30")),
                new BusySlot("oof", at("09:30"), at("10:00")),      // liền khối → kéo dài tới 10:00
                new BusySlot("tentative", at("10:00"), at("11:00")), // không tính
                new BusySlot("busy", at("13:00"), at("14:00")));
        var b = PersonStatusMapper.busy(slots, NOW);
        assertThat(b.busyUntil()).isEqualTo(at("10:00"));
        assertThat(b.nextBusyAt()).isEqualTo(at("13:00"));
    }

    @Test void freeNowOnlyHasNextBusy() {
        var b = PersonStatusMapper.busy(List.of(
                new BusySlot("busy", at("07:00"), at("08:00")),
                new BusySlot("workingElsewhere", at("09:00"), at("12:00")),
                new BusySlot("busy", at("11:00"), at("11:30"))), NOW);
        assertThat(b.busyUntil()).isNull();
        assertThat(b.nextBusyAt()).isEqualTo(at("11:00"));
        assertThat(PersonStatusMapper.busy(List.of(), NOW)).isEqualTo(new PersonStatusMapper.Busy(null, null));
    }

    @Test void slotRecordCarriesNoTitle() {
        // Hợp đồng gateway: khoảng lịch chỉ có status + giờ; không có chỗ để lỡ lưu tiêu đề/địa điểm (FR-11.5).
        assertThat(BusySlot.class.getRecordComponents()).extracting(c -> c.getName()).containsExactly("status", "start", "end");
    }
}
