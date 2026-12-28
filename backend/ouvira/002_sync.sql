-- Ouvira 0.2.1: sincronização de filas entre aparelhos do mesmo perfil. Contrato em docs/sync-v1.md.
-- Rascunho local. Nunca foi aplicado em servidor. Requer 001_access.sql.
-- O cliente não acessa estas tabelas: usa só as seis funções RPC do esquema public.
-- Erros: 42501 = sem acesso (perfil alheio, aparelho desconhecido ou revogado); 22023 = pedido inválido, não repetir igual.
begin;

-- Último número de alteração por perfil. A linha fica travada até o commit de cada push: a ordem dos
-- números é a ordem em que ficam visíveis, e um pull nunca avança além de uma alteração ainda pendente.
create table ouvira.sync_heads (
  profile uuid primary key references ouvira.profiles on delete cascade,
  seq bigint not null default 0
);
create table ouvira.sync_devices (
  id uuid primary key, profile uuid not null references ouvira.profiles on delete cascade,
  label text not null, created timestamptz not null default now(), revoked timestamptz
);
create index on ouvira.sync_devices (profile);
-- O id só é único dentro do perfil, para não revelar nem reservar documentos de outra conta.
create table ouvira.sync_documents (
  profile uuid references ouvira.profiles on delete cascade, id uuid,
  version bigint not null check (version > 0), seq bigint not null, deleted boolean not null, body jsonb,
  primary key (profile, id), unique (profile, seq), check (deleted = (body is null))
);
-- Guarda o resumo do pedido, não o conteúdo. `seq` nulo indica conflito.
create table ouvira.sync_operations (
  profile uuid references ouvira.profiles on delete cascade, op uuid,
  request bytea not null, seq bigint, at timestamptz not null default now(),
  primary key (profile, op)
);

-- Validação do conteúdo -----------------------------------------------------------------------------

create function ouvira.sync_integer(j jsonb, most bigint) returns boolean language sql immutable set search_path = '' as $$
  select case when jsonb_typeof(j) = 'number' and j::text ~ '^[0-9]{1,12}$' then j::text::bigint <= most else false end $$;

-- Recusa e-mail, URI, link sem esquema e caminho local. Nomes como AC/DC e 50/50 são válidos.
create function ouvira.sync_text(j jsonb, required boolean, most int) returns boolean language sql immutable set search_path = '' as $$
  select case when jsonb_typeof(j) is distinct from 'string' then false
    when length(j #>> '{}') > most then false
    when required and (j #>> '{}') !~ '\S' then false
    else (j #>> '{}') !~* all (array[
      '[^\s@]@[^\s@]+\.[^\s@]+',
      '[a-z][a-z0-9+.-]*://',
      '\m(content|file|mailto|magnet|blob|urn|spotify):\S',
      '\mdata:[a-z]+/',
      '\mwww\.\S',
      '\m[a-z0-9-]+\.(com|net|org|app|io|gl|be|br|ly|co)(:[0-9]+)?/\S',
      '\m[a-z]:[\\/]',
      '\\\\\S',
      '(^|[\s"''(])~?/(storage|sdcard|emulated|data|mnt|media|home|users|volumes|private|system|root|var|tmp|etc)(/|$)',
      '(^|[\s"''(])~/',
      '[\\/][^\\/]*\.(mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc|m3u8?)\s*$'
    ]) end $$;

create function ouvira.check_queue(b jsonb) returns void language plpgsql immutable set search_path = '' as $$
declare amount int; good boolean;
begin
  -- As comparações de tipo tratam campo ausente como inválido. A mensagem nunca repete o conteúdo.
  good := case when jsonb_typeof(b) is distinct from 'object' then false
    else b - array['kind','name','items','current','positionMs','shuffle','repeat'] = '{}'::jsonb
      and b -> 'kind' is not distinct from '"queue"'::jsonb and ouvira.sync_text(b -> 'name', true, 80)
      and jsonb_typeof(b -> 'items') is not distinct from 'array' and jsonb_typeof(b -> 'shuffle') is not distinct from 'boolean'
      and ouvira.sync_integer(b -> 'positionMs', 604800000) and ouvira.sync_integer(b -> 'repeat', 2) end;
  if good then
    amount := jsonb_array_length(b -> 'items');
    good := amount between 1 and 500 and ouvira.sync_integer(b -> 'current', amount - 1);
  end if;
  if good then
    select bool_and(case when jsonb_typeof(i) <> 'object' then false
      else i - array['id','title','artist','album','durationMs'] = '{}'::jsonb
        and jsonb_typeof(i -> 'id') is not distinct from 'string'
        and (i ->> 'id') ~* '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
        and ouvira.sync_text(i -> 'title', true, 200) and ouvira.sync_text(i -> 'artist', false, 200)
        and ouvira.sync_text(i -> 'album', false, 200) and ouvira.sync_integer(i -> 'durationMs', 604800000) end)
      and count(distinct lower(i ->> 'id')) = amount into good from jsonb_array_elements(b -> 'items') i;
  end if;
  if good is not true then raise exception 'Fila inválida' using errcode = '22023'; end if;
end $$;

-- Uso interno ---------------------------------------------------------------------------------------

create function ouvira.need_profile(p uuid) returns void language plpgsql stable security definer set search_path = '' as $$
begin
  if ouvira.owns(p) is not true then raise exception 'Sem permissão' using errcode = '42501'; end if;
end $$;

create function ouvira.sync_json(d ouvira.sync_documents) returns jsonb language sql immutable set search_path = '' as $$
  select jsonb_build_object('id', d.id, 'version', d.version, 'seq', d.seq, 'deleted', d.deleted, 'body', d.body) $$;

-- RPC -----------------------------------------------------------------------------------------------

create function public.ouvira_profiles() returns jsonb language plpgsql stable security definer set search_path = '' as $$
begin
  if auth.uid() is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  return jsonb_build_object('profiles', (select coalesce(jsonb_agg(jsonb_build_object('id', p.id, 'name', p.name) order by p.name, p.id), '[]')
    from ouvira.profiles p where p.account = auth.uid()));
end $$;

create function public.ouvira_register(p_name text, p_profile uuid, p_device uuid, p_label text) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare d ouvira.sync_devices; target uuid := p_profile;
begin
  if auth.uid() is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_profile is not null then perform ouvira.need_profile(p_profile); end if;
  if p_device is null or p_label is null or p_label !~ '\S' or length(p_label) > 64 then raise exception 'Aparelho inválido' using errcode = '22023'; end if;
  -- Dois envios simultâneos do mesmo aparelho não podem criar dois perfis.
  perform pg_advisory_xact_lock(hashtextextended('ouvira.device.' || p_device, 0));
  select * into d from ouvira.sync_devices x where x.id = p_device;
  if d.id is not null then
    if ouvira.owns(d.profile) is not true or d.revoked is not null or d.profile <> p_profile
      then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
    target := d.profile;
  else
    if target is null then
      if p_name is null or p_name !~ '\S' or length(trim(p_name)) > 64 then raise exception 'Nome inválido' using errcode = '22023'; end if;
      insert into ouvira.profiles (account, name) values (auth.uid(), trim(p_name)) returning id into target;
    end if;
    insert into ouvira.sync_heads (profile) values (target) on conflict do nothing;
    insert into ouvira.sync_devices (id, profile, label) values (p_device, target, trim(p_label));
  end if;
  return jsonb_build_object('device', p_device,
    'profile', (select jsonb_build_object('id', p.id, 'name', p.name) from ouvira.profiles p where p.id = target));
end $$;

create function public.ouvira_devices(p_profile uuid) returns jsonb language plpgsql stable security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p_profile);
  return jsonb_build_object('devices', (select coalesce(jsonb_agg(jsonb_build_object('id', d.id, 'label', d.label, 'revoked', d.revoked is not null)
    order by d.created, d.id), '[]') from ouvira.sync_devices d where d.profile = p_profile));
end $$;

create function public.ouvira_revoke(p_profile uuid, p_device uuid) returns jsonb language plpgsql volatile security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p_profile);
  update ouvira.sync_devices d set revoked = coalesce(d.revoked, clock_timestamp()) where d.id = p_device and d.profile = p_profile;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
  return jsonb_build_object('revoked', true);
end $$;

-- Até 50 documentos ou cerca de 2 MB por página, sempre ao menos um. O cursor é o último número entregue.
create function public.ouvira_pull(p_profile uuid, p_device uuid, p_after bigint) returns jsonb
language plpgsql stable security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p_profile);
  if not exists (select 1 from ouvira.sync_devices d where d.id = p_device and d.profile = p_profile and d.revoked is null)
    then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
  -- Cursor à frente do servidor indica banco restaurado. Aceitá-lo esconderia alterações futuras.
  if p_after is null or p_after < 0 or p_after > (select h.seq from ouvira.sync_heads h where h.profile = p_profile)
    then raise exception 'Cursor inválido' using errcode = '22023'; end if;
  return (
    with found as (
      select d as doc, d.seq, octet_length(d.body::text) as size from ouvira.sync_documents d
        where d.profile = p_profile and d.seq > p_after order by d.seq limit 51
    ), sized as (
      select f.doc, f.seq, row_number() over w as place, sum(coalesce(f.size, 0)) over w as total from found f window w as (order by f.seq)
    ), page as (select * from sized s where s.place = 1 or s.place <= 50 and s.total <= 2000000)
    select jsonb_build_object('cursor', coalesce(max(g.seq), p_after), 'more', count(*) < (select count(*) from found),
      'documents', coalesce(jsonb_agg(ouvira.sync_json(g.doc) order by g.seq), '[]')) from page g);
end $$;

create function public.ouvira_push(p_profile uuid, p_device uuid, p_op uuid, p_id uuid, p_base bigint, p_body jsonb, p_deleted boolean) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  content jsonb := nullif(p_body, 'null'::jsonb); fingerprint bytea; past ouvira.sync_operations;
  current_version bigint; next_seq bigint;
begin
  perform ouvira.need_profile(p_profile);
  -- A trava compartilhada faz uma revogação simultânea valer antes ou depois deste push, nunca no meio.
  perform 1 from ouvira.sync_devices d where d.id = p_device and d.profile = p_profile and d.revoked is null for share;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
  if p_op is null or p_id is null or p_deleted is null or p_base is null or p_base < 0 or p_deleted and (p_base = 0 or content is not null)
    then raise exception 'Operação inválida' using errcode = '22023'; end if;
  if not p_deleted then perform ouvira.check_queue(content); end if;
  fingerprint := sha256(convert_to(jsonb_build_array(p_id, p_base, p_deleted, content)::text, 'UTF8'));

  -- Daqui até o commit, os pushes do mesmo perfil entram em fila.
  perform 1 from ouvira.sync_heads h where h.profile = p_profile for update;
  select * into past from ouvira.sync_operations o where o.profile = p_profile and o.op = p_op;
  if past.op is not null then
    if past.request <> fingerprint then raise exception 'Operação já usada com outro conteúdo' using errcode = '22023'; end if;
    next_seq := past.seq;
  else
    select d.version into current_version from ouvira.sync_documents d where d.profile = p_profile and d.id = p_id;
    if coalesce(current_version, 0) = p_base then
      update ouvira.sync_heads h set seq = h.seq + 1 where h.profile = p_profile returning h.seq into next_seq;
      insert into ouvira.sync_documents as d (profile, id, version, seq, deleted, body) values (p_profile, p_id, p_base + 1, next_seq, p_deleted, content)
        on conflict (profile, id) do update set version = excluded.version, seq = excluded.seq, deleted = excluded.deleted, body = excluded.body;
    end if;
    insert into ouvira.sync_operations (profile, op, request, seq) values (p_profile, p_op, fingerprint, next_seq);
  end if;
  if next_seq is null then
    return jsonb_build_object('status', 'conflict', 'document',
      (select ouvira.sync_json(d) from ouvira.sync_documents d where d.profile = p_profile and d.id = p_id));
  end if;
  -- No reenvio, o resultado original é refeito do próprio pedido, mesmo que o documento já tenha mudado.
  return jsonb_build_object('status', 'applied', 'document',
    ouvira.sync_json(row(p_profile, p_id, p_base + 1, next_seq, p_deleted, content)::ouvira.sync_documents));
end $$;

-- Privilégios ---------------------------------------------------------------------------------------
-- O Supabase concede tudo por padrão em objetos novos. Aqui só `authenticated` executa, e só as RPC.
-- RLS sem política: mesmo um grant acidental nas tabelas não mostra linha alguma.
do $$ declare who text; t text; f regprocedure; begin
  for t in select unnest(array['sync_heads','sync_devices','sync_documents','sync_operations']) loop
    execute format('alter table ouvira.%I enable row level security', t);
  end loop;
  for who in select 'public' union all select quote_ident(rolname) from pg_roles where rolname in ('anon','authenticated','service_role') loop
    execute format('revoke all on ouvira.sync_heads, ouvira.sync_devices, ouvira.sync_documents, ouvira.sync_operations from %s', who);
    for f in select p.oid::regprocedure from pg_proc p where p.pronamespace = 'ouvira'::regnamespace
          and p.proname in ('sync_integer','sync_text','check_queue','need_profile','sync_json')
        or p.pronamespace = 'public'::regnamespace
          and p.proname in ('ouvira_profiles','ouvira_register','ouvira_devices','ouvira_revoke','ouvira_pull','ouvira_push') loop
      execute format('revoke all on function %s from %s', f, who);
    end loop;
  end loop;
end $$;
grant execute on function public.ouvira_profiles, public.ouvira_register, public.ouvira_devices, public.ouvira_revoke,
  public.ouvira_pull, public.ouvira_push to authenticated;
commit;
