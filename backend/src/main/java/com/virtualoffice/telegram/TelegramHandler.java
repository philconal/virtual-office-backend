package com.virtualoffice.telegram;

import java.util.Map;
import java.util.UUID;

/**
 * Điểm cắm cho tin vào từ owner đã liên kết: trả lời làm rõ (VIRT-61), duyệt plan (VIRT-62), {@code /new}, câu hỏi
 * trạng thái (VIRT-70/71). Handler đầu tiên (theo {@code @Order}) trả {@code true} là xong; không ai nhận thì bot gửi
 * hướng dẫn. Chạy trong transaction của update: ghi {@code requirement_messages}, sự kiện và tin trả lời
 * ({@link Telegram#reply}) cùng commit (FR-9.6). Tin của người lạ không bao giờ tới đây (FR-9.3).
 */
public interface TelegramHandler {
    /**
     * @param messageId        tin của owner, hoặc tin của bot chứa nút vừa bấm
     * @param text             nội dung tin; {@code null} khi là bấm nút
     * @param replyToMessageId tin của bot mà owner reply vào, nếu có
     * @param callbackData     {@code data} của nút vừa bấm, nếu có
     * @param ref              {@code ref} lúc gửi tin của bot mà owner reply/bấm nút (vd {"requirementId": ...}); rỗng nếu không có
     */
    record Inbound(UUID workspaceId, UUID userId, long chatId, long messageId, String text, Long replyToMessageId,
            String callbackData, Map<String, Object> ref) {
        // chat_id và nội dung không được vào log (NFR-3) nếu handler lỡ log cả bản ghi.
        @Override
        public String toString() {
            return "Inbound[workspaceId=" + workspaceId + ", userId=" + userId + ", messageId=" + messageId + "]";
        }
    }

    boolean handle(Inbound in);
}
