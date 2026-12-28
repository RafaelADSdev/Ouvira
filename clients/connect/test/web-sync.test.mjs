/**
 * Testes automatizados (Node + HTTP simulado + dados fictícios) da conta Supabase
 * e sincronização de filas pessoais do Player Web (piloto Ouvira 0.2.1 · docs/sync-v1.md).
 *
 * Sem VPS, sem portas abertas, sem credenciais reais e sem chamadas de rede externas.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import crypto from 'node:crypto';

import { QueueEngine } from '../../web/src/logic.mjs';
import {
  WEB_VERSION,
  applyConfirmedQueueRecovery,
  buildQueueDocumentFromEngine,
  classifySupabasePublicKey,
  computeEffectiveAuthCapabilities,
  isLikelyServiceRoleKey,
  isUuid,
  parseGoTrueSettings,
  planQueueRecovery,
  redactSecrets,
  repeatFromMedia3,
  repeatToMedia3,
  validateQueueDocument,
  validateSyncConfig,
} from '../../web/src/sync-contract.mjs';
import {
  OuviraSyncClient,
  createMemoryStorage,
  createPkcePair,
  loadTrustedSyncConfig,
} from '../../web/src/sync-client.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

const TEST_BASE_URL = 'https://sync-piloto-ficticio.example.invalid';
const TEST_ANON_KEY = 'sb_publishable_ficticia_ouvira_teste_0123456789';
const TEST_REDIRECT = 'http://127.0.0.1:47821/';

function makeFakeJwt(payloadObj) {
  const encode = (obj) => Buffer.from(JSON.stringify(obj)).toString('base64url');
  return `${encode({ alg: 'HS256', typ: 'JWT' })}.${encode(payloadObj)}.assinatura_ficticia_teste`;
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

/**
 * Simulador fiel em memória do Supabase Auth + PostgREST RPC (docs/sync-v1.md).
 * Não abre sockets nem acessa internet.
 */
function createMockSupabaseServer({ pageSize = 2 } = {}) {
  const userId = '11111111-1111-4111-8111-111111111111';
  const userEmail = 'teste.ficticio@exemplo.invalid';
  let tokenSeq = 0;
  let activeAccessToken = '';
  let activeRefreshToken = '';
  const revokedTokens = new Set();
  const pkceCodes = new Map(); // auth_code -> code_challenge

  const profiles = new Map([
    ['22222222-2222-4222-8222-222222222222', { id: '22222222-2222-4222-8222-222222222222', name: 'Principal' }],
  ]);
  const devicesByProfile = new Map(); // profileId -> Map(deviceId -> { id, label, revoked })
  const docsByProfile = new Map();    // profileId -> Map(docId -> { id, version, seq, deleted, body })
  const opsByProfile = new Map();     // profileId -> Map(opId -> { payloadKey, response })
  const seqByProfile = new Map();     // profileId -> int

  const calls = [];
  const nextFailures = []; // [{ matchRpc, status, message, networkError }]

  function issueSession(expiresIn = 3600) {
    tokenSeq += 1;
    activeAccessToken = makeFakeJwt({ sub: userId, role: 'authenticated', seq: tokenSeq });
    activeRefreshToken = `rt_ficticio_${tokenSeq}_${crypto.randomUUID()}`;
    return {
      access_token: activeAccessToken,
      refresh_token: activeRefreshToken,
      expires_in: expiresIn,
      token_type: 'bearer',
      user: { id: userId, email: userEmail },
    };
  }

  function ensureProfileMaps(profileId) {
    if (!devicesByProfile.has(profileId)) devicesByProfile.set(profileId, new Map());
    if (!docsByProfile.has(profileId)) docsByProfile.set(profileId, new Map());
    if (!opsByProfile.has(profileId)) opsByProfile.set(profileId, new Map());
    if (!seqByProfile.has(profileId)) seqByProfile.set(profileId, 0);
  }

  function nextSeq(profileId) {
    const next = (seqByProfile.get(profileId) || 0) + 1;
    seqByProfile.set(profileId, next);
    return next;
  }

  function injectRemoteDocument(profileId, { id, body, deleted = false }) {
    ensureProfileMaps(profileId);
    const docs = docsByProfile.get(profileId);
    const existing = docs.get(id);
    const version = existing ? existing.version + 1 : 1;
    const seq = nextSeq(profileId);
    const doc = { id, version, seq, deleted, body: deleted ? null : body };
    docs.set(id, doc);
    return doc;
  }

  function registerPkceCode(codeChallenge) {
    const code = `pkce_code_${crypto.randomUUID()}`;
    pkceCodes.set(code, codeChallenge);
    return code;
  }

  async function fetchImpl(url, init = {}) {
    const parsed = new URL(url);
    const headers = Object.fromEntries(
      Object.entries(init.headers || {}).map(([k, v]) => [k.toLowerCase(), v]),
    );
    const body = init.body ? JSON.parse(init.body) : null;
    calls.push({ method: init.method || 'GET', path: parsed.pathname + parsed.search, headers, body });

    if (headers.apikey !== TEST_ANON_KEY) {
      return makeJsonResponse(401, { message: 'Chave apikey inválida.' });
    }

    // ===== Auth =====
    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'password') {
      if (body?.email === userEmail && body?.password === 'senha-piloto-123') {
        return makeJsonResponse(200, issueSession());
      }
      return makeJsonResponse(400, { error_description: 'Credenciais inválidas.' });
    }

    if (parsed.pathname === '/auth/v1/signup') {
      return makeJsonResponse(200, { user: { id: userId, email: body?.email || userEmail } });
    }

    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'pkce') {
      const expectedChallenge = pkceCodes.get(body?.auth_code);
      pkceCodes.delete(body?.auth_code);
      if (!expectedChallenge || !body?.code_verifier) {
        return makeJsonResponse(400, { error_description: 'Código PKCE inválido ou expirado.' });
      }
      const computed = crypto.createHash('sha256').update(body.code_verifier).digest('base64url');
      if (computed !== expectedChallenge) {
        return makeJsonResponse(400, { error_description: 'code_verifier PKCE não corresponde ao desafio.' });
      }
      return makeJsonResponse(200, issueSession());
    }

    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'refresh_token') {
      if (body?.refresh_token && body.refresh_token === activeRefreshToken) {
        return makeJsonResponse(200, issueSession());
      }
      return makeJsonResponse(401, { error_description: 'Refresh token inválido.' });
    }

    if (parsed.pathname === '/auth/v1/logout') {
      const token = (headers.authorization || '').replace(/^Bearer\s+/i, '');
      if (token) revokedTokens.add(token);
      activeAccessToken = '';
      activeRefreshToken = '';
      return makeJsonResponse(204, null);
    }

    // ===== RPC =====
    const rpcMatch = parsed.pathname.match(/^\/rest\/v1\/rpc\/([a-z0-9_]+)$/);
    if (!rpcMatch) {
      return makeJsonResponse(404, { message: 'Endpoint não encontrado.' });
    }
    const rpcName = rpcMatch[1];

    // Falha injetada para testar reenvio seguro
    const failureIdx = nextFailures.findIndex((f) => !f.matchRpc || f.matchRpc === rpcName);
    if (failureIdx >= 0) {
      const fail = nextFailures.splice(failureIdx, 1)[0];
      if (fail.networkError) {
        throw new Error(fail.message || 'Falha de rede simulada');
      }
      return makeJsonResponse(fail.status || 503, { message: fail.message || 'Serviço temporariamente indisponível.' });
    }

    assert.equal(headers['content-type'], 'application/json');
    const bearer = (headers.authorization || '').replace(/^Bearer\s+/i, '');
    if (!bearer || bearer !== activeAccessToken || revokedTokens.has(bearer)) {
      return makeJsonResponse(401, { message: 'Sessão inválida ou expirada.' });
    }

    if (rpcName === 'ouvira_profiles') {
      assert.deepEqual(body, {});
      return makeJsonResponse(200, { profiles: [...profiles.values()] });
    }

    if (rpcName === 'ouvira_register') {
      const { p_name, p_profile, p_device, p_label } = body;
      if (!isUuid(p_device)) return makeJsonResponse(400, { message: 'UUID de dispositivo inválido.' });
      let profile;
      if (p_profile === null) {
        const id = crypto.randomUUID();
        profile = { id, name: String(p_name || 'Principal').trim() };
        profiles.set(id, profile);
      } else {
        profile = profiles.get(p_profile);
        if (!profile) return makeJsonResponse(404, { message: 'Perfil não encontrado.' });
      }
      ensureProfileMaps(profile.id);
      const devs = devicesByProfile.get(profile.id);
      const existing = devs.get(p_device);
      if (existing) {
        if (existing.revoked) {
          return makeJsonResponse(403, { message: 'Dispositivo revogado não pode ser reativado.' });
        }
        return makeJsonResponse(200, { profile, device: existing.id });
      }
      devs.set(p_device, { id: p_device, label: String(p_label || 'Web'), revoked: false });
      return makeJsonResponse(200, { profile, device: p_device });
    }

    if (rpcName === 'ouvira_devices') {
      const { p_profile } = body;
      if (!profiles.has(p_profile)) return makeJsonResponse(404, { message: 'Perfil não encontrado.' });
      ensureProfileMaps(p_profile);
      return makeJsonResponse(200, { devices: [...devicesByProfile.get(p_profile).values()] });
    }

    if (rpcName === 'ouvira_revoke') {
      const { p_profile, p_device } = body;
      ensureProfileMaps(p_profile);
      const dev = devicesByProfile.get(p_profile).get(p_device);
      if (!dev) return makeJsonResponse(404, { message: 'Dispositivo não encontrado.' });
      dev.revoked = true;
      return makeJsonResponse(200, { revoked: true });
    }

    if (rpcName === 'ouvira_pull') {
      const { p_profile, p_device, p_after } = body;
      ensureProfileMaps(p_profile);
      const dev = devicesByProfile.get(p_profile).get(p_device);
      if (!dev || dev.revoked) {
        return makeJsonResponse(403, { message: 'Dispositivo revogado ou inativo.' });
      }
      const changed = [...docsByProfile.get(p_profile).values()]
        .filter((d) => d.seq > p_after)
        .sort((a, b) => a.seq - b.seq);
      const slice = changed.slice(0, pageSize);
      const more = changed.length > pageSize;
      const cursor = slice.length > 0 ? slice[slice.length - 1].seq : Math.max(p_after, seqByProfile.get(p_profile) || 0);
      return makeJsonResponse(200, { cursor, more, documents: slice });
    }

    if (rpcName === 'ouvira_push') {
      const { p_profile, p_device, p_op, p_id, p_base, p_body, p_deleted } = body;
      ensureProfileMaps(p_profile);
      const dev = devicesByProfile.get(p_profile).get(p_device);
      if (!dev || dev.revoked) {
        return makeJsonResponse(403, { message: 'Dispositivo revogado ou inativo.' });
      }
      const ops = opsByProfile.get(p_profile);
      const payloadKey = JSON.stringify({ p_id, p_base, p_body, p_deleted });
      if (ops.has(p_op)) {
        const prev = ops.get(p_op);
        if (prev.payloadKey !== payloadKey) {
          return makeJsonResponse(409, { message: 'Reuso de p_op com conteúdo diferente rejeitado.' });
        }
        return makeJsonResponse(200, prev.response);
      }

      const docs = docsByProfile.get(p_profile);
      const existing = docs.get(p_id) || null;
      const currentVersion = existing ? existing.version : 0;
      if (p_base !== currentVersion) {
        const response = { status: 'conflict', document: existing };
        ops.set(p_op, { payloadKey, response });
        return makeJsonResponse(200, response);
      }

      if (p_deleted && p_body !== null) {
        return makeJsonResponse(400, { message: 'Tombstone exige p_body null.' });
      }

      const seq = nextSeq(p_profile);
      const doc = {
        id: p_id,
        version: currentVersion + 1,
        seq,
        deleted: Boolean(p_deleted),
        body: p_deleted ? null : p_body,
      };
      docs.set(p_id, doc);
      const response = { status: 'applied', document: doc };
      ops.set(p_op, { payloadKey, response });
      return makeJsonResponse(200, response);
    }

    return makeJsonResponse(404, { message: `RPC desconhecida: ${rpcName}` });
  }

  return {
    userId,
    userEmail,
    calls,
    nextFailures,
    fetchImpl,
    injectRemoteDocument,
    registerPkceCode,
    expireAccessToken() {
      activeAccessToken = 'token_expirado_ficticio';
    },
    getSeq(profileId) {
      return seqByProfile.get(profileId) || 0;
    },
  };
}

function makeSampleLibrary() {
  return [
    {
      recordingId: 'rec_aurora',
      sourceRefId: 'web-local:rec_aurora',
      title: 'Aurora em Lilás',
      artist: 'Sintetizador Ouvira',
      album: 'Pasta Local Viagem',
      durationMs: 180_000,
      available: true,
    },
    {
      recordingId: 'rec_estrada',
      sourceRefId: 'web-local:rec_estrada',
      title: 'Coração na Estrada',
      artist: 'Caio Serra',
      album: 'Verão',
      durationMs: 215_000,
      available: true,
    },
    {
      recordingId: 'rec_mar_1',
      sourceRefId: 'web-local:rec_mar_1',
      title: 'Brisa do Mar',
      artist: 'Lina',
      album: 'Acústico',
      durationMs: 190_000,
      available: true,
    },
    {
      recordingId: 'rec_mar_2',
      sourceRefId: 'web-local:rec_mar_2',
      title: 'Brisa do Mar',
      artist: 'Lina',
      album: 'Ao Vivo',
      durationMs: 191_000,
      available: true,
    },
  ];
}

// ============================================================================
// 1. Configuração modelo local, modo visitante offline e bloqueio de segredos
// ============================================================================

test('Configuração modelo clients/web/sync-config.json vem vazia, desativada, sem chaves reais e sem Apple', async () => {
  const raw = await fs.readFile(path.join(WEB_DIR, 'sync-config.json'), 'utf8');
  const parsed = JSON.parse(raw);

  assert.equal(parsed.supabaseUrl, '');
  assert.equal(parsed.supabaseAnonKey, '');
  assert.equal(parsed.redirectUrl, '');
  assert.equal('serviceRoleKey' in parsed, false);
  assert.equal('service_role' in parsed, false);
  assert.equal('apple' in (parsed.providers || {}), false);

  const validated = validateSyncConfig(parsed);
  assert.equal(validated.enabled, false);
  assert.equal(validated.reason, 'not_configured');

  // Modo visitante offline: zero chamadas HTTP
  let fetchCalled = 0;
  const client = new OuviraSyncClient({
    config: parsed,
    sessionStore: createMemoryStorage(),
    fetchImpl: async () => {
      fetchCalled += 1;
      throw new Error('Não deve chamar rede sem configuração');
    },
  });
  assert.equal(client.isConfigured, false);
  assert.equal(client.isAuthenticated, false);
  assert.equal(client.isLinked, false);
  await assert.rejects(() => client.listProfiles(), /Sincronização desativada/);
  assert.equal(fetchCalled, 0);

  // loadTrustedSyncConfig lê o arquivo com segurança e permanece desativado
  const loaded = await loadTrustedSyncConfig({
    url: '/sync-config.json',
    fetchImpl: async () => makeJsonResponse(200, parsed),
  });
  assert.equal(loaded.enabled, false);
});

test('Validação de configuração exige HTTPS, bloqueia service_role e oculta Apple', () => {
  const insecure = validateSyncConfig({
    supabaseUrl: 'http://servidor-inseguro.example.invalid',
    supabaseAnonKey: TEST_ANON_KEY,
  });
  assert.equal(insecure.enabled, false);
  assert.equal(insecure.reason, 'insecure_url');

  const secretPrefix = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: 'sb_secret_chave_privilegiada_nunca_permitida',
  });
  assert.equal(secretPrefix.enabled, false);
  assert.equal(secretPrefix.reason, 'forbidden_service_role');

  const serviceRoleJwt = makeFakeJwt({ role: 'service_role', iss: 'supabase' });
  assert.equal(isLikelyServiceRoleKey(serviceRoleJwt), true);
  const jwtBlocked = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: serviceRoleJwt,
  });
  assert.equal(jwtBlocked.enabled, false);
  assert.equal(jwtBlocked.reason, 'forbidden_service_role');

  const extraSecretField = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: TEST_ANON_KEY,
    serviceRoleKey: 'nao_permitido',
  });
  assert.equal(extraSecretField.enabled, false);
  assert.equal(extraSecretField.reason, 'forbidden_secret');

  // Mesmo se alguém passar apple: true, o cliente nunca expõe Apple
  const valid = validateSyncConfig({
    supabaseUrl: `${TEST_BASE_URL}/`,
    supabaseAnonKey: TEST_ANON_KEY,
    providers: { email: true, google: true, azure: true, apple: true },
  });
  assert.equal(valid.enabled, true);
  assert.equal(valid.supabaseUrl, TEST_BASE_URL);
  assert.deepEqual(valid.providers, { email: true, google: true, azure: true });
});

// ============================================================================
// 2. Contrato estrito do documento de fila (docs/sync-v1.md) e privacidade
// ============================================================================

test('Documento de fila valida formato exato, repetições A-B-A, Media3 repeat e bloqueia vazamentos', () => {
  assert.equal(repeatToMedia3('off'), 0);
  assert.equal(repeatToMedia3('one'), 1);
  assert.equal(repeatToMedia3('all'), 2);
  assert.equal(repeatFromMedia3(0), 'off');
  assert.equal(repeatFromMedia3(1), 'one');
  assert.equal(repeatFromMedia3(2), 'all');

  const lib = makeSampleLibrary();
  const q = new QueueEngine();
  q.setQueue([lib[0], lib[1], lib[0]], 2);
  q.positionMs = 45_000;
  q.setShuffle(true);
  q.setRepeat('one');

  const built = buildQueueDocumentFromEngine(q, { name: 'Viagem' });
  assert.equal(built.ok, true);
  assert.deepEqual(Object.keys(built.document).sort(), ['current', 'items', 'kind', 'name', 'positionMs', 'repeat', 'shuffle']);
  assert.equal(built.document.kind, 'queue');
  assert.equal(built.document.name, 'Viagem');
  assert.equal(built.document.items.length, 3);
  assert.equal(built.document.current, 2);
  assert.equal(built.document.positionMs, 45_000);
  assert.equal(built.document.shuffle, true);
  assert.equal(built.document.repeat, 1);

  // Repetições A, B, A têm UUIDs distintos e zero campos extras (sem recordingId/sourceRefId)
  assert.equal(isUuid(built.document.items[0].id), true);
  assert.equal(isUuid(built.document.items[2].id), true);
  assert.notEqual(built.document.items[0].id, built.document.items[2].id);
  for (const item of built.document.items) {
    assert.deepEqual(Object.keys(item).sort(), ['album', 'artist', 'durationMs', 'id', 'title']);
  }

  // Rejeita campos extras, UUID duplicado, e-mail, URI, caminho local e limites inválidos
  const withExtra = { ...built.document, source: 'drive' };
  assert.equal(validateQueueDocument(withExtra).ok, false);

  const itemExtra = {
    ...built.document,
    items: [{ ...built.document.items[0], recordingId: 'rec_1' }],
    current: 0,
  };
  assert.equal(validateQueueDocument(itemExtra).ok, false);

  const dupUuid = {
    ...built.document,
    items: [
      built.document.items[0],
      { ...built.document.items[1], id: built.document.items[0].id },
    ],
    current: 0,
  };
  assert.equal(validateQueueDocument(dupUuid).ok, false);

  const withEmail = { ...built.document, name: 'Fila de pessoa@exemplo.com' };
  assert.equal(validateQueueDocument(withEmail).ok, false);

  const withUri = {
    ...built.document,
    items: [{ ...built.document.items[0], album: 'https://drive.google.com/privado' }],
    current: 0,
  };
  assert.equal(validateQueueDocument(withUri).ok, false);

  const withWinPath = {
    ...built.document,
    items: [{ ...built.document.items[0], title: 'C:\\Users\\Rafael\\Musica.mp3' }],
    current: 0,
  };
  assert.equal(validateQueueDocument(withWinPath).ok, false);

  const withPosixPath = {
    ...built.document,
    items: [{ ...built.document.items[0], artist: '/storage/emulated/0/Music' }],
    current: 0,
  };
  assert.equal(validateQueueDocument(withPosixPath).ok, false);

  const badRepeat = { ...built.document, repeat: 3 };
  assert.equal(validateQueueDocument(badRepeat).ok, false);

  const badMs = { ...built.document, positionMs: 604_800_001 };
  assert.equal(validateQueueDocument(badMs).ok, false);
});

// ============================================================================
// 3. Autenticação (E-mail, Google/Microsoft PKCE, Refresh e Logout sem vazamentos)
// ============================================================================

test('Auth: e-mail/senha, PKCE Google e Microsoft (Apple bloqueada), limpeza de URL e logout sem vazamento de tokens', async () => {
  const srv = createMockSupabaseServer();
  const store = createMemoryStorage();
  const client = new OuviraSyncClient({
    config: { supabaseUrl: TEST_BASE_URL, supabaseAnonKey: TEST_ANON_KEY, redirectUrl: TEST_REDIRECT },
    fetchImpl: srv.fetchImpl,
    sessionStore: store,
  });

  // Apple explicitamente bloqueada
  await assert.rejects(() => client.beginOAuthPkce('apple'), /Provedor OAuth não permitido/);

  // PKCE Google: gera desafio S256 sem expor code_verifier na URL
  await client.beginOAuthPkce('google');
  const wrongReturn = await client.completeOAuthPkceCallback(TEST_REDIRECT + '?attempt=wrong&code=fixture');
  assert.equal(wrongReturn.ok, false);
  assert.equal(client.isAuthenticated, false);
  const googleStart = await client.beginOAuthPkce('google');
  const gUrl = new URL(googleStart.authorizeUrl);
  assert.equal(gUrl.origin, TEST_BASE_URL);
  assert.equal(gUrl.pathname, '/auth/v1/authorize');
  assert.equal(gUrl.searchParams.get('provider'), 'google');
  assert.equal(gUrl.searchParams.get('code_challenge_method'), 's256');
  const challenge = gUrl.searchParams.get('code_challenge');
  assert.ok(challenge && challenge.length >= 43);
  assert.equal(gUrl.href.includes('code_verifier'), false);

  // Callback PKCE troca código, remove ?code= da URL imediatamente e apaga verifier
  const code = srv.registerPkceCode(challenge);
  let replacedUrl = null;
  const target = new URL(gUrl.searchParams.get('redirect_to'));
  assert.ok(target.searchParams.get('attempt'));
  target.searchParams.set('code', code);
  const cb = await client.completeOAuthPkceCallback(
    target.href,
    { replaceUrlFn: (u) => { replacedUrl = u; } },
  );
  assert.equal(cb.handled, true);
  assert.equal(cb.ok, true);
  assert.equal(replacedUrl, '/');
  assert.equal(client.isAuthenticated, true);
  assert.equal(store.getItem('ouvira.web.sync.pkce.v1'), null);

  // Snapshot público nunca expõe tokens nem anonKey
  const pubJson = JSON.stringify(client.getPublicSnapshot());
  assert.equal(pubJson.includes('accessToken'), false);
  assert.equal(pubJson.includes('refreshToken'), false);
  assert.equal(pubJson.includes(TEST_ANON_KEY), false);

  const reopened = new OuviraSyncClient({config:null, sessionStore:store, fetchImpl:srv.fetchImpl});
  reopened.setConfig({supabaseUrl:TEST_BASE_URL,supabaseAnonKey:TEST_ANON_KEY});
  assert.equal(reopened.isAuthenticated, true);
  const other = new OuviraSyncClient({config:{supabaseUrl:'https://other.invalid',supabaseAnonKey:TEST_ANON_KEY}, sessionStore:store});
  assert.equal(other.isAuthenticated,false);

  // Logout limpa memória, storage e envia /auth/v1/logout
  await client.logout();
  assert.equal(client.isAuthenticated, false);
  assert.equal(store.keys().length, 0);
  assert.equal(srv.calls.some((c) => c.path === '/auth/v1/logout?scope=local'), true);

  // PKCE Microsoft (azure) também funciona
  const msStart = await client.beginOAuthPkce('azure');
  const msUrl = new URL(msStart.authorizeUrl);
  assert.equal(msUrl.searchParams.get('provider'), 'azure');
  assert.equal(msUrl.searchParams.get('scopes'), 'email');

  // Fluxo implícito (#access_token=...) é rejeitado e limpo da URL
  let cleanedImplicit = null;
  const implicitRes = await client.completeOAuthPkceCallback(
    'http://127.0.0.1:47821/#access_token=segredo_url&refresh_token=rf_url',
    { replaceUrlFn: (u) => { cleanedImplicit = u; } },
  );
  assert.equal(implicitRes.handled, true);
  assert.equal(implicitRes.ok, false);
  assert.equal(cleanedImplicit, '/');
  assert.equal(client.isAuthenticated, false);

  // Login por e-mail/senha + refresh automático em 401
  await client.signInWithPassword(srv.userEmail, 'senha-piloto-123');
  assert.equal(client.isAuthenticated, true);
  srv.expireAccessToken();
  const profRes = await client.listProfiles();
  assert.equal(profRes.profiles.length, 1);
  assert.equal(srv.calls.some((c) => c.path === '/auth/v1/token?grant_type=refresh_token'), true);
});

// ============================================================================
// 4. Perfis pessoais, vínculo revogável, pull paginado, push sem adiantar cursor,
//    reenvio seguro de falhas e conflitos sem sobrescrever fila local
// ============================================================================

test('Sincronização completa: perfil, dispositivo revogável, push idempotente, falhas, conflito e cursor monotônico', async () => {
  const srv = createMockSupabaseServer({ pageSize: 2 });
  const client = new OuviraSyncClient({
    config: { supabaseUrl: TEST_BASE_URL, supabaseAnonKey: TEST_ANON_KEY },
    fetchImpl: srv.fetchImpl,
    sessionStore: createMemoryStorage(),
  });

  await client.signInWithPassword(srv.userEmail, 'senha-piloto-123');
  const { profiles } = await client.listProfiles();
  assert.equal(profiles[0].name, 'Principal');

  // Vincula dispositivo com UUID gerado por vínculo
  const reg1 = await client.registerDevice({
    profileId: profiles[0].id,
    profileName: profiles[0].name,
    deviceLabel: 'Ouvira Web Escritório',
  });
  assert.equal(isUuid(reg1.device), true);
  assert.equal(client.isLinked, true);

  // Reenvio idempotente do mesmo dispositivo ativo
  const regSame = await client.registerDevice({
    profileId: profiles[0].id,
    profileName: profiles[0].name,
    deviceLabel: 'Ouvira Web Escritório',
    deviceId: reg1.device,
  });
  assert.equal(regSame.device, reg1.device);

  // Push explícito com falha 503 temporária -> vai para fila de reenvio seguro preservando o MESMO p_op
  const lib = makeSampleLibrary();
  const q = new QueueEngine();
  q.setQueue([lib[0], lib[1], lib[0]], 2);
  q.positionMs = 30_000;
  const built = buildQueueDocumentFromEngine(q, { name: 'Viagem' });
  assert.equal(built.ok, true);

  srv.nextFailures.push({ matchRpc: 'ouvira_push', status: 503, message: 'Indisponível temporariamente' });
  const failedPush = await client.pushQueueDocument({ body: built.document });
  assert.equal(failedPush.status, 'retry_pending');
  assert.equal(client.cursor, 0);
  const pendingOpId = failedPush.opId;
  assert.equal(client.getPublicSnapshot().outbox.length, 1);

  // Reenvio seguro usa exatamente o mesmo p_op e NÃO adianta cursor do pull!
  const retried = await client.retryPendingOp(pendingOpId);
  assert.equal(retried.status, 'applied');
  assert.equal(retried.document.version, 1);
  assert.equal(retried.document.seq, 1);
  assert.equal(client.cursor, 0, 'Push nunca pode adiantar o cursor de pull');
  assert.equal(client.getPublicSnapshot().outbox.length, 0);

  const pushCalls = srv.calls.filter((c) => c.path === '/rest/v1/rpc/ouvira_push');
  assert.equal(pushCalls.length, 2);
  assert.equal(pushCalls[0].body.p_op, pushCalls[1].body.p_op);
  assert.deepEqual(pushCalls[0].body.p_body, pushCalls[1].body.p_body);

  // Proteção local contra reuso de p_op com conteúdo alterado
  srv.nextFailures.push({ matchRpc: 'ouvira_push', networkError: true, message: 'Offline simulado' });
  const failOp2 = await client.pushQueueDocument({
    docId: retried.document.id,
    baseVersion: 1,
    body: { ...built.document, name: 'Viagem v2' },
  });
  assert.equal(failOp2.status, 'retry_pending');
  // Adultera o corpo em memória para confirmar que o cliente bloqueia reuso do mesmo p_op
  client._state.outbox[0].body.name = 'Conteúdo alterado ilegalmente';
  await assert.rejects(() => client.retryPendingOp(failOp2.opId), /Reuso de p_op com conteúdo diferente/);
  client.discardPendingOp(failOp2.opId);

  // Outro dispositivo altera o documento na nuvem -> push local com base antiga gera conflito
  const remoteUpdated = srv.injectRemoteDocument(profiles[0].id, {
    id: retried.document.id,
    body: { ...built.document, name: 'Viagem editada no Android' },
  });
  assert.equal(remoteUpdated.version, 2);

  const conflictRes = await client.pushQueueDocument({
    docId: retried.document.id,
    baseVersion: 1,
    body: { ...built.document, name: 'Viagem editada no Web' },
  });
  assert.equal(conflictRes.status, 'conflict');
  assert.equal(conflictRes.document.version, 2);
  assert.equal(client.cursor, 0, 'Conflito no push não adianta o cursor');
  assert.equal(client.getPublicSnapshot().conflicts.length, 1);
  // A fila local QueueEngine não foi alterada automaticamente
  assert.equal(q.currentIndex, 2);
  assert.equal(q.positionMs, 30_000);

  // Resolução mantendo cópia local cria NOVO p_op com base = 2
  const resolvedKeep = await client.resolveConflictKeepLocal(retried.document.id);
  assert.equal(resolvedKeep.status, 'applied');
  assert.equal(resolvedKeep.document.version, 3);
  assert.equal(client.getPublicSnapshot().conflicts.length, 0);

  // Cria mais 2 documentos remotos + 1 tombstone para testar pull paginado (pageSize = 2)
  const doc2Id = crypto.randomUUID();
  const doc3Id = crypto.randomUUID();
  srv.injectRemoteDocument(profiles[0].id, { id: doc2Id, body: { ...built.document, name: 'Treino' } });
  srv.injectRemoteDocument(profiles[0].id, { id: doc3Id, body: { ...built.document, name: 'Temporária' } });
  srv.injectRemoteDocument(profiles[0].id, { id: doc3Id, body: null, deleted: true });

  const pullRes = await client.pull();
  assert.ok(pullRes.pagesFetched >= 2, 'Pull deve paginar quando more=true');
  assert.equal(pullRes.cursor, srv.getSeq(profiles[0].id));
  assert.equal(pullRes.documents.length, 2, 'Tombstone não aparece nas filas ativas');
  assert.equal(client.getPublicSnapshot().allDocumentsById[doc3Id].deleted, true);

  // Revogação de dispositivo: não permite reativar o mesmo UUID
  const devList = await client.listDevices();
  assert.equal(devList.devices.length, 1);
  const rev = await client.revokeDevice(reg1.device);
  assert.equal(rev.revoked, true);
  assert.equal(rev.selfRevoked, true);
  assert.equal(client.isLinked, false);

  await assert.rejects(
    () => client.registerDevice({ profileId: profiles[0].id, deviceId: reg1.device }),
    /Dispositivo revogado não pode ser reativado/,
  );
  await assert.rejects(() => client.pull(), /Selecione um perfil pessoal e vincule/);

  // Novo vínculo gera um NOVO UUID distinto do revogado
  const reg2 = await client.registerDevice({
    profileId: profiles[0].id,
    profileName: profiles[0].name,
    deviceLabel: 'Ouvira Web Novo Vínculo',
  });
  assert.notEqual(reg2.device, reg1.device);
  assert.equal(client.isLinked, true);
});

// ============================================================================
// 5. Recuperação confirmada com correspondência local, repetições e proteção
//    contra substituição de indisponíveis
// ============================================================================

test('Recuperação confirmada: preserva repetições A-B-A, resolve dúvidas e nunca substitui faixas indisponíveis', () => {
  const lib = makeSampleLibrary();

  // Fila local atual que precisa ficar protegida quando há dúvida ou faixa ausente
  const localQueue = new QueueEngine();
  localQueue.setQueue([lib[1]], 0);
  localQueue.positionMs = 12_000;

  const occ1 = crypto.randomUUID();
  const occ2 = crypto.randomUUID();
  const occ3 = crypto.randomUUID();

  // Caso A: Todas encontradas (incluindo acentos/pasta diferente e repetição A, B, A)
  const remoteMatchedDoc = {
    id: crypto.randomUUID(),
    version: 1,
    seq: 4,
    deleted: false,
    body: {
      kind: 'queue',
      name: 'Estrada A-B-A',
      items: [
        { id: occ1, title: 'Aurora em Lilas', artist: 'Sintetizador Ouvira', album: 'Álbum Android', durationMs: 180_500 },
        { id: occ2, title: 'Coracao na Estrada', artist: 'Caio Serra', album: 'Verão', durationMs: 215_000 },
        { id: occ3, title: 'Aurora em Lilás', artist: 'Sintetizador Ouvira', album: 'Álbum Android', durationMs: 180_000 },
      ],
      current: 2,
      positionMs: 47_500,
      shuffle: true,
      repeat: 1,
    },
  };

  const planOk = planQueueRecovery(remoteMatchedDoc, lib);
  assert.equal(planOk.ok, true);
  assert.equal(planOk.canApply, true);
  assert.equal(planOk.matchedCount, 3);
  assert.equal(planOk.missingCount, 0);
  assert.equal(planOk.ambiguousCount, 0);

  // Sem confirmação explícita: recusa e preserva fila local intacta
  const unconfirmed = applyConfirmedQueueRecovery(localQueue, planOk, { confirmed: false });
  assert.equal(unconfirmed.ok, false);
  assert.equal(unconfirmed.code, 'CONFIRMATION_REQUIRED');
  assert.equal(localQueue.queue.length, 1);
  assert.equal(localQueue.positionMs, 12_000);

  // Com confirmação explícita: salva sessão anterior e aplica A, B, A com UUIDs distintos e estado exato
  const applied = applyConfirmedQueueRecovery(localQueue, planOk, { confirmed: true });
  assert.equal(applied.ok, true);
  assert.equal(localQueue.savedSessions.length, 1);
  assert.equal(localQueue.queue.length, 3);
  assert.equal(localQueue.queue[0].occurrenceId, occ1);
  assert.equal(localQueue.queue[2].occurrenceId, occ3);
  assert.equal(localQueue.currentIndex, 2);
  assert.equal(localQueue.positionMs, 47_500);
  assert.equal(localQueue.shuffle, true);
  assert.equal(localQueue.repeat, 'one');

  // Caso B: Faixa indisponível na biblioteca -> bloqueia substituição e preserva fila atual intacta!
  const remoteMissingDoc = {
    id: crypto.randomUUID(),
    version: 2,
    seq: 5,
    deleted: false,
    body: {
      kind: 'queue',
      name: 'Com Faixa Ausente',
      items: [
        { id: crypto.randomUUID(), title: 'Aurora em Lilás', artist: 'Sintetizador Ouvira', album: '', durationMs: 180_000 },
        { id: crypto.randomUUID(), title: 'Música Inexistente', artist: 'Outro Artista', album: '', durationMs: 200_000 },
      ],
      current: 0,
      positionMs: 0,
      shuffle: false,
      repeat: 0,
    },
  };
  const planMissing = planQueueRecovery(remoteMissingDoc, lib);
  assert.equal(planMissing.ok, true);
  assert.equal(planMissing.canApply, false);
  assert.equal(planMissing.matchedCount, 1);
  assert.equal(planMissing.missingCount, 1);

  const blockedMissing = applyConfirmedQueueRecovery(localQueue, planMissing, { confirmed: true });
  assert.equal(blockedMissing.ok, false);
  assert.equal(blockedMissing.code, 'INCOMPLETE_MATCH');
  // Fila anterior permanece 100% preservada
  assert.equal(localQueue.queue.length, 3);
  assert.equal(localQueue.currentIndex, 2);

  // Caso C: Dúvida (duas faixas "Brisa do Mar" da mesma artista com durações próximas) -> bloqueia até escolha manual
  const ambigOcc = crypto.randomUUID();
  const remoteAmbigDoc = {
    id: crypto.randomUUID(),
    version: 3,
    seq: 6,
    deleted: false,
    body: {
      kind: 'queue',
      name: 'Com Dúvida',
      items: [
        { id: ambigOcc, title: 'Brisa do Mar', artist: 'Lina', album: 'Outro Disco', durationMs: 190_500 },
      ],
      current: 0,
      positionMs: 5_000,
      shuffle: false,
      repeat: 2,
    },
  };
  const planAmbig = planQueueRecovery(remoteAmbigDoc, lib);
  assert.equal(planAmbig.canApply, false);
  assert.equal(planAmbig.ambiguousCount, 1);
  assert.equal(planAmbig.entries[0].candidates.length, 2);

  // Após escolha manual do usuário, pode aplicar com confirmação
  const planResolved = planQueueRecovery(remoteAmbigDoc, lib, {
    resolutions: { [ambigOcc]: 'rec_mar_2' },
  });
  assert.equal(planResolved.canApply, true);
  const appliedResolved = applyConfirmedQueueRecovery(localQueue, planResolved, { confirmed: true });
  assert.equal(appliedResolved.ok, true);
  assert.equal(localQueue.queue[0].recordingId, 'rec_mar_2');
  assert.equal(localQueue.repeat, 'all');
});

// ============================================================================
// 6. Casos de borda: novo perfil, tombstone, conflito aceitando remota e cursor inválido
// ============================================================================

test('Casos de borda: criação de perfil (p_profile=null), tombstone, conflito aceitando remota e proteção de cursor', async () => {
  const srv = createMockSupabaseServer({ pageSize: 2 });
  const client = new OuviraSyncClient({
    config: { supabaseUrl: TEST_BASE_URL, supabaseAnonKey: TEST_ANON_KEY },
    fetchImpl: srv.fetchImpl,
    sessionStore: createMemoryStorage(),
  });

  await client.signInWithPassword(srv.userEmail, 'senha-piloto-123');

  // Cria novo perfil (p_profile = null)
  const created = await client.registerDevice({
    profileId: null,
    profileName: 'Viagem',
    deviceLabel: 'Ouvira Web Notebook',
  });
  assert.equal(created.profile.name, 'Viagem');
  assert.equal(isUuid(created.profile.id), true);
  assert.equal(isUuid(created.device), true);

  const lib = makeSampleLibrary();
  const q = new QueueEngine();
  q.setQueue([lib[0]], 0);
  const built = buildQueueDocumentFromEngine(q, { name: 'Roteiro' });
  assert.equal(built.ok, true);

  const pushed = await client.pushQueueDocument({ body: built.document });
  assert.equal(pushed.status, 'applied');
  assert.equal(client.cursor, 0);

  // Tombstone exige body null
  await assert.rejects(
    () => client.pushQueueDocument({
      docId: pushed.document.id,
      baseVersion: 1,
      body: built.document,
      deleted: true,
    }),
    /Tombstone|p_body igual a null/i,
  );

  // Tombstone válido remove documento na nuvem e não adianta cursor
  const tomb = await client.pushQueueDocument({
    docId: pushed.document.id,
    baseVersion: 1,
    body: null,
    deleted: true,
  });
  assert.equal(tomb.status, 'applied');
  assert.equal(tomb.document.deleted, true);
  assert.equal(tomb.document.body, null);
  assert.equal(client.cursor, 0);

  // Conflito resolvido aceitando remota NÃO substitui fila local automaticamente
  const docId = crypto.randomUUID();
  srv.injectRemoteDocument(created.profile.id, {
    id: docId,
    body: { ...built.document, name: 'Remota v1' },
  });
  const conf = await client.pushQueueDocument({
    docId,
    baseVersion: 0,
    body: { ...built.document, name: 'Local divergente' },
  });
  assert.equal(conf.status, 'conflict');
  const accepted = client.resolveConflictAcceptRemote(docId);
  assert.equal(accepted.ok, true);
  assert.equal(accepted.remoteDocument.body.name, 'Remota v1');
  assert.equal(client.getPublicSnapshot().conflicts.length, 0);
  // QueueEngine local não foi tocada até passar por correspondência e confirmação
  assert.equal(q.queue[0].recordingId, lib[0].recordingId);

  // Trocar de perfil reinicia cursor e cache de documentos do perfil anterior
  await client.pull();
  assert.ok(client.cursor > 0);
  const { profiles } = await client.listProfiles();
  const principal = profiles.find((p) => p.name === 'Principal');
  await client.registerDevice({ profileId: principal.id, profileName: principal.name, deviceLabel: 'Web Principal' });
  assert.equal(client.cursor, 0);
  assert.equal(client.getPublicSnapshot().documents.length, 0);

  // Proteção contra cursor regressivo e loop more=true sem avanço
  let mode = 'regress';
  const badCursorClient = new OuviraSyncClient({
    config: { supabaseUrl: TEST_BASE_URL, supabaseAnonKey: TEST_ANON_KEY },
    sessionStore: createMemoryStorage(),
    fetchImpl: async (url, init) => {
      if (String(url).endsWith('/rest/v1/rpc/ouvira_pull')) {
        if (mode === 'regress') {
          return makeJsonResponse(200, { cursor: 1, more: false, documents: [] });
        }
        return makeJsonResponse(200, { cursor: 5, more: true, documents: [] });
      }
      return srv.fetchImpl(url, init);
    },
  });
  await badCursorClient.signInWithPassword(srv.userEmail, 'senha-piloto-123');
  await badCursorClient.registerDevice({ profileId: principal.id, profileName: principal.name, deviceLabel: 'Teste Cursor' });
  badCursorClient._state.cursor = 5;

  await assert.rejects(() => badCursorClient.pull(), /Cursor regressivo recusado/);
  mode = 'stalled';
  await assert.rejects(() => badCursorClient.pull(), /more=true sem avanço de cursor/);
});

// ============================================================================
// 7. Auditoria de redação de segredos e higiene de arquivos estáticos
// ============================================================================

test('Redação de segredos remove JWT, Bearer, chaves secretas e parâmetros sensíveis; UI sem Apple', async () => {
  const jwt = makeFakeJwt({ sub: 'abc', role: 'authenticated' });
  const rawLog = `Authorization: Bearer ${jwt} ?access_token=abc123&code_verifier=xyz987 sb_secret_vazou`;
  const clean = redactSecrets(rawLog);

  assert.equal(clean.includes(jwt), false);
  assert.equal(clean.includes('abc123'), false);
  assert.equal(clean.includes('xyz987'), false);
  assert.equal(clean.includes('sb_secret_vazou'), false);

  // Verifica que index.html e app.mjs não renderizam login Apple nem chaves reais
  const indexHtml = await fs.readFile(path.join(WEB_DIR, 'index.html'), 'utf8');
  const appSource = await fs.readFile(path.join(WEB_DIR, 'src', 'app.mjs'), 'utf8');
  assert.match(indexHtml, /data-nav="sync"/);
  assert.match(appSource, /Entrar com Google/);
  assert.match(appSource, /Entrar com Microsoft/);
  assert.equal(/Entrar com Apple/i.test(appSource), false);
  assert.equal(/supabase\.co/i.test(appSource), false);
});

// ============================================================================
// 8. Homologação Supabase privado (0.2.3): chave pública anon JWT,
//    diagnóstico manual (/auth/v1/settings), regras de UI e GoTrue v2 real
// ============================================================================

test('0.2.3: chave pública anon JWT válida é aceita; papéis privilegiados/sessão são bloqueados; capacidades respeitam servidor e config local', () => {
  assert.equal(WEB_VERSION, '0.2.6');

  const futureExp = Math.floor(Date.now() / 1000) + 86_400;
  const anonJwt = makeFakeJwt({ role: 'anon', iss: 'supabase', iat: futureExp - 86_400, exp: futureExp });
  const keyInfo = classifySupabasePublicKey(anonJwt);
  assert.equal(keyInfo.valid, true);
  assert.equal(keyInfo.kind, 'anon_jwt');
  assert.equal(keyInfo.forbidden, false);

  const cfgAnon = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: anonJwt,
    providers: { email: true, google: true, azure: true },
  });
  assert.equal(cfgAnon.enabled, true);
  assert.equal(cfgAnon.keyKind, 'anon_jwt');
  assert.equal(cfgAnon.keyExp, futureExp * 1000);

  // Bloqueia papéis privilegiados e token de sessão de usuário (authenticated) como chave pública
  for (const role of ['service_role', 'supabase_admin', 'postgres', 'authenticator', 'supabase_auth_admin']) {
    const blocked = validateSyncConfig({
      supabaseUrl: TEST_BASE_URL,
      supabaseAnonKey: makeFakeJwt({ role, iss: 'supabase' }),
    });
    assert.equal(blocked.enabled, false);
    assert.equal(blocked.reason, 'forbidden_service_role');
  }

  const userSessionJwt = makeFakeJwt({ role: 'authenticated', sub: '11111111-1111-4111-8111-111111111111' });
  const blockedUserJwt = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: userSessionJwt,
  });
  assert.equal(blockedUserJwt.enabled, false);
  assert.equal(blockedUserJwt.reason, 'invalid_key');

  const malformedJwt = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: 'eyJhbGciOiJIUzI1NiJ9.payload_nao_json.assinatura_invalida',
  });
  assert.equal(malformedJwt.enabled, false);
  assert.equal(malformedJwt.reason, 'invalid_key');

  // Antes do diagnóstico manual: permite login de convidado por e-mail/senha, mas oculta cadastro e OAuth
  const beforeDiag = computeEffectiveAuthCapabilities(cfgAnon, null);
  assert.deepEqual(beforeDiag, {
    serverChecked: false,
    canSignInEmail: true,
    canSignUp: false,
    canGoogle: false,
    canMicrosoft: false,
    canApple: false,
  });

  // Servidor privado de homologação: disable_signup=true, só e-mail ativo, Apple ignorada mesmo se true
  const privateSettings = parseGoTrueSettings({
    disable_signup: true,
    mailer_autoconfirm: false,
    external: { email: true, google: false, azure: false, apple: true },
  });
  assert.equal(privateSettings.ok, true);
  assert.equal('apple' in privateSettings.settings.external, false);
  assert.deepEqual(computeEffectiveAuthCapabilities(cfgAnon, privateSettings.settings), {
    serverChecked: true,
    canSignInEmail: true,
    canSignUp: false,
    canGoogle: false,
    canMicrosoft: false,
    canApple: false,
  });

  // Interseção servidor x configuração local para cadastro e provedores Google/Microsoft
  const openSettings = parseGoTrueSettings({
    disable_signup: false,
    external: { email: true, google: true, azure: true, apple: true },
  });
  assert.equal(openSettings.ok, true);
  const cfgLocalRestrict = validateSyncConfig({
    supabaseUrl: TEST_BASE_URL,
    supabaseAnonKey: anonJwt,
    providers: { email: true, google: false, azure: true },
  });
  assert.deepEqual(computeEffectiveAuthCapabilities(cfgLocalRestrict, openSettings.settings), {
    serverChecked: true,
    canSignInEmail: true,
    canSignUp: true,
    canGoogle: false,
    canMicrosoft: true,
    canApple: false,
  });
});

test('0.2.3: diagnóstico manual GET /auth/v1/settings envia apikey, bloqueia redirecionamentos, aplica timeout e preserva visitante offline', async () => {
  // 1. Modo visitante (sem configuração): zero chamadas de rede
  let visitorFetchCalls = 0;
  const visitorClient = new OuviraSyncClient({
    config: null,
    sessionStore: createMemoryStorage(),
    fetchImpl: async () => {
      visitorFetchCalls += 1;
      throw new Error('Visitante não deve tocar a rede Supabase');
    },
  });
  await assert.rejects(() => visitorClient.diagnoseServer(), /Sincronização desativada/);
  assert.equal(visitorFetchCalls, 0);

  // 2. Com servidor configurado e chave pública anon JWT: nenhuma chamada automática no boot
  const anonJwt = makeFakeJwt({
    role: 'anon',
    iss: 'supabase',
    exp: Math.floor(Date.now() / 1000) + 86_400,
  });
  let mode = 'private';
  const recorded = [];
  let abortedCount = 0;

  const fetchImpl = async (url, init = {}) => {
    recorded.push({ url: String(url), method: init.method, redirect: init.redirect, headers: init.headers, hasSignal: Boolean(init.signal) });
    if (mode === 'private') {
      assert.equal(init.headers?.apikey, anonJwt);
      assert.equal(init.redirect, 'error');
      return makeJsonResponse(200, {
        disable_signup: true,
        mailer_autoconfirm: false,
        external: { email: true, google: false, azure: false, apple: true },
      });
    }
    if (mode === 'open_google') {
      return makeJsonResponse(200, {
        disable_signup: false,
        external: { email: true, google: true, azure: false },
      });
    }
    if (mode === 'redirect_302') {
      return { ok: false, status: 302, redirected: false, async json() { return null; } };
    }
    if (mode === 'redirect_opaque') {
      return { ok: false, status: 0, type: 'opaqueredirect', async json() { return null; } };
    }
    if (mode === 'redirect_throw') {
      throw new TypeError('Failed to fetch: redirect mode is error');
    }
    if (mode === 'timeout') {
      return new Promise((_, reject) => {
        init.signal?.addEventListener('abort', () => {
          abortedCount += 1;
          const err = new Error('The operation was aborted');
          err.name = 'AbortError';
          reject(err);
        });
      });
    }
    if (mode === 'invalid_html') {
      return {
        ok: true,
        status: 200,
        async json() {
          throw new SyntaxError('Unexpected token <');
        },
      };
    }
    return makeJsonResponse(401, { message: 'Invalid authentication credentials' });
  };

  const client = new OuviraSyncClient({
    config: {
      supabaseUrl: TEST_BASE_URL,
      supabaseAnonKey: anonJwt,
      providers: { email: true, google: true, azure: true },
    },
    fetchImpl,
    sessionStore: createMemoryStorage(),
    diagnosticTimeoutMs: 40,
  });

  // Zero chamadas antes do clique manual
  assert.equal(recorded.length, 0);
  assert.equal(client.getPublicSnapshot().capabilities.canSignInEmail, true);
  assert.equal(client.getPublicSnapshot().capabilities.canSignUp, false);
  assert.equal(client.getPublicSnapshot().capabilities.canGoogle, false);
  assert.equal(client.getPublicSnapshot().capabilities.canMicrosoft, false);

  // Diagnóstico manual OK (servidor privado de convidados)
  const diag1 = await client.diagnoseServer();
  assert.equal(recorded.length, 1);
  assert.equal(recorded[0].url, `${TEST_BASE_URL}/auth/v1/settings`);
  assert.equal(recorded[0].method, 'GET');
  assert.equal(recorded[0].redirect, 'error');
  assert.equal(recorded[0].hasSignal, true);
  assert.equal(diag1.ok, true);
  assert.equal(diag1.httpStatus, 200);
  assert.equal(diag1.keyKind, 'anon_jwt');
  assert.equal(diag1.settings.disableSignup, true);
  assert.equal(diag1.capabilities.canSignInEmail, true);
  assert.equal(diag1.capabilities.canSignUp, false);
  assert.equal(diag1.capabilities.canGoogle, false);
  assert.equal(diag1.capabilities.canMicrosoft, false);
  assert.equal(JSON.stringify(client.getPublicSnapshot()).includes(anonJwt), false);

  // Servidor confirmou disable_signup=true e OAuth desativado -> cliente bloqueia cadastro e OAuth
  await assert.rejects(() => client.signUpWithPassword('novo@exemplo.invalid', 'senha-123456'), /Cadastro de novas contas está desativado/);
  await assert.rejects(() => client.beginOAuthPkce('google'), /não está habilitado neste servidor/);
  await assert.rejects(() => client.beginOAuthPkce('azure'), /não está habilitado neste servidor/);

  // Servidor liberando cadastro e Google
  mode = 'open_google';
  const diagOpen = await client.diagnoseServer();
  assert.equal(diagOpen.ok, true);
  assert.equal(diagOpen.capabilities.canSignUp, true);
  assert.equal(diagOpen.capabilities.canGoogle, true);
  assert.equal(diagOpen.capabilities.canMicrosoft, false);

  // Redirecionamento bloqueado (302, opaqueredirect e TypeError de redirect) limpa settings anteriores
  for (const redirMode of ['redirect_302', 'redirect_opaque', 'redirect_throw']) {
    mode = redirMode;
    const diagRedir = await client.diagnoseServer();
    assert.equal(diagRedir.ok, false);
    assert.equal(diagRedir.code, 'REDIRECT_BLOCKED');
    assert.match(diagRedir.error, /Redirecionamento HTTP bloqueado/);
    assert.equal(client.getPublicSnapshot().capabilities.canSignUp, false);
    assert.equal(client.getPublicSnapshot().capabilities.canGoogle, false);
  }

  // Timeout aborta sinal e retorna TIMEOUT sem travar
  mode = 'timeout';
  const diagTimeout = await client.diagnoseServer({ timeoutMs: 35 });
  assert.equal(diagTimeout.ok, false);
  assert.equal(diagTimeout.code, 'TIMEOUT');
  assert.match(diagTimeout.error, /Tempo limite esgotado/);
  assert.equal(abortedCount, 1);

  // Resposta HTML/não-JSON falha com INVALID_SETTINGS
  mode = 'invalid_html';
  const diagInvalid = await client.diagnoseServer();
  assert.equal(diagInvalid.ok, false);
  assert.equal(diagInvalid.code, 'INVALID_SETTINGS');

  // HTTP 401 falha com UNAUTHORIZED
  mode = 'unauthorized';
  const diag401 = await client.diagnoseServer();
  assert.equal(diag401.ok, false);
  assert.equal(diag401.httpStatus, 401);
  assert.equal(diag401.code, 'UNAUTHORIZED');
});

test('0.2.3: ciclo real GoTrue v2 (anon JWT, login convidado, expires_at/null, /auth/v1/user, 403 session_not_found, rotação de refresh, erro 42501 e logout)', async () => {
  const anonJwt = makeFakeJwt({
    role: 'anon',
    iss: 'supabase',
    exp: Math.floor(Date.now() / 1000) + 86_400,
  });
  const guestId = '33333333-3333-4333-8333-333333333333';
  const guestEmail = 'convidado.piloto@exemplo.invalid';
  const profileId = '44444444-4444-4444-8444-444444444444';

  let nowMs = 1_780_000_000_000;
  let seq = 0;
  let currentAccess = '';
  let currentRefresh = '';
  let forceUser403Once = false;
  let forceDevice42501 = false;
  let loginVariant = 'gotrue_v2';
  let signupVariant = 'disabled';
  const calls = [];

  function makeSession(extra = {}) {
    seq += 1;
    const expSec = Math.floor(nowMs / 1000) + 3600;
    currentAccess = makeFakeJwt({ sub: guestId, email: guestEmail, role: 'authenticated', exp: expSec, seq });
    currentRefresh = `v1.rt_rotacionado_${seq}`;
    return {
      access_token: currentAccess,
      token_type: 'bearer',
      expires_in: 3600,
      expires_at: expSec,
      refresh_token: currentRefresh,
      user: {
        id: guestId,
        aud: 'authenticated',
        role: 'authenticated',
        email: guestEmail,
      },
      ...extra,
    };
  }

  const fetchImpl = async (url, init = {}) => {
    const parsed = new URL(url);
    const headers = Object.fromEntries(Object.entries(init.headers || {}).map(([k, v]) => [k.toLowerCase(), v]));
    const body = init.body ? JSON.parse(init.body) : null;
    calls.push({ method: init.method || 'GET', path: parsed.pathname + parsed.search, redirect: init.redirect, headers, body });

    assert.equal(init.redirect, 'error');
    if (headers.apikey !== anonJwt) {
      return makeJsonResponse(401, { message: 'Invalid API key' });
    }

    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'password') {
      if (body?.email !== guestEmail || body?.password !== 'convite-privado-023') {
        return makeJsonResponse(400, {
          code: 400,
          error_code: 'invalid_credentials',
          msg: 'Invalid login credentials',
        });
      }
      if (loginVariant === 'null_expires_at_no_user') {
        const s = makeSession({ expires_at: null, expires_in: 1800 });
        delete s.user;
        return makeJsonResponse(200, s);
      }
      return makeJsonResponse(200, makeSession());
    }

    if (parsed.pathname === '/auth/v1/signup') {
      if (signupVariant === 'disabled') {
        return makeJsonResponse(422, {
          code: 422,
          error_code: 'signup_disabled',
          msg: 'Signups not allowed for this instance',
        });
      }
      if (signupVariant === 'flat_user_confirm') {
        return makeJsonResponse(200, {
          id: guestId,
          aud: 'authenticated',
          role: 'authenticated',
          email: body.email,
          confirmation_sent_at: '2026-12-28T12:00:00Z',
        });
      }
      if (signupVariant === 'wrapped_session') {
        const s = makeSession();
        return makeJsonResponse(200, { session: s, user: s.user });
      }
    }

    if (parsed.pathname === '/auth/v1/user' && (init.method || 'GET') === 'GET') {
      if (forceUser403Once) {
        forceUser403Once = false;
        return makeJsonResponse(403, {
          code: 403,
          error_code: 'session_not_found',
          msg: 'Session from session_id claim in JWT does not exist',
        });
      }
      if (headers.authorization !== `Bearer ${currentAccess}`) {
        return makeJsonResponse(401, { code: 401, error_code: 'bad_jwt', msg: 'invalid JWT' });
      }
      return makeJsonResponse(200, { id: guestId, aud: 'authenticated', role: 'authenticated', email: guestEmail });
    }

    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'refresh_token') {
      if (!body?.refresh_token || body.refresh_token !== currentRefresh) {
        return makeJsonResponse(400, {
          code: 400,
          error_code: 'refresh_token_not_found',
          msg: 'Invalid Refresh Token: Refresh Token Not Found',
        });
      }
      return makeJsonResponse(200, makeSession());
    }

    if (parsed.pathname === '/auth/v1/logout') {
      currentAccess = '';
      currentRefresh = '';
      return makeJsonResponse(204, null);
    }

    if (parsed.pathname === '/rest/v1/rpc/ouvira_register') {
      return makeJsonResponse(200, {
        profile: { id: profileId, name: 'Principal' },
        device: body.p_device,
      });
    }

    if (parsed.pathname === '/rest/v1/rpc/ouvira_pull') {
      if (forceDevice42501) {
        return makeJsonResponse(403, { code: '42501', message: 'Aparelho sem acesso' });
      }
      return makeJsonResponse(200, { cursor: body.p_after, more: false, documents: [] });
    }

    return makeJsonResponse(404, { message: 'Not found' });
  };

  const store = createMemoryStorage();
  const client = new OuviraSyncClient({
    config: { supabaseUrl: TEST_BASE_URL, supabaseAnonKey: anonJwt },
    fetchImpl,
    sessionStore: store,
    nowFn: () => nowMs,
  });

  // Credenciais inválidas traduzidas para PT-BR (GoTrue v2 error_code)
  await assert.rejects(
    () => client.signInWithPassword(guestEmail, 'senha-errada'),
    /E-mail ou senha inválidos/,
  );

  // Erro signup_disabled do GoTrue v2 traduzido para PT-BR
  await assert.rejects(
    () => client.signUpWithPassword(guestEmail, 'senha-nova-123'),
    /Cadastro de novas contas está desativado/,
  );

  // Login de convidado GoTrue v2 com expires_at=null e sem objeto user (usa expires_in + JWT sub/email)
  loginVariant = 'null_expires_at_no_user';
  const loginNullExp = await client.signInWithPassword(guestEmail, 'convite-privado-023');
  assert.equal(loginNullExp.user.id, guestId);
  assert.equal(loginNullExp.user.email, guestEmail);
  assert.equal(loginNullExp.expiresAt, nowMs + 1800 * 1000);

  // Login padrão GoTrue v2 com expires_at em segundos Unix
  loginVariant = 'gotrue_v2';
  const loginRes = await client.signInWithPassword(guestEmail, 'convite-privado-023');
  assert.equal(loginRes.user.id, guestId);
  assert.equal(loginRes.expiresAt, nowMs + 3600 * 1000);
  const firstRefresh = currentRefresh;

  // GET /auth/v1/user com HTTP 403 session_not_found aciona refresh automático com rotação de refresh_token
  forceUser403Once = true;
  const userCheck = await client.fetchCurrentUser();
  assert.equal(userCheck.user.id, guestId);
  assert.equal(userCheck.user.email, guestEmail);
  assert.notEqual(currentRefresh, firstRefresh);

  // Segundo refresh usa o refresh_token rotacionado (não o antigo)
  const rotatedBefore = currentRefresh;
  await client.refreshSession();
  const refreshCalls = calls.filter((c) => c.path === '/auth/v1/token?grant_type=refresh_token');
  assert.equal(refreshCalls.length, 2);
  assert.equal(refreshCalls[0].body.refresh_token, firstRefresh);
  assert.equal(refreshCalls[1].body.refresh_token, rotatedBefore);

  // PostgREST 42501 "Aparelho sem acesso" (002_sync.sql real) revoga o vínculo local
  await client.registerDevice({ profileId, profileName: 'Principal', deviceLabel: 'Web Homologação' });
  assert.equal(client.isLinked, true);
  forceDevice42501 = true;
  await assert.rejects(() => client.pull(), /Vínculo deste dispositivo foi revogado/);
  assert.equal(client.isLinked, false);

  // Snapshot público nunca vaza tokens nem anon JWT
  const snapJson = JSON.stringify(client.getPublicSnapshot());
  assert.equal(snapJson.includes(anonJwt), false);
  assert.equal(snapJson.includes(currentAccess), false);
  assert.equal(snapJson.includes(currentRefresh), false);

  // Refresh com token revogado (HTTP 400 refresh_token_not_found) limpa sessão local
  currentRefresh = 'outro_token_no_servidor';
  await assert.rejects(() => client.refreshSession(), /Sessão expirada ou revogada/);
  assert.equal(client.isAuthenticated, false);
  assert.equal(store.keys().length, 0);

  // Cadastro GoTrue v2: usuário plano (precisa confirmação) e sessão aninhada ({ session, user })
  signupVariant = 'flat_user_confirm';
  const signUpConfirm = await client.signUpWithPassword('confirmar@exemplo.invalid', 'senha-forte-123');
  assert.equal(signUpConfirm.ok, true);
  assert.equal(signUpConfirm.needsConfirmation, true);
  assert.equal(client.isAuthenticated, false);

  signupVariant = 'wrapped_session';
  const signUpAuto = await client.signUpWithPassword(guestEmail, 'senha-forte-123');
  assert.equal(signUpAuto.ok, true);
  assert.equal(signUpAuto.needsConfirmation, false);
  assert.equal(client.isAuthenticated, true);

  // Logout limpa sessão e notifica /auth/v1/logout?scope=local
  await client.logout();
  assert.equal(client.isAuthenticated, false);
  assert.equal(store.keys().length, 0);
  assert.equal(calls.some((c) => c.path === '/auth/v1/logout?scope=local'), true);
});
