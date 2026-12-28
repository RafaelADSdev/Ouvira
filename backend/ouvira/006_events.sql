-- Ouvira 0.2.2: Festa online entre perfis autenticados (frente Helium).
-- Requer apenas 001_access.sql e 002_sync.sql (sem depender de 003-005).
-- Não altera ouvira.parties nem a Festa local.
-- Nenhum áudio, caminho, ID local, e-mail, token ou URL nos dados das salas/músicas.
-- Erros: 42501 = sem acesso; 22023 = pedido inválido ou sala/convite encerrado.
begin;

create table ouvira.events (
  id uuid primary key default gen_random_uuid(),
  host uuid not null references ouvira.profiles on delete cascade,
  name text not null check (length(trim(name)) between 1 and 80),
  approval boolean not null default false,
  per_person int not null default 3 check (per_person between 1 and 20),
  open boolean not null default true,
  ended boolean not null default false,
  ends_at timestamptz not null,
  created_at timestamptz not null default clock_timestamp(),
  current_item uuid,
  playback_state text not null default 'STOPPED' check (playback_state in ('STOPPED','PLAYING','PAUSED')),
  position_ms bigint not null default 0 check (position_ms between 0 and 604800000),
  state_at timestamptz not null default clock_timestamp(),
  revision bigint not null default 1 check (revision > 0)
);
create index on ouvira.events (host, ended);

create table ouvira.event_members (
  event_id uuid not null references ouvira.events on delete cascade,
  profile uuid not null references ouvira.profiles on delete cascade,
  role text not null check (role in ('HOST','GUEST')),
  removed boolean not null default false,
  joined_at timestamptz not null default clock_timestamp(),
  primary key (event_id, profile)
);
create index on ouvira.event_members (profile, removed);

create table ouvira.event_invites (
  id uuid primary key default gen_random_uuid(),
  event_id uuid not null references ouvira.events on delete cascade,
  code_hash bytea not null unique,
  created_by uuid not null references ouvira.profiles on delete cascade,
  expires_at timestamptz not null,
  max_uses int not null check (max_uses between 1 and 100),
  used_count int not null default 0 check (used_count between 0 and max_uses),
  used_by uuid[] not null default '{}',
  revoked boolean not null default false,
  created_at timestamptz not null default clock_timestamp()
);
create index on ouvira.event_invites (event_id);

create table ouvira.event_items (
  id uuid primary key,
  event_id uuid not null references ouvira.events on delete cascade,
  requested_by uuid not null references ouvira.profiles on delete cascade,
  title text not null check (length(trim(title)) between 1 and 200),
  artist text not null default '' check (length(artist) <= 200),
  album text not null default '' check (length(album) <= 200),
  duration_ms bigint not null default 0 check (duration_ms between 0 and 604800000),
  status text not null check (status in ('WAITING','QUEUED','PLAYING','PLAYED','REJECTED')),
  created_at timestamptz not null default clock_timestamp()
);
create index on ouvira.event_items (event_id, status, created_at);

create table ouvira.event_votes (
  item_id uuid not null references ouvira.event_items on delete cascade,
  profile uuid not null references ouvira.profiles on delete cascade,
  seq bigint not null check (seq > 0),
  up boolean not null,
  primary key (item_id, profile)
);

-- Funções internas --------------------------------------------------------------------------------

create function ouvira.event_text_ok(p_value text, p_required boolean, p_max int) returns boolean
language sql immutable set search_path = '' as $$
  select case
    when p_value is null then false
    when length(p_value) > p_max then false
    when p_required and p_value !~ '\S' then false
    when p_value ~ '[[:cntrl:]\\]' then false
    when p_value ~* '(bearer\s|sb_secret_)' then false
    else ouvira.sync_text(to_jsonb(p_value), p_required, p_max)
  end $$;

create function ouvira.event_display_name(p_name text, p_fallback text) returns text
language sql immutable set search_path = '' as $$
  select case when ouvira.event_text_ok(trim(coalesce(p_name, '')), true, 64)
    then trim(p_name) else p_fallback end $$;

create function ouvira.event_is_live(e ouvira.events) returns boolean
language sql volatile set search_path = '' as $$
  select not e.ended and clock_timestamp() < e.ends_at $$;

create function ouvira.event_require_caller(p_profile uuid, p_device uuid, p_share boolean default true) returns void
language plpgsql volatile security definer set search_path = '' as $$
begin
  if auth.uid() is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  perform ouvira.need_profile(p_profile);
  if p_device is null then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
  if p_share then
    perform 1 from ouvira.sync_devices d where d.id = p_device and d.profile = p_profile and d.revoked is null for share;
  else
    perform 1 from ouvira.sync_devices d where d.id = p_device and d.profile = p_profile and d.revoked is null;
  end if;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
end $$;

-- Trava a sala para serializar mudanças concorrentes e valida participação.
create function ouvira.event_lock_member(p_event uuid, p_profile uuid, p_require_live boolean default true) returns ouvira.events
language plpgsql volatile security definer set search_path = '' as $$
declare e ouvira.events;
begin
  if p_event is null then raise exception 'Sala inválida' using errcode = '22023'; end if;
  select * into e from ouvira.events where id = p_event for update;
  if e.id is null or not exists (
    select 1 from ouvira.event_members m
    where m.event_id = p_event and m.profile = p_profile and not m.removed
  ) then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_require_live and not ouvira.event_is_live(e) then
    raise exception 'A festa terminou' using errcode = '22023';
  end if;
  return e;
end $$;

create function ouvira.event_snapshot(p_event uuid, p_profile uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  e ouvira.events;
  my_role text;
  now_ts timestamptz := clock_timestamp();
  live boolean;
  effective_pos bigint;
  members_json jsonb;
  items_json jsonb;
  invites_json jsonb := '[]'::jsonb;
begin
  select * into e from ouvira.events where id = p_event;
  select m.role into my_role from ouvira.event_members m
    where m.event_id = p_event and m.profile = p_profile and not m.removed;
  if e.id is null or my_role is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  live := not e.ended and now_ts < e.ends_at;
  effective_pos := case
    when live and e.playback_state = 'PLAYING' then
      least(604800000::bigint, e.position_ms + greatest(0::bigint, floor(extract(epoch from (now_ts - e.state_at)) * 1000)::bigint))
    else e.position_ms
  end;

  select coalesce(jsonb_agg(jsonb_build_object(
    'profile', m.profile,
    'name', ouvira.event_display_name(p.name, case when m.role = 'HOST' then 'Anfitrião' else 'Participante' end),
    'role', m.role
  ) order by m.role <> 'HOST', m.joined_at, m.profile), '[]'::jsonb)
  into members_json
  from ouvira.event_members m
  join ouvira.profiles p on p.id = m.profile
  where m.event_id = p_event and not m.removed;

  with ranked as (
    select i.*,
      ouvira.event_display_name(p.name, case when i.requested_by = e.host then 'Anfitrião' else 'Participante' end) as requester_name,
      coalesce((select count(*) from ouvira.event_votes v where v.item_id = i.id and v.up), 0)::bigint as votes,
      (select v.up from ouvira.event_votes v where v.item_id = i.id and v.profile = p_profile) as my_vote,
      coalesce((select v.seq from ouvira.event_votes v where v.item_id = i.id and v.profile = p_profile), 0)::bigint as my_vote_seq,
      case i.status when 'PLAYING' then 0 when 'QUEUED' then 1 when 'WAITING' then 2 else 3 end as bucket
    from ouvira.event_items i
    join ouvira.profiles p on p.id = i.requested_by
    where i.event_id = p_event
  ), bounded as (
    select * from (
      select r.*,
        case when r.bucket = 3 then row_number() over (partition by r.bucket order by r.created_at desc, r.id desc) else 0 end as hist_rank
      from ranked r
    ) t where t.hist_rank <= 30
  )
  select coalesce(jsonb_agg(jsonb_build_object(
    'id', b.id,
    'requestedBy', b.requested_by,
    'requestedByName', b.requester_name,
    'title', b.title,
    'artist', b.artist,
    'album', b.album,
    'durationMs', b.duration_ms,
    'status', b.status,
    'votes', b.votes,
    'myVote', coalesce(b.my_vote, false),
    'myVoteSeq', b.my_vote_seq,
    'createdAt', b.created_at
  ) order by
    b.bucket,
    case when b.bucket = 1 then -b.votes else 0 end,
    case when b.bucket = 3 then null else b.created_at end asc,
    case when b.bucket = 3 then b.created_at else null end desc,
    b.id
  ), '[]'::jsonb)
  into items_json
  from bounded b;

  if my_role = 'HOST' then
    select coalesce(jsonb_agg(jsonb_build_object(
      'id', inv.id,
      'expiresAt', inv.expires_at,
      'maxUses', inv.max_uses,
      'usedCount', inv.used_count,
      'revoked', inv.revoked,
      'active', not inv.revoked and live and now_ts < inv.expires_at and inv.used_count < inv.max_uses
    ) order by inv.created_at desc, inv.id), '[]'::jsonb)
    into invites_json
    from ouvira.event_invites inv
    where inv.event_id = p_event;
  end if;

  return jsonb_build_object(
    'event', jsonb_build_object(
      'id', e.id,
      'name', e.name,
      'host', e.host,
      'role', my_role,
      'approval', e.approval,
      'perPerson', e.per_person,
      'open', e.open,
      'ended', e.ended,
      'live', live,
      'endsAt', e.ends_at,
      'serverNow', now_ts,
      'revision', e.revision,
      'currentItemId', e.current_item,
      'playbackState', case when live then e.playback_state else 'STOPPED' end,
      'positionMs', case when live then effective_pos else 0 end,
      'stateAt', e.state_at
    ),
    'members', members_json,
    'items', items_json,
    'invites', invites_json
  );
end $$;

-- Endpoints RPC públicos --------------------------------------------------------------------------

create function public.ouvira_event_list(p_profile uuid, p_device uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare now_ts timestamptz := clock_timestamp();
begin
  perform ouvira.event_require_caller(p_profile, p_device, false);
  return jsonb_build_object('events', (
    select coalesce(jsonb_agg(jsonb_build_object(
      'id', x.id,
      'name', x.name,
      'host', x.host,
      'role', x.role,
      'approval', x.approval,
      'open', x.open,
      'ended', x.ended,
      'live', x.live,
      'endsAt', x.ends_at,
      'memberCount', x.member_count,
      'itemCount', x.item_count,
      'revision', x.revision,
      'playbackState', case when x.live then x.playback_state else 'STOPPED' end
    ) order by x.live desc, x.created_at desc, x.id), '[]'::jsonb)
    from (
      select e.*, m.role,
        (not e.ended and now_ts < e.ends_at) as live,
        (select count(*) from ouvira.event_members m2 where m2.event_id = e.id and not m2.removed)::int as member_count,
        (select count(*) from ouvira.event_items i where i.event_id = e.id and i.status in ('WAITING','QUEUED','PLAYING'))::int as item_count
      from ouvira.event_members m
      join ouvira.events e on e.id = m.event_id
      where m.profile = p_profile and not m.removed
      order by (not e.ended and now_ts < e.ends_at) desc, e.created_at desc, e.id
      limit 50
    ) x
  ));
end $$;

create function public.ouvira_event_create(
  p_profile uuid,
  p_device uuid,
  p_name text,
  p_duration_minutes int default 240,
  p_approval boolean default false,
  p_per_person int default 3,
  p_invite_minutes int default 120,
  p_max_uses int default 10
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  now_ts timestamptz := clock_timestamp();
  room_id uuid;
  room_end timestamptz;
  inv_id uuid;
  inv_end timestamptz;
  code text;
  snap jsonb;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  if not ouvira.event_text_ok(trim(coalesce(p_name, '')), true, 80) then
    raise exception 'Nome da festa inválido' using errcode = '22023';
  end if;
  if p_duration_minutes is null or p_duration_minutes not between 5 and 1440
     or p_approval is null
     or p_per_person is null or p_per_person not between 1 and 20
     or p_invite_minutes is null or p_invite_minutes not between 1 and 1440
     or p_max_uses is null or p_max_uses not between 1 and 100 then
    raise exception 'Configuração da festa inválida' using errcode = '22023';
  end if;
  room_end := now_ts + make_interval(mins => p_duration_minutes);
  inv_end := least(room_end, now_ts + make_interval(mins => p_invite_minutes));
  code := replace(gen_random_uuid()::text, '-', '');

  insert into ouvira.events (host, name, approval, per_person, ends_at, created_at, state_at)
  values (p_profile, trim(p_name), p_approval, p_per_person, room_end, now_ts, now_ts)
  returning id into room_id;

  insert into ouvira.event_members (event_id, profile, role, joined_at)
  values (room_id, p_profile, 'HOST', now_ts);

  insert into ouvira.event_invites (event_id, code_hash, created_by, expires_at, max_uses, created_at)
  values (room_id, sha256(convert_to(code, 'UTF8')), p_profile, inv_end, p_max_uses, now_ts)
  returning id into inv_id;

  snap := ouvira.event_snapshot(room_id, p_profile);
  return snap || jsonb_build_object('invite', jsonb_build_object(
    'id', inv_id, 'code', code, 'expiresAt', inv_end, 'maxUses', p_max_uses, 'usedCount', 0, 'revoked', false
  ));
end $$;

create function public.ouvira_event_invite(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_expires_minutes int default 60,
  p_max_uses int default 5
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  e ouvira.events;
  now_ts timestamptz := clock_timestamp();
  inv_id uuid;
  inv_end timestamptz;
  code text;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_expires_minutes is null or p_expires_minutes not between 1 and 1440
     or p_max_uses is null or p_max_uses not between 1 and 100 then
    raise exception 'Convite inválido' using errcode = '22023';
  end if;
  inv_end := least(e.ends_at, now_ts + make_interval(mins => p_expires_minutes));
  code := replace(gen_random_uuid()::text, '-', '');
  insert into ouvira.event_invites (event_id, code_hash, created_by, expires_at, max_uses, created_at)
  values (p_event, sha256(convert_to(code, 'UTF8')), p_profile, inv_end, p_max_uses, now_ts)
  returning id into inv_id;
  update ouvira.events set revision = revision + 1 where id = p_event;
  return jsonb_build_object('invite', jsonb_build_object(
    'id', inv_id, 'code', code, 'expiresAt', inv_end, 'maxUses', p_max_uses, 'usedCount', 0, 'revoked', false
  ));
end $$;

create function public.ouvira_event_revoke_invite(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_invite uuid
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare e ouvira.events;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_invite is null then raise exception 'Convite inválido' using errcode = '22023'; end if;
  update ouvira.event_invites set revoked = true where id = p_invite and event_id = p_event;
  if found then update ouvira.events set revision = revision + 1 where id = p_event; end if;
  return jsonb_build_object('revoked', true);
end $$;

create function public.ouvira_event_join(
  p_profile uuid,
  p_device uuid,
  p_code text
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  normalized text := lower(regexp_replace(coalesce(p_code, ''), '\s+', '', 'g'));
  hash bytea;
  target_event uuid;
  e ouvira.events;
  inv ouvira.event_invites;
  existing ouvira.event_members;
  now_ts timestamptz := clock_timestamp();
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  if normalized !~ '^[0-9a-f]{32}$' then
    raise exception 'Convite inválido' using errcode = '22023';
  end if;
  hash := sha256(convert_to(normalized, 'UTF8'));

  -- Ordem fixa de trava: events -> event_invites.
  select i.event_id into target_event from ouvira.event_invites i where i.code_hash = hash;
  if target_event is null then raise exception 'Convite inválido' using errcode = '22023'; end if;

  select * into e from ouvira.events where id = target_event for update;
  if e.id is null or not ouvira.event_is_live(e) then
    raise exception 'Convite inválido ou festa encerrada' using errcode = '22023';
  end if;

  select * into inv from ouvira.event_invites where code_hash = hash for update;
  select * into existing from ouvira.event_members where event_id = e.id and profile = p_profile;

  if existing.profile is not null then
    if existing.removed then raise exception 'Acesso removido desta festa' using errcode = '42501'; end if;
    -- Já participa: reenvio idempotente sem gastar outro uso do convite.
    return ouvira.event_snapshot(e.id, p_profile);
  end if;

  if not e.open or inv.id is null or inv.revoked or now_ts >= inv.expires_at or inv.used_count >= inv.max_uses then
    raise exception 'Convite inválido ou expirado' using errcode = '22023';
  end if;

  insert into ouvira.event_members (event_id, profile, role, joined_at)
  values (e.id, p_profile, 'GUEST', now_ts);

  update ouvira.event_invites
  set used_count = used_count + 1, used_by = used_by || p_profile
  where id = inv.id;

  update ouvira.events set revision = revision + 1 where id = e.id;
  return ouvira.event_snapshot(e.id, p_profile);
end $$;

create function public.ouvira_event_get(
  p_profile uuid,
  p_device uuid,
  p_event uuid
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
begin
  perform ouvira.event_require_caller(p_profile, p_device, false);
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_request(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_item uuid,
  p_title text,
  p_artist text default '',
  p_album text default '',
  p_duration_ms bigint default 0
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  e ouvira.events;
  existing ouvira.event_items;
  clean_title text := trim(coalesce(p_title, ''));
  clean_artist text := coalesce(p_artist, '');
  clean_album text := coalesce(p_album, '');
  initial_status text;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if p_item is null then raise exception 'Pedido inválido' using errcode = '22023'; end if;
  if p_duration_ms is null or p_duration_ms not between 0 and 604800000 then
    raise exception 'Duração inválida' using errcode = '22023';
  end if;
  if not ouvira.event_text_ok(clean_title, true, 200)
     or not ouvira.event_text_ok(clean_artist, false, 200)
     or not ouvira.event_text_ok(clean_album, false, 200) then
    raise exception 'Metadados inválidos' using errcode = '22023';
  end if;

  select * into existing from ouvira.event_items where id = p_item;
  if existing.id is not null then
    if existing.event_id = p_event and existing.requested_by = p_profile
       and existing.title = clean_title and existing.artist = clean_artist
       and existing.album = clean_album and existing.duration_ms = p_duration_ms then
      return ouvira.event_snapshot(p_event, p_profile);
    end if;
    raise exception 'Pedido já usado com outro conteúdo' using errcode = '22023';
  end if;

  if p_profile <> e.host and (
    select count(*) from ouvira.event_items i
    where i.event_id = p_event and i.requested_by = p_profile and i.status in ('WAITING','QUEUED')
  ) >= e.per_person then
    raise exception 'Limite de pedidos atingido' using errcode = '22023';
  end if;

  initial_status := case when e.approval and p_profile <> e.host then 'WAITING' else 'QUEUED' end;
  insert into ouvira.event_items (id, event_id, requested_by, title, artist, album, duration_ms, status, created_at)
  values (p_item, p_event, p_profile, clean_title, clean_artist, clean_album, p_duration_ms, initial_status, clock_timestamp());

  update ouvira.events set revision = revision + 1 where id = p_event;
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_vote(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_item uuid,
  p_seq bigint,
  p_up boolean default true
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  changed boolean := false;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  perform ouvira.event_lock_member(p_event, p_profile, true);
  if p_item is null or p_seq is null or p_seq <= 0 or p_up is null then
    raise exception 'Voto inválido' using errcode = '22023';
  end if;
  if not exists (
    select 1 from ouvira.event_items i
    where i.id = p_item and i.event_id = p_event and i.status in ('WAITING','QUEUED')
  ) then
    raise exception 'Votação encerrada' using errcode = '22023';
  end if;

  insert into ouvira.event_votes as v (item_id, profile, seq, up)
  values (p_item, p_profile, p_seq, p_up)
  on conflict (item_id, profile) do update
    set seq = excluded.seq, up = excluded.up
    where excluded.seq > v.seq;
  changed := found;

  if changed then update ouvira.events set revision = revision + 1 where id = p_event; end if;
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_review(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_item uuid,
  p_accept boolean
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare e ouvira.events;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_item is null or p_accept is null then raise exception 'Pedido inválido' using errcode = '22023'; end if;

  update ouvira.event_items
  set status = case when p_accept then 'QUEUED' else 'REJECTED' end
  where id = p_item and event_id = p_event and status = 'WAITING';
  if found then update ouvira.events set revision = revision + 1 where id = p_event; end if;
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_advance(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_seen uuid default null
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  e ouvira.events;
  chosen uuid;
  now_ts timestamptz := clock_timestamp();
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;

  -- Dois avanços simultâneos pulam uma única faixa.
  if e.current_item is distinct from p_seen then
    return ouvira.event_snapshot(p_event, p_profile);
  end if;

  if e.current_item is not null then
    update ouvira.event_items set status = 'PLAYED' where id = e.current_item and event_id = p_event and status = 'PLAYING';
  end if;

  select i.id into chosen
  from ouvira.event_items i
  where i.event_id = p_event and i.status = 'QUEUED'
  order by (select count(*) from ouvira.event_votes v where v.item_id = i.id and v.up) desc, i.created_at asc, i.id asc
  limit 1;

  if chosen is not null then
    update ouvira.event_items set status = 'PLAYING' where id = chosen;
    update ouvira.events
    set current_item = chosen, playback_state = 'PLAYING', position_ms = 0, state_at = now_ts, revision = revision + 1
    where id = p_event;
  else
    update ouvira.events
    set current_item = null, playback_state = 'STOPPED', position_ms = 0, state_at = now_ts, revision = revision + 1
    where id = p_event;
  end if;

  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_playback(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_state text,
  p_position_ms bigint default 0
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  e ouvira.events;
  dur bigint;
  pos bigint;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_state is null or p_state not in ('STOPPED','PLAYING','PAUSED')
     or p_position_ms is null or p_position_ms not between 0 and 604800000 then
    raise exception 'Estado de reprodução inválido' using errcode = '22023';
  end if;
  if p_state in ('PLAYING','PAUSED') and e.current_item is null then
    raise exception 'Nenhuma faixa em reprodução' using errcode = '22023';
  end if;

  pos := p_position_ms;
  if p_state = 'STOPPED' then
    pos := 0;
  else
    select i.duration_ms into dur from ouvira.event_items i where i.id = e.current_item;
    if dur is not null and dur > 0 then pos := least(pos, dur); end if;
  end if;

  update ouvira.events
  set playback_state = p_state, position_ms = pos, state_at = clock_timestamp(), revision = revision + 1
  where id = p_event;
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_settings(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_open boolean default null,
  p_approval boolean default null,
  p_per_person int default null
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare e ouvira.events;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, true);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_per_person is not null and p_per_person not between 1 and 20 then
    raise exception 'Limite de pedidos inválido' using errcode = '22023';
  end if;

  update ouvira.events
  set open = coalesce(p_open, open),
      approval = coalesce(p_approval, approval),
      per_person = coalesce(p_per_person, per_person),
      revision = revision + 1
  where id = p_event;
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

create function public.ouvira_event_remove_member(
  p_profile uuid,
  p_device uuid,
  p_event uuid,
  p_target uuid
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare e ouvira.events;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  if p_target is null then raise exception 'Participante inválido' using errcode = '22023'; end if;
  e := ouvira.event_lock_member(p_event, p_profile, p_target <> p_profile);
  if p_target = e.host then raise exception 'O anfitrião não pode sair sem encerrar a sala' using errcode = '22023'; end if;
  if p_profile <> e.host and p_profile <> p_target then
    raise exception 'Sem permissão' using errcode = '42501';
  end if;

  update ouvira.event_members set removed = true
  where event_id = p_event and profile = p_target and not removed;
  if found then
    delete from ouvira.event_votes v using ouvira.event_items i
    where i.id = v.item_id and i.event_id = p_event and v.profile = p_target;
    update ouvira.events set revision = revision + 1 where id = p_event;
  end if;
  return jsonb_build_object('removed', true);
end $$;

create function public.ouvira_event_end(
  p_profile uuid,
  p_device uuid,
  p_event uuid
) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare e ouvira.events;
begin
  perform ouvira.event_require_caller(p_profile, p_device, true);
  e := ouvira.event_lock_member(p_event, p_profile, false);
  if e.host <> p_profile then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if not e.ended then
    update ouvira.event_items set status = 'PLAYED'
    where event_id = p_event and status = 'PLAYING';
    update ouvira.event_invites set revoked = true where event_id = p_event and not revoked;
    update ouvira.events
    set ended = true, open = false, current_item = null, playback_state = 'STOPPED',
        position_ms = 0, state_at = clock_timestamp(), revision = revision + 1
    where id = p_event;
  end if;
  return ouvira.event_snapshot(p_event, p_profile);
end $$;

-- RLS e privilégios mínimos -----------------------------------------------------------------------
do $$ declare who text; t text; f regprocedure; begin
  for t in select unnest(array['events','event_members','event_invites','event_items','event_votes']) loop
    execute format('alter table ouvira.%I enable row level security', t);
  end loop;
  for who in select 'public' union all select quote_ident(rolname) from pg_roles where rolname in ('anon','authenticated','service_role') loop
    execute format('revoke all on ouvira.events, ouvira.event_members, ouvira.event_invites, ouvira.event_items, ouvira.event_votes from %s', who);
    for f in select p.oid::regprocedure from pg_proc p where
        (p.pronamespace = 'ouvira'::regnamespace and p.proname in (
          'event_text_ok','event_display_name','event_is_live','event_require_caller','event_lock_member','event_snapshot'))
        or (p.pronamespace = 'public'::regnamespace and p.proname like 'ouvira\_event\_%') loop
      execute format('revoke all on function %s from %s', f, who);
    end loop;
  end loop;
end $$;

grant execute on function
  public.ouvira_event_list,
  public.ouvira_event_create,
  public.ouvira_event_invite,
  public.ouvira_event_revoke_invite,
  public.ouvira_event_join,
  public.ouvira_event_get,
  public.ouvira_event_request,
  public.ouvira_event_vote,
  public.ouvira_event_review,
  public.ouvira_event_advance,
  public.ouvira_event_playback,
  public.ouvira_event_settings,
  public.ouvira_event_remove_member,
  public.ouvira_event_end
to authenticated;

commit;
