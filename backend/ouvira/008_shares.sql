-- Ouvira 0.2.4: seleções compartilhadas em um grupo, só com metadados. Contrato em docs/contrato-0.2.4.md.
-- Aplicar depois de 001..007, com o mesmo papel. Pode ser reaplicado. Reaplicar a 007 fecha estas RPC: reaplique a 008 em seguida.
-- Erros: 42501 = sem acesso (inclui grupo ou seleção que o perfil não pode ver); 22023 = pedido inválido ou limite.
--
-- Regra padrão, sem mudar as funções da 001:
--   ler ........ integrante direto e atual do grupo, inclusive convidado, salvo regra ou bloqueio contra VIEW
--   publicar ... quem tem ADD_TRACK: proprietário, administrador, moderador e colaborador. MEMBER lê, mas só publica
--                se for promovido a colaborador ou receber uma regra ALLOW
--   remover .... o autor, enquanto integrante, ou quem tem MANAGE_RULES (o mesmo poder que revoga compartilhamentos na 001)
-- O proprietário de um nível superior vê a lista do subgrupo para poder remover; para abrir ou publicar, precisa participar dele.
-- Nada passa de um grupo para os subgrupos, nem o contrário.
--
-- Limites: 100 seleções por grupo, 30 por autor em cada grupo e 60 novas por autor em 24 horas, somando os grupos.
begin;

-- O id só é único dentro do grupo, para não revelar nem reservar seleções de outro.
-- A remoção apaga nome e conteúdo e mantém a linha: um envio atrasado não publica de novo.
create table if not exists ouvira.selections (
  group_id uuid references ouvira.groups on delete cascade, id uuid,
  author uuid not null references ouvira.profiles on delete cascade,
  name text, body jsonb, tracks int, created timestamptz not null default clock_timestamp(),
  primary key (group_id, id),
  check (num_nonnulls(name, body, tracks) in (0, 3))
);
create index if not exists selections_author on ouvira.selections (author, created);
alter table ouvira.selections enable row level security;

-- Uso interno ---------------------------------------------------------------------------------------

-- O limite vale para o JSON compacto que o cliente envia. O texto de jsonb tem 8 espaços a mais por faixa,
-- porque collection_ref exige exatamente os quatro campos.
create or replace function ouvira.share_check(b jsonb) returns void language plpgsql immutable set search_path = '' as $$
declare amount int; good boolean := false;
begin
  if jsonb_typeof(b) = 'object' and jsonb_typeof(b -> 'items') = 'array' then
    amount := jsonb_array_length(b -> 'items');
    if b - 'items' = '{}'::jsonb and amount between 1 and 500 and octet_length(b::text) - 8 * amount <= 262144 then
      good := not exists (select 1 from jsonb_array_elements(b -> 'items') t where ouvira.collection_ref(t) is not true);
    end if;
  end if;
  if not good then raise exception 'Seleção inválida' using errcode = '22023'; end if;
end $$;

-- As decisões passam por decide_at, com regras, bloqueios e prazos da 001. A origem é fixa e não identifica ninguém.
create or replace function ouvira.share_views(p uuid, g uuid, s uuid) returns boolean language sql stable security definer set search_path = '' as $$
  select (ouvira.decide_at(p, 'VIEW', g, 'ouvira.selection', s::text, s::text, clock_timestamp())).status = 'ALLOWED' $$;

create or replace function ouvira.share_removes(p uuid, g uuid, author uuid) returns boolean language sql stable security definer set search_path = '' as $$
  select author = p and exists (select 1 from ouvira.members m where m.group_id = g and m.profile = p and (m.until is null or clock_timestamp() < m.until))
    or ouvira.can(p, g, 'MANAGE_RULES') $$;

-- RPC -----------------------------------------------------------------------------------------------

create or replace function public.ouvira_share_list(p_profile uuid, p_device uuid, p_group uuid) returns jsonb
language plpgsql stable security definer set search_path = '' as $$
begin
  perform ouvira.org_reader(p_profile, p_device);
  if ouvira.authority(p_profile, p_group) is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  return jsonb_build_object('items', (select coalesce(jsonb_agg(jsonb_build_object('id', x.id, 'name', x.name, 'count', x.tracks,
      'mine', x.author = p_profile, 'canRemove', x.removable) order by x.created desc, x.id), '[]')
    from (select s.id, s.name, s.tracks, s.author, s.created, ouvira.share_removes(p_profile, p_group, s.author) as removable
      from ouvira.selections s where s.group_id = p_group and s.body is not null) x
    where x.removable or ouvira.share_views(p_profile, p_group, x.id)));
end $$;

-- org_writer coloca em fila as mudanças da organização: perder o acesso, publicar e remover nunca se cruzam.
create or replace function public.ouvira_share_publish(p_profile uuid, p_device uuid, p_group uuid, p_id uuid, p_name text, p_body jsonb) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare title text := trim(p_name); old ouvira.selections;
begin
  perform ouvira.org_writer(p_profile, p_device, p_group);
  if (ouvira.decide_at(p_profile, 'ADD_TRACK', p_group, 'ouvira.selection', null, null, clock_timestamp())).status is distinct from 'ALLOWED'
    then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if p_id is null or ouvira.collection_text(to_jsonb(title), true, 64) is not true then raise exception 'Seleção inválida' using errcode = '22023'; end if;
  perform ouvira.share_check(p_body);

  select * into old from ouvira.selections s where s.group_id = p_group and s.id = p_id;
  if found then
    if old.author = p_profile and old.name = title and old.body = p_body then return jsonb_build_object('id', p_id); end if;
    raise exception 'Identificador já usado. Publique como uma nova seleção' using errcode = '22023';
  end if;

  perform pg_advisory_xact_lock(hashtextextended('ouvira.share.' || p_profile, 0));
  if (select count(*) from ouvira.selections s where s.group_id = p_group and s.body is not null) >= 100
    then raise exception 'Limite de 100 seleções por grupo atingido' using errcode = '22023'; end if;
  if (select count(*) from ouvira.selections s where s.group_id = p_group and s.author = p_profile and s.body is not null) >= 30
    then raise exception 'Limite de 30 seleções suas neste grupo atingido' using errcode = '22023'; end if;
  if (select count(*) from ouvira.selections s where s.author = p_profile and s.created > clock_timestamp() - interval '24 hours') >= 60
    then raise exception 'Limite diário de novas seleções atingido' using errcode = '22023'; end if;

  -- decide_at só libera VIEW do que consta em shares: uma linha por grupo, sem herança, cobre as seleções dele.
  insert into ouvira.shares (group_id, source) select p_group, 'ouvira.selection' where not exists (select 1 from ouvira.shares x
    where x.group_id = p_group and x.source = 'ouvira.selection' and x.track is null and x.playlist is null and x.until is null);
  insert into ouvira.selections (group_id, id, author, name, body, tracks)
    values (p_group, p_id, p_profile, title, p_body, jsonb_array_length(p_body -> 'items'));
  perform ouvira.log(p_profile, p_group, 'share_publish');
  return jsonb_build_object('id', p_id);
end $$;

-- Seleção inexistente, removida ou sem acesso dão a mesma resposta.
create or replace function public.ouvira_share_get(p_profile uuid, p_device uuid, p_group uuid, p_id uuid) returns jsonb
language plpgsql stable security definer set search_path = '' as $$
declare x ouvira.selections;
begin
  perform ouvira.org_reader(p_profile, p_device);
  select * into x from ouvira.selections s where s.group_id = p_group and s.id = p_id and s.body is not null;
  if not found or ouvira.share_views(p_profile, p_group, p_id) is not true then raise exception 'Sem permissão' using errcode = '42501'; end if;
  return jsonb_build_object('id', x.id, 'name', x.name, 'body', x.body, 'mine', x.author = p_profile,
    'canRemove', ouvira.share_removes(p_profile, p_group, x.author));
end $$;

-- Repetir a remoção dá a mesma resposta a quem podia remover.
create or replace function public.ouvira_share_remove(p_profile uuid, p_device uuid, p_group uuid, p_id uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare x ouvira.selections;
begin
  perform ouvira.org_writer(p_profile, p_device, p_group);
  select * into x from ouvira.selections s where s.group_id = p_group and s.id = p_id;
  if not found or ouvira.share_removes(p_profile, p_group, x.author) is not true then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if x.body is not null then
    update ouvira.selections s set name = null, body = null, tracks = null where s.group_id = p_group and s.id = p_id;
    perform ouvira.log(p_profile, p_group, 'share_remove');
  end if;
  return jsonb_build_object('removed', true);
end $$;

-- Privilégios, no mesmo estado final da 007: só authenticated, só as RPC ------------------------------
revoke all on ouvira.selections from public, anon, authenticated, service_role;
revoke all on function ouvira.share_check, ouvira.share_views, ouvira.share_removes,
  public.ouvira_share_list, public.ouvira_share_publish, public.ouvira_share_get, public.ouvira_share_remove
  from public, anon, authenticated, service_role;
grant execute on function public.ouvira_share_list, public.ouvira_share_publish, public.ouvira_share_get, public.ouvira_share_remove to authenticated;
commit;
