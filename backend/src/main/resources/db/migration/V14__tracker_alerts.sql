-- Cảnh báo của tracker (thiết kế mục 6; FR-8.2–8.4, NFR-2). Job chạy trên mọi instance; index duy nhất trên các cảnh báo còn
-- mở là thứ bảo đảm mỗi vấn đề chỉ báo leader một lần: instance nào chèn được dòng thì instance đó tạo task cho leader.
CREATE TABLE tracker_alerts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    requirement_id uuid NOT NULL REFERENCES requirements ON DELETE CASCADE,
    part_id uuid REFERENCES requirement_parts ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('part_failed', 'part_overdue', 'agent_stalled', 'meeting_turn_waiting', 'approval_waiting', 'budget')),
    detail text NOT NULL,
    -- Task alert_decision của leader và quyết định đã thực hiện (không có retry tự động: thiếu quyết định thì cảnh báo vẫn mở).
    task_id uuid REFERENCES tasks ON DELETE SET NULL,
    decision jsonb,
    opened_at timestamptz NOT NULL DEFAULT now(),
    -- Đóng khi vấn đề không còn (phần xong, được giao lại, yêu cầu kết thúc…); vấn đề quay lại thì là cảnh báo mới.
    resolved_at timestamptz
);

CREATE UNIQUE INDEX one_open_alert ON tracker_alerts (requirement_id, coalesce(part_id, '00000000-0000-0000-0000-000000000000'), kind)
    WHERE resolved_at IS NULL;
CREATE INDEX tracker_alerts_by_task ON tracker_alerts (task_id) WHERE task_id IS NOT NULL;
