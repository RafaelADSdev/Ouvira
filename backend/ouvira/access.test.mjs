// Testa 001_access.sql em um PostgreSQL embutido (PGlite), sem rede.
// Uso: node access.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import assert from 'node:assert/strict'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const db = new PGlite()
// Substitutos mínimos do que o Supabase fornece.
await db.exec(`create role anon; create role authenticated; create schema auth; create table auth.users (id uuid primary key);
  create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
  grant usage on schema auth to anon, authenticated;`)
await db.exec(readFileSync(new URL('./001_access.sql', import.meta.url), 'utf8'))

const account = {}, id = {}
const admin = async (sql, args = []) => { await db.exec('reset role'); return (await db.query(sql, args)).rows }
const as = async (who, sql, args = []) => {
  await db.exec(`select set_config('request.jwt.claim.sub', '${account[who] ?? ''}', false); set role ${who ? 'authenticated' : 'anon'}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
/** Chama uma função como a conta dona do perfil. */
const call = async (who, fn, ...args) => {
  const rows = await as(who, `select * from ouvira.${fn}(${args.map((_, i) => `$${i + 1}`).join(',')})`, args)
  return Object.values(rows[0] ?? {})[0]
}
const decide = async (who, action, group, track = 'hino', source = 'drive') =>
  (await as(who, 'select * from ouvira.decide($1,$2,$3,$4,$5)', [id[who], action, group, source, track]))[0]
const refused = (promise, code) => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); return true })
const soon = () => new Date(Date.now() + 3600_000).toISOString()

for (const [i, who] of ['maestro', 'ana', 'joao', 'fora'].entries()) {
  account[who] = `00000000-0000-0000-0000-00000000000${i + 1}`
  await admin('insert into auth.users values ($1)', [account[who]])
  id[who] = (await as(who, 'insert into ouvira.profiles (name) values ($1) returning id', [who]))[0].id
}
const musica = await call('maestro', 'create_group', id.maestro, 'Música')
const coral = await call('maestro', 'create_group', id.maestro, 'Coral', musica)
const banda = await call('maestro', 'create_group', id.maestro, 'Banda', musica)
const invite = async (group, who, role) => call(who, 'accept_invite', id[who], await call('maestro', 'create_invite', id.maestro, group, role, soon()))
await invite(coral, 'ana', 'ADMIN'); await invite(banda, 'ana', 'GUEST'); await invite(coral, 'joao', 'MEMBER')
for (const g of [coral, banda]) await call('maestro', 'share_tracks', id.maestro, g, 'drive')

test('equipes irmãs e origem ficam isoladas', async () => {
  assert.equal((await decide('ana', 'EDIT_PLAYLIST', coral)).status, 'ALLOWED')
  assert.equal((await decide('ana', 'EDIT_PLAYLIST', banda)).reason, 'NO_PERMISSION')
  assert.equal((await decide('joao', 'LISTEN', banda)).reason, 'NOT_MEMBER')
  assert.equal((await decide('joao', 'LISTEN', coral, 'hino', 'outra')).reason, 'NOT_SHARED')
})

test('exceção herdada vale só para pessoa, faixa, ação e equipe', async () => {
  const rule = await call('maestro', 'add_rule', id.maestro, musica, 'EXPORT', 'DENY')
  for (const g of [coral, banda]) await call('maestro', 'add_rule', id.maestro, g, 'EXPORT', 'ALLOW')
  assert.equal((await decide('ana', 'EXPORT', coral)).reason, 'RULE')
  await refused(call('ana', 'add_exception', id.ana, rule, coral, id.ana, 'hino'), '42501')
  await call('maestro', 'add_exception', id.maestro, rule, coral, id.ana, 'hino')
  assert.equal((await decide('ana', 'EXPORT', coral)).status, 'ALLOWED')
  assert.equal((await decide('ana', 'EXPORT', banda)).reason, 'RULE')
  assert.equal((await decide('ana', 'EXPORT', coral, 'salmo')).reason, 'RULE')
  assert.equal((await decide('joao', 'EXPORT', coral)).reason, 'RULE')
  const block = await call('maestro', 'block_source', id.maestro, coral, 'drive')
  assert.equal((await decide('ana', 'EXPORT', coral)).reason, 'SOURCE')
  await call('maestro', 'revoke', id.maestro, 'block', block)
})

test('prazo de cargo e de regra', async () => {
  const at = async (minutes) => (await admin(`select (ouvira.decide_at($1,'LISTEN',$2,'drive','hino',null, now() + $3 * interval '1 minute')).*`, [id.joao, coral, minutes]))[0]
  await call('maestro', 'set_member', id.maestro, coral, id.joao, 'MEMBER', soon())
  assert.equal((await at(0)).status, 'ALLOWED'); assert.ok((await at(0)).until)
  assert.equal((await at(61)).reason, 'NOT_MEMBER')
  const rule = await call('maestro', 'add_rule', id.maestro, coral, 'LISTEN', 'DENY', null, null, null, null, true, new Date(Date.now() + 600_000).toISOString(), new Date(Date.now() + 1200_000).toISOString())
  assert.equal((await at(5)).status, 'ALLOWED'); assert.equal((await at(15)).reason, 'RULE'); assert.equal((await at(21)).status, 'ALLOWED')
  await call('maestro', 'revoke', id.maestro, 'rule', rule)
  await call('maestro', 'set_member', id.maestro, coral, id.joao, 'MEMBER')
})

test('aprovação exige outro responsável e cai com o vínculo', async () => {
  const rule = await call('maestro', 'add_rule', id.maestro, coral, 'OFFLINE', 'APPROVAL')
  assert.equal((await decide('joao', 'OFFLINE', coral)).status, 'NEEDS_APPROVAL')
  await call('joao', 'ask_approval', id.joao, 'OFFLINE', coral, 'drive', 'hino'); await call('joao', 'ask_approval', id.joao, 'OFFLINE', coral, 'drive', 'hino')
  const rows = await as('ana', 'select id from ouvira.approvals'); assert.equal(rows.length, 1)
  await refused(call('joao', 'decide_approval', id.joao, rows[0].id, true), '42501')
  await call('ana', 'decide_approval', id.ana, rows[0].id, true)
  assert.equal((await decide('joao', 'OFFLINE', coral)).status, 'ALLOWED')
  assert.equal((await decide('joao', 'OFFLINE', coral, 'salmo')).status, 'NEEDS_APPROVAL')
  await admin(`update ouvira.members set until = now() - interval '1 second' where group_id = $1 and profile = $2`, [coral, id.joao])
  assert.equal((await decide('joao', 'OFFLINE', coral)).reason, 'NOT_MEMBER')
  await admin('update ouvira.members set until = null where group_id = $1 and profile = $2', [coral, id.joao])
  await call('maestro', 'revoke', id.maestro, 'rule', rule)
})

test('RLS esconde dados e impede escrita direta', async () => {
  for (const table of ['groups', 'members', 'shares', 'rules', 'exceptions', 'source_blocks', 'approvals', 'audit', 'party_items'])
    assert.equal((await as('fora', `select * from ouvira.${table}`)).length, 0, table)
  assert.deepEqual((await as('fora', 'select name from ouvira.profiles')).map(r => r.name), ['fora'])
  assert.equal((await as('joao', 'select id from ouvira.groups')).length, 1)
  assert.equal((await as('joao', 'select id from ouvira.invites')).length, 0)
  await refused(as('ana', 'select code_hash from ouvira.invites'), '42501')
  await refused(as('joao', 'select account from ouvira.profiles'), '42501')
  await refused(as('joao', `update ouvira.members set role = 'OWNER'`), '42501')
  await refused(as('', 'select * from ouvira.groups'), '42501')
  await refused(as('ana', `select ouvira.decide_at($1,'LISTEN',$2,'drive','hino',null,now())`, [id.ana, coral]), '42501')
  const open = await admin(`select c.relname from pg_class c where c.relnamespace = 'ouvira'::regnamespace and c.relkind = 'r' and not c.relrowsecurity`)
  assert.deepEqual(open, [])
})

test('ninguém age por outra conta nem aumenta o próprio poder', async () => {
  await refused(call('joao', 'set_member', id.maestro, coral, id.joao, 'ADMIN'), '42501')
  await refused(call('fora', 'decide', id.joao, 'LISTEN', coral, 'drive', 'hino'), '42501')
  await refused(call('ana', 'set_member', id.ana, coral, id.ana, 'OWNER'), '42501')
  await refused(call('ana', 'set_member', id.ana, coral, id.fora, 'MEMBER'), '42501')
  await refused(call('ana', 'add_rule', id.ana, coral, 'EXPORT', 'ALLOW'), '42501')
  await refused(call('maestro', 'move_group', id.maestro, musica, coral), '23514')
  await refused(call('maestro', 'remove_member', id.maestro, coral, id.maestro), '23514')
})

test('convite é de uso único, idempotente e depende de quem convidou', async () => {
  const code = await call('ana', 'create_invite', id.ana, coral, 'MEMBER', soon())
  await call('fora', 'accept_invite', id.fora, code); await call('fora', 'accept_invite', id.fora, code)
  await call('ana', 'remove_member', id.ana, coral, id.fora)
  await refused(call('fora', 'accept_invite', id.fora, code), '22023')
  const other = await call('ana', 'create_invite', id.ana, coral, 'MEMBER', soon())
  await admin(`update ouvira.members set until = now() - interval '1 second' where group_id = $1 and profile = $2`, [coral, id.ana])
  await refused(call('fora', 'accept_invite', id.fora, other), '22023')
  await admin('update ouvira.members set until = null where group_id = $1 and profile = $2', [coral, id.ana])
})

test('festa: voto único, avanço único, revogação e encerramento', async () => {
  const [{ party, code }] = await as('maestro', 'select * from ouvira.create_party($1,$2,$3)', [id.maestro, coral, soon()])
  await call('fora', 'join_party', id.fora, code); await call('joao', 'join_party', id.joao, code)
  const a = crypto.randomUUID(), b = crypto.randomUUID()
  await call('joao', 'request_track', id.joao, party, a, 'drive', 'hino'); await call('joao', 'request_track', id.joao, party, a, 'drive', 'hino')
  await call('fora', 'request_track', id.fora, party, b, 'drive', 'salmo')
  await refused(call('fora', 'request_track', id.fora, party, crypto.randomUUID(), 'privada', 'x'), '42501')
  assert.equal((await decide('fora', 'LISTEN', coral)).reason, 'NOT_MEMBER')
  await call('fora', 'vote', id.fora, b, 5); await call('fora', 'vote', id.fora, b, 5); await call('fora', 'vote', id.fora, b, 4, false)
  const scores = Object.fromEntries((await as('joao', 'select * from ouvira.party_scores($1)', [party])).map(r => [r.item, Number(r.score)]))
  assert.deepEqual(scores, { [a]: 0, [b]: 1 })
  assert.equal((await as('joao', 'select * from ouvira.party_votes')).length, 0)
  await refused(call('joao', 'advance_party', id.joao, party, null), '42501')
  await call('maestro', 'set_party_person', id.maestro, party, id.joao, ['SKIP'])
  assert.equal(await call('joao', 'advance_party', id.joao, party, null), b)
  assert.equal(await call('maestro', 'advance_party', id.maestro, party, null), b)
  await refused(call('fora', 'vote', id.fora, b, 9), '22023')
  await call('maestro', 'set_party_person', id.maestro, party, id.fora, [], true)
  await refused(call('fora', 'vote', id.fora, a, 1), '42501')
  await refused(call('fora', 'join_party', id.fora, code), '22023')
  await call('maestro', 'end_party', id.maestro, party)
  await refused(call('joao', 'vote', id.joao, a, 1), '22023')
  await refused(call('ana', 'join_party', id.ana, code), '22023')
})
