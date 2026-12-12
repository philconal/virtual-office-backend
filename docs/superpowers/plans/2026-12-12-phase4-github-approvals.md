# Phase 4: GitHub MCP + duyệt "Hỏi trước" Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Lưu PAT GitHub mã hoá, cho agent dùng tool GitHub MCP, và chặn mọi tool có tác dụng phụ bằng bước duyệt trên web có thể tiếp tục sau khi dừng.

**Architecture:** Spring giữ secret (AES-GCM, `MASTER_KEY`), lấy catalog tool qua MCP Java SDK, chỉ giải mã khi claim. Worker tạo client MCP theo connection (langchain-mcp-adapters), bọc tool `ask` bằng `interrupt`; Spring chuyển execution sang `waiting_approval` và xếp lại khi có quyết định, kèm `resume`.

**Tech Stack:** Spring Boot 4.2, `io.modelcontextprotocol.sdk:mcp` 2.2.x, `javax.crypto` AES/GCM; Python langchain-mcp-adapters 0.3.x, langgraph `interrupt`/`Command`; React.

**Spec:** `docs/superpowers/specs/2026-12-12-phase4-github-approvals-design.md`

## Global Constraints

- `MASTER_KEY` = base64 của đúng 32 byte; IV 12 byte ngẫu nhiên mỗi lần mã hoá; tag 128 bit.
- Token không bao giờ xuất hiện trong response `/api/*`, log, sự kiện hay `config_snapshot`. Chỉ có trong response claim.
- Tool GitHub tên `github.<tên MCP>`; tool không `readOnly` mặc định `ask`.
- Sự kiện mới: `APPROVAL_REQUESTED {approvalId, tool, args}`, `APPROVAL_DECIDED {approvalId, decision}`; trạng thái agent mới `waiting`.
- URL GitHub API và MCP cấu hình được (`app.github.api-url`, `app.github.mcp-url`) để test trỏ vào server giả.
- Nhánh `feat/phase4-github-approvals`; commit theo task, có dòng Co-Authored-By.

## Review Focus

1. Bấm "Phê duyệt" hai lần (hai tab): lần hai phải nhận 409, tool chỉ chạy một lần (test ở Task 3).
2. Args của tool chứa secret hoặc rất dài (diff 1 MB): thẻ duyệt thu gọn còn 2000 ký tự, DB vẫn lưu đủ (test ở Task 3 và Task 5).
3. PAT bị thu hồi sau khi lưu: tool MCP lỗi 401, task thất bại với thông điệp "GitHub token bị từ chối, cập nhật kết nối" (test ở Task 4).
4. Xoá connection đang được agent dùng: phải 409 chứ không làm hỏng agent (test ở Task 1).
5. `MASTER_KEY` bị đổi: giải mã lỗi khi claim, task thất bại rõ ràng và không treo hàng đợi (test ở Task 2).

---

### Task 1: Connections và mã hoá (Spring)

**Files:** Create `backend/.../connection/{Crypto.java, Connections.java, ConnectionController.java, GithubGateway.java, HttpGithubGateway.java}`, `db/migration/V2__connections_approvals.sql` (bảng `connections`, `agent_approvals`, đổi chỉ mục unique một phần, thêm `waiting_approval` vào CHECK của `agent_executions.status`); Modify `AppProperties` (+`masterKey`, `githubApiUrl`, `githubMcpUrl`); Test `CryptoTest.java`, `ConnectionApiTest.java`.

**Interfaces:**
- Produces: `Crypto.encrypt(String plain) -> byte[]`, `Crypto.decrypt(byte[]) -> String`; bean dựng từ `masterKey`, sai độ dài thì ném `IllegalStateException`.
- Produces: `interface GithubGateway { String login(String token); List<ToolInfo> tools(String token); }`, `record ToolInfo(String name, String description, boolean readOnly)`. `HttpGithubGateway` dùng RestClient cho `/user` và MCP Java SDK cho `tools/list`. Test thay bằng `@TestConfiguration` stub.
- Produces: `Connections.create(ws, userId, kind, name, token) -> UUID`, `list(ws)`, `delete(ws, id)` (409 nếu `agents.tools` chứa `"connection": id`), `refresh(ws, id)`, `catalog(ws, id) -> List<ToolInfo>`, `tokens(Set<UUID>) -> Map<UUID,String>`.

- [ ] **Step 1: Test thất bại**

```java
@Test void roundTrip()                    // CryptoTest: decrypt(encrypt("ghp_x")) == "ghp_x"; hai lần encrypt khác nhau (IV ngẫu nhiên)
@Test void rejectsBadMasterKey()          // 31 byte -> IllegalStateException
@Test void createStoresEncryptedTokenAndCatalog() // stub login "octo", tools [get_file_contents ro, create_pull_request_review rw] ->
                                          // 201; DB credentials không chứa "ghp_"; meta.login "octo"; tool_catalog 2 phần tử
@Test void invalidTokenIs400()            // stub ném Unauthorized -> 400 "Token GitHub không hợp lệ"
@Test void listNeverReturnsToken()        // body GET /api/connections không chứa chuỗi token
@Test void deleteInUseIs409()             // agent có tool connection này -> 409; gỡ tool rồi xoá -> 204
```

- [ ] **Step 2:** FAIL. **Step 3:** cài đặt. **Step 4:** `mvn -q verify` PASS. **Step 5:** Commit `feat(backend): encrypted GitHub connections with MCP tool catalog`.

---

### Task 2: Gán tool cho agent và claim kèm connection

**Files:** Create `backend/.../agent/AgentToolsController.java`; Modify `Agents.java`, `ExecutionQueue.java` (claim thêm `connections`, `resume`); Test `AgentToolsApiTest.java`, mở rộng `ExecutionQueueTest.java`.

**Interfaces:**
- Produces: `PUT /api/agents/{id}/tools` body `List<ToolConfig(String name, String approval, UUID connection)>` → 200 agent mới (`version+1`); validate theo spec.
- Produces: `Claimed` thêm `Map<String, ConnectionSecret(String kind, String token)> connections`, `Resume resume` (`approvalId, decision, reason`, có thể null).

- [ ] **Step 1: Test thất bại**

```java
@Test void assignsGithubToolsWithDefaults()   // [{name:"github.get_file_contents", connection}, {name:"github.create_pull_request_review", connection}]
                                              // -> approval lần lượt "auto", "ask"; version 2
@Test void rejectsUnknownOrForeignTool()      // "github.nope" -> 400 nhắc tên; connection workspace khác -> 400
@Test void claimIncludesOnlyReferencedTokens()// agent dùng 1 trong 2 connection -> claim.connections có đúng 1 token
@Test void claimFailsCleanlyWhenKeyChanged()  // ghi credentials rác -> claim đánh task failed "cannot decrypt connection", trả 204, agent idle
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat(backend): agent tool assignment and connection secrets on claim`.

---

### Task 3: Duyệt trong Spring

**Files:** Create `backend/.../approval/{Approvals.java, ApprovalController.java}`; Modify `InternalController.java` (+`POST /internal/executions/{id}/approvals`), `ExecutionQueue.java` (sweeper bỏ qua `waiting_approval`, claim gắn `resume`), `Agents.statuses` (+`waiting`); Test `ApprovalApiTest.java`.

**Interfaces:**
- Produces: `Approvals.request(executionId, workerId, tool, args) -> UUID` (409 nếu không running/khác worker); `decide(ws, userId, approvalId, decision, reason)` (409 nếu không pending); `pending(ws) -> List<ApprovalView(id, agentId, taskId, tool, args, argsPreview, createdAt)>` với `argsPreview` = JSON thu gọn ≤ 2000 ký tự.
- Endpoints: `POST /api/approvals/{id}`, `GET /api/approvals?status=pending`.

- [ ] **Step 1: Test thất bại**

```java
@Test void requestPausesExecution()     // -> execution waiting_approval, worker_id null; sự kiện APPROVAL_REQUESTED rồi AGENT_STATUS_CHANGED waiting
@Test void agentStaysBusyWhileWaiting() // task thứ 2 cùng agent -> claim 204
@Test void sweeperIgnoresWaiting()      // claimed_at cũ 1 giờ -> sweep không đổi trạng thái
@Test void approveRequeuesWithResume()  // decide approve -> execution queued; claim trả resume {approvalId, decision:"approve"}; APPROVAL_DECIDED phát
@Test void secondDecisionIs409()
@Test void rejectCarriesReason()        // reject "không phải repo này" -> resume.reason đúng
@Test void pendingListTruncatesArgs()   // args 1 MB -> argsPreview ≤ 2000 ký tự, DB args đủ
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat(backend): approvals with waiting state and resume on claim`.

---

### Task 4: Worker dùng tool MCP và tạm dừng chờ duyệt

**Files:** Create `agent-runtime/src/agent_runtime/mcp.py`; Modify `agent.py`, `execute.py`, `backend.py` (+`request_approval`); `pyproject.toml` (+`langchain-mcp-adapters`); Test `tests/test_mcp.py`, `tests/test_approval.py`.

**Interfaces:**
- Produces: `async github_tools(token: str, wanted: dict[str, str], url: str) -> list[BaseTool]` (wanted: tên MCP → approval), qua `MultiServerMCPClient({"github": {"transport": "streamable_http", "url": url, "headers": {"Authorization": f"Bearer {token}"}}})`, đổi tên tool thành `github.<tên>`.
- Produces: `guarded(tool: BaseTool) -> BaseTool`: gọi `interrupt({"tool": name, "args": args})`; resume `{"approved": True}` thì gọi tool thật, `False` thì trả `f"User rejected this action: {reason}"`.
- `run_execution`: khi luồng kết thúc ở `__interrupt__`, gọi `client.request_approval(...)` rồi trả về mà không gửi `TASK_*`. Claim có `resume` thì chạy `graph.astream(Command(resume=...), thread_id=task_id)`. Lỗi 401 từ MCP thì gửi `TASK_FAILED "GitHub token bị từ chối, cập nhật kết nối"`.

- [ ] **Step 1: Test thất bại**

```python
async def test_github_tools_are_prefixed_and_filtered()  # MCP giả (FastMCP in-process, streamable http) có 3 tool -> wanted 2 -> 2 tool tên github.*
async def test_ask_tool_interrupts_and_requests_approval()# fake model gọi github.create_pull_request_review -> request_approval được gọi đúng tool/args; không có TASK_COMPLETED
async def test_resume_approved_calls_tool()             # resume approved -> tool MCP giả nhận đúng args; rồi TASK_COMPLETED
async def test_resume_rejected_tells_model()            # resume rejected "sai repo" -> ToolMessage "User rejected this action: sai repo"
async def test_revoked_token_fails_task()               # MCP giả trả 401 -> TASK_FAILED đúng thông điệp
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat(worker): GitHub MCP tools and interrupt-based approvals`.

---

### Task 5: Web: trạng thái chờ, thẻ duyệt, kết nối GitHub và nghiệm thu

**Files:** Modify `web/src/officeState.ts` (+`waiting`, `pendingApproval` trên `AgentView`, xử lý `APPROVAL_REQUESTED`/`APPROVAL_DECIDED`), `web/src/api.ts` (+`decideApproval`, `getPendingApprovals`, `getConnections`, `createConnection`), `web/src/App.tsx` (thẻ duyệt, mục Kết nối); `web/src/Scene.tsx` (avatar `waiting`: đứng tại bàn, `Idle`); Test `web/src/officeState.test.ts`, `web/src/api.test.ts`.

- [ ] **Step 1: Test thất bại**

```ts
test("APPROVAL_REQUESTED sets pendingApproval and waiting", ...)
test("APPROVAL_DECIDED clears pendingApproval", ...)
test("args preview is truncated to 2000 chars in the card model", ...)
test("decideApproval posts decision and reason", ...)
```

- [ ] **Step 2–4:** FAIL → cài đặt → `npm test` và `npm run build` PASS.
- [ ] **Step 5: Nghiệm thu** theo spec §1–4, dùng một repo test của bạn (tạo PR mẫu trước), ghi kết quả vào mô tả PR.
- [ ] **Step 6:** README (tạo PAT fine-grained: quyền Contents read, Pull requests read/write; `MASTER_KEY=$(openssl rand -base64 32)`). Commit `feat(web): approvals card, waiting status, GitHub connections`.
