-- Ouvira 0.2.3: privilégios finais e limites de criação para a homologação em um Supabase isolado.
-- Aplicar depois de 001..006, com o mesmo papel (no Supabase, `postgres`), que é o dono do esquema `ouvira`.
-- Não cria nem altera tabelas e não usa extensões. Pode ser reaplicado.
-- Erro dos limites: 22023, como nos demais limites. O PostgREST responde 400 e o cliente não deve repetir igual.
--
-- Limites do piloto:
--   perfis por conta .............. 5
--   aparelhos ativos por perfil ... 10, com até 30 vínculos novos em 24 horas
--   festas online por perfil ...... 3 em andamento, com até 20 criadas em 24 horas
-- O teto diário existe porque revogar um aparelho ou encerrar uma festa libera a vaga, mas mantém a linha.
begin;

-- Limites -------------------------------------------------------------------------------------------
-- Ficam em gatilhos para valer em qualquer caminho de criação, sem copiar as RPC de 002 e 006.
-- Só a inclusão é conferida: reconectar um aparelho já vinculado continua funcionando no limite.
-- A trava coloca em fila as criações do mesmo dono. A contagem vem depois dela e, em READ COMMITTED,
-- já enxerga o que a transação anterior gravou.

create or replace function ouvira.pilot_profiles() returns trigger language plpgsql volatile security definer set search_path = '' as $$
begin
  perform pg_advisory_xact_lock(hashtextextended('ouvira.pilot.profiles.' || new.account, 0));
  if (select count(*) from ouvira.profiles p where p.account = new.account) >= 5
    then raise exception 'Limite de 5 perfis por conta atingido' using errcode = '22023'; end if;
  return new;
end $$;

create or replace function ouvira.pilot_devices() returns trigger language plpgsql volatile security definer set search_path = '' as $$
begin
  perform pg_advisory_xact_lock(hashtextextended('ouvira.pilot.devices.' || new.profile, 0));
  if (select count(*) from ouvira.sync_devices d where d.profile = new.profile and d.revoked is null) >= 10
    then raise exception 'Limite de 10 aparelhos ativos atingido. Revogue um aparelho para continuar' using errcode = '22023'; end if;
  if (select count(*) from ouvira.sync_devices d where d.profile = new.profile and d.created > clock_timestamp() - interval '24 hours') >= 30
    then raise exception 'Limite diário de novos aparelhos atingido' using errcode = '22023'; end if;
  return new;
end $$;

create or replace function ouvira.pilot_events() returns trigger language plpgsql volatile security definer set search_path = '' as $$
begin
  perform pg_advisory_xact_lock(hashtextextended('ouvira.pilot.events.' || new.host, 0));
  if (select count(*) from ouvira.events e where e.host = new.host and not e.ended and clock_timestamp() < e.ends_at) >= 3
    then raise exception 'Limite de 3 festas em andamento atingido. Encerre uma festa para continuar' using errcode = '22023'; end if;
  if (select count(*) from ouvira.events e where e.host = new.host and e.created_at > clock_timestamp() - interval '24 hours') >= 20
    then raise exception 'Limite diário de novas festas atingido' using errcode = '22023'; end if;
  return new;
end $$;

create or replace trigger pilot_limit before insert on ouvira.profiles for each row execute function ouvira.pilot_profiles();
create or replace trigger pilot_limit before insert on ouvira.sync_devices for each row execute function ouvira.pilot_devices();
create or replace trigger pilot_limit before insert on ouvira.events for each row execute function ouvira.pilot_events();

-- Privilégios ---------------------------------------------------------------------------------------
-- 001 ainda deixava `authenticated` ler tabelas, incluir perfis e chamar as funções de festa em `ouvira`.
-- Todas as RPC são SECURITY DEFINER e as chamadas internas rodam como o dono, então nada disso é necessário.
revoke all on schema ouvira from public, anon, authenticated, service_role;
revoke all on all tables in schema ouvira from public, anon, authenticated, service_role;
revoke all on all sequences in schema ouvira from public, anon, authenticated, service_role;
revoke all on all routines in schema ouvira from public, anon, authenticated, service_role;

-- Em `public`, mexe só em ouvira_*. O que não estiver na lista abaixo fica sem acesso.
do $$ declare f regprocedure; begin
  for f in select p.oid::regprocedure from pg_proc p where p.pronamespace = 'public'::regnamespace and p.proname like 'ouvira\_%' loop
    execute format('revoke all on routine %s from public, anon, authenticated, service_role', f);
  end loop;
end $$;

-- Uma função ausente ou com sobrecarga interrompe a migração: 001..006 precisam estar completas.
grant execute on function
  public.ouvira_profiles, public.ouvira_register, public.ouvira_devices, public.ouvira_revoke, public.ouvira_pull, public.ouvira_push,
  public.ouvira_org_list, public.ouvira_org_group, public.ouvira_org_create, public.ouvira_org_invite, public.ouvira_org_uninvite,
  public.ouvira_org_accept, public.ouvira_org_role, public.ouvira_org_remove, public.ouvira_org_delete,
  public.ouvira_collection_pull, public.ouvira_collection_push,
  public.ouvira_connect_presence, public.ouvira_connect_devices, public.ouvira_connect_send, public.ouvira_connect_poll,
  public.ouvira_connect_ack, public.ouvira_connect_status, public.ouvira_connect_revoke,
  public.ouvira_event_list, public.ouvira_event_create, public.ouvira_event_invite, public.ouvira_event_revoke_invite,
  public.ouvira_event_join, public.ouvira_event_get, public.ouvira_event_request, public.ouvira_event_vote, public.ouvira_event_review,
  public.ouvira_event_advance, public.ouvira_event_playback, public.ouvira_event_settings, public.ouvira_event_remove_member, public.ouvira_event_end
to authenticated;

-- Objetos futuros criados por este mesmo papel nascem fechados para os clientes. Os que já existem não mudam.
-- O EXECUTE de PUBLIC é um padrão global do PostgreSQL e não pode ser retirado por esquema.
alter default privileges revoke execute on functions from public;
alter default privileges in schema public revoke all on functions from anon, authenticated;
alter default privileges in schema public revoke all on tables from anon, authenticated;
alter default privileges in schema public revoke all on sequences from anon, authenticated;
commit;
