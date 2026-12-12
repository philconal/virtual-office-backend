# Spec: Đưa Virtual Office về kiến trúc Java (bước 1–2)

Ngày: 2026-12-12 · Trạng thái: chờ duyệt

## 1. Bối cảnh

PR #1 dựng prototype chạy được: web 3D (`web/`, React Three Fiber) và một tiến trình FastAPI (`agent-runtime/`)
vừa là API, vừa giữ hàng đợi, vừa chạy agent LangGraph. Prototype lệch các quyết định đã chốt:

| Quyết định đã chốt | Prototype |
|---|---|
| Backend Java Spring Boot (modular monolith) | Không có Java |
| Agent là dữ liệu, cấu hình trong app | 3 agent viết cứng trong `agents.py` |
| Mở rộng nhiều người: JWT, workspace, Postgres | Không đăng nhập; hàng đợi, khoá "bận", event bus trong bộ nhớ 1 tiến trình |
| Postgres làm hàng đợi (`FOR UPDATE SKIP LOCKED`, lease) | SQLite, task chết khi restart |
| Docker Compose | Chưa có |

Spec này phủ **bước 1–2** của lộ trình sửa lệch. Các bước sau có spec riêng:
3. Worker Python nhận việc qua API nội bộ (bỏ FastAPI/SQLite), dựng graph từ `config_snapshot`, `init_chat_model`.
4. GitHub MCP (PAT mã hoá trong `connections`) + duyệt "Hỏi trước" (`agent_approvals`).
5. Agent Builder trong web.

## 2. Mục tiêu và phạm vi

**Mục tiêu:** Spring Boot trở thành nguồn sự thật duy nhất cho user, workspace, agent, task và sự kiện; web nói chuyện
với Spring thay vì FastAPI mà gần như không đổi giao diện; worker (bước 3) chỉ cần gọi 3 endpoint nội bộ.

**Trong phạm vi**
- `docker-compose.yml`: `postgres`, `backend`, `web` (worker thêm ở bước 3).
- `backend/` Spring Boot: đăng nhập JWT, seed user/workspace/3 agent, API agents + tasks, hàng đợi execution trên
  Postgres, API nội bộ cho worker (claim, heartbeat, events), dọn lease hết hạn, phát sự kiện qua WebSocket.
- `web/`: màn hình đăng nhập, gắn token vào REST và WebSocket, proxy sang Spring.

**Ngoài phạm vi (YAGNI cho lát cắt này)**
- Sửa `agent-runtime/` (bước 3). Sau lát cắt này task sẽ ở trạng thái `queued` cho tới khi có worker.
- Đăng ký user, mời thành viên, chọn workspace (chỉ dùng workspace đầu tiên của user).
- Huỷ task (`cancel_requested`), idempotency key, Redis, nhiều instance Spring, STOMP.
- Bảng `offices`, `connections`, `agent_approvals` (thêm ở bước có dùng).

## 3. Kiến trúc

```
Browser (web, Vite dev :5173)
   │  /api/*  (Bearer JWT)          /ws?token=JWT
   ▼                                  ▼
Spring Boot backend :8080 ─────── EventHub (phiên WS theo workspace)
   │  JdbcClient + Flyway                ▲
   ▼                                     │ publish
PostgreSQL 17  ◄── claim / heartbeat / events ── Worker Python (bước 3)
                 /internal/*  (X-Internal-Token)
```

Mã nguồn `backend/` chia theo tính năng (package `com.virtualoffice.<feature>`): `auth`, `workspace`, `agent`,
`task`, `execution`, `event`.

## 4. Quyết định kỹ thuật

| Chủ đề | Chọn | Lý do |
|---|---|---|
| Phiên bản | Java 21, **Spring Boot 4.2.0**, PostgreSQL 17 | Spring Boot 3.x hết hỗ trợ OSS từ 06/2026; kế hoạch gốc ghi "3" vì lúc đó 3 còn hỗ trợ |
| Truy cập DB | `JdbcClient` + SQL thuần, Flyway | Hàng đợi cần SQL `SKIP LOCKED` viết tay; ít trừu tượng hơn JPA |
| JWT | `spring-boot-starter-oauth2-resource-server`, HS256, Nimbus encoder/decoder | Có sẵn trong Spring, không thêm thư viện JWT riêng |
| Realtime | WebSocket thuần (`TextWebSocketHandler`), JSON | Web hiện dùng WebSocket thuần; giữ nguyên giao thức. STOMP chỉ cần khi có broker relay nhiều instance |
| Fan-out | Bộ nhớ trong 1 instance | `ponytail:` 1 instance; thêm Postgres `LISTEN/NOTIFY` khi chạy >1 instance |
| Workspace hiện tại | Workspace user tham gia sớm nhất | `ponytail:` chưa có chọn workspace; thêm header/route khi có nhiều workspace |
| Model mặc định khi seed | `ollama:qwen3` | Nguyên tắc miễn phí trước khi chạy thật; đổi được ở Agent Builder (bước 5) |

## 5. Mô hình dữ liệu (Flyway `V1__schema.sql`)

Mọi `id` là `uuid DEFAULT gen_random_uuid()`, mọi mốc thời gian là `timestamptz`.

| Bảng | Cột chính | Ràng buộc |
|---|---|---|
| `users` | `email`, `password_hash` (BCrypt), `display_name`, `created_at` | `email` unique, luôn lưu chữ thường |
| `workspaces` | `name`, `created_at` | |
| `workspace_members` | `workspace_id`, `user_id`, `role`, `joined_at` | PK (`workspace_id`,`user_id`); `role IN ('owner','member')` |
| `agents` | `workspace_id`, `slug`, `name`, `role`, `avatar`, `system_prompt`, `model`, `temperature numeric(3,2)`, `tools jsonb`, `version int`, `created_at`, `updated_at` | unique (`workspace_id`,`slug`); `slug ~ '^[a-z0-9-]{1,40}$'`; `avatar IN ('human','robot')` |
| `tasks` | `workspace_id`, `agent_id`, `created_by` (null nếu agent tạo), `parent_task_id` (null), `input`, `status`, `result`, `error`, `created_at`, `finished_at` | `status IN ('queued','running','completed','failed')` |
| `agent_executions` | `task_id` (unique), `agent_id`, `config_snapshot jsonb`, `status`, `attempts int`, `worker_id`, `claimed_at`, `created_at`, `finished_at` | **unique một phần (`agent_id`) WHERE `status='running'`**: mỗi agent chạy tối đa 1 việc |
| `execution_events` | `id bigserial`, `execution_id`, `type`, `payload jsonb`, `created_at` | |

`tools` có dạng `[{"name": "read_file", "approval": "auto"}]` (`approval` ∈ `auto`, `ask`).
`config_snapshot` = `{name, systemPrompt, model, temperature, tools, version}` của agent lúc tạo task.

## 6. API công khai (JWT)

Lỗi trả về `{"error": "<thông điệp>"}`. JSON dùng camelCase. `id` của agent trong URL và payload là `slug`.

| Method + path | Vào | Ra |
|---|---|---|
| `POST /api/auth/login` | `{email, password}` | 200 `{token, expiresAt}`; 401 `{"error":"Sai email hoặc mật khẩu"}` (cùng thông điệp cho mọi trường hợp sai) |
| `GET /api/me` | | 200 `{email, displayName, workspace: {id, name}}` |
| `GET /api/agents` | | 200 `[{id, name, role, avatar, status}]`, `status` ∈ `idle`, `working` (working = có execution `running`) |
| `POST /api/agents/{id}/tasks` | `{text}`: cắt khoảng trắng, 1–20000 ký tự | 202 `{taskId}`; 400 sai `text`; 404 không có agent trong workspace |
| `GET /api/tasks?agent={id}&limit=` | `limit` mặc định 50, tối đa 200 | 200 `[{id, agentId, input, status, result, error, createdAt, finishedAt}]`, mới nhất trước |
| `WS /ws?token=<JWT>` | | Token sai/thiếu: từ chối handshake (401). Đúng: gửi `SNAPSHOT` rồi các sự kiện của workspace |

Token sống 12 giờ, claim `sub` = user id. Mọi endpoint `/api/**` trừ `login` cần `Authorization: Bearer`.
Agent hoặc task thuộc workspace khác coi như không tồn tại (404).

Khác prototype: `POST .../tasks` **không còn trả 409** khi agent bận. Task được xếp hàng và chạy lần lượt.

## 7. API nội bộ cho worker

Mọi request cần header `X-Internal-Token` (so sánh constant-time với env `INTERNAL_TOKEN`), sai thì 401.
Vite chỉ proxy `/api` và `/ws`, nên trình duyệt không gọi được `/internal`.

| Method + path | Vào | Ra |
|---|---|---|
| `POST /internal/executions/claim` | `{workerId}` | 200 `{executionId, taskId, workspaceId, agentId, input, config}`; 204 không có việc |
| `POST /internal/executions/{id}/heartbeat` | `{workerId}` | 204; 404 không có; 409 không `running` hoặc worker khác giữ |
| `POST /internal/executions/{id}/events` | `{workerId, type, payload}` | 202 `{eventId}`; 400 `type` không được phép; 404; 409 như heartbeat |

`type` worker được gửi: `AGENT_MESSAGE {text}`, `AGENT_TOOL_STARTED {tool, args}`,
`AGENT_TOOL_COMPLETED {tool, preview, error}`, `TASK_COMPLETED {result}`, `TASK_FAILED {error}`.

## 8. Ngữ nghĩa hàng đợi

- **Claim**: lấy execution `queued` cũ nhất mà agent của nó không có execution `running`. Trong một giao dịch:
  `FOR UPDATE SKIP LOCKED`, chuyển `running`, `attempts + 1`, ghi `worker_id`, `claimed_at = now()`. Task chuyển
  `running`. Nếu chỉ mục unique một phần bị vi phạm (2 worker tranh nhau cùng agent) thì trả 204.
- **Lease** 120 giây. `heartbeat` và mỗi sự kiện của worker làm mới `claimed_at`.
- **Dọn lease** chạy mỗi 30 giây: execution `running` có `claimed_at` quá 120 giây sẽ
  - quay lại `queued` nếu `attempts < 3`, kèm `AGENT_STATUS_CHANGED {status:"idle"}`;
  - thành `failed` nếu `attempts >= 3`, task `failed` với `error = "worker lease expired"`, phát `TASK_FAILED` và
    `AGENT_STATUS_CHANGED idle`.
- **Kết thúc**: `TASK_COMPLETED` ghi `result` vào task; `TASK_FAILED` ghi `error`. Execution và task chuyển trạng
  thái cuối, `finished_at = now()`, rồi phát `AGENT_STATUS_CHANGED idle`. Sau đó mọi heartbeat hay sự kiện cho execution này trả 409.

## 9. Giao thức sự kiện (giữ nguyên như prototype)

Phong bì: `{eventId, type, agentId, taskId, ts, payload}`. `agentId` là slug, `ts` theo ISO-8601 UTC, `eventId` là
chuỗi của `execution_events.id`. Riêng `SNAPSHOT` là `"snapshot"`.

| Sự kiện | Ai phát | Khi nào |
|---|---|---|
| `SNAPSHOT {agents: {slug: status}}` | Spring | Ngay khi WS kết nối. Trạng thái tính từ DB, không từ bộ nhớ |
| `AGENT_STATUS_CHANGED {status}` | Spring | `working` khi claim; `idle` khi kết thúc hoặc dọn lease |
| `TASK_STARTED {input}` | Spring | Khi claim, ngay sau `AGENT_STATUS_CHANGED working` |
| `AGENT_MESSAGE`, `AGENT_TOOL_STARTED`, `AGENT_TOOL_COMPLETED`, `TASK_COMPLETED`, `TASK_FAILED` | Worker → Spring | Theo §7 |

Mọi sự kiện trừ `SNAPSHOT` đều được lưu vào `execution_events` trước khi phát, và chỉ gửi tới các phiên WS cùng workspace.

## 10. Cấu hình

Biến môi trường, đặt trong `.env` ở gốc repo (không commit) và có mẫu trong `.env.example`:

| Biến | Ý nghĩa | Kiểm tra lúc khởi động |
|---|---|---|
| `POSTGRES_PASSWORD` | Mật khẩu DB | |
| `JWT_SECRET` | Khoá HS256 | ≥ 32 byte, không đủ thì dừng khởi động |
| `INTERNAL_TOKEN` | Token của worker | ≥ 32 ký tự, không đủ thì dừng khởi động |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | User seed khi bảng `users` rỗng | Mật khẩu ≥ 8 ký tự; thiếu biến thì bỏ qua seed và log cảnh báo |
| `WEB_PORT` | Cổng host của web, mặc định 5173 | |

Seed (chỉ chạy khi `users` rỗng): tạo user admin, workspace "Văn phòng của tôi" (vai trò `owner`), và 3 agent
`assistant` (robot), `coding`, `research` (human) với prompt lấy từ `agent-runtime/src/agent_runtime/agents.py`,
model `ollama:qwen3`, `temperature 0.2`, tools lần lượt `delegate`, `list_dir`+`grep`+`read_file`, `web_search`,
tất cả `approval: "auto"`.

## 11. Docker Compose

- `postgres`: `postgres:17-alpine`, volume `pgdata`, healthcheck `pg_isready`.
- `backend`: build `backend/Dockerfile` hai tầng (Maven + Temurin 21 → JRE 21), cổng 8080, chờ postgres healthy,
  healthcheck `/actuator/health` (actuator chỉ mở `health`).
- `web`: `node:24-alpine`, mount repo vào `/app` và đặt `working_dir /app/web` (vì `publicDir` là
  `../blender/out/kit`), `node_modules` dùng volume riêng của container, chạy `npm ci && npm run dev -- --host 0.0.0.0`,
  với `API_URL=http://backend:8080`.

## 12. Thay đổi ở web

- `vite.config.ts`: proxy `/api` và `/ws` tới `process.env.API_URL ?? "http://localhost:8080"`.
- `api.ts`: token lưu ở `localStorage["vo.token"]`. REST gắn `Authorization`; gặp 401 thì xoá token và quay về màn
  đăng nhập. WS dùng `/ws?token=`. Khi WS đóng, gọi `/api/me`: 401 thì đăng xuất, còn lại thì kết nối lại sau 2 giây.
- `App.tsx`: chưa có token thì hiện form đăng nhập (email, mật khẩu, dòng báo lỗi). Không thêm thư viện npm mới.

## 13. Tiêu chí nghiệm thu

1. `docker compose up` trên máy sạch (có `.env`) dựng được cả 3 service, `backend` healthy.
2. Đăng nhập bằng `ADMIN_EMAIL`/`ADMIN_PASSWORD` trên web; thấy văn phòng 3D và 3 agent ở trạng thái "rảnh".
3. Giao việc cho một agent: API trả 202, task lưu `queued` kèm `config_snapshot` đúng agent.
4. Giả lập worker bằng `curl` (claim → events → `TASK_COMPLETED`): web hiện agent "đang làm", log tin nhắn, rồi
   quay về "rảnh"; task trong DB `completed` có `result`.
5. Test backend (`mvn verify`, Testcontainers) và web (`npm test`) xanh.
