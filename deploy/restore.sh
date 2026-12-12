#!/bin/bash
set -euo pipefail
# đường dẫn dump tính theo thư mục của người gọi, nên phải lấy trước khi cd (gọi từ chỗ khác với đường dẫn tương đối từng hỏng)
file=$(realpath "${1:?usage: restore.sh <dump file>}")
[ -r "$file" ] || { echo "cannot read $file" >&2; exit 1; }
cd "$(dirname "$0")"
[ -f tags.env ] || { echo "tags.env missing: run deploy.sh all <sha> first" >&2; exit 1; }
dc() { docker compose -f docker-compose.prod.yml --env-file .env --env-file tags.env "$@"; }
dc stop backend worker
# restore lỗi giữa chừng vẫn phải bật lại backend/worker, không thì API chết im lặng tới khi có người để ý
trap 'dc start backend worker' EXIT
# một transaction + dừng ở lỗi đầu: --clean xoá bảng trước rồi mới tạo lại, nên dump hỏng mà không có transaction
# thì DB còn trống hơn lúc trước khi khôi phục; có transaction thì DB giữ nguyên
dc exec -T postgres pg_restore -U postgres -d virtual_office --clean --if-exists --no-owner \
  --single-transaction --exit-on-error < "$file"
