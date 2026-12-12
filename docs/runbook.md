# Runbook

Virtual Office chạy thành **2 phần deploy độc lập**, mỗi phần một repo, một compose project, một domain và chứng chỉ TLS
riêng; có thể cùng hoặc khác máy:

| Repo | Chạy gì | Domain | Image |
|---|---|---|---|
| `virtual-office-backend` (repo này) | `edge` (Caddy, TLS), `backend`, `worker`, `postgres`, `backup` | `API_DOMAIN` | `ghcr.io/philconal/vo-backend`, `vo-worker`; `caddy:2`, `postgres:17-alpine` |
| `virtual-office-web` | `web` (Caddy trong image: SPA, TLS, CSP) | `WEB_DOMAIN` | `ghcr.io/philconal/vo-web` |
| `virtual-office-kit` | không chạy gì: CI đẩy image artifact `vo-kit` (chỉ có `/srv/kit`) | — | `ghcr.io/philconal/vo-kit` |

```
trình duyệt ─▶ https://WEB_DOMAIN  web (SPA, CSP connect-src https://API_DOMAIN wss://API_DOMAIN)
           └▶ https://API_DOMAIN  edge ─▶ backend:8080  /api/*, /ws, /actuator/health, /kit/*  (còn lại 404, gồm /internal/*)
                                          worker ─▶ backend /internal/* trong mạng compose; postgres; backup
```

- Web gọi API khác origin: `VITE_API_URL=https://API_DOMAIN` gắn vào bundle lúc build (biến repo của web), WebSocket
  đi `wss://API_DOMAIN/ws`. Đăng nhập bằng Bearer token, không cookie; backend cho phép origin web qua
  `APP_CORS_ORIGINS`.
- Kit 3D nằm trong image backend (`COPY --from=ghcr.io/philconal/vo-kit:latest`), backend phục vụ ở `/kit/*`
  (`Cache-Control: max-age=300`, có CORS). Đổi kit chỉ tới prod ở lần build + deploy backend kế tiếp: push vào
  `backend/`, hoặc tab Actions của repo này → `backend` → "Run workflow" trên `main` (build lại với kit mới nhất rồi deploy).

Mọi lệnh dưới đây chạy trong thư mục `deploy/` của bản clone tương ứng trên máy chủ (`$DEPLOY_PATH/<tên repo>`).
Viết tắt cho backend: `dc="docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env"`;
cho web: `dc="docker compose --env-file .env --env-file tags.env"`.
Tag image đang chạy nằm ở `tags.env` (`BACKEND_TAG`, `WORKER_TAG` / `WEB_TAG`), do `deploy.sh` ghi; đừng sửa tay khi đang có deploy chạy.

## Cài đặt lần đầu

1. Máy chủ: cài Docker, mở cổng 80 và 443 (UDP 443 cho HTTP/3). DNS của `API_DOMAIN` và `WEB_DOMAIN` trỏ A/AAAA về
   máy chạy phần đó. Mỗi phần tự giữ cổng 80/443 để lấy chứng chỉ, nên hai phần chạy trên hai máy (`HTTP_PORT`,
   `HTTPS_PORT` trong `.env` chỉ để thử tại máy).
2. Backend:
   ```bash
   git clone https://github.com/philconal/virtual-office-backend $DEPLOY_PATH/virtual-office-backend
   cd $DEPLOY_PATH/virtual-office-backend/deploy
   cp .env.example .env && chmod 600 .env   # API_DOMAIN, APP_CORS_ORIGINS=https://WEB_DOMAIN, secret (xem chú thích trong file)
   ./deploy.sh all latest                   # tạo tags.env, dựng postgres, backup, backend, worker, edge
   ```
3. Web (repo `virtual-office-web`): đặt biến repo `VITE_API_URL=https://API_DOMAIN` trước khi build image, rồi
   ```bash
   git clone https://github.com/philconal/virtual-office-web $DEPLOY_PATH/virtual-office-web
   cd $DEPLOY_PATH/virtual-office-web/deploy
   cp .env.example .env && chmod 600 .env   # WEB_DOMAIN, API_HOST=API_DOMAIN
   ./deploy.sh web latest
   ```
4. Image GHCR: package mới tạo ở lần push đầu là riêng tư. Đổi `vo-backend`, `vo-worker`, `vo-web`, `vo-kit` sang Public
   (github.com/users/philconal/packages/container/package/`<package>` → Package settings → Change visibility), hoặc
   `docker login ghcr.io` trên máy chủ bằng PAT chỉ có `read:packages`. `vo-kit` phải Public (hoặc cấp quyền đọc cho repo
   `virtual-office-backend` ở "Manage Actions access"), không thì job `image` của backend không kéo được kit.
   Mỗi package do repo tự đẩy nên đã gắn sẵn repo đó, không cần cấp quyền ghi bằng tay.

### Chuyển từ monorepo `virtual-office` (một compose project `deploy`, edge chung)

Volume đổi tên theo project mới (`virtual-office-backend_pgdata`…), nên chuyển dữ liệu bằng dump:

1. Trên bản cũ: `docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env exec backup /backup.sh now`,
   chép file `backups/daily-*.dump` mới nhất ra chỗ an toàn.
2. Dừng bản cũ (giải phóng cổng 80/443 và subnet `172.28.0.0/24`): `docker compose ... down` (giữ volume tới khi xong).
3. Cài backend như trên, rồi `./restore.sh <file dump>`; cài web.
4. Đổi DNS: domain cũ (một host cho cả web và API) giờ là `WEB_DOMAIN`, thêm `API_DOMAIN` mới. Kiểm tra xong mới
   `docker volume rm` các volume của project cũ.

## Deploy và rollback

- Backend: `./deploy.sh <backend|worker> <tag>` sửa đúng dòng của service đó trong `tags.env`, kéo image,
  `up -d --no-deps <service>` (service khác không restart), chờ healthcheck tối đa 120 s. Health không xanh thì ghi lại
  tag cũ, dựng lại service đó, thoát mã 1.
- Web: `./deploy.sh web <tag>`, cùng cách (chờ health, tự rollback). Tạo lại `web` làm rớt kết nối vài giây; backend không bị đụng.
- `edge` (backend) chạy `caddy:2` với `Caddyfile` mount từ `deploy/`, không có tag. `./deploy.sh edge <sha>` kiểm cú
  pháp, chỉ tạo lại container khi `Caddyfile` khác bản đã deploy (`Caddyfile.deployed`; tạo lại làm rớt mọi WebSocket),
  rồi gọi `https://<API_DOMAIN>/actuator/health` qua edge; không 2xx trong 120 s thì dựng lại bằng `Caddyfile` cũ và thoát
  mã 1. Chứng chỉ ở volume `caddy_data` giữ nguyên.
- `./deploy.sh all latest` (backend): cùng một tag cho backend và worker, chờ health cả edge; lỗi thì trả lại
  `tags.env` cũ. `all <sha>` chỉ dùng khi sha đó có đủ 2 image (hai workflow lọc theo thư mục, commit chỉ đổi `backend/` thì
  không có image worker).
- Bỏ qua sha cũ: tag mới là commit cũ hơn tag đang chạy (`git merge-base --is-ancestor` trên bản clone của chính repo đó)
  thì script thoát 0 không làm gì, để "Re-run jobs" một run CD cũ không âm thầm lùi bản. Tag không phải commit
  (`latest`) thì không so. Lùi bản có chủ đích: `FORCE=1 ./deploy.sh <service> <sha cũ>` (tag đang chạy: `cat tags.env`).
- Image luôn được kéo lại (`--pull always`): chạy lại workflow `backend` cho cùng sha đẩy image mới (kit mới) đè lên tag đó.
  Thử với image build tại máy thì `PULL=missing ./deploy.sh ...`.
- Tag chỉ nhận `[A-Za-z0-9_.-]`. Mọi lần chạy `deploy.sh` (tay hay CD) của một repo xếp hàng bằng `flock` trên `deploy/.lock`.
- Thứ tự khi đổi API nội bộ (`/internal/*`, chỉ thêm): deploy backend trước worker. Hai workflow chạy song song, nên merge
  phần backend trước, chờ `backend.yml` deploy xong rồi mới merge phần worker.
- Đổi API mà web dùng: chỉ thêm, deploy backend trước web (hai repo, hai lần deploy).
- Migration Flyway chạy khi backend khởi động, nên mọi migration phải tương thích ngược một phiên bản (chỉ thêm cột/bảng,
  đổi tên qua 2 lần deploy), nếu không rollback sẽ hỏng.
- Xem trạng thái và log: `dc ps`, `dc logs -f --tail=100 backend`.

## Deploy tự động (CD)

| Repo | Workflow | Service deploy |
|---|---|---|
| `virtual-office-backend` | `backend.yml` (`backend/`, cả "Run workflow" tay), `worker.yml` (`agent-runtime/`), `edge.yml` (`deploy/`) | `backend`, `worker`, `edge` |
| `virtual-office-web` | `web.yml` | `web` |
| `virtual-office-kit` | `kit.yml` | không: chỉ đẩy `vo-kit` |

Push lên `main` → test xanh → image lên GHCR (tag sha và `latest`) → job `deploy` của chính workflow đó SSH vào
`DEPLOY_HOST`, `cd $DEPLOY_PATH/<tên repo>`, giữ `flock deploy/.lock`, `git fetch origin main && git checkout --detach FETCH_HEAD`
rồi `deploy/deploy.sh <service> <sha>`. Không repo nào gọi workflow của repo khác. Chưa đặt `DEPLOY_HOST` ở repo nào thì
job deploy của repo đó bị bỏ qua. `concurrency` theo service (GitHub chỉ giữ một run chờ mỗi nhóm).

Bật một lần, ở **mỗi repo deploy** (`virtual-office-backend`, `virtual-office-web`):

1. Trên máy chủ, tạo user deploy thuộc nhóm `docker` và có quyền ghi bản clone. Sinh khoá riêng cho CI:
   `ssh-keygen -t ed25519 -N '' -f vo-deploy`. Thêm `vo-deploy.pub` vào `~/.ssh/authorized_keys` của user đó, đứng đầu
   dòng là `restrict ` (tắt port forwarding, agent, pty). Hai repo cùng máy thì dùng chung khoá được.
2. Settings → Environments → tạo `production` (có thể bật "Required reviewers" để mỗi lần deploy chờ bấm duyệt).
3. Secrets cấp repo (hoặc của environment `production`): `DEPLOY_SSH_KEY` = nội dung file `vo-deploy`;
   `DEPLOY_KNOWN_HOSTS` = kết quả `ssh-keyscan -t ed25519 <host>` (đối chiếu fingerprint với
   `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` chạy trên máy chủ).
4. Variables cấp repo (không phải cấp environment, vì điều kiện `if` của job đọc trước khi vào environment):
   `DEPLOY_HOST`, `DEPLOY_USER`, `DEPLOY_PATH` (thư mục chứa bản clone, vd `/opt/vo` → `/opt/vo/virtual-office-backend`).
   Riêng web thêm `VITE_API_URL` (`https://API_DOMAIN`, dùng lúc build image).
5. Bảo vệ nhánh `main` (Settings → Branches). Không đặt job lọc theo đường dẫn (`backend`, `worker`, `edge`) làm check
   bắt buộc: PR không đụng thư mục đó không bao giờ có check, GitHub chờ mãi.

- Bản clone trên máy chủ nằm ở detached HEAD của `main` lần deploy gần nhất. Đừng sửa file đã commit ở đó: lần
  `git checkout` sau sẽ lỗi và dừng deploy.
- Đổi compose của một service (env, volume) chỉ có hiệu lực ở lần deploy kế tiếp của service đó; `postgres`, `backup`
  không có workflow riêng: sau khi `edge.yml` chạy xong thì `dc up -d postgres backup`.
- Chạy lại một lần deploy: tab Actions của repo → run → "Re-run jobs" (sha cũ hơn bản đang chạy sẽ bị bỏ qua).

## Giám sát

- `https://<domain>/actuator/health` công khai, có thành phần `db`. Đăng ký một uptime checker miễn phí ping mỗi 5 phút.
- `/actuator/metrics` không qua edge (404), chỉ gọi được trong mạng Compose: `dc exec backend curl -s localhost:8080/actuator/metrics`.
- Mọi service có `restart: unless-stopped`.

## Sao lưu và khôi phục DB

- Service `backup` chạy `pg_dump -Fc` lúc 03:00 theo `TZ` (mặc định `Asia/Ho_Chi_Minh`) vào `deploy/backups/` của bản clone backend: `daily-*.dump` giữ 7 ngày, `weekly-*.dump` (bản chủ nhật) giữ 28 ngày.
- Sao lưu ngay: `dc exec backup /backup.sh now`.
- Sao chép ra ngoài VPS (nên đặt cron trên máy khác): `rsync -a vps:/path/to/deploy/backups/ ./vo-backups/` hoặc `scp`. Image backup không có S3 client.
- Khôi phục: `./restore.sh backups/daily-YYYYMMDD-HHMMSS.dump`. Script dừng backend và worker, `pg_restore --clean --if-exists`, khởi động lại. Dữ liệu sau thời điểm dump sẽ mất.
- Khôi phục vào Postgres trống: `dc up -d postgres`, rồi chạy `restore.sh` như trên.
- Diễn tập định kỳ: chạy `backup.sh now`, đổi một dòng, `restore.sh`, kiểm tra dòng đó trở lại.

## Xoay vòng secret

1. Sửa `.env` (giữ quyền 600).
2. Áp dụng: `dc up -d` (chỉ tạo lại container có env đổi, giữ nguyên tag).
- `JWT_SECRET`: mọi phiên đăng nhập bị đăng xuất.
- `INTERNAL_TOKEN`: đổi chung cho backend và worker, cùng một lần deploy.
- `POSTGRES_PASSWORD`: trước tiên `dc exec postgres psql -U postgres -c "ALTER USER postgres PASSWORD '<mới>'"`, sau đó sửa `.env` và deploy.
- `ADMIN_PASSWORD` chỉ dùng khi bảng users rỗng; đổi mật khẩu thật qua ứng dụng.
- `MASTER_KEY` (nếu có): đổi sẽ làm các token đã mã hoá không giải mã được; phải nhập lại connection.
- `ANTHROPIC_API_KEY`: sinh key mới ở console Anthropic, sửa `.env`, deploy, thu hồi key cũ.

## Worker treo, hàng đợi kẹt

- `dc logs --tail=200 worker`, `dc restart worker`.
- Kiểm tra hàng đợi:
  ```
  dc exec postgres psql -U postgres -d virtual_office -c "select status, count(*), min(created_at) from agent_executions group by status"
  dc exec postgres psql -U postgres -d virtual_office -c "select id, agent_id, worker_id, claimed_at from agent_executions where status='running' and claimed_at < now() - interval '30 minutes'"
  ```
- Execution `running` quá lâu sau khi worker đã restart: đặt lại `update agent_executions set status='queued', worker_id=null, claimed_at=null where id='<id>'`.
- Task `queued` mãi mà worker khoẻ: kiểm tra hạn mức chi phí (mục dưới) và key Anthropic của workspace.

## Vượt hạn mức chi phí

Task dùng model anthropic nằm ở `queued` và web hiện banner. Owner nâng hạn mức bằng `PATCH /api/workspaces/{id} {"monthlyBudgetUsd": N}` (hoặc qua mục "Chi phí"); task tự chạy tiếp khi hạn mức đủ.

## Let's Encrypt lỗi

- Backend: `dc logs edge | grep -i -E "acme|tls|error"`; web: `dc logs web | grep ...`.
- Nguyên nhân thường gặp: DNS của `API_DOMAIN` / `WEB_DOMAIN` chưa trỏ về máy đó, cổng 80/443 bị firewall chặn, vượt giới hạn Let's Encrypt (chờ rồi `dc restart edge`).
- Chứng chỉ nằm trong volume `caddy_data`; không xoá volume này khi deploy.
