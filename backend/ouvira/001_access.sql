-- Ouvira 0.2.0: perfis, grupos, regras de acesso e festas.
-- Rascunho local. Nunca foi aplicado em servidor. Requer auth.users e auth.uid() do Supabase.
-- Clientes só leem as tabelas; toda mudança passa pelas funções abaixo, que conferem o poder atual.
-- `source` e `track` são referências opacas: não enviar e-mail, caminho local, URL ou token.
begin;
create schema ouvira;

create type ouvira.role as enum ('GUEST','MEMBER','COLLABORATOR','MODERATOR','ADMIN','OWNER');
create type ouvira.action as enum ('VIEW','LISTEN','OFFLINE','EXPORT','ADD_TRACK','EDIT_PLAYLIST','INVITE','MANAGE_MEMBERS','MANAGE_RULES','HOST_PARTY','MODERATE_PARTY');
create type ouvira.effect as enum ('ALLOW','DENY','APPROVAL');

create table ouvira.profiles (
  id uuid primary key default gen_random_uuid(),
  account uuid not null default auth.uid() references auth.users on delete cascade,
  name text not null check (length(trim(name)) between 1 and 64)
);
create index on ouvira.profiles (account);
create table ouvira.groups (
  id uuid primary key default gen_random_uuid(),
  name text not null check (length(trim(name)) between 1 and 64),
  parent uuid references ouvira.groups on delete restrict,
  check (parent <> id)
);
create index on ouvira.groups (parent);
create table ouvira.members (
  group_id uuid references ouvira.groups on delete cascade,
  profile uuid references ouvira.profiles on delete cascade,
  role ouvira.role not null, until timestamptz,
  primary key (group_id, profile)
);
create index on ouvira.members (profile);
create table ouvira.shares (
  id uuid primary key default gen_random_uuid(), group_id uuid not null references ouvira.groups on delete cascade,
  source text not null, track text, playlist text, inherit boolean not null default false, until timestamptz
);
create index on ouvira.shares (group_id, source);
create table ouvira.rules (
  id uuid primary key default gen_random_uuid(), group_id uuid not null references ouvira.groups on delete cascade,
  action ouvira.action not null, effect ouvira.effect not null,
  profile uuid references ouvira.profiles on delete cascade, playlist text, track text, source text,
  inherit boolean not null default true, starts timestamptz, until timestamptz, check (starts < until)
);
create index on ouvira.rules (group_id, action);
create table ouvira.exceptions (
  id uuid primary key default gen_random_uuid(), rule uuid not null references ouvira.rules on delete cascade,
  group_id uuid not null references ouvira.groups on delete cascade,
  profile uuid not null references ouvira.profiles on delete cascade,
  track text not null, action ouvira.action not null, until timestamptz,
  unique (rule, group_id, profile, track)
);
create table ouvira.source_blocks (
  id uuid primary key default gen_random_uuid(), group_id uuid not null references ouvira.groups on delete cascade,
  source text not null, profile uuid references ouvira.profiles on delete cascade, action ouvira.action,
  starts timestamptz, until timestamptz, check (starts < until)
);
create index on ouvira.source_blocks (group_id, source);
create table ouvira.approvals (
  id uuid primary key default gen_random_uuid(), group_id uuid not null references ouvira.groups on delete cascade,
  profile uuid not null references ouvira.profiles on delete cascade, action ouvira.action not null,
  source text, track text, playlist text, created timestamptz not null default now(),
  status text not null default 'PENDING' check (status in ('PENDING','APPROVED','REFUSED')),
  decided_by uuid references ouvira.profiles on delete set null, until timestamptz
);
create unique index on ouvira.approvals (group_id, profile, action, coalesce(source,''), coalesce(track,''), coalesce(playlist,'')) where status = 'PENDING';
create table ouvira.invites (
  id uuid primary key default gen_random_uuid(), code_hash bytea not null unique,
  group_id uuid not null references ouvira.groups on delete cascade, role ouvira.role not null check (role <> 'OWNER'),
  created_by uuid not null references ouvira.profiles on delete cascade,
  until timestamptz not null, max_uses int not null check (max_uses between 1 and 100),
  used_by uuid[] not null default '{}', revoked boolean not null default false
);
create table ouvira.audit (
  id bigint generated always as identity primary key, at timestamptz not null default now(),
  actor uuid, group_id uuid references ouvira.groups on delete cascade, what text not null
);
create index on ouvira.audit (group_id, at);

create table ouvira.parties (
  id uuid primary key default gen_random_uuid(), group_id uuid not null references ouvira.groups on delete cascade,
  host uuid not null references ouvira.profiles on delete cascade, code_hash bytea not null unique,
  ends timestamptz not null, ended boolean not null default false, open boolean not null default true,
  approval boolean not null default false, per_person int not null default 3 check (per_person between 1 and 100), current uuid
);
create table ouvira.party_people (
  party uuid references ouvira.parties on delete cascade, profile uuid references ouvira.profiles on delete cascade,
  controls text[] not null default '{}' check (controls <@ array['APPROVE','SKIP']), removed boolean not null default false,
  primary key (party, profile)
);
create table ouvira.party_items (
  id uuid primary key, party uuid not null references ouvira.parties on delete cascade,
  requested_by uuid not null references ouvira.profiles on delete cascade, source text not null, track text not null,
  at timestamptz not null default now(), status text not null check (status in ('WAITING','QUEUED','PLAYED','REJECTED'))
);
create index on ouvira.party_items (party, status);
create table ouvira.party_votes (
  item uuid references ouvira.party_items on delete cascade, profile uuid references ouvira.profiles on delete cascade,
  seq bigint not null, up boolean not null, primary key (item, profile)
);

create function ouvira.owns(p uuid) returns boolean language sql stable security definer set search_path = '' as
$$ select exists (select 1 from ouvira.profiles where id = p and account = auth.uid()) $$;

create function ouvira.role_allows(r ouvira.role, a ouvira.action) returns boolean language sql immutable set search_path = '' as $$
  select case when r = 'OWNER' then true
    when a in ('VIEW','LISTEN') then true
    when a = 'OFFLINE' then r >= 'MEMBER'
    when a in ('ADD_TRACK','EDIT_PLAYLIST') then r >= 'COLLABORATOR'
    when a = 'MODERATE_PARTY' then r >= 'MODERATOR'
    when a in ('INVITE','MANAGE_MEMBERS','MANAGE_RULES','HOST_PARTY') then r >= 'ADMIN'
    else false end $$;

-- Do grupo até a raiz. O gatilho impede ciclos; o limite evita repetição infinita se houver um.
create function ouvira.path(g uuid) returns uuid[] language sql stable security definer set search_path = '' as $$
  with recursive up(id, parent, depth) as (
    select id, parent, 1 from ouvira.groups where id = g
    union all select n.id, n.parent, up.depth + 1 from ouvira.groups n join up on n.id = up.parent where up.depth < 33
  ) select case when max(depth) <= 32 then array_agg(id order by depth) end from up $$;

create function ouvira.check_tree() returns trigger language plpgsql security definer set search_path = '' as $$
begin
  if new.parent is null then return new; end if;
  -- Duas mudanças simultâneas poderiam formar um ciclo sem que nenhuma o visse.
  perform pg_advisory_xact_lock(hashtext('ouvira.groups.tree'));
  if ouvira.path(new.parent) is null or new.id = any (ouvira.path(new.parent)) then raise exception 'Hierarquia inválida' using errcode = '23514'; end if;
  return new;
end $$;
create trigger tree before insert or update of parent on ouvira.groups for each row execute function ouvira.check_tree();

create type ouvira.decision as (status text, reason text, until timestamptz);

-- Mesma ordem de avaliação de AccessRules.kt. Uso interno: não confere quem pergunta.
create function ouvira.decide_at(p uuid, a ouvira.action, g uuid, s text, t text, l text, moment timestamptz)
returns ouvira.decision language plpgsql stable security definer set search_path = '' as $$
declare
  ids uuid[] := ouvira.path(g); on_track boolean := a in ('VIEW','LISTEN','OFFLINE','EXPORT');
  administrative boolean := a in ('INVITE','MANAGE_MEMBERS','MANAGE_RULES');
  is_member boolean; lim timestamptz; found_until timestamptz; hits int; r record;
begin
  if ids is null then return row('BLOCKED','INVALID_GROUP',null)::ouvira.decision; end if;
  if on_track and (s is null or t is null) then return row('BLOCKED','INCOMPLETE',null)::ouvira.decision; end if;

  for r in select starts, until from ouvira.source_blocks b where b.group_id = any (ids) and b.source = s
      and (b.profile is null or b.profile = p) and (b.action is null or b.action = a) and (b.until is null or moment < b.until) loop
    if r.starts is null or moment >= r.starts then return row('BLOCKED','SOURCE',r.until)::ouvira.decision; end if;
    lim := least(lim, r.starts);
  end loop;

  is_member := exists (select 1 from ouvira.members m where m.group_id = g and m.profile = p and (m.until is null or moment < m.until));
  if not is_member and not (administrative and exists (select 1 from ouvira.members m
      where m.group_id = any (ids) and m.profile = p and m.role = 'OWNER' and (m.until is null or moment < m.until)))
    then return row('BLOCKED','NOT_MEMBER',null)::ouvira.decision; end if;

  if on_track then
    select count(*), case when bool_or(x.until is null) then null else max(x.until) end into hits, found_until from ouvira.shares x
      where x.source = s and (x.track is null or x.track = t) and (x.playlist is null or x.playlist = l)
        and (x.group_id = g or x.inherit and x.group_id = any (ids)) and (x.until is null or moment < x.until);
    if hits = 0 then return row('BLOCKED','NOT_SHARED',null)::ouvira.decision; end if;
    lim := least(lim, found_until);
  end if;

  select count(*), case when bool_or(x.until is null) then null else max(x.until) end into hits, found_until from (
    select m.until from ouvira.members m where m.profile = p and (m.until is null or moment < m.until) and ouvira.role_allows(m.role, a)
      and (m.group_id = g or administrative and m.role = 'OWNER' and m.group_id = any (ids))
    union all
    select least(u.until, m.until) from ouvira.rules u join ouvira.members m on m.group_id = g and m.profile = p and (m.until is null or moment < m.until)
      where u.effect = 'ALLOW' and u.action = a and (u.profile is null or u.profile = p) and (u.playlist is null or u.playlist = l)
        and (u.track is null or u.track = t) and (u.source is null or u.source = s) and (u.group_id = g or u.inherit and u.group_id = any (ids))
        and (u.starts is null or moment >= u.starts) and (u.until is null or moment < u.until)) x;
  if hits = 0 then return row('BLOCKED','NO_PERMISSION',null)::ouvira.decision; end if;
  lim := least(lim, found_until);

  -- Bloqueios antes de aprovações.
  for r in select * from ouvira.rules u where u.effect <> 'ALLOW' and u.action = a and (u.profile is null or u.profile = p)
      and (u.playlist is null or u.playlist = l) and (u.track is null or u.track = t) and (u.source is null or u.source = s)
      and (u.group_id = g or u.inherit and u.group_id = any (ids)) and (u.until is null or moment < u.until) order by u.effect = 'APPROVAL', u.id loop
    if r.effect = 'DENY' then
      select count(*), case when bool_or(e.until is null) then null else max(e.until) end into hits, found_until from ouvira.exceptions e
        where e.rule = r.id and e.group_id = g and e.profile = p and e.track = t and e.action = a and (e.until is null or moment < e.until);
    else
      select count(*), case when bool_or(e.until is null) then null else max(e.until) end into hits, found_until from ouvira.approvals e
        where e.status = 'APPROVED' and e.group_id = g and e.profile = p and e.action = a and e.source is not distinct from s
          and e.track is not distinct from t and e.playlist is not distinct from l and (e.until is null or moment < e.until);
    end if;
    if hits > 0 then
      if found_until is not null then lim := least(lim, greatest(found_until, r.starts)); end if;
    elsif r.starts is not null and moment < r.starts then lim := least(lim, r.starts);
    elsif r.effect = 'DENY' then return row('BLOCKED','RULE',r.until)::ouvira.decision;
    else return row('NEEDS_APPROVAL','APPROVAL',r.until)::ouvira.decision;
    end if;
  end loop;
  return row('ALLOWED','GRANTED',lim)::ouvira.decision;
end $$;

create function ouvira.can(p uuid, g uuid, a ouvira.action) returns boolean language sql stable security definer set search_path = '' as
$$ select (ouvira.decide_at(p, a, g, null, null, null, clock_timestamp())).status = 'ALLOWED' $$;

create function ouvira.authority(p uuid, g uuid) returns ouvira.role language sql stable security definer set search_path = '' as $$
  select max(role) from ouvira.members where profile = p and (until is null or clock_timestamp() < until)
    and (group_id = g or role = 'OWNER' and group_id = any (ouvira.path(g))) $$;

create function ouvira.need(actor uuid, g uuid, a ouvira.action) returns void language plpgsql stable security definer set search_path = '' as $$
begin
  if not ouvira.owns(actor) or not ouvira.can(actor, g, a) then raise exception 'Sem permissão' using errcode = '42501'; end if;
end $$;
create function ouvira.outranks(actor uuid, g uuid, r ouvira.role) returns void language plpgsql stable security definer set search_path = '' as $$
begin
  if coalesce(r >= ouvira.authority(actor, g), true) then raise exception 'Função acima da permitida' using errcode = '42501'; end if;
end $$;
create function ouvira.future(moment timestamptz) returns void language plpgsql volatile set search_path = '' as $$
begin
  if moment <= clock_timestamp() then raise exception 'O prazo precisa terminar no futuro' using errcode = '22023'; end if;
end $$;
create function ouvira.log(actor uuid, g uuid, what text) returns void language sql volatile security definer set search_path = '' as
$$ insert into ouvira.audit (actor, group_id, what) values (actor, g, what) $$;

create function ouvira.sees_group(g uuid) returns boolean language sql stable security definer set search_path = '' as $$
  select exists (select 1 from ouvira.profiles p where p.account = auth.uid() and ouvira.authority(p.id, g) is not null) $$;
create function ouvira.manages(g uuid, a ouvira.action) returns boolean language sql stable security definer set search_path = '' as $$
  select exists (select 1 from ouvira.profiles p where p.account = auth.uid() and ouvira.can(p.id, g, a)) $$;
create function ouvira.sees_profile(p uuid) returns boolean language sql stable security definer set search_path = '' as $$
  select exists (select 1 from ouvira.members m where m.profile = p and ouvira.sees_group(m.group_id)) $$;
create function ouvira.in_party(p uuid) returns boolean language sql stable security definer set search_path = '' as $$
  select exists (select 1 from ouvira.party_people x join ouvira.profiles o on o.id = x.profile
    where x.party = p and not x.removed and o.account = auth.uid()) $$;

-- Funções públicas -------------------------------------------------------------------------------

create function ouvira.decide(p uuid, a ouvira.action, g uuid, s text default null, t text default null, l text default null)
returns ouvira.decision language plpgsql stable security definer set search_path = '' as $$
begin
  if not ouvira.owns(p) and not ouvira.manages(g, 'MANAGE_RULES') then raise exception 'Sem permissão' using errcode = '42501'; end if;
  return ouvira.decide_at(p, a, g, s, t, l, clock_timestamp());
end $$;

create function ouvira.create_group(actor uuid, title text, above uuid default null) returns uuid language plpgsql security definer set search_path = '' as $$
declare made uuid;
begin
  if not ouvira.owns(actor) then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if above is not null then perform ouvira.need(actor, above, 'MANAGE_MEMBERS'); end if;
  insert into ouvira.groups (name, parent) values (trim(title), above) returning id into made;
  insert into ouvira.members values (made, actor, 'OWNER', null);
  perform ouvira.log(actor, made, 'create_group');
  return made;
end $$;

create function ouvira.move_group(actor uuid, g uuid, above uuid) returns void language plpgsql security definer set search_path = '' as $$
begin
  perform ouvira.need(actor, g, 'MANAGE_MEMBERS');
  if not exists (select 1 from ouvira.members where group_id = g and profile = actor and role = 'OWNER' and (until is null or clock_timestamp() < until))
    then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if above is not null then perform ouvira.need(actor, above, 'MANAGE_MEMBERS'); end if;
  update ouvira.groups set parent = above where id = g;
  perform ouvira.log(actor, g, 'move_group');
end $$;

create function ouvira.delete_group(actor uuid, g uuid) returns void language plpgsql security definer set search_path = '' as $$
begin
  if not ouvira.owns(actor) or ouvira.authority(actor, g) is distinct from 'OWNER' then raise exception 'Sem permissão' using errcode = '42501'; end if;
  delete from ouvira.groups where id = g;
end $$;

-- Só altera perfis que já entraram por convite, ou perfis da própria conta.
create function ouvira.set_member(actor uuid, g uuid, target uuid, new_role ouvira.role, ends timestamptz default null)
returns void language plpgsql security definer set search_path = '' as $$
declare old ouvira.role;
begin
  perform ouvira.need(actor, g, 'MANAGE_MEMBERS'); perform ouvira.future(ends); perform ouvira.outranks(actor, g, new_role);
  select role into old from ouvira.members where group_id = g and profile = target for update;
  if old is null and not ouvira.owns(target) then raise exception 'Use um convite' using errcode = '42501'; end if;
  if old is not null then perform ouvira.outranks(actor, g, old); end if;
  insert into ouvira.members values (g, target, new_role, ends)
    on conflict (group_id, profile) do update set role = excluded.role, until = excluded.until;
  perform ouvira.log(actor, g, 'set_member ' || new_role);
end $$;

create function ouvira.remove_member(actor uuid, g uuid, target uuid) returns void language plpgsql security definer set search_path = '' as $$
declare old ouvira.role;
begin
  if not ouvira.owns(actor) then raise exception 'Sem permissão' using errcode = '42501'; end if;
  select role into old from ouvira.members where group_id = g and profile = target for update;
  if old is null then return; end if;
  if actor <> target then perform ouvira.need(actor, g, 'MANAGE_MEMBERS'); perform ouvira.outranks(actor, g, old);
  elsif old = 'OWNER' then raise exception 'O grupo precisa de um proprietário' using errcode = '23514'; end if;
  delete from ouvira.members where group_id = g and profile = target;
  delete from ouvira.exceptions where group_id = g and profile = target;
  delete from ouvira.approvals where group_id = g and profile = target;
  delete from ouvira.rules where group_id = g and profile = target and effect = 'ALLOW';
  update ouvira.party_people x set removed = true from ouvira.parties y where y.id = x.party and y.group_id = g and x.profile = target;
  perform ouvira.log(actor, g, 'remove_member');
end $$;

create function ouvira.share_tracks(actor uuid, g uuid, s text, t text default null, l text default null, down boolean default false, ends timestamptz default null)
returns uuid language plpgsql security definer set search_path = '' as $$
declare made uuid;
begin
  perform ouvira.need(actor, g, 'ADD_TRACK'); perform ouvira.future(ends);
  insert into ouvira.shares (group_id, source, track, playlist, inherit, until) values (g, s, t, l, down, ends) returning id into made;
  perform ouvira.log(actor, g, 'share_tracks');
  return made;
end $$;

create function ouvira.add_rule(actor uuid, g uuid, a ouvira.action, e ouvira.effect, target uuid default null, t text default null,
  l text default null, s text default null, down boolean default true, begins timestamptz default null, ends timestamptz default null)
returns uuid language plpgsql security definer set search_path = '' as $$
declare made uuid; own ouvira.role := ouvira.authority(actor, g);
begin
  perform ouvira.need(actor, g, 'MANAGE_RULES'); perform ouvira.future(ends);
  if e = 'ALLOW' and not ouvira.role_allows(own, a) or e <> 'ALLOW' and a in ('INVITE','MANAGE_MEMBERS','MANAGE_RULES') and own <> 'OWNER'
    then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if e <> 'ALLOW' and a = 'MANAGE_RULES' and (target is null or target = actor) then raise exception 'A regra impediria o próprio responsável' using errcode = '22023'; end if;
  insert into ouvira.rules (group_id, action, effect, profile, track, playlist, source, inherit, starts, until)
    values (g, a, e, target, t, l, s, down, begins, ends) returning id into made;
  perform ouvira.log(actor, g, 'add_rule ' || e || ' ' || a);
  return made;
end $$;

create function ouvira.add_exception(actor uuid, r uuid, g uuid, target uuid, t text, ends timestamptz default null)
returns uuid language plpgsql security definer set search_path = '' as $$
declare made uuid; base ouvira.rules;
begin
  select * into base from ouvira.rules where id = r;
  if base.id is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  perform ouvira.need(actor, base.group_id, 'MANAGE_RULES'); perform ouvira.future(ends);
  if base.effect = 'ALLOW' or base.group_id <> all (ouvira.path(g)) or g <> base.group_id and not base.inherit
    or base.profile <> target or base.track <> t then raise exception 'A regra não vale nesse contexto' using errcode = '22023'; end if;
  insert into ouvira.exceptions (rule, group_id, profile, track, action, until) values (r, g, target, t, base.action, ends)
    on conflict (rule, group_id, profile, track) do update set until = excluded.until returning id into made;
  perform ouvira.log(actor, g, 'add_exception ' || base.action);
  return made;
end $$;

create function ouvira.block_source(actor uuid, g uuid, s text, target uuid default null, a ouvira.action default null, begins timestamptz default null, ends timestamptz default null)
returns uuid language plpgsql security definer set search_path = '' as $$
declare made uuid;
begin
  perform ouvira.need(actor, g, 'MANAGE_RULES'); perform ouvira.future(ends);
  insert into ouvira.source_blocks (group_id, source, profile, action, starts, until) values (g, s, target, a, begins, ends) returning id into made;
  perform ouvira.log(actor, g, 'block_source');
  return made;
end $$;

-- Remove compartilhamento, regra, exceção, bloqueio ou convite.
create function ouvira.revoke(actor uuid, kind text, target uuid) returns void language plpgsql security definer set search_path = '' as $$
declare g uuid; a ouvira.action;
begin
  case kind
    when 'share' then select group_id into g from ouvira.shares where id = target;
    when 'rule' then select group_id, action into g, a from ouvira.rules where id = target;
    when 'exception' then select r.group_id into g from ouvira.exceptions e join ouvira.rules r on r.id = e.rule where e.id = target;
    when 'block' then select group_id into g from ouvira.source_blocks where id = target;
    when 'invite' then select group_id into g from ouvira.invites where id = target;
    else raise exception 'Tipo desconhecido' using errcode = '22023';
  end case;
  if g is null then return; end if;
  perform ouvira.need(actor, g, case when kind = 'invite' then 'INVITE' else 'MANAGE_RULES' end::ouvira.action);
  if a in ('INVITE','MANAGE_MEMBERS','MANAGE_RULES') and ouvira.authority(actor, g) <> 'OWNER' then raise exception 'Sem permissão' using errcode = '42501'; end if;
  case kind
    when 'share' then delete from ouvira.shares where id = target;
    when 'rule' then delete from ouvira.rules where id = target;
    when 'exception' then delete from ouvira.exceptions where id = target;
    when 'block' then delete from ouvira.source_blocks where id = target;
    else update ouvira.invites set revoked = true where id = target;
  end case;
  perform ouvira.log(actor, g, 'revoke ' || kind);
end $$;

create function ouvira.ask_approval(actor uuid, a ouvira.action, g uuid, s text default null, t text default null, l text default null)
returns void language plpgsql security definer set search_path = '' as $$
begin
  if not ouvira.owns(actor) or (ouvira.decide_at(actor, a, g, s, t, l, clock_timestamp())).status <> 'NEEDS_APPROVAL'
    then raise exception 'Sem permissão' using errcode = '42501'; end if;
  insert into ouvira.approvals (group_id, profile, action, source, track, playlist) values (g, actor, a, s, t, l) on conflict do nothing;
end $$;

create function ouvira.decide_approval(actor uuid, target uuid, accept boolean, ends timestamptz default null) returns void language plpgsql security definer set search_path = '' as $$
declare x ouvira.approvals;
begin
  select * into x from ouvira.approvals where id = target for update;
  if x.id is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  perform ouvira.need(actor, x.group_id, 'MANAGE_RULES'); perform ouvira.future(ends);
  if x.status <> 'PENDING' then raise exception 'Pedido já decidido' using errcode = '22023'; end if;
  if x.profile = actor and ouvira.authority(actor, x.group_id) <> 'OWNER' then raise exception 'Outra pessoa precisa aprovar' using errcode = '42501'; end if;
  if accept and (ouvira.decide_at(x.profile, x.action, x.group_id, x.source, x.track, x.playlist, clock_timestamp())).status = 'BLOCKED'
    then raise exception 'O perfil perdeu o acesso' using errcode = '42501'; end if;
  update ouvira.approvals set status = case when accept then 'APPROVED' else 'REFUSED' end, decided_by = actor, until = ends where id = target;
  perform ouvira.log(actor, x.group_id, 'decide_approval ' || accept);
end $$;

-- Código com 122 bits aleatórios, devolvido uma única vez. O banco guarda só o resumo.
create function ouvira.create_invite(actor uuid, g uuid, new_role ouvira.role, ends timestamptz, uses int default 1) returns text language plpgsql security definer set search_path = '' as $$
declare code text := replace(gen_random_uuid()::text, '-', '');
begin
  perform ouvira.need(actor, g, 'INVITE'); perform ouvira.outranks(actor, g, new_role); perform ouvira.future(ends);
  insert into ouvira.invites (code_hash, group_id, role, created_by, until, max_uses) values (sha256(convert_to(code, 'UTF8')), g, new_role, actor, ends, uses);
  perform ouvira.log(actor, g, 'create_invite');
  return code;
end $$;

create function ouvira.accept_invite(actor uuid, code text) returns uuid language plpgsql security definer set search_path = '' as $$
declare x ouvira.invites; inside boolean;
begin
  if not ouvira.owns(actor) then raise exception 'Sem permissão' using errcode = '42501'; end if;
  select * into x from ouvira.invites where code_hash = sha256(convert_to(code, 'UTF8')) for update;
  inside := exists (select 1 from ouvira.members where group_id = x.group_id and profile = actor and (until is null or clock_timestamp() < until));
  if inside and actor = any (x.used_by) then return x.group_id; end if;
  if x.id is null or inside or x.revoked or clock_timestamp() >= x.until or cardinality(x.used_by) >= x.max_uses or actor = any (x.used_by)
    or not ouvira.can(x.created_by, x.group_id, 'INVITE') or x.role >= ouvira.authority(x.created_by, x.group_id)
    then raise exception 'Convite inválido' using errcode = '22023'; end if;
  insert into ouvira.members values (x.group_id, actor, x.role, null)
    on conflict (group_id, profile) do update set role = excluded.role, until = null;
  update ouvira.invites set used_by = used_by || actor where id = x.id;
  perform ouvira.log(actor, x.group_id, 'accept_invite');
  return x.group_id;
end $$;

-- Festa ------------------------------------------------------------------------------------------

create function ouvira.create_party(actor uuid, g uuid, finish timestamptz, moderated boolean default false, out party uuid, out code text)
language plpgsql security definer set search_path = '' as $$
begin
  perform ouvira.need(actor, g, 'HOST_PARTY'); perform ouvira.future(finish);
  code := replace(gen_random_uuid()::text, '-', '');
  insert into ouvira.parties (group_id, host, code_hash, ends, approval) values (g, actor, sha256(convert_to(code, 'UTF8')), finish, moderated) returning id into party;
  insert into ouvira.party_people (party, profile) values (create_party.party, actor);
  perform ouvira.log(actor, g, 'create_party');
end $$;

-- Trava a festa e confere participação. Todas as mudanças da mesma festa entram em fila.
create function ouvira.enter_party(actor uuid, p uuid) returns ouvira.parties language plpgsql security definer set search_path = '' as $$
declare x ouvira.parties;
begin
  select * into x from ouvira.parties where id = p for update;
  if x.id is null or not ouvira.owns(actor) or not exists (select 1 from ouvira.party_people y where y.party = p and y.profile = actor and not y.removed)
    then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if x.ended or clock_timestamp() >= x.ends then raise exception 'A festa terminou' using errcode = '22023'; end if;
  return x;
end $$;
create function ouvira.party_control(x ouvira.parties, actor uuid, control text) returns void language plpgsql stable security definer set search_path = '' as $$
begin
  if x.host <> actor and not exists (select 1 from ouvira.party_people y where y.party = x.id and y.profile = actor and control = any (y.controls))
    then raise exception 'Sem esse controle' using errcode = '42501'; end if;
end $$;

create function ouvira.join_party(actor uuid, code text) returns uuid language plpgsql security definer set search_path = '' as $$
declare x ouvira.parties;
begin
  select * into x from ouvira.parties where code_hash = sha256(convert_to(code, 'UTF8')) for update;
  if not ouvira.owns(actor) or x.id is null or x.ended or clock_timestamp() >= x.ends or not ouvira.can(x.host, x.group_id, 'HOST_PARTY')
    or exists (select 1 from ouvira.party_people y where y.party = x.id and y.profile = actor and y.removed)
    or not x.open and not exists (select 1 from ouvira.party_people y where y.party = x.id and y.profile = actor)
    then raise exception 'Convite inválido' using errcode = '22023'; end if;
  insert into ouvira.party_people (party, profile) values (x.id, actor) on conflict do nothing;
  return x.id;
end $$;

-- O id vem do cliente para que um reenvio não crie outro pedido.
create function ouvira.request_track(actor uuid, p uuid, item uuid, s text, t text) returns void language plpgsql security definer set search_path = '' as $$
declare x ouvira.parties := ouvira.enter_party(actor, p);
begin
  if exists (select 1 from ouvira.party_items i where i.id = item) then return; end if;
  if (ouvira.decide_at(x.host, 'LISTEN', x.group_id, s, t, null, clock_timestamp())).status <> 'ALLOWED' then raise exception 'Música não liberada' using errcode = '42501'; end if;
  if actor <> x.host and (select count(*) from ouvira.party_items i where i.party = p and i.requested_by = actor and i.status in ('WAITING','QUEUED')) >= x.per_person
    then raise exception 'Limite de pedidos' using errcode = '22023'; end if;
  insert into ouvira.party_items (id, party, requested_by, source, track, at, status)
    values (item, p, actor, s, t, clock_timestamp(), case when x.approval and actor <> x.host then 'WAITING' else 'QUEUED' end);
end $$;

create function ouvira.review_track(actor uuid, item uuid, accept boolean) returns void language plpgsql security definer set search_path = '' as $$
declare i ouvira.party_items; x ouvira.parties;
begin
  select * into i from ouvira.party_items where id = item;
  x := ouvira.enter_party(actor, i.party); perform ouvira.party_control(x, actor, 'APPROVE');
  update ouvira.party_items set status = case when accept then 'QUEUED' else 'REJECTED' end where id = item and status = 'WAITING';
end $$;

-- Um voto por participante e pedido. Reenvio ou voto mais antigo não altera a contagem.
create function ouvira.vote(actor uuid, item uuid, number bigint, positive boolean default true) returns void language plpgsql security definer set search_path = '' as $$
declare i ouvira.party_items;
begin
  select * into i from ouvira.party_items where id = item;
  perform ouvira.enter_party(actor, i.party);
  -- Relê após a trava: a faixa pode ter tocado enquanto este voto aguardava.
  if not exists (select 1 from ouvira.party_items z where z.id = vote.item and z.status in ('WAITING','QUEUED')) then raise exception 'Votação encerrada' using errcode = '22023'; end if;
  insert into ouvira.party_votes as v (item, profile, seq, up) values (vote.item, actor, number, positive)
    on conflict on constraint party_votes_pkey do update set seq = excluded.seq, up = excluded.up where excluded.seq > v.seq;
end $$;

-- `seen` é a ocorrência atual vista por quem pediu: dois avanços simultâneos pulam uma única faixa.
create function ouvira.advance_party(actor uuid, p uuid, seen uuid) returns uuid language plpgsql security definer set search_path = '' as $$
declare x ouvira.parties := ouvira.enter_party(actor, p); i record; chosen uuid;
begin
  perform ouvira.party_control(x, actor, 'SKIP');
  if x.current is distinct from seen then return x.current; end if;
  for i in select z.id, z.source, z.track from ouvira.party_items z where z.party = p and z.status = 'QUEUED'
      order by (select count(*) from ouvira.party_votes v where v.item = z.id and v.up) desc, z.at, z.id loop
    if (ouvira.decide_at(x.host, 'LISTEN', x.group_id, i.source, i.track, null, clock_timestamp())).status = 'ALLOWED' then chosen := i.id; exit; end if;
    update ouvira.party_items set status = 'REJECTED' where id = i.id;
  end loop;
  update ouvira.party_items set status = 'PLAYED' where id = chosen;
  update ouvira.parties set current = chosen where id = p;
  return chosen;
end $$;

create function ouvira.set_party_person(actor uuid, p uuid, target uuid, powers text[], remove boolean default false) returns void language plpgsql security definer set search_path = '' as $$
declare x ouvira.parties := ouvira.enter_party(actor, p);
begin
  if x.host <> actor or target = actor then raise exception 'Sem permissão' using errcode = '42501'; end if;
  update ouvira.party_people set controls = case when remove then '{}' else powers end, removed = remove where party = p and profile = target;
  if remove then delete from ouvira.party_votes v using ouvira.party_items i where i.id = v.item and i.party = p and v.profile = target; end if;
end $$;

create function ouvira.end_party(actor uuid, p uuid) returns void language plpgsql security definer set search_path = '' as $$
declare x ouvira.parties := ouvira.enter_party(actor, p);
begin
  if x.host <> actor then raise exception 'Sem permissão' using errcode = '42501'; end if;
  update ouvira.parties set ended = true, open = false, current = null where id = p;
end $$;

-- RLS e privilégios --------------------------------------------------------------------------------
do $$ declare t text; begin
  for t in select tablename from pg_tables where schemaname = 'ouvira' loop
    execute format('alter table ouvira.%I enable row level security', t);
    execute format('revoke all on ouvira.%I from public, anon, authenticated', t);
  end loop;
end $$;
revoke all on all functions in schema ouvira from public, anon, authenticated;
grant usage on schema ouvira to authenticated;

create policy own on ouvira.profiles to authenticated using (account = (select auth.uid())) with check (account = (select auth.uid()));
create policy peers on ouvira.profiles for select to authenticated using (ouvira.sees_profile(id));
create policy read on ouvira.groups for select to authenticated using (ouvira.sees_group(id));
create policy read on ouvira.members for select to authenticated using (ouvira.sees_group(group_id));
create policy read on ouvira.shares for select to authenticated using (ouvira.sees_group(group_id));
create policy read on ouvira.rules for select to authenticated using (ouvira.sees_group(group_id));
create policy read on ouvira.exceptions for select to authenticated using (ouvira.owns(profile) or ouvira.manages(group_id, 'MANAGE_RULES'));
create policy read on ouvira.source_blocks for select to authenticated using (ouvira.manages(group_id, 'MANAGE_RULES'));
create policy read on ouvira.approvals for select to authenticated using (ouvira.owns(profile) or ouvira.manages(group_id, 'MANAGE_RULES'));
create policy read on ouvira.invites for select to authenticated using (ouvira.manages(group_id, 'INVITE'));
create policy read on ouvira.audit for select to authenticated using (ouvira.manages(group_id, 'MANAGE_RULES'));
create policy read on ouvira.parties for select to authenticated using (ouvira.in_party(id));
create policy read on ouvira.party_people for select to authenticated using (ouvira.in_party(party));
create policy read on ouvira.party_items for select to authenticated using (ouvira.in_party(party));
-- Cada pessoa vê o próprio voto; o total vem de party_scores.
create policy own on ouvira.party_votes for select to authenticated using (ouvira.owns(profile));

create function ouvira.party_scores(p uuid) returns table (item uuid, score bigint) language sql stable security definer set search_path = '' as $$
  select i.id, count(v.item) filter (where v.up) from ouvira.party_items i left join ouvira.party_votes v on v.item = i.id
    where i.party = p and ouvira.in_party(p) group by i.id $$;

-- A conta do dono do perfil não é visível aos colegas de grupo.
grant select (id, name), insert (id, name), update (name), delete on ouvira.profiles to authenticated;
grant select on ouvira.groups, ouvira.members, ouvira.shares, ouvira.rules, ouvira.exceptions, ouvira.source_blocks, ouvira.approvals,
  ouvira.audit, ouvira.party_people, ouvira.party_items, ouvira.party_votes to authenticated;
grant select (id, group_id, role, created_by, until, max_uses, used_by, revoked) on ouvira.invites to authenticated;
grant select (id, group_id, host, ends, ended, open, approval, per_person, current) on ouvira.parties to authenticated;
revoke all on function ouvira.party_scores(uuid) from public;
grant execute on function ouvira.owns, ouvira.sees_group, ouvira.sees_profile, ouvira.manages, ouvira.in_party, ouvira.decide, ouvira.create_group,
  ouvira.move_group, ouvira.delete_group, ouvira.set_member, ouvira.remove_member, ouvira.share_tracks, ouvira.add_rule, ouvira.add_exception,
  ouvira.block_source, ouvira.revoke, ouvira.ask_approval, ouvira.decide_approval, ouvira.create_invite, ouvira.accept_invite, ouvira.create_party,
  ouvira.join_party, ouvira.request_track, ouvira.review_track, ouvira.vote, ouvira.advance_party, ouvira.set_party_person, ouvira.end_party,
  ouvira.party_scores to authenticated;
commit;
