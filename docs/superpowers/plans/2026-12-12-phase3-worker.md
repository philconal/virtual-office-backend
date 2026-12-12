# Phase 3: Worker Python Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `agent-runtime/` thành worker nhận việc từ Spring, dựng agent LangGraph từ `config_snapshot`, chạy với Ollama, `demo` hoặc Claude, giao việc chéo qua Spring.

**Architecture:** Một tiến trình asyncio: `BackendClient` (httpx) gọi `/internal/*`, `Worker` quản lý khe chạy, heartbeat và tắt êm, `build_agent(config)` tạo graph (model qua `init_chat_model`, tool từ registry), `run_execution` chuyển luồng LangGraph thành sự kiện. Checkpoint trong Postgres schema `langgraph`.

**Tech Stack:** Python 3.12, uv, langgraph ≥ 1.3, langchain (init_chat_model), langchain-anthropic, langchain-ollama, langgraph-checkpoint-postgres, httpx, pytest + pytest-asyncio; Spring Boot 4.2 (phần API nội bộ).

**Spec:** `docs/superpowers/specs/2026-12-12-phase3-worker-design.md`

## Global Constraints

- Worker không truy cập bảng nghiệp vụ. Chỉ gọi `/internal/*` với header `X-Internal-Token`; Postgres chỉ dùng cho schema `langgraph`.
- Tên và payload sự kiện giữ nguyên như phase 1–2.
- Heartbeat 30 s; poll trống 1 s; lùi 1 → 2 → 4 → 8 → 15 s; tắt êm tối đa 30 s; delegate chờ tối đa 15 phút, độ sâu tối đa 2; preview tool 300 ký tự.
- Model hợp lệ: `demo`, `ollama:<tên>`, `anthropic:<tên>`. Tool hợp lệ: `list_dir`, `grep`, `read_file`, `web_search` (chỉ với `anthropic:*`), `delegate`.
- Test không cần Ollama, Claude hay Docker, trừ bước nghiệm thu: backend giả bằng `httpx.MockTransport`, model giả bằng `GenericFakeChatModel` hoặc `DemoGraph`.
- Nhánh `feat/phase3-worker`, mỗi task một commit có dòng `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. Spring khởi động lại trong lúc worker đang chạy việc: heartbeat/sự kiện lỗi mạng phải được thử lại (3 lần, cách 2 s), không làm task thất bại ngay (test ở Task 2).
2. Worker mất lease (heartbeat 409) mà LLM vẫn đang trả lời: không được gửi thêm sự kiện nào cho execution đó (test ở Task 2).
3. Assistant giao việc cho agent đang bận: task con xếp hàng và delegate vẫn chờ được tới khi xong, không lỗi 409 như prototype (test ở Task 4).
4. Model `ollama:*` khi Ollama không chạy: task thất bại với thông điệp nêu rõ `OLLAMA_BASE_URL`, worker vẫn sống (test ở Task 3).
5. Đường dẫn thoát khỏi `WORKSPACE_ROOT` (`../`, symlink): vẫn bị chặn như prototype (giữ test `tests/test_tools.py`).

---

## File Structure

```
backend/src/main/java/com/virtualoffice/execution/InternalController.java   + POST/GET /internal/tasks
backend/src/main/java/com/virtualoffice/task/Tasks.java                      + createChild, config.delegates
backend/src/test/java/com/virtualoffice/DelegationApiTest.java
agent-runtime/src/agent_runtime/
  backend.py      BackendClient (claim, heartbeat, event, create_child, get_task)
  worker.py       Worker (khe chạy, heartbeat, backoff, SIGTERM) + main()
  agent.py        build_agent(config, ctx) + model/tool registry
  execute.py      run_execution(claimed, client, graph) — chuyển luồng thành sự kiện (từ runner.py)
  tools.py        giữ nguyên (safe_path, list_dir, grep, read_file)
  demo.py         DemoGraph sửa để không phụ thuộc Runner
  (xoá) app.py, events.py, store.py, runner.py, agents.py
agent-runtime/tests/ test_backend.py, test_worker.py, test_agent.py, test_execute.py, test_delegate.py, test_tools.py (giữ)
agent-runtime/Dockerfile, docker-compose.yml (+worker), README.md
```

---

### Task 1: API nội bộ cho giao việc chéo (Spring)

**Files:** Create `backend/src/main/resources/db/migration/V1_1__langgraph_schema.sql` (`CREATE SCHEMA IF NOT EXISTS langgraph`, cấp quyền cho user ứng dụng); Modify `backend/.../task/Tasks.java`, `backend/.../execution/InternalController.java`; Test `backend/src/test/java/com/virtualoffice/DelegationApiTest.java`

**Interfaces:**
- Produces: `Tasks.createChild(UUID parentExecutionId, String workerId, String slug, String text) -> UUID` theo spec (400 tự giao / vượt độ sâu 2, 404, 409).
- Produces: `config_snapshot.delegates: List<String>` = slug các agent khác cùng workspace, sắp theo slug (thêm vào `Tasks.create` và `createChild`).
- Endpoints: `POST /internal/tasks` → 201 `{taskId}`; `GET /internal/tasks/{id}` → 200 `{status, result, error}` / 404.

- [ ] **Step 1: Test thất bại**

```java
@Test void childTaskQueuedWithParent()   // claim task assistant -> POST /internal/tasks {workerId, parentExecutionId, agentId:"coding", text} -> 201;
                                         // tasks.parent_task_id = task cha, created_by null, cùng workspace_id
@Test void snapshotListsDelegates()      // config_snapshot của task assistant: delegates = ["coding","research"]
@Test void cannotDelegateToSelf()        // agentId "assistant" -> 400
@Test void depthLimitIsTwo()             // cha -> con -> cháu ok; chắt -> 400
@Test void parentMustBeRunningByWorker() // workerId khác -> 409; execution cha đã completed -> 409
@Test void getTaskStatus()               // GET /internal/tasks/{id} -> status "queued"; sau TASK_COMPLETED của con -> "completed", result
```

- [ ] **Step 2:** `mvn -q verify -Dtest=DelegationApiTest` → FAIL.
- [ ] **Step 3:** Cài đặt (độ sâu = số bước `parent_task_id` dùng CTE đệ quy).
- [ ] **Step 4:** `mvn -q verify` → PASS.
- [ ] **Step 5:** Commit `feat(backend): internal delegation API and delegates in config snapshot`.

---

### Task 2: BackendClient và vòng lặp Worker

**Files:** Create `agent-runtime/src/agent_runtime/backend.py`, `worker.py`; Test `tests/test_backend.py`, `tests/test_worker.py`; Modify `pyproject.toml` (bỏ fastapi, uvicorn, langgraph-checkpoint-sqlite; thêm httpx, langchain, langchain-ollama, langgraph-checkpoint-postgres, psycopg[binary]; dev: pytest-asyncio).

**Interfaces:**
- Produces: `class BackendClient(base_url: str, token: str, worker_id: str, transport: httpx.AsyncBaseTransport | None = None)` với các hàm async: `claim() -> Claimed | None`, `heartbeat(execution_id) -> bool` (False khi 409), `event(execution_id, type, payload) -> bool` (False khi 409), `create_child(parent_execution_id, agent_id, text) -> str`, `get_task(task_id) -> dict`. Lỗi mạng/5xx thử lại 3 lần cách 2 s rồi ném `BackendUnavailable`.
- Produces: `@dataclass Claimed(execution_id: str, task_id: str, workspace_id: str, agent_id: str, input: str, config: dict)`.
- Produces: `class Worker(client, run: Callable[[Claimed, Lease], Awaitable[None]], concurrency=4, heartbeat_s=30, idle_s=1)`, `async run_forever(stop: asyncio.Event)`. `Lease` có `lost: asyncio.Event` (đặt khi heartbeat trả False) và `event(type, payload)` (không gửi khi `lost` đã đặt). `main()` đọc env và nối SIGTERM/SIGINT vào `stop`.

- [ ] **Step 1: Test thất bại**

```python
async def test_claim_parses_execution()          # MockTransport trả 200 -> Claimed đúng trường; 204 -> None
async def test_retries_then_raises()             # 2 lần 503 rồi 200 -> thành công; 3 lần lỗi kết nối -> BackendUnavailable
async def test_runs_up_to_concurrency()          # 6 việc, concurrency 2, run chờ Event -> đúng 2 lần claim trước khi có việc xong
async def test_backoff_when_backend_down()       # claim ném BackendUnavailable -> các lần chờ 1,2,4,8,15,15 (sleep giả)
async def test_heartbeat_409_marks_lease_lost()  # heartbeat trả 409 -> lease.lost set; lease.event(...) không gọi HTTP nữa
async def test_stop_drains_running_jobs()        # stop.set() -> không claim thêm; việc đang chạy xong trong 30 s thì run_forever trả về
```

- [ ] **Step 2:** `uv run pytest tests/test_backend.py tests/test_worker.py` → FAIL.
- [ ] **Step 3:** Cài đặt (thời gian chờ truyền vào được để test dùng sleep giả).
- [ ] **Step 4:** PASS.
- [ ] **Step 5:** Commit `feat(worker): backend client and worker loop with leases`.

---

### Task 3: Dựng agent từ config và chạy execution

**Files:** Create `agent.py`, `execute.py`; Modify `demo.py`; Test `tests/test_agent.py`, `tests/test_execute.py`

**Interfaces:**
- Consumes: `Claimed`, `Lease` (Task 2).
- Produces: `@dataclass Ctx(workspace_root: Path, client: BackendClient, execution_id: str, depth: int)`; `build_agent(config: dict, ctx: Ctx, checkpointer) -> graph` (có `astream`). Ném `ConfigError(msg)` khi model/tool không hợp lệ (thông điệp: `unsupported model <m>`, `unknown tool <t>`, `tool web_search requires an anthropic model`).
- Produces: `async run_execution(claimed: Claimed, lease: Lease, graph) -> None`: luồng với `thread_id = claimed.task_id`, gửi sự kiện như spec; lỗi bất kỳ (kể cả `ConfigError`, lỗi kết nối Ollama có gợi ý `OLLAMA_BASE_URL`) → `TASK_FAILED`.
- Produces: `DemoGraph(agent_slug, ctx)` theo `config.name`/slug, vẫn đọc `README.md` thật; Assistant demo gọi tool `delegate` qua `ctx`.
- Checkpointer: `AsyncPostgresSaver.from_conn_string(DATABASE_URL)` + `setup()` lúc khởi động `main()`; test dùng `InMemorySaver`.

- [ ] **Step 1: Test thất bại**

```python
def test_builds_ollama_agent_with_listed_tools()   # config model "ollama:qwen3", tools [read_file] -> graph có đúng 1 tool read_file
def test_rejects_unknown_model_and_tool()          # "gpt:x" -> ConfigError "unsupported model gpt:x"; tool "rm" -> "unknown tool rm"
def test_web_search_needs_anthropic()              # ollama + web_search -> ConfigError
def test_demo_model_uses_demo_graph()              # model "demo" -> DemoGraph
async def test_stream_becomes_events()             # GenericFakeChatModel trả tool_call read_file rồi câu trả lời ->
                                                   # thứ tự AGENT_TOOL_STARTED, AGENT_TOOL_COMPLETED(preview ≤300), AGENT_MESSAGE, TASK_COMPLETED{result}
async def test_refusal_fails_task()                # AIMessage stop_reason refusal -> TASK_FAILED "model refused"
async def test_ollama_down_fails_with_hint()       # model ném httpx.ConnectError -> TASK_FAILED chứa "OLLAMA_BASE_URL"
async def test_no_events_after_lease_lost()        # lease.lost set giữa chừng -> không có sự kiện nào sau đó
```

- [ ] **Step 2:** FAIL. **Step 3:** cài đặt (chuyển `_text`, `_tool_calls` từ `runner.py`). **Step 4:** PASS.
- [ ] **Step 5:** Commit `feat(worker): agents built from config snapshot, Postgres checkpoints`.

---

### Task 4: Tool `delegate`

**Files:** Modify `agent.py`; Test `tests/test_delegate.py`

**Interfaces:**
- Consumes: `BackendClient.create_child`, `get_task` (Task 2), `config.delegates` (Task 1).
- Produces: tool `delegate(agent_id: Literal[*config.delegates], task: str) -> str`; poll 1 s; quá 15 phút trả `"Error: <agent> did not finish in 15 minutes"`; con `failed` trả `"Error: <agent> failed: <error>"`.

- [ ] **Step 1: Test thất bại**

```python
async def test_delegate_waits_for_result()     # create_child -> "t2"; get_task: queued, running, completed{result:"ok"} -> tool trả "ok"
async def test_delegate_reports_failure()      # completed->failed{error:"boom"} -> "Error: coding failed: boom"
async def test_delegate_times_out()            # luôn running, đồng hồ giả qua 15 phút -> thông điệp timeout
def test_delegate_only_offers_delegates()      # config.delegates ["coding"] -> schema của tool chỉ cho "coding"
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS.
- [ ] **Step 5:** Commit `feat(worker): delegate tool through Spring`.

---

### Task 5: Dọn prototype, Docker, Compose và nghiệm thu

**Files:** Delete `app.py`, `events.py`, `store.py`, `runner.py`, `agents.py`, các test cũ tương ứng; Create `agent-runtime/Dockerfile`; Modify `docker-compose.yml`, `.env.example` (+`ANTHROPIC_API_KEY`), `README.md`.

- [ ] **Step 1:** Xoá file prototype; `uv run pytest` → PASS (chỉ còn test mới + `test_tools.py`).
- [ ] **Step 2:** `Dockerfile` (base `ghcr.io/astral-sh/uv:python3.12-bookworm-slim`, `uv sync --frozen --no-dev`, `CMD ["uv","run","python","-m","agent_runtime.worker"]`); service `worker` theo spec (depends_on backend healthy, `extra_hosts: host.docker.internal:host-gateway`, mount `./:/workspace:ro`).
- [ ] **Step 3: Nghiệm thu** theo spec §Tiêu chí 1–4 (ghi lại kết quả từng mục trong mô tả PR).
- [ ] **Step 4:** README: chạy Ollama (`ollama pull qwen3`), đổi model sang `demo`, biến môi trường worker.
- [ ] **Step 5:** Commit `feat(worker): compose service; remove FastAPI prototype`.
