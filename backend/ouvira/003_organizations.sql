-- Ouvira 0.2.2: organizações, grupos e subgrupos pela conta. Contrato em docs/contrato-0.2.2.md.
-- Rascunho local. Nunca foi aplicado em servidor. Requer 001_access.sql e 002_sync.sql; não cria tabelas.
-- Organização é um grupo sem grupo superior. O poder é sempre recalculado aqui, nunca aceito do cliente.
-- Erros: 42501 = sem acesso (inclui grupo, pessoa ou convite que o perfil não pode ver); 22023 = pedido inválido.
begin;

-- Uso interno ---------------------------------------------------------------------------------------

create function ouvira.org_reader(p uuid, d uuid) returns void language plpgsql stable security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p);
  if not exists (select 1 from ouvira.sync_devices x where x.id = d and x.profile = p and x.revoked is null)
    then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
end $$;

-- Como em ouvira_push: a trava faz uma revogação simultânea do aparelho valer antes ou depois, nunca no meio.
-- As mudanças da mesma organização entram em fila, para que ninguém use um poder que acabou de perder.
-- Não trava referências (inclusão de festas, compartilhamentos e subgrupos em outras transações).
create function ouvira.org_writer(p uuid, d uuid, g uuid) returns void language plpgsql volatile security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p);
  perform 1 from ouvira.sync_devices x where x.id = d and x.profile = p and x.revoked is null for share;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
  perform 1 from ouvira.groups x where x.id = any (ouvira.path(g)) order by x.id for no key update;
end $$;

create function ouvira.org_role_of(r text) returns ouvira.role language plpgsql immutable set search_path = '' as $$
begin
  if r is null or r not in ('GUEST','MEMBER','COLLABORATOR','MODERATOR','ADMIN') then raise exception 'Função inválida' using errcode = '22023'; end if;
  return r::ouvira.role;
end $$;

-- Quem é proprietário de um nível superior também responde pelos proprietários dos subgrupos.
create function ouvira.org_commands(actor uuid, g uuid, r ouvira.role) returns boolean language sql stable security definer set search_path = '' as $$
  select coalesce(r < ouvira.authority(actor, g), false) or exists (select 1 from ouvira.members m
    where m.profile = actor and m.role = 'OWNER' and (m.until is null or clock_timestamp() < m.until)
      and m.group_id <> g and m.group_id = any (ouvira.path(g))) $$;

-- Confere o poder sobre uma pessoa e devolve o vínculo atual. As funções de 001 nunca alteram um proprietário;
-- aqui ele cede antes o cargo, na mesma transação, quando quem pede manda no nível superior.
create function ouvira.org_yield(actor uuid, g uuid, target uuid) returns ouvira.members language plpgsql volatile security definer set search_path = '' as $$
declare m ouvira.members;
begin
  perform ouvira.need(actor, g, 'MANAGE_MEMBERS');
  select * into m from ouvira.members x where x.group_id = g and x.profile = target for update;
  if m.profile is null or target = actor or not ouvira.org_commands(actor, g, m.role)
    then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if m.role = 'OWNER' then update ouvira.members x set role = 'GUEST' where x.group_id = g and x.profile = target; end if;
  return m;
end $$;

-- Convites de quem perdeu poder não voltam a valer se a pessoa for promovida de novo.
create function ouvira.org_drop_invites(g uuid, creator uuid) returns void language sql volatile security definer set search_path = '' as
$$ update ouvira.invites set revoked = true where group_id = g and created_by = creator and not revoked $$;

-- RPC -----------------------------------------------------------------------------------------------

-- Grupos do perfil e todos os subgrupos daqueles que ele possui. `parent` só aparece se também for visível.
create function public.ouvira_org_list(p_profile uuid, p_device uuid) returns jsonb language plpgsql stable security definer set search_path = '' as $$
begin
  perform ouvira.org_reader(p_profile, p_device);
  return jsonb_build_object('groups', (
    with recursive own as (
      select m.group_id, m.role, m.until from ouvira.members m where m.profile = p_profile and (m.until is null or clock_timestamp() < m.until)
    ), ruled(id) as (
      select o.group_id from own o where o.role = 'OWNER'
      union select g.id from ouvira.groups g join ruled r on g.parent = r.id
    ), seen(id) as (select o.group_id from own o union select r.id from ruled r)
    select coalesce(jsonb_agg(jsonb_build_object('id', g.id, 'name', g.name,
        'parent', case when g.parent in (select s.id from seen s) then g.parent end, 'role', o.role, 'until', o.until,
        'members', (select count(*) from ouvira.members m where m.group_id = g.id and (m.until is null or clock_timestamp() < m.until)))
      order by lower(g.name), g.id), '[]')
    from seen x join ouvira.groups g on g.id = x.id left join own o on o.group_id = g.id));
end $$;

-- `can` e `editable` servem só para a tela esconder o que seria recusado; cada mudança confere tudo de novo.
create function public.ouvira_org_group(p_profile uuid, p_device uuid, p_group uuid) returns jsonb language plpgsql stable security definer set search_path = '' as $$
declare power ouvira.role; g ouvira.groups; own ouvira.role; people boolean; inviting boolean;
begin
  perform ouvira.org_reader(p_profile, p_device);
  power := ouvira.authority(p_profile, p_group);
  if power is null then raise exception 'Sem permissão' using errcode = '42501'; end if;
  select * into g from ouvira.groups x where x.id = p_group;
  select m.role into own from ouvira.members m where m.group_id = p_group and m.profile = p_profile and (m.until is null or clock_timestamp() < m.until);
  people := ouvira.can(p_profile, p_group, 'MANAGE_MEMBERS'); inviting := ouvira.can(p_profile, p_group, 'INVITE');
  return jsonb_build_object('id', g.id, 'name', g.name, 'role', own, 'authority', power,
    'parent', (select n.name from ouvira.groups n where n.id = g.parent and ouvira.authority(p_profile, n.id) is not null),
    'can', jsonb_build_object('invite', inviting, 'members', people, 'subgroup', people and cardinality(ouvira.path(p_group)) < 8,
      'leave', own is not null and own <> 'OWNER',
      'delete', power = 'OWNER' and not exists (select 1 from ouvira.groups n where n.parent = p_group)),
    -- Vínculos vencidos só interessam a quem pode renová-los.
    'members', (select coalesce(jsonb_agg(jsonb_build_object('profile', p.id, 'name', p.name, 'role', m.role, 'until', m.until,
          'expired', m.until is not null and clock_timestamp() >= m.until, 'self', p.id = p_profile,
          'editable', people and p.id <> p_profile and ouvira.org_commands(p_profile, p_group, m.role))
        order by m.role desc, lower(p.name), p.id), '[]')
      from ouvira.members m join ouvira.profiles p on p.id = m.profile
      where m.group_id = p_group and (people or m.until is null or clock_timestamp() < m.until)),
    'invites', case when inviting then (select coalesce(jsonb_agg(jsonb_build_object('id', i.id, 'role', i.role, 'until', i.until,
          'used', cardinality(i.used_by), 'uses', i.max_uses) order by i.until, i.id), '[]')
      from ouvira.invites i where i.group_id = p_group and not i.revoked and clock_timestamp() < i.until and cardinality(i.used_by) < i.max_uses)
      else '[]'::jsonb end);
end $$;

create function public.ouvira_org_create(p_profile uuid, p_device uuid, p_name text, p_parent uuid default null) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare made uuid; power ouvira.decision;
begin
  perform ouvira.org_writer(p_profile, p_device, p_parent);
  if p_name is null or p_name ~ '[[:cntrl:]]' or not ouvira.sync_text(to_jsonb(trim(p_name)), true, 64)
    then raise exception 'Nome inválido' using errcode = '22023'; end if;
  if p_parent is not null then
    perform ouvira.need(p_profile, p_parent, 'MANAGE_MEMBERS');
    if cardinality(ouvira.path(p_parent)) >= 8 then raise exception 'Limite de níveis' using errcode = '22023'; end if;
    power := ouvira.decide_at(p_profile, 'MANAGE_MEMBERS', p_parent, null, null, null, clock_timestamp());
  end if;
  -- Dois pedidos simultâneos do mesmo perfil não passam juntos pelo limite.
  perform pg_advisory_xact_lock(hashtextextended('ouvira.org.' || p_profile, 0));
  if (select count(*) from ouvira.members m where m.profile = p_profile and m.role = 'OWNER') >= 100
    then raise exception 'Limite de grupos' using errcode = '22023'; end if;
  made := ouvira.create_group(p_profile, p_name, p_parent);
  -- Um poder temporário no nível superior não vira posse permanente do subgrupo.
  if power.until is not null then update ouvira.members m set until = power.until where m.group_id = made and m.profile = p_profile; end if;
  return jsonb_build_object('id', made);
end $$;

-- O prazo é contado pelo servidor. O código aparece só nesta resposta; o banco guarda o resumo.
create function public.ouvira_org_invite(p_profile uuid, p_device uuid, p_group uuid, p_role text, p_days int default 1, p_uses int default 1) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare chosen ouvira.role := ouvira.org_role_of(p_role); ends timestamptz; code text;
begin
  perform ouvira.org_writer(p_profile, p_device, p_group);
  perform ouvira.need(p_profile, p_group, 'INVITE');
  if p_days is null or p_days not between 1 and 30 or p_uses is null or p_uses not between 1 and 100
    then raise exception 'Convite inválido' using errcode = '22023'; end if;
  if (select count(*) from ouvira.invites i where i.group_id = p_group and not i.revoked and clock_timestamp() < i.until and cardinality(i.used_by) < i.max_uses) >= 50
    then raise exception 'Limite de convites' using errcode = '22023'; end if;
  ends := clock_timestamp() + p_days * interval '1 day';
  code := ouvira.create_invite(p_profile, p_group, chosen, ends, p_uses);
  return jsonb_build_object('code', code, 'role', chosen, 'until', ends, 'uses', p_uses);
end $$;

create function public.ouvira_org_uninvite(p_profile uuid, p_device uuid, p_invite uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare g uuid := (select i.group_id from ouvira.invites i where i.id = p_invite);
begin
  perform ouvira.org_writer(p_profile, p_device, g);
  perform ouvira.need(p_profile, g, 'INVITE');
  perform ouvira.revoke(p_profile, 'invite', p_invite);
  return jsonb_build_object('revoked', true);
end $$;

-- Código errado, vencido, revogado, esgotado ou de quem perdeu o poder dão a mesma resposta.
create function public.ouvira_org_accept(p_profile uuid, p_device uuid, p_code text) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare code text := lower(regexp_replace(left(p_code, 100), '[\s-]', '', 'g')); g uuid;
begin
  select i.group_id into g from ouvira.invites i where i.code_hash = sha256(convert_to(code, 'UTF8'));
  perform ouvira.org_writer(p_profile, p_device, g);
  g := ouvira.accept_invite(p_profile, code);
  return jsonb_build_object('id', g, 'name', (select x.name from ouvira.groups x where x.id = g));
end $$;

-- Só altera quem já entrou por convite. p_days: nulo mantém o prazo, 0 retira, de 1 a 365 conta a partir de agora.
create function public.ouvira_org_role(p_profile uuid, p_device uuid, p_group uuid, p_member uuid, p_role text, p_days int default null) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare chosen ouvira.role := ouvira.org_role_of(p_role); old ouvira.members; ends timestamptz;
begin
  perform ouvira.org_writer(p_profile, p_device, p_group);
  if p_days not between 0 and 365 then raise exception 'Prazo inválido' using errcode = '22023'; end if;
  old := ouvira.org_yield(p_profile, p_group, p_member);
  ends := case when p_days is null then old.until when p_days > 0 then clock_timestamp() + p_days * interval '1 day' end;
  perform ouvira.set_member(p_profile, p_group, p_member, chosen, ends);
  if chosen < old.role then perform ouvira.org_drop_invites(p_group, p_member); end if;
  return jsonb_build_object('role', chosen, 'until', ends);
end $$;

-- Com o próprio perfil, sai do grupo. p_deep também retira dos subgrupos; sem poder em algum deles, nada muda.
create function public.ouvira_org_remove(p_profile uuid, p_device uuid, p_group uuid, p_member uuid, p_deep boolean default false) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare g uuid; amount int := 0;
begin
  perform ouvira.org_writer(p_profile, p_device, p_group);
  if p_member = p_profile then
    if not exists (select 1 from ouvira.members m where m.group_id = p_group and m.profile = p_profile) then raise exception 'Sem permissão' using errcode = '42501'; end if;
    perform ouvira.remove_member(p_profile, p_group, p_profile);
    perform ouvira.org_drop_invites(p_group, p_profile);
    return jsonb_build_object('removed', 1);
  end if;
  perform ouvira.need(p_profile, p_group, 'MANAGE_MEMBERS');
  for g in with recursive down(id) as (select p_group union select n.id from ouvira.groups n join down d on n.parent = d.id where p_deep)
      select m.group_id from down d join ouvira.members m on m.group_id = d.id where m.profile = p_member order by m.group_id loop
    perform ouvira.org_yield(p_profile, g, p_member);
    perform ouvira.remove_member(p_profile, g, p_member);
    perform ouvira.org_drop_invites(g, p_member);
    amount := amount + 1;
  end loop;
  return jsonb_build_object('removed', amount);
end $$;

create function public.ouvira_org_delete(p_profile uuid, p_device uuid, p_group uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
begin
  perform ouvira.org_writer(p_profile, p_device, p_group);
  if ouvira.authority(p_profile, p_group) is distinct from 'OWNER' then raise exception 'Sem permissão' using errcode = '42501'; end if;
  if exists (select 1 from ouvira.groups n where n.parent = p_group) then raise exception 'Exclua antes os subgrupos' using errcode = '22023'; end if;
  perform ouvira.delete_group(p_profile, p_group);
  return jsonb_build_object('deleted', true);
end $$;

-- Privilégios ---------------------------------------------------------------------------------------
-- 001 deixava `authenticated` chamar direto as funções que mudam grupos. Elas não conhecem o aparelho, e com elas
-- o dono de um subgrupo poderia soltá-lo das regras herdadas (move_group) ou barrar o nível superior (add_rule).
-- Continuam em uso por dentro das RPC, que rodam como dono do esquema. As funções de festa não são alteradas.
do $$ declare who text; f regprocedure; begin
  for who in select 'public' union all select quote_ident(rolname) from pg_roles where rolname in ('anon','authenticated','service_role') loop
    for f in select p.oid::regprocedure from pg_proc p where p.pronamespace = 'ouvira'::regnamespace
          and (p.proname like 'org\_%' or p.proname in ('create_group','move_group','delete_group','set_member','remove_member','share_tracks',
            'add_rule','add_exception','block_source','revoke','ask_approval','decide_approval','create_invite','accept_invite'))
        or p.pronamespace = 'public'::regnamespace and p.proname like 'ouvira\_org\_%' loop
      execute format('revoke all on function %s from %s', f, who);
    end loop;
  end loop;
end $$;
grant execute on function public.ouvira_org_list, public.ouvira_org_group, public.ouvira_org_create, public.ouvira_org_invite,
  public.ouvira_org_uninvite, public.ouvira_org_accept, public.ouvira_org_role, public.ouvira_org_remove, public.ouvira_org_delete to authenticated;
commit;
