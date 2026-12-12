# Phase 5: Agent Builder Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** CRUD agent trong app với kiểm tra chặt, khoá lạc quan, gán bàn, và màn hình Builder theo thiết kế; văn phòng cập nhật trực tiếp.

**Architecture:** Spring thêm `AgentAdmin` (tạo/sửa/lưu trữ, sinh slug, kiểm tra), `ToolCatalog`, sự kiện workspace lưu ở `workspace_events`. Worker đọc `maxSteps`. Web thêm `Builder.tsx` và xếp chỗ theo `deskSeat`.

**Tech Stack:** Spring Boot 4.2, PostgreSQL 17, Python worker, React 19 + R3F (không thêm npm dependency).

**Spec:** `docs/superpowers/specs/2026-12-12-phase5-agent-builder-design.md`

## Global Constraints

- Quy tắc kiểm tra và thông điệp như spec. 409 version: `"Agent đã được sửa ở nơi khác, tải lại"`.
- `maxSteps` mặc định 12, khoảng 1–50; `recursion_limit = 2*maxSteps + 1`.
- Sự kiện mới `AGENT_CREATED`, `AGENT_UPDATED`, `AGENT_DELETED` (`taskId` null, `eventId` tiền tố `w`).
- Không dùng `alert/confirm/prompt` trên web.
- Nhánh `feat/phase5-agent-builder`; commit theo task, có dòng Co-Authored-By.

## Review Focus

1. Tên agent tiếng Việt có dấu ("Trợ lý Tài liệu") → slug `tro-ly-tai-lieu`; trùng → `-2` (test ở Task 1).
2. Đổi model từ anthropic sang ollama khi agent đang bật `web_search` → 400 nêu rõ tool, không lưu nửa vời (test ở Task 1).
3. Hai agent chọn cùng bàn cùng lúc → một bên 409/400 nhờ ràng buộc unique, không có hai avatar chồng nhau (test ở Task 1).
4. Xoá agent khi Assistant còn liệt kê nó trong `delegates` của task đang chạy: task con tới agent đã lưu trữ trả 404 và delegate báo lỗi gọn (test ở Task 3).
5. Builder mở một agent rồi agent đó bị xoá ở tab khác: Builder hiện "Agent không còn tồn tại" thay vì lưu lỗi (test ở Task 5).

---

### Task 1: CRUD agent, kiểm tra, version, sự kiện (Spring)

**Files:** Create `backend/.../agent/{AgentAdmin.java, AgentAdminController.java, Slugs.java}`, `db/migration/V3__agent_builder.sql` (cột mới, `workspace_events`, seed `desk_seat`, unique một phần `(workspace_id, desk_seat) WHERE archived_at IS NULL`); Modify `Agents.java` (lọc `archived_at`), `Tasks.java` (snapshot + `maxSteps`, `delegates` bỏ agent lưu trữ), `EventHub`/`ExecutionQueue` (hàm `publishWorkspace(ws, type, slug, payload)`); Test `AgentAdminApiTest.java`, `SlugsTest.java`.

**Interfaces:**
- Produces: `record AgentInput(String name, String role, String avatar, String avatarColor, String systemPrompt, String model, BigDecimal temperature, String deskSeat, Integer maxSteps, List<ToolConfig> tools)`; `AgentAdmin.create(ws, AgentInput) -> AgentDetail`, `update(ws, slug, long ifMatch, AgentInput) -> AgentDetail`, `archive(ws, slug)`; `Slugs.of(String name, Set<String> taken) -> String`.
- Endpoints: `GET/PUT/DELETE /api/agents/{id}`, `POST /api/agents`.

- [ ] **Step 1: Test thất bại**

```java
@Test void slugFromVietnameseName()     // SlugsTest: "Trợ lý Tài liệu" -> "tro-ly-tai-lieu"; taken {tro-ly-tai-lieu} -> "tro-ly-tai-lieu-2"; "Đ" -> "d"
@Test void createAgentAppearsWithEvent()// POST -> 201 slug, version 1; GET /api/agents có nó; WS nhận AGENT_CREATED
@Test void validationNamesTheField()    // model "gpt:x" -> 400 chứa "model"; temperature 1.5 -> "temperature"; maxSteps 0 -> "maxSteps"
@Test void webSearchNeedsAnthropic()    // PUT đổi model ollama khi tools có web_search -> 400 chứa "web_search"; DB không đổi
@Test void deskSeatIsUnique()           // agent mới deskSeat "workspace-1" (đã của assistant) -> 400 "deskSeat"
@Test void ifMatchConflict()            // PUT If-Match 1 -> 200 version 2; PUT lại If-Match 1 -> 409 đúng thông điệp
@Test void runningTaskKeepsOldSnapshot()// claim task coding, PUT prompt mới -> snapshot task đang chạy version cũ; task mới version mới
@Test void archiveRules()               // DELETE agent đang working -> 409; agent idle -> 204, biến mất khỏi list, POST task -> 404, AGENT_DELETED phát
```

- [ ] **Step 2–4:** FAIL → cài đặt → `mvn -q verify` PASS. **Step 5:** Commit `feat(backend): agent CRUD with validation, versions and live events`.

---

### Task 2: Catalog tool và gợi ý model (Spring)

**Files:** Create `backend/.../agent/ToolCatalog.java`, `CatalogController.java`; Test `CatalogApiTest.java`.

**Interfaces:**
- Produces: `GET /api/tools` → `{builtin: [{name, description, readOnly, requires}], connections: [{id, name, kind, tools: [{name: "github.<x>", description, readOnly}]}]}`; `GET /api/models` → danh sách spec.
- Mô tả built-in (tiếng Việt): `list_dir` "Liệt kê thư mục trong workspace (chỉ đọc)", `grep` "Tìm theo regex trong file (chỉ đọc)", `read_file` "Đọc file văn bản (chỉ đọc)", `web_search` "Tìm kiếm web (cần model Anthropic)", `delegate` "Giao việc con cho agent khác".

- [ ] **Step 1: Test thất bại**

```java
@Test void builtinsListed()            // 5 tool, web_search.requires "anthropic", delegate.readOnly false
@Test void connectionToolsGrouped()    // connection stub 2 tool -> connections[0].tools tên có tiền tố "github."
@Test void modelsSuggested()           // chứa "demo" và "ollama:qwen3"
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat(backend): tool catalog and model suggestions`.

---

### Task 3: Worker áp dụng `maxSteps` và xử lý agent đã lưu trữ

**Files:** Modify `agent-runtime/src/agent_runtime/execute.py`, `agent.py`; Test `tests/test_execute.py`, `tests/test_delegate.py`.

- [ ] **Step 1: Test thất bại**

```python
async def test_recursion_limit_from_max_steps()  # config maxSteps 3, model giả lặp tool vô hạn -> TASK_FAILED chứa "maxSteps (3)"
async def test_delegate_to_archived_agent()      # create_child 404 -> tool trả "Error: agent <x> không còn tồn tại"
```

- [ ] **Step 2–4:** FAIL → cài đặt (`GraphRecursionError` → thông điệp thân thiện) → PASS. **Step 5:** Commit `feat(worker): honor maxSteps; clean error for archived delegates`.

---

### Task 4: Văn phòng cập nhật trực tiếp và xếp chỗ theo `deskSeat` (web)

**Files:** Modify `web/src/officeState.ts`, `web/src/Scene.tsx`, `web/src/api.ts` (+`getAgent`, `createAgent`, `updateAgent`, `archiveAgent`, `getTools`, `getModels`); Test `web/src/officeState.test.ts`.

**Interfaces:**
- Produces: `Agent` thêm `deskSeat: string | null`, `avatarColor: string`; `seatFor(agent: Agent, status: Status, seats: Seat[], taken: Set<string>): Seat | undefined` theo spec; reducer xử lý `AGENT_CREATED/UPDATED/DELETED`.

- [ ] **Step 1: Test thất bại**

```ts
test("working agent sits at its deskSeat", ...)
test("idle agents take free lounge seats in id order, then meeting seats", ...)
test("agent without desk stands in reception", ...)   // seatFor trả undefined -> Scene đặt ở tâm zone reception
test("AGENT_CREATED adds, AGENT_UPDATED merges, AGENT_DELETED removes", ...)
```

- [ ] **Step 2–4:** FAIL → cài đặt → `npm test` PASS. **Step 5:** Commit `feat(web): live agent events and desk seats`.

---

### Task 5: Màn hình Agent Builder (web) và nghiệm thu

**Files:** Create `web/src/Builder.tsx`, `web/src/builderForm.ts` (state form thuần + validate phía client trùng quy tắc server), `web/src/builder.css`; Modify `web/src/App.tsx` (state `view`, nút "+ Agent mới", nút "Sửa"); Test `web/src/builderForm.test.ts`.

**Interfaces:**
- Produces: `emptyForm(): AgentForm`, `formFromAgent(a: AgentDetail): AgentForm`, `validate(f: AgentForm, catalog): Record<string, string>` (khoá = tên trường), `toInput(f): AgentInput`; `defaultApproval(tool) = tool.readOnly ? "auto" : "ask"`.

- [ ] **Step 1: Test thất bại**

```ts
test("write tools default to ask", ...)
test("validate mirrors server rules", ...)      // name rỗng, prompt > 20000, web_search + ollama -> có lỗi tương ứng
test("toInput keeps tool connection ids", ...)
test("save on deleted agent shows 'Agent không còn tồn tại'", ...)  // updateAgent 404 -> form.error đúng chuỗi
```

- [ ] **Step 2–4:** FAIL → cài đặt UI theo các mục của spec (đối chiếu board `AgentBuilder.dc.html` của artifact thiết kế) → `npm test`, `npm run build` PASS.
- [ ] **Step 5: Nghiệm thu** spec §1–4, chụp màn hình Builder và văn phòng sau khi tạo agent, đính vào PR.
- [ ] **Step 6:** Commit `feat(web): Agent Builder screen`.
