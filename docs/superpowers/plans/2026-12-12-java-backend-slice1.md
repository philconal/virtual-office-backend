# Java backend (bước 1–2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Spring Boot + Postgres trở thành backend của Virtual Office (đăng nhập, agent là dữ liệu, hàng đợi task, API nội bộ cho worker, WebSocket sự kiện), chạy bằng Docker Compose, web chuyển sang dùng nó.

**Architecture:** Modular monolith `backend/` (package theo tính năng), `JdbcClient` + Flyway trên PostgreSQL 17, hàng đợi `agent_executions` dùng `FOR UPDATE SKIP LOCKED` + lease, `EventHub` phát sự kiện tới phiên WebSocket theo workspace. Web giữ nguyên giao thức sự kiện, thêm đăng nhập.

**Tech Stack:** Java 21, Spring Boot 4.2.0 (webmvc, jdbc, flyway, security, oauth2-resource-server, websocket, validation, actuator), PostgreSQL 17, Testcontainers 2.0.5, Maven; web: Vite + React 19 + vitest (không thêm npm dependency).

**Spec:** `docs/superpowers/specs/2026-12-12-java-backend-design.md`

## Global Constraints

- Java 21; `spring-boot-starter-parent` 4.2.0; image `postgres:17-alpine`; `org.testcontainers:testcontainers-postgresql` 2.0.5.
- Không JPA, không Redis, không STOMP, không thư viện JWT ngoài Spring (dùng Nimbus trong oauth2-resource-server).
- Tên sự kiện và phong bì `{eventId, type, agentId, taskId, ts, payload}` giữ nguyên như `agent-runtime/src/agent_runtime/events.py`.
- JSON camelCase; lỗi dạng `{"error": "..."}`; `agentId`/`{id}` của agent là `slug`.
- Bí mật chỉ đọc từ env (`JWT_SECRET` ≥ 32 byte, `INTERNAL_TOKEN` ≥ 32 ký tự, `ADMIN_PASSWORD` ≥ 8 ký tự); `.env` không commit.
- Lease 120 s, dọn lease mỗi 30 s, tối đa 3 lần thử, token sống 12 h, `text` 1–20000 ký tự, `limit` mặc định 50 tối đa 200.
- Web không thêm npm dependency. Làm trên nhánh `feat/java-backend`, mỗi task một commit, cuối commit có dòng `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Lệnh Java: `export JAVA_HOME=/opt/homebrew/opt/openjdk@21` trước `mvn` (máy dev macOS; Docker build tự có JDK).

## Review Focus

1. Token hết hạn khi tab đang mở: WS tự kết nối lại vô hạn với token chết. Mong đợi: web phát hiện 401 qua `/api/me` và về màn đăng nhập (test ở Task 6).
2. Backend restart khi có agent đang chạy: `SNAPSHOT` phải tính từ DB và báo agent đó `working` (test ở Task 5).
3. Hai worker claim cùng lúc hai task của cùng một agent: chỉ một task được claim (test ở Task 4).
4. Email khác hoa/thường (`Admin@Example.com`) vẫn đăng nhập được (test ở Task 2).
5. Nội dung tiếng Việt có dấu và đầu vào dài đúng 20000 ký tự đi qua nguyên vẹn, 20001 ký tự thì bị 400 (test ở Task 3).

---

## File Structure

```
docker-compose.yml                 postgres + backend (+ web ở Task 6)
.env.example                       mẫu biến môi trường
backend/
  pom.xml, Dockerfile, .dockerignore
  src/main/resources/application.yml
  src/main/resources/db/migration/V1__schema.sql
  src/main/java/com/virtualoffice/
    VirtualOfficeApplication.java  @SpringBootApplication @EnableScheduling @ConfigurationPropertiesScan
    AppProperties.java             cấu hình + kiểm tra bí mật
    Errors.java                    @RestControllerAdvice -> {"error": ...}
    auth/   SecurityConfig.java, TokenService.java, AuthController.java, CurrentUser.java
    workspace/ SeedData.java, Workspaces.java
    agent/  Agents.java, AgentController.java
    task/   Tasks.java, TaskController.java
    execution/ ExecutionQueue.java, InternalController.java
    event/  OfficeEvent.java, EventHub.java, WebSocketConfig.java
  src/test/java/com/virtualoffice/
    IntegrationTest.java           base: Testcontainers + RestClient + login helper
    SchemaTest.java, AppPropertiesTest.java, AuthTest.java, AgentTaskApiTest.java,
    ExecutionQueueTest.java, WebSocketTest.java
web/vite.config.ts, web/src/api.ts, web/src/App.tsx, web/src/api.test.ts
README.md
```

---

### Task 1: Khung backend, schema và Compose (postgres + backend)

**Files:**
- Create: `backend/pom.xml`, `backend/Dockerfile`, `backend/.dockerignore`, `backend/src/main/resources/application.yml`, `backend/src/main/resources/db/migration/V1__schema.sql`, `backend/src/main/java/com/virtualoffice/VirtualOfficeApplication.java`, `backend/src/main/java/com/virtualoffice/AppProperties.java`, `docker-compose.yml`, `.env.example`
- Test: `backend/src/test/java/com/virtualoffice/IntegrationTest.java`, `SchemaTest.java`, `AppPropertiesTest.java`

**Interfaces:**
- Produces: `record AppProperties(String jwtSecret, String internalToken, String adminEmail, String adminPassword)` bind prefix `app`, `application.yml` map `app.jwt-secret: ${JWT_SECRET}`, `app.internal-token: ${INTERNAL_TOKEN}`, `app.admin-email: ${ADMIN_EMAIL:}`, `app.admin-password: ${ADMIN_PASSWORD:}`; compact constructor ném `IllegalStateException` nếu `jwtSecret` < 32 byte UTF-8 hoặc `internalToken` < 32 ký tự.
- Produces: `abstract class IntegrationTest` với `@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {app.jwt-secret=<32+ ký tự>, app.internal-token=<32+ ký tự>, app.admin-email=admin@example.com, app.admin-password=password123})`, container `@ServiceConnection PostgreSQLContainer("postgres:17-alpine")` dùng chung (static), field `JdbcClient db`, `RestClient http` (base `http://localhost:{port}`, không ném lỗi trên 4xx/5xx), helper `ResponseEntity<String> get(String path, String token)`, `post(String path, Object body, String token)`, `postInternal(String path, Object body)` (gắn `X-Internal-Token`). Task sau thêm `login()`.
- Produces: schema đúng spec §5, gồm `CREATE UNIQUE INDEX one_running_per_agent ON agent_executions (agent_id) WHERE status = 'running'` và `CREATE INDEX queued_by_age ON agent_executions (created_at) WHERE status = 'queued'`.

- [ ] **Step 1: Tạo nhánh** — `git switch -c feat/java-backend`
- [ ] **Step 2: Viết test thất bại**

```java
// AppPropertiesTest (unit, không Spring)
@Test void rejectsShortJwtSecret() { assertThrows(IllegalStateException.class, () -> new AppProperties("short", "x".repeat(32), null, null)); }
@Test void rejectsShortInternalToken() { assertThrows(IllegalStateException.class, () -> new AppProperties("x".repeat(32), "short", null, null)); }

// SchemaTest extends IntegrationTest
@Test void flywayCreatedAllTables() // information_schema.tables chứa đủ: users, workspaces, workspace_members, agents, tasks, agent_executions, execution_events
@Test void oneRunningExecutionPerAgent() // chèn workspace, agent, 2 task + 2 execution status 'running' cùng agent_id -> lần chèn thứ 2 ném DataIntegrityViolationException
@Test void rejectsUnknownTaskStatus() // UPDATE tasks SET status='paused' -> DataIntegrityViolationException
```

- [ ] **Step 3: Chạy test, xác nhận thất bại** — `cd backend && mvn -q verify` → FAIL (chưa có code/schema).
- [ ] **Step 4: Viết `pom.xml`** (parent 4.2.0; starters `webmvc`, `jdbc`, `flyway` + `org.flywaydb:flyway-database-postgresql`, `security`, `oauth2-resource-server`, `websocket`, `validation`, `actuator`; `org.postgresql:postgresql` runtime; test: `spring-boot-starter-test`, `spring-boot-testcontainers`, `org.testcontainers:testcontainers-postgresql:2.0.5`, `testcontainers-junit-jupiter`), `application.yml` (datasource đọc `DB_URL`/`DB_USER`/`DB_PASSWORD`, mặc định `jdbc:postgresql://localhost:5432/virtual_office`; actuator chỉ mở `health`), `VirtualOfficeApplication`, `AppProperties`, `V1__schema.sql`. Để test chạy được trước Task 2, `SecurityConfig` tạm chưa cần (mặc định khoá hết là chấp nhận được).
- [ ] **Step 5: Chạy test, xác nhận đạt** — `mvn -q verify` → PASS.
- [ ] **Step 6: Viết `Dockerfile`** (tầng 1 `maven:3.9-eclipse-temurin-21`: `mvn -q -DskipTests package`; tầng 2 `eclipse-temurin:21-jre`: chạy jar), `docker-compose.yml` (service `postgres` như spec §11, `backend` build `./backend`, env từ `.env`: `DB_URL=jdbc:postgresql://postgres:5432/virtual_office`, `DB_USER=postgres`, `DB_PASSWORD=${POSTGRES_PASSWORD}`, `JWT_SECRET`, `INTERNAL_TOKEN`, `ADMIN_EMAIL`, `ADMIN_PASSWORD`; cổng `8080:8080`; `depends_on: postgres: condition: service_healthy`; healthcheck `wget -qO- localhost:8080/actuator/health`), `.env.example` (5 biến của spec §10, giá trị trống kèm chú thích cách sinh: `openssl rand -hex 32`).
- [ ] **Step 7: Kiểm tra Compose** — `docker compose config -q` → không lỗi; `cp .env.example .env` (điền giá trị) rồi `docker compose up -d --build postgres backend` → `docker compose ps` báo `backend` `healthy`. Dừng: `docker compose down`.
- [ ] **Step 8: Commit** — `feat(backend): Spring Boot skeleton, schema, compose`.

---

### Task 2: Đăng nhập JWT và seed dữ liệu

**Files:**
- Create: `auth/SecurityConfig.java`, `auth/TokenService.java`, `auth/AuthController.java`, `auth/CurrentUser.java`, `workspace/SeedData.java`, `workspace/Workspaces.java`, `Errors.java`
- Test: `AuthTest.java`; Modify: `IntegrationTest.java` (thêm `login()`)

**Interfaces:**
- Consumes: `AppProperties` (Task 1).
- Produces: `TokenService.issue(UUID userId) -> Token(String token, Instant expiresAt)` (HS256, `sub`=userId, TTL 12 h); bean `JwtDecoder` (HS256, cùng secret) dùng lại ở Task 5.
- Produces: `record CurrentUser(UUID userId, UUID workspaceId)`, resolver `CurrentUser.from(Jwt jwt, Workspaces ws)`; `Workspaces.firstFor(UUID userId) -> Optional<Workspace(UUID id, String name)>` (`ORDER BY joined_at LIMIT 1`). Controller nhận `@AuthenticationPrincipal Jwt` rồi gọi `CurrentUser.from`.
- Produces: `SecurityConfig` hai `SecurityFilterChain`: (1) `/internal/**` qua filter kiểm `X-Internal-Token` (constant-time `MessageDigest.isEqual`), sai → 401 `{"error":"invalid internal token"}`; (2) còn lại: `permitAll` cho `POST /api/auth/login`, `/actuator/health`, `/ws`; `/api/**` cần JWT; stateless, tắt CSRF.
- Produces: `IntegrationTest.login() -> String` (đăng nhập admin seed, trả token).
- Produces: `SeedData implements ApplicationRunner`: khi `users` rỗng và có admin email/password → tạo user (email chữ thường, BCrypt), workspace "Văn phòng của tôi", membership `owner`, 3 agent theo spec §10 (prompt chép từ `agent-runtime/src/agent_runtime/agents.py`); `adminPassword` < 8 ký tự → `IllegalStateException`.

- [ ] **Step 1: Viết test thất bại** (`AuthTest extends IntegrationTest`)

```java
@Test void loginReturnsToken()         // POST /api/auth/login admin@example.com/password123 -> 200, body có token, expiresAt sau now()+11h
@Test void loginIsCaseInsensitiveOnEmail() // "Admin@Example.com" -> 200
@Test void wrongPasswordIs401()        // -> 401, body {"error":"Sai email hoặc mật khẩu"}
@Test void unknownEmailIs401SameMessage()
@Test void apiNeedsToken()             // GET /api/me không token -> 401; token rác -> 401
@Test void meReturnsWorkspace()        // GET /api/me -> email admin@example.com, workspace.name "Văn phòng của tôi"
@Test void seedRanOnceWithThreeAgents()// count users = 1; agents slug = [assistant, coding, research]; chạy lại SeedData.run(null) -> vẫn 1 user, 3 agent
@Test void internalNeedsToken()        // POST /internal/executions/claim không header -> 401
```

- [ ] **Step 2: Chạy, xác nhận thất bại** — `mvn -q verify -Dtest=AuthTest` → FAIL.
- [ ] **Step 3: Cài đặt** các file trên; `Errors` map `MethodArgumentNotValidException`/`ResponseStatusException` sang `{"error": ...}` đúng status.
- [ ] **Step 4: Chạy, xác nhận đạt** — `mvn -q verify` → PASS toàn bộ.
- [ ] **Step 5: Commit** — `feat(backend): JWT login, internal token, seed workspace and agents`.

---

### Task 3: API agents và tasks

**Files:**
- Create: `agent/Agents.java`, `agent/AgentController.java`, `task/Tasks.java`, `task/TaskController.java`
- Test: `AgentTaskApiTest.java`

**Interfaces:**
- Consumes: `CurrentUser`, `login()` (Task 2).
- Produces: `Agents.list(UUID workspaceId) -> List<AgentView(String id, String name, String role, String avatar, String status)>` (`status` = `working` nếu có execution `running`, ngược lại `idle`); `Agents.find(UUID workspaceId, String slug) -> Optional<AgentRow(UUID id, String slug, ...config)>`; `Agents.statuses(UUID workspaceId) -> Map<String,String>` (dùng ở Task 5).
- Produces: `Tasks.create(UUID workspaceId, UUID userId, String slug, String text) -> UUID taskId`: trong một giao dịch, chèn `tasks` (`queued`) và `agent_executions` (`queued`, `config_snapshot` = `{name, systemPrompt, model, temperature, tools, version}`); không có agent → `ResponseStatusException(404, "no agent <slug>")`.
- Produces: `Tasks.list(UUID workspaceId, String slug /*nullable*/, int limit) -> List<TaskView(...)>` theo spec §6.
- Endpoints: `GET /api/agents`, `POST /api/agents/{id}/tasks` (body `record TaskIn(@NotBlank @Size(max=20000) String text)`, cắt khoảng trắng trước khi kiểm), `GET /api/tasks`.

- [ ] **Step 1: Viết test thất bại**

```java
@Test void listsSeededAgentsIdle()     // GET /api/agents -> 3 phần tử, id [assistant, coding, research], status đều "idle", assistant.avatar "robot"
@Test void createTaskQueuesWithSnapshot() // POST /api/agents/coding/tasks {"text":"Đọc README và tóm tắt"} -> 202 {taskId};
                                       // tasks.status 'queued', input giữ nguyên dấu; agent_executions.config_snapshot->>'model' = 'ollama:qwen3',
                                       // ->'tools' chứa read_file, ->>'version' = '1'
@Test void textLimits()                // "   " -> 400; 20000 ký tự "ệ" -> 202; 20001 ký tự -> 400
@Test void unknownAgentIs404()
@Test void otherWorkspaceAgentIs404()  // tạo user2 + workspace2 + agent slug "coding" trực tiếp bằng SQL, token user2 (TokenService.issue);
                                       // POST bằng token user2 tạo task trong workspace2; GET /api/tasks bằng token admin không thấy task đó
@Test void listsTasksNewestFirst()     // tạo 2 task cho coding -> GET /api/tasks?agent=coding -> task thứ 2 đứng đầu; limit=500 -> tối đa 200
```

- [ ] **Step 2: Chạy, xác nhận thất bại** — `mvn -q verify -Dtest=AgentTaskApiTest` → FAIL.
- [ ] **Step 3: Cài đặt** các file trên.
- [ ] **Step 4: Chạy, xác nhận đạt** — `mvn -q verify` → PASS.
- [ ] **Step 5: Commit** — `feat(backend): agents and tasks API with config snapshot`.

---

### Task 4: Hàng đợi execution và API nội bộ cho worker

**Files:**
- Create: `execution/ExecutionQueue.java`, `execution/InternalController.java`, `event/OfficeEvent.java`, `event/EventHub.java`
- Test: `ExecutionQueueTest.java`

**Interfaces:**
- Consumes: `Tasks.create` (Task 3), `postInternal` (Task 1).
- Produces: `record OfficeEvent(String eventId, String type, String agentId, String taskId, String ts, Map<String,Object> payload)`.
- Produces: `EventHub.publish(UUID workspaceId, OfficeEvent e)` (gửi JSON tới mọi phiên đã `register(workspaceId, WebSocketSession)`; phiên lỗi khi gửi thì gỡ), `register`/`unregister`. Task này chưa có endpoint WS; Task 5 gắn vào.
- Produces: `ExecutionQueue`:
  - `Optional<Claimed> claim(String workerId)`. `Claimed(UUID executionId, UUID taskId, UUID workspaceId, String agentId, String input, Map config)`. SQL theo spec §8; bắt `DuplicateKeyException` → `Optional.empty()`. Sau claim, lưu và phát `AGENT_STATUS_CHANGED {status:"working"}` rồi `TASK_STARTED {input}`.
  - `void heartbeat(UUID executionId, String workerId)`.
  - `String record(UUID executionId, String workerId, String type, Map payload)`: kiểm `type` thuộc 5 loại spec §7 (sai → 400), kiểm sở hữu (404/409), làm mới `claimed_at`, lưu `execution_events`, phát. Nếu là loại kết thúc thì cập nhật task/execution rồi phát `AGENT_STATUS_CHANGED idle`. Trả `eventId`.
  - `@Scheduled(fixedDelay = 30_000) void sweepExpiredLeases()` theo spec §8 (lease 120 s, tối đa 3 lần thử).
- Endpoints: `POST /internal/executions/claim` (200/204), `/{id}/heartbeat` (204), `/{id}/events` (202 `{eventId}`), body `{workerId}` bắt buộc không rỗng.

- [ ] **Step 1: Viết test thất bại**

```java
@Test void claimsOldestQueuedAndMarksRunning() // 2 task: research rồi coding -> claim("w1") trả task research, config.systemPrompt khác rỗng;
                                       // execution running, attempts 1, worker_id w1; task running
@Test void noClaimWhileAgentBusy()     // 2 task cùng coding -> claim lần 1 ok, lần 2 -> 204
@Test void concurrentClaimsSameAgent() // 2 task cùng coding, 2 luồng claim song song (CountDownLatch) -> đúng 1 lần 200, 1 lần 204
@Test void emptyQueueIs204()
@Test void workerEventsAreStored()     // claim, POST events AGENT_MESSAGE {"text":"Xin chào"} -> 202; execution_events có AGENT_STATUS_CHANGED, TASK_STARTED, AGENT_MESSAGE theo thứ tự
@Test void rejectsServerOnlyTypes()    // type "SNAPSHOT" hoặc "TASK_STARTED" -> 400
@Test void otherWorkerIs409()          // events với workerId "w2" -> 409; heartbeat w2 -> 409
@Test void completeFinishesTask()      // TASK_COMPLETED {"result":"Xong"} -> task completed, result "Xong", finished_at có; execution completed;
                                       // GET /api/agents: coding "idle"; events sau đó -> 409
@Test void failFinishesTask()          // TASK_FAILED {"error":"boom"} -> task failed, error "boom"
@Test void heartbeatRefreshesLease()   // đặt claimed_at = now()-100s, heartbeat -> claimed_at > now()-5s
@Test void expiredLeaseIsRequeued()    // claimed_at = now()-10min, attempts 1 -> sweepExpiredLeases() -> execution queued, task queued; claim lại -> attempts 2
@Test void expiredLeaseFailsAfterThreeAttempts() // attempts 3, hết hạn -> execution và task failed, error "worker lease expired"
@Test void unknownExecutionIs404()
```

- [ ] **Step 2: Chạy, xác nhận thất bại** — `mvn -q verify -Dtest=ExecutionQueueTest` → FAIL.
- [ ] **Step 3: Cài đặt.** Câu claim (thuật toán không suy ra được từ chữ ký):

```sql
UPDATE agent_executions e SET status = 'running', attempts = attempts + 1, worker_id = :worker, claimed_at = now()
WHERE e.id = (
  SELECT q.id FROM agent_executions q
  WHERE q.status = 'queued'
    AND NOT EXISTS (SELECT 1 FROM agent_executions r WHERE r.agent_id = q.agent_id AND r.status = 'running')
  ORDER BY q.created_at
  FOR UPDATE SKIP LOCKED
  LIMIT 1)
RETURNING e.id, e.task_id, e.agent_id, e.config_snapshot
```

- [ ] **Step 4: Chạy, xác nhận đạt** — `mvn -q verify` → PASS.
- [ ] **Step 5: Commit** — `feat(backend): Postgres execution queue, worker API, lease sweeper`.

---

### Task 5: WebSocket `/ws` với JWT và SNAPSHOT

**Files:**
- Create: `event/WebSocketConfig.java`; Modify: `event/EventHub.java` (thành `TextWebSocketHandler`)
- Test: `WebSocketTest.java`

**Interfaces:**
- Consumes: `JwtDecoder`, `Workspaces.firstFor` (Task 2), `Agents.statuses` (Task 3), `EventHub.publish` (Task 4).
- Produces: `WebSocketConfig` đăng ký `EventHub` tại `/ws`, `setAllowedOriginPatterns("*")` (dev), `HandshakeInterceptor` đọc query `token`, decode bằng `JwtDecoder`, tìm workspace, đặt `workspaceId` vào attributes; token sai hoặc thiếu thì trả 401 và không nâng cấp kết nối.
- Produces: `EventHub.afterConnectionEstablished` gửi `SNAPSHOT` (`eventId` "snapshot", `payload.agents` = `Agents.statuses`) rồi `register`; `afterConnectionClosed` gọi `unregister`.

- [ ] **Step 1: Viết test thất bại** (dùng `StandardWebSocketClient`, gom tin nhắn vào `BlockingQueue<String>`)

```java
@Test void snapshotFirst()             // kết nối ws://localhost:{port}/ws?token=<admin> -> tin đầu type "SNAPSHOT", payload.agents = {assistant: idle, coding: idle, research: idle}
@Test void rejectsMissingOrBadToken()  // không token / token rác -> handshake thất bại (ExecutionException)
@Test void streamsClaimAndWorkerEvents() // sau snapshot: tạo task coding, claim -> nhận AGENT_STATUS_CHANGED {status: working}, rồi TASK_STARTED {input};
                                       // worker gửi AGENT_MESSAGE -> nhận đủ eventId, agentId "coding", taskId, ts, payload.text
@Test void otherWorkspaceSeesNothing() // client của user2/workspace2 không nhận sự kiện của workspace admin trong 1 s
@Test void snapshotReflectsRunningFromDb() // claim một task coding rồi mới kết nối -> SNAPSHOT báo coding "working"
```

- [ ] **Step 2: Chạy, xác nhận thất bại** — `mvn -q verify -Dtest=WebSocketTest` → FAIL.
- [ ] **Step 3: Cài đặt** các file trên.
- [ ] **Step 4: Chạy, xác nhận đạt** — `mvn -q verify` → PASS toàn bộ backend.
- [ ] **Step 5: Commit** — `feat(backend): JWT WebSocket with DB snapshot and workspace fan-out`.

---

### Task 6: Web đăng nhập, proxy sang Spring, service `web` trong Compose, README

**Files:**
- Modify: `web/vite.config.ts`, `web/src/api.ts`, `web/src/App.tsx`, `docker-compose.yml`, `README.md`
- Test: `web/src/api.test.ts`

**Interfaces:**
- Consumes: API công khai (Task 2–5).
- Produces trong `api.ts`: `TOKEN_KEY = "vo.token"`; `login(email: string, password: string): Promise<void>` (lưu token; 401 → ném `Error("Sai email hoặc mật khẩu")`); `logout(): void`; `eventsUrl(loc: { protocol: string; host: string }, token: string): string` → `ws(s)://host/ws?token=<encodeURIComponent>`; mọi fetch gắn `Authorization`, gặp 401 thì gọi `logout()` và phát `window.dispatchEvent(new Event("vo:logout"))`; `connectEvents` khi đóng thì gọi `GET /api/me`: 401 → `logout`, ngược lại kết nối lại sau 2 giây.
- `App.tsx`: state `token` (khởi tạo từ `localStorage`), lắng nghe `vo:logout`; chưa có token thì render form (email, mật khẩu, nút "Đăng nhập", dòng lỗi); có token thì render như cũ.
- `vite.config.ts`: `const api = process.env.API_URL ?? "http://localhost:8080"`; proxy `/api` → `api`, `/ws` → `api` với `ws: true`.
- Compose thêm service `web` theo spec §11, cổng `${WEB_PORT:-5173}:5173`, `depends_on: backend: condition: service_healthy`.

- [ ] **Step 1: Viết test thất bại** (`api.test.ts`, vitest, giả `fetch` bằng `vi.stubGlobal`, giả `localStorage`)

```ts
test("eventsUrl encodes the token", () =>
  expect(eventsUrl({ protocol: "https:", host: "x.dev" }, "a b")).toBe("wss://x.dev/ws?token=a%20b"));
test("login stores the token", ...)       // fetch trả 200 {token:"t"} -> localStorage["vo.token"] === "t"
test("login 401 throws Vietnamese message", ...) // -> rejects "Sai email hoặc mật khẩu", không lưu token
test("401 on an API call logs out", ...)  // getAgents với fetch 401 -> localStorage không còn token, có sự kiện "vo:logout"
test("sendTask sends the bearer token", ...) // header Authorization === "Bearer t"
test("closed socket with expired token logs out instead of reconnecting", ...)
  // WebSocket giả đóng ngay; fetch("/api/me") trả 401 -> token bị xoá, có "vo:logout", không tạo WebSocket thứ hai sau 2 s (vi.useFakeTimers)
```

- [ ] **Step 2: Chạy, xác nhận thất bại** — `cd web && npm test` → FAIL.
- [ ] **Step 3: Cài đặt** các thay đổi trên (bỏ nhánh 409 trong `sendTask`).
- [ ] **Step 4: Chạy, xác nhận đạt** — `npm test` → PASS; `npm run build` → không lỗi TypeScript.
- [ ] **Step 5: Nghiệm thu end-to-end** (spec §13): `docker compose up -d --build` → mở `http://localhost:${WEB_PORT}` → đăng nhập → 3 agent "rảnh" → giao việc cho Coding Agent → giả worker:

```bash
H='-H Content-Type:application/json -H X-Internal-Token:'"$INTERNAL_TOKEN"
E=$(curl -s $H -d '{"workerId":"cli"}' localhost:8080/internal/executions/claim | python3 -c 'import sys,json;print(json.load(sys.stdin)["executionId"])')
curl -s $H -d '{"workerId":"cli","type":"AGENT_MESSAGE","payload":{"text":"Đang đọc README"}}' localhost:8080/internal/executions/$E/events
curl -s $H -d '{"workerId":"cli","type":"TASK_COMPLETED","payload":{"result":"Xong"}}' localhost:8080/internal/executions/$E/events
```

Kỳ vọng: web hiện Coding Agent "đang làm" và đi về bàn, log có "Đang đọc README", rồi về "rảnh".
- [ ] **Step 6: README** — mục chạy bằng `docker compose` (tạo `.env` từ `.env.example`, sinh bí mật, đăng nhập), ghi rõ `agent-runtime/` sẽ thành worker ở bước 3 và hiện task chỉ xếp hàng.
- [ ] **Step 7: Commit** — `feat(web): login and Spring backend; compose web service; README`.
