// Testa 006_events.sql sobre 001_access.sql e 002_sync.sql em PGlite, sem depender de 003-005 e sem rede.
// Uso: node events.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import assert from 'node:assert/strict'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const db = new PGlite()
await db.exec(`create role anon; create role authenticated; create role service_role bypassrls;
  create schema auth; create table auth.users (id uuid primary key);
  create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
  grant usage on schema auth, public to anon, authenticated, service_role;
  alter default privileges grant all on functions to anon, authenticated, service_role;
  alter default privileges grant all on tables to anon, authenticated, service_role;`)
for (const file of ['001_access.sql', '002_sync.sql', '006_events.sql']) {
  await db.exec(readFileSync(new URL(file, import.meta.url), 'utf8'))
}

const uuid = () => crypto.randomUUID()
const account = { ana: uuid(), bia: uuid(), caio: uuid(), davi: uuid() }
const admin = async (sql, args = []) => (await db.query(sql, args)).rows
for (const id of Object.values(account)) await admin('insert into auth.users values ($1)', [id])

const as = async (who, sql, args = [], role = who ? 'authenticated' : 'anon') => {
  await db.exec(`select set_config('request.jwt.claim.sub', '${account[who] ?? ''}', false); set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
const rpc = async (who, fn, params = {}, role) => {
  const names = Object.keys(params)
  const args = names.map(n => params[n])
  const rows = await as(who, `select public.ouvira_${fn}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`, args, role)
  assert.equal(rows.length, 1)
  return rows[0].r
}
const refused = (promise, code) => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); return true })
const link = async (who, p_name = 'Principal', p_label = 'Android') => {
  const r = await rpc(who, 'register', { p_name, p_profile: null, p_device: uuid(), p_label })
  return { who, profile: r.profile.id, device: r.device }
}
const base = (at, more = {}) => ({ p_profile: at.profile, p_device: at.device, ...more })

const ana = await link('ana', 'Ana')
const bia = await link('bia', 'Bia')
const caio = await link('caio', 'Caio')
const davi = await link('davi', 'Davi')
const anaEmail = await link('ana', 'privado@exemplo.com', 'Outro')

test('abrir sala, convite de uso limitado e entrada idempotente', async () => {
  const created = await rpc('ana', 'event_create', base(ana, {
    p_name: 'Noite no Terraço',
    p_duration_minutes: 120,
    p_approval: true,
    p_per_person: 2,
    p_invite_minutes: 60,
    p_max_uses: 2,
  }))
  assert.equal(created.event.name, 'Noite no Terraço')
  assert.equal(created.event.role, 'HOST')
  assert.equal(created.event.live, true)
  assert.equal(created.event.approval, true)
  assert.equal(created.event.perPerson, 2)
  assert.match(created.invite.code, /^[0-9a-f]{32}$/)
  // Snapshot nunca devolve o código nem o hash no array de convites.
  assert.equal(created.invites.length, 1)
  assert.equal('code' in created.invites[0], false)
  assert.equal('code_hash' in created.invites[0], false)

  const eventId = created.event.id
  const code = created.invite.code

  // Entrada com espaços e maiúsculas funciona.
  const joinedBia = await rpc('bia', 'event_join', base(bia, { p_code: ` ${code.toUpperCase()} ` }))
  assert.equal(joinedBia.event.id, eventId)
  assert.equal(joinedBia.event.role, 'GUEST')
  assert.equal(joinedBia.members.length, 2)
  assert.deepEqual(joinedBia.invites, []) // convidados não veem lista de convites

  // Reentrada idempotente não consome segundo uso.
  const rejoinedBia = await rpc('bia', 'event_join', base(bia, { p_code: code }))
  assert.equal(rejoinedBia.members.length, 2)

  // Segundo convidado consome o último uso.
  await rpc('caio', 'event_join', base(caio, { p_code: code }))

  // Terceiro convidado é recusado pois max_uses = 2.
  await refused(rpc('davi', 'event_join', base(davi, { p_code: code })), '22023')

  // Host pode gerar novo convite e revogá-lo.
  const inv2 = await rpc('ana', 'event_invite', base(ana, { p_event: eventId, p_expires_minutes: 30, p_max_uses: 1 }))
  assert.match(inv2.invite.code, /^[0-9a-f]{32}$/)
  await refused(rpc('bia', 'event_invite', base(bia, { p_event: eventId })), '42501')
  await rpc('ana', 'event_revoke_invite', base(ana, { p_event: eventId, p_invite: inv2.invite.id }))
  await refused(rpc('davi', 'event_join', base(davi, { p_code: inv2.invite.code })), '22023')

  // Convite expirado no banco é recusado.
  const inv3 = await rpc('ana', 'event_invite', base(ana, { p_event: eventId, p_expires_minutes: 30, p_max_uses: 3 }))
  await admin(`update ouvira.event_invites set expires_at = clock_timestamp() - interval '1 second' where id = $1`, [inv3.invite.id])
  await refused(rpc('davi', 'event_join', base(davi, { p_code: inv3.invite.code })), '22023')

  // Listagem mostra apenas salas onde o perfil participa.
  assert.ok((await rpc('ana', 'event_list', base(ana))).events.some(e => e.id === eventId))
  assert.ok((await rpc('bia', 'event_list', base(bia))).events.some(e => e.id === eventId))
  assert.ok(!(await rpc('davi', 'event_list', base(davi))).events.some(e => e.id === eventId))
})

test('pedidos, aprovação, limite, votos idempotentes, privacidade de voto e avanço', async () => {
  const created = await rpc('ana', 'event_create', base(ana, {
    p_name: 'Churrasco',
    p_approval: true,
    p_per_person: 2,
    p_max_uses: 5,
  }))
  const eventId = created.event.id
  await rpc('bia', 'event_join', base(bia, { p_code: created.invite.code }))
  await rpc('caio', 'event_join', base(caio, { p_code: created.invite.code }))

  const hostItem = uuid()
  const biaItem1 = uuid()
  const biaItem2 = uuid()
  const biaItem3 = uuid()
  const caioItem = uuid()

  // Pedido do anfitrião já entra na fila (QUEUED).
  const s1 = await rpc('ana', 'event_request', base(ana, {
    p_event: eventId, p_item: hostItem, p_title: 'Abertura', p_artist: 'AC/DC', p_album: 'Vol. 1', p_duration_ms: 180000,
  }))
  assert.equal(s1.items.find(i => i.id === hostItem).status, 'QUEUED')

  // Pedido da convidada entra em WAITING quando aprovação está ligada.
  const s2 = await rpc('bia', 'event_request', base(bia, {
    p_event: eventId, p_item: biaItem1, p_title: 'Sol de Verão', p_artist: 'Banda Exemplo', p_album: 'Ao Vivo', p_duration_ms: 210000,
  }))
  assert.equal(s2.items.find(i => i.id === biaItem1).status, 'WAITING')

  // Reenvio idempotente com mesmo ID e mesmo conteúdo não duplica.
  await rpc('bia', 'event_request', base(bia, {
    p_event: eventId, p_item: biaItem1, p_title: 'Sol de Verão', p_artist: 'Banda Exemplo', p_album: 'Ao Vivo', p_duration_ms: 210000,
  }))
  // Reuso do mesmo ID com outro conteúdo é recusado.
  await refused(rpc('bia', 'event_request', base(bia, {
    p_event: eventId, p_item: biaItem1, p_title: 'Outra', p_artist: '', p_album: '', p_duration_ms: 1000,
  })), '22023')

  // Limite por pessoa (per_person = 2) bloqueia o 3º pedido pendente/na fila.
  await rpc('bia', 'event_request', base(bia, { p_event: eventId, p_item: biaItem2, p_title: 'Recusada', p_duration_ms: 120000 }))
  await refused(rpc('bia', 'event_request', base(bia, { p_event: eventId, p_item: biaItem3, p_title: 'Excesso' })), '22023')

  // Convidado não pode aprovar pedidos.
  await refused(rpc('bia', 'event_review', base(bia, { p_event: eventId, p_item: biaItem1, p_accept: true })), '42501')

  // Anfitrião aprova biaItem1 e recusa biaItem2 (liberando cota da Bia).
  await rpc('ana', 'event_review', base(ana, { p_event: eventId, p_item: biaItem1, p_accept: true }))
  const sAfterReject = await rpc('ana', 'event_review', base(ana, { p_event: eventId, p_item: biaItem2, p_accept: false }))
  assert.equal(sAfterReject.items.find(i => i.id === biaItem1).status, 'QUEUED')
  assert.equal(sAfterReject.items.find(i => i.id === biaItem2).status, 'REJECTED')

  // Pedido do Caio também aprovado.
  await rpc('caio', 'event_request', base(caio, { p_event: eventId, p_item: caioItem, p_title: 'Favorita da Galera', p_duration_ms: 200000 }))
  await rpc('ana', 'event_review', base(ana, { p_event: eventId, p_item: caioItem, p_accept: true }))

  // Votos: Caio e Bia votam em caioItem; Ana vota e depois retira; voto com seq antigo não sobrescreve.
  await rpc('bia', 'event_vote', base(bia, { p_event: eventId, p_item: caioItem, p_seq: 1, p_up: true }))
  await rpc('caio', 'event_vote', base(caio, { p_event: eventId, p_item: caioItem, p_seq: 1, p_up: true }))
  await rpc('ana', 'event_vote', base(ana, { p_event: eventId, p_item: hostItem, p_seq: 2, p_up: true }))
  await rpc('ana', 'event_vote', base(ana, { p_event: eventId, p_item: hostItem, p_seq: 3, p_up: false }))
  const staleVote = await rpc('ana', 'event_vote', base(ana, { p_event: eventId, p_item: hostItem, p_seq: 1, p_up: true }))
  assert.equal(staleVote.items.find(i => i.id === hostItem).votes, 0)
  assert.equal(staleVote.items.find(i => i.id === hostItem).myVote, false)
  assert.equal(staleVote.items.find(i => i.id === hostItem).myVoteSeq, 3)

  // Privacidade: Bia vê o total (2) e o próprio voto, nunca quem mais votou.
  const biaView = await rpc('bia', 'event_get', base(bia, { p_event: eventId }))
  const caioRow = biaView.items.find(i => i.id === caioItem)
  assert.equal(caioRow.votes, 2)
  assert.equal(caioRow.myVote, true)
  assert.equal('voters' in caioRow, false)

  // Convidado não pode avançar nem controlar reprodução.
  await refused(rpc('bia', 'event_advance', base(bia, { p_event: eventId, p_seen: null })), '42501')
  await refused(rpc('bia', 'event_playback', base(bia, { p_event: eventId, p_state: 'PLAYING', p_position_ms: 0 })), '42501')

  // Avanço escolhe a mais votada (caioItem com 2 votos).
  const adv1 = await rpc('ana', 'event_advance', base(ana, { p_event: eventId, p_seen: null }))
  assert.equal(adv1.event.currentItemId, caioItem)
  assert.equal(adv1.event.playbackState, 'PLAYING')
  assert.equal(adv1.items.find(i => i.id === caioItem).status, 'PLAYING')

  // Avanço simultâneo com seen antigo (null) não pula segunda faixa.
  const advStale = await rpc('ana', 'event_advance', base(ana, { p_event: eventId, p_seen: null }))
  assert.equal(advStale.event.currentItemId, caioItem)

  // Controle de posição coletiva pelo anfitrião (limitado à duração da faixa).
  const paused = await rpc('ana', 'event_playback', base(ana, { p_event: eventId, p_state: 'PAUSED', p_position_ms: 999999 }))
  assert.equal(paused.event.playbackState, 'PAUSED')
  assert.equal(paused.event.positionMs, 200000)

  // Votar em faixa já tocando é recusado.
  await refused(rpc('bia', 'event_vote', base(bia, { p_event: eventId, p_item: caioItem, p_seq: 9, p_up: false })), '22023')

  // Encerrar festa revoga convites, limpa estado e bloqueia novas ações.
  const ended = await rpc('ana', 'event_end', base(ana, { p_event: eventId }))
  assert.equal(ended.event.ended, true)
  assert.equal(ended.event.live, false)
  assert.equal(ended.event.playbackState, 'STOPPED')
  assert.equal(ended.event.currentItemId, null)
  await refused(rpc('bia', 'event_request', base(bia, { p_event: eventId, p_item: uuid(), p_title: 'Tarde' })), '22023')
  await refused(rpc('davi', 'event_join', base(davi, { p_code: created.invite.code })), '22023')
})

test('privacidade: bloqueia e-mail, caminho, URI, token e não vaza nome com e-mail', async () => {
  const created = await rpc('ana', 'event_create', base(anaEmail, { p_name: 'Sala Segura' }))
  const eventId = created.event.id
  // Perfil com e-mail no nome aparece mascarado como Anfitrião.
  assert.equal(created.members[0].name, 'Anfitrião')
  assert.equal(JSON.stringify(created).includes('privado@exemplo.com'), false)

  const leaks = [
    'fulano@exemplo.com',
    'https://exemplo.com/audio.mp3',
    'content://media/external/audio/1',
    'file:/sdcard/a.mp3',
    '/storage/emulated/0/Music/a.mp3',
    'C:\\Musicas\\a.mp3',
    'Music/Disco/faixa.mp3',
    'Bearer abcdef',
    'sb_secret_12345',
    'linha1\nlinha2',
    'www.exemplo.com',
  ]
  for (const text of leaks) {
    await refused(rpc('ana', 'event_create', base(anaEmail, { p_name: text })), '22023')
    await refused(rpc('ana', 'event_request', base(anaEmail, { p_event: eventId, p_item: uuid(), p_title: text })), '22023')
    await refused(rpc('ana', 'event_request', base(anaEmail, { p_event: eventId, p_item: uuid(), p_title: 'Ok', p_artist: text })), '22023')
    await refused(rpc('ana', 'event_request', base(anaEmail, { p_event: eventId, p_item: uuid(), p_title: 'Ok', p_album: text })), '22023')
  }
})

test('remoção de participante remove votos e impede reentrada; saída voluntária funciona', async () => {
  const created = await rpc('ana', 'event_create', base(ana, { p_name: 'Teste Saída', p_max_uses: 5 }))
  const eventId = created.event.id
  await rpc('bia', 'event_join', base(bia, { p_code: created.invite.code }))
  await rpc('caio', 'event_join', base(caio, { p_code: created.invite.code }))
  const item = uuid()
  await rpc('ana', 'event_request', base(ana, { p_event: eventId, p_item: item, p_title: 'Faixa 1' }))
  await rpc('bia', 'event_vote', base(bia, { p_event: eventId, p_item: item, p_seq: 1, p_up: true }))

  await refused(rpc('bia', 'event_remove_member', base(bia, { p_event: eventId, p_target: caio.profile })), '42501')
  await refused(rpc('ana', 'event_remove_member', base(ana, { p_event: eventId, p_target: ana.profile })), '22023')

  const removed = await rpc('ana', 'event_remove_member', base(ana, { p_event: eventId, p_target: bia.profile }))
  assert.equal(removed.removed, true)

  const snap = await rpc('ana', 'event_get', base(ana, { p_event: eventId }))
  assert.equal(snap.items.find(i => i.id === item).votes, 0)
  await refused(rpc('bia', 'event_get', base(bia, { p_event: eventId })), '42501')
  await refused(rpc('bia', 'event_join', base(bia, { p_code: created.invite.code })), '42501')

  // Caio sai voluntariamente.
  await rpc('caio', 'event_remove_member', base(caio, { p_event: eventId, p_target: caio.profile }))
  await refused(rpc('caio', 'event_get', base(caio, { p_event: eventId })), '42501')
})

test('autenticação, aparelho revogado, perfil alheio e privilégios mínimos', async () => {
  const created = await rpc('ana', 'event_create', base(ana, { p_name: 'Privada' }))
  const eventId = created.event.id
  const revokedDev = await rpc('ana', 'register', { p_name: 'Ana', p_profile: ana.profile, p_device: uuid(), p_label: 'Antigo' })
  await rpc('ana', 'revoke', { p_profile: ana.profile, p_device: revokedDev.device })

  await refused(rpc('ana', 'event_list', { p_profile: ana.profile, p_device: revokedDev.device }), '42501')
  await refused(rpc('bia', 'event_get', base(bia, { p_event: eventId })), '42501')
  await refused(rpc('bia', 'event_list', { p_profile: ana.profile, p_device: ana.device }), '42501')
  await refused(rpc('bia', 'event_end', base(bia, { p_event: eventId })), '42501')
  await refused(rpc('bia', 'event_settings', base(bia, { p_event: eventId, p_open: false })), '42501')

  for (const role of ['anon', 'service_role', 'authenticated']) {
    await refused(rpc('', 'event_list', base(ana), role), '42501')
  }

  // Nenhuma tabela exposta diretamente; RLS ligada em todas.
  const tables = ['events', 'event_members', 'event_invites', 'event_items', 'event_votes']
  for (const role of ['anon', 'authenticated', 'service_role']) {
    for (const t of tables) {
      await refused(as('ana', `select * from ouvira.${t}`, [], role), '42501')
    }
  }
  assert.deepEqual(await admin(`select relname from pg_class where relnamespace = 'ouvira'::regnamespace and relkind = 'r' and not relrowsecurity`), [])

  // Somente authenticated executa ouvira_event_* em public e nenhuma interna está exposta.
  const granted = await admin(`select p.pronamespace::regnamespace::text || '.' || p.proname as f, r.rolname as who
    from pg_proc p, pg_roles r
    where ((p.pronamespace = 'public'::regnamespace and p.proname like 'ouvira\\_event\\_%')
      or (p.pronamespace = 'ouvira'::regnamespace and p.proname like 'event\\_%'))
      and r.rolname in ('anon','authenticated','service_role')
      and has_function_privilege(r.oid, p.oid, 'execute')
    order by 1, 2`)
  assert.ok(granted.length === 14)
  assert.ok(granted.every(row => row.who === 'authenticated' && row.f.startsWith('public.ouvira_event_')))

  const loose = await admin(`select proname from pg_proc where pronamespace = 'public'::regnamespace
    and proname like 'ouvira\\_event\\_%' and (not prosecdef or proconfig is null)`)
  assert.deepEqual(loose, [])
})

test('funciona de forma independente de ouvira.parties e 003-005', async () => {
  assert.equal((await admin('select count(*)::int as c from ouvira.parties'))[0].c, 0)
  const settings = await rpc('ana', 'event_create', base(ana, { p_name: 'Ajustes' }))
  const updated = await rpc('ana', 'event_settings', base(ana, {
    p_event: settings.event.id, p_open: false, p_approval: true, p_per_person: 5,
  }))
  assert.equal(updated.event.open, false)
  assert.equal(updated.event.approval, true)
  assert.equal(updated.event.perPerson, 5)
  await refused(rpc('davi', 'event_join', base(davi, { p_code: settings.invite.code })), '22023')
})
