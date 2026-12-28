// Testa 003_organizations.sql sobre 001 e 002 em um PostgreSQL embutido (PGlite), sem rede. Dados sintéticos.
// Uso: node organizations.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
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
for (const file of ['001_access.sql', '002_sync.sql', '003_organizations.sql']) await db.exec(readFileSync(new URL(file, import.meta.url), 'utf8'))

const uuid = () => crypto.randomUUID()
const account = {}
const admin = async (sql, args = []) => (await db.query(sql, args)).rows
const as = async (who, sql, args = [], role = who ? 'authenticated' : 'anon') => {
  await db.exec(`select set_config('request.jwt.claim.sub', '${account[who] ?? ''}', false); set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
/** Chama por nomes de parâmetro, como o PostgREST. */
const rpc = async (who, fn, params = {}, role) => {
  const names = Object.keys(params)
  const rows = await as(who, `select public.ouvira_${fn}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`, names.map(n => params[n]), role)
  assert.equal(rows.length, 1)
  return rows[0].r
}
const refused = (promise, code = '42501') => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); return true })
const person = async (who, name = who) => {
  if (!account[who]) { account[who] = uuid(); await admin('insert into auth.users values ($1)', [account[who]]) }
  const r = await rpc(who, 'register', { p_name: name, p_profile: null, p_device: uuid(), p_label: 'Android' })
  return { who, profile: r.profile.id, device: r.device }
}
const org = (at, verb, more = {}) => rpc(at.who, `org_${verb}`, { p_profile: at.profile, p_device: at.device, ...more })
const make = async (at, p_name, p_parent = null) => (await org(at, 'create', { p_name, p_parent })).id
const invite = async (at, p_group, p_role, more = {}) => (await org(at, 'invite', { p_group, p_role, ...more })).code
const join = async (by, at, group, role) => org(at, 'accept', { p_code: await invite(by, group, role) })
const names = async at => (await org(at, 'list')).groups.map(g => g.name)
const member = async (at, group, target) => (await org(at, 'group', { p_group: group })).members.find(m => m.profile === target.profile)
/** Regras ainda não têm tela: entram pelo dono do banco em nome da conta. */
const rule = async (at, ...args) => {
  await db.exec(`select set_config('request.jwt.claim.sub', '${account[at.who]}', false)`)
  await admin(`select ouvira.add_rule(${[at.profile, ...args].map((_, i) => `$${i + 1}`).join(',')})`, [at.profile, ...args])
}
const expire = (group, at) => admin(`update ouvira.members set until = now() - interval '1 second' where group_id = $1 and profile = $2`, [group, at.profile])

const [dona, ana, bia, caio, fora] = [await person('dona'), await person('ana'), await person('bia'), await person('caio'), await person('fora')]

test('criar, listar, convidar e aceitar entre contas', async () => {
  const root = await make(dona, '  Escola  '), choir = await make(dona, 'Coral', root)
  assert.deepEqual((await org(dona, 'list')).groups, [
    { id: choir, name: 'Coral', parent: root, role: 'OWNER', until: null, members: 1 },
    { id: root, name: 'Escola', parent: null, role: 'OWNER', until: null, members: 1 }])
  const made = await org(dona, 'invite', { p_group: choir, p_role: 'MEMBER' })
  assert.match(made.code, /^[0-9a-f]{32}$/)
  assert.ok(Math.abs(Date.parse(made.until) - Date.now() - 86_400_000) < 60_000)
  // O código pode chegar agrupado e em maiúsculas.
  const typed = made.code.toUpperCase().match(/.{4}/g).join('-')
  assert.deepEqual(await org(ana, 'accept', { p_code: ` ${typed} ` }), { id: choir, name: 'Coral' })
  assert.deepEqual(await org(ana, 'accept', { p_code: made.code }), { id: choir, name: 'Coral' })
  // Participar do subgrupo não revela o grupo superior.
  assert.deepEqual((await org(ana, 'list')).groups, [{ id: choir, name: 'Coral', parent: null, role: 'MEMBER', until: null, members: 2 }])
  const seen = await org(ana, 'group', { p_group: choir })
  assert.equal(seen.parent, null); assert.equal(seen.authority, 'MEMBER')
  assert.deepEqual(seen.can, { invite: false, members: false, subgroup: false, leave: true, delete: false })
  assert.deepEqual(seen.members.map(m => [m.name, m.role, m.self, m.editable]), [['dona', 'OWNER', false, false], ['ana', 'MEMBER', true, false]])
  assert.deepEqual(seen.invites, [])
  assert.equal((await org(dona, 'group', { p_group: choir })).parent, 'Escola')
  assert.equal((await org(dona, 'group', { p_group: root })).can.delete, false)
})

test('outra conta e colega de subgrupo irmão não veem nem mudam nada', async () => {
  const root = await make(dona, 'Isolada'), one = await make(dona, 'Um', root), two = await make(dona, 'Dois', root)
  await join(dona, ana, one, 'ADMIN'); await join(dona, bia, two, 'MEMBER')
  const [{ id: pending }] = await admin('select id from ouvira.invites where code_hash = sha256(convert_to($1, $2))', [await invite(dona, two, 'MEMBER'), 'UTF8'])
  assert.ok(!(await names(fora)).includes('Isolada')); assert.ok(!(await names(ana)).includes('Dois'))
  for (const at of [fora, ana]) for (const p_group of [two, root, uuid(), null]) {
    await refused(org(at, 'group', { p_group }))
    await refused(org(at, 'invite', { p_group, p_role: 'GUEST' }))
    await refused(org(at, 'role', { p_group, p_member: bia.profile, p_role: 'GUEST' }))
    await refused(org(at, 'remove', { p_group, p_member: bia.profile }))
    await refused(org(at, 'remove', { p_group, p_member: at.profile }))
    await refused(org(at, 'delete', { p_group }))
    if (p_group) await refused(org(at, 'create', { p_name: 'X', p_parent: p_group }))
  }
  for (const p_invite of [pending, uuid(), null]) await refused(org(ana, 'uninvite', { p_invite }))
  assert.equal((await member(dona, two, bia)).role, 'MEMBER')
  assert.equal((await org(dona, 'group', { p_group: two })).invites.length, 1)
})

test('perfil e aparelho de outra conta, trocados ou revogados são recusados em todas as funções', async () => {
  const root = await make(dona, 'Aparelhos'), code = await invite(dona, root, 'MEMBER')
  await join(dona, ana, root, 'MEMBER')
  const [{ id: pending }] = await admin('select id from ouvira.invites where code_hash = sha256(convert_to($1, $2))', [code, 'UTF8'])
  const calls = { list: {}, group: { p_group: root }, create: { p_name: 'X' }, invite: { p_group: root, p_role: 'GUEST' }, uninvite: { p_invite: pending }, accept: { p_code: code },
    role: { p_group: root, p_member: ana.profile, p_role: 'GUEST' }, remove: { p_group: root, p_member: ana.profile }, delete: { p_group: root } }
  const old = await rpc('dona', 'register', { p_name: 'dona', p_profile: dona.profile, p_device: uuid(), p_label: 'Perdido' })
  const lost = { ...dona, device: old.device }
  assert.ok((await names(lost)).includes('Aparelhos'))
  await rpc('dona', 'revoke', { p_profile: dona.profile, p_device: lost.device })
  const second = await person('dona', 'Outro perfil')
  const count = async () => (await admin('select (select count(*) from ouvira.groups) g, (select count(*) from ouvira.members) m, (select count(*) from ouvira.invites where not revoked) i'))[0]
  const before = await count()
  for (const [verb, more] of Object.entries(calls)) {
    for (const at of [lost, { ...dona, who: 'fora' }, { ...fora, profile: dona.profile }, { ...dona, device: fora.device }, { ...dona, device: second.device },
      { ...dona, device: uuid() }, { ...dona, device: null }, { ...dona, profile: null }]) await refused(org(at, verb, more))
    for (const role of ['anon', 'service_role', 'authenticated'])
      await refused(rpc('', `org_${verb}`, { p_profile: dona.profile, p_device: dona.device, ...more }, role))
  }
  assert.deepEqual(await count(), before)
  // Outro perfil da mesma conta também não herda os grupos.
  assert.deepEqual((await org(second, 'list')).groups, [])
  assert.ok((await names(dona)).includes('Aparelhos'))
})

test('ninguém concede, altera ou remove cargo igual ou acima do seu', async () => {
  const root = await make(dona, 'Cargos')
  await join(dona, ana, root, 'ADMIN'); await join(dona, bia, root, 'ADMIN'); await join(dona, caio, root, 'MODERATOR')
  for (const p_role of ['ADMIN']) { await refused(org(ana, 'invite', { p_group: root, p_role })); await refused(org(ana, 'role', { p_group: root, p_member: caio.profile, p_role })) }
  for (const p_role of ['OWNER', 'owner', '', null]) for (const at of [dona, ana]) {
    await refused(org(at, 'invite', { p_group: root, p_role }), '22023')
    await refused(org(at, 'role', { p_group: root, p_member: caio.profile, p_role }), '22023')
  }
  for (const target of [ana, bia, dona]) await refused(org(ana, 'role', { p_group: root, p_member: target.profile, p_role: 'GUEST' }))
  for (const target of [bia, dona]) await refused(org(ana, 'remove', { p_group: root, p_member: target.profile }))
  await refused(org(caio, 'role', { p_group: root, p_member: caio.profile, p_role: 'COLLABORATOR' }))
  await refused(org(caio, 'invite', { p_group: root, p_role: 'GUEST' }))
  await refused(org(ana, 'delete', { p_group: root }))
  await refused(org(dona, 'role', { p_group: root, p_member: dona.profile, p_role: 'ADMIN' }))
  await refused(org(dona, 'remove', { p_group: root, p_member: dona.profile }), '23514')
  // Só entra por convite, mesmo quando quem gerencia conhece o identificador.
  await refused(org(dona, 'role', { p_group: root, p_member: fora.profile, p_role: 'GUEST' }))
  assert.equal((await member(ana, root, caio)).editable, true); assert.equal((await member(ana, root, bia)).editable, false)
  assert.equal((await org(ana, 'role', { p_group: root, p_member: caio.profile, p_role: 'COLLABORATOR' })).role, 'COLLABORATOR')
  assert.equal((await member(dona, root, caio)).role, 'COLLABORATOR')
})

test('prazo: manter, definir, retirar e vencer', async () => {
  const root = await make(dona, 'Prazos'); await join(dona, ana, root, 'MEMBER')
  const set = (p_role, p_days) => org(dona, 'role', { p_group: root, p_member: ana.profile, p_role, p_days })
  const { until } = await set('MEMBER', 7)
  assert.ok(Math.abs(Date.parse(until) - Date.now() - 7 * 86_400_000) < 60_000)
  assert.equal((await set('GUEST', null)).until, until)
  assert.equal((await set('GUEST', 0)).until, null)
  for (const bad of [-1, 366]) await refused(set('GUEST', bad), '22023')
  await expire(root, ana)
  assert.ok(!(await names(ana)).includes('Prazos')); await refused(org(ana, 'group', { p_group: root }))
  assert.equal((await member(dona, root, ana)).expired, true)
  await refused(set('GUEST', null), '22023')
  await set('GUEST', 0); assert.ok((await names(ana)).includes('Prazos'))
})

test('convite: uso único, limite, revogação, vencimento e perda de poder de quem convidou', async () => {
  const root = await make(dona, 'Convites'); await join(dona, ana, root, 'ADMIN')
  const take = (at, p_code) => org(at, 'accept', { p_code })
  const once = await invite(ana, root, 'GUEST'); await take(bia, once); await refused(take(caio, once), '22023')
  // Quem já participa não troca de cargo com outro convite.
  await refused(take(ana, await invite(ana, root, 'GUEST')), '22023'); assert.equal((await member(dona, root, ana)).role, 'ADMIN')
  // Depois de removida, a pessoa não volta com o mesmo código, ainda que ele tenha outros usos.
  const many = await invite(ana, root, 'GUEST', { p_uses: 3 }); await take(caio, many)
  await org(dona, 'remove', { p_group: root, p_member: caio.profile }); await refused(take(caio, many), '22023')
  for (const i of (await org(ana, 'group', { p_group: root })).invites) assert.deepEqual(await org(ana, 'uninvite', { p_invite: i.id }), { revoked: true })
  assert.deepEqual((await org(ana, 'group', { p_group: root })).invites, []); await refused(take(fora, many), '22023')
  const late = await invite(ana, root, 'GUEST'); await admin(`update ouvira.invites set until = now() - interval '1 second' where group_id = $1`, [root])
  for (const bad of [late, uuid(), '', null, 'x'.repeat(5000)]) await refused(take(fora, bad), '22023')
  for (const more of [{ p_days: 0 }, { p_days: 31 }, { p_days: null }, { p_uses: 0 }, { p_uses: 101 }, { p_uses: null }])
    await refused(invite(ana, root, 'GUEST', more), '22023')
  // O convite cai com o poder de quem o criou e não ressuscita se a pessoa for promovida de novo.
  const orphan = await invite(ana, root, 'MEMBER')
  await org(dona, 'role', { p_group: root, p_member: ana.profile, p_role: 'MEMBER' }); await refused(take(fora, orphan), '22023')
  await org(dona, 'role', { p_group: root, p_member: ana.profile, p_role: 'ADMIN' }); await refused(take(fora, orphan), '22023')
  assert.equal((await admin(`select 1 from ouvira.invites i where to_jsonb(i)::text like '%' || $1 || '%'`, [orphan])).length, 0)
  for (let i = 0; i < 50; i++) await invite(ana, root, 'GUEST')
  await refused(invite(ana, root, 'GUEST'), '22023')
})

test('proprietário do nível superior governa o subgrupo; o inverso não acontece', async () => {
  const root = await make(dona, 'Rede'); await join(dona, ana, root, 'ADMIN')
  const team = await make(ana, 'Equipe', root), inner = await make(ana, 'Interna', team)
  await join(ana, bia, team, 'ADMIN'); await join(ana, caio, inner, 'MEMBER')
  // Quem criou o subgrupo vira proprietário dele, sem ganhar nada no nível superior.
  assert.equal((await org(ana, 'group', { p_group: team })).authority, 'OWNER'); assert.equal((await org(ana, 'group', { p_group: root })).authority, 'ADMIN')
  const above = (await org(dona, 'list')).groups.filter(g => [root, team, inner].includes(g.id))
  assert.deepEqual(above.map(g => [g.name, g.role, g.parent]), [['Equipe', null, root], ['Interna', null, team], ['Rede', 'OWNER', null]])
  await refused(org(bia, 'group', { p_group: inner })); await refused(org(bia, 'role', { p_group: team, p_member: ana.profile, p_role: 'GUEST' }))
  await refused(org(ana, 'remove', { p_group: root, p_member: dona.profile }))
  assert.equal((await member(dona, team, ana)).editable, true)
  const kept = await invite(ana, team, 'MEMBER')
  assert.equal((await org(dona, 'role', { p_group: team, p_member: ana.profile, p_role: 'MEMBER' })).role, 'MEMBER')
  await refused(org(fora, 'accept', { p_code: kept }), '22023')
  // Remoção em profundidade tira a pessoa de todos os níveis de uma vez.
  await refused(org(dona, 'delete', { p_group: root }), '22023')
  assert.deepEqual(await org(dona, 'remove', { p_group: root, p_member: ana.profile, p_deep: true }), { removed: 3 })
  for (const p_group of [root, team, inner]) await refused(org(ana, 'group', { p_group }))
  assert.equal((await member(dona, inner, caio)).role, 'MEMBER')
  await org(dona, 'delete', { p_group: inner }); await refused(org(caio, 'group', { p_group: inner }))
})

test('remoção em profundidade é tudo ou nada e só alcança o que está abaixo', async () => {
  const root = await make(dona, 'Fundo'), a = await make(dona, 'A', root), b = await make(dona, 'B', root), deep = await make(dona, 'A1', a)
  await join(dona, ana, a, 'ADMIN')
  for (const g of [a, b, deep]) await join(dona, caio, g, 'MEMBER')
  await refused(org(ana, 'remove', { p_group: a, p_member: caio.profile, p_deep: true }))
  assert.equal((await member(dona, a, caio)).role, 'MEMBER')
  assert.deepEqual(await org(ana, 'remove', { p_group: a, p_member: caio.profile }), { removed: 1 })
  assert.deepEqual(await org(ana, 'remove', { p_group: a, p_member: caio.profile }), { removed: 0 })
  assert.deepEqual(await org(dona, 'remove', { p_group: a, p_member: caio.profile, p_deep: true }), { removed: 1 })
  assert.equal((await member(dona, b, caio)).role, 'MEMBER')
  assert.deepEqual(await org(caio, 'remove', { p_group: b, p_member: caio.profile }), { removed: 1 })
  await refused(org(caio, 'group', { p_group: b }))
})

test('restrição herdada vale no subgrupo e poder temporário não vira permanente', async () => {
  const root = await make(dona, 'Herança'); await join(dona, ana, root, 'ADMIN')
  await org(dona, 'role', { p_group: root, p_member: ana.profile, p_role: 'ADMIN', p_days: 2 })
  const team = await make(ana, 'Temporária', root), [mine] = (await org(ana, 'list')).groups.filter(g => g.id === team)
  assert.equal(mine.role, 'OWNER'); assert.ok(Math.abs(Date.parse(mine.until) - Date.now() - 2 * 86_400_000) < 60_000)
  const code = await invite(ana, team, 'MEMBER')
  await rule(dona, root, 'INVITE', 'DENY', ana.profile)
  const view = await org(ana, 'group', { p_group: team })
  assert.equal(view.can.invite, false); assert.equal(view.can.members, true); assert.deepEqual(view.invites, [])
  await refused(invite(ana, team, 'MEMBER')); await refused(org(fora, 'accept', { p_code: code }), '22023')
  await rule(dona, root, 'MANAGE_MEMBERS', 'DENY', ana.profile)
  await refused(org(ana, 'create', { p_name: 'Fuga', p_parent: team }))
  await expire(root, ana); await expire(team, ana)
  assert.ok(!(await names(ana)).includes('Temporária')); assert.equal((await org(dona, 'group', { p_group: team })).authority, 'OWNER')
})

test('uma permissão avulsa não ultrapassa o cargo de quem a recebeu', async () => {
  const root = await make(dona, 'Avulsa'); await join(dona, caio, root, 'MEMBER')
  await rule(dona, root, 'INVITE', 'ALLOW', caio.profile)
  for (const role of ['MEMBER', 'ADMIN']) await refused(invite(caio, root, role))
  assert.match(await invite(caio, root, 'GUEST'), /^[0-9a-f]{32}$/)
})

test('nomes, níveis e quantidade têm limite', async () => {
  const at = await person('limite')
  for (const bad of [null, '', '  ', 'x'.repeat(65), 'a\nb', 'https://exemplo.com', 'eu@exemplo.com']) await refused(org(at, 'create', { p_name: bad }), '22023')
  let above = null
  for (let i = 1; i <= 8; i++) above = await make(at, `Nível ${i}`, above)
  assert.equal((await org(at, 'group', { p_group: above })).can.subgroup, false)
  await refused(org(at, 'create', { p_name: 'Nível 9', p_parent: above }), '22023')
  for (let i = 9; i <= 100; i++) await make(at, `Grupo ${i}`)
  await refused(org(at, 'create', { p_name: 'Demais' }), '22023')
  assert.equal((await org(at, 'list')).groups.length, 100)
})

test('o cliente não alcança tabelas nem funções internas, e não solta o subgrupo da herança', async () => {
  const root = await make(dona, 'Direta'), team = await make(dona, 'Filha', root); await join(dona, ana, root, 'ADMIN')
  const mine = await make(ana, 'Da Ana', root)
  await refused(as('ana', 'select ouvira.move_group($1, $2, null)', [ana.profile, mine]))
  await refused(as('ana', `select ouvira.add_rule($1, $2, 'MANAGE_MEMBERS', 'DENY', $3)`, [ana.profile, mine, dona.profile]))
  await refused(as('ana', 'select ouvira.org_yield($1, $2, $3)', [ana.profile, mine, ana.profile]))
  for (const role of ['anon', 'authenticated', 'service_role']) {
    await refused(as('ana', `update ouvira.members set role = 'OWNER'`, [], role))
    await refused(as('ana', 'select ouvira.create_group($1, $2)', [ana.profile, 'X'], role))
  }
  await refused(as('ana', `insert into ouvira.members values ($1, $2, 'OWNER', null)`, [team, ana.profile]))
  const internal = ['create_group', 'move_group', 'delete_group', 'set_member', 'remove_member', 'share_tracks', 'add_rule', 'add_exception', 'block_source', 'revoke',
    'ask_approval', 'decide_approval', 'create_invite', 'accept_invite']
  const granted = await admin(`select p.pronamespace::regnamespace::text || '.' || p.proname as f, r.rolname as who from pg_proc p, pg_roles r
    where (p.pronamespace = 'ouvira'::regnamespace and (p.proname like 'org\\_%' or p.proname = any ($1)) or p.pronamespace = 'public'::regnamespace and p.proname like 'ouvira\\_org\\_%')
      and r.rolname in ('anon','authenticated','service_role') and has_function_privilege(r.oid, p.oid, 'execute') order by 1`, [internal])
  assert.deepEqual(granted, ['accept', 'create', 'delete', 'group', 'invite', 'list', 'remove', 'role', 'uninvite'].map(f => ({ f: `public.ouvira_org_${f}`, who: 'authenticated' })))
  assert.deepEqual(await admin(`select proname from pg_proc where (proname like 'ouvira\\_org\\_%' or proname like 'org\\_%') and pronamespace in ('ouvira'::regnamespace, 'public'::regnamespace)
    and (not prosecdef and proname <> 'org_role_of' or proconfig is distinct from array['search_path=""'])`), [])
  // As funções de 002 e de festa seguem como estavam.
  assert.equal((await admin(`select has_function_privilege('authenticated', 'public.ouvira_pull(uuid,uuid,bigint)', 'execute') and
    has_function_privilege('authenticated', 'ouvira.end_party(uuid,uuid)', 'execute') as ok`))[0].ok, true)
})
