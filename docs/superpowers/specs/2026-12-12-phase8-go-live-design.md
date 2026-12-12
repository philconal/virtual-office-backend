# Spec phase 8: Chạy thật

Ngày: 2026-12-12 · Phụ thuộc: phase 4–7 · Trạng thái: chờ duyệt

## Mục tiêu

Đưa Virtual Office lên một URL HTTPS công khai, chi phí model có giới hạn, có CI, sao lưu, theo dõi sức khoẻ và tài
liệu vận hành. Đây là phase đầu tiên phát sinh chi phí: một VPS, một tên miền, và tiền API Claude theo hạn mức.

## Phạm vi và thiết kế

**1. CI** (`.github/workflows/ci.yml`, chạy mỗi khi push hoặc mở PR)
- Ba job song song:
  - `backend`: `mvn -B verify`, có sẵn Docker cho Testcontainers;
  - `worker`: `uv sync && uv run pytest`;
  - `web`: `npm ci && npm test && npm run build`.
- Job `images` chỉ chạy trên `main` sau khi cả ba job xanh: build và push 3 image `ghcr.io/philconal/virtual-office-{backend,worker,web}:<sha>` cùng tag `latest`.
- Bật bảo vệ nhánh `main`: bắt buộc CI xanh mới được merge. Bạn bật trong GitHub settings; plan có ghi hướng dẫn.

**2. Key Claude theo workspace**
- Connection `kind = 'anthropic'`, dùng lại bảng `connections` và cách mã hoá của phase 4:
  - `POST /api/connections {kind:"anthropic", name, token}`;
  - kiểm tra key bằng `GET https://api.anthropic.com/v1/models`;
  - chỉ owner được thêm.
- Claim trả key của workspace khi agent dùng model `anthropic:*`, nằm trong `connections` dưới khoá đặc biệt `"anthropic"`.
- Worker ưu tiên key của workspace; chỉ khi `ALLOW_ENV_ANTHROPIC_KEY=true` (dev) mới dùng `ANTHROPIC_API_KEY` từ env.
- Agent dùng model anthropic mà workspace chưa có key: task thất bại với lỗi "Workspace chưa có API key Anthropic".

**3. Hạn mức chi phí**
- Worker gửi `usage` trong payload của `TASK_COMPLETED` và `TASK_FAILED`: `{model, inputTokens, outputTokens, cacheReadTokens}`, cộng dồn từ `usage_metadata` của các AIMessage.
- Spring lưu vào bảng `usage_records(execution_id, workspace_id, model, input_tokens, output_tokens, cache_read_tokens, cost_usd numeric(10,4), created_at)`.
  `cost_usd` tính theo bảng giá trong `application.yml` (`app.pricing.<model>.input|output|cacheRead` USD/MTok). Model không có giá thì tính 0 và log cảnh báo. Ollama và `demo` luôn bằng 0.
- `workspaces.monthly_budget_usd numeric(10,2)` mặc định 20. Tổng chi tháng hiện tại ≥ hạn mức thì:
  - claim bỏ qua các task dùng model anthropic của workspace đó; task vẫn `queued`, không bị huỷ;
  - phát `BUDGET_EXCEEDED {spentUsd, budgetUsd}` một lần mỗi ngày.
- `GET /api/usage?month=YYYY-MM` trả tổng tiền và chi tiết theo agent và model. Owner sửa hạn mức qua `PATCH /api/workspaces/{id} {monthlyBudgetUsd}`.
- Web: mục "Chi phí" trong thanh bên có thanh tiến độ, và banner khi vượt hạn mức.

**4. Bảo mật**
- Giới hạn số lần đăng nhập và nhận lời mời: 10 lần mỗi 15 phút cho mỗi IP và mỗi email; vượt thì trả 429. Đếm trong bộ nhớ (ponytail: đủ cho 1 instance proxy; khi cần thì dời sang Postgres).
- Header bảo mật do Caddy đặt:
  - CSP: `default-src 'self'`, `connect-src 'self' wss:`, `img-src 'self' data: blob:`, `worker-src 'self' blob:`;
  - HSTS, `X-Content-Type-Options`, `Referrer-Policy`.
- Spring chỉ nghe trong mạng nội bộ Compose. `/internal/*` bị chặn ở Caddy (trả 404 từ bên ngoài).
- Phụ thuộc: Dependabot hằng tuần cho Maven, uv, npm, GitHub Actions và Docker.
- `.env` trên server có quyền 600. README có danh sách secret cần xoay vòng và cách làm.

**5. Tối ưu 3D**
- Texture KTX2 (Basis UASTC cho normal map, ETC1S cho phần còn lại). Bước `blender/compress_kit.sh` dùng `gltf-transform` (npx, chỉ cần lúc build) để tạo `*.ktx2.glb` bên cạnh bản gốc.
  Web dùng `KTX2Loader` của three cùng transcoder copy vào `public/basis/`.
- Ngân sách: tổng tải ban đầu ≤ 8 MB (gzip); thời gian từ lúc mở tới khung hình đầu tiên ≤ 4 giây trên mạng 50 Mbps; ≥ 50 fps ở 1440p trên M-series và ≥ 30 fps trên laptop iGPU.
- Thiếu ngân sách thì cắt theo thứ tự: tắt bóng của đồ nhỏ → instancing cho ghế và bàn → giảm độ phân giải texture xuống 1K.

**6. Triển khai**
- Một VPS Linux bất kỳ có Docker, khuyến nghị 2 vCPU / 4 GB.
  Ollama không chạy trên VPS; production dùng Claude, còn agent `demo` dùng cho bản thử.
- `deploy/docker-compose.prod.yml`:
  - dùng image GHCR;
  - `caddy` phục vụ file tĩnh của web, proxy `/api` và `/ws` tới backend, tự cấp HTTPS bằng Let's Encrypt cho `DOMAIN`;
  - `postgres` có volume riêng.
- `deploy/deploy.sh <sha>`: `docker compose pull && up -d`, chờ `/actuator/health` xanh, nếu không thì rollback về sha trước (lưu ở `deploy/.current`).
- Migration Flyway chạy khi backend khởi động. Mọi migration từ phase này trở đi phải tương thích ngược một phiên bản: chỉ thêm cột hoặc bảng, đổi tên phải làm qua 2 lần deploy.

**7. Sao lưu và theo dõi**
- Service `backup`: `pg_dump -Fc` mỗi ngày lúc 03:00 vào `/backups`, giữ 7 bản ngày và 4 bản tuần. Tuỳ chọn đẩy lên S3-compatible nếu có `BACKUP_S3_URL`.
- `deploy/restore.sh <file>` và một lần diễn tập khôi phục có ghi lại kết quả.
- Spring Actuator `health` (gồm DB) công khai; `metrics` và `prometheus` chỉ trong mạng nội bộ.
- Worker ghi log JSON. Mọi dịch vụ dùng `restart: unless-stopped`.
- Kiểm tra từ bên ngoài: một uptime checker miễn phí (bạn tự chọn) ping `/actuator/health` 5 phút một lần.
- `docs/runbook.md`:
  - deploy và rollback;
  - xoay vòng secret;
  - khôi phục DB;
  - worker treo, hàng đợi kẹt (SQL kiểm tra);
  - vượt hạn mức;
  - Let's Encrypt lỗi.

## Tiêu chí nghiệm thu

1. Push lên `main` thì CI xanh, image lên GHCR, `deploy.sh` đưa bản mới lên VPS. Cố tình deploy một bản backend hỏng thì hệ thống tự rollback.
2. `https://<domain>` đạt hạng A trên SSL Labs. Gọi `/internal/executions/claim` từ ngoài nhận 404. Đăng nhập sai 11 lần nhận 429.
3. Workspace có key Anthropic chạy task thật, `usage_records` có chi phí. Đặt hạn mức 0.01 USD thì task anthropic tiếp theo nằm chờ và web hiện banner.
4. Đo được ngân sách 3D ở mục 5 (ghi số vào PR).
5. Bản sao lưu đêm trước khôi phục được vào một Postgres trống, kèm lời mời và tài khoản.
6. Hai người thật dùng song song trong 1 giờ không gặp lỗi: hoàn thành định nghĩa "MVP chạy thật" trong `2026-12-12-roadmap.md`.
