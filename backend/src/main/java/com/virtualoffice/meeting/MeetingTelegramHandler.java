package com.virtualoffice.meeting;

import com.virtualoffice.telegram.Telegram;
import com.virtualoffice.telegram.TelegramHandler;
import java.util.UUID;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** Owner reply vào tin "Bắt đầu họp" (ref có meetingId): lời đó vào biên bản như nói trên web (FR-5.4). */
@Component
@Order(20)
class MeetingTelegramHandler implements TelegramHandler {
    private final Meetings meetings;
    private final Telegram telegram;

    MeetingTelegramHandler(Meetings meetings, Telegram telegram) {
        this.meetings = meetings;
        this.telegram = telegram;
    }

    @Override
    public boolean handle(Inbound in) {
        if (in.text() == null || in.text().isBlank() || !(in.ref().get("meetingId") instanceof String id)) return false;
        String text = in.text().strip();
        if (text.length() > Meetings.MAX_OWNER_TEXT) {
            telegram.reply(in, "Lời nói tối đa " + Meetings.MAX_OWNER_TEXT + " ký tự, chưa ghi vào cuộc họp", null, null);
            return true;
        }
        boolean said = meetings.ownerSays(in.workspaceId(), UUID.fromString(id), in.userId(), text).isPresent();
        telegram.reply(in, said ? "Đã ghi vào cuộc họp" : "Cuộc họp không còn diễn ra, chưa ghi lời này", null, null);
        return true;
    }
}
