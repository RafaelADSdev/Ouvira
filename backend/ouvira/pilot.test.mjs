// Testa 007_pilot.sql sobre 001..006 em um PostgreSQL embutido (PGlite), sem rede.
// Uso: node pilot.test.mjs <caminho de @electric-sql/pglite/dist/index.js>
// O PGlite tem uma única conexão: a espera nas travas entre transações simultâneas não é exercitada aqui.
import { readFileSync } from 'node:fs'
import { pathToFileURL } from 'node:url'
import test from 'node:test'
import assert from 'node:assert/strict'

const { PGlite } = await import(process.argv[2] ? pathToFileURL(process.argv[2]).href : '@electric-sql/pglite')
const files = ['001_access.sql', '002_sync.sql', '003_organizations.sql', '004_collection.sql', '005_connect.sql', '006_events.sql', '007_pilot.sql']
const load = file => readFileSync(new URL(file, import.meta.url), 'utf8')
const db = new PGlite()
// Como no Supabase: quem migra não é superusuário, auth.users tem outro dono, auth.uid() lê as claims do
// PostgREST e os grants amplos valem para o que esse papel cria em `public`.
await db.exec(`create role anon; create role authenticated; create role service_role bypassrls;
  create role auth_admin; create role migrator bypassrls;
  create schema auth authorization auth_admin;
  set role auth_admin;
  create table auth.users (id uuid primary key, email text);
  alter table auth.users enable row level security;
  create function auth.uid() returns uuid language sql stable as $$ select coalesce(nullif(current_setting('request.jwt.claim.sub', true), ''),
    nullif(current_setting('request.jwt.claims', true), '')::jsonb ->> 'sub')::uuid $$;
  grant usage on schema auth to anon, authenticated, service_role, migrator;
  grant all on auth.users to migrator;
  reset role;
  grant create on database postgres to migrator;
  grant usage, create on schema public to migrator;
  grant usage on schema public to anon, authenticated, service_role;
  set role migrator;
  alter default privileges in schema public grant all on functions to anon, authenticated, service_role;
  alter default privileges in schema public grant all on tables to anon, authenticated, service_role;
  alter default privileges in schema public grant all on sequences to anon, authenticated, service_role;
  create function public.alheia() returns int language sql as 'select 7';
  create function public.ouvirax_alheia() returns int language sql as 'select 8';
  create table public.alheia_dados (id int generated always as identity, valor int);`)
const foreign = `select n.oid::regclass::text as o, n.relacl::text as acl from pg_class n where n.relname like 'alheia%'
  union all select p.oid::regprocedure::text, p.proacl::text from pg_proc p where p.proname like '%alheia' order by 1`
const before = (await db.query(foreign)).rows
for (const file of files) await db.exec(load(file))
await db.exec('reset role')

const uuid = () => crypto.randomUUID()
const account = { ana: uuid(), bia: uuid() }
const admin = async (sql, args = []) => (await db.query(sql, args)).rows
for (const id of Object.values(account)) await admin('insert into auth.users values ($1)', [id])
const as = async (who, sql, args = [], role = who ? 'authenticated' : 'anon') => {
  await admin(`select set_config('request.jwt.claims', $1, false)`, [account[who] ? JSON.stringify({ sub: account[who], role }) : ''])
  await db.exec(`set role ${role}`)
  try { return (await db.query(sql, args)).rows } finally { await db.exec('reset role') }
}
/** Chama por nomes de parâmetro, como o PostgREST. */
const rpc = async (who, fn, params = {}, role) => {
  const names = Object.keys(params)
  const args = names.map(n => ['p_body', 'p_state', 'p_payload'].includes(n) && params[n] !== null ? JSON.stringify(params[n]) : params[n])
  return (await as(who, `select public.ouvira_${fn}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`, args, role))[0].r
}
const refused = (promise, code, message = /./) => assert.rejects(promise, e => { assert.equal(e.code, code, e.message); assert.match(e.message, message); return true })
const link = async (who, p_profile = null, p_name = 'Principal', p_device = uuid()) => {
  const r = await rpc(who, 'register', { p_name, p_profile, p_device, p_label: 'Aparelho' })
  return { who, profile: r.profile.id, device: r.device }
}
const call = (at, fn, more = {}) => rpc(at.who, fn, { p_profile: at.profile, p_device: at.device, ...more })
const count = async (sql, args) => (await admin(`select count(*)::int as n from ${sql}`, args))[0].n

const ana = await link('ana'), bia = await link('bia')

const expected = ['profiles', 'register', 'devices', 'revoke', 'pull', 'push',
  ...['list', 'group', 'create', 'invite', 'uninvite', 'accept', 'role', 'remove', 'delete'].map(f => `org_${f}`), 'collection_pull', 'collection_push',
  ...['presence', 'devices', 'send', 'poll', 'ack', 'status', 'revoke'].map(f => `connect_${f}`),
  ...['list', 'create', 'invite', 'revoke_invite', 'join', 'get', 'request', 'vote', 'review', 'advance', 'playback', 'settings', 'remove_member', 'end'].map(f => `event_${f}`)]
  .map(f => `ouvira_${f}`).sort()

test('só authenticated executa, e só as RPC previstas', async () => {
  const granted = await admin(`select n.nspname || '.' || p.proname as f, r.rolname as who from pg_proc p join pg_namespace n on n.oid = p.pronamespace, pg_roles r
    where (n.nspname = 'ouvira' or n.nspname = 'public' and p.proname like 'ouvira\\_%') and r.rolname in ('anon','authenticated','service_role')
      and has_function_privilege(r.oid, p.oid, 'execute')`)
  assert.deepEqual(granted.map(g => `${g.who} ${g.f}`).sort(), expected.map(f => `authenticated public.${f}`))
  // Nenhuma RPC existente ficou fora da lista, e todas fixam o dono e o search_path.
  const all = await admin(`select proname, prosecdef, proconfig::text as config from pg_proc where pronamespace = 'public'::regnamespace and proname like 'ouvira\\_%'`)
  assert.deepEqual(all.map(f => f.proname).sort(), expected)
  assert.ok(all.every(f => f.prosecdef && f.config?.includes('search_path=')))
})

test('esquema ouvira fechado: uso, tabelas, colunas, sequências e RLS', async () => {
  const open = await admin(`select r.rolname, c.relname from pg_class c, pg_roles r where c.relnamespace = 'ouvira'::regnamespace and r.rolname in ('anon','authenticated','service_role')
    and case when c.relkind = 'r' then has_table_privilege(r.oid, c.oid, 'select,insert,update,delete,truncate,references,trigger') or has_any_column_privilege(r.oid, c.oid, 'select,insert,update,references')
      when c.relkind = 'S' then has_sequence_privilege(r.oid, c.oid, 'usage,select,update') else false end`)
  assert.deepEqual(open, [])
  for (const role of ['anon', 'authenticated', 'service_role']) {
    assert.equal((await admin(`select has_schema_privilege($1, 'ouvira', 'usage') or has_schema_privilege($1, 'ouvira', 'create') as r`, [role]))[0].r, false)
    await refused(as('ana', 'select id, name from ouvira.profiles', [], role), '42501')
    await refused(as('ana', `insert into ouvira.profiles (name) values ('X')`, [], role), '42501')
    await refused(as('ana', 'select ouvira.owns($1)', [ana.profile], role), '42501')
    await refused(as('ana', `select ouvira.create_party($1, $2, now() + interval '1 hour')`, [ana.profile, uuid()], role), '42501')
  }
  assert.equal(await count(`pg_class where relnamespace = 'ouvira'::regnamespace and relkind = 'r' and not relrowsecurity`), 0)
})

test('objetos alheios não mudam e objetos novos nascem fechados para os clientes', async () => {
  assert.deepEqual(await admin(foreign), before)
  assert.equal((await as('ana', 'select public.alheia() as r'))[0].r, 7)
  assert.equal((await as('', 'select public.ouvirax_alheia() as r'))[0].r, 8)
  await as('ana', 'insert into public.alheia_dados (valor) values (1)')
  await db.exec(`set role migrator; create function public.futura() returns int language sql as 'select 1'; create table public.futura_dados (id serial);
    create function ouvira.futura() returns int language sql as 'select 1'; reset role`)
  for (const role of ['anon', 'authenticated']) {
    await refused(as('ana', 'select public.futura()', [], role), '42501')
    await refused(as('ana', 'select * from public.futura_dados', [], role), '42501')
    await refused(as('ana', `select nextval('public.futura_dados_id_seq')`, [], role), '42501')
    assert.equal((await admin(`select has_function_privilege($1, 'ouvira.futura()', 'execute') as r`, [role]))[0].r, false)
  }
  assert.equal((await as('', 'select public.futura() as r', [], 'service_role'))[0].r, 1)
  await db.exec('drop function public.futura(), ouvira.futura(); drop table public.futura_dados')
})

test('as cinco frentes seguem funcionando entre duas contas', async () => {
  const body = { kind: 'queue', name: 'Viagem', items: [{ id: uuid(), title: 'Exemplo', artist: '', album: '', durationMs: 1000 }], current: 0, positionMs: 0, shuffle: false, repeat: 0 }
  const second = await link('ana', ana.profile), id = uuid()
  assert.equal((await call(ana, 'push', { p_op: uuid(), p_id: id, p_base: 0, p_body: body, p_deleted: false })).status, 'applied')
  assert.deepEqual((await call(second, 'pull', { p_after: 0 })).documents.map(d => d.id), [id])
  assert.deepEqual((await call(bia, 'pull', { p_after: 0 })).documents, [])

  assert.equal((await call(ana, 'collection_push', { p_kind: 'favorites', p_op: uuid(), p_base: 0, p_body: { items: [] } })).status, 'applied')
  assert.equal((await call(bia, 'collection_pull', { p_kind: 'favorites' })).version, 0)

  const { id: group } = await call(ana, 'org_create', { p_name: 'Coral' })
  await refused(call(bia, 'org_group', { p_group: group }), '42501')
  const { code } = await call(ana, 'org_invite', { p_group: group, p_role: 'MEMBER' })
  assert.equal((await call(bia, 'org_accept', { p_code: code })).id, group)
  assert.equal((await call(bia, 'org_group', { p_group: group })).members.length, 2)

  await call(second, 'connect_presence', { p_enabled: true })
  const p_command = uuid()
  await call(ana, 'connect_send', { p_target: second.device, p_command, p_type: 'next' })
  assert.deepEqual((await call(second, 'connect_poll')).commands.map(c => c.id), [p_command])
  await refused(call(bia, 'connect_send', { p_target: second.device, p_command: uuid(), p_type: 'next' }), '42501')

  const room = await call(ana, 'event_create', { p_name: 'Festa' })
  await refused(call(bia, 'event_get', { p_event: room.event.id }), '42501')
  assert.equal((await call(bia, 'event_join', { p_code: room.invite.code })).members.length, 2)
  assert.equal((await call(bia, 'event_request', { p_event: room.event.id, p_item: uuid(), p_title: 'Exemplo' })).items.length, 1)
  await refused(call(bia, 'event_end', { p_event: room.event.id }), '42501')
  await call(ana, 'event_end', { p_event: room.event.id })

  // Nenhuma conta usa o perfil ou o aparelho da outra; anônimo e sessão sem usuário também não passam.
  for (const at of [{ ...ana, who: 'bia' }, { ...bia, profile: ana.profile }, { ...bia, device: ana.device }])
    for (const [fn, more] of [['pull', { p_after: 0 }], ['org_list'], ['collection_pull', { p_kind: 'favorites' }], ['connect_devices'], ['event_list']]) await refused(call(at, fn, more), '42501')
  for (const role of ['anon', 'service_role', 'authenticated']) await refused(rpc('', 'profiles', {}, role), '42501')
})

test('perfis: cinco por conta, sem deixar rastro nem afetar a outra conta', async () => {
  for (let i = 2; i <= 5; i++) await link('ana', null, `Perfil ${i}`)
  const devices = await count('ouvira.sync_devices'), blocked = uuid()
  await refused(link('ana', null, 'Sexto', blocked), '22023', /Limite de 5 perfis/)
  assert.equal((await rpc('ana', 'profiles')).profiles.length, 5)
  assert.equal(await count('ouvira.sync_devices'), devices)
  // O mesmo aparelho ainda entra em um perfil existente, e o registro repetido segue idempotente.
  assert.equal((await link('ana', ana.profile, 'Principal', blocked)).profile, ana.profile)
  assert.deepEqual(await link('ana', null, 'Principal', ana.device), ana)
  await link('bia', null, 'Segundo')
  assert.equal((await rpc('bia', 'profiles')).profiles.length, 2)
})

test('aparelhos: dez ativos por perfil; revogar libera a vaga e reconectar não gasta outra', async () => {
  const at = (await rpc('ana', 'profiles')).profiles.find(p => p.name === 'Perfil 2').id, active = `ouvira.sync_devices where profile = $1 and revoked is null`
  const list = (await rpc('ana', 'devices', { p_profile: at })).devices.map(d => d.id)
  while (list.length < 10) list.push((await link('ana', at)).device)
  await refused(link('ana', at), '22023', /Limite de 10 aparelhos ativos/)
  assert.equal(await count(active, [at]), 10)
  assert.equal((await link('ana', at, 'Principal', list[0])).device, list[0])
  await link('ana', ana.profile); await link('bia', bia.profile)
  await rpc('ana', 'revoke', { p_profile: at, p_device: list[1] })
  await link('ana', at)
  await refused(link('ana', at), '22023', /ativos/)
  await rpc('ana', 'connect_revoke', { p_profile: at, p_device: list[0], p_target: list[2] })
  await link('ana', at)
  assert.equal(await count(active, [at]), 10)
})

test('aparelhos: revogar e recriar em sequência para no teto diário', async () => {
  const { profile, device } = await link('bia', null, 'Giro')
  for (let i = 1; i < 30; i++) await rpc('bia', 'revoke', { p_profile: profile, p_device: (await link('bia', profile)).device })
  await refused(link('bia', profile), '22023', /Limite diário de novos aparelhos/)
  assert.equal((await link('bia', profile, 'Giro', device)).device, device)
  await admin(`update ouvira.sync_devices set created = created - interval '25 hours' where profile = $1`, [profile])
  await link('bia', profile)
})

test('festas: três em andamento por anfitrião; encerrar ou vencer libera a vaga', async () => {
  const live = async () => (await call(ana, 'event_list')).events.filter(e => e.live).map(e => e.id)
  const create = at => call(at, 'event_create', { p_name: 'Festa' })
  assert.deepEqual(await live(), [])
  const rooms = []; for (let i = 0; i < 3; i++) rooms.push(await create(ana))
  const invites = await count('ouvira.event_invites')
  await refused(create(ana), '22023', /Limite de 3 festas em andamento/)
  assert.equal(await count('ouvira.event_invites'), invites)
  assert.equal((await live()).length, 3)
  // O limite é de quem recebe a festa: convidados entram, e outra conta cria a sua.
  for (const room of rooms) await call(bia, 'event_join', { p_code: room.invite.code })
  const own = await create(bia)
  assert.equal((await call(ana, 'event_join', { p_code: own.invite.code })).event.role, 'GUEST')
  await call(ana, 'event_end', { p_event: rooms[0].event.id }); await create(ana)
  await refused(create(ana), '22023', /em andamento/)
  await admin(`update ouvira.events set ends_at = clock_timestamp() where id = $1`, [rooms[1].event.id]); await create(ana)
  await refused(create(ana), '22023', /em andamento/)
})

test('festas: criar e encerrar em sequência para no teto diário', async () => {
  const at = await link('bia', null, 'Anfitrião'), create = () => call(at, 'event_create', { p_name: 'Festa' })
  for (let i = 0; i < 20; i++) await call(at, 'event_end', { p_event: (await create()).event.id })
  await refused(create(), '22023', /Limite diário de novas festas/)
  await admin(`update ouvira.events set created_at = created_at - interval '25 hours' where host = $1`, [at.profile])
  await create()
})

test('reaplicar 007 mantém dados, limites e privilégios', async () => {
  const acl = () => admin(`select oid::regprocedure::text as f, proacl::text as acl from pg_proc where pronamespace in ('ouvira'::regnamespace, 'public'::regnamespace) order by 1`)
  const old = await acl(), profiles = await count('ouvira.profiles')
  await db.exec('set role migrator'); await db.exec(load('007_pilot.sql')); await db.exec('reset role')
  assert.deepEqual(await acl(), old)
  assert.equal(await count('ouvira.profiles'), profiles)
  assert.equal(await count(`pg_trigger where tgname = 'pilot_limit'`), 3)
  await refused(link('ana', null, 'Sexto'), '22023', /Limite de 5 perfis/)
})

test('excluir a conta no Auth apaga tudo dela e preserva a outra', async () => {
  await db.exec('set role auth_admin')
  try { await admin('delete from auth.users where id = $1', [account.ana]) } finally { await db.exec('reset role') }
  assert.equal(await count('ouvira.profiles where account = $1', [account.ana]), 0)
  assert.equal(await count('ouvira.sync_devices where profile = $1', [ana.profile]), 0)
  assert.ok((await rpc('bia', 'profiles')).profiles.length > 0)
})
