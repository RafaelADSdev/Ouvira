#!/bin/sh
# Only in the private pilot directory, beside compose.yaml.
set -eu
umask 077
test -f 007_pilot.sql
test -f .env
dir=$(mktemp -d ./recovery.XXXXXX)
db() { docker compose exec -T db "$@"; }
db pg_dump -U postgres -d ouvira -Fc > "$dir/pilot.dump"
db pg_restore --list < "$dir/pilot.dump" >/dev/null
check="ouvira_verify_$$"
db createdb -U postgres -T template0 "$check"
trap 'db dropdb -U postgres "$check"' EXIT
db pg_restore --exit-on-error -U postgres -d "$check" < "$dir/pilot.dump"
counts() {
 db psql -U postgres -XqAt -v ON_ERROR_STOP=1 -d "$1" -c "
 select (select count(*) from auth.users),(select count(*) from ouvira.profiles),
 (select count(*) from ouvira.groups),(select count(*) from ouvira.events),
 (select count(*) from pg_proc where pronamespace='public'::regnamespace and proname like 'ouvira_%'
 and has_function_privilege('authenticated',oid,'execute'));"
}
actual=$(counts "$check")
test "$actual" = "$(counts ouvira)"
echo "Restored $actual"
tar -czf "$dir/backup.tar.gz" .env compose.yaml init.sh identity.sql migrate.sh gateway.conf.template route.yml.template backup.sh verify.py 00*.sql -C "$dir" pilot.dump
sha256sum "$dir/backup.tar.gz"
