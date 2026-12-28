#!/bin/sh
# Only for a fresh pilot, after Auth has created its schema.
set -eu
db() { docker compose exec -T db psql -U postgres -d ouvira -XqAt -v ON_ERROR_STOP=1 "$@"; }
test "$(db -c "select to_regclass('auth.users') is not null and to_regnamespace('ouvira') is null")" = t
db < identity.sql
db <<'SQL'
create role ouvira_owner nologin;
grant create on database ouvira to ouvira_owner;
grant create on schema public to ouvira_owner;
grant usage on schema auth to ouvira_owner;
grant references(id) on auth.users to ouvira_owner;
grant execute on function auth.uid() to ouvira_owner;
SQL
for f in 001_access.sql 002_sync.sql 003_organizations.sql 004_collection.sql 005_connect.sql 006_events.sql 007_pilot.sql 008_shares.sql; do
  test -s "$f"
  { echo 'set role ouvira_owner;'; cat "$f"; } | db
  echo "$f OK"
done
db -c "notify pgrst, 'reload schema';"
