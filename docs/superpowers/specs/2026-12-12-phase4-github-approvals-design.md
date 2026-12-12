# Spec phase 4: Kết nối GitHub (MCP) và duyệt "Hỏi trước"

Ngày: 2026-12-12 · Phụ thuộc: phase 3 · Trạng thái: chờ duyệt

## Mục tiêu

Workspace lưu được GitHub Personal Access Token đã mã hoá. Agent dùng tool của GitHub MCP server
(`https://api.githubcopilot.com/mcp/`). Tool chỉ đọc chạy tự động; tool có tác dụng phụ dừng lại chờ người duyệt
trên web, rồi tiếp tục đúng chỗ đã dừng.

## Phạm vi

**Trong:**
- Bảng `connections` (mã hoá AES-256-GCM) và catalog tool của connection.
- `PUT /api/agents/{id}/tools`.
- Worker dùng tool MCP từ connection.
- Bảng `agent_approvals`, trạng thái `waiting_approval`, tạm dừng và tiếp tục bằng `interrupt` của LangGraph.
- Ở web: thẻ duyệt, trạng thái agent `waiting`, form kết nối GitHub.

**Ngoài:**
- Giao diện chọn tool đầy đủ (phase 5).
- Phân quyền ai được duyệt (phase 7; ở phase này mọi thành viên workspace đều duyệt được).
- OAuth GitHub App (dùng PAT là đủ cho MVP).

## Thiết kế

**Connections** (Flyway `V2__connections_approvals.sql`)

`connections(id, workspace_id, kind CHECK IN ('github'), name, credentials bytea, meta jsonb, tool_catalog jsonb, created_by, created_at)`
- `credentials` = IV 12 byte nối với ciphertext AES-256-GCM. Khoá lấy từ env `MASTER_KEY` (base64 của đúng 32 byte); sai thì dừng khởi động.
- `POST /api/connections {kind:"github", name, token}`:
  1. Gọi `GET https://api.github.com/user` bằng token. Bị 401 thì trả 400 `{"error":"Token GitHub không hợp lệ"}`.
  2. Lưu `meta = {login}`.
  3. Lấy catalog tool qua MCP `tools/list` (MCP Java SDK `io.modelcontextprotocol.sdk:mcp` 2.2.x, streamable HTTP, header `Authorization: Bearer <token>`).
  4. Lưu `tool_catalog = [{name, description, readOnly}]`, trong đó `readOnly` lấy từ annotation `readOnlyHint` (thiếu thì coi là `false`).
- `GET /api/connections`: trả `[{id, kind, name, meta, toolCount, createdAt}]`, không bao giờ trả token.
- `DELETE /api/connections/{id}`: trả 409 nếu agent nào còn dùng.
- `POST /api/connections/{id}/refresh`: lấy lại catalog.

**Gán tool:** `PUT /api/agents/{id}/tools [{name, approval, connection?}]`
- Tool built-in: `list_dir`, `grep`, `read_file`, `web_search`, `delegate`.
- Tool GitHub tên là `github.<tên MCP>` và phải kèm `connection` thuộc workspace và có trong catalog. Sai thì trả 400 kèm tên tool.
- Thiếu `approval` thì: tool `readOnly` là `auto`, còn lại là `ask`.
- `version + 1`.

**Claim:** response thêm
- `connections: {<id>: {kind, token}}`: chỉ những connection mà `config.tools` của execution tham chiếu, giải mã ngay lúc claim;
- `resume: {approvalId, decision, reason} | null`.

**Duyệt** (`agent_approvals(id, execution_id, tool, args jsonb, status CHECK IN ('pending','approved','rejected'), reason, decided_by, created_at, decided_at)`)
- Worker gặp tool `ask`: wrapper gọi `interrupt({tool, args})`. Khi luồng dừng ở interrupt, worker gọi
  `POST /internal/executions/{id}/approvals {workerId, tool, args}` → Spring:
  - tạo approval `pending`;
  - chuyển execution sang `waiting_approval`, xoá `worker_id`;
  - phát `APPROVAL_REQUESTED {approvalId, tool, args}` và `AGENT_STATUS_CHANGED {status:"waiting"}`.

  Worker thả khe chạy.
- Chỉ mục unique một phần đổi thành `WHERE status IN ('running','waiting_approval')`: agent đang chờ duyệt vẫn được tính là bận.
  Dọn lease bỏ qua `waiting_approval`.
- `POST /api/approvals/{id} {decision: "approve"|"reject", reason?}`:
  - Trả 409 nếu không còn `pending`.
  - Ghi quyết định, chuyển execution về `queued`, phát `APPROVAL_DECIDED {approvalId, decision}`.
  - Lần claim kế tiếp của execution đó có `resume`.
- Worker nhận `resume` thì chạy `graph.astream(Command(resume={approved, reason}))` với cùng `thread_id`. Được duyệt thì wrapper gọi tool MCP thật; bị từ chối thì trả `"User rejected this action: <reason>"`.
- `GET /api/approvals?status=pending` để web dựng lại thẻ duyệt sau khi tải lại trang.
- `SNAPSHOT` và `GET /api/agents`: `status` có thêm giá trị `waiting`.

**Web:**
- `Status = "idle" | "working" | "waiting"`.
- Thẻ duyệt trong panel agent (theo thiết kế): tên tool, args dạng JSON thu gọn, nút "Phê duyệt" / "Từ chối" kèm lý do.
- Mục "Kết nối" ở thanh bên: thêm PAT GitHub, xem danh sách kết nối.

## Tiêu chí nghiệm thu

1. Thêm PAT ở web thấy `login` và số tool. Gọi `GET /api/connections` không lộ token; xem cột `credentials` trong DB không đọc được.
2. Gán tool `github.get_file_contents` (auto) và `github.create_pull_request_review` (ask) cho Coding Agent qua
   `PUT /api/agents/coding/tools`. Giao "Review PR #1 của repo test và để lại nhận xét":
   tool đọc chạy ngay, tới bước review thì hiện thẻ duyệt và avatar ở trạng thái chờ.
3. Phê duyệt thì review xuất hiện trên GitHub. Làm lại và bấm từ chối thì agent báo đã bị từ chối và không ghi gì lên GitHub.
4. Khởi động lại worker trong lúc đang chờ duyệt rồi mới phê duyệt: vẫn tiếp tục đúng chỗ, nhờ checkpoint Postgres.
5. Test backend, worker và web xanh.
