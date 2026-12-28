// node --test backend/ouvira/collection.test.mjs is supported when PGlite is installed locally.
// Otherwise: node backend/ouvira/collection.test.mjs <path to @electric-sql/pglite/dist/index.js>
import { readFileSync } from 'node:fs'
import { randomUUID } from 'node:crypto'
import { pathToFileURL } from 'node:url'
import assert from 'node:assert/strict'
import test, { after } from 'node:test'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const db = new PGlite()
after(() => db.close())
await db.exec(`create role anon; create role authenticated; create role service_role bypassrls;
  create schema auth; create table auth.users (id uuid primary key);
  create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
  grant usage on schema auth, public to anon, authenticated, service_role;
  alter default privileges grant all on functions to anon, authenticated, service_role;
  alter default privileges grant all on tables to anon, authenticated, service_role;`)
for (const file of ['001_access.sql', '002_sync.sql', '004_collection.sql']) {
  await db.exec(readFileSync(new URL(file, import.meta.url), 'utf8'))
}

const ana = randomUUID(), bia = randomUUID()
await db.query('insert into auth.users values ($1), ($2)', [ana, bia])
async function as(account, sql, args, role = 'authenticated') {
  await db.query("select set_config('request.jwt.claim.sub', $1, false)", [account ?? ''])
  await db.exec(`set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
async function rpc(account, name, params, role) {
  const fields = Object.keys(params)
  const args = fields.map(k => k === 'p_body' && params[k] !== null ? JSON.stringify(params[k]) : params[k])
  const spec = fields.map((k, i) => `${k} => $${i + 1}`).join(', ')
  const [{ result }] = await as(account, `select public.ouvira_${name}(${spec}) as result`, args, role)
  return result
}
async function link(account = ana, profile = null) {
  const device = randomUUID()
  const r = await rpc(account, 'register', { p_name: 'Teste', p_label: 'Android', p_profile: profile, p_device: device })
  return { account, profile: r.profile.id, device }
}
const target = (at, kind) => ({ p_profile: at.profile, p_device: at.device, p_kind: kind })
const pull = (at, kind, role) => rpc(at.account, 'collection_pull', target(at, kind), role)
const push = (at, kind, body, base = 0, op = randomUUID(), role) =>
  rpc(at.account, 'collection_push', { ...target(at, kind), p_op: op, p_base: base, p_body: body }, role)
const refused = (p, code) => assert.rejects(p, { code })
const track = (title = 'Faixa') => ({ title, artist: 'AC/DC', album: 'Disco', durationMs: 180000 })
const items = (...items) => ({ items })
const receipt = (kind, version, status = 'applied') => ({ kind, status, version })

test('cada tipo tem versão e leitura independentes entre aparelhos do mesmo perfil', async () => {
  const phone = await link(), tablet = await link(ana, phone.profile)
  const song = track(), second = track('Outra faixa')
  assert.deepEqual(await pull(tablet, 'history'), { kind: 'history', version: 0, body: null })
  const payloads = {
    library: items(song, second), favorites: items(second),
    playlists: items({ name: 'Ordem', tracks: [second, song, second] }, { name: 'Vazia', tracks: [] }),
    history: items({ track: song, plays: 7, playedAt: 1787000000123 }),
  }
  for (const [kind, body] of Object.entries(payloads)) {
    assert.deepEqual(await push(phone, kind, body), receipt(kind, 1))
    assert.deepEqual(await pull(tablet, kind), { kind, version: 1, body })
  }
  assert.deepEqual(await pull(await link(), 'library'), { kind: 'library', version: 0, body: null })
})

test('reenvio, conflito, versão repetida e resolução explícita', async () => {
  const phone = await link(), tablet = await link(ana, phone.profile)
  const op = randomUUID(), lost = randomUUID(), kind = 'favorites', first = items(track()), second = items(track('Outra'))
  assert.deepEqual(await push(phone, kind, first, 0, op), receipt(kind, 1))
  assert.deepEqual(await push(tablet, kind, first), receipt(kind, 1))
  assert.deepEqual(await push(tablet, kind, second, 0, lost), receipt(kind, 1, 'conflict'))
  assert.deepEqual(await push(phone, kind, second, 1), receipt(kind, 2))
  assert.deepEqual(await push(phone, kind, first, 0, op), receipt(kind, 1))
  assert.deepEqual(await push(tablet, kind, second, 0, lost), receipt(kind, 2, 'conflict'))
  await refused(push(phone, kind, second, 0, op), '22023')
  await refused(push(phone, 'library', first, 0, op), '22023')
  await refused(push(tablet, kind, second, 2, lost), '22023')
  assert.deepEqual(await push(tablet, kind, first, 2), receipt(kind, 3))
  assert.deepEqual(await pull(phone, kind), { kind, version: 3, body: first })
})

test('apagar publicação da conta mantém o controle de versão e o recibo', async () => {
  const phone = await link(), op = randomUUID(), kind = 'history'
  const body = items({ track: track(), plays: 1, playedAt: 1787000000000 })
  await refused(push(phone, kind, null), '22023')
  await push(phone, kind, body)
  assert.deepEqual(await push(phone, kind, null, 1, op), receipt(kind, 2))
  assert.deepEqual(await pull(phone, kind), { kind, version: 2, body: null })
  assert.deepEqual(await push(phone, kind, body), receipt(kind, 2, 'conflict'))
  assert.deepEqual(await push(phone, kind, body, 2), receipt(kind, 3))
  assert.deepEqual(await push(phone, kind, null, 1, op), receipt(kind, 2))
  assert.deepEqual(await pull(phone, kind), { kind, version: 3, body })
})

test('validação estrita de conteúdo e limites', async () => {
  const at = await link(), song = track()
  for (const b of [{}, [], { items: {}, extra: true }, { ...items(), audio: 'extra' }, items(4), items(null),
    items({ ...song, id: randomUUID() }), items({ ...song, title: '' }), items({ ...song, durationMs: '1' }),
    items({ ...song, durationMs: 604800001 }), items({ ...song, title: 'x'.repeat(201) }), items({ title: 'Sem campos' }),
    items(...Array(2501).fill(song)), items(...Array(1000).fill({ ...song, title: '音'.repeat(200), artist: '音'.repeat(200) }))]) {
    await refused(push(at, 'library', b), '22023')
  }
  for (const value of ['https://teste.invalid', 'www.example.invalid', 'example.invalid/a', 'user@host', 'user@host.test',
    'content:media/1', 'file:/test', '/storage/music', 'C:\\Music', 'music/record.flac', 'sb_secret_sintetico',
    'Bearer sintético', 'refresh_token=sintetico', 'eyJeyJ.aGVsbG8.dummy', '10.0.0.1/track', 'relative/music/track', randomUUID(), 'a\nb']) {
    for (const field of ['title', 'artist', 'album']) await refused(push(at, 'favorites', items({ ...song, [field]: value })), '22023')
    await refused(push(at, 'playlists', items({ name: value, tracks: [] })), '22023')
  }
  for (const b of [items({ name: 'Nome' }), items({ name: 'Nome', tracks: [], id: 1 }), items({ name: 'Nome', tracks: [null] }),
    items(...Array(2).fill({ name: 'Igual', tracks: [] })), items({ name: 'Grande', tracks: Array(501).fill(song) }),
    items(...Array.from({ length: 6 }, (_, i) => ({ name: `Lista ${i}`, tracks: Array(500).fill(song) })))]) {
    await refused(push(at, 'playlists', b), '22023')
  }
  for (const b of [items(song), items({ track: song, plays: 1, playedAt: 0 }), items({ track: song, plays: 1, playedAt: 1.5 }),
    items({ track: song, plays: 2147483648, playedAt: 1 }), items({ track: song, plays: -1, playedAt: 1 }),
    items({ track: song, plays: 1, playedAt: 253402300800000 }), items({ track: song, plays: 1, playedAt: 1, day: 'extra' })]) {
    await refused(push(at, 'history', b), '22023')
  }
  await refused(pull(at, null), '22023')
  await refused(push(at, 'unknown', items()), '22023')
  await refused(push(at, 'favorites', items(), -1), '22023')
  await refused(push(at, 'favorites', items(), null), '22023')
  await refused(push(at, 'favorites', items(), 0, null), '22023')
  for (const kind of ['playlists', 'favorites', 'history', 'library']) {
    assert.deepEqual(await pull(at, kind), { kind, version: 0, body: null })
  }
})

test('posse, vínculo ativo, revogação, reenvio e privilégios padrão', async () => {
  const phone = await link(), stranger = await link(bia), another = await link()
  const kind = 'library', body = items(track()), op = randomUUID()
  const sent = await push(phone, kind, body, 0, op)
  for (const at of [{ ...phone, account: bia }, { ...phone, account: null }, { ...phone, device: stranger.device },
    { ...phone, device: another.device }, { ...phone, device: null }, { ...phone, profile: null }]) {
    await refused(pull(at, kind), '42501')
    await refused(push(at, kind, body), '42501')
  }
  for (const role of ['anon', 'service_role']) {
    await refused(pull(phone, kind, role), '42501')
    await refused(push(phone, kind, body, 0, op, role), '42501')
  }
  for (const role of ['anon', 'authenticated', 'service_role']) {
    for (const table of ['collection_snapshots', 'collection_operations']) {
      await refused(as(ana, `select * from ouvira.${table}`, [], role), '42501')
      await refused(as(ana, `delete from ouvira.${table}`, [], role), '42501')
    }
    await refused(as(ana, 'select ouvira.collection_need_device($1, $2)', [phone.profile, phone.device], role), '42501')
  }
  const rls = await db.query(`select relrowsecurity from pg_class where oid in
    ('ouvira.collection_snapshots'::regclass, 'ouvira.collection_operations'::regclass)`)
  assert.deepEqual(rls.rows.map(r => r.relrowsecurity), [true, true])
  await rpc(ana, 'revoke', { p_profile: phone.profile, p_device: phone.device })
  await refused(pull(phone, kind), '42501')
  await refused(push(phone, kind, body, 0, op), '42501')
  const replacement = await link(ana, phone.profile)
  assert.deepEqual(await push(replacement, kind, body, 0, op), sent)
  await as(ana, 'delete from ouvira.profiles where id = $1', [phone.profile])
  for (const table of ['collection_snapshots', 'collection_operations']) {
    assert.deepEqual((await db.query(`select 1 from ouvira.${table} where profile = $1`, [phone.profile])).rows, [])
  }
})
