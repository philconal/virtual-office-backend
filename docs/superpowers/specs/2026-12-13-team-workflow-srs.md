# SRS phase 9: Quy trình làm việc theo nhóm

Ngày: 2026-12-13 · Trạng thái: chờ duyệt · Thiết kế: `2026-12-13-team-workflow-design.md`
Mỗi yêu cầu có mã (FR-x.y / NFR-x) để task và test trỏ tới. "Owner" = vai trò owner của workspace; "boss" = bất kỳ owner nào.

## 1. Phạm vi

Trong phạm vi: nhóm, yêu cầu, quy trình cấu hình được (menu bước cố định, phiên bản, trình sửa danh sách bước), họp nhiều
vòng có owner tham gia, duyệt plan, chia việc song song, tracker chỉ đọc trạng thái, Telegram (hỏi, duyệt, báo cáo, báo cáo
sáng), agent đại diện người thật qua Microsoft 365.
Ngoài phạm vi: kênh chat khác Telegram, presence từ WhatsApp/Telegram, trình sửa quy trình dạng đồ thị, giao diện/bố cục
văn phòng tuỳ biến, retry tự động, đo năng suất.

## 2. Người dùng và tác nhân

| Tác nhân | Làm được |
|---|---|
| Owner (boss) | Tạo nhóm/quy trình, giao yêu cầu, trả lời leader, duyệt/từ chối plan, xem và tham gia họp, hỏi tracker, liên kết Telegram, liên kết người thật |
| Member | Giao yêu cầu, xem văn phòng, xem họp (không nói, không duyệt) |
| Leader (agent) | Làm rõ, họp, viết plan, chia việc, quyết định khi có cảnh báo, báo cáo |
| Thành viên nhóm (agent) | Nói trong họp theo vai trò, làm phần việc, review/QA |
| Tracker (hệ thống + agent) | Theo dõi trạng thái tổng quát, cảnh báo leader, trả lời câu hỏi trạng thái, báo cáo sáng |
| Người thật | Đồng ý / tạm dừng / rút lại việc chia sẻ trạng thái của mình |

## 3. Yêu cầu chức năng

### FR-1 Nhóm
- FR-1.1 Owner tạo, sửa, lưu trữ nhóm: tên, một leader, danh sách thành viên, một quy trình.
- FR-1.2 Một workspace có nhiều nhóm; một agent ở được nhiều nhóm; leader không cần nằm trong danh sách thành viên.
- FR-1.3 Leader nhận được danh bạ nhóm (tên, slug, vai trò, trạng thái người thật nếu có) trong mọi task điều phối.
- FR-1.4 Lưu trữ nhóm khi còn yêu cầu đang chạy: 409.

### FR-2 Quy trình
- FR-2.1 Quy trình là danh sách bước; mỗi bước có loại thuộc menu `clarify, meeting, plan, approval, assign, review, report`, nhãn tự do, tuỳ chọn theo loại.
- FR-2.2 Lưu quy trình = thêm phiên bản mới; phiên bản cũ không đổi.
- FR-2.3 Yêu cầu ghim phiên bản lúc tạo và chạy hết theo phiên bản đó.
- FR-2.4 Kiểm khi lưu: loại bước hợp lệ; `approval` đứng sau một `plan`; `report` là bước cuối; tuỳ chọn trong giới hạn (vòng họp 1–10, `maxRejections` 1–10, hạn 1–720 giờ). Sai: 400 kèm bước lỗi.
- FR-2.5 Có sẵn hai mẫu "Software feature" và "Business request" cho mỗi workspace mới và workspace hiện có.
- FR-2.6 Trình sửa trên web: thêm, xoá, đổi thứ tự, sửa tuỳ chọn bước; xem phiên bản; thấy yêu cầu nào dùng phiên bản nào.

### FR-3 Yêu cầu
- FR-3.1 Owner hoặc member giao yêu cầu (tiêu đề, nội dung) cho một nhóm, trên web hoặc Telegram (owner).
- FR-3.2 Yêu cầu có trạng thái `active, waiting_owner, waiting_person, blocked, done, cancelled`, bước hiện tại và lịch sử bước.
- FR-3.3 Owner huỷ được yêu cầu; huỷ kéo theo huỷ cuộc họp và mọi task đang chạy của yêu cầu.
- FR-3.4 Trang chi tiết yêu cầu: bước, hội thoại với leader, plan, phần việc và kết quả, biên bản họp, cảnh báo.
- FR-3.5 Yêu cầu sống qua restart backend/worker và deploy mà không mất bước hay lặp bước đã xong.

### FR-4 Làm rõ (clarify)
- FR-4.1 Leader xem yêu cầu và trả về danh sách câu hỏi hoặc "đã rõ".
- FR-4.2 Có câu hỏi: gửi tới mọi owner đã liên kết Telegram và hiện trên web; yêu cầu sang `waiting_owner`.
- FR-4.3 Câu trả lời đầu tiên của một owner (Telegram reply hoặc web) được ghi và chạy lại bước; tối đa `maxRounds` vòng, hết thì đi tiếp với ghi chú "còn chưa rõ".

### FR-5 Họp
- FR-5.1 Họp gồm leader và thành viên có vai trò thuộc `roles` của bước (rỗng = cả nhóm), agenda do leader đặt.
- FR-5.2 Mỗi vòng, mỗi người nói một lượt theo thứ tự cố định; mỗi lượt thấy toàn bộ biên bản trước đó, kể cả lời owner.
- FR-5.3 Mặc định 3 vòng; leader được thêm vòng tới `roundsMax`; kết thúc bằng tóm tắt và quyết định của leader.
- FR-5.4 Owner xem trực tiếp (biên bản, người đang nói) trên web và tham gia bất cứ lúc nào: lời owner vào biên bản ngay.
- FR-5.5 Văn phòng: người dự họp đi vào ghế phòng họp; TV bật, hiện agenda, người đang nói, vài dòng cuối; bong bóng nói trên người đang nói; xong họp thì về chỗ.
- FR-5.6 Thành viên đang bận việc khác: lượt của họ chờ; tracker hiện việc chờ đó.
- FR-5.7 Với yêu cầu kỹ thuật, kết quả họp phải có kiến trúc, nhánh, danh sách task.

### FR-6 Plan và duyệt
- FR-6.1 Leader viết plan từ yêu cầu, hội thoại làm rõ, biên bản họp; plan kỹ thuật có kiến trúc, nhánh, task.
- FR-6.2 Plan gửi Telegram cho mọi owner đã liên kết: tóm tắt, link mở plan đầy đủ, nút Duyệt / Từ chối / Góp ý.
- FR-6.3 Quyết định đầu tiên của một owner thắng; các nút còn lại báo "đã có người quyết định". Duyệt được cả trên web.
- FR-6.4 Từ chối hoặc góp ý: leader viết lại plan kèm góp ý.
- FR-6.5 Tới lần từ chối thứ `maxRejections` (mặc định 3): leader dừng, hỏi owner cách làm tiếp (làm lại từ họp, đổi yêu cầu, huỷ); yêu cầu `waiting_owner`.

### FR-7 Chia việc và làm việc
- FR-7.1 Sau duyệt, leader chia plan thành phần việc: tiêu đề, chi tiết, người nhận (theo vai trò hoặc agent), hạn, có cần người thật không.
- FR-7.2 Phần việc chạy song song (mỗi agent vẫn một task một lúc); kết quả gắn vào phần việc.
- FR-7.3 Bước `review` mời vai trò được cấu hình (vd QA) xem kết quả; có lỗi thì leader quyết định làm lại phần nào hay chấp nhận.
- FR-7.4 Bước đi tiếp khi mọi phần việc xong, hoặc bị leader bỏ/giao lại.

### FR-8 Tracker
- FR-8.1 Chỉ đọc trạng thái tổng quát: bước hiện tại, đang họp (vòng x/y), chờ owner gì, số phần xong/tổng, cảnh báo mở, người thật bận tới mấy giờ. Không đọc biên bản, plan, kết quả, nội dung tin nhắn.
- FR-8.2 Phát hiện: phần việc lỗi, bị huỷ ngoài ý leader, quá hạn; agent mất heartbeat; lượt họp chờ > 15 phút; chờ duyệt "Hỏi trước" > 4 giờ; hết hạn mức; người thật cần thiết không sẵn sàng quá hạn bước.
- FR-8.3 Mỗi vấn đề cảnh báo leader đúng một lần cho tới khi được giải quyết; hiện trong timeline văn phòng.
- FR-8.4 Leader chọn: chờ, giao lại (agent cùng vai trò), chia lại, bỏ, hỏi owner. Hệ thống không tự retry hay tự giao lại.
- FR-8.5 Owner hỏi trạng thái bằng lời (Telegram hoặc web), vd "nhóm A đang ở đâu"; tracker trả lời từ dữ liệu FR-8.1.
- FR-8.6 Báo cáo sáng: mỗi ngày một lần ở giờ và múi giờ của workspace, gửi mọi owner đã liên kết: mỗi nhóm, mỗi yêu cầu đang mở: tiến độ, việc chờ owner (kèm link plan để duyệt), cảnh báo mở. Không có yêu cầu nào mở thì gửi một dòng "không có việc đang chạy".

### FR-9 Telegram
- FR-9.1 Owner thêm bot Telegram của workspace (token mã hoá); một bot mỗi workspace.
- FR-9.2 Owner liên kết tài khoản Telegram bằng mã một lần (hết hạn 10 phút); gỡ liên kết được.
- FR-9.3 Chỉ owner đã liên kết của đúng workspace thao tác được; tin từ người khác bị bỏ qua.
- FR-9.4 Tin ra: câu hỏi làm rõ, plan chờ duyệt, câu hỏi khi vượt số lần từ chối, cảnh báo cần owner, câu hỏi người thật vắng, báo cáo cuối, báo cáo sáng.
- FR-9.5 Tin vào: trả lời câu hỏi (reply), nút duyệt/từ chối/góp ý, câu hỏi trạng thái, giao yêu cầu mới (`/new <nhóm> <nội dung>`).
- FR-9.6 Mọi thao tác qua Telegram ghi vào hội thoại yêu cầu và sự kiện văn phòng, kèm owner thực hiện.

### FR-10 Báo cáo cuối
- FR-10.1 Leader viết báo cáo: tóm tắt, từng phần việc (người làm, trạng thái, kết quả ngắn), việc chưa xong và lý do.
- FR-10.2 Gửi Telegram cho mọi owner đã liên kết, lưu vào yêu cầu, yêu cầu chuyển `done`.

### FR-11 Người thật (Microsoft 365)
- FR-11.1 Owner thêm kết nối Microsoft 365 (tenant, client id, client secret; mã hoá) sau khi IT công ty duyệt app.
- FR-11.2 Owner chọn người thật cho một agent (tìm theo email trong danh bạ công ty); một agent tối đa một người, một người tối đa một agent mỗi workspace.
- FR-11.3 Người đó nhận link đồng ý (hết hạn 7 ngày) liệt kê đúng dữ liệu được đọc; đồng ý bằng đăng nhập Microsoft, tài khoản phải khớp người được chọn.
- FR-11.4 Trước khi đồng ý: không đọc gì. Người đó tạm dừng, tiếp tục, rút lại được bất cứ lúc nào; owner không ghi đè được.
- FR-11.5 Chỉ đọc trạng thái sẵn sàng và giờ bắt đầu/kết thúc lịch; không đọc tiêu đề, người dự, tin nhắn, file.
- FR-11.6 Trạng thái chuẩn hoá: sẵn sàng, bận, đang họp, không làm phiền, vắng, ngoại tuyến, nghỉ phép, không rõ; kèm "tới mấy giờ".
- FR-11.7 Hiển thị: huy hiệu màu + nhãn + giờ trên agent (panel, danh sách, thẻ tên); avatar mờ khi ngoại tuyến/nghỉ phép; avatar không di chuyển theo người thật.
- FR-11.8 Trạng thái người thật hiện trong yêu cầu, câu trả lời tracker, báo cáo sáng.
- FR-11.9 Bước `needsPerson`: bận/đang họp/không làm phiền → chờ tới giờ hết bận (không nhắn người đó) hoặc chạy với agent nếu bước cho phép; vắng/ngoại tuyến/nghỉ phép → hỏi owner: chờ, người thay, làm không có họ.
- FR-11.10 Gỡ liên kết, tạm dừng hoặc rút lại: xoá trạng thái ngay, agent về hiển thị bình thường.
- FR-11.11 Chế độ demo: provider giả, đổi trạng thái tay trên web, chỉ ở dev.

## 4. Yêu cầu phi chức năng

- NFR-1 Bền: mọi bước, cuộc họp, chờ đợi lưu trong Postgres; restart/deploy bất kỳ lúc nào không mất hay lặp hành động đã xong (mỗi chuyển bước là cập nhật có điều kiện).
- NFR-2 Nhiều instance: hai backend chạy cùng lúc vẫn đúng: một poller Telegram, một poller Microsoft, một báo cáo sáng mỗi ngày, một cảnh báo mỗi vấn đề.
- NFR-3 Bảo mật: token, secret mã hoá bằng `MASTER_KEY`; log không in token, `chat_id`, email người thật; không thêm đường public trên edge; mọi API mới kiểm quyền owner/member như phase 7.
- NFR-4 Chống lừa prompt: lời owner, lời agent khác, nội dung yêu cầu đưa vào prompt dưới dạng dữ liệu có nhãn; output điều phối phải qua kiểm schema của Spring.
- NFR-5 Riêng tư: chỉ trạng thái hiện tại, không lịch sử; xoá khi gỡ; trang đồng ý ghi rõ không dùng đo năng suất.
- NFR-6 Chi phí: mỗi lượt họp, mỗi bước điều phối tính usage; tổng lượt họp ≤ số người × `roundsMax`; hết hạn mức thì Claude dừng như hiện có, tracker báo.
- NFR-7 Độ trễ: trạng thái người thật ≤ 2 phút; tin Telegram ra ≤ 10 giây sau sự kiện; cảnh báo tracker ≤ 2 phút sau khi phát sinh.
- NFR-8 Tương thích: migration chỉ thêm; sự kiện chỉ thêm loại mới; luồng giao việc trực tiếp cho agent và `delegate` giữ nguyên.
- NFR-9 Chạy thử miễn phí: toàn bộ luồng chạy được trên model demo, Telegram thật hoặc giả lập, Microsoft giả.
- NFR-10 Đa lĩnh vực: không chuỗi nào trong quy trình gắn cứng với phần mềm; tên bước, vai trò, nhãn đều do dữ liệu.

## 5. Tiêu chí nghiệm thu

1. Ví dụ WhatsApp trên model demo: giao qua Telegram → leader hỏi lại → owner trả lời → họp 3 vòng (TV bật, owner chen một câu, câu đó xuất hiện trong lượt sau) → plan có kiến trúc/nhánh/task tới Telegram → từ chối một lần, duyệt lần hai → chia việc → QA review → báo cáo cuối tới Telegram.
2. Lặp lại trên Ollama: chạy hết luồng, chất lượng nội dung chỉ ghi nhận.
3. Giả lập sáng hôm sau (đặt giờ báo cáo sớm): báo cáo đúng tiến độ từng nhóm, link plan mở được và duyệt được.
4. Từ chối 3 lần: leader dừng và hỏi owner.
5. Dừng worker giữa một phần việc; làm một phần việc lỗi; để chờ duyệt "Hỏi trước"; hết hạn mức: leader nhận đúng một cảnh báo mỗi vấn đề, tự quyết, không có retry tự động; yêu cầu luôn kết thúc bằng báo cáo.
6. "Nhóm A đang ở đâu" trả đúng bước, không lộ nội dung.
7. Quy trình "Business request" (vd shop online đổi chính sách đổi trả) chạy hết.
8. Sửa quy trình khi đang có yêu cầu chạy: yêu cầu cũ giữ phiên bản cũ, yêu cầu mới dùng phiên bản mới.
9. Người thật: provider giả và một tài khoản thử Microsoft 365: bận, đang họp (hiện "tới 15:00"), nghỉ phép (leader hỏi owner), rút đồng ý (trạng thái biến mất ngay).
10. Hai instance backend: không gửi trùng báo cáo sáng, không trùng cảnh báo, Telegram không nhận trùng tin.
11. Mọi test cũ và mới xanh.
