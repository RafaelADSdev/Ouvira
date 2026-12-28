-- Ouvira 0.2.2 (frente Neon): Ouvira Connect remoto pela conta com presença, comandos idempotentes
-- e temporários, ativação voluntária e revogação de aparelhos.
-- Aplica-se sobre 001_access.sql e 002_sync.sql sem depender de 003, 004 ou 006.
-- Rascunho local. Nunca foi aplicado em servidor. Requer auth.users e auth.uid() do Supabase.
-- O cliente não acessa estas tabelas: usa apenas as sete funções RPC public.ouvira_connect_*.
-- Erros: 42501 = sem acesso (perfil alheio, aparelho desconhecido ou revogado); 22023 = pedido inválido.
--
-- Contrato JSON exato (Web, Android e futuro cliente Windows):
-- 1) POST /rest/v1/rpc/ouvira_connect_presence
--    Req: {"p_profile":"uuid","p_device":"uuid","p_enabled":true,"p_platform":"windows","p_state":{...}|null,"p_ttl_sec":45}
--    Res: {"enabled":true,"device":"uuid","platform":"windows","expiresAt":"UTC","serverNow":"UTC"}
--         (quando p_enabled=false: {"enabled":false,"device":"uuid","serverNow":"UTC"})
--    Estado (p_state) exato:
--    {"playing":true,"playbackStatus":"playing","title":"Faixa","artist":"Artista","album":"Disco",
--     "positionMs":12000,"durationMs":180000,"volumePct":85,"shuffle":false,"repeat":0,"queueSize":4,"currentIndex":0}
--    playbackStatus em: idle | playing | paused | awaiting_interaction | unavailable
--    platform em: android | web | windows | tv
--    repeat (Media3): 0=off, 1=one, 2=all
-- 2) POST /rest/v1/rpc/ouvira_connect_devices
--    Req: {"p_profile":"uuid","p_device":"uuid"}
--    Res: {"serverNow":"UTC","devices":[{"id":"uuid","label":"...","revoked":false,"self":false,
--          "platform":"web","online":true,"acceptCommands":true,"updatedAt":"UTC","expiresAt":"UTC","state":{...}|null}]}
-- 3) POST /rest/v1/rpc/ouvira_connect_send
--    Req: {"p_profile":"uuid","p_device":"uuid","p_target":"uuid","p_command":"uuid",
--          "p_type":"play|pause|toggle|next|previous|seek|set_volume|set_shuffle|set_repeat",
--          "p_payload":{},"p_ttl_sec":30}
--    Payloads por tipo:
--      play|pause|toggle|next|previous -> {}
--      seek -> {"positionMs":0..604800000}
--      set_volume -> {"volumePct":0..100}
--      set_shuffle -> {"enabled":true|false}
--      set_repeat -> {"mode":0|1|2}
--    Res: {"deduplicated":false,"serverNow":"UTC","command":{"id":"uuid","sender":"uuid","target":"uuid",
--          "type":"next","payload":{},"status":"pending","message":"","createdAt":"UTC","expiresAt":"UTC","ackedAt":null}}
-- 4) POST /rest/v1/rpc/ouvira_connect_poll
--    Req: {"p_profile":"uuid","p_device":"uuid","p_limit":10}
--    Res: {"enabled":true,"serverNow":"UTC","commands":[...]}
-- 5) POST /rest/v1/rpc/ouvira_connect_ack
--    Req: {"p_profile":"uuid","p_device":"uuid","p_command":"uuid",
--          "p_status":"executed|awaiting_interaction|rejected|expired","p_message":"...","p_state":{...}|null}
--    Res: {"alreadyFinalized":false,"serverNow":"UTC","command":{...}}
-- 6) POST /rest/v1/rpc/ouvira_connect_status
--    Req: {"p_profile":"uuid","p_device":"uuid","p_command":"uuid"}
--    Res: {"serverNow":"UTC","command":{...}}
-- 7) POST /rest/v1/rpc/ouvira_connect_revoke
--    Req: {"p_profile":"uuid","p_device":"uuid","p_target":"uuid"}
--    Res: {"revoked":true,"target":"uuid","selfRevoked":false,"serverNow":"UTC"}
begin;

create table ouvira.connect_presence (
  profile uuid not null references ouvira.profiles on delete cascade,
  device uuid not null references ouvira.sync_devices on delete cascade,
  platform text not null check (platform in ('android','web','windows','tv')),
  accept_commands boolean not null default false,
  state jsonb not null default '{"playing":false,"playbackStatus":"idle","title":"","artist":"","album":"","positionMs":0,"durationMs":0,"volumePct":100,"shuffle":false,"repeat":0,"queueSize":0,"currentIndex":-1}'::jsonb,
  updated_at timestamptz not null default clock_timestamp(),
  expires_at timestamptz not null,
  primary key (profile, device)
);
create index on ouvira.connect_presence (profile, expires_at);

create table ouvira.connect_commands (
  profile uuid not null references ouvira.profiles on delete cascade,
  id uuid not null,
  sender uuid not null references ouvira.sync_devices on delete cascade,
  target uuid not null references ouvira.sync_devices on delete cascade,
  type text not null,
  payload jsonb not null default '{}'::jsonb,
  request bytea not null,
  status text not null default 'pending' check (status in ('pending','executed','awaiting_interaction','rejected','expired')),
  result_message text not null default '',
  created_at timestamptz not null default clock_timestamp(),
  expires_at timestamptz not null,
  acked_at timestamptz,
  primary key (profile, id),
  check (sender <> target),
  check (expires_at > created_at)
);
create index on ouvira.connect_commands (profile, target, status, created_at);
create index on ouvira.connect_commands (profile, expires_at);

-- Validação e utilitários internos -----------------------------------------------------------------

create function ouvira.connect_utc(ts timestamptz) returns text language sql immutable set search_path = '' as $$
  select case when ts is null then null else to_char(ts at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"') end $$;

create function ouvira.connect_idle_state() returns jsonb language sql immutable set search_path = '' as $$
  select '{"playing":false,"playbackStatus":"idle","title":"","artist":"","album":"","positionMs":0,"durationMs":0,"volumePct":100,"shuffle":false,"repeat":0,"queueSize":0,"currentIndex":-1}'::jsonb $$;

-- Reaproveita ouvira.sync_text (bloqueia e-mail, URI, caminho local) e adiciona bloqueio de tokens e controles.
create function ouvira.connect_text(j jsonb, required boolean, most int) returns boolean language sql immutable set search_path = '' as $$
  select case when ouvira.sync_text(j, required, most) is not true then false
    else (j #>> '{}') !~* all (array[
      e'[\x01-\x1f\x7f]',
      'eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}',
      '\mbearer\s+\S',
      '\msb_secret_\S'
    ]) end $$;

create function ouvira.connect_index_valid(j jsonb, queue_size bigint) returns boolean language sql immutable set search_path = '' as $$
  select case when jsonb_typeof(j) = 'number' and j::text ~ '^-?[0-9]{1,6}$' then
      (j::text::bigint = -1) or (queue_size > 0 and j::text::bigint >= 0 and j::text::bigint < queue_size)
    else false end $$;

create function ouvira.check_connect_state(b jsonb) returns void language plpgsql immutable set search_path = '' as $$
declare qsize bigint; good boolean;
begin
  good := case when jsonb_typeof(b) is distinct from 'object' then false
    else b - array['playing','playbackStatus','title','artist','album','positionMs','durationMs','volumePct','shuffle','repeat','queueSize','currentIndex'] = '{}'::jsonb
      and jsonb_typeof(b -> 'playing') is not distinct from 'boolean'
      and jsonb_typeof(b -> 'playbackStatus') is not distinct from 'string'
      and (b ->> 'playbackStatus') in ('idle','playing','paused','awaiting_interaction','unavailable')
      and ouvira.connect_text(b -> 'title', false, 200)
      and ouvira.connect_text(b -> 'artist', false, 200)
      and ouvira.connect_text(b -> 'album', false, 200)
      and ouvira.sync_integer(b -> 'positionMs', 604800000)
      and ouvira.sync_integer(b -> 'durationMs', 604800000)
      and ouvira.sync_integer(b -> 'volumePct', 100)
      and jsonb_typeof(b -> 'shuffle') is not distinct from 'boolean'
      and ouvira.sync_integer(b -> 'repeat', 2)
      and ouvira.sync_integer(b -> 'queueSize', 5000) end;
  if good then
    qsize := (b -> 'queueSize')::text::bigint;
    good := ouvira.connect_index_valid(b -> 'currentIndex', qsize);
  end if;
  if good is not true then raise exception 'Estado de reprodução inválido' using errcode = '22023'; end if;
end $$;

create function ouvira.check_connect_command(c_type text, p jsonb) returns void language plpgsql immutable set search_path = '' as $$
declare good boolean;
begin
  if c_type is null or jsonb_typeof(p) is distinct from 'object' then
    raise exception 'Comando inválido' using errcode = '22023';
  end if;
  good := case c_type
    when 'play' then p = '{}'::jsonb
    when 'pause' then p = '{}'::jsonb
    when 'toggle' then p = '{}'::jsonb
    when 'next' then p = '{}'::jsonb
    when 'previous' then p = '{}'::jsonb
    when 'seek' then p - array['positionMs'] = '{}'::jsonb and ouvira.sync_integer(p -> 'positionMs', 604800000)
    when 'set_volume' then p - array['volumePct'] = '{}'::jsonb and ouvira.sync_integer(p -> 'volumePct', 100)
    when 'set_shuffle' then p - array['enabled'] = '{}'::jsonb and jsonb_typeof(p -> 'enabled') is not distinct from 'boolean'
    when 'set_repeat' then p - array['mode'] = '{}'::jsonb and ouvira.sync_integer(p -> 'mode', 2)
    else false end;
  if good is not true then raise exception 'Comando inválido' using errcode = '22023'; end if;
end $$;

create function ouvira.connect_command_json(c ouvira.connect_commands) returns jsonb language sql immutable set search_path = '' as $$
  select jsonb_build_object(
    'id', c.id,
    'sender', c.sender,
    'target', c.target,
    'type', c.type,
    'payload', c.payload,
    'status', c.status,
    'message', c.result_message,
    'createdAt', ouvira.connect_utc(c.created_at),
    'expiresAt', ouvira.connect_utc(c.expires_at),
    'ackedAt', ouvira.connect_utc(c.acked_at)
  ) $$;

create function ouvira.connect_active_device(p_profile uuid, p_device uuid) returns void language plpgsql stable security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p_profile);
  if p_device is null or not exists (
    select 1 from ouvira.sync_devices d where d.id = p_device and d.profile = p_profile and d.revoked is null
  ) then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
end $$;

-- As chamadas do Connect no mesmo perfil entram em fila, sempre por esta trava e antes de qualquer linha.
-- Sem ela, revogações mútuas, confirmação com desligamento e limpezas simultâneas se travavam (40P01),
-- e um comando enviado durante o desligamento sobrevivia até o controle ser ligado de novo.
-- `or replace` permite atualizar um piloto existente aplicando só esta função (docs/homologacao-1.0.0.md).
create or replace function ouvira.connect_lock_device(p_profile uuid, p_device uuid) returns void language plpgsql volatile security definer set search_path = '' as $$
begin
  perform ouvira.need_profile(p_profile);
  if p_device is null then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
  perform pg_advisory_xact_lock(hashtextextended('ouvira.connect.' || p_profile, 0));
  perform 1 from ouvira.sync_devices d where d.id = p_device and d.profile = p_profile and d.revoked is null for share;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;
end $$;

-- Limpeza oportunista de comandos temporários já encerrados/expirados há mais de 10 minutos.
create function ouvira.connect_prune(p_profile uuid, moment timestamptz) returns void language sql volatile security definer set search_path = '' as $$
  delete from ouvira.connect_commands c
   where c.profile = p_profile and c.expires_at < moment - interval '10 minutes' $$;

-- RPC ----------------------------------------------------------------------------------------------

-- Ativação voluntária (opt-in), heartbeat de presença com expiração curta ou desativação imediata.
create function public.ouvira_connect_presence(
  p_profile uuid,
  p_device uuid,
  p_enabled boolean,
  p_platform text default 'web',
  p_state jsonb default null,
  p_ttl_sec int default 45
) returns jsonb language plpgsql volatile security definer set search_path = '' as $$
declare
  now_ts timestamptz := clock_timestamp();
  exp_ts timestamptz;
  clean_state jsonb := nullif(p_state, 'null'::jsonb);
begin
  perform ouvira.connect_lock_device(p_profile, p_device);
  if p_enabled is null then raise exception 'Parâmetro inválido' using errcode = '22023'; end if;

  if not p_enabled then
    update ouvira.connect_presence pr
       set accept_commands = false, state = ouvira.connect_idle_state(), updated_at = now_ts, expires_at = now_ts
     where pr.profile = p_profile and pr.device = p_device;
    update ouvira.connect_commands c
       set status = 'rejected', result_message = 'Controle remoto desativado', acked_at = now_ts
     where c.profile = p_profile and c.target = p_device and c.status = 'pending';
    perform ouvira.connect_prune(p_profile, now_ts);
    return jsonb_build_object('enabled', false, 'device', p_device, 'serverNow', ouvira.connect_utc(now_ts));
  end if;

  if p_platform is null or p_platform not in ('android','web','windows','tv') then
    raise exception 'Plataforma inválida' using errcode = '22023';
  end if;
  if p_ttl_sec is null or p_ttl_sec not between 1 and 120 then
    raise exception 'Validade de presença inválida' using errcode = '22023';
  end if;
  if clean_state is not null then perform ouvira.check_connect_state(clean_state); end if;

  exp_ts := now_ts + make_interval(secs => p_ttl_sec);
  insert into ouvira.connect_presence as pr (profile, device, platform, accept_commands, state, updated_at, expires_at)
    values (p_profile, p_device, p_platform, true, coalesce(clean_state, ouvira.connect_idle_state()), now_ts, exp_ts)
    on conflict (profile, device) do update
      set platform = excluded.platform,
          accept_commands = true,
          state = coalesce(clean_state, pr.state),
          updated_at = now_ts,
          expires_at = exp_ts;

  perform ouvira.connect_prune(p_profile, now_ts);
  return jsonb_build_object(
    'enabled', true,
    'device', p_device,
    'platform', p_platform,
    'expiresAt', ouvira.connect_utc(exp_ts),
    'serverNow', ouvira.connect_utc(now_ts)
  );
end $$;

-- Lista os aparelhos do perfil e sua presença ativa (estado só é exibido enquanto online e opt-in).
create function public.ouvira_connect_devices(p_profile uuid, p_device uuid) returns jsonb
language plpgsql stable security definer set search_path = '' as $$
declare now_ts timestamptz := clock_timestamp();
begin
  perform ouvira.connect_active_device(p_profile, p_device);
  return jsonb_build_object(
    'serverNow', ouvira.connect_utc(now_ts),
    'devices', (
      select coalesce(jsonb_agg(jsonb_build_object(
        'id', d.id,
        'label', d.label,
        'revoked', d.revoked is not null,
        'self', d.id = p_device,
        'platform', pr.platform,
        'online', (d.revoked is null and pr.device is not null and pr.accept_commands and pr.expires_at > now_ts),
        'acceptCommands', (d.revoked is null and pr.device is not null and pr.accept_commands and pr.expires_at > now_ts),
        'updatedAt', case when d.revoked is null then ouvira.connect_utc(pr.updated_at) else null end,
        'expiresAt', case when d.revoked is null and pr.accept_commands then ouvira.connect_utc(pr.expires_at) else null end,
        'state', case when d.revoked is null and pr.device is not null and pr.accept_commands and pr.expires_at > now_ts
          then pr.state else null end
      ) order by d.created, d.id), '[]'::jsonb)
      from ouvira.sync_devices d
      left join ouvira.connect_presence pr on pr.profile = d.profile and pr.device = d.id
      where d.profile = p_profile
    )
  );
end $$;

-- Envia comando idempotente e temporário para outro aparelho ativo e opt-in do mesmo perfil.
create function public.ouvira_connect_send(
  p_profile uuid,
  p_device uuid,
  p_target uuid,
  p_command uuid,
  p_type text,
  p_payload jsonb default '{}'::jsonb,
  p_ttl_sec int default 30
) returns jsonb language plpgsql volatile security definer set search_path = '' as $$
declare
  now_ts timestamptz := clock_timestamp();
  clean_payload jsonb := coalesce(nullif(p_payload, 'null'::jsonb), '{}'::jsonb);
  fingerprint bytea;
  existing ouvira.connect_commands;
  made ouvira.connect_commands;
  pending_count int;
begin
  perform ouvira.connect_lock_device(p_profile, p_device);
  if p_command is null or p_target is null or p_target = p_device then
    raise exception 'Destino ou comando inválido' using errcode = '22023';
  end if;
  if p_ttl_sec is null or p_ttl_sec not between 1 and 60 then
    raise exception 'Validade de comando inválida' using errcode = '22023';
  end if;
  perform ouvira.check_connect_command(p_type, clean_payload);

  fingerprint := sha256(convert_to(jsonb_build_array(p_device, p_target, p_type, clean_payload)::text, 'UTF8'));
  perform pg_advisory_xact_lock(hashtextextended('ouvira.connect.cmd.' || p_profile || '.' || p_command, 0));

  select * into existing from ouvira.connect_commands c where c.profile = p_profile and c.id = p_command for update;
  if existing.id is not null then
    if existing.request <> fingerprint then
      raise exception 'Comando já usado com outro conteúdo' using errcode = '22023';
    end if;
    if existing.status = 'pending' and existing.expires_at <= now_ts then
      update ouvira.connect_commands c
         set status = 'expired', result_message = 'Comando expirado', acked_at = coalesce(c.acked_at, now_ts)
       where c.profile = p_profile and c.id = p_command
       returning * into existing;
    end if;
    return jsonb_build_object(
      'deduplicated', true,
      'serverNow', ouvira.connect_utc(now_ts),
      'command', ouvira.connect_command_json(existing)
    );
  end if;

  -- Verifica aparelho de destino no mesmo perfil e não revogado.
  perform 1 from ouvira.sync_devices d where d.id = p_target and d.profile = p_profile and d.revoked is null for share;
  if not found then raise exception 'Aparelho de destino sem acesso' using errcode = '42501'; end if;

  -- Exige ativação voluntária e presença ainda vigente no servidor.
  if not exists (
    select 1 from ouvira.connect_presence pr
     where pr.profile = p_profile and pr.device = p_target and pr.accept_commands and pr.expires_at > now_ts
  ) then raise exception 'Aparelho indisponível ou controle remoto desativado' using errcode = '22023'; end if;

  update ouvira.connect_commands c
     set status = 'expired', result_message = 'Comando expirado', acked_at = coalesce(c.acked_at, now_ts)
   where c.profile = p_profile and c.target = p_target and c.status = 'pending' and c.expires_at <= now_ts;

  select count(*) into pending_count from ouvira.connect_commands c
   where c.profile = p_profile and c.target = p_target and c.status = 'pending' and c.expires_at > now_ts;
  if pending_count >= 20 then
    raise exception 'Muitos comandos pendentes para este aparelho' using errcode = '22023';
  end if;

  insert into ouvira.connect_commands (profile, id, sender, target, type, payload, request, status, created_at, expires_at)
    values (p_profile, p_command, p_device, p_target, p_type, clean_payload, fingerprint, 'pending', now_ts, now_ts + make_interval(secs => p_ttl_sec))
    returning * into made;

  perform ouvira.connect_prune(p_profile, now_ts);
  return jsonb_build_object(
    'deduplicated', false,
    'serverNow', ouvira.connect_utc(now_ts),
    'command', ouvira.connect_command_json(made)
  );
end $$;

-- Polling limitado em primeiro plano para o aparelho opt-in receber comandos pendentes não expirados.
create function public.ouvira_connect_poll(p_profile uuid, p_device uuid, p_limit int default 10) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  now_ts timestamptz := clock_timestamp();
  active_host boolean;
begin
  perform ouvira.connect_lock_device(p_profile, p_device);
  if p_limit is null or p_limit not between 1 and 20 then
    raise exception 'Limite inválido' using errcode = '22023';
  end if;

  select exists (
    select 1 from ouvira.connect_presence pr
     where pr.profile = p_profile and pr.device = p_device and pr.accept_commands and pr.expires_at > now_ts
  ) into active_host;

  update ouvira.connect_commands c
     set status = 'expired', result_message = 'Comando expirado', acked_at = coalesce(c.acked_at, now_ts)
   where c.profile = p_profile and c.target = p_device and c.status = 'pending' and c.expires_at <= now_ts;

  update ouvira.connect_commands c
     set status = 'rejected', result_message = 'Controlador revogado', acked_at = coalesce(c.acked_at, now_ts)
    from ouvira.sync_devices s
   where c.profile = p_profile and c.target = p_device and c.status = 'pending'
     and s.id = c.sender and s.profile = p_profile and s.revoked is not null;

  perform ouvira.connect_prune(p_profile, now_ts);

  if not active_host then
    return jsonb_build_object('enabled', false, 'serverNow', ouvira.connect_utc(now_ts), 'commands', '[]'::jsonb);
  end if;

  return jsonb_build_object(
    'enabled', true,
    'serverNow', ouvira.connect_utc(now_ts),
    'commands', (
      select coalesce(jsonb_agg(ouvira.connect_command_json(q) order by q.created_at, q.id), '[]'::jsonb)
      from (
        select c.* from ouvira.connect_commands c
         where c.profile = p_profile and c.target = p_device and c.status = 'pending' and c.expires_at > now_ts
         order by c.created_at, c.id
         limit p_limit
      ) q
    )
  );
end $$;

-- Confirma execução (ou recusa/awaiting_interaction/expiração) de um comando e atualiza estado opcional.
create function public.ouvira_connect_ack(
  p_profile uuid,
  p_device uuid,
  p_command uuid,
  p_status text,
  p_message text default '',
  p_state jsonb default null
) returns jsonb language plpgsql volatile security definer set search_path = '' as $$
declare
  now_ts timestamptz := clock_timestamp();
  clean_state jsonb := nullif(p_state, 'null'::jsonb);
  msg text := trim(coalesce(p_message, ''));
  row_cmd ouvira.connect_commands;
  was_final boolean := false;
begin
  perform ouvira.connect_lock_device(p_profile, p_device);
  if p_command is null or p_status is null or p_status not in ('executed','awaiting_interaction','rejected','expired') then
    raise exception 'Confirmação inválida' using errcode = '22023';
  end if;
  if ouvira.connect_text(to_jsonb(msg), false, 160) is not true then
    raise exception 'Mensagem inválida' using errcode = '22023';
  end if;
  if clean_state is not null then perform ouvira.check_connect_state(clean_state); end if;

  select * into row_cmd from ouvira.connect_commands c
   where c.profile = p_profile and c.id = p_command and c.target = p_device for update;
  if row_cmd.id is null then raise exception 'Comando sem acesso' using errcode = '42501'; end if;

  if row_cmd.status <> 'pending' then
    was_final := true;
  elsif row_cmd.expires_at <= now_ts then
    update ouvira.connect_commands c
       set status = 'expired', result_message = 'Comando expirado', acked_at = now_ts
     where c.profile = p_profile and c.id = p_command
     returning * into row_cmd;
  else
    update ouvira.connect_commands c
       set status = p_status, result_message = msg, acked_at = now_ts
     where c.profile = p_profile and c.id = p_command
     returning * into row_cmd;
  end if;

  if clean_state is not null then
    update ouvira.connect_presence pr
       set state = clean_state, updated_at = now_ts
     where pr.profile = p_profile and pr.device = p_device and pr.accept_commands;
  end if;

  return jsonb_build_object(
    'alreadyFinalized', was_final,
    'serverNow', ouvira.connect_utc(now_ts),
    'command', ouvira.connect_command_json(row_cmd)
  );
end $$;

-- Consulta recibo de comando enviado ou recebido por este aparelho.
create function public.ouvira_connect_status(p_profile uuid, p_device uuid, p_command uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare
  now_ts timestamptz := clock_timestamp();
  row_cmd ouvira.connect_commands;
begin
  perform ouvira.connect_lock_device(p_profile, p_device);
  if p_command is null then raise exception 'Comando inválido' using errcode = '22023'; end if;

  select * into row_cmd from ouvira.connect_commands c
   where c.profile = p_profile and c.id = p_command and (c.sender = p_device or c.target = p_device) for update;
  if row_cmd.id is null then raise exception 'Comando sem acesso' using errcode = '42501'; end if;

  if row_cmd.status = 'pending' and row_cmd.expires_at <= now_ts then
    update ouvira.connect_commands c
       set status = 'expired', result_message = 'Comando expirado', acked_at = now_ts
     where c.profile = p_profile and c.id = p_command
     returning * into row_cmd;
  end if;

  return jsonb_build_object('serverNow', ouvira.connect_utc(now_ts), 'command', ouvira.connect_command_json(row_cmd));
end $$;

-- Revoga aparelho no perfil, encerra sua presença e rejeita comandos pendentes de/para ele.
create function public.ouvira_connect_revoke(p_profile uuid, p_device uuid, p_target uuid) returns jsonb
language plpgsql volatile security definer set search_path = '' as $$
declare now_ts timestamptz := clock_timestamp();
begin
  perform ouvira.connect_lock_device(p_profile, p_device);
  if p_target is null then raise exception 'Aparelho inválido' using errcode = '22023'; end if;

  update ouvira.sync_devices d
     set revoked = coalesce(d.revoked, now_ts)
   where d.id = p_target and d.profile = p_profile;
  if not found then raise exception 'Aparelho sem acesso' using errcode = '42501'; end if;

  delete from ouvira.connect_presence pr where pr.profile = p_profile and pr.device = p_target;
  update ouvira.connect_commands c
     set status = 'rejected', result_message = 'Aparelho revogado', acked_at = coalesce(c.acked_at, now_ts)
   where c.profile = p_profile and c.status = 'pending' and (c.sender = p_target or c.target = p_target);

  return jsonb_build_object(
    'revoked', true,
    'target', p_target,
    'selfRevoked', p_target = p_device,
    'serverNow', ouvira.connect_utc(now_ts)
  );
end $$;

-- Privilégios e RLS --------------------------------------------------------------------------------
-- RLS sem política: acesso direto às tabelas é negado; apenas authenticated executa as RPC públicas.
do $$ declare who text; t text; f regprocedure; begin
  for t in select unnest(array['connect_presence','connect_commands']) loop
    execute format('alter table ouvira.%I enable row level security', t);
  end loop;
  for who in select 'public' union all select quote_ident(rolname) from pg_roles where rolname in ('anon','authenticated','service_role') loop
    execute format('revoke all on ouvira.connect_presence, ouvira.connect_commands from %s', who);
    for f in select p.oid::regprocedure from pg_proc p where p.pronamespace = 'ouvira'::regnamespace
          and p.proname in (
            'connect_utc','connect_idle_state','connect_text','connect_index_valid',
            'check_connect_state','check_connect_command','connect_command_json',
            'connect_active_device','connect_lock_device','connect_prune'
          )
        or p.pronamespace = 'public'::regnamespace
          and p.proname in (
            'ouvira_connect_presence','ouvira_connect_devices','ouvira_connect_send',
            'ouvira_connect_poll','ouvira_connect_ack','ouvira_connect_status','ouvira_connect_revoke'
          ) loop
      execute format('revoke all on function %s from %s', f, who);
    end loop;
  end loop;
end $$;

grant execute on function
  public.ouvira_connect_presence,
  public.ouvira_connect_devices,
  public.ouvira_connect_send,
  public.ouvira_connect_poll,
  public.ouvira_connect_ack,
  public.ouvira_connect_status,
  public.ouvira_connect_revoke
to authenticated;

commit;
