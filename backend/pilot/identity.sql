-- GoTrue creates auth.users. PostgREST sets these claims per request.
create or replace function auth.uid() returns uuid
language sql stable set search_path = '' as $$
  select (nullif(current_setting('request.jwt.claims',true),'')::jsonb ->> 'sub')::uuid
$$;
revoke all on function auth.uid() from public;
grant execute on function auth.uid() to authenticated;
