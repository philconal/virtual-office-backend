#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
services="backend worker"
usage="usage: [FORCE=1] deploy.sh <backend|worker|edge|all> <tag>"
svc=${1:?$usage} new=${2:?$usage}
case " $services edge all " in *" $svc "*) ;; *) echo "$usage" >&2; exit 2 ;; esac
# tag đi vào sed và tags.env: chặn &, /, xuống dòng (chèn được biến khác)
[[ $new =~ ^[A-Za-z0-9_.-]{1,128}$ ]] || { echo "invalid tag: $new" >&2; exit 2; }
# CD giữ sẵn khoá này quanh git checkout (DEPLOY_LOCKED=1); chạy tay thì tự khoá để không chồng lên CD
if [ -z "${DEPLOY_LOCKED:-}" ]; then exec 9>.lock; flock 9; fi
dc() { docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env "$@"; }
var() { echo "${1}_TAG" | tr '[:lower:]' '[:upper:]'; }
# luôn kéo lại: chạy lại workflow backend cho cùng sha (lấy kit mới) đẩy image mới đè lên tag đó
# (PULL=missing khi thử với image build tại máy)
pull=${PULL:-always}
healthy() {
  for _ in $(seq 24); do
    [ "$(docker inspect -f '{{.State.Health.Status}}' "$(dc ps -q "$1")" 2>/dev/null)" = healthy ] && return
    sleep 5
  done
  return 1
}

if [ "$svc" = all ]; then
  # lần cài đầu và khôi phục: backend và worker cùng một tag
  [ -f tags.env ] && cp tags.env tags.env.old
  for s in $services; do echo "$(var "$s")=$new"; done > tags.env
  ok() { dc up -d --pull "$pull" --remove-orphans && for s in $services edge; do healthy "$s" || return 1; done; }
  if ok; then
    rm -f tags.env.old
    cp Caddyfile Caddyfile.deployed
    echo "deployed all at $new"
  else
    echo "deploy of all at $new failed, rolling back" >&2
    [ -f tags.env.old ] && mv tags.env.old tags.env && dc up -d --remove-orphans
    exit 1
  fi
  exit
fi

[ -f tags.env ] || { echo "tags.env missing: run deploy.sh all latest first" >&2; exit 1; }

if [ "$svc" = edge ]; then
  # edge chạy caddy:2, không có tag riêng, giữ TLS và mọi WebSocket: chỉ tạo lại container khi Caddyfile khác bản đã
  # deploy (Caddyfile.deployed); không so với file trong container vì sửa tại chỗ thì file mount đổi theo mà Caddy chưa nạp
  dc run --rm --no-deps edge caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
  if cmp -s Caddyfile.deployed Caddyfile; then
    if dc up -d --pull missing --no-deps edge && healthy edge; then echo "edge Caddyfile unchanged at $new"; exit; fi
    echo "deploy of edge at $new failed" >&2
    exit 1
  fi
  domain=$(sed -n 's/^API_DOMAIN=//p' .env)
  port=$(sed -n 's/^HTTPS_PORT=//p' .env); port=${port:-443}
  site_up() {
    for _ in $(seq 24); do
      curl -fsk -o /dev/null --resolve "$domain:$port:127.0.0.1" "https://$domain:$port/actuator/health" && return
      sleep 5
    done
    return 1
  }
  if dc up -d --pull missing --no-deps --force-recreate edge && healthy edge && site_up; then
    cp Caddyfile Caddyfile.deployed
    echo "deployed edge at $new"; exit
  fi
  echo "deploy of edge at $new failed, restoring the previous Caddyfile" >&2
  if [ -s Caddyfile.deployed ]; then
    cp Caddyfile.deployed Caddyfile && dc up -d --no-deps --force-recreate edge
    # trả file đã commit về đĩa để git checkout lần sau không vướng; git ghi file mới (inode mới), container vẫn giữ bản cũ đã mount
    git checkout -q -- Caddyfile 2>/dev/null || true
  fi
  exit 1
fi

v=$(var "$svc")
old=$(sed -n "s/^$v=//p" tags.env)
is_commit() { git cat-file -e "$1^{commit}" 2>/dev/null; }
# chạy lại một run CD cũ không được âm thầm lùi phiên bản; rollback có chủ đích thì FORCE=1.
# tag không phải commit của repo này (latest, local) thì không so được, deploy như thường
if [ -z "${FORCE:-}" ] && [ -n "$old" ] && [ "$new" != "$old" ] &&
  is_commit "$new" && is_commit "$old" && git merge-base --is-ancestor "$new" "$old"; then
  echo "skip $svc $new: older than running $old (FORCE=1 to roll back)"
  exit 0
fi
# chỉ sửa đúng một dòng: deploy của service khác chạy trước/sau không bị ghi đè tag
set_tag() { sed -i.bak "s/^$v=.*/$v=$1/" tags.env && rm tags.env.bak; }
set_tag "$new"
if dc up -d --pull "$pull" --no-deps "$svc" && healthy "$svc"; then
  echo "deployed $svc $new"
else
  echo "deploy of $svc $new failed, rolling back to ${old:-nothing}" >&2
  set_tag "$old"
  [ -n "$old" ] && dc up -d --no-deps "$svc"
  exit 1
fi
