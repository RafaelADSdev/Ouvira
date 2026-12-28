#!/bin/bash
# Private, rotated local snapshots. Only the public recipient certificate is on the VPS.
set -euo pipefail
umask 077
cd /srv/ouvira-pilot
dest=/srv/ouvira-backups
test -s backup-public.pem && test -s .env && test -s 007_pilot.sql
test -d "$dest" && test ! -L "$dest"
exec 9>"$dest/.lock"
flock -n 9 || exit 1
stamp=$(date -u +%Y%m%dT%H%M%SZ)
final="$dest/ouvira-$stamp.cms"
test ! -e "$final"
work=$(mktemp -d "$dest/.preparing.XXXXXX")
cleanup() {
  rm -f -- "$work/pilot.dump" "$work/archive.cms"
  rmdir -- "$work"
}
trap cleanup EXIT
# Keep a 20% disk reserve. Estimate conservatively before creating the temporary dump.
read -r capacity free < <(df -B1 --output=size,avail "$dest" | tail -1)
size=$(docker compose exec -T db psql -U postgres -d ouvira -XAtqc "select pg_database_size(current_database())")
((free - size*3 - 67108864 > capacity/5))
docker compose exec -T db pg_dump -U postgres -d ouvira -Fc > "$work/pilot.dump"
docker compose exec -T db pg_restore -f /dev/null < "$work/pilot.dump"
tar -czf - .env compose.yaml init.sh identity.sql migrate.sh gateway.conf.template route.yml.template backup.sh verify.py daily-backup.sh 00*.sql -C "$work" pilot.dump |
  openssl cms -encrypt -binary -aes-256-gcm -outform DER -out "$work/archive.cms" backup-public.pem
openssl cms -cmsout -inform DER -in "$work/archive.cms" -noout
test -s "$work/archive.cms"
mv -n "$work/archive.cms" "$final"
# Keep the newest 7 daily snapshots. Manual copies have different names.
if [[ ${1:-} == --daily ]]; then
  mapfile -t copies < <(find "$dest" -maxdepth 1 -type f -regextype posix-extended -regex '.*/ouvira-[0-9]{8}T[0-9]{6}Z\.cms' -print | sort -r)
  for old in "${copies[@]:7}"; do rm -- "$old"; done
else
  mv -n "$final" "$dest/manual-$stamp.cms"
  final="$dest/manual-$stamp.cms"
fi
sha256sum "$final"
