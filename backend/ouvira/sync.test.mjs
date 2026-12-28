// Testa 002_sync.sql sobre 001_access.sql em um PostgreSQL embutido (PGlite), sem rede.
// Uso: node sync.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
// O PGlite tem uma única conexão: as travas entre transações simultâneas não são exercitadas aqui.
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import assert from 'node:assert/strict'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const db = new PGlite()
// Substitutos mínimos do Supabase, com os grants amplos que ele aplica por padrão.
await db.exec(`create role anon; create role authenticated; create role service_role bypassrls;
  create schema auth; create table auth.users (id uuid primary key);
  create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
  grant usage on schema auth, public to anon, authenticated, service_role;
  alter default privileges grant all on functions to anon, authenticated, service_role;
  alter default privileges grant all on tables to anon, authenticated, service_role;`)
for (const file of ['001_access.sql', '002_sync.sql']) await db.exec(readFileSync(new URL(file, import.meta.url), 'utf8'))

const uuid = () => crypto.randomUUID()
const account = { ana: uuid(), bia: uuid() }
const admin = async (sql, args = []) => (await db.query(sql, args)).rows
for (const id of Object.values(account)) await admin('insert into auth.users values ($1)', [id])
const as = async (who, sql, args = [], role = who ? 'authenticated' : 'anon') => {
  await db.exec(`select set_config('request.jwt.claim.sub', '${account[who] ?? ''}', false); set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
/** Chama por nomes de parâmetro, como o PostgREST. */
const rpc = async (who, fn, params = {}, role) => {
  const names = Object.keys(params)
  const args = names.map(n => n === 'p_body' && params[n] !== null ? JSON.stringify(params[n]) : params[n])
  const rows = await as(who, `select public.ouvira_${fn}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`, args, role)
  assert.equal(rows.length, 1)
  return rows[0].r
}
const refused = (promise, code) => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); return true })
const item = (more = {}) => ({ id: uuid(), title: 'Exemplo', artist: 'Artista', album: 'Disco', durationMs: 180000, ...more })
const queue = (more = {}) => ({ kind: 'queue', name: 'Viagem', items: [item()], current: 0, positionMs: 0, shuffle: false, repeat: 0, ...more })
const link = async (who, p_profile = null, p_label = 'Android', p_name = 'Principal') => {
  const r = await rpc(who, 'register', { p_name, p_profile, p_device: uuid(), p_label })
  return { who, profile: r.profile.id, device: r.device }
}
const push = (at, p_id, p_base, p_body, more = {}) =>
  rpc(at.who, 'push', { p_profile: at.profile, p_device: at.device, p_op: uuid(), p_id, p_base, p_body, p_deleted: false, ...more })
const pull = (at, p_after = 0) => rpc(at.who, 'pull', { p_profile: at.profile, p_device: at.device, p_after })

const phone = await link('ana'), car = await link('ana', phone.profile, 'Carro'), other = await link('bia')

test('perfis e registro: formato, reenvio e perfil escolhido', async () => {
  assert.deepEqual(await rpc('ana', 'profiles'), { profiles: [{ id: phone.profile, name: 'Principal' }] })
  assert.equal(car.profile, phone.profile)
  const again = { p_name: 'Principal', p_profile: null, p_device: phone.device, p_label: 'Android' }
  const expected = { profile: { id: phone.profile, name: 'Principal' }, device: phone.device }
  assert.deepEqual(await rpc('ana', 'register', again), expected)
  assert.deepEqual(await rpc('ana', 'register', { ...again, p_profile: phone.profile }), expected)
  assert.equal((await rpc('ana', 'profiles')).profiles.length, 1)
  assert.deepEqual(await rpc('ana', 'devices', { p_profile: phone.profile }), { devices: [
    { id: phone.device, label: 'Android', revoked: false }, { id: car.device, label: 'Carro', revoked: false }] })
  for (const bad of [{ p_device: null }, { p_label: ' ' }, { p_label: 'x'.repeat(65) }, { p_name: ' ' }, { p_name: null }, { p_name: 'x'.repeat(65) }])
    await refused(rpc('ana', 'register', { ...again, p_device: uuid(), ...bad }), '22023')
  assert.equal((await rpc('ana', 'profiles')).profiles.length, 1)
})

test('fila vai de um aparelho ao outro, com ordem e repetições', async () => {
  const id = uuid(), start = (await pull(car)).cursor
  const song = item(), body = queue({ items: [song, { ...song, id: uuid() }, item({ title: 'Outra', artist: '', album: '' })], current: 2, positionMs: 604800000, repeat: 2, shuffle: true })
  const sent = await push(phone, id, 0, body)
  assert.deepEqual(sent, { status: 'applied', document: { id, version: 1, seq: start + 1, deleted: false, body } })
  assert.deepEqual(await pull(car, start), { cursor: start + 1, more: false, documents: [sent.document] })
  assert.deepEqual(await pull(car, start + 1), { cursor: start + 1, more: false, documents: [] })
})

test('conflito devolve o atual e não altera nada', async () => {
  const id = uuid(), first = queue(), second = queue({ name: 'Casa' })
  await push(phone, id, 0, first)
  const won = await push(car, id, 1, second), { cursor } = await pull(phone)
  assert.deepEqual(await push(phone, id, 1, queue()), { status: 'conflict', document: won.document })
  assert.deepEqual(await push(phone, id, 0, queue()), { status: 'conflict', document: won.document })
  assert.deepEqual(await push(phone, id, 9, queue()), { status: 'conflict', document: won.document })
  assert.deepEqual(await push(phone, uuid(), 3, queue()), { status: 'conflict', document: null })
  assert.equal((await pull(phone)).cursor, cursor)
})

test('reenvio repete o resultado e reuso com outro conteúdo é recusado', async () => {
  const id = uuid(), p_op = uuid(), body = queue()
  const sent = await push(phone, id, 0, body, { p_op })
  assert.deepEqual(await push(phone, id, 0, body, { p_op }), sent)
  await push(car, id, 1, queue({ name: 'Nova' }))
  assert.deepEqual(await push(phone, id, 0, body, { p_op }), sent)
  await refused(push(phone, id, 0, queue({ name: 'Trocada' }), { p_op }), '22023')
  await refused(push(phone, uuid(), 0, body, { p_op }), '22023')
  await refused(push(phone, id, 1, body, { p_op }), '22023')
  await refused(push(phone, id, 1, null, { p_op, p_deleted: true }), '22023')
  // Um conflito reenviado continua conflito, com o documento atual, e a operação segue presa ao conteúdo.
  const lost = uuid(); await push(phone, id, 1, body, { p_op: lost })
  const now = await push(car, id, 2, queue({ name: 'Mais nova' }))
  assert.deepEqual(await push(phone, id, 1, body, { p_op: lost }), { status: 'conflict', document: now.document })
  await refused(push(phone, id, 3, body, { p_op: lost }), '22023')
  // Outra conta pode usar a mesma operação e o mesmo documento sem ver nem afetar os daqui.
  assert.equal((await push(other, id, 0, body, { p_op })).document.version, 1)
  assert.equal((await pull(phone)).documents.find(d => d.id === id).body.name, 'Mais nova')
})

test('exclusão deixa tombstone e exige a versão atual', async () => {
  const id = uuid(), gone = { p_deleted: true }
  await push(phone, id, 0, queue())
  await refused(push(phone, id, 1, queue(), gone), '22023')
  await refused(push(phone, uuid(), 0, null, gone), '22023')
  const removed = await push(phone, id, 1, null, gone)
  assert.deepEqual({ ...removed.document, seq: 0 }, { id, version: 2, seq: 0, deleted: true, body: null })
  assert.deepEqual((await pull(car, removed.document.seq - 1)).documents, [removed.document])
  assert.deepEqual(await push(car, id, 0, queue()), { status: 'conflict', document: removed.document })
  assert.deepEqual(await push(car, id, 1, queue()), { status: 'conflict', document: removed.document })
  assert.equal((await push(car, id, 2, queue())).document.version, 3)
})

test('paginação entrega tudo, inclusive o que muda entre as páginas', async () => {
  const at = await link('ana', null, 'Tablet', 'Paginação'), ids = []
  for (let i = 0; i < 120; i++) { ids.push(uuid()); await push(at, ids[i], 0, queue({ name: `Fila ${i}` })) }
  const seen = new Map(); let after = 0, pages = 0, more = true
  while (more) {
    const page = await pull(at, after)
    assert.ok(page.documents.length <= 50); assert.ok(page.documents.every((d, i, all) => d.seq > (all[i - 1]?.seq ?? after)))
    assert.equal(page.cursor, page.documents.at(-1).seq)
    for (const d of page.documents) seen.set(d.id, d)
    if (!pages++) { await push(at, ids[0], 1, queue({ name: 'Mudou' })); await push(at, ids[119], 1, null, { p_deleted: true }) }
    after = page.cursor; more = page.more
  }
  assert.equal(pages, 3); assert.equal(seen.size, 120); assert.equal(after, 122)
  assert.equal(seen.get(ids[0]).body.name, 'Mudou'); assert.equal(seen.get(ids[119]).deleted, true)
  for (const bad of [-1, null, 123]) await refused(pull(at, bad), '22023')
})

test('página também respeita o tamanho, sem travar em fila grande', async () => {
  const at = await link('ana', null, 'Tablet', 'Tamanho'), wide = '音'.repeat(200)
  for (let i = 0; i < 3; i++)
    await push(at, uuid(), 0, queue({ items: Array.from({ length: 500 }, () => item({ title: wide, artist: wide, album: wide })), current: 499 }))
  const got = []; let after = 0, more = true
  while (more) { const p = await pull(at, after); got.push(p.documents.length); after = p.cursor; more = p.more }
  assert.deepEqual(got, [2, 1])
})

test('conteúdo inválido é recusado sem deixar rastro', async () => {
  const { cursor } = await pull(phone), same = uuid(), without = (o, k) => { const c = { ...o }; delete c[k]; return c }
  const bad = [null, [], 'queue', 1, {}, queue({ kind: 'song' }), queue({ extra: 1 }), queue({ name: '' }), queue({ name: '  ' }), queue({ name: 'x'.repeat(81) }), queue({ name: 3 }),
    queue({ items: [] }), queue({ items: {} }), queue({ items: Array.from({ length: 501 }, () => item()) }), queue({ items: [item({ id: same }), item({ id: same.toUpperCase() })] }),
    queue({ items: [null] }), queue({ items: [[]] }), queue({ current: 1 }), queue({ current: -1 }), queue({ current: '0' }), queue({ current: 0.5 }), queue({ current: null }),
    queue({ positionMs: 604800001 }), queue({ positionMs: -1 }), queue({ positionMs: 1.5 }), queue({ positionMs: 1e30 }),
    queue({ shuffle: 0 }), queue({ shuffle: 'false' }), queue({ repeat: 3 }), queue({ repeat: true }),
    ...Object.keys(queue()).map(k => without(queue(), k)),
    ...[...Object.keys(item()).map(k => without(item(), k)), item({ uri: 'x' }), item({ songId: 1 }), item({ id: 'x' }), item({ id: 5 }), item({ title: '' }), item({ title: ' ' }),
      item({ title: 'x'.repeat(201) }), item({ artist: null }), item({ album: 'x'.repeat(201) }), item({ durationMs: -1 }), item({ durationMs: 604800001 }), item({ durationMs: '1' })].map(i => queue({ items: [item(), i] }))]
  for (const body of bad) await refused(push(phone, uuid(), 0, body), '22023').catch(e => { e.message = `${JSON.stringify(body)?.slice(0, 200)}: ${e.message}`; throw e })
  for (const more of [{ p_op: null }, { p_id: null }, { p_base: null }, { p_base: -1 }, { p_deleted: null }]) await refused(push(phone, uuid(), 0, queue(), more), '22023')
  assert.equal((await pull(phone)).cursor, cursor)
})

test('e-mail, URI e caminho são recusados em todo texto; nomes comuns passam', async () => {
  const leaks = ['fulano@exemplo.com', 'de josé@exemplo.com.br', 'https://exemplo.com/a', 'CONTENT://media/1', 'content:media', 'file:/a', 'mailto:x', 'spotify:track:1',
    'www.exemplo.com', 'drive.google.com/file/d/1', 'youtu.be/abc', 'C:\\Musicas\\a', 'c:/Musicas', '\\\\servidor\\x', '/storage/emulated/0/Music/a', '/sdcard/a', 'em /home/ana/a', '~/Music', 'Music/Disco/a.mp3']
  for (const text of leaks) for (const body of [queue({ name: text }), ...['title', 'artist', 'album'].map(k => queue({ items: [item({ [k]: text })] }))])
    await refused(push(phone, uuid(), 0, body), '22023').catch(e => { e.message = `${text}: ${e.message}`; throw e })
  for (const text of ['AC/DC', '50/50', 'Re: Stacks', 'Vol. 1: O Início', 'M@rina', 'Me @ Home', 'Dr.Dre/Snoop', 'J.Cole/Drake', 'S/N', 'Intro.mp3', '¿Qué? 音楽 🎵', 'Data: 10/10', 'What / If', '/', 'A:B', 'R.E.M.'])
    assert.equal((await push(phone, uuid(), 0, queue({ name: text, items: [item({ title: text, artist: text, album: text })] }))).status, 'applied', text)
})

test('outra conta não lê, escreve, lista, revoga nem toma aparelho', async () => {
  const id = uuid(); await push(phone, id, 0, queue()); const { cursor } = await pull(phone)
  for (const at of [{ ...phone, who: 'bia' }, { ...other, profile: phone.profile }, { ...other, device: phone.device }, { ...phone, profile: other.profile }, { ...phone, device: uuid() }, { ...phone, profile: null }, { ...phone, device: null }]) {
    await refused(pull(at), '42501'); await refused(push(at, id, 1, queue()), '42501'); await refused(push(at, id, 1, null, { p_deleted: true }), '42501')
  }
  await refused(rpc('bia', 'devices', { p_profile: phone.profile }), '42501')
  await refused(rpc('bia', 'revoke', { p_profile: phone.profile, p_device: phone.device }), '42501')
  await refused(rpc('bia', 'revoke', { p_profile: other.profile, p_device: phone.device }), '42501')
  const take = { p_name: 'X', p_profile: null, p_device: phone.device, p_label: 'X' }
  await refused(rpc('bia', 'register', take), '42501')
  await refused(rpc('bia', 'register', { ...take, p_profile: other.profile }), '42501')
  await refused(rpc('bia', 'register', { ...take, p_profile: phone.profile, p_device: uuid() }), '42501')
  assert.deepEqual((await rpc('bia', 'profiles')).profiles.map(p => p.id), [other.profile])
  assert.equal((await pull(phone)).cursor, cursor)
  assert.ok((await rpc('ana', 'devices', { p_profile: phone.profile })).devices.every(d => !d.revoked))
})

test('aparelho pertence a um único perfil, mesmo na mesma conta', async () => {
  const second = await link('ana', null, 'Android', 'Outro perfil')
  await refused(pull({ ...phone, profile: second.profile }), '42501')
  await refused(rpc('ana', 'register', { p_name: 'X', p_profile: second.profile, p_device: phone.device, p_label: 'X' }), '42501')
  assert.deepEqual((await pull(second)).documents, [])
})

test('colega de grupo vê o perfil, mas não a sincronização', async () => {
  const [{ g }] = await as('ana', `select ouvira.create_group($1, 'Coral') as g`, [phone.profile])
  const [{ code }] = await as('ana', `select ouvira.create_invite($1, $2, 'ADMIN', now() + interval '1 hour') as code`, [phone.profile, g])
  await as('bia', 'select ouvira.accept_invite($1, $2)', [other.profile, code])
  assert.equal((await as('bia', 'select id from ouvira.profiles where id = $1', [phone.profile])).length, 1)
  assert.equal((await rpc('bia', 'profiles')).profiles.length, 1)
  await refused(rpc('bia', 'devices', { p_profile: phone.profile }), '42501')
  await refused(pull({ ...other, profile: phone.profile }), '42501')
})

test('revogação corta leitura, escrita e reenvio, e não tem volta', async () => {
  const lost = await link('ana', phone.profile, 'Perdido'), id = uuid(), p_op = uuid(), body = queue()
  const sent = await push(lost, id, 0, body, { p_op }), target = { p_profile: phone.profile, p_device: lost.device }
  assert.deepEqual(await rpc('ana', 'revoke', target), { revoked: true }); assert.deepEqual(await rpc('ana', 'revoke', target), { revoked: true })
  await refused(pull(lost), '42501'); await refused(push(lost, id, 1, queue()), '42501'); await refused(push(lost, id, 0, body, { p_op }), '42501')
  for (const p_profile of [null, phone.profile])
    await refused(rpc('ana', 'register', { p_name: 'Principal', p_profile, p_device: lost.device, p_label: 'Perdido' }), '42501')
  assert.equal((await rpc('ana', 'devices', { p_profile: phone.profile })).devices.find(d => d.id === lost.device).revoked, true)
  await refused(rpc('ana', 'revoke', { p_profile: phone.profile, p_device: uuid() }), '42501')
  // Após novo vínculo, a operação pendente ainda é reconhecida em vez de duplicada.
  assert.deepEqual(await push(await link('ana', phone.profile, 'Novo'), id, 0, body, { p_op }), sent)
})

test('anônimo, service_role e sessão sem usuário não passam', async () => {
  const calls = { profiles: {}, register: { p_name: 'X', p_profile: null, p_device: uuid(), p_label: 'X' }, devices: { p_profile: phone.profile },
    revoke: { p_profile: phone.profile, p_device: phone.device }, pull: { p_profile: phone.profile, p_device: phone.device, p_after: 0 },
    push: { p_profile: phone.profile, p_device: phone.device, p_op: uuid(), p_id: uuid(), p_base: 0, p_body: queue(), p_deleted: false } }
  for (const [fn, params] of Object.entries(calls)) for (const role of ['anon', 'service_role', 'authenticated']) await refused(rpc('', fn, params, role), '42501')
})

test('privilégios mínimos: sem tabelas nem funções internas', async () => {
  const tables = ['sync_heads', 'sync_devices', 'sync_documents', 'sync_operations']
  for (const role of ['anon', 'authenticated', 'service_role']) for (const t of tables)
    for (const sql of [`select * from ouvira.${t}`, `delete from ouvira.${t}`]) await refused(as('ana', sql, [], role), '42501')
  await refused(as('ana', `insert into ouvira.sync_devices (id, profile, label) values ($1, $2, 'x')`, [uuid(), phone.profile]), '42501')
  await refused(as('ana', 'select ouvira.need_profile($1)', [phone.profile]), '42501')
  assert.deepEqual(await admin(`select relname from pg_class where relnamespace = 'ouvira'::regnamespace and relkind = 'r' and not relrowsecurity`), [])
  const granted = await admin(`select p.pronamespace::regnamespace::text || '.' || p.proname as f, r.rolname as who from pg_proc p, pg_roles r
    where (p.proname like 'ouvira\\_%' or p.proname like 'sync\\_%' or p.proname in ('check_queue','need_profile'))
      and p.pronamespace in ('ouvira'::regnamespace, 'public'::regnamespace) and r.rolname in ('anon','authenticated','service_role') and has_function_privilege(r.oid, p.oid, 'execute') order by 1`)
  assert.deepEqual(granted, ['devices', 'profiles', 'pull', 'push', 'register', 'revoke'].map(f => ({ f: `public.ouvira_${f}`, who: 'authenticated' })))
  const loose = await admin(`select proname from pg_proc where pronamespace = 'public'::regnamespace and proname like 'ouvira\\_%' and (not prosecdef or proconfig is null)`)
  assert.deepEqual(loose, [])
})

test('excluir o perfil apaga os dados sincronizados', async () => {
  const at = await link('ana', null, 'Android', 'Temporário'); await push(at, uuid(), 0, queue())
  await as('ana', 'delete from ouvira.profiles where id = $1', [at.profile])
  for (const t of ['sync_heads', 'sync_devices', 'sync_documents', 'sync_operations'])
    assert.equal((await admin(`select 1 from ouvira.${t} where profile = $1`, [at.profile])).length, 0, t)
})
