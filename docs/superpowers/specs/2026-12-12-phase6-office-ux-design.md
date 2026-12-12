# Spec phase 6: Hoàn thiện văn phòng 3D

Ngày: 2026-12-12 · Phụ thuộc: phase 3 (mục 1–3), phase 5 (mục 4–5) · Trạng thái: chờ duyệt

## Mục tiêu

Văn phòng đạt đúng bản thiết kế, lịch sử không mất khi tải lại trang, và huỷ được việc:
- panel agent có 3 tab, dòng thời gian, minimap, thẻ tên, nhãn khu vực;
- Conal Assistant mang avatar robot, agent mang màu áo riêng;
- avatar đi bộ thật và tránh vật cản.

## Phạm vi và thiết kế

**1. Lịch sử và panel agent**
- `GET /api/tasks/{id}/events` trả toàn bộ sự kiện của task theo thứ tự, gồm cả task con nếu có `?children=true`.
- Panel agent có 3 tab:
  - **Công việc**: task hiện tại, log trực tiếp, thẻ duyệt.
  - **Chat**: hội thoại các task gần nhất, mỗi task gồm câu giao việc và kết quả, cuộn xuống để tải thêm qua `GET /api/tasks?agent=&before=<createdAt>`.
  - **Lịch sử**: bảng task (trạng thái, thời gian, thời lượng); bấm một dòng để xem lại log từ `/events`.
- Tải lại trang: log của task đang chạy được dựng lại từ `/events`, không còn trống như hiện tại.

**2. Huỷ task**
- Thêm trạng thái `cancelled` (CHECK của `tasks` và `agent_executions`) và cột `agent_executions.cancel_requested`. Sự kiện mới `TASK_CANCELLED {}`.
- `POST /api/tasks/{id}/cancel`, với cách xử lý theo trạng thái:
  - `queued`: huỷ ngay.
  - `waiting_approval`: huỷ ngay, approval chuyển `rejected` với lý do "task cancelled".
  - `running`: đặt `cancel_requested`. Heartbeat trả 200 `{cancel: true}` thay vì 204. Worker huỷ coroutine đang chạy và gửi `TASK_CANCELLED`. Nếu worker không phản hồi trong 60 giây thì bộ dọn lease ép huỷ.
  - Đã xong: trả 409.
- Huỷ task cha thì huỷ dây chuyền các task con chưa xong.
- Web: nút "Huỷ" ở tab Công việc, có hộp xác nhận trong trang.

**3. Dòng thời gian, minimap, thẻ tên, nhãn khu vực**
- `GET /api/events?limit=50&before=` trả dòng sự kiện của workspace, gộp `execution_events` và `workspace_events` theo thời gian.
- Web, theo bản thiết kế:
  - **Dòng thời gian**: dải dưới cùng, mỗi mục gồm icon, tên agent, nội dung ngắn và thời gian; bấm vào thì chọn agent đó.
  - **Minimap**: góc phải, vẽ SVG từ `layout.walls` và `zones`, chấm vị trí người dùng và các agent, bấm để đi tới đó.
  - **Thẻ tên** trên đầu avatar có chấm trạng thái; **nhãn khu vực** lấy từ `zones`.

**4. Ngoại hình agent**
- `CH_Robot`, dựng bằng Blender script trong `build_office.py`, dùng chung bộ xương `Agent_Armature`:
  - Mỗi khối (đầu, thân, tay, chân) gán 100% trọng số cho đúng một xương, nên dùng lại được mọi chuyển động của `CH_Agent`.
  - Vật liệu trắng mờ, khớp xám, mặt là màn hình phát sáng.
  - Xuất GLB cùng các clip, kèm thumbnail và `info.json`.
- Agent `avatar = robot` dùng `CH_Robot`. Agent `human` dùng `CH_Agent`, và ở three.js đổi màu vật liệu `MI_ShirtOxford` theo `avatarColor` (clone vật liệu cho từng agent), không cần GLB mới.

**5. Đi bộ và tìm đường**
- Điều kiện trước: bạn tải bản Standard của **Quaternius Universal Animation Library** (CC0) và giải nén vào `blender/assets/characters/ual/`.
  `build_office.py` nhập clip `Walk` và `Run` vào `Agent_Armature` (cùng tên xương), chỉ giữ chuyển động tại chỗ. Thiếu thư viện thì bỏ qua và dùng kiểu trượt như hiện tại.
- Tìm đường:
  - Lưới 0.25 m dựng từ `layout.walls` cộng khung bao (`info.json.size_m`, đã xoay theo `rotationY`) của mọi đồ vật chạm sàn, nới thêm bán kính 0.25 m.
  - Tìm đường bằng A* có 8 hướng, rồi rút gọn điểm bằng kiểm tra nhìn thẳng.
  - Ô ghế của chính agent được phép đi vào.
  - Áp dụng cho agent; người chơi vẫn dùng va chạm hiện có.
- Agent đi với tốc độ 1.2 m/s và chạy clip `Walk`; tới nơi thì chuyển `Sit_*` hoặc `Idle`.

## Tiêu chí nghiệm thu

1. Tải lại trang giữa lúc task đang chạy: log và thẻ duyệt hiện đầy đủ.
2. Huỷ được task ở cả 4 trạng thái như mục 2. Huỷ Assistant khi nó đang giao việc cho Coding thì cả hai dừng.
3. Dòng thời gian và minimap khớp với sự kiện và vị trí thật; bấm minimap thì người chơi đi tới đó.
4. Conal Assistant là robot, cả ba clip đều chạy được; hai agent human có màu áo khác nhau.
5. Agent đi bộ từ lounge tới bàn mà không xuyên tường, bàn hay cây (kiểm bằng test đường đi và quan sát bằng mắt).
6. Test xanh; ở 1440p trên máy M-series vẫn đạt ≥ 50 fps khi cả 3 agent đang đi.
