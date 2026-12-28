#!/bin/sh
set -eu
psql -X -v ON_ERROR_STOP=1 --username postgres --dbname ouvira <<'SQL'
\getenv auth_pass AUTH_PASSWORD
\getenv api_pass API_PASSWORD
create role auth_owner login password :'auth_pass';
create role authenticator login noinherit password :'api_pass';
create role authenticated nologin;
create role anon nologin;
create role service_role nologin;
grant authenticated to authenticator;
alter role authenticated set statement_timeout='8s';
create schema auth authorization auth_owner;
alter role auth_owner set search_path = auth,public;
revoke create on schema public from public;
grant usage on schema auth to authenticated;
create extension if not exists pgcrypto;
create extension if not exists "uuid-ossp";
SQL
