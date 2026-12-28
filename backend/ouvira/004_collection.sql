-- Ouvira 0.2.2. Coleção privada por perfil, sobre 001_access.sql e 002_sync.sql.
-- Cada tipo tem uma versão independente. Uma versão sem corpo registra a remoção.
begin;

create table ouvira.collection_snapshots (
  profile uuid references ouvira.profiles on delete cascade,
  kind text check (kind in ('playlists', 'favorites', 'history', 'library')),
  version bigint not null check (version > 0),
  body jsonb,
  primary key (profile, kind)
);

create table ouvira.collection_operations (
  profile uuid references ouvira.profiles on delete cascade,
  op uuid,
  request bytea not null,
  version bigint,
  primary key (profile, op)
);

alter table ouvira.collection_snapshots enable row level security;
alter table ouvira.collection_operations enable row level security;

create function ouvira.collection_need_device(p_profile uuid, p_device uuid) returns void
language plpgsql volatile set search_path = '' as $$
begin
  perform ouvira.need_profile(p_profile);
  perform 1 from ouvira.sync_devices d
    where d.id = p_device and d.profile = p_profile and d.revoked is null for share;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
end $$;

create function ouvira.collection_text(j jsonb, required boolean, most int) returns boolean
language sql immutable set search_path = '' as $$
  select ouvira.sync_text(j, required, most) and (j #>> '{}') !~* all (array[
      '[[:cntrl:]\\]', '(^|\s)/\S', '[^\s@]+@[^\s@]+',
      '\m([a-z0-9-]+\.)+[a-z]{2,63}([/?#]|$)',
      '\m([0-9]{1,3}\.){3}[0-9]{1,3}([/:]|$)', '(^|\s)[^/\s]+/[^/\s]+/\S',
      '\m[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\M',
      '\m(bearer\s|sb_(secret|publishable)_|eyj[a-z0-9_-]+\.[a-z0-9_-]+\.)',
      '\m(access_token|refresh_token|id_token|api_key)[=:]'
    ]) $$;

create function ouvira.collection_ref(j jsonb) returns boolean
language sql immutable set search_path = '' as $$
  select case when jsonb_typeof(j) is distinct from 'object' then false else
    j - array['title', 'artist', 'album', 'durationMs'] = '{}'::jsonb
    and ouvira.collection_text(j -> 'title', true, 200)
    and ouvira.collection_text(j -> 'artist', false, 200)
    and ouvira.collection_text(j -> 'album', false, 200)
    and ouvira.sync_integer(j -> 'durationMs', 604800000)
  end $$;

create function ouvira.collection_check(k text, b jsonb) returns void
language plpgsql immutable set search_path = '' as $$
declare entry jsonb; total int := 0; names text[] := '{}'; label text;
begin
  if jsonb_typeof(b) is distinct from 'object' or octet_length(b::text) > 1000000
    or b - 'items' <> '{}'::jsonb or jsonb_typeof(b -> 'items') is distinct from 'array' then
    raise exception 'Coleção inválida' using errcode = '22023';
  end if;
  if jsonb_array_length(b -> 'items') > (case when k = 'playlists' then 100 else 2500 end) then
    raise exception 'Coleção excede o limite de itens' using errcode = '22023';
  end if;
  for entry in select value from jsonb_array_elements(b -> 'items') loop
    if jsonb_typeof(entry) is distinct from 'object' then
      raise exception 'Item de coleção inválido' using errcode = '22023';
    end if;
    if k = 'playlists' then
      if (entry - array['name', 'tracks'] = '{}'::jsonb
        and ouvira.collection_text(entry -> 'name', true, 80)
        and jsonb_typeof(entry -> 'tracks') = 'array') is not true then
        raise exception 'Playlist inválida' using errcode = '22023';
      end if;
      total := total + jsonb_array_length(entry -> 'tracks');
      label := entry ->> 'name';
      if label = any(names) or jsonb_array_length(entry -> 'tracks') > 500 or total > 2500
        or exists (select 1 from jsonb_array_elements(entry -> 'tracks') t where ouvira.collection_ref(t) is not true) then
        raise exception 'Faixas ou nome da playlist inválidos' using errcode = '22023';
      end if;
      names := array_append(names, label);
    elsif k = 'history' then
      if (entry - array['track', 'plays', 'playedAt'] = '{}'::jsonb
        and ouvira.collection_ref(entry -> 'track')
        and ouvira.sync_integer(entry -> 'plays', 2147483647)
        and case when jsonb_typeof(entry -> 'playedAt') = 'number' and (entry ->> 'playedAt') ~ '^[0-9]{1,15}$'
          then (entry ->> 'playedAt')::bigint between 1 and 253402300799999 else false end) is not true then
        raise exception 'Registro de histórico inválido' using errcode = '22023';
      end if;
    elsif ouvira.collection_ref(entry) is not true then
      raise exception 'Referência de faixa inválida' using errcode = '22023';
    end if;
  end loop;
end $$;

-- Ler exige o tipo escolhido. Enviar devolve apenas a versão, inclusive em conflito.
create function public.ouvira_collection_pull(p_profile uuid, p_device uuid, p_kind text) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare current ouvira.collection_snapshots;
begin
  perform ouvira.collection_need_device(p_profile, p_device);
  if (p_kind in ('playlists', 'favorites', 'history', 'library')) is not true then
    raise exception 'Tipo de coleção inválido' using errcode = '22023';
  end if;
  select * into current from ouvira.collection_snapshots s where s.profile = p_profile and s.kind = p_kind;
  return jsonb_build_object('kind', p_kind, 'version', coalesce(current.version, 0), 'body', current.body);
end $$;

create function public.ouvira_collection_push(p_profile uuid, p_device uuid, p_kind text, p_op uuid, p_base bigint, p_body jsonb) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  content jsonb := nullif(p_body, 'null'::jsonb);
  fingerprint bytea; past ouvira.collection_operations;
  current ouvira.collection_snapshots; current_version bigint; applied_version bigint;
begin
  perform ouvira.collection_need_device(p_profile, p_device);
  if (p_kind in ('playlists', 'favorites', 'history', 'library')) is not true
    or p_op is null or p_base is null or p_base < 0 or (content is null and p_base = 0) then
    raise exception 'Operação de coleção inválida' using errcode = '22023';
  end if;
  if content is not null then perform ouvira.collection_check(p_kind, content); end if;
  fingerprint := sha256(convert_to(jsonb_build_array(p_kind, p_base, content)::text, 'UTF8'));

  -- Serializa a atualização e o recibo, inclusive ao criar a primeira versão.
  perform pg_advisory_xact_lock(hashtextextended('ouvira.collection.' || p_profile, 0));
  select * into past from ouvira.collection_operations o where o.profile = p_profile and o.op = p_op;
  if found and past.request <> fingerprint then
    raise exception 'Operação já usada com outro conteúdo' using errcode = '22023';
  end if;
  select * into current from ouvira.collection_snapshots s where s.profile = p_profile and s.kind = p_kind;
  current_version := coalesce(current.version, 0);
  if past.op is not null then
    applied_version := past.version;
  else
    if current_version > 0 and p_base <= current_version and current.body is not distinct from content then
      applied_version := current_version;
    elsif p_base = current_version then
      applied_version := current_version + 1;
      insert into ouvira.collection_snapshots (profile, kind, version, body) values (p_profile, p_kind, applied_version, content)
        on conflict (profile, kind) do update set version = excluded.version, body = excluded.body;
    end if;
    insert into ouvira.collection_operations (profile, op, request, version) values (p_profile, p_op, fingerprint, applied_version);
  end if;
  return jsonb_build_object('kind', p_kind, 'status', case when applied_version is null then 'conflict' else 'applied' end,
    'version', coalesce(applied_version, current_version));
end $$;

revoke all on ouvira.collection_snapshots, ouvira.collection_operations from public, anon, authenticated, service_role;
revoke all on function ouvira.collection_need_device, ouvira.collection_text, ouvira.collection_ref, ouvira.collection_check,
  public.ouvira_collection_pull, public.ouvira_collection_push from public, anon, authenticated, service_role;
grant execute on function public.ouvira_collection_pull, public.ouvira_collection_push to authenticated;
commit;
