# Phase 7: Nhiều người dùng Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Mời thành viên, phân quyền owner/member, nhiều workspace, thấy nhau trong văn phòng, và fan-out sự kiện qua nhiều instance Spring.

**Architecture:** Spring thêm `invites`, kiểm quyền tập trung ở `Permissions`, chọn workspace qua `X-Workspace-Id`/`?workspace=`, presence đi qua WS và `NOTIFY`, `EventHub` nhận sự kiện từ `LISTEN` thay vì gọi trực tiếp. Web thêm trang nhận lời mời, quản lý thành viên, chọn workspace, avatar người khác.

**Tech Stack:** Spring Boot 4.2, PostgreSQL 17 (`LISTEN/NOTIFY` qua `PGConnection.getNotifications(timeout)`), React 19 + R3F.

**Spec:** `docs/superpowers/specs/2026-12-12-phase7-multi-user-design.md`

## Global Constraints

- Token mời: 32 byte ngẫu nhiên, base64url, DB chỉ lưu SHA-256; hết hạn 7 ngày; dùng một lần.
- 403 dùng thông điệp `"Bạn không có quyền thực hiện thao tác này"`.
- Presence tối đa 10 tin/giây/phiên; nội suy 100 ms; không lưu DB.
- Kênh NOTIFY: `office_events` (payload `{ws, id}`), `office_presence`; payload < 8000 byte.
- Sự kiện mới: `USER_PRESENCE`, `USER_LEFT`; `SNAPSHOT.payload.users`.
- Nhánh `feat/phase7-multi-user`; commit theo task, có dòng Co-Authored-By.

## Review Focus

1. Link mời bị mở hai lần cùng lúc: chỉ một lần nhận thành công (cập nhật có điều kiện `accepted_at IS NULL`) (test ở Task 1).
2. Owner cuối cùng tự hạ quyền mình: 409 (test ở Task 1).
3. Thành viên bị xoá khi đang mở văn phòng: lần gọi REST kế tiếp 403, WS của họ bị đóng (test ở Task 2 và Task 3).
4. Một người mở 2 tab: chỉ phát `USER_LEFT` khi tab cuối đóng (test ở Task 4).
5. Kết nối LISTEN rớt (Postgres restart): instance tự nối lại và không mất sự kiện mới sau khi nối lại; sự kiện trong khoảng rớt được bù khi client reconnect nhờ `SNAPSHOT` (test ở Task 5).

---

### Task 1: Lời mời và quản lý thành viên (Spring)

**Files:** Create `db/migration/V5__invites.sql` (+`users.avatar_color`), `backend/.../workspace/{Invites.java, InviteController.java, Members.java, MemberController.java}`; Test `InviteApiTest.java`, `MemberApiTest.java`.

**Interfaces:**
- Produces: `Invites.create(ws, inviterId, email, role) -> String inviteUrl`, `peek(token) -> InvitePeek`, `accept(token, AcceptInput) -> Token`; `Members.list(ws)`, `changeRole(ws, actor, userId, role)`, `remove(ws, actor, userId)`.

- [ ] **Step 1: Test thất bại**

```java
@Test void inviteNewUserAndAccept()     // owner mời b@x -> url; peek -> existingUser false; accept {displayName, password} -> token đăng nhập được, GET /api/me workspace đúng
@Test void inviteExistingUserNeedsPassword() // b đã có tài khoản ở workspace khác -> accept sai mật khẩu 401, đúng -> có 2 workspace
@Test void tokenStoredHashedAndSingleUse()   // DB không chứa token gốc; accept lần 2 -> 410; hai accept song song -> đúng 1 thành công
@Test void expiredInviteIs410()
@Test void onlyOwnerManagesMembers()    // member gọi POST invites -> 403 đúng thông điệp
@Test void lastOwnerProtected()         // owner duy nhất PATCH role member chính mình -> 409; DELETE chính mình -> 409
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat(backend): invites and member management`.

---

### Task 2: Phân quyền và nhiều workspace (Spring)

**Files:** Create `backend/.../workspace/{Permissions.java, WorkspaceController.java}`; Modify `CurrentUser.java` (đọc `X-Workspace-Id`, 403 nếu không phải thành viên), các controller agent/connection/approval/task (gọi `Permissions`), `SeedData.java` (tách `seedAgents(ws)` dùng lại khi tạo workspace); Test `PermissionsApiTest.java`, `WorkspaceApiTest.java`.

**Interfaces:**
- Produces: `Permissions.require(CurrentUser u, Action a)`, `Action` ∈ {`MANAGE_AGENTS`, `MANAGE_CONNECTIONS`, `MANAGE_MEMBERS`, `CANCEL_ANY_TASK`}; `Permissions.canDecide(u, approval) -> boolean` (owner, hoặc người tạo task gốc của chuỗi cha-con).
- Produces: `POST /api/workspaces`, `GET /api/workspaces`; `/api/me` thêm `workspaces`.

- [ ] **Step 1: Test thất bại**

```java
@Test void memberCannotEditAgents()      // PUT /api/agents/coding bằng member -> 403
@Test void memberDecidesOnlyOwnApprovals() // approval của task owner -> 403; task member tạo (kể cả task con) -> 200
@Test void memberCancelsOnlyOwnTasks()
@Test void workspaceHeaderSelects()      // tạo workspace 2 -> X-Workspace-Id ws2 -> GET /api/agents trả agent của ws2 (3 agent seed)
@Test void notMemberOfWorkspaceIs403()
@Test void removedMemberLosesAccess()    // owner xoá B -> request kế của B -> 403
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat(backend): roles, permissions and multiple workspaces`.

---

### Task 3: Web: nhận lời mời, thành viên, chọn workspace

**Files:** Create `web/src/Invite.tsx`, `web/src/Members.tsx`; Modify `web/src/App.tsx` (định tuyến hash `#/invite/<token>`, ô chọn workspace), `web/src/api.ts` (gắn `X-Workspace-Id`, `?workspace=` cho WS, 403 → thông báo); Test `web/src/api.test.ts`, `web/src/invite.test.ts`.

- [ ] **Step 1: Test thất bại**

```ts
test("requests carry X-Workspace-Id from localStorage", ...)
test("events url carries workspace", ...)
test("invite route parses token from hash", ...)
test("403 shows permission message without logging out", ...)
```

- [ ] **Step 2–4:** FAIL → cài đặt (ẩn nút Sửa/Kết nối/Thành viên với member) → PASS. **Step 5:** Commit `feat(web): invites, members and workspace switcher`.

---

### Task 4: Hiện diện người dùng (Spring + web)

**Files:** Modify `backend/.../event/EventHub.java` (`handleTextMessage` cho `PRESENCE`, giới hạn 10/s, đếm phiên theo user, `USER_LEFT`, `SNAPSHOT.users`); Create `web/src/presence.ts`, `web/src/OtherUsers.tsx`; Modify `web/src/Scene.tsx` (gửi presence khi người chơi di chuyển, 10 Hz); Test `PresenceTest.java`, `web/src/presence.test.ts`.

**Interfaces:**
- Produces (web): `throttle10Hz(send)`, `interpolate(prev, next, t)`; component `<OtherUsers users={...} />`.

- [ ] **Step 1: Test thất bại**

```java
@Test void presenceReachesOthersNotSelf()   // A gửi PRESENCE -> B nhận USER_PRESENCE có displayName; A không nhận
@Test void presenceRateLimited()            // A gửi 50 tin trong 1 s -> B nhận ≤ 10
@Test void userLeftAfterLastTab()           // A mở 2 phiên, đóng 1 -> không USER_LEFT; đóng nốt -> USER_LEFT
@Test void snapshotListsPresentUsers()
@Test void presenceIsolatedByWorkspace()
```

```ts
test("throttle sends at most 10 per second", ...)
test("interpolate reaches target in 100 ms", ...)
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat: user presence in the office`.

---

### Task 5: Fan-out qua Postgres LISTEN/NOTIFY + nghiệm thu

**Files:** Create `backend/.../event/PgNotifier.java` (gửi `NOTIFY`), `PgListener.java` (luồng nền `LISTEN`, nối lại); Modify `EventHub.java` (publish → lưu + `NOTIFY`; nhận từ listener → gửi phiên cục bộ), `docker-compose.yml` (profile `scale`: `caddy` round-robin tới `backend`); Test `MultiInstanceFanoutTest.java`.

**Interfaces:**
- Produces: `PgNotifier.notify(String channel, String json)`; `PgListener` gọi `EventHub.deliver(UUID ws, String eventId)` / `deliverPresence(String json)`.

- [ ] **Step 1: Test thất bại**

```java
@Test void eventFromInstanceAReachesClientOnInstanceB() // 2 SpringApplication cùng container Postgres, client WS nối B, sự kiện tạo ở A -> client nhận trong 2 s
@Test void presenceCrossesInstances()
@Test void listenerReconnects()        // pg_terminate_backend kết nối LISTEN -> trong 5 s sự kiện mới vẫn tới
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS.
- [ ] **Step 5: Nghiệm thu** spec §1–4 (hai trình duyệt, `docker compose --profile scale up --scale backend=2`).
- [ ] **Step 6:** Commit `feat(backend): multi-instance fan-out via LISTEN/NOTIFY`.
