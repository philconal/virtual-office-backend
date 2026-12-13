-- Plan và duyệt (VIRT-62; FR-6.5): owner chọn "làm lại từ họp" sau khi plan bị từ chối quá số lần thì bước họp chạy lại,
-- tức cùng (requirement_id, step_index) có cuộc họp thứ hai. Cuộc họp cũ giữ nguyên biên bản; chỉ cấm hai cuộc họp CÙNG
-- đang diễn ra cho một bước (lý do gốc của UNIQUE: drive chạy lại không đẻ thêm cuộc họp).
ALTER TABLE meetings DROP CONSTRAINT meetings_requirement_id_step_index_key;
CREATE UNIQUE INDEX one_live_meeting_per_step ON meetings (requirement_id, step_index) WHERE status IN ('running', 'closing');
