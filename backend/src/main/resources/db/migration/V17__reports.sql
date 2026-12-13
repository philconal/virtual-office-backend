-- Báo cáo cuối của leader (FR-10.1–10.2), lưu nguyên object JSON đã kiểm schema "report".
ALTER TABLE requirements ADD COLUMN report jsonb;

-- Báo cáo sáng (FR-8.6): giờ và múi giờ do owner đặt. last_report_date là ngày địa phương (theo múi giờ lúc gửi) của lần gửi
-- gần nhất; job chỉ gửi khi cập nhật có điều kiện cột này thành công, nên hai instance không gửi trùng (NFR-2).
ALTER TABLE workspaces
    ADD COLUMN report_hour int NOT NULL DEFAULT 8 CHECK (report_hour BETWEEN 0 AND 23),
    ADD COLUMN report_time_zone text NOT NULL DEFAULT 'Asia/Ho_Chi_Minh',
    ADD COLUMN last_report_date date;
