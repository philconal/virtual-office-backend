-- Người thật trong quy trình (FR-11.9).
-- Phần việc cần người: biết để chờ người đó rảnh rồi mới giao (status 'waiting_person', chưa có task).
ALTER TABLE requirement_parts ADD COLUMN needs_person boolean NOT NULL DEFAULT false;

-- Tracker cảnh báo khi người thật cần cho bước không sẵn sàng quá dueInHours của bước (FR-8.2).
ALTER TABLE tracker_alerts DROP CONSTRAINT tracker_alerts_kind_check;
ALTER TABLE tracker_alerts ADD CONSTRAINT tracker_alerts_kind_check CHECK (kind IN
    ('part_failed', 'part_overdue', 'agent_stalled', 'meeting_turn_waiting', 'approval_waiting', 'budget', 'person_unavailable'));
