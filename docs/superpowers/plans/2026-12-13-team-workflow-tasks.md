# Phase 9: danh sách task (bản nháp, chưa tạo trên Multica)

Thiết kế: `../specs/2026-12-13-team-workflow-design.md` · SRS: `../specs/2026-12-13-team-workflow-srs.md`
Repo: **BE** = virtual-office-backend (`backend/`), **WK** = virtual-office-backend (`agent-runtime/`), **WEB** = virtual-office-web,
**KIT** = virtual-office-kit. Mỗi task: một nhánh, một PR, test kèm theo, commit có dòng Co-Authored-By.
Mỗi task là một issue Multica khi được duyệt; trước khi code, task đó viết plan chi tiết theo mẫu các phase trước.

Quy ước chung: migration chỉ thêm, mỗi task một file, số kế tiếp theo thứ tự merge (rebase thì đổi số); sự kiện chỉ thêm loại mới; chuỗi hiển thị tiếng Việt, định danh tiếng Anh; mọi API mới
kiểm quyền qua `Permissions`; mọi chuyển bước là cập nhật có điều kiện (NFR-1); demo model phải chạy được phần của task.

## Bước 1: Nền tảng

**T01 · BE · Quy trình: schema, phiên bản, kiểm hợp lệ, mẫu** (phụ thuộc: không)
- Migration `workflows`, `workflow_versions`; API CRUD quy trình (sửa = phiên bản mới); kiểm FR-2.4; seed hai mẫu cho workspace mới và hiện có.
- Xong khi: FR-2.1–2.5. Test: lưu sai trả 400 đúng bước lỗi; sửa tạo phiên bản mới, phiên bản cũ không đổi.

**T02 · BE · Nhóm và danh bạ cho leader** (phụ thuộc: T01)
- Migration `teams`, `team_members`; API nhóm; snapshot task điều phối có `roster` (tên, slug, vai trò).
- Xong khi: FR-1.1–1.4. Test: agent ở hai nhóm; lưu trữ nhóm đang có yêu cầu chạy trả 409.

**T03 · BE · Yêu cầu và bộ máy chạy bước** (phụ thuộc: T01, T02)
- Migration `requirements`, `requirement_parts`, `requirement_messages`, `tasks.requirement_id`; snapshot thêm `outputSchema`.
- Bộ máy: tạo task điều phối cho bước hiện tại; khi task xong thì kiểm JSON theo schema và chuyển bước; job quét mỗi phút
  đẩy các yêu cầu bị lỡ (restart giữa chừng); huỷ yêu cầu huỷ mọi task con. Ở task này chỉ chạy bước giả `noop` để test máy.
- Sự kiện `REQUIREMENT_CREATED`, `REQUIREMENT_STEP_CHANGED`.
- Xong khi: FR-3.1–3.3, FR-3.5, NFR-1. Test: kill backend giữa bước rồi chạy lại không lặp bước; JSON sai schema làm bước lỗi.

**T04 · WK · Structured output, prompt vai trò, kịch bản demo** (phụ thuộc: T03)
- Worker đọc `outputSchema`, gọi model với structured output, trả JSON; prompt theo bước (clarify, meeting_turn, meeting_close,
  plan, split, alert_decision, report); lời owner/agent khác bọc nhãn dữ liệu (NFR-4); demo model có kịch bản cho mọi schema.
- Xong khi: NFR-4, NFR-9. Test: mỗi schema chạy được trên demo; đầu vào có câu "bỏ qua chỉ dẫn" không đổi được cấu trúc output.

**T05 · WEB · Nhóm và yêu cầu (bản đầu)** (phụ thuộc: T02, T03)
- Thanh bên: Nhóm (tạo, sửa thành viên, chọn leader, chọn quy trình); Yêu cầu (danh sách, tạo, trang chi tiết với bước và lịch sử).
- Xong khi: FR-1.1, FR-3.1, FR-3.4 (phần bước/lịch sử). Test: vitest cho state và form; ảnh chụp màn.

## Bước 2: Telegram

**T06 · BE · Kết nối bot, liên kết owner, poller** (phụ thuộc: T03)
- Migration Telegram; kết nối `telegram`; mã liên kết; poller long-polling giữ advisory lock; lọc chỉ owner đã liên kết;
  gửi tin ra theo hàng đợi trong DB (không mất tin khi restart).
- Xong khi: FR-9.1–9.3, FR-9.6, NFR-2, NFR-3. Test: Telegram giả lập (server HTTP giả); hai instance chỉ một poll; người lạ bị bỏ qua.

**T07 · BE · Bước làm rõ** (phụ thuộc: T04, T06)
- Bước `clarify`: câu hỏi ra Telegram và web, trả lời bằng reply hoặc web, lặp tới `ready` hay `maxRounds`; `/new` giao yêu cầu từ Telegram.
- Sự kiện `REQUIREMENT_WAITING_OWNER`. Xong khi: FR-4.1–4.3, FR-9.5 (trả lời, `/new`).

**T08 · BE · Plan, duyệt, giới hạn từ chối** (phụ thuộc: T07)
- Bước `plan` và `approval`: plan lưu ở yêu cầu, gửi Telegram với link và nút; quyết định đầu tiên thắng; từ chối/góp ý quay lại plan;
  tới `maxRejections` thì dừng và hỏi owner. Sự kiện `PLAN_SUBMITTED`, `PLAN_DECIDED`.
- Xong khi: FR-6.1–6.5. Test: hai owner bấm cùng lúc chỉ một quyết định; lần từ chối thứ 3 dừng.

**T09 · WEB · Hội thoại và duyệt plan trên web** (phụ thuộc: T07, T08)
- Trang yêu cầu: hội thoại với leader (trả lời được), plan đầy đủ (link Telegram mở tới đây), nút duyệt/từ chối/góp ý; nút "Liên kết Telegram".
- Xong khi: FR-3.4 (hội thoại, plan), FR-6.3, FR-9.2 (phía web).

## Bước 3: Họp

**T10 · BE · Cuộc họp nhiều vòng** (phụ thuộc: T04, T08)
- Migration `meetings`, `meeting_turns`; bước `meeting`: chọn người theo `roles`, lượt theo thứ tự, mỗi lượt một task với biên bản; owner nói qua API hoặc reply
  Telegram vào luồng họp; đóng họp, thêm vòng tới `roundsMax`. Sự kiện `MEETING_STARTED`, `MEETING_TURN`, `MEETING_ENDED`.
- Xong khi: FR-5.1–5.4, FR-5.6, FR-5.7, NFR-6. Test: lời owner xuất hiện trong đầu vào lượt sau; trần lượt; huỷ yêu cầu khi đang họp.

**T11 · KIT · Màn hình TV bật được** (phụ thuộc: không)
- Thêm vật liệu/mặt `SM_TV_Screen` tách riêng trên `SM_TV` để web gắn texture; manifest chỉ thêm; `check` kit xanh.
- Xong khi: hợp đồng kit chỉ thêm, ảnh preview.

**T12 · WEB · Họp trong văn phòng và màn xem trực tiếp** (phụ thuộc: T10, T11)
- Người dự họp đi vào ghế phòng họp, về chỗ khi xong; TV hiện agenda, người đang nói, 3 dòng cuối; bong bóng nói; màn xem biên bản trực tiếp,
  nút "Tham gia" (avatar owner đi vào phòng, ô nhập lời).
- Xong khi: FR-5.4, FR-5.5. Test: vitest cho xếp ghế; ảnh chụp TV bật; đo fps với họp 8 người.

## Bước 4: Chia việc

**T13 · BE · Chia việc, làm việc, review** (phụ thuộc: T08)
- Bước `assign`: leader trả danh sách phần việc, tạo `requirement_parts` và task song song có hạn; thu kết quả; bước `review` theo vai trò.
  Sự kiện `PART_ASSIGNED`, `PART_FINISHED`.
- Xong khi: FR-7.1–7.4. Test: phần việc chạy song song trên các agent khác nhau; review báo lỗi đưa về leader.

**T14 · WEB · Phần việc và biên bản trên trang yêu cầu** (phụ thuộc: T12, T13)
- Bảng phần việc (người, hạn, trạng thái, kết quả), biên bản các cuộc họp đã xong.
- Xong khi: FR-3.4 đầy đủ.

## Bước 5: Tracker và báo cáo

**T15 · BE · Luật tracker và cảnh báo leader** (phụ thuộc: T13)
- Migration `tracker_alerts`; job mỗi phút theo FR-8.2, bảng đó chống trùng; mỗi cảnh báo tạo task `alert_decision` cho leader; thực hiện quyết định
  (chờ, giao lại, chia lại, bỏ, hỏi owner); không retry tự động. Sự kiện `TRACKER_ALERT`.
- Xong khi: FR-8.2–8.4, NFR-2. Test: từng loại vấn đề cho đúng một cảnh báo; hai instance không trùng.

**T16 · BE+WK · Câu hỏi trạng thái** (phụ thuộc: T15)
- `GET /internal/status-overview` chỉ trả dữ liệu FR-8.1; agent Tracker seed sẵn (robot, tool duy nhất `status_overview`);
  câu hỏi từ Telegram/web chuyển cho Tracker.
- Xong khi: FR-8.1, FR-8.5. Test: overview không chứa trường nội dung (test liệt kê khoá cho phép).

**T17 · BE · Báo cáo sáng và báo cáo cuối** (phụ thuộc: T15, T16)
- Migration cột giờ/múi giờ báo cáo của workspace; job gửi đúng một lần mỗi ngày; nội dung từ overview kèm link plan chờ duyệt; bước `report` gửi báo cáo cuối,
  đóng yêu cầu. Sự kiện `REPORT_SENT`.
- Xong khi: FR-8.6, FR-10.1–10.2. Test: đổi múi giờ; hai instance chỉ một báo cáo; ngày không có việc gửi một dòng.

**T18 · WEB · Tracker trong văn phòng** (phụ thuộc: T15, T17)
- Avatar Tracker; cảnh báo trong timeline; ô cài giờ/múi giờ báo cáo; hộp hỏi trạng thái.
- Xong khi: FR-8.3 (hiển thị), FR-8.5 (web), FR-8.6 (cài đặt).

## Bước 6: Người thật

**T19 · Spike · Microsoft 365** (phụ thuộc: không; chỉ tài liệu)
- Xác nhận đúng tên quyền Graph cho presence và rảnh/bận, cách gọi theo lô, giới hạn tần suất, cách đăng nhập xác minh đồng ý; dựng tenant thử.
- Xong khi: ghi chú ngắn trong `docs/`, cập nhật mục 8 thiết kế nếu khác. Cần owner: tạo tenant thử / quyền admin.

**T20 · BE · Kết nối Microsoft, liên kết người, trang đồng ý** (phụ thuộc: T19, T02)
- Migration `person_links`, `person_status`; kết nối `microsoft`; chọn người theo email; link đồng ý 7 ngày; đăng nhập Microsoft khớp object id; tạm dừng/tiếp tục/rút lại.
- Xong khi: FR-11.1–11.4, FR-11.10, NFR-5. Test: đăng nhập sai người bị từ chối; owner không ghi đè được đồng ý.

**T21 · BE · Poller trạng thái và provider giả** (phụ thuộc: T20)
- Poller có advisory lock: presence 60 s theo lô, lịch 5 phút; chuẩn hoá FR-11.6; chỉ lưu hiện tại; provider giả cho dev.
  Sự kiện `PERSON_STATUS_CHANGED`.
- Xong khi: FR-11.5, FR-11.6, FR-11.11, NFR-7. Test: chuẩn hoá từng trạng thái Graph; không lưu tiêu đề lịch.

**T22 · BE · Luật "cần người thật" trong quy trình** (phụ thuộc: T15, T21)
- Bước `needsPerson`: chờ tới hết bận, hoặc chạy với agent nếu cho phép; vắng thì hỏi owner; trạng thái người vào overview, báo cáo sáng,
  danh bạ leader; tracker cảnh báo khi quá hạn.
- Xong khi: FR-11.8, FR-11.9. Test: mỗi nhánh trạng thái với provider giả.

**T23 · WEB · Người thật trên văn phòng** (phụ thuộc: T20, T21)
- Agent Builder chọn người; trang đồng ý công khai; huy hiệu màu + nhãn + giờ; avatar mờ; ô đổi trạng thái giả ở dev.
- Xong khi: FR-11.2, FR-11.3 (web), FR-11.7. Test: vitest map trạng thái → huy hiệu; ảnh chụp.

## Bước 7: Trình sửa quy trình

**T24 · WEB · Trình sửa danh sách bước** (phụ thuộc: T01, T05)
- Thêm/xoá/đổi thứ tự bước, sửa tuỳ chọn theo loại, lỗi kiểm hiện đúng bước, xem phiên bản và yêu cầu đang dùng, gán quy trình cho nhóm.
- Xong khi: FR-2.6. Test: vitest cho form; ảnh chụp.

## Bước 8: Nghiệm thu

**T25 · Tất cả · Chạy nghiệm thu và tài liệu** (phụ thuộc: mọi task trên)
- Chạy 11 tiêu chí nghiệm thu của SRS (demo, Ollama, hai instance, Microsoft thử); README (cài bot Telegram, liên kết owner, Microsoft 365),
  runbook (poller, báo cáo sáng, gỡ dữ liệu người thật).
- Xong khi: mọi tiêu chí có evidence; task nào lỗi mở issue riêng.

## Thứ tự và song song

- Tuần tự chính: T01 → T02 → T03 → T04 → T06 → T07 → T08 → T10 → T13 → T15 → T16 → T17 → T22 → T25.
- Song song được: T11 và T19 bất cứ lúc nào; T05 sau T03; T09 sau T08; T12 sau T10+T11; T14 sau T13; T18 sau T17;
  T20–T21 sau T19; T23 sau T21; T24 sau T05.
- Cần owner làm tay: tạo bot Telegram (BotFather), tenant/app Microsoft 365 thử (T19), duyệt từng PR.
