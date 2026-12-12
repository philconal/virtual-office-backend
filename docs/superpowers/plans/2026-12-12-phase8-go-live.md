# Phase 8: Chạy thật Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** CI/CD, key Claude theo workspace, hạn mức chi phí, bảo mật biên, texture KTX2, triển khai VPS có rollback, sao lưu và runbook — đạt "MVP chạy thật".

**Architecture:** GitHub Actions test và đẩy image lên GHCR; VPS chạy `docker-compose.prod.yml` sau Caddy (HTTPS tự động, chặn `/internal`). Key Anthropic là một loại connection; worker báo `usage`, Spring tính tiền và chặn claim khi vượt hạn mức. Postgres sao lưu bằng `pg_dump` hằng ngày.

**Tech Stack:** GitHub Actions, GHCR, Docker Compose, Caddy 2, Spring Boot Actuator, PostgreSQL 17, gltf-transform (KTX2), three `KTX2Loader`.

**Spec:** `docs/superpowers/specs/2026-12-12-phase8-go-live-design.md`

## Global Constraints

- Image: `ghcr.io/philconal/virtual-office-{backend,worker,web}:<sha>` + `latest`.
- Hạn mức mặc định 20 USD/tháng; `BUDGET_EXCEEDED` tối đa một lần/ngày/workspace.
- Giới hạn đăng nhập/nhận lời mời: 10 lần / 15 phút / IP và / email → 429.
- Sao lưu 03:00 hằng ngày, giữ 7 ngày + 4 tuần.
- Ngân sách 3D: ≤ 8 MB tải đầu (gzip), ≤ 4 s tới khung đầu (50 Mbps), ≥ 50 fps 1440p M-series, ≥ 30 fps iGPU.
- Migration từ phase này: chỉ thêm, tương thích ngược một phiên bản.
- Secret chỉ qua env/`.env` (quyền 600), không bao giờ commit; log không in token/key.
- Nhánh `feat/phase8-go-live`; commit theo task, có dòng Co-Authored-By.

## Review Focus

1. Worker chết giữa task anthropic: `usage` của lần chạy dở bị mất — chấp nhận, nhưng lần thử lại vẫn được tính tiền đúng và hạn mức không âm (test ở Task 2).
2. Model mới chưa có trong bảng giá: chi phí 0 + cảnh báo log, không làm task lỗi (test ở Task 2).
3. Hạn mức vượt khi task đang chạy: task đó chạy xong, chỉ các task kế tiếp bị chờ (test ở Task 2).
4. Let's Encrypt chưa cấp được chứng chỉ (DNS chưa trỏ): Caddy vẫn khởi động, runbook có bước xử lý (kiểm tra thủ công ở Task 5).
5. Trình duyệt không hỗ trợ KTX2 transcoder (WebGL1 cũ): web rơi về GLB gốc thay vì trắng màn hình (test ở Task 4).

---

### Task 1: CI và image GHCR

**Files:** Create `.github/workflows/ci.yml`, `.github/dependabot.yml`, `web/Dockerfile` (nếu phase 1–2 chưa tách), kiểm tra `backend/Dockerfile`, `agent-runtime/Dockerfile` build được từ CI; Modify `README.md` (badge, hướng dẫn bật branch protection).

- [ ] **Step 1:** Viết workflow: job `backend` (`actions/setup-java@v5` temurin 21, `mvn -B verify`), `worker` (`astral-sh/setup-uv`, `uv sync --frozen`, `uv run pytest`), `web` (`actions/setup-node` 24, `npm ci`, `npm test`, `npm run build`); job `images` `needs` cả ba, `if: github.ref == 'refs/heads/main'`, `docker/login-action` với `GITHUB_TOKEN` (`permissions: packages: write`), `docker/build-push-action` cho 3 image.
- [ ] **Step 2:** Đẩy nhánh, mở PR nháp → cả 3 job xanh (ghi link run vào PR). Cố tình làm hỏng 1 test → job tương ứng đỏ; hoàn tác.
- [ ] **Step 3:** Dependabot cho `maven` (/backend), `uv` (/agent-runtime), `npm` (/web), `github-actions` (/), `docker` (/) hằng tuần.
- [ ] **Step 4:** Commit `ci: test all services and publish images to GHCR`.

---

### Task 2: Key Anthropic theo workspace, ghi nhận usage, hạn mức

**Files:** Create `db/migration/V6__usage_budget.sql` (`usage_records`, `workspaces.monthly_budget_usd`, CHECK `connections.kind` thêm `anthropic`), `backend/.../usage/{Pricing.java, Usage.java, UsageController.java}`; Modify `Connections.java` (+kind anthropic, `AnthropicGateway.verify(key)`), `ExecutionQueue.java` (claim: bỏ qua task anthropic của workspace vượt hạn mức; trả key dưới `connections["anthropic"]`), `InternalController.java` (đọc `usage` khi TASK_COMPLETED/FAILED), `WorkspaceController.java` (PATCH budget); `agent-runtime/.../agent.py` (key từ claim, `ALLOW_ENV_ANTHROPIC_KEY`), `execute.py` (cộng `usage_metadata`); web mục Chi phí + banner. Tests `UsageBudgetApiTest.java`, `tests/test_usage.py`, `web/src/usage.test.ts`.

**Interfaces:**
- Produces: `Pricing.cost(String model, long in, long out, long cacheRead) -> BigDecimal` (từ `app.pricing`); `Usage.record(executionId, ws, UsagePayload)`, `Usage.spentThisMonth(ws) -> BigDecimal`, `Usage.report(ws, YearMonth) -> UsageReport(totalUsd, byAgent, byModel)`.
- Produces (worker): payload `TASK_COMPLETED/FAILED.usage = {model, inputTokens, outputTokens, cacheReadTokens}`.

- [ ] **Step 1: Test thất bại**

```java
@Test void anthropicConnectionVerified()      // gateway stub ok -> 201; sai -> 400 "API key Anthropic không hợp lệ"; member -> 403
@Test void claimCarriesWorkspaceKey()         // agent model anthropic:* -> claim.connections.anthropic.token đúng
@Test void missingKeyFailsTask()              // không có connection anthropic -> task failed "Workspace chưa có API key Anthropic"
@Test void usageRecordedWithCost()            // TASK_COMPLETED usage 1M in/1M out, giá cấu hình 3/15 -> cost_usd 18.0000
@Test void unknownModelCostsZero()
@Test void overBudgetLeavesTasksQueued()      // spent ≥ budget -> claim bỏ qua task anthropic (204), task ollama vẫn claim được; BUDGET_EXCEEDED 1 lần/ngày
@Test void runningTaskFinishesWhenBudgetHit() // vượt hạn mức giữa chừng -> TASK_COMPLETED vẫn được nhận và ghi usage
@Test void usageReportByAgentAndModel()
```

```python
async def test_usage_summed_from_ai_messages()   # 2 AIMessage usage_metadata -> TASK_COMPLETED.usage cộng đúng
def test_env_key_only_when_allowed()             # không có key claim + ALLOW_ENV_ANTHROPIC_KEY unset -> ConfigError
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS. **Step 5:** Commit `feat: per-workspace Anthropic keys, usage tracking and monthly budget`.

---

### Task 3: Bảo mật biên

**Files:** Create `backend/.../auth/LoginRateLimiter.java`; Modify `AuthController.java`, `InviteController.java`; Create `deploy/Caddyfile`; Test `RateLimitTest.java`.

**Interfaces:**
- Produces: `LoginRateLimiter.check(String ip, String email)` ném `ResponseStatusException(429)`; cửa sổ trượt 15 phút, 10 lần, đếm cả thành công lẫn thất bại; IP lấy từ `X-Forwarded-For` chỉ khi request đến từ proxy tin cậy (`app.trusted-proxies`).

- [ ] **Step 1: Test thất bại**

```java
@Test void eleventhLoginIs429()            // 10 lần sai -> 401; lần 11 -> 429 (kể cả mật khẩu đúng)
@Test void limitPerEmailAcrossIps()        // 11 IP khác nhau cùng email -> lần 11 429
@Test void spoofedForwardedForIgnored()    // X-Forwarded-For từ nguồn không tin cậy -> vẫn đếm theo remoteAddr
```

- [ ] **Step 2–4:** FAIL → cài đặt → PASS.
- [ ] **Step 5:** `Caddyfile`: `{$DOMAIN}`; `handle /internal/* { respond 404 }`; `reverse_proxy /api/* /ws backend:8080`; `file_server` cho web; header CSP/HSTS/nosniff/Referrer-Policy theo spec; `encode zstd gzip`.
- [ ] **Step 6:** Commit `feat: login rate limiting and Caddy edge config`.

---

### Task 4: Texture KTX2 và ngân sách 3D

**Files:** Create `blender/compress_kit.sh`; Modify `blender/package_kit.py` (manifest ghi `glb_ktx2` khi có), `web/src/Scene.tsx` (`useGLTF` với `KTX2Loader` + fallback), `web/public/basis/` (copy transcoder từ `three/examples/jsm/libs/basis/` lúc build qua script `postinstall` hoặc `vite-plugin-static-copy` — chọn script, không thêm dependency); Test `web/src/assets.test.ts`.

**Interfaces:**
- Produces: `assetUrl(item, ktx2Supported: boolean) -> string` (ưu tiên `glb_ktx2`); `detectKtx2(renderer) -> boolean`.

- [ ] **Step 1: Test thất bại**

```ts
test("prefers ktx2 glb when supported", ...)
test("falls back to original glb when transcoder unsupported", ...)
```

- [ ] **Step 2:** `compress_kit.sh`: với mỗi `out/kit/items/*/*.glb` chạy `npx -y @gltf-transform/cli uastc` cho slot normal, `etc1s` cho phần còn lại, ghi `<id>.ktx2.glb`; in tổng dung lượng trước/sau.
- [ ] **Step 3–4:** cài đặt → `npm test` PASS; `npm run build` rồi đo: tổng tải đầu (DevTools Network, gzip), thời gian tới khung đầu (throttle 50 Mbps), fps (Performance) — áp thứ tự cắt giảm của spec nếu thiếu.
- [ ] **Step 5:** Commit `perf: KTX2 textures with fallback and 3D budget`.

---

### Task 5: Triển khai, sao lưu, theo dõi, runbook và nghiệm thu

**Files:** Create `deploy/docker-compose.prod.yml`, `deploy/deploy.sh`, `deploy/restore.sh`, `deploy/backup.sh`, `deploy/.env.example`, `docs/runbook.md`; Modify `backend/pom.xml` (+`spring-boot-starter-actuator`), `application.yml` (`management.endpoints.web.exposure.include=health,metrics,prometheus`, health công khai, còn lại chỉ nội bộ qua Caddy chặn `/actuator/*` trừ `/actuator/health`), worker log JSON; Test `ActuatorTest.java`.

- [ ] **Step 1: Test thất bại** — `ActuatorTest`: `/actuator/health` → 200 `{"status":"UP"}` có thành phần `db`; không cần JWT.
- [ ] **Step 2–3:** cài đặt → PASS.
- [ ] **Step 4:** `docker-compose.prod.yml`: `caddy` (ports 80/443, volume `caddy_data`), `backend`, `worker` (không mount repo; `WORKSPACE_ROOT` volume trống), `postgres` (volume `pgdata`), `backup` (image `postgres:17-alpine`, vòng lặp `backup.sh` lúc 03:00, giữ 7 ngày + 4 tuần, tuỳ chọn `BACKUP_S3_URL`); mọi service `restart: unless-stopped`, image theo `${TAG}`.
- [ ] **Step 5:** `deploy.sh <sha>`: ghi sha cũ, `TAG=<sha> docker compose pull && up -d`, chờ health tối đa 120 s, lỗi thì `TAG=<cũ> up -d` và thoát mã 1. `restore.sh <file>`: dừng backend/worker, `pg_restore --clean`, khởi động lại.
- [ ] **Step 6:** `docs/runbook.md` đủ các mục spec §7.
- [ ] **Step 7: Nghiệm thu** spec §1–6 trên VPS thật (bạn cung cấp VPS + tên miền + key Anthropic). Ghi kết quả từng mục, gồm cả lần rollback cố ý và diễn tập khôi phục, vào PR.
- [ ] **Step 8:** Commit `feat(deploy): production compose, deploy with rollback, backups, runbook`.
