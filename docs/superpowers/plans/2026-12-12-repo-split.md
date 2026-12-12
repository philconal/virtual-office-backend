# Plan: tách Virtual Office thành repo FE, BE, 3D, mỗi phần deploy riêng

Ngày: 2026-12-12 · Phụ thuộc: phase 6–8 đã merge vào `main` · Trạng thái: chờ duyệt

> **Cập nhật (đã làm, khác plan):** không giữ repo hạ tầng. Chỉ còn 2 thứ deploy, độc lập hẳn (máy, compose, TLS riêng):
> `virtual-office-backend` (Postgres, backup, backend, worker, edge Caddy cho domain API, phục vụ cả kit ở `/kit`; giữ
> `docs/`) và `virtual-office-web` (Caddy trong image phục vụ SPA + TLS cho domain web, gọi API khác origin qua
> `VITE_API_URL`, backend bật CORS bằng `APP_CORS_ORIGINS`). `virtual-office-kit` chỉ test và đẩy image artifact
> `vo-kit` (`/srv/kit`), backend chép vào image của mình lúc build. Image đổi tên `ghcr.io/philconal/vo-*`. Monorepo
> `virtual-office` lưu trữ. Cách chạy thật: `docs/runbook.md`. Phần dưới là plan gốc.

## Kết luận

Làm theo 2 bước, theo thứ tự này:

1. **Tách deploy trước, ngay trong monorepo** (Bước A). Mỗi service có tag và job CI/CD riêng, chỉ chạy khi thư mục của nó đổi.
   Xong bước này là đã "deploy riêng", và mỗi phần tự chạy được, không phụ thuộc nhau lúc build.
2. **Tách repo sau** (Bước B): dùng `git filter-repo` để giữ lịch sử. Lúc này chỉ còn việc chuyển thư mục và chép workflow.

Đảo thứ tự (tách repo trước) thì phải gỡ 3 chỗ dính nhau ở 3 repo cùng lúc, trong khi prod đang chạy:
web build chép bộ 3D vào image, Caddy (TLS) nằm chung image với web, và `deploy.sh` dùng chung một `TAG`.

**Không tách khi phase 6, 7, 8 còn mở.** Hiện có 4 nhánh feature đang review (p5–p8). Tách repo lúc này buộc phải
port từng nhánh sang repo mới bằng tay.

## Repo đích

| Repo | Nội dung | Image | Deploy khi |
|---|---|---|---|
| `virtual-office-web` (FE) | `web/` | `virtual-office-web` (file tĩnh, Caddy nội bộ :80) | đổi code web |
| `virtual-office-backend` (BE) | `backend/` (Spring) + `agent-runtime/` (worker Python) | `virtual-office-backend`, `virtual-office-worker` | mỗi image chỉ build khi thư mục của nó đổi |
| `virtual-office-kit` (3D) | `blender/` (script, assets CC0, `out/kit`) | `virtual-office-kit` (file tĩnh, Caddy nội bộ :80) | đổi kit |
| `virtual-office` (giữ tên, thành repo hạ tầng) | `deploy/` (compose prod, Caddy biên, deploy/backup/restore), `docs/`, compose dev | `caddy:2` chính thức + Caddyfile mount | đổi Caddyfile/compose |

- Worker ở chung repo với backend: hai bên dính nhau qua hợp đồng `/internal/*` và dùng chung Postgres (schema
  `langgraph`). Đổi API nội bộ thường phải sửa cả hai cùng một PR. Vẫn là 2 image, deploy riêng.
  Tách thành repo thứ 4 khi có người chỉ làm worker.
- Repo hạ tầng vẫn cần có: compose prod, Caddy biên, backup không thuộc riêng FE, BE hay 3D. Giữ luôn repo
  `virtual-office` hiện tại cho vai trò này để không mất lịch sử, issue, PR, docs và đường dẫn GitHub.

## Kiến trúc chạy sau khi tách

```
Internet ──▶ edge (caddy:2, TLS, header bảo mật, chặn /internal/*)     ← repo virtual-office (deploy/)
               ├─ /api/*, /ws, /actuator/health ─▶ backend:8080          ← repo BE
               ├─ /kit/*                         ─▶ kit:80 (file tĩnh)   ← repo 3D
               └─ /*                             ─▶ web:80 (SPA)         ← repo FE
backend ◀── /internal/* ── worker                                        ← repo BE
backend, worker ──▶ postgres (+ backup)                                  ← repo virtual-office
```

Bộ kit chạy cùng domain dưới đường dẫn `/kit/`: không cần CORS, CSP `'self'` giữ nguyên, không tốn thêm chứng chỉ.

## Bước A: deploy riêng trong monorepo

### A1. Tag riêng cho từng service, deploy từng service

- `deploy/.tag` (1 sha) → `deploy/tags.env`: `BACKEND_TAG`, `WORKER_TAG`, `WEB_TAG`, `KIT_TAG`. Compose đọc từng biến.
- `deploy.sh <service> <tag>`:
  1. ghi lại tag cũ;
  2. `docker compose up -d --no-deps <service>`;
  3. chờ health của chính service đó (backend: healthcheck sẵn có; web, kit, worker: healthcheck mới);
  4. lỗi thì dựng lại tag cũ, thoát mã 1.
- Giữ lệnh deploy tất cả (`deploy.sh all <sha>`) cho lần cài đầu và để khôi phục.
- Test: deploy cố ý một tag web hỏng → chỉ web rollback, backend không restart (đo bằng `docker inspect` StartedAt).

### A2. Tách Caddy biên khỏi image web

- `deploy/Caddyfile` thành Caddy biên: chạy image `caddy:2`, mount file Caddyfile, volume `caddy_data` giữ nguyên
  (chứng chỉ không bị cấp lại).
- Image web chỉ còn file tĩnh + một Caddyfile 3 dòng (`file_server`, `try_files {path} /index.html`).
- Lợi ích: deploy web không còn restart TLS cho cả hệ thống.

### A3. Bộ kit 3D thành service riêng dưới `/kit/`

- Web: thay `"/layout.json"`, `"/manifest.json"`, `"/items/..."` bằng `${KIT}/...` với `KIT = import.meta.env.VITE_KIT_URL ?? "/kit"`.
  Bỏ `publicDir: "../blender/out/kit"` và dòng `COPY blender/out/kit` trong `web/Dockerfile`. Image web giảm khoảng 73 MB.
- Dev: Vite proxy `/kit` → server tĩnh của kit (`npx serve blender/out/kit`, sau Bước B là repo anh em), hoặc
  `KIT_DIR` trỏ tới thư mục kit.
- `blender/Dockerfile`: `FROM caddy:2`, chép `out/kit` vào `/srv`, `file_server` với `Cache-Control: max-age=300`.
  Tên file kit không có hash, nên không đặt `immutable`.
- Hợp đồng web ↔ kit: schema `layout.json`/`manifest.json` và id prop (`CH_Agent`, `CH_Robot`, id ghế) **chỉ được
  thêm, không đổi tên hay xoá**, giống luật của giao thức sự kiện. Đổi phá vỡ thì làm qua 2 lần deploy: kit thêm
  trường mới, web chuyển sang dùng, rồi kit mới bỏ trường cũ.

### A4. CI/CD theo đường dẫn

- `on.push.paths` riêng cho từng phần: tách `ci.yml` thành `backend.yml`, `worker.yml`, `web.yml`, `kit.yml`, `edge.yml`.
  Mỗi file gồm test → image → deploy (job `deploy` hiện tại thêm tham số service).
- Job kit không chạy Blender trên CI: `out/kit` đã commit sẵn, CI chỉ đóng gói. Thêm kiểm tra rẻ: `manifest.json`
  parse được, mọi `prop` trong `layout.json` có file `.glb`.
- Mọi job deploy dùng chung `concurrency: production`: deploy xếp hàng, không ghi đè `tags.env` của nhau.

**Nghiệm thu Bước A:** sửa một file CSS → chỉ `web.yml` chạy, chỉ container web đổi. Sửa một GLB → chỉ `kit.yml`.
Sửa một controller → chỉ `backend.yml`. Cả ba lần, `https://<domain>` không mất kết nối WebSocket, trừ lần deploy backend.

## Bước B: tách repo

Làm từng repo một, mỗi repo một PR xoá thư mục tương ứng khỏi monorepo. Thứ tự: kit → web → BE, phần ít dính nhất làm trước.

1. **Tách lịch sử:** `git clone --no-local virtual-office vo-kit && cd vo-kit && git filter-repo --path blender/ --path .github/workflows/kit.yml`,
   rồi chuyển `blender/*` lên gốc repo, sửa đường dẫn trong workflow. Làm tương tự cho web (`web/`) và BE (`backend/`, `agent-runtime/`).
2. **Tạo repo GitHub, push.** Đặt lại secrets/variables deploy cho từng repo: tài khoản cá nhân không có secret cấp
   org, nên phải đặt 3 bản. Muốn đặt một chỗ thì chuyển các repo sang một GitHub Organization.
3. **Quyền package GHCR:** package `virtual-office-web` đang gắn với repo cũ. Vào Package settings → "Manage Actions
   access", thêm repo mới quyền Write. Thiếu bước này thì `GITHUB_TOKEN` của repo mới push image bị 403.
   Giữ nguyên tên image để compose prod không phải đổi.
4. **Deploy từ repo khác:** VPS chỉ cần repo hạ tầng. Job deploy của web, BE, kit SSH vào và chạy
   `deploy/deploy.sh <service> <sha>`, không checkout code của repo mình. Compose và Caddyfile chỉ đổi ở repo hạ tầng.
5. **Dev local:** clone các repo cạnh nhau (`virtual-office/`, `virtual-office-web/`…). Compose dev ở repo hạ tầng
   build từ `../virtual-office-backend` hoặc kéo image `latest`. README gốc ghi lệnh clone cả bộ.
6. **Xoá thư mục** khỏi monorepo, trong PR riêng của từng phần, sau khi repo mới đã deploy thành công một lần.
7. **Board Multica:** thêm repo mới vào project (`multica repo`), task sau này ghi rõ repo.

### Dung lượng kit

- Lịch sử git hiện nặng khoảng 182 MB, phần lớn là `blender/assets` (158 MB) và `blender/out` (102 MB).
  Sau khi tách, repo FE và BE nhẹ hẳn, clone nhanh.
- Repo kit giữ git thường, chưa dùng Git LFS. LFS tính băng thông theo lần tải, mà job CI kéo LFS ở mỗi lần build.
  Chuyển sang LFS khi repo kit vượt khoảng 1 GB, hoặc khi GitHub cảnh báo file lớn hơn 50 MB.

## Rủi ro và cách chặn

| Rủi ro | Chặn bằng |
|---|---|
| FE deploy trước BE (hoặc ngược lại), gọi field chưa có | API và sự kiện WS chỉ thêm; BE tương thích ngược một phiên bản (đã là luật cho migration) |
| Kit đổi schema làm web trắng màn hình | Luật "chỉ thêm" ở A3; web giữ fallback khi thiếu prop (đã có cho KTX2) |
| Worker và backend lệch phiên bản `/internal/*` | Chung repo BE; endpoint nội bộ chỉ thêm; deploy backend trước worker khi có endpoint mới |
| Hai repo deploy cùng lúc, ghi đè `tags.env` | Mỗi lần deploy chỉ sửa đúng một dòng trong `tags.env` (`sed`), và các job dùng chung nhóm concurrency `production` |
| Mất chứng chỉ khi tách Caddy biên | Giữ nguyên tên volume `caddy_data` trong compose |

## Task đề xuất cho board (VIRT)

| Task | Phạm vi | Phụ thuộc |
|---|---|---|
| A1 | Tag riêng cho từng service + `deploy.sh <service> <tag>` + healthcheck web, kit, worker | phase 8 merge |
| A2 | Caddy biên tách khỏi image web | A1 |
| A3 | Kit thành service `/kit/`, web đọc `VITE_KIT_URL` | A2 |
| A4 | Workflow theo đường dẫn + deploy theo service | A1–A3 |
| B1 | Tách repo `virtual-office-kit` | A4 |
| B2 | Tách repo `virtual-office-web` | B1 |
| B3 | Tách repo `virtual-office-backend` (backend + worker) | B2 |
| B4 | Repo `virtual-office` còn hạ tầng: compose dev từ repo anh em, README cả bộ | B3 |

## Docs cần cập nhật

- `README.md` gốc: sơ đồ repo, lệnh clone cả bộ, dev local. Mỗi repo mới có README riêng, phần lấy từ README hiện tại.
- `docs/runbook.md`: deploy và rollback từng service, `tags.env`, quyền package GHCR, secrets ở từng repo.
- `docs/superpowers/specs/2026-12-12-roadmap.md`: thêm dòng "Tách repo" sau phase 8.

## Đã cân nhắc, chưa làm

- **Kit trên CDN hay object storage** (R2/S3) thay cho container: rẻ và nhanh hơn khi có người dùng ở xa, nhưng phải
  có CORS, sửa CSP và quản thêm một nhà cung cấp. Làm khi đo thấy tải kit từ VPS là nút thắt.
- **Sinh type TS từ OpenAPI** để khoá hợp đồng FE ↔ BE: làm khi lệch field gây lỗi thật lần đầu.
- **Kubernetes, Helm hay nhiều VPS:** một VPS với compose vẫn đủ cho MVP.
- **Git submodule** gom các repo: thêm thao tác cho mọi lần clone và pull, không lợi gì hơn việc clone cạnh nhau.
