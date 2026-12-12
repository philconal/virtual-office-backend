# Spec phase 3: Worker Python nhận việc từ Spring

Ngày: 2026-12-12 · Phụ thuộc: phase 1–2 · Trạng thái: chờ duyệt

## Mục tiêu

`agent-runtime/` không còn là API server mà trở thành **worker**: nhận việc qua `/internal/executions/claim`, dựng agent
từ `config_snapshot`, chạy LangGraph và đẩy sự kiện về Spring. Chạy được với Ollama (miễn phí), model `demo` (không cần
gì) và Claude. Assistant giao việc chéo cho agent khác qua Spring.

## Phạm vi

**Trong:**
- Vòng lặp worker: chạy song song nhiều việc, gửi heartbeat, tắt êm khi nhận tín hiệu dừng.
- Registry tool và nhà cung cấp model.
- Giao việc chéo (`delegate`) qua API nội bộ mới.
- Checkpoint LangGraph trong Postgres.
- Thêm service `worker` vào Compose.
- Xoá FastAPI, SQLite và EventBus trong bộ nhớ.

**Ngoài:**
- GitHub/MCP và duyệt "Hỏi trước" (phase 4).
- Huỷ task (phase 6).
- Key Claude riêng theo workspace (phase 8): ở phase này worker đọc `ANTHROPIC_API_KEY` từ env.

## Thiết kế

**Vòng lặp** (`python -m agent_runtime.worker`)
- Có `WORKER_CONCURRENCY` khe chạy, mặc định 4. `workerId` = `<hostname>-<pid>`.
- Còn khe trống thì gọi claim. Nhận 204 thì chờ 1 giây; Spring lỗi thì lùi dần 1 → 2 → 4 → 8 → 15 giây rồi giữ 15 giây.
- Mỗi việc đang chạy gửi heartbeat 30 giây một lần. Heartbeat trả 409 nghĩa là đã mất quyền, phải dừng việc đó và không gửi thêm sự kiện.
- Khi nhận SIGTERM: ngừng claim, chờ các việc đang chạy tối đa 30 giây rồi thoát. Việc nào chưa xong sẽ được Spring dọn lease và xếp lại.

**Hợp đồng với API nội bộ** (rút ra từ review cuối phase 1–2)
- `workerId` phải duy nhất cho mỗi tiến trình, ví dụ `<hostname>-<pid>-<số ngẫu nhiên>`. Spring chỉ kiểm quyền theo cặp (execution, workerId), nên một worker khởi động lại mà dùng lại id cũ có thể ghi nhầm vào lần claim mới.
- `result`, `error`, `preview` và `text` gửi lên phải là chuỗi và không chứa ký tự `\u0000`, vì Postgres `text`/`jsonb` không lưu được. Worker phải bỏ ký tự này trước khi gửi.
- Gửi sự kiện kết thúc mà nhận 409 thì coi là việc đã xong, không thử lại. API chưa có idempotency, nên một sự kiện thường gửi lại sẽ bị lưu hai lần.
- Claim trả 204 có thể là do thua khi tranh nhau với worker khác, dù hàng đợi vẫn còn việc. Poll lại theo nhịp bình thường.

**Dựng agent từ `config`** (`{name, systemPrompt, model, temperature, tools, version}`)
- `model`:
  - `demo` dùng `DemoGraph` chạy theo kịch bản (giữ từ prototype).
  - `ollama:<tên>` dùng `init_chat_model("<tên>", model_provider="ollama", base_url=OLLAMA_BASE_URL)`.
  - `anthropic:<tên>` dùng `init_chat_model("<tên>", model_provider="anthropic")`.
  - Giá trị khác thì gửi `TASK_FAILED {error:"unsupported model <model>"}`.
- `tools`: chỉ lấy các tool có tên trong registry: `list_dir`, `grep`, `read_file` (trong `WORKSPACE_ROOT`, chỉ đọc), `web_search` (chỉ dùng được với model `anthropic:*`), `delegate`. Tool lạ hoặc không hợp model thì gửi `TASK_FAILED` với lỗi rõ ràng.
- `create_react_agent(model, tools, prompt=systemPrompt, checkpointer)`. `thread_id` = `taskId` (mỗi task một hội thoại mới). Bộ nhớ dài hạn giữa các task để sau.
- Checkpointer `AsyncPostgresSaver` trong schema `langgraph` (`DATABASE_URL` với `options=-csearch_path=langgraph`). Cần nó để phase 4 tạm dừng và tiếp tục được.
- Luồng chuyển thành sự kiện giữ nguyên như `runner.py` của prototype: `AGENT_MESSAGE`, `AGENT_TOOL_STARTED`, `AGENT_TOOL_COMPLETED` (preview 300 ký tự), `TASK_COMPLETED {result}`, `TASK_FAILED {error}`.
  Riêng `stop_reason == "refusal"` thì gửi `TASK_FAILED {error:"model refused"}`.

**Giao việc chéo**
- API nội bộ mới ở Spring:
  - `POST /internal/tasks {workerId, parentExecutionId, agentId, text}` trả 201 `{taskId}`. Task con thuộc cùng workspace, có `parent_task_id`, `created_by = null`.
  - 400 nếu giao cho chính mình hoặc vượt **độ sâu 2**. 404 nếu không có agent. 409 nếu execution cha không `running` hoặc thuộc worker khác.
  - `GET /internal/tasks/{id}` trả `{status, result, error}`.
- Tool `delegate(agent_id, task)`: tạo task con rồi kiểm tra trạng thái mỗi giây cho tới khi xong. Chờ quá 15 phút thì trả `"Error: <agent> did not finish in 15 minutes"`. Task con thất bại thì trả chuỗi lỗi để LLM tự xử lý.
- Danh sách agent mà `delegate` được phép giao: Spring đưa vào `config.delegates` (slug các agent khác trong workspace) khi tạo `config_snapshot`.

**Compose:** thêm service `worker` (build `agent-runtime/Dockerfile`, image `ghcr.io/astral-sh/uv:python3.12-bookworm-slim`)
với các biến:
- `BACKEND_URL=http://backend:8080`, `INTERNAL_TOKEN`.
- `DATABASE_URL` (cùng Postgres).
- `OLLAMA_BASE_URL=http://host.docker.internal:11434`.
- `ANTHROPIC_API_KEY` (không bắt buộc).
- `WORKSPACE_ROOT=/workspace`, mount chỉ đọc thư mục repo.

## Tiêu chí nghiệm thu

1. `docker compose up` có Ollama chạy trên máy (`ollama pull qwen3`): giao "Liệt kê thư mục gốc" cho Coding Agent thì nhận câu trả lời thật kèm sự kiện tool trên web.
2. Đổi model của cả 3 agent thành `demo` (bằng SQL): chạy được mà không cần Ollama hay API key.
3. Assistant giao việc cho Coding: web thấy cả hai agent cùng "đang làm", task con có `parent_task_id`.
4. `docker compose kill worker` giữa chừng rồi `up` lại: task được xếp lại trong ≤ 150 giây và hoàn thành (`attempts = 2`).
5. `uv run pytest` xanh; không còn FastAPI hay SQLite trong `agent-runtime/`.
