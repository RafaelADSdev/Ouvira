/**
 * Testes sintéticos do Ouvira Connect Remoto pela Conta (0.2.2 · frente Neon).
 * Exercita o cliente Web (clients/web/src/cloud-remote.mjs + sync-client.mjs)
 * diretamente contra o SQL real (001_access.sql + 002_sync.sql + 005_connect.sql)
 * rodando em PGlite embarcado, sem VPS, sem portas abertas e sem segredos reais.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

import {
  OuviraSyncClient,
  createMemoryStorage,
} from '../../web/src/sync-client.mjs';
import {
  CLOUD_CONNECT_PROTOCOL_VERSION,
  OuviraCloudRemoteClient,
  buildCloudPlaybackState,
  normalizeCloudCommandInput,
  sanitizeRemoteText,
  validateCloudCommandPayload,
  validateCloudPlaybackState,
} from '../../web/src/cloud-remote.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..');
const SQL_DIR = path.join(REPO_ROOT, 'backend', 'ouvira');
const WEB_DIR = path.join(REPO_ROOT, 'clients', 'web');

const TEST_BASE_URL = 'https://connect-piloto-ficticio.example.invalid';
const TEST_ANON_KEY = 'sb_publishable_ficticia_connect_neon_0123456789';

function makeFakeJwt(payloadObj) {
  const encode = (obj) => Buffer.from(JSON.stringify(obj)).toString('base64url');
  return `${encode({ alg: 'HS256', typ: 'JWT' })}.${encode(payloadObj)}.assinatura_ficticia`;
}

function makeJsonResponse(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    async json() {
      return body;
    },
  };
}

async function loadPglite() {
  const candidate = process.env.OUVIRA_PGLITE_PATH;
  const mod = await import(candidate ? pathToFileURL(candidate).href : '@electric-sql/pglite');
  return mod.PGlite;
}

/**
 * Simula o PostgREST + Auth do Supabase em memória sobre PGlite real com 001 + 002 + 005.
 */
async function createPgliteSupabaseHarness() {
  const PGlite = await loadPglite();
  const db = new PGlite();
  await db.exec(`
    create role anon; create role authenticated; create role service_role bypassrls;
    create schema auth; create table auth.users (id uuid primary key);
    create function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$;
    grant usage on schema auth, public to anon, authenticated, service_role;
    alter default privileges grant all on functions to anon, authenticated, service_role;
    alter default privileges grant all on tables to anon, authenticated, service_role;
  `);

  for (const file of ['001_access.sql', '002_sync.sql', '005_connect.sql']) {
    const sql = await fs.readFile(path.join(SQL_DIR, file), 'utf8');
    await db.exec(sql);
  }

  const users = new Map(); // email -> { id, email, password }
  const tokens = new Map(); // accessToken -> user
  const nextFailures = [];
  const rpcCalls = [];

  async function createUser(email, password = 'senha-ficticia-123') {
    const id = crypto.randomUUID();
    await db.query('insert into auth.users values ($1)', [id]);
    const user = { id, email, password };
    users.set(email, user);
    return user;
  }

  const jsonParams = new Set(['p_body', 'p_state', 'p_payload']);

  async function fetchImpl(url, init = {}) {
    const parsed = new URL(url);
    const headers = Object.fromEntries(
      Object.entries(init.headers || {}).map(([k, v]) => [k.toLowerCase(), v]),
    );
    const body = init.body ? JSON.parse(init.body) : null;

    if (headers.apikey !== TEST_ANON_KEY) {
      return makeJsonResponse(401, { message: 'Chave apikey inválida.' });
    }

    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'password') {
      const user = users.get(body?.email);
      if (!user || user.password !== body?.password) {
        return makeJsonResponse(400, { error_description: 'Credenciais inválidas.' });
      }
      const accessToken = makeFakeJwt({ sub: user.id, role: 'authenticated', nonce: crypto.randomUUID() });
      tokens.set(accessToken, user);
      return makeJsonResponse(200, {
        access_token: accessToken,
        refresh_token: `rt_${crypto.randomUUID()}`,
        expires_in: 3600,
        token_type: 'bearer',
        user: { id: user.id, email: user.email },
      });
    }

    if (parsed.pathname === '/auth/v1/logout') {
      const bearer = (headers.authorization || '').replace(/^Bearer\s+/i, '');
      tokens.delete(bearer);
      return makeJsonResponse(204, null);
    }

    const rpcMatch = parsed.pathname.match(/^\/rest\/v1\/rpc\/([a-z0-9_]+)$/);
    if (!rpcMatch) {
      return makeJsonResponse(404, { message: 'Endpoint não encontrado.' });
    }
    const rpcName = rpcMatch[1];
    rpcCalls.push({ rpcName, body });

    const failIdx = nextFailures.findIndex((f) => !f.rpcName || f.rpcName === rpcName);
    if (failIdx >= 0) {
      const fail = nextFailures.splice(failIdx, 1)[0];
      if (fail.networkError) throw new Error(fail.message || 'Falha de rede simulada');
      return makeJsonResponse(fail.status || 503, { message: fail.message || 'Indisponível temporariamente.' });
    }

    const bearer = (headers.authorization || '').replace(/^Bearer\s+/i, '');
    const user = tokens.get(bearer);
    if (!user) {
      return makeJsonResponse(401, { message: 'Sessão inválida.' });
    }

    const params = body && typeof body === 'object' ? body : {};
    const names = Object.keys(params);
    const args = names.map((n) => (jsonParams.has(n) && params[n] !== null ? JSON.stringify(params[n]) : params[n]));
    const callSql = `select public.${rpcName}(${names.map((n, i) => `${n} => $${i + 1}`).join(', ')}) as r`;

    await db.exec(`select set_config('request.jwt.claim.sub', '${user.id}', false); set role authenticated`);
    try {
      const { rows } = await db.query(callSql, args);
      return makeJsonResponse(200, rows[0].r);
    } catch (pgErr) {
      const status = pgErr.code === '42501' ? 403 : 400;
      return makeJsonResponse(status, { code: pgErr.code, message: pgErr.message });
    } finally {
      await db.exec('reset role');
    }
  }

  return {
    db,
    createUser,
    fetchImpl,
    rpcCalls,
    injectFailure: (spec) => nextFailures.push(spec),
    admin: async (sql, args = []) => (await db.query(sql, args)).rows,
  };
}

function createFakeTimerApi() {
  let seq = 1;
  const intervals = new Map();
  const timeouts = new Map();
  return {
    intervals,
    timeouts,
    setInterval(fn, ms) {
      const id = seq++;
      intervals.set(id, { fn, ms });
      return id;
    },
    clearInterval(id) {
      intervals.delete(id);
    },
    setTimeout(fn, ms) {
      const id = seq++;
      timeouts.set(id, { fn, ms });
      return id;
    },
    clearTimeout(id) {
      timeouts.delete(id);
    },
    async runIntervalsOnce() {
      for (const entry of [...intervals.values()]) {
        await entry.fn();
      }
    },
  };
}

async function createLinkedSyncClient(harness, email, password, { profileId = null, profileName = 'Principal', deviceLabel = 'Ouvira Web' } = {}) {
  const client = new OuviraSyncClient({
    config: { supabaseUrl: TEST_BASE_URL, supabaseAnonKey: TEST_ANON_KEY },
    fetchImpl: harness.fetchImpl,
    sessionStore: createMemoryStorage(),
  });
  await client.signInWithPassword(email, password);
  const reg = await client.registerDevice({ profileId, profileName, deviceLabel });
  return { syncClient: client, profileId: reg.profile.id, deviceId: reg.device };
}

test('Contrato e privacidade: sanitização de estado e validação estrita de comandos', () => {
  assert.equal(sanitizeRemoteText('AC/DC — Back in Black'), 'AC/DC — Back in Black');
  assert.equal(sanitizeRemoteText('fulano@exemplo.com'), '');
  assert.equal(sanitizeRemoteText('https://drive.google.com/file/d/1'), '');
  assert.equal(sanitizeRemoteText('/storage/emulated/0/Music/faixa.mp3'), '');
  assert.equal(sanitizeRemoteText('C:\\Users\\ana\\faixa.mp3'), '');
  assert.equal(sanitizeRemoteText('Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura'), '');
  assert.equal(sanitizeRemoteText('sb_secret_vazado_999'), '');

  const state = buildCloudPlaybackState({
    playing: true,
    title: 'Aurora em Lilás',
    artist: 'https://vaza.exemplo.com/a',
    album: 'Disco 1',
    positionMs: 12345.6,
    durationMs: 180000,
    volume: 0.75,
    shuffle: true,
    repeat: 'all',
    queueSize: 3,
    currentIndex: 1,
  });
  assert.equal(state.artist, '');
  assert.equal(state.volumePct, 75);
  assert.equal(state.repeat, 2);
  assert.equal(validateCloudPlaybackState(state).ok, true);

  assert.equal(validateCloudPlaybackState({ ...state, songId: 'local_1' }).ok, false);
  assert.equal(validateCloudPlaybackState({ ...state, queueSize: 0, currentIndex: 0 }).ok, false);

  assert.deepEqual(normalizeCloudCommandInput('set_volume', { volume: 0.42 }), {
    type: 'set_volume',
    payload: { volumePct: 42 },
  });
  assert.deepEqual(normalizeCloudCommandInput('set_repeat', { mode: 'one' }), {
    type: 'set_repeat',
    payload: { mode: 1 },
  });
  assert.equal(validateCloudCommandPayload('play', {}).ok, true);
  assert.equal(validateCloudCommandPayload('play', { extra: 1 }).ok, false);
  assert.equal(validateCloudCommandPayload('seek', { positionMs: 5000 }).ok, true);
  assert.equal(validateCloudCommandPayload('seek', { positionMs: -1 }).ok, false);
  assert.equal(validateCloudCommandPayload('set_volume', { volumePct: 101 }).ok, false);
  assert.equal(validateCloudCommandPayload('set_repeat', { mode: 3 }).ok, false);
});

test('E2E PGlite + Web/Android: opt-in voluntário, polling só em 1º plano, comandos idempotentes, expiração, isolamento e revogação', async () => {
  const harness = await createPgliteSupabaseHarness();
  await harness.createUser('ana@piloto.invalid', 'senha-ana-123');
  await harness.createUser('bia@piloto.invalid', 'senha-bia-123');

  const webLink = await createLinkedSyncClient(harness, 'ana@piloto.invalid', 'senha-ana-123', {
    profileName: 'Principal',
    deviceLabel: 'Ouvira Web',
  });
  const androidLink = await createLinkedSyncClient(harness, 'ana@piloto.invalid', 'senha-ana-123', {
    profileId: webLink.profileId,
    deviceLabel: 'Ouvira Android',
  });
  const biaLink = await createLinkedSyncClient(harness, 'bia@piloto.invalid', 'senha-bia-123', {
    profileName: 'Bia',
    deviceLabel: 'Celular Bia',
  });

  await assert.rejects(webLink.syncClient.callLinkedRpc('push', {}), { code: 'INVALID_RPC_NAME' });
  let webForeground = true;
  const webTimers = createFakeTimerApi();
  let webPlayer = {
    playing: false,
    playbackStatus: 'paused',
    title: 'Aurora em Lilás',
    artist: 'Sintetizador Ouvira',
    album: 'Estúdio Local',
    positionMs: 5000,
    durationMs: 180000,
    volumePct: 80,
    shuffle: false,
    repeat: 0,
    queueSize: 4,
    currentIndex: 0,
  };
  const executedOnWeb = [];

  const webRemote = new OuviraCloudRemoteClient({
    syncClient: webLink.syncClient,
    platform: 'web',
    isForegroundFn: () => webForeground,
    timerApi: webTimers,
    getPlaybackState: () => webPlayer,
    onExecuteCommand: async (cmd) => {
      executedOnWeb.push(cmd);
      if (cmd.type === 'play') {
        webPlayer = { ...webPlayer, playing: false, playbackStatus: 'awaiting_interaction' };
        return { status: 'awaiting_interaction', message: 'Libere o áudio nesta aba.' };
      }
      if (cmd.type === 'set_volume') {
        webPlayer = { ...webPlayer, volumePct: cmd.payload.volumePct };
        return { status: 'executed', message: `Volume ${cmd.payload.volumePct}%` };
      }
      if (cmd.type === 'next') {
        webPlayer = { ...webPlayer, currentIndex: 1, title: 'Modo Viagem Offline', playing: true, playbackStatus: 'playing' };
        return { status: 'executed', message: 'Avançado' };
      }
      return { status: 'executed', message: 'Ok' };
    },
  });

  const androidTimers = createFakeTimerApi();
  let androidPlayer = {
    playing: true,
    playbackStatus: 'playing',
    title: 'Estrada Offline',
    artist: 'Ouvira',
    album: 'Viagem',
    positionMs: 10000,
    durationMs: 200000,
    volumePct: 90,
    shuffle: false,
    repeat: 0,
    queueSize: 3,
    currentIndex: 0,
  };
  const androidRemote = new OuviraCloudRemoteClient({
    syncClient: androidLink.syncClient,
    platform: 'android',
    timerApi: androidTimers,
    getPlaybackState: () => androidPlayer,
    onExecuteCommand: async (cmd) => {
      if (cmd.type === 'seek') androidPlayer = { ...androidPlayer, positionMs: cmd.payload.positionMs };
      if (cmd.type === 'set_shuffle') androidPlayer = { ...androidPlayer, shuffle: cmd.payload.enabled };
      if (cmd.type === 'set_repeat') androidPlayer = { ...androidPlayer, repeat: cmd.payload.mode };
      return { status: 'executed', message: 'Aplicado no Android' };
    },
  });

  const biaRemote = new OuviraCloudRemoteClient({
    syncClient: biaLink.syncClient,
    platform: 'android',
    timerApi: createFakeTimerApi(),
  });

  // 1. Começa desligado por padrão (opt-in voluntário) e sem timers rodando.
  assert.equal(webRemote.getPublicSnapshot().protocolVersion, CLOUD_CONNECT_PROTOCOL_VERSION);
  assert.equal(webRemote.hostEnabled, false);
  assert.equal(webTimers.intervals.size, 0);
  await assert.rejects(() => androidRemote.sendCommand(webLink.deviceId, 'play'));

  // 2. Web ativa opt-in -> timers em 1º plano ligam; ocultar aba pausa timers imediatamente.
  await webRemote.setHostEnabled(true);
  assert.equal(webRemote.hostEnabled, true);
  assert.equal(webTimers.intervals.size, 2); // hostPoll + heartbeat

  webForeground = false;
  webRemote.handleVisibilityChange();
  assert.equal(webTimers.intervals.size, 0); // zero polling em background!

  webForeground = true;
  webRemote.handleVisibilityChange();
  assert.equal(webTimers.intervals.size, 2);

  // 3. Android lista aparelhos e controla Web (awaiting_interaction + volume)
  const listed = await androidRemote.refreshDevices();
  const webRow = listed.devices.find((d) => d.id === webLink.deviceId);
  assert.equal(webRow.online, true);
  assert.equal(webRow.state.title, 'Aurora em Lilás');

  // Outra conta (Bia) não vê nem controla aparelho de Ana.
  const biaDevices = await biaRemote.refreshDevices();
  assert.equal(biaDevices.devices.some((d) => d.id === webLink.deviceId), false);
  await assert.rejects(() => biaRemote.sendCommand(webLink.deviceId, 'play'));

  const playSent = await androidRemote.sendCommand(webLink.deviceId, 'play');
  assert.equal(playSent.deduplicated, false);
  await webRemote.pollHostCommands();
  assert.equal(executedOnWeb.length, 1);

  const playReceipt = await androidRemote.checkCommandStatus(playSent.command.id);
  assert.equal(playReceipt.command.status, 'awaiting_interaction');

  // 4. Reenvio idempotente após falha transitória de rede usa exatamente o mesmo commandId e não duplica execução.
  const nextCmdId = crypto.randomUUID();
  harness.injectFailure({ rpcName: 'ouvira_connect_send', networkError: true, message: 'Timeout simulado' });
  await assert.rejects(() => androidRemote.sendCommand(webLink.deviceId, 'next', {}, { commandId: nextCmdId }));
  const failedEntry = androidRemote.getPublicSnapshot().sentCommands.find((c) => c.id === nextCmdId);
  assert.equal(failedEntry.retryable, true);

  const firstOk = await androidRemote.retrySentCommand(nextCmdId);
  const dupOk = await androidRemote.retrySentCommand(nextCmdId);
  assert.equal(firstOk.deduplicated, false);
  assert.equal(dupOk.deduplicated, true);
  await webRemote.pollHostCommands();
  assert.equal(executedOnWeb.filter((c) => c.id === nextCmdId).length, 1);
  assert.equal(webPlayer.currentIndex, 1);

  // 5. Web controla Android (seek, shuffle, repeat)
  await androidRemote.setHostEnabled(true);
  await webRemote.sendCommand(androidLink.deviceId, 'seek', { positionMs: 64000 });
  await webRemote.sendCommand(androidLink.deviceId, 'set_shuffle', { enabled: true });
  await webRemote.sendCommand(androidLink.deviceId, 'set_repeat', { mode: 'all' });
  await androidRemote.pollHostCommands();
  assert.equal(androidPlayer.positionMs, 64000);
  assert.equal(androidPlayer.shuffle, true);
  assert.equal(androidPlayer.repeat, 2);

  // 6. Comando expirado não é executado pelo host.
  const expCmd = await androidRemote.sendCommand(webLink.deviceId, 'set_volume', { volumePct: 15 });
  await harness.admin(
    `update ouvira.connect_commands set created_at = clock_timestamp() - interval '2 minutes', expires_at = clock_timestamp() - interval '1 second' where id = $1`,
    [expCmd.command.id],
  );
  await webRemote.pollHostCommands();
  assert.equal(webPlayer.volumePct, 80); // não mudou!
  assert.equal((await androidRemote.checkCommandStatus(expCmd.command.id)).command.status, 'expired');

  // 7. Revogação do Android pelo Web encerra presença e bloqueia chamadas futuras do Android.
  let androidRevokedMsg = '';
  androidRemote._onRevoked = (msg) => { androidRevokedMsg = msg; };
  const rev = await webRemote.revokeDevice(androidLink.deviceId);
  assert.equal(rev.revoked, true);
  assert.equal(rev.selfRevoked, false);

  await assert.rejects(() => androidRemote.refreshDevices());
  assert.ok(androidRevokedMsg.length > 0);
  assert.equal(androidRemote.hostEnabled, false);
  assert.equal(androidTimers.intervals.size, 0);

  // 8. Desativar opt-in no Web limpa timers e marca offline.
  await webRemote.setHostEnabled(false);
  assert.equal(webRemote.hostEnabled, false);
  assert.equal(webTimers.intervals.size, 0);

  webRemote.dispose();
  androidRemote.dispose();
  biaRemote.dispose();
});

test('Circuit breaker pausa polling após falhas repetidas e UI Web preserva controle LAN + modo local', async () => {
  const harness = await createPgliteSupabaseHarness();
  await harness.createUser('carol@piloto.invalid', 'senha-carol-123');
  const link = await createLinkedSyncClient(harness, 'carol@piloto.invalid', 'senha-carol-123');
  const timers = createFakeTimerApi();
  let lastErr = '';

  const remote = new OuviraCloudRemoteClient({
    syncClient: link.syncClient,
    timerApi: timers,
    maxConsecutiveErrors: 2,
    onError: (m) => { lastErr = m; },
  });
  await remote.setHostEnabled(true);
  assert.equal(timers.intervals.size, 2);

  harness.injectFailure({ rpcName: 'ouvira_connect_poll', status: 503 });
  await remote.pollHostCommands();
  assert.equal(remote.hostEnabled, true);

  harness.injectFailure({ rpcName: 'ouvira_connect_poll', status: 503 });
  await remote.pollHostCommands();
  assert.equal(remote.hostEnabled, false);
  assert.equal(timers.intervals.size, 0);
  assert.match(lastErr, /pausado/i);

  // Verifica que clients/web/src/app.mjs preservou LAN Connect e ligou o Connect Remoto pela Conta.
  const appSource = await fs.readFile(path.join(WEB_DIR, 'src', 'app.mjs'), 'utf8');
  assert.match(appSource, /ConnectHostClient/);
  assert.match(appSource, /ConnectRemoteClient/);
  assert.match(appSource, /OuviraCloudRemoteClient/);
  assert.match(appSource, /visibilitychange/);
  assert.match(appSource, /btn-gen-pair/);
  assert.match(appSource, /btn-cloud-toggle-host/);
  remote.dispose();
});
