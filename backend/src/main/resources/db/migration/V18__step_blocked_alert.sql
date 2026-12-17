-- Tracker hỏi owner khi một bước bị chặn vì task của bước lỗi (VIRT-80).
ALTER TABLE tracker_alerts DROP CONSTRAINT tracker_alerts_kind_check;
ALTER TABLE tracker_alerts ADD CONSTRAINT tracker_alerts_kind_check CHECK (kind IN
    ('part_failed', 'part_overdue', 'agent_stalled', 'meeting_turn_waiting', 'approval_waiting', 'budget', 'person_unavailable', 'step_blocked'));
