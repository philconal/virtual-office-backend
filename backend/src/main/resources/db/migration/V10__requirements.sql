-- Yêu cầu giao cho một nhóm, chạy theo phiên bản quy trình đã ghim lúc tạo (thiết kế mục 2 D1, mục 3; FR-3.1–3.3, FR-3.5).
-- V9 thuộc nhánh người thật (PR #6, V9__people), nên file này là V10: merge #6 trước, hoặc đổi số lúc merge.
CREATE TABLE requirements (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    team_id uuid NOT NULL REFERENCES teams ON DELETE CASCADE,
    -- Ghim phiên bản: sửa quy trình sau đó không đổi bước của yêu cầu đang chạy (FR-2.3).
    workflow_version_id uuid NOT NULL REFERENCES workflow_versions ON DELETE CASCADE,
    title text NOT NULL,
    body text NOT NULL,
    created_by uuid REFERENCES users ON DELETE SET NULL,
    status text NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'waiting_owner', 'waiting_person', 'blocked', 'done', 'cancelled')),
    step_index int NOT NULL DEFAULT 0 CHECK (step_index >= 0),
    -- Trạng thái của bước hiện tại (vd {"taskId": ...} của task điều phối); về '{}' mỗi lần chuyển bước.
    step_state jsonb NOT NULL DEFAULT '{}',
    -- Lịch sử bước (FR-3.2): mảng chỉ nối thêm, ghi cùng câu UPDATE có điều kiện chuyển bước nên không lệch với step_index.
    history jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(history) = 'array'),
    plan jsonb,
    rejections int NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);

CREATE INDEX requirements_by_workspace ON requirements (workspace_id, created_at DESC);
-- Lưu trữ nhóm hỏi "còn yêu cầu chưa kết thúc không" (FR-1.4); job quét chỉ đọc các yêu cầu đang chạy.
CREATE INDEX requirements_running ON requirements (team_id) WHERE status NOT IN ('done', 'cancelled');

CREATE TABLE requirement_parts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    requirement_id uuid NOT NULL REFERENCES requirements ON DELETE CASCADE,
    title text NOT NULL,
    details text,
    agent_id uuid REFERENCES agents ON DELETE SET NULL,
    task_id uuid REFERENCES tasks ON DELETE SET NULL,
    due_at timestamptz,
    status text NOT NULL DEFAULT 'pending',
    result text,
    created_at timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz
);

CREATE INDEX requirement_parts_by_requirement ON requirement_parts (requirement_id);

-- Hội thoại owner ↔ leader (web và Telegram về sau).
CREATE TABLE requirement_messages (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    requirement_id uuid NOT NULL REFERENCES requirements ON DELETE CASCADE,
    direction text NOT NULL CHECK (direction IN ('in', 'out')),
    author_user_id uuid REFERENCES users ON DELETE SET NULL,
    author_agent_id uuid REFERENCES agents ON DELETE SET NULL,
    kind text NOT NULL CHECK (kind IN ('question', 'answer', 'plan', 'decision', 'report', 'note')),
    text text NOT NULL,
    telegram_message_id bigint,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX requirement_messages_by_requirement ON requirement_messages (requirement_id, created_at);

ALTER TABLE tasks ADD COLUMN requirement_id uuid REFERENCES requirements ON DELETE CASCADE;
-- Huỷ yêu cầu tìm mọi task con; task thường (không thuộc yêu cầu nào) không vào index.
CREATE INDEX tasks_by_requirement ON tasks (requirement_id) WHERE requirement_id IS NOT NULL;
