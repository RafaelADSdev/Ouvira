// Testa 008_shares.sql sobre 001..007 em um PostgreSQL embutido (PGlite), sem rede. Dados sintéticos.
// Uso: node shares.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
// O PGlite tem uma única conexão: a espera nas travas entre transações simultâneas não é exercitada aqui.
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import assert from 'node:assert/strict'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const load = file => readFileSync(new URL(file, import.meta.url), 'utf8')
const db = new PGlite()
// Substitutos mínimos do Supabase: quem migra não é superusuário e os grants padrão em `public` são amplos.
await db.exec(`create role anon; create role authenticated; create role service_role bypassrls; create role migrator bypassrls;
  create schema auth; create table auth.users (id uuid primary key);
  create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
  grant usage on schema auth to anon, authenticated, service_role, migrator; grant all on auth.users to migrator;
  grant create on database postgres to migrator; grant usage, create on schema public to migrator;
  grant usage on schema public to anon, authenticated, service_role;
  set role migrator;
  alter default privileges in schema public grant all on functions to anon, authenticated, service_role;
  alter default privileges in schema public grant all on tables to anon, authenticated, service_role;`)
const privileges = `select oid::regprocedure::text as o, proacl::text as acl from pg_proc where (pronamespace = 'ouvira'::regnamespace or proname like 'ouvira\\_%')
  and proname !~ '^(ouvira_)?share_(list|publish|get|remove|check|views|removes)$' order by 1`
for (const file of ['001_access.sql', '002_sync.sql', '003_organizations.sql', '004_collection.sql', '005_connect.sql', '006_events.sql', '007_pilot.sql']) await db.exec(load(file))
const before = (await db.query(privileges)).rows
await db.exec(load('008_shares.sql'))
await db.exec('reset role')

const uuid = () => crypto.randomUUID()
const account = {}
const admin = async (sql, args = []) => (await db.query(sql, args)).rows
const count = async (sql, args) => (await admin(`select count(*)::int as n from ${sql}`, args))[0].n
const as = async (who, sql, args = [], role = who ? 'authenticated' : 'anon') => {
  await admin(`select set_config('request.jwt.claim.sub', $1, false)`, [account[who] ?? ''])
  await db.exec(`set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
/** Chama por nomes de parâmetro, como o PostgREST. */
const rpc = async (who, fn, params = {}, role) => {
  const names = Object.keys(params), args = names.map(n => n === 'p_body' && params[n] !== null ? JSON.stringify(params[n]) : params[n])
  return (await as(who, `select public.ouvira_${fn}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`, args, role))[0].r
}
const refused = (promise, code = '42501', message = /./) => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); assert.match(e.message, message); return true })
const person = async (who, p_profile = null) => {
  if (!account[who]) { account[who] = uuid(); await admin('insert into auth.users values ($1)', [account[who]]) }
  const r = await rpc(who, 'register', { p_name: who, p_profile, p_device: uuid(), p_label: 'Aparelho' })
  return { who, profile: r.profile.id, device: r.device }
}
const call = (at, fn, more = {}, role) => rpc(at.who, fn, { p_profile: at.profile, p_device: at.device, ...more }, role)
const make = async (at, p_name, p_parent = null) => (await call(at, 'org_create', { p_name, p_parent })).id
const join = async (by, at, p_group, p_role) => call(at, 'org_accept', { p_code: (await call(by, 'org_invite', { p_group, p_role })).code })
const track = (more = {}) => ({ title: 'Faixa', artist: 'Artista', album: 'Álbum', durationMs: 150000, ...more })
const body = (...items) => ({ items: items.length ? items : [track()] })
const publish = async (at, p_group, more = {}) => (await call(at, 'share_publish', { p_group, p_id: uuid(), p_name: 'Seleção', p_body: body(), ...more })).id
const list = async (at, p_group) => (await call(at, 'share_list', { p_group })).items
const get = (at, p_group, p_id) => call(at, 'share_get', { p_group, p_id })
const remove = (at, p_group, p_id) => call(at, 'share_remove', { p_group, p_id })
/** Regras ainda não têm tela: entram pelo dono do banco em nome da conta. */
const internal = async (at, sql, args) => { await admin(`select set_config('request.jwt.claim.sub', $1, false)`, [account[at.who]]); return admin(sql, args) }
/** Preenche a cota direto na tabela. */
const fill = (group, at, n, age = '0 hours', gone = false) => admin(`insert into ouvira.selections (group_id, id, author, name, body, tracks, created)
  select $1, gen_random_uuid(), $2, case when not $5 then 'Lote' end, case when not $5 then '{"items":[]}'::jsonb end, case when not $5 then 0 end,
    clock_timestamp() - $4::interval from generate_series(1, $3::int)`, [group, at.profile, n, age, gone])

const [ana, bia, caio, fora] = [await person('ana'), await person('bia'), await person('caio'), await person('fora')]

test('privilégios: só authenticated, só as quatro RPC, e nada da 007 muda', async () => {
  assert.deepEqual(await admin(privileges), before)
  const open = await admin(`select r.rolname || ' ' || p.proname as f from pg_proc p, pg_roles r where p.proname ~ '^(ouvira_)?share_(list|publish|get|remove|check|views|removes)$'
    and r.rolname in ('anon','authenticated','service_role') and has_function_privilege(r.oid, p.oid, 'execute') order by 1`)
  assert.deepEqual(open.map(o => o.f), ['get', 'list', 'publish', 'remove'].map(f => `authenticated ouvira_share_${f}`))
  const rpcs = await admin(`select prosecdef, proconfig::text as config from pg_proc where proname like 'ouvira\\_share\\_%'`)
  assert.ok(rpcs.length === 4 && rpcs.every(f => f.prosecdef && f.config.includes('search_path=')))
  assert.equal((await admin(`select relrowsecurity as r from pg_class where oid = 'ouvira.selections'::regclass`))[0].r, true)
  for (const role of ['anon', 'authenticated', 'service_role']) {
    await refused(as('ana', 'select * from ouvira.selections', [], role))
    assert.equal((await admin(`select has_table_privilege($1, 'ouvira.selections', 'select,insert,update,delete,truncate,references,trigger') as r`, [role]))[0].r, false)
  }
})

test('duas contas: publicar, listar e abrir preservam ordem e repetições', async () => {
  const group = await make(ana, 'Coral'); await join(ana, bia, group, 'MEMBER')
  assert.deepEqual(await list(bia, group), [])
  const items = body(track({ title: 'B' }), track({ title: 'A', artist: '', album: '' }), track({ title: 'B' }))
  const p_id = uuid()
  assert.deepEqual(await call(ana, 'share_publish', { p_group: group, p_id, p_name: '  Ensaio ', p_body: items }), { id: p_id })
  assert.deepEqual(await list(ana, group), [{ id: p_id, name: 'Ensaio', count: 3, mine: true, canRemove: true }])
  assert.deepEqual(await list(bia, group), [{ id: p_id, name: 'Ensaio', count: 3, mine: false, canRemove: false }])
  assert.deepEqual(await get(bia, group, p_id), { id: p_id, name: 'Ensaio', body: items, mine: false, canRemove: false })
  // Outro perfil da mesma conta não herda o vínculo.
  const other = await person('ana')
  await refused(list(other, group)); await refused(get(other, group, p_id))
})

test('regra padrão por função: todos leem, colaborador em diante publica, administrador em diante modera', async () => {
  const group = await make(ana, 'Funções'), p_id = await publish(ana, group)
  await join(ana, bia, group, 'GUEST')
  for (const [p_role, publishes, moderates] of [['GUEST', false, false], ['MEMBER', false, false], ['COLLABORATOR', true, false], ['MODERATOR', true, false], ['ADMIN', true, true]]) {
    await call(ana, 'org_role', { p_group: group, p_member: bia.profile, p_role })
    const seen = await get(bia, group, p_id)
    assert.equal(seen.canRemove, moderates, p_role)
    if (publishes) await publish(bia, group); else await refused(publish(bia, group))
    if (!moderates) await refused(remove(bia, group, p_id))
  }
  // Rebaixado, ainda remove o que publicou, mas não publica mais.
  await call(ana, 'org_role', { p_group: group, p_member: bia.profile, p_role: 'MEMBER' })
  const own = (await list(bia, group)).filter(i => i.mine)
  assert.ok(own.length === 3 && own.every(i => i.canRemove))
  assert.deepEqual(await remove(bia, group, own[0].id), { removed: true })
  // Uma regra ALLOW libera a publicação sem mudar a função.
  await internal(ana, `select ouvira.add_rule($1, $2, 'ADD_TRACK', 'ALLOW', $3)`, [ana.profile, group, bia.profile])
  await publish(bia, group)
  assert.equal((await admin(`select ouvira.role_allows('MEMBER', 'ADD_TRACK') as r`))[0].r, false)
})

test('regras e bloqueios restritivos da 001 continuam valendo', async () => {
  const root = await make(ana, 'Restrita'), group = await make(ana, 'Turma', root)
  await join(ana, bia, group, 'COLLABORATOR')
  const p_id = await publish(ana, group)
  // Regra herdada do nível superior.
  const [{ r: rule }] = await internal(ana, `select ouvira.add_rule($1, $2, 'ADD_TRACK', 'DENY', $3) as r`, [ana.profile, root, bia.profile])
  await refused(publish(bia, group)); await get(bia, group, p_id)
  await internal(ana, `select ouvira.revoke($1, 'rule', $2)`, [ana.profile, rule])
  const own = await publish(bia, group)
  await internal(ana, `select ouvira.add_rule($1, $2, 'VIEW', 'DENY', $3)`, [ana.profile, group, bia.profile])
  await refused(get(bia, group, p_id)); await refused(get(bia, group, own))
  // Sem leitura, só aparece o que a própria pessoa ainda pode retirar.
  assert.deepEqual((await list(bia, group)).map(i => i.id), [own])
  await internal(ana, `select ouvira.block_source($1, $2, 'ouvira.selection')`, [ana.profile, group])
  await refused(publish(ana, group)); await refused(get(ana, group, p_id))
  assert.equal((await list(ana, group)).length, 2)
})

test('grupo, subgrupo e grupo irmão não se misturam', async () => {
  const root = await make(ana, 'Escola')
  const one = await make(ana, 'Um', root), two = await make(ana, 'Dois', root)
  await join(ana, bia, one, 'ADMIN'); await join(ana, caio, root, 'ADMIN')
  const top = await publish(ana, root), low = await publish(ana, one), side = await publish(ana, two)
  assert.deepEqual((await list(bia, one)).map(i => i.id), [low])
  for (const group of [root, two]) {
    await refused(list(bia, group)); await refused(publish(bia, group))
    for (const id of [top, side, low]) { await refused(get(bia, group, id)); await refused(remove(bia, group, id)) }
  }
  // O id de outro grupo não abre nem é removido pelo grupo em que há acesso.
  await refused(get(bia, one, side)); await refused(remove(bia, one, side))
  // Administrar o nível superior não dá acesso ao subgrupo; só o proprietário responde por ele.
  await refused(list(caio, one)); await refused(get(caio, one, low)); await refused(remove(caio, one, low))
  // Proprietário superior que não participa do subgrupo: vê a lista e remove, mas não abre nem publica.
  await admin('delete from ouvira.members where group_id = $1 and profile = $2', [one, ana.profile])
  const [seen] = await list(ana, one)
  assert.deepEqual([seen.id, seen.canRemove], [low, true])
  await refused(get(ana, one, low)); await refused(publish(ana, one))
  assert.deepEqual(await remove(ana, one, low), { removed: true })
  assert.equal((await list(ana, two)).length, 1)
})

test('conta de fora, aparelho alheio, revogado e anônimo são recusados com a mesma resposta', async () => {
  const group = await make(ana, 'Fechada'), p_id = await publish(ana, group)
  const attempts = (at, g = group) => [() => list(at, g), () => get(at, g, p_id), () => publish(at, g), () => remove(at, g, p_id)]
  const second = await person('ana', ana.profile)
  await rpc('ana', 'revoke', { p_profile: ana.profile, p_device: second.device })
  for (const at of [fora, { ...ana, who: 'fora' }, { ...ana, device: fora.device }, { ...fora, profile: ana.profile }, second, { ...ana, device: null }, { ...ana, profile: null }])
    for (const attempt of attempts(at)) await refused(attempt())
  for (const g of [uuid(), null]) for (const attempt of attempts(ana, g)) await refused(attempt())
  const texts = []
  for (const [at, g, id] of [[fora, group, p_id], [fora, group, uuid()], [fora, uuid(), p_id], [ana, group, uuid()]])
    await get(at, g, id).catch(e => texts.push(`${e.code} ${e.message}`))
  assert.deepEqual([...new Set(texts)], ['42501 Sem permissão']); assert.equal(texts.length, 4)
  // A recusa vem antes da validação: quem não participa não descobre se um id já existe.
  await refused(publish(fora, group, { p_id, p_body: null }))
  for (const role of ['anon', 'service_role', 'authenticated']) await refused(call({ ...ana, who: '' }, 'share_list', { p_group: group }, role))
})

test('revogação: sair, ser removido ou vencer corta na hora; a publicação fica e o responsável remove', async () => {
  const group = await make(ana, 'Rotativa'); await join(ana, bia, group, 'COLLABORATOR')
  const p_id = await publish(bia, group)
  const cut = async () => { await refused(list(bia, group)); await refused(get(bia, group, p_id)); await refused(publish(bia, group, { p_id })); await refused(remove(bia, group, p_id)) }
  await admin(`update ouvira.members set until = clock_timestamp() where group_id = $1 and profile = $2`, [group, bia.profile]); await cut()
  await admin(`update ouvira.members set until = null where group_id = $1 and profile = $2`, [group, bia.profile]); await get(bia, group, p_id)
  await call(ana, 'org_remove', { p_group: group, p_member: bia.profile }); await cut()
  assert.deepEqual((await list(ana, group)).map(i => [i.id, i.mine, i.canRemove]), [[p_id, false, true]])
  await remove(ana, group, p_id)
  assert.deepEqual(await list(ana, group), [])
})

test('publicação idempotente, sem sobrescrever e sem ressuscitar', async () => {
  const group = await make(ana, 'Repetida'), other = await make(ana, 'Outra'); await join(ana, bia, group, 'COLLABORATOR')
  const p_id = await publish(ana, group), row = () => admin('select * from ouvira.selections where group_id = $1 and id = $2', [group, p_id]), first = await row()
  assert.equal(await publish(ana, group, { p_id }), p_id)
  assert.equal(await publish(ana, group, { p_id, p_name: ' Seleção ' }), p_id)
  await refused(publish(ana, group, { p_id, p_name: 'Nova' }), '22023')
  await refused(publish(ana, group, { p_id, p_body: body(track(), track()) }), '22023')
  await refused(publish(bia, group, { p_id }), '22023')
  assert.deepEqual(await row(), first)
  assert.equal(await count(`ouvira.audit where group_id = $1 and what = 'share_publish'`, [group]), 1)
  // O mesmo id em outro grupo é independente.
  await publish(ana, other, { p_id })
  for (let i = 0; i < 2; i++) assert.deepEqual(await remove(ana, group, p_id), { removed: true })
  await refused(remove(bia, group, p_id)); await refused(get(ana, group, p_id))
  await refused(publish(ana, group, { p_id }), '22023', /já usado/)
  const [gone] = await row()
  assert.deepEqual([gone.name, gone.body, gone.tracks], [null, null, null])
  assert.equal(await count(`ouvira.audit where group_id = $1 and what = 'share_remove'`, [group]), 1)
  assert.equal((await get(ana, other, p_id)).id, p_id)
})

test('entrada inválida ou com dado privado é recusada sem gravar nem repetir o conteúdo', async () => {
  const group = await make(ana, 'Validação')
  for (const p_name of [null, '', '   ', 'x'.repeat(65), 'a\nb', 'ana@example.com', 'https://example.com/x', 'C:\\Musicas']) await refused(publish(ana, group, { p_name }), '22023')
  await refused(publish(ana, group, { p_id: null }), '22023')
  const { durationMs, ...missing } = track()
  for (const p_body of [null, [], 'x', {}, { items: null }, { items: {} }, { items: [] }, { ...body(), url: 'x' }, body(null), body([]), body(missing),
    body(track({ id: uuid() })), body(track({ title: '' })), body(track({ title: ' ' })), body(track({ title: null })), body(track({ artist: null })), body(track({ title: 'x'.repeat(201) })),
    body(track({ durationMs: -1 })), body(track({ durationMs: 1.5 })), body(track({ durationMs: '1' })), body(track({ durationMs: 604800001 })),
    body(track({ title: 'https://example.com/a.mp3' })), body(track({ album: '/storage/emulated/0/Music' })), body(track({ artist: 'ana@example.com' })),
    body(track({ title: uuid() })), body(track(), track({ title: '192.168.0.2/musica' })), body(...Array(501).fill(track()))])
    await refused(publish(ana, group, { p_body }), '22023', /^Seleção inválida$/)
  assert.equal(await count('ouvira.selections where group_id = $1', [group]), 0)
  await publish(ana, group, { p_name: 'x'.repeat(64), p_body: body(...Array(500).fill(track({ title: 'AC/DC "ao vivo"' }))) })
  // 256 KiB exatos no JSON compacto do cliente passam; um byte a mais não.
  const big = body(...Array(500).fill(0).map(() => track({ title: 'x'.repeat(200), artist: 'x'.repeat(200), album: 'x' })))
  const size = () => Buffer.byteLength(JSON.stringify(big))
  for (const item of big.items) item.album = 'x'.repeat(Math.min(200, 1 + 262144 - size()))
  assert.equal(size(), 262144)
  await publish(ana, group, { p_body: big })
  big.items.at(-1).album += 'x'
  await refused(publish(ana, group, { p_body: big }), '22023')
})

test('limites por grupo, por autor e por dia; repetir não gasta vaga', async () => {
  const at = await person('cota'), group = await make(at, 'Cheia'), free = await make(at, 'Livre')
  await join(at, bia, group, 'COLLABORATOR'); await join(at, caio, group, 'COLLABORATOR')
  await fill(group, caio, 70, '48 hours')
  await refused(publish(caio, group), '22023', /30 seleções suas/)
  await fill(group, at, 29, '48 hours')
  const p_id = await publish(at, group)
  await refused(publish(bia, group), '22023', /100 seleções por grupo/)
  assert.equal(await publish(at, group, { p_id }), p_id)
  await remove(at, group, p_id); await publish(bia, group)
  await publish(at, free)
  // Publicar e remover em sequência para no teto diário, em qualquer grupo.
  await fill(free, at, 58, '1 hour', true)
  await refused(publish(at, free), '22023', /Limite diário/)
  await admin(`update ouvira.selections set created = created - interval '25 hours' where author = $1`, [at.profile])
  await publish(at, free)
})

test('reaplicar 008 preserva dados e acesso; depois da 007, reabre as RPC', async () => {
  const group = await make(ana, 'Reaplicada'), p_id = await publish(ana, group), migrate = async file => { await db.exec('set role migrator'); await db.exec(load(file)); await db.exec('reset role') }
  await migrate('007_pilot.sql'); await refused(list(ana, group))
  await migrate('008_shares.sql')
  assert.equal((await get(ana, group, p_id)).id, p_id)
  assert.deepEqual(await admin(privileges), before)
})

test('excluir a conta ou o grupo apaga as seleções', async () => {
  const group = await make(ana, 'Final'); await join(ana, bia, group, 'COLLABORATOR')
  const kept = await publish(ana, group); await publish(bia, group)
  await admin('delete from auth.users where id = $1', [account.bia])
  assert.deepEqual((await list(ana, group)).map(i => i.id), [kept])
  await call(ana, 'org_delete', { p_group: group })
  assert.equal(await count('ouvira.selections where group_id = $1', [group]), 0)
  await refused(list(ana, group))
})
