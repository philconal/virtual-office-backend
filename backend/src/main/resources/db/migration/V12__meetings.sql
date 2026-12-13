-- Cuộc họp nhiều vòng của bước `meeting` (thiết kế D4, mục 3 "Họp", mục 5; FR-5.1–5.4, FR-3.3, NFR-6).
CREATE TABLE meetings (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    requirement_id uuid NOT NULL REFERENCES requirements ON DELETE CASCADE,
    -- Lặp lại workspace của yêu cầu: API kiểm quyền và tin Telegram tra cuộc họp theo workspace không cần join.
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    team_id uuid NOT NULL REFERENCES teams ON DELETE CASCADE,
    step_index int NOT NULL CHECK (step_index >= 0),
    agenda text NOT NULL,
    -- Slug theo thứ tự nói, leader đầu tiên; chốt lúc bắt đầu để đổi thành viên nhóm giữa chừng không xáo thứ tự lượt.
    participants jsonb NOT NULL CHECK (jsonb_typeof(participants) = 'array'),
    rounds_default int NOT NULL,
    rounds_max int NOT NULL,
    round int NOT NULL DEFAULT 1 CHECK (round >= 1),
    -- closing: đang chờ leader tóm tắt; owner không nói chen vào lúc này.
    status text NOT NULL DEFAULT 'running' CHECK (status IN ('running', 'closing', 'ended', 'cancelled')),
    summary text,
    decisions jsonb,
    started_at timestamptz NOT NULL DEFAULT now(),
    ended_at timestamptz,
    -- Một cuộc họp mỗi bước: bộ máy chạy lại bước (restart, hai instance) không đẻ cuộc họp thứ hai.
    UNIQUE (requirement_id, step_index)
);

CREATE TABLE meeting_turns (
    id bigserial PRIMARY KEY,
    meeting_id uuid NOT NULL REFERENCES meetings ON DELETE CASCADE,
    round int NOT NULL,
    -- Thứ tự trong cả cuộc họp (lời owner xen giữa các lượt agent); ghi dưới khoá dòng meetings nên không trùng.
    seq int NOT NULL,
    speaker_agent_id uuid REFERENCES agents ON DELETE CASCADE,
    speaker_user_id uuid REFERENCES users ON DELETE CASCADE,
    text text NOT NULL,
    -- Task đã sinh ra lượt này (lượt agent); trần lượt NFR-6 đếm theo các dòng này.
    task_id uuid REFERENCES tasks ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (meeting_id, seq),
    -- Mỗi lời có đúng một người nói: agent (lượt họp) hoặc owner (FR-5.4).
    CHECK ((speaker_agent_id IS NULL) <> (speaker_user_id IS NULL))
);
