// Testa 005_connect.sql sobre 001_access.sql e 002_sync.sql em um PostgreSQL embutido (PGlite), sem rede.
// Uso: node connect.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import assert from 'node:assert/strict'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const db = new PGlite()

// Substitutos mínimos do Supabase, com os grants amplos aplicados por padrão.
await db.exec(`create role anon; create role authenticated; create role service_role bypassrls;
  create schema auth; create table auth.users (id uuid primary key);
  create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
  grant usage on schema auth, public to anon, authenticated, service_role;
  alter default privileges grant all on functions to anon, authenticated, service_role;
  alter default privileges grant all on tables to anon, authenticated, service_role;`)

for (const file of ['001_access.sql', '002_sync.sql', '005_connect.sql']) {
  await db.exec(readFileSync(new URL(file, import.meta.url), 'utf8'))
}

const uuid = () => crypto.randomUUID()
const account = { ana: uuid(), bia: uuid() }
const admin = async (sql, args = []) => (await db.query(sql, args)).rows
for (const id of Object.values(account)) await admin('insert into auth.users values ($1)', [id])

const as = async (who, sql, args = [], role = who ? 'authenticated' : 'anon') => {
  await db.exec(`select set_config('request.jwt.claim.sub', '${account[who] ?? ''}', false); set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}

const rpc = async (who, fn, params = {}, role) => {
  const names = Object.keys(params)
  const jsonParams = new Set(['p_body', 'p_state', 'p_payload'])
  const args = names.map(n => jsonParams.has(n) && params[n] !== null ? JSON.stringify(params[n]) : params[n])
  const rows = await as(who, `select public.ouvira_${fn}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`, args, role)
  assert.equal(rows.length, 1)
  return rows[0].r
}

const refused = (promise, code) => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); return true })

const link = async (who, p_profile = null, p_label = 'Android', p_name = 'Principal') => {
  const r = await rpc(who, 'register', { p_name, p_profile, p_device: uuid(), p_label })
  return { who, profile: r.profile.id, device: r.device, label: p_label }
}

const state = (more = {}) => ({
  playing: true,
  playbackStatus: 'playing',
  title: 'Aurora em Lilás',
  artist: 'Sintetizador Ouvira',
  album: 'Estúdio Local',
  positionMs: 12000,
  durationMs: 180000,
  volumePct: 85,
  shuffle: false,
  repeat: 0,
  queueSize: 4,
  currentIndex: 0,
  ...more,
})

const presence = (at, more = {}) => rpc(at.who, 'connect_presence', {
  p_profile: at.profile, p_device: at.device, p_enabled: true, p_platform: 'web', p_state: state(), p_ttl_sec: 45, ...more,
})
const devices = (at) => rpc(at.who, 'connect_devices', { p_profile: at.profile, p_device: at.device })
const send = (at, target, type, payload = {}, more = {}) => rpc(at.who, 'connect_send', {
  p_profile: at.profile, p_device: at.device, p_target: target.device ?? target, p_command: uuid(), p_type: type, p_payload: payload, p_ttl_sec: 30, ...more,
})
const poll = (at, p_limit = 10) => rpc(at.who, 'connect_poll', { p_profile: at.profile, p_device: at.device, p_limit })
const ack = (at, p_command, p_status = 'executed', p_message = 'Executado', p_state = null) => rpc(at.who, 'connect_ack', {
  p_profile: at.profile, p_device: at.device, p_command, p_status, p_message, p_state,
})
const cmdStatus = (at, p_command) => rpc(at.who, 'connect_status', { p_profile: at.profile, p_device: at.device, p_command })
const revoke = (at, target) => rpc(at.who, 'connect_revoke', { p_profile: at.profile, p_device: at.device, p_target: target.device ?? target })

const web = await link('ana', null, 'Ouvira Web')
const phone = await link('ana', web.profile, 'Android')
const other = await link('bia', null, 'Outro Celular')

test('ativação voluntária: aparelho só aceita comandos após opt-in e sai imediatamente ao desativar', async () => {
  const initial = await devices(phone)
  assert.equal(initial.devices.length, 2)
  assert.ok(initial.devices.every(d => d.online === false && d.acceptCommands === false && d.state === null))

  // Sem opt-in do Web, enviar comando é recusado e poll retorna desativado.
  await refused(send(phone, web, 'play'), '22023')
  assert.deepEqual((await poll(web)).commands, [])
  assert.equal((await poll(web)).enabled, false)

  // Web ativa voluntariamente.
  const on = await presence(web, { p_platform: 'web', p_state: state({ title: 'AC/DC - 50/50' }) })
  assert.equal(on.enabled, true)
  assert.equal(on.platform, 'web')
  assert.match(on.expiresAt, /Z$/)

  const listed = await devices(phone)
  const webRow = listed.devices.find(d => d.id === web.device)
  const phoneRow = listed.devices.find(d => d.id === phone.device)
  assert.equal(webRow.online, true)
  assert.equal(webRow.acceptCommands, true)
  assert.equal(webRow.self, false)
  assert.equal(webRow.state.title, 'AC/DC - 50/50')
  assert.equal(phoneRow.self, true)
  assert.equal(phoneRow.online, false)

  // Envia comando e depois Web desativa antes de executar -> comando pendente é rejeitado.
  const sent = await send(phone, web, 'next')
  assert.equal(sent.deduplicated, false)
  assert.equal(sent.command.status, 'pending')

  const off = await presence(web, { p_enabled: false })
  assert.equal(off.enabled, false)
  const afterOff = await devices(phone)
  assert.equal(afterOff.devices.find(d => d.id === web.device).online, false)
  assert.equal(afterOff.devices.find(d => d.id === web.device).state, null)
  assert.equal((await cmdStatus(phone, sent.command.id)).command.status, 'rejected')
  await refused(send(phone, web, 'pause'), '22023')
})

test('fluxo completo Web <-> Android: presença, envio, poll, ack com estado e awaiting_interaction', async () => {
  await presence(web, { p_platform: 'web', p_state: state({ playing: false, playbackStatus: 'paused', volumePct: 60 }) })
  await presence(phone, { p_platform: 'android', p_state: state({ title: 'Modo Viagem', playing: true, volumePct: 90 }) })

  // Android controla Web (autoplay bloqueado -> awaiting_interaction)
  const playCmd = await send(phone, web, 'play')
  const polled = await poll(web)
  assert.equal(polled.enabled, true)
  assert.equal(polled.commands.length, 1)
  assert.equal(polled.commands[0].id, playCmd.command.id)
  assert.equal(polled.commands[0].type, 'play')

  const acked = await ack(web, playCmd.command.id, 'awaiting_interaction', 'Libere o áudio nesta aba',
    state({ playing: false, playbackStatus: 'awaiting_interaction', volumePct: 60 }))
  assert.equal(acked.alreadyFinalized, false)
  assert.equal(acked.command.status, 'awaiting_interaction')
  assert.equal((await cmdStatus(phone, playCmd.command.id)).command.status, 'awaiting_interaction')
  assert.equal((await devices(phone)).devices.find(d => d.id === web.device).state.playbackStatus, 'awaiting_interaction')

  // Reenviar ack do mesmo comando é idempotente e não sobrescreve o recibo final.
  const ackAgain = await ack(web, playCmd.command.id, 'executed', 'Trocado')
  assert.equal(ackAgain.alreadyFinalized, true)
  assert.equal(ackAgain.command.status, 'awaiting_interaction')

  // Web controla Android com comandos parametrizados (seek, set_volume, set_shuffle, set_repeat)
  const cmds = [
    await send(web, phone, 'seek', { positionMs: 45000 }),
    await send(web, phone, 'set_volume', { volumePct: 72 }),
    await send(web, phone, 'set_shuffle', { enabled: true }),
    await send(web, phone, 'set_repeat', { mode: 2 }),
  ]
  const phoneQueue = await poll(phone)
  assert.deepEqual(phoneQueue.commands.map(c => c.id), cmds.map(c => c.command.id))
  for (const c of phoneQueue.commands) {
    const r = await ack(phone, c.id, 'executed', 'Aplicado', state({ positionMs: 45000, volumePct: 72, shuffle: true, repeat: 2 }))
    assert.equal(r.command.status, 'executed')
  }
  assert.deepEqual((await poll(phone)).commands, [])
  const phoneState = (await devices(web)).devices.find(d => d.id === phone.device).state
  assert.equal(phoneState.positionMs, 45000)
  assert.equal(phoneState.volumePct, 72)
  assert.equal(phoneState.shuffle, true)
  assert.equal(phoneState.repeat, 2)
})

test('idempotência de comando: reenvio devolve recibo original e reuso com outro conteúdo é recusado', async () => {
  await presence(web, { p_platform: 'web' })
  const p_command = uuid()
  const first = await send(phone, web, 'next', {}, { p_command })
  const retry = await send(phone, web, 'next', {}, { p_command })
  assert.equal(first.deduplicated, false)
  assert.equal(retry.deduplicated, true)
  assert.equal(retry.command.id, first.command.id)
  assert.equal((await poll(web)).commands.length, 1)

  // Mesmo UUID com tipo, payload ou destino diferente é recusado.
  await refused(send(phone, web, 'previous', {}, { p_command }), '22023')
  await refused(send(phone, web, 'seek', { positionMs: 1000 }, { p_command }), '22023')

  // Após ack, reenvio ainda devolve o recibo final já executado sem criar novo comando.
  await ack(web, p_command, 'executed', 'Avançado')
  const retryAfterAck = await send(phone, web, 'next', {}, { p_command })
  assert.equal(retryAfterAck.deduplicated, true)
  assert.equal(retryAfterAck.command.status, 'executed')
  assert.equal((await poll(web)).commands.length, 0)

  // Outra conta pode usar o mesmo p_command sem colisão nem vazamento.
  const otherSecond = await link('bia', other.profile, 'Bia Web')
  await presence(otherSecond, { p_platform: 'web' })
  const biaCmd = await send(other, otherSecond, 'pause', {}, { p_command })
  assert.equal(biaCmd.deduplicated, false)
  assert.equal(biaCmd.command.type, 'pause')
})

test('expiração de presença e expiração de comandos temporários impedem execução tardia', async () => {
  await presence(web, { p_platform: 'web', p_ttl_sec: 30 })
  const sent = await send(phone, web, 'toggle', {}, { p_ttl_sec: 10 })

  // Simula passagem do tempo expirando o comando no banco.
  await admin(`update ouvira.connect_commands set created_at = clock_timestamp() - interval '2 minutes', expires_at = clock_timestamp() - interval '1 second' where id = $1`, [sent.command.id])

  // Poll não entrega comando expirado e marca status = expired.
  assert.deepEqual((await poll(web)).commands, [])
  assert.equal((await cmdStatus(phone, sent.command.id)).command.status, 'expired')

  // Tentar confirmar comando expirado como executed nunca funciona.
  const fresh = await send(phone, web, 'next', {}, { p_ttl_sec: 10 })
  await admin(`update ouvira.connect_commands set created_at = clock_timestamp() - interval '2 minutes', expires_at = clock_timestamp() - interval '1 second' where id = $1`, [fresh.command.id])
  const lateAck = await ack(web, fresh.command.id, 'executed', 'Tardio')
  assert.equal(lateAck.command.status, 'expired')

  // Simula expiração de presença do Web.
  await admin(`update ouvira.connect_presence set expires_at = clock_timestamp() - interval '1 second' where device = $1`, [web.device])
  const listed = await devices(phone)
  const webRow = listed.devices.find(d => d.id === web.device)
  assert.equal(webRow.online, false)
  assert.equal(webRow.acceptCommands, false)
  assert.equal(webRow.state, null)
  await refused(send(phone, web, 'play'), '22023')
  assert.equal((await poll(web)).enabled, false)
})

test('limite de fila de comandos pendentes e limpeza oportunista de comandos antigos', async () => {
  const host = await link('ana', web.profile, 'Windows Teste')
  await presence(host, { p_platform: 'windows' })
  const ids = []
  for (let i = 0; i < 20; i++) {
    ids.push((await send(phone, host, 'set_volume', { volumePct: i })).command.id)
  }
  await refused(send(phone, host, 'pause'), '22023')

  // Expira todos e move para > 10 min atrás -> limpeza oportunista remove registros antigos.
  await admin(`update ouvira.connect_commands set created_at = clock_timestamp() - interval '20 minutes', expires_at = clock_timestamp() - interval '15 minutes' where target = $1`, [host.device])
  await poll(host)
  const left = await admin(`select 1 from ouvira.connect_commands where target = $1`, [host.device])
  assert.equal(left.length, 0)
})

test('validação estrita e privacidade: bloqueia campos extras, e-mails, URIs, caminhos locais e tokens', async () => {
  const badStates = [
    {},
    state({ extra: 1 }),
    state({ songId: 'local_1' }),
    state({ filePath: '/storage/emulated/0/a.mp3' }),
    state({ playbackStatus: 'buffering' }),
    state({ volumePct: 101 }),
    state({ volumePct: -1 }),
    state({ repeat: 3 }),
    state({ queueSize: 0, currentIndex: 0 }),
    state({ queueSize: 2, currentIndex: 2 }),
    state({ title: 'ana@exemplo.com' }),
    state({ artist: 'https://exemplo.com/a' }),
    state({ album: 'C:\\Musicas\\disco' }),
    state({ title: '/storage/emulated/0/Music/faixa.mp3' }),
    state({ title: 'Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura' }),
    state({ title: 'sb_secret_vazado_123' }),
    state({ title: 'Linha\nquebrada' }),
  ]
  for (const bad of badStates) {
    await refused(presence(web, { p_state: bad }), '22023')
  }
  for (const badPlat of ['ios', '', null]) await refused(presence(web, { p_platform: badPlat }), '22023')
  for (const badTtl of [0, -1, 121, null]) await refused(presence(web, { p_ttl_sec: badTtl }), '22023')

  await presence(web, { p_platform: 'web', p_state: state() })
  const badCmds = [
    ['play', { extra: true }],
    ['unknown', {}],
    ['seek', {}],
    ['seek', { positionMs: -1 }],
    ['seek', { positionMs: 604800001 }],
    ['set_volume', { volume: 0.5 }],
    ['set_volume', { volumePct: 101 }],
    ['set_shuffle', { enabled: 1 }],
    ['set_repeat', { mode: 'all' }],
    ['set_repeat', { mode: 3 }],
  ]
  for (const [type, payload] of badCmds) await refused(send(phone, web, type, payload), '22023')
  await refused(send(phone, phone, 'play'), '22023')
  for (const badTtl of [0, 61, null]) await refused(send(phone, web, 'play', {}, { p_ttl_sec: badTtl }), '22023')

  const okCmd = await send(phone, web, 'pause')
  await refused(ack(web, okCmd.command.id, 'executed', 'erro em /home/ana/a.mp3'), '22023')
  await refused(ack(web, okCmd.command.id, 'executed', 'token sb_secret_123'), '22023')
  await refused(ack(web, okCmd.command.id, 'invalid_status', 'ok'), '22023')
  await ack(web, okCmd.command.id, 'executed', 'Pausado com sucesso')
})

test('isolamento entre contas, perfis e colegas de grupo: nenhum vazamento ou controle cruzado', async () => {
  await presence(web, { p_platform: 'web', p_state: state({ title: 'Segredo da Ana' }) })
  const sent = await send(phone, web, 'play')

  // Bia compartilha grupo com Ana (vê perfil em ouvira.profiles via 001), mas não acessa Connect de Ana.
  const [{ g }] = await as('ana', `select ouvira.create_group($1, 'Banda') as g`, [web.profile])
  const [{ code }] = await as('ana', `select ouvira.create_invite($1, $2, 'ADMIN', now() + interval '1 hour') as code`, [web.profile, g])
  await as('bia', 'select ouvira.accept_invite($1, $2)', [other.profile, code])

  for (const forged of [
    { who: 'bia', profile: web.profile, device: web.device },
    { who: 'bia', profile: web.profile, device: other.device },
    { who: 'bia', profile: other.profile, device: web.device },
    { who: 'ana', profile: other.profile, device: web.device },
    { who: 'ana', profile: web.profile, device: uuid() },
  ]) {
    await refused(devices(forged), '42501')
    await refused(presence(forged), '42501')
    await refused(poll(forged), '42501')
    await refused(send(forged, web, 'pause'), '42501')
    await refused(ack(forged, sent.command.id, 'executed'), '42501')
    await refused(cmdStatus(forged, sent.command.id), '42501')
    await refused(revoke(forged, web), '42501')
  }

  // Mesmo na mesma conta (Ana), outro perfil não controla dispositivos do primeiro perfil.
  const secondProfile = await link('ana', null, 'Tablet', 'Outro Perfil')
  await refused(send(secondProfile, web, 'pause'), '42501')
  await refused(revoke(secondProfile, web), '42501')
  await refused(cmdStatus(secondProfile, sent.command.id), '42501')
  await ack(web, sent.command.id, 'executed', 'Limpeza')
})

test('revogação de aparelho corta presença, comandos pendentes e qualquer chamada futura', async () => {
  const tablet = await link('ana', web.profile, 'Tablet Revogável')
  await presence(tablet, { p_platform: 'android' })
  await presence(web, { p_platform: 'web' })

  const toTablet = await send(phone, tablet, 'next')
  const fromTablet = await send(tablet, web, 'pause')

  // Revoga via ouvira_connect_revoke
  const rev = await revoke(phone, tablet)
  assert.equal(rev.revoked, true)
  assert.equal(rev.target, tablet.device)
  assert.equal(rev.selfRevoked, false)

  // Presença removida e comandos de/para o tablet rejeitados.
  const listed = await devices(phone)
  const tabRow = listed.devices.find(d => d.id === tablet.device)
  assert.equal(tabRow.revoked, true)
  assert.equal(tabRow.online, false)
  assert.equal(tabRow.state, null)
  assert.equal((await cmdStatus(phone, toTablet.command.id)).command.status, 'rejected')
  assert.equal((await cmdStatus(web, fromTablet.command.id)).command.status, 'rejected')
  assert.deepEqual((await poll(web)).commands, [])

  // Tablet revogado não pode mais enviar, consultar, fazer poll ou heartbeat.
  await refused(presence(tablet), '42501')
  await refused(devices(tablet), '42501')
  await refused(poll(tablet), '42501')
  await refused(send(tablet, web, 'play'), '42501')
  await refused(send(phone, tablet, 'play'), '42501')

  // Revogação feita via 002_sync.sql (ouvira_revoke) também derruba comandos pendentes no poll.
  const extra = await link('ana', web.profile, 'Extra')
  const fromExtra = await send(extra, web, 'previous')
  await rpc('ana', 'revoke', { p_profile: web.profile, p_device: extra.device })
  assert.deepEqual((await poll(web)).commands, [])
  assert.equal((await cmdStatus(web, fromExtra.command.id)).command.status, 'rejected')
})

test('anônimo, service_role, privilégios mínimos e cascata ao excluir perfil', async () => {
  const calls = {
    connect_presence: { p_profile: web.profile, p_device: web.device, p_enabled: true, p_platform: 'web', p_state: state(), p_ttl_sec: 30 },
    connect_devices: { p_profile: web.profile, p_device: web.device },
    connect_send: { p_profile: web.profile, p_device: phone.device, p_target: web.device, p_command: uuid(), p_type: 'play', p_payload: {}, p_ttl_sec: 30 },
    connect_poll: { p_profile: web.profile, p_device: web.device, p_limit: 5 },
    connect_ack: { p_profile: web.profile, p_device: web.device, p_command: uuid(), p_status: 'executed', p_message: '', p_state: null },
    connect_status: { p_profile: web.profile, p_device: web.device, p_command: uuid() },
    connect_revoke: { p_profile: web.profile, p_device: phone.device, p_target: web.device },
  }
  for (const [fn, params] of Object.entries(calls)) {
    for (const role of ['anon', 'service_role', 'authenticated']) {
      await refused(rpc('', fn, params, role), '42501')
    }
  }

  for (const role of ['anon', 'authenticated', 'service_role']) {
    for (const t of ['connect_presence', 'connect_commands']) {
      for (const sql of [`select * from ouvira.${t}`, `delete from ouvira.${t}`]) {
        await refused(as('ana', sql, [], role), '42501')
      }
    }
  }

  assert.deepEqual(await admin(`select relname from pg_class where relnamespace = 'ouvira'::regnamespace and relkind = 'r' and not relrowsecurity`), [])
  const granted = await admin(`select p.pronamespace::regnamespace::text || '.' || p.proname as f, r.rolname as who from pg_proc p, pg_roles r
    where (p.proname like 'ouvira\\_connect\\_%' or p.proname like 'connect\\_%' or p.proname like 'check\\_connect\\_%')
      and p.pronamespace in ('ouvira'::regnamespace, 'public'::regnamespace)
      and r.rolname in ('anon','authenticated','service_role')
      and has_function_privilege(r.oid, p.oid, 'execute')
    order by 1`)
  assert.deepEqual(granted, ['ack', 'devices', 'poll', 'presence', 'revoke', 'send', 'status'].map(v => ({
    f: `public.ouvira_connect_${v}`, who: 'authenticated',
  })))

  const loose = await admin(`select proname from pg_proc where pronamespace = 'public'::regnamespace and proname like 'ouvira\\_connect\\_%' and (not prosecdef or proconfig is null)`)
  assert.deepEqual(loose, [])

  // Excluir perfil apaga presença e comandos em cascata.
  const temp1 = await link('ana', null, 'Temp1', 'Temporário')
  const temp2 = await link('ana', temp1.profile, 'Temp2')
  await presence(temp1, { p_platform: 'web' })
  await send(temp2, temp1, 'play')
  await as('ana', 'delete from ouvira.profiles where id = $1', [temp1.profile])
  for (const t of ['connect_presence', 'connect_commands']) {
    assert.equal((await admin(`select 1 from ouvira.${t} where profile = $1`, [temp1.profile])).length, 0, t)
  }
})
