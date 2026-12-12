#!/bin/sh
set -eu
dump() {
  d=/backups; t=$(date +%Y%m%d-%H%M%S)
  pg_dump -Fc -f "$d/.tmp" || { rm -f "$d/.tmp"; return 1; }
  mv "$d/.tmp" "$d/daily-$t.dump"
  [ "$(date +%u)" = 7 ] && cp "$d/daily-$t.dump" "$d/weekly-$t.dump"
  find "$d" -name 'daily-*.dump' -mtime +6 -delete
  find "$d" -name 'weekly-*.dump' -mtime +27 -delete
}
[ "${1:-}" = now ] && { dump || { echo "backup failed" >&2; exit 1; }; exit; }
while :; do
  h=$(date +%H); m=$(date +%M); s=$(date +%S)
  sleep $(( (86400 + 10800 - ${h#0} * 3600 - ${m#0} * 60 - ${s#0}) % 86400 + 1 ))
  dump || echo "backup failed" >&2
done
