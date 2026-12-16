# Runbook

Virtual Office chạy thành **2 phần deploy độc lập**, mỗi phần một repo, một compose project, một domain và chứng chỉ TLS
riêng. Mỗi phần tự giữ cổng 80/443 (lấy chứng chỉ), nên chạy trên **hai máy khác nhau**: máy API (repo này) và máy web
(hoặc đưa web lên một static host):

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
  Image kit lấy qua build arg `KIT_IMAGE` (mặc định `ghcr.io/philconal/vo-kit:latest`). Build tại máy không truy cập được
  GHCR: build image kit từ `virtual-office-kit` trước, rồi `docker build --build-arg KIT_IMAGE=<image kit tại máy> backend`
  (hoặc `docker compose build --build-arg KIT_IMAGE=...`).
- Image `vo-backend`, `vo-worker` chỉ có tag sha (CI không đẩy `latest`), nên mọi lệnh deploy dùng sha cụ thể.

Mọi lệnh dưới đây chạy trong thư mục `deploy/` của bản clone tương ứng trên máy của phần đó (`$DEPLOY_PATH/<tên repo>`).
Viết tắt cho backend: `dc="docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env"`;
cho web: `dc="docker compose --env-file .env --env-file tags.env"`.
Tag image đang chạy nằm ở `tags.env` (`BACKEND_TAG`, `WORKER_TAG` / `WEB_TAG`), do `deploy.sh` ghi; đừng sửa tay khi đang có deploy chạy.

## Cài đặt lần đầu

1. Hai máy (máy API, máy web): cài Docker, mở cổng 80 và 443 (UDP 443 cho HTTP/3). DNS của `API_DOMAIN` trỏ A/AAAA về
   máy API, `WEB_DOMAIN` về máy web. Mỗi phần tự giữ cổng 80/443 để lấy chứng chỉ, nên không chạy chung một máy
   (`HTTP_PORT`, `HTTPS_PORT` trong `.env` chỉ để thử tại máy).
2. Backend, trên máy API. `<sha>` là commit mới nhất trên `main` đã có cả hai image (cả `backend` và `worker` xanh ở
   commit đó; hai workflow lọc theo thư mục nên commit chỉ đổi một thư mục chỉ có một image). Kiểm tra:
   `docker manifest inspect ghcr.io/philconal/vo-backend:<sha>` và `vo-worker:<sha>`. Bản mới hơn chỉ có một image thì
   sau bước này chạy thêm `./deploy.sh backend <sha mới>` hoặc `./deploy.sh worker <sha mới>`.
   ```bash
   git clone https://github.com/philconal/virtual-office-backend $DEPLOY_PATH/virtual-office-backend
   cd $DEPLOY_PATH/virtual-office-backend/deploy
   cp .env.example .env && chmod 600 .env   # API_DOMAIN, APP_CORS_ORIGINS=https://WEB_DOMAIN, secret (xem chú thích trong file)
   ./deploy.sh all <sha>                    # tạo tags.env, dựng postgres, backup, backend, worker, edge
   ```
3. Web (repo `virtual-office-web`), trên máy web: đặt biến repo `VITE_API_URL=https://API_DOMAIN` trước khi build image, rồi
   ```bash
   git clone https://github.com/philconal/virtual-office-web $DEPLOY_PATH/virtual-office-web
   cd $DEPLOY_PATH/virtual-office-web/deploy
   cp .env.example .env && chmod 600 .env   # WEB_DOMAIN
   ./deploy.sh web <sha>                    # CI chỉ đẩy vo-web:<sha>, không có tag latest
   ```
4. Image GHCR: `vo-backend`, `vo-worker`, `vo-web`, `vo-kit` do chính repo của nó đẩy bằng `GITHUB_TOKEN`, nên tự gắn với
   repo đó và theo repo public (đã kiểm 12/12: kéo ẩn danh được), máy chủ không cần `docker login`. Job `image` của
   backend kéo `vo-kit:latest` cũng nhờ vậy; nếu sau này đổi package sang Private thì phải cấp quyền đọc cho repo
   `virtual-office-backend` ở "Manage Actions access" của `vo-kit` và `docker login ghcr.io` trên máy chủ.

### Chuyển từ monorepo `virtual-office` (một VPS, một compose project `deploy`, edge chung)

Bản cũ chạy cả web và API trên một VPS; bản mới tách ra máy API và máy web (máy cũ có thể dùng lại làm một trong hai).
Volume đổi tên theo project mới (`virtual-office-backend_pgdata`…), nên chuyển dữ liệu bằng dump:

1. Trên bản cũ: `docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env exec backup /backup.sh now`,
   chép file `backups/daily-*.dump` mới nhất ra chỗ an toàn.
2. Dừng bản cũ: `docker compose ... down` (giữ volume tới khi xong; nếu dùng lại máy cũ thì việc này cũng giải phóng
   cổng 80/443 và subnet `172.28.0.0/24`).
3. Máy API: trỏ DNS `API_DOMAIN` (mới) về máy này, cài backend như bước 2 ở trên (`./deploy.sh all <sha>`), chép file dump
   sang rồi `./restore.sh <file dump>`.
4. Máy web: domain cũ (một host cho cả web và API) giờ là `WEB_DOMAIN`; đổi DNS của nó sang máy web, cài web như bước 3.
5. Kiểm tra xong mới `docker volume rm` các volume của project cũ (trên máy cũ).

## Deploy và rollback

- Backend: `./deploy.sh <backend|worker> <tag>` sửa đúng dòng của service đó trong `tags.env`, kéo image,
  `up -d --no-deps <service>` (service khác không restart), chờ healthcheck tối đa 120 s. Health không xanh thì ghi lại
  tag cũ, dựng lại service đó, thoát mã 1.
- Web: `./deploy.sh web <tag>`, cùng cách (chờ health, tự rollback). Tạo lại `web` làm rớt kết nối vài giây; backend không bị đụng.
- `edge` (backend) chạy `caddy:2` với `Caddyfile` mount từ `deploy/`, không có tag. `./deploy.sh edge <sha>` kiểm cú
  pháp, chỉ tạo lại container khi `Caddyfile` khác bản đã deploy (`Caddyfile.deployed`; tạo lại làm rớt mọi WebSocket),
  rồi gọi `https://<API_DOMAIN>/actuator/health` qua edge; không 2xx trong 120 s thì dựng lại bằng `Caddyfile` cũ và thoát
  mã 1. Chứng chỉ ở volume `caddy_data` giữ nguyên.
- `./deploy.sh all <sha>` (backend; cài lần đầu, khôi phục): cùng một tag cho backend và worker, chờ health cả edge; lỗi
  thì trả lại `tags.env` cũ. Chỉ dùng sha có đủ 2 image (hai workflow lọc theo thư mục, commit chỉ đổi `backend/` thì
  không có image worker).
- Bỏ qua sha cũ: tag mới là commit cũ hơn tag đang chạy (`git merge-base --is-ancestor` trên bản clone của chính repo đó)
  thì script thoát 0 không làm gì, để "Re-run jobs" một run CD cũ không âm thầm lùi bản. Tag không phải commit
  (vd image build tại máy) thì không so. Lùi bản có chủ đích: `FORCE=1 ./deploy.sh <service> <sha cũ>` (tag đang chạy: `cat tags.env`).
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

Push lên `main` → test xanh → image lên GHCR (chỉ tag sha) → job `deploy` của chính workflow đó SSH vào
`DEPLOY_HOST`, `cd $DEPLOY_PATH/<tên repo>`, giữ `flock deploy/.lock`, `git fetch origin main && git checkout --detach FETCH_HEAD`
rồi `deploy/deploy.sh <service> <sha>`. Không repo nào gọi workflow của repo khác. Chưa đặt `DEPLOY_HOST` ở repo nào thì
job deploy của repo đó bị bỏ qua. `concurrency` theo service (GitHub chỉ giữ một run chờ mỗi nhóm).

Bật một lần, ở **mỗi repo deploy** (`virtual-office-backend`, `virtual-office-web`):

1. Trên máy của repo đó (máy API cho backend, máy web cho web), tạo user deploy thuộc nhóm `docker` và có quyền ghi bản
   clone. Sinh khoá riêng cho CI: `ssh-keygen -t ed25519 -N '' -f vo-deploy`. Thêm `vo-deploy.pub` vào
   `~/.ssh/authorized_keys` của user đó, đứng đầu dòng là `restrict ` (tắt port forwarding, agent, pty). Hai repo deploy
   lên hai máy nên `DEPLOY_HOST` và `DEPLOY_KNOWN_HOSTS` khác nhau; nên sinh một khoá cho mỗi máy.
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
- Khôi phục: `./restore.sh backups/daily-YYYYMMDD-HHMMSS.dump`. Script dừng backend và worker, `pg_restore --clean --if-exists` trong một transaction, rồi bật lại backend và worker (kể cả khi restore lỗi). File dump hỏng thì DB giữ nguyên, script thoát mã khác 0. Dữ liệu sau thời điểm dump sẽ mất.
- Khôi phục trên VPS mới (chưa có `tags.env`): chạy `./deploy.sh all <sha>` trước (tạo schema và `tags.env`), rồi `./restore.sh <file>` (`--clean` ghi đè dữ liệu).
- `backup.sh now` thoát mã 1 và in `backup failed` khi `pg_dump` lỗi; vòng lặp hằng ngày in cùng dòng đó vào log của service `backup` (`dc logs backup`).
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

## Telegram không trả lời, tin không đi

- Bot thêm ở "Kết nối" (kind `telegram`, một bot mỗi workspace). Chỉ một backend poll mỗi bot (advisory lock); log
  không in token, `chat_id`. Tắt poller ở một instance: `TELEGRAM_POLLER_ENABLED=false`.
- Hàng đợi tin ra:
  ```
  dc exec postgres psql -U postgres -d virtual_office -c "select status, count(*), max(last_error) from telegram_outbox group by status"
  ```
  `failed` sau 5 lần gửi hỏng, lùi dần 5 s → 320 s (~7 phút; `last_error` là mã HTTP: 401 = token bị thu hồi, 403 = owner chặn bot). Gửi lại:
  `update telegram_outbox set status='pending', attempts=0, next_attempt_at=now() where id=<id>`.
- Đổi token bot: xoá kết nối rồi thêm lại; owner vẫn giữ liên kết nhưng phải bấm Start với bot mới thì bot mới nhắn được.

## Cuộc họp kẹt

- Mỗi lượt họp là một task thường của agent: lượt "đứng" thường là agent đó đang bận task khác (một task/agent) hoặc worker treo (mục trên).
- Xem cuộc họp đang chạy và lượt đang chờ:
  ```
  dc exec postgres psql -U postgres -d virtual_office -c "select m.id, m.status, m.round, m.rounds_max, r.status as req, r.step_state->>'kind' as kind, r.step_state->>'taskId' as task from meetings m join requirements r on r.id = m.requirement_id where m.status in ('running','closing')"
  ```
- Yêu cầu `blocked` giữa cuộc họp (lý do ở `history`: thành viên bị lưu trữ, task lượt họp lỗi/huỷ, chạm trần số người × `roundsMax`): không có thử lại tự động; owner huỷ yêu cầu, cuộc họp chuyển `cancelled`.

## Báo cáo sáng không tới / tới hai lần

- Mỗi instance quét mỗi phút; workspace được "nhận" bằng một câu UPDATE có điều kiện trên `workspaces.last_report_date`
  (ngày theo múi giờ báo cáo), cùng transaction với tin ra, nên hai instance không gửi trùng. Tắt job ở một instance:
  `APP_MORNING_REPORT_ENABLED=false`.
- Xem giờ, múi giờ và ngày gửi gần nhất:
  ```
  dc exec postgres psql -U postgres -d virtual_office -c "select name, report_hour, report_time_zone, last_report_date, (now() at time zone report_time_zone) as local_now from workspaces"
  ```
- Gửi lại hôm nay: `update workspaces set last_report_date = null where id='<id>'` (phút sau job gửi nếu đã qua giờ báo cáo).
- Tin đã xếp mà không tới: xem mục Telegram (hàng `telegram_outbox`, `ref->>'kind' = 'morning_report'`).

## Tracker và cảnh báo

- Cảnh báo đang mở: mỗi vấn đề một dòng, tự đóng khi vấn đề hết; leader quyết qua task `alert_decision`:
  ```
  dc exec postgres psql -U postgres -d virtual_office -c "select a.kind, a.detail, a.decision, a.opened_at from tracker_alerts a where a.resolved_at is null order by a.opened_at"
  ```
- `decision` có `"applied": false` hoặc `"action": "invalid"`: quyết định không thực hiện được (agent không trong nhóm,
  output sai). Không có thử lại tự động: owner giao lại/huỷ trên web, hoặc đóng cảnh báo để tracker mở lại ở lượt sau:
  `update tracker_alerts set resolved_at = now() where id='<id>'`.
- Yêu cầu `waiting_person`: bước cần người thật đang bận/vắng; tự chạy tiếp khi người đó rảnh (job mỗi phút), tracker
  báo leader khi quá `dueInHours` của bước.

## Gỡ dữ liệu người thật

- Người đó tự tạm dừng/rút lại ở trang đồng ý: trạng thái xoá ngay, không cần làm gì.
- Owner gỡ liên kết: `DELETE /api/agents/{slug}/person` (xoá `person_links` và `person_status`).
- Yêu cầu xoá từ người đó (không vào được trang): gỡ liên kết như trên; kiểm không còn gì:
  ```
  dc exec postgres psql -U postgres -d virtual_office -c "select count(*) from person_links l join person_status s on s.agent_id = l.agent_id where l.email = '<email>'"
  ```
  Chỉ trạng thái hiện tại được lưu (không lịch sử); log không in email.
- Gỡ cả kết nối Microsoft của workspace: xoá kết nối ở "Kết nối" (xoá theo mọi liên kết người của nó), rồi thu hồi client
  secret ở Entra.

## Vượt hạn mức chi phí

Task dùng model anthropic nằm ở `queued` và web hiện banner. Owner nâng hạn mức bằng `PATCH /api/workspaces/{id} {"monthlyBudgetUsd": N}` (hoặc qua mục "Chi phí"); task tự chạy tiếp khi hạn mức đủ.

## Let's Encrypt lỗi

- Backend: `dc logs edge | grep -i -E "acme|tls|error"`; web: `dc logs web | grep ...`.
- Nguyên nhân thường gặp: DNS của `API_DOMAIN` / `WEB_DOMAIN` chưa trỏ về máy đó, cổng 80/443 bị firewall chặn, vượt giới hạn Let's Encrypt (chờ rồi `dc restart edge`).
- Chứng chỉ nằm trong volume `caddy_data`; không xoá volume này khi deploy.
