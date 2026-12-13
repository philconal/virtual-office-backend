-- Telegram: bot của workspace, liên kết owner, hàng đợi tin ra (thiết kế mục 7; FR-9.1–9.3, FR-9.6, NFR-2, NFR-3).
-- V9 (người thật, PR #6, đã lên main) thêm 'microsoft' vào check này; giữ nguyên ở đây, bỏ đi thì V11 làm hỏng kết nối
-- Microsoft đã có (ADD CONSTRAINT thất bại) ngay khi chuỗi nhánh này merge sau #6.
ALTER TABLE connections DROP CONSTRAINT connections_kind_check;
ALTER TABLE connections ADD CONSTRAINT connections_kind_check CHECK (kind IN ('github', 'anthropic', 'microsoft', 'telegram'));
-- Một bot mỗi workspace (FR-9.1): hai bot thì không biết owner đang nói chuyện với bot nào, tin ra gửi qua bot nào.
CREATE UNIQUE INDEX one_telegram_per_workspace ON connections (workspace_id) WHERE kind = 'telegram';

CREATE TABLE telegram_links (
    user_id uuid NOT NULL REFERENCES users ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    chat_id bigint NOT NULL,
    linked_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, workspace_id),
    -- Một chat chỉ thuộc một owner trong workspace: tin vào phải quy được đúng một người thực hiện (FR-9.6).
    UNIQUE (workspace_id, chat_id)
);

-- Chỉ lưu băm của mã: lộ bảng không dùng lại được mã còn hạn. Mã dùng một lần (xoá khi dùng), 10 phút.
CREATE TABLE telegram_link_codes (
    code_hash text PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);

-- Tin ra đi qua bảng để restart/deploy không mất tin; chỉ instance đang giữ lock của bot mới gửi (at-least-once:
-- sập giữa lúc Telegram nhận và lúc ghi 'sent' thì gửi lại một lần).
CREATE TABLE telegram_outbox (
    id bigserial PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    chat_id bigint NOT NULL,
    text text NOT NULL,
    reply_markup jsonb,
    reply_to_message_id bigint,
    -- Ngữ cảnh của task gửi (vd {"requirementId": ...}); reply/bấm nút vào tin này mang lại ref để định tuyến.
    ref jsonb NOT NULL DEFAULT '{}',
    status text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'sent', 'failed')),
    attempts int NOT NULL DEFAULT 0,
    -- Lùi dần sau mỗi lần hỏng (5 s, 20 s, 80 s, 320 s): Telegram/mạng chập vài giây không làm tin thành 'failed'.
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error text,
    telegram_message_id bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    sent_at timestamptz
);

CREATE INDEX telegram_outbox_pending ON telegram_outbox (workspace_id, id) WHERE status = 'pending';
CREATE INDEX telegram_outbox_by_message ON telegram_outbox (workspace_id, chat_id, telegram_message_id) WHERE telegram_message_id IS NOT NULL;
