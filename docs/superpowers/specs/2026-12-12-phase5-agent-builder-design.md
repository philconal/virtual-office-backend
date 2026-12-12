# Spec phase 5: Agent Builder

Ngày: 2026-12-12 · Phụ thuộc: phase 4 · Trạng thái: chờ duyệt

## Mục tiêu

Tạo, sửa, xoá agent ngay trong app, theo màn hình "Agent Builder" trong bản thiết kế (artifact "Virtual Office – UI
design"). Thay đổi hiện ngay trong văn phòng 3D. Task đang chạy giữ cấu hình cũ, task mới dùng cấu hình mới.

## Phạm vi

**Trong:**
- API CRUD agent có khoá lạc quan theo version.
- Catalog tool và gợi ý model.
- Gán bàn làm việc cho agent.
- Giới hạn số bước.
- Sự kiện `AGENT_CREATED`/`UPDATED`/`DELETED`.
- Màn hình Builder; văn phòng xếp chỗ theo `deskSeat` thay vì thứ tự.

**Ngoài:**
- Biến thể ngoại hình 3D: màu áo, robot (phase 6). Builder đã lưu `avatar` và `avatarColor`, phase 6 mới hiển thị.
- Phân quyền: chỉ owner được sửa (phase 7).
- Hạn mức token theo tiền (phase 8).

## Thiết kế

**Dữ liệu** (Flyway `V3__agent_builder.sql`)
- `agents` thêm các cột:
  - `avatar_color text` (hex `#rrggbb`, mặc định `#8fa8c8`);
  - `desk_seat text` (dạng `workspace-<n>`, unique trong workspace, cho phép null);
  - `max_steps int` (mặc định 12, khoảng 1–50);
  - `archived_at timestamptz`.
- Seed gán `desk_seat` lần lượt `workspace-1..3`.
- `config_snapshot` có thêm `maxSteps`. Worker đặt `recursion_limit = 2 * maxSteps + 1`.

**API** (đều trả agent đầy đủ `AgentDetail`, có `version`)

| Method + path | Ghi chú |
|---|---|
| `GET /api/agents/{id}` | Trả đầy đủ prompt, model, tools, giới hạn |
| `POST /api/agents` | `slug` sinh từ tên (bỏ dấu, chữ thường, `-`, thêm `-2` nếu trùng). 201 |
| `PUT /api/agents/{id}` | Header `If-Match: <version>`; lệch version thì trả 409 `{"error":"Agent đã được sửa ở nơi khác, tải lại"}`. `version + 1` |
| `DELETE /api/agents/{id}` | Lưu trữ (`archived_at`). Trả 409 nếu agent đang `working`/`waiting`. Task cũ vẫn giữ lịch sử |
| `GET /api/tools` | Catalog: built-in (tên, mô tả, `readOnly`, `requires: "anthropic"` cho `web_search`) và tool của từng connection, nhóm theo connection |
| `GET /api/models` | Gợi ý: `demo`, `ollama:qwen3`, `ollama:llama3.2`, `anthropic:claude-sonnet-5-5`, `anthropic:claude-opus-5-5`. Được nhập model khác miễn đúng mẫu |

Quy tắc kiểm tra (400 kèm tên trường):
- `name` 1–60 ký tự; `role` ≤ 120; `systemPrompt` 1–20000.
- `model` khớp `^(demo|ollama:[\w.:-]+|anthropic:[\w.-]+)$`.
- `temperature` 0–1; `maxSteps` 1–50; `avatar` ∈ {`human`,`robot`}; `avatarColor` là hex.
- `deskSeat` khớp `^workspace-\d{1,3}$` và chưa có agent khác dùng.
- `tools` theo quy tắc phase 4. `web_search` với model không phải anthropic trả 400.
- `delegate` cần ít nhất một agent khác.

Agent đã lưu trữ không xuất hiện trong `GET /api/agents`, không nhận task mới (404) và không nằm trong `delegates`.

**Sự kiện mới:** `AGENT_CREATED {agent}`, `AGENT_UPDATED {agent}` (dạng `AgentView` công khai, có thêm `deskSeat`, `avatarColor`) và
`AGENT_DELETED {}`. Cả ba có `taskId = null` và được lưu vào bảng mới `workspace_events(id bigserial, workspace_id, type, agent_slug, payload, created_at)`,
vì chúng không gắn với execution nào. `eventId` có tiền tố `w`, ví dụ `"w42"`, để không trùng với id của sự kiện execution.

**Web:**
- `officeState` xử lý 3 sự kiện mới. `seatFor(agent, status, seats)`: khi làm việc ngồi ở `agent.deskSeat`; khi rảnh ngồi ghế lounge
  hoặc phòng họp còn trống theo thứ tự id. Agent không có bàn thì đứng ở khu reception.
- Màn hình Builder (mở từ nút "+ Agent mới" và nút "Sửa" trong panel). Các mục theo bản thiết kế:
  - Thông tin: tên, vai trò, Human/Robot, màu.
  - Vị trí bàn: danh sách ghế `workspace-*` trong `layout.json` kèm trạng thái trống hoặc của ai.
  - Model: chọn từ gợi ý hoặc nhập, kèm thanh temperature.
  - System prompt: ô nhập có bộ đếm ký tự.
  - Tools: catalog nhóm theo nguồn, có công tắc bật/tắt và lựa chọn Tự động/Hỏi trước; tool ghi mặc định Hỏi trước.
  - Giới hạn: số bước.
  - Tóm tắt.
  - Lưu, Xoá có xác nhận bằng hộp thoại trong trang, không dùng `confirm()`.
- Không thêm thư viện router; dùng state `view: "office" | "builder"`.

## Tiêu chí nghiệm thu

1. Tạo "Docs Agent" (`ollama:qwen3`, tool `read_file`, bàn `workspace-4`): avatar xuất hiện tại bàn mà không cần tải lại trang, và nhận việc được.
2. Sửa prompt của Coding Agent trong lúc nó đang chạy: task đang chạy có `config_snapshot.version` cũ, task kế tiếp có version mới.
3. Hai tab cùng sửa một agent: tab lưu sau nhận thông báo 409 và không ghi đè.
4. Xoá agent đang rảnh thì nó biến mất khỏi văn phòng; xoá agent đang làm thì bị chặn kèm thông báo.
5. Test backend, worker và web xanh.
