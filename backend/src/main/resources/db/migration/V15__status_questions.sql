-- Câu hỏi trạng thái owner gửi qua Telegram (FR-8.5): task của agent Tracker → tin nào cần reply khi task xong. Xoá dòng
-- khi đã trả lời; không giữ nội dung câu hỏi ở đây (nó nằm trong tasks.input như mọi task khác).
CREATE TABLE status_questions (
    task_id uuid PRIMARY KEY REFERENCES tasks ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES users ON DELETE CASCADE,
    chat_id bigint NOT NULL,
    message_id bigint NOT NULL
);
