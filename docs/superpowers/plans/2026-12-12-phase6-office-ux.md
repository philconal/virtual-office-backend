# Phase 6: Hoàn thiện văn phòng 3D Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Lịch sử bền vững, huỷ task, dòng thời gian, minimap, avatar robot và màu áo, đi bộ có tìm đường — văn phòng đúng bản thiết kế.

**Architecture:** Spring thêm API đọc sự kiện và huỷ (cờ `cancel_requested` trả qua heartbeat). Worker huỷ coroutine. Blender dựng `CH_Robot` trên cùng skeleton và nhập clip đi bộ từ UAL. Web thêm panel 3 tab, timeline, minimap SVG, lưới tìm đường A* dựng từ `layout.json` + `info.json`.

**Tech Stack:** Spring Boot 4.2, Python worker, Blender 5.3 bpy, React 19 + R3F + drei (không thêm npm dependency).

**Spec:** `docs/superpowers/specs/2026-12-12-phase6-office-ux-design.md`

## Global Constraints

- Sự kiện mới: `TASK_CANCELLED {}`. Trạng thái mới: `cancelled`.
- Heartbeat: 204 bình thường, 200 `{cancel:true}` khi có yêu cầu huỷ; ép huỷ sau 60 s.
- Lưới 0.25 m, nới vật cản 0.25 m, A* 8 hướng, tốc độ đi 1.2 m/s.
- Clip mới trong GLB avatar: `Walk`, `Run` (chỉ khi có UAL); tên clip cũ giữ nguyên.
- Nhánh `feat/phase6-office-ux`; commit theo task, có dòng Co-Authored-By.

## Review Focus

1. Huỷ đúng lúc worker gửi `TASK_COMPLETED`: chỉ một trạng thái cuối thắng (cập nhật có điều kiện `WHERE status IN (...)`), không ghi đè (test ở Task 2).
2. Agent không tìm được đường (ghế bị chặn do sửa layout): đứng tại chỗ gần nhất và log cảnh báo, không treo vòng lặp (test ở Task 5).
3. Workspace có hàng nghìn sự kiện: `/api/events` và `/api/tasks/{id}/events` phân trang, panel không tải tất cả một lúc (test ở Task 1).
4. Thiếu thư viện UAL: build vẫn xanh, web dùng chế độ trượt mà không lỗi clip `Walk` (test ở Task 4 và Task 5).
5. Hai agent cùng hướng tới một lối hẹp: chấp nhận đi xuyên qua nhau (không có tránh nhau động) — ghi rõ trong README, không phải lỗi.

---

### Task 1: API sự kiện và panel agent 3 tab

**Files:** Create `backend/.../event/EventQueries.java`, `EventController.java`; Test `EventQueriesApiTest.java`; Create `web/src/AgentPanel.tsx`, `web/src/history.ts`; Modify `web/src/App.tsx`, `web/src/api.ts`; Test `web/src/history.test.ts`.

**Interfaces:**
- Produces: `GET /api/tasks/{id}/events?children=` → `List<OfficeEvent>`; `GET /api/events?limit=&before=` (limit ≤ 200); `GET /api/tasks?agent=&before=`.
- Produces (web): `logFromEvents(events: OfficeEvent[]): LogEntry[]` (dùng lại `entry()` của `officeState`), `chatFromTasks(tasks): ChatItem[]`.

- [ ] **Step 1: Test thất bại**

```java
@Test void taskEventsInOrder()          // claim + 3 sự kiện worker -> /events trả 5 theo thứ tự, kể cả TASK_STARTED
@Test void childEventsOnRequest()       // task con -> children=true gộp vào, false thì không
@Test void workspaceFeedPaginates()     // 250 sự kiện -> limit 200; before=<ts cuối> trả 50 còn lại; gồm cả AGENT_CREATED
@Test void foreignTaskIs404()
```

```ts
test("logFromEvents rebuilds the live log", ...)
test("chatFromTasks pairs input with result", ...)
```

- [ ] **Step 2–4:** FAIL → cài đặt (panel: tab Công việc/Chat/Lịch sử; mở panel thì tải `/events` của task đang chạy) → PASS.
- [ ] **Step 5:** Commit `feat: persistent task history and three-tab agent panel`.

---

### Task 2: Huỷ task (Spring + worker + web)

**Files:** Create `db/migration/V4__cancel.sql`; Modify `backend/.../task/Tasks.java` (+`cancel`), `TaskController.java`, `ExecutionQueue.java` (heartbeat trả cờ, sweeper ép huỷ 60 s, cập nhật trạng thái cuối có điều kiện), `Approvals.java`; `agent-runtime/.../backend.py` (heartbeat trả `cancel`), `worker.py` (huỷ task asyncio, gửi `TASK_CANCELLED`); web nút Huỷ + reducer `TASK_CANCELLED`. Tests `CancelApiTest.java`, `tests/test_cancel.py`, `web/src/officeState.test.ts`.

- [ ] **Step 1: Test thất bại**

```java
@Test void cancelQueued()                 // -> cancelled ngay, TASK_CANCELLED, agent không đổi
@Test void cancelWaitingRejectsApproval() // approval -> rejected "task cancelled"
@Test void cancelRunningViaHeartbeat()    // cancel -> heartbeat trả {cancel:true}; worker gửi TASK_CANCELLED -> task cancelled, agent idle
@Test void forcedAfterSixtySeconds()      // cancel_requested, claimed_at cũ 61 s -> sweep -> cancelled
@Test void cancelCascadesToChildren()
@Test void completeAndCancelRace()        // TASK_COMPLETED rồi cancel -> 409; cancel rồi TASK_COMPLETED -> worker nhận 409, task vẫn cancelled
@Test void finishedTaskIs409()
```

```python
async def test_cancel_flag_stops_run()    # heartbeat trả cancel -> coroutine bị huỷ, gửi TASK_CANCELLED, khe chạy được trả
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat: cancel tasks across Spring, worker and web`.

---

### Task 3: Dòng thời gian, minimap, thẻ tên, nhãn khu vực (web)

**Files:** Create `web/src/Timeline.tsx`, `web/src/Minimap.tsx`, `web/src/minimap.ts`; Modify `web/src/Scene.tsx` (thẻ tên có chấm trạng thái, nhãn zone bằng drei `<Html>`/`<Text>`), `web/src/App.tsx`; Test `web/src/minimap.test.ts`.

**Interfaces:**
- Produces: `toMinimap(p: [x, z], bounds) -> [px, py]` và ngược lại `fromMinimap`; `bounds` lấy từ hợp của `zones`.

- [ ] **Step 1: Test thất bại**

```ts
test("toMinimap and fromMinimap round-trip", ...)
test("minimap bounds cover all zones", ...)
test("timeline item text per event type", ...)   // AGENT_TOOL_STARTED -> "🔧 coding · read_file"
```

- [ ] **Step 2–4:** FAIL → cài đặt (bấm minimap gọi `walkTo` của người chơi) → PASS. **Step 5:** Commit `feat(web): timeline, minimap, nametags and zone labels`.

---

### Task 4: `CH_Robot`, màu áo, clip đi bộ (Blender + web)

**Files:** Modify `blender/build_office.py` (+`build_robot(col)`, +`import_walk_clips(arm)`), `blender/package_kit.py` (NAMES/SOURCES cho `CH_Robot`); `web/src/Scene.tsx` (chọn GLB theo `avatar`, clone vật liệu áo theo `avatarColor`); Test: assert trong `build_office.py` + `web/src/avatar.test.ts`.

**Interfaces:**
- Produces: `CH_Robot.glb` có skin `Agent_Armature`-tương thích và đủ clip `Idle`, `Sit_Idle`, `Sit_Typing` (+`Walk`, `Run` nếu có UAL); `layout`/kit không đổi định dạng.
- Produces (web): `avatarUrl(agent) -> string`, `tintShirt(scene, color)`.

- [ ] **Step 1: Kiểm tra thất bại** — thêm assert vào cuối `main()`: `CH_Robot` tồn tại trong `report`, GLB có ≥ 3 animation (đọc JSON chunk như bước kiểm tra phase trước); khi thư mục `assets/characters/ual/` có mặt, `CH_Agent` và `CH_Robot` có thêm `Walk`. Web: `avatarUrl({avatar:"robot"})` → `/items/CH_Robot/CH_Robot.glb`; `tintShirt` chỉ đổi vật liệu tên `MI_ShirtOxford` và không đụng bản gốc của cache GLTF.
- [ ] **Step 2:** chạy `blender -b -P blender/build_office.py` → FAIL ở assert; `npm test` → FAIL.
- [ ] **Step 3:** Cài đặt robot: mỗi khối (`Head`, `Torso`, `UpperArm_l`, …) là mesh bo tròn (`soft_box`/`cyl` có sẵn) đặt theo `head_local`/`tail_local` của xương, vertex group duy nhất bằng tên xương, modifier Armature trỏ `Agent_Armature` dùng chung (copy armature + actions). Clip UAL: nhập FBX/GLB của UAL, đổi tên action, gỡ chuyển động gốc theo trục ngang (in-place).
- [ ] **Step 4:** build + package + `npm test` → PASS; render thumbnail kiểm bằng mắt.
- [ ] **Step 5:** Commit `feat: robot avatar, shirt colors, walk clips`.

---

### Task 5: Tìm đường và đi bộ (web) + nghiệm thu

**Files:** Create `web/src/navgrid.ts`; Modify `web/src/Scene.tsx` (agent đi theo đường, clip `Walk` nếu có, ngược lại trượt), `README.md`; Test `web/src/navgrid.test.ts`.

**Interfaces:**
- Produces: `buildGrid(layout, items: Record<string, {size_m}>, cell = 0.25, inflate = 0.25): Grid`; `findPath(grid, from: [x,z], to: [x,z], allow?: [x,z][]): [x,z][] | null` (A* 8 hướng + rút gọn theo nhìn thẳng); `nearestFree(grid, p) -> [x,z]`.

- [ ] **Step 1: Test thất bại**

```ts
test("path from lounge seat to workspace seat avoids walls and desks", ...) // mọi điểm trên đường (lấy mẫu 5 cm) nằm ô trống
test("path into the meeting room goes through the door gap", ...)
test("unreachable target returns null and nearestFree gives a free cell", ...)
test("simplified path has fewer points than raw A*", ...)
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS.
- [ ] **Step 5: Nghiệm thu** spec §1–6 (đo fps bằng Chrome Performance, ghi số vào PR).
- [ ] **Step 6:** Commit `feat(web): pathfinding and walking agents`.
