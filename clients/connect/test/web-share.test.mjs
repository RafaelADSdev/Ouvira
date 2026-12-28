/**
 * Testes automatizados (Node + transporte HTTP simulado + dados fictícios)
 * de grupos e compartilhamento por metadados revisados do Player Web (Ouvira 0.2.4 · docs/contrato-0.2.4.md).
 *
 * Sem VPS, sem navegador, sem portas abertas, sem credenciais reais e sem chamadas de rede externas.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';

import { QueueEngine } from '../../web/src/logic.mjs';
import { WEB_VERSION, isUuid } from '../../web/src/sync-contract.mjs';
import {
  OuviraSyncClient,
  createMemoryStorage,
} from '../../web/src/sync-client.mjs';
import {
  OuviraGroupShareClient,
  SHARE_MAX_BODY_BYTES,
  SHARE_MAX_ITEMS,
  SHARE_MAX_NAME_LEN,
  applyConfirmedShareSelection,
  buildShareDraftFromQueue,
  containsForbiddenShareData,
  isTrackLocallyAuthorized,
  planShareRecovery,
  validateShareBody,
  validateShareName,
} from '../../web/src/group-share.mjs';

const TEST_BASE_URL = 'https://share-piloto-ficticio.example.invalid';
const TEST_ANON_KEY = 'sb_publishable_ficticia_ouvira_024_0123456789';

const PROFILE_A = '22222222-2222-4222-8222-222222222221';
const PROFILE_B = '22222222-2222-4222-8222-222222222222';
const GROUP_FAMILIA = '33333333-3333-4333-8333-333333333331';
const GROUP_VIAGEM = '33333333-3333-4333-8333-333333333332';
const GROUP_B_ONLY = '33333333-3333-4333-8333-333333333339';

function makeFakeJwt(payloadObj) {
  const encode = (obj) => Buffer.from(JSON.stringify(obj)).toString('base64url');
  return `${encode({ alg: 'HS256', typ: 'JWT' })}.${encode(payloadObj)}.assinatura_ficticia_024`;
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
 * Simulador fiel em memória das RPCs 0.2.4 (ouvira_org_list + ouvira_share_*)
 * sobre Auth + vínculo de dispositivo de 0.2.3.
 */
function createMockShareServer() {
  const userId = '11111111-1111-4111-8111-111111111111';
  const userEmail = 'piloto024@exemplo.invalid';
  const accessToken = makeFakeJwt({ sub: userId, role: 'authenticated', exp: Math.floor(Date.now() / 1000) + 3600 });
  const refreshToken = `rt_024_${crypto.randomUUID()}`;

  const profiles = new Map([
    [PROFILE_A, { id: PROFILE_A, name: 'Perfil Ana' }],
    [PROFILE_B, { id: PROFILE_B, name: 'Perfil Bruno' }],
  ]);
  const devicesByProfile = new Map([
    [PROFILE_A, new Map()],
    [PROFILE_B, new Map()],
  ]);

  // Grupos acessíveis por perfil
  const groupsByProfile = new Map([
    [PROFILE_A, [
      { id: GROUP_FAMILIA, name: 'Família Estrada', parent: null, role: 'COLLABORATOR', until: null, members: 4, extraServerField: 'ignorar' },
      { id: GROUP_VIAGEM, name: 'Somente Leitura', parent: null, role: 'GUEST', until: null, members: 2 },
    ]],
    [PROFILE_B, [
      { id: GROUP_B_ONLY, name: 'Grupo Privado Bruno', parent: null, role: 'OWNER', until: null, members: 1 },
    ]],
  ]);

  // Permissões simuladas por (profileId, groupId)
  const permissions = new Map([
    [`${PROFILE_A}:${GROUP_FAMILIA}`, { read: true, addTrack: true, manageRemove: false }],
    [`${PROFILE_A}:${GROUP_VIAGEM}`, { read: true, addTrack: false, manageRemove: false }],
    [`${PROFILE_B}:${GROUP_B_ONLY}`, { read: true, addTrack: true, manageRemove: true }],
  ]);

  // Publicações por groupId -> Map(shareId -> { id, authorProfile, name, body })
  const sharesByGroup = new Map([
    [GROUP_FAMILIA, new Map()],
    [GROUP_VIAGEM, new Map()],
    [GROUP_B_ONLY, new Map()],
  ]);

  const calls = [];
  const nextHooks = []; // Array<(ctx) => Response | null>

  function hasAccess(profileId, groupId, perm) {
    const entry = permissions.get(`${profileId}:${groupId}`);
    return Boolean(entry && entry[perm]);
  }

  function setAccess(profileId, groupId, patch) {
    const key = `${profileId}:${groupId}`;
    const prev = permissions.get(key) || { read: false, addTrack: false, manageRemove: false };
    permissions.set(key, { ...prev, ...patch });
  }

  function seedShare(groupId, { id, authorProfile, name, body }) {
    if (!sharesByGroup.has(groupId)) sharesByGroup.set(groupId, new Map());
    sharesByGroup.get(groupId).set(id, { id, authorProfile, name, body });
  }

  async function fetchImpl(url, init = {}) {
    const parsed = new URL(url);
    const headers = Object.fromEntries(
      Object.entries(init.headers || {}).map(([k, v]) => [k.toLowerCase(), v]),
    );
    const body = init.body ? JSON.parse(init.body) : null;
    const callInfo = { method: init.method || 'GET', path: parsed.pathname + parsed.search, headers, body };
    calls.push(callInfo);

    if (headers.apikey !== TEST_ANON_KEY) {
      return makeJsonResponse(401, { message: 'Chave apikey inválida.' });
    }

    if (parsed.pathname === '/auth/v1/token' && parsed.searchParams.get('grant_type') === 'password') {
      return makeJsonResponse(200, {
        access_token: accessToken,
        refresh_token: refreshToken,
        expires_in: 3600,
        token_type: 'bearer',
        user: { id: userId, email: userEmail },
      });
    }

    if (parsed.pathname === '/auth/v1/logout') {
      return makeJsonResponse(204, null);
    }

    if (headers.authorization !== `Bearer ${accessToken}`) {
      return makeJsonResponse(401, { message: 'Sessão inválida.' });
    }

    if (!parsed.pathname.startsWith('/rest/v1/rpc/')) {
      return makeJsonResponse(404, { message: 'Rota não encontrada.' });
    }

    const rpc = parsed.pathname.slice('/rest/v1/rpc/'.length);

    if (nextHooks.length > 0) {
      const hook = nextHooks.shift();
      const custom = await hook({ rpc, body, callInfo });
      if (custom) return custom;
    }

    if (rpc === 'ouvira_profiles') {
      return makeJsonResponse(200, { profiles: [...profiles.values()] });
    }

    if (rpc === 'ouvira_register') {
      const prof = profiles.get(body.p_profile);
      if (!prof) return makeJsonResponse(403, { code: '42501', message: 'Perfil sem acesso' });
      devicesByProfile.get(prof.id).set(body.p_device, { id: body.p_device, label: body.p_label, revoked: false });
      return makeJsonResponse(200, { profile: prof, device: body.p_device });
    }

    // Todas as RPCs org_* e share_* exigem p_profile e p_device UUID válidos e ativos
    const pProfile = body?.p_profile;
    const pDevice = body?.p_device;
    if (!isUuid(pProfile) || !isUuid(pDevice)) {
      return makeJsonResponse(400, { code: '22023', message: 'p_profile e p_device UUID são obrigatórios.' });
    }
    const devMap = devicesByProfile.get(pProfile);
    const dev = devMap?.get(pDevice);
    if (!dev || dev.revoked) {
      return makeJsonResponse(403, { code: '42501', message: 'Aparelho sem acesso' });
    }

    if (rpc === 'ouvira_org_list') {
      return makeJsonResponse(200, {
        groups: groupsByProfile.get(pProfile) || [],
        serverExtra: 'ignorar-no-cliente',
      });
    }

    if (rpc === 'ouvira_share_list') {
      if (!isUuid(body.p_group)) {
        return makeJsonResponse(400, { code: '22023', message: 'Grupo inválido.' });
      }
      if (!hasAccess(pProfile, body.p_group, 'read')) {
        return makeJsonResponse(403, { code: '42501', message: 'Sem permissão neste grupo.' });
      }
      const map = sharesByGroup.get(body.p_group) || new Map();
      const items = [...map.values()].map((s) => {
        const mine = s.authorProfile === pProfile;
        const canRemove = mine || hasAccess(pProfile, body.p_group, 'manageRemove');
        return {
          id: s.id,
          name: s.name,
          count: s.body.items.length,
          mine,
          canRemove,
          extraFieldIgnored: true,
        };
      });
      return makeJsonResponse(200, { items, extraRootIgnored: 123 });
    }

    if (rpc === 'ouvira_share_publish') {
      if (!isUuid(body.p_group) || !isUuid(body.p_id)) {
        return makeJsonResponse(400, { code: '22023', message: 'Identificador inválido.' });
      }
      if (!hasAccess(pProfile, body.p_group, 'addTrack')) {
        return makeJsonResponse(403, { code: '42501', message: 'Sem permissão ADD_TRACK para publicar neste grupo.' });
      }
      const nameCheck = validateShareName(body.p_name);
      const bodyCheck = validateShareBody(body.p_body, { allowExtraKeys: false });
      if (!nameCheck.ok || !bodyCheck.ok) {
        return makeJsonResponse(400, { code: '22023', message: nameCheck.error || bodyCheck.errors[0] });
      }
      const map = sharesByGroup.get(body.p_group) || new Map();
      sharesByGroup.set(body.p_group, map);
      const existing = map.get(body.p_id);
      if (existing) {
        const sameAuthor = existing.authorProfile === pProfile;
        const sameContent = existing.name === nameCheck.name
          && JSON.stringify(existing.body) === JSON.stringify(bodyCheck.body);
        if (sameAuthor && sameContent) {
          return makeJsonResponse(200, { id: existing.id, idempotentExtra: true });
        }
        return makeJsonResponse(400, { code: '22023', message: 'Publicação já existe e não pode ser sobrescrita.' });
      }
      map.set(body.p_id, {
        id: body.p_id,
        authorProfile: pProfile,
        name: nameCheck.name,
        body: bodyCheck.body,
      });
      return makeJsonResponse(200, { id: body.p_id, extraServerField: 'ok' });
    }

    if (rpc === 'ouvira_share_get') {
      if (!isUuid(body.p_group) || !isUuid(body.p_id)) {
        return makeJsonResponse(400, { code: '22023', message: 'Identificador inválido.' });
      }
      if (!hasAccess(pProfile, body.p_group, 'read')) {
        return makeJsonResponse(403, { code: '42501', message: 'Sem permissão para consultar esta seleção.' });
      }
      const s = sharesByGroup.get(body.p_group)?.get(body.p_id);
      if (!s) {
        return makeJsonResponse(403, { code: '42501', message: 'Seleção não encontrada ou sem acesso.' });
      }
      const mine = s.authorProfile === pProfile;
      const canRemove = mine || hasAccess(pProfile, body.p_group, 'manageRemove');
      return makeJsonResponse(200, {
        id: s.id,
        name: s.name,
        body: {
          items: s.body.items.map((it) => ({ ...it, extraItemField: 'ignorar' })),
          extraBodyField: 'ignorar',
        },
        mine,
        canRemove,
        extraTopField: 'ignorar',
      });
    }

    if (rpc === 'ouvira_share_remove') {
      if (!isUuid(body.p_group) || !isUuid(body.p_id)) {
        return makeJsonResponse(400, { code: '22023', message: 'Identificador inválido.' });
      }
      if (!hasAccess(pProfile, body.p_group, 'read')) {
        return makeJsonResponse(403, { code: '42501', message: 'Sem permissão neste grupo.' });
      }
      const map = sharesByGroup.get(body.p_group);
      const s = map?.get(body.p_id);
      if (!s) {
        return makeJsonResponse(403, { code: '42501', message: 'Publicação não encontrada.' });
      }
      const mine = s.authorProfile === pProfile;
      const canRemove = mine || hasAccess(pProfile, body.p_group, 'manageRemove');
      if (!canRemove) {
        return makeJsonResponse(403, { code: '42501', message: 'Sem permissão para retirar esta publicação.' });
      }
      map.delete(body.p_id);
      return makeJsonResponse(200, { removed: true, extraIgnored: true });
    }

    return makeJsonResponse(404, { message: `RPC desconhecida: ${rpc}` });
  }

  return {
    fetchImpl,
    calls,
    nextHooks,
    userEmail,
    setAccess,
    seedShare,
    sharesByGroup,
  };
}

async function createLinkedClient(server, { profileId = PROFILE_A, sessionStore = createMemoryStorage() } = {}) {
  const syncClient = new OuviraSyncClient({
    config: {
      supabaseUrl: TEST_BASE_URL,
      supabaseAnonKey: TEST_ANON_KEY,
    },
    fetchImpl: server.fetchImpl,
    cryptoImpl: crypto.webcrypto,
    sessionStore,
  });
  await syncClient.signInWithPassword(server.userEmail, 'senha-piloto-024');
  await syncClient.registerDevice({
    profileId,
    profileName: profileId === PROFILE_A ? 'Perfil Ana' : 'Perfil Bruno',
    deviceLabel: 'Ouvira Web Teste',
  });
  const groupShare = new OuviraGroupShareClient({
    syncClient,
    cryptoImpl: crypto.webcrypto,
  });
  return { syncClient, groupShare, sessionStore };
}

// =========================================================================
// 1. Contrato de metadados, privacidade, limites e repetições A-B-A
// =========================================================================

test('0.2.4: validação de p_name, p_body (collection_ref), repetições A-B-A, 256 KiB e bloqueio de vazamentos', () => {
  assert.equal(WEB_VERSION, '0.5.0');

  // Nome 1..64 válido; vazio ou > 64 bloqueado
  assert.equal(validateShareName('Trilha da Estrada').ok, true);
  assert.equal(validateShareName('A'.repeat(SHARE_MAX_NAME_LEN)).ok, true);
  assert.equal(validateShareName('   ').ok, false);
  assert.equal(validateShareName('A'.repeat(SHARE_MAX_NAME_LEN + 1)).ok, false);
  assert.equal(validateShareName('Linha\nQuebrada').ok, false);
  assert.equal(validateShareName('https://drive.google.com/pasta').ok, false);

  // Rascunho da fila remove campos privados e preserva repetições A, B, A + artista/álbum vazios
  const q = new QueueEngine();
  q.setQueue([
    {
      recordingId: 'rec_priv_1',
      sourceRefId: 'web-local:rec_priv_1',
      title: 'Vento Sul',
      artist: 'Caio Serra',
      album: 'Horizonte',
      durationMs: 185_000,
      file: { name: 'C:\\Users\\Ana\\Vento.mp3' },
      folder: '/mnt/nas/musicas',
    },
    {
      recordingId: 'rec_priv_2',
      sourceRefId: 'web-local:rec_priv_2',
      title: 'Instrumental Solo',
      artist: '',
      album: '',
      durationMs: 92_000,
    },
    {
      recordingId: 'rec_priv_1',
      sourceRefId: 'web-local:rec_priv_1',
      title: 'Vento Sul',
      artist: 'Caio Serra',
      album: 'Horizonte',
      durationMs: 185_000,
    },
  ], 0);

  const draft = buildShareDraftFromQueue(q, { name: 'Viagem A-B-A' });
  assert.equal(draft.ok, true);
  assert.equal(draft.body.items.length, 3);
  assert.deepEqual(Object.keys(draft.body), ['items']);
  assert.deepEqual(Object.keys(draft.body.items[0]), ['title', 'artist', 'album', 'durationMs']);
  assert.equal(draft.body.items[0].title, 'Vento Sul');
  assert.equal(draft.body.items[1].artist, '');
  assert.equal(draft.body.items[1].album, '');
  assert.equal(draft.body.items[2].title, 'Vento Sul'); // Repetição preservada

  // Campos extras proibidos no envio (outbound), mas ignorados na leitura do servidor (allowExtraKeys)
  const withExtra = {
    items: [{ title: 'Faixa', artist: 'Artista', album: 'Álbum', durationMs: 120_000, fileId: 'abc' }],
  };
  assert.equal(validateShareBody(withExtra, { allowExtraKeys: false }).ok, false);
  const parsedInbound = validateShareBody({ ...withExtra, extraRoot: 1 }, { allowExtraKeys: true });
  assert.equal(parsedInbound.ok, true);
  assert.deepEqual(Object.keys(parsedInbound.body), ['items']);
  assert.deepEqual(Object.keys(parsedInbound.body.items[0]), ['title', 'artist', 'album', 'durationMs']);

  // Bloqueio estrito de privacidade (links, caminhos, IPs, e-mails, UUIDs, tokens)
  const forbiddenSamples = [
    'https://onedrive.live.com/share/123',
    'drive.google.com/file/d/abc',
    'file:///Users/teste/musica.mp3',
    'content://com.android.externalstorage/1',
    'smb://nas.local/share/song.flac',
    'C:\\Users\\Teste\\Dropbox\\musica.mp3',
    '/storage/emulated/0/Music/faixa.mp3',
    'NAS/Albuns/faixa.mp3',
    '192.168.0.15/musicas',
    'usuario@exemplo.com',
    '550e8400-e29b-41d4-a716-446655440000',
    'Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura',
    'sb_publishable_teste123456',
    'access_token=segredo123',
  ];
  for (const sample of forbiddenSamples) {
    assert.equal(containsForbiddenShareData(sample), true, `Deveria bloquear: ${sample}`);
    const bad = validateShareBody({
      items: [{ title: sample, artist: '', album: '', durationMs: 10_000 }],
    });
    assert.equal(bad.ok, false, `Body deveria rejeitar: ${sample}`);
  }

  // Metadados musicais legítimos continuam aceitos (acentos, AC/DC, Mr. Blue Sky)
  assert.equal(containsForbiddenShareData('AC/DC'), false);
  assert.equal(containsForbiddenShareData('Mr. Blue Sky (Ao Vivo)'), false);
  assert.equal(containsForbiddenShareData('Coração de Verão'), false);

  // Limites: 0 itens, > 500 itens e > 256 KiB
  assert.equal(validateShareBody({ items: [] }).ok, false);
  const tooMany = Array.from({ length: SHARE_MAX_ITEMS + 1 }, (_, i) => ({
    title: `Faixa ${i}`,
    artist: '',
    album: '',
    durationMs: 1000,
  }));
  assert.equal(validateShareBody({ items: tooMany }).ok, false);

  // 460 itens com strings longas ultrapassam 256 KiB mesmo com <= 500 itens
  const oversized = Array.from({ length: 460 }, (_, i) => ({
    title: `T${i} ${'a'.repeat(190)}`,
    artist: 'b'.repeat(200),
    album: 'c'.repeat(200),
    durationMs: 180_000,
  }));
  const overCheck = validateShareBody({ items: oversized });
  assert.equal(overCheck.ok, false);
  assert.ok(overCheck.byteLength > SHARE_MAX_BODY_BYTES);
});

// =========================================================================
// 2. Ciclo completo com transporte simulado: org_list, share_publish idempotente,
//    não sobrescrever, share_list, share_get, share_remove e erros 42501 / 22023
// =========================================================================

test('0.2.4: ciclo RPC completo (org_list, share_publish idempotente, share_list, share_get, share_remove, 42501 e 22023)', async () => {
  const server = createMockShareServer();
  const { syncClient, groupShare } = await createLinkedClient(server, { profileId: PROFILE_A });

  // Zero chamadas de grupo em segundo plano antes da ação explícita
  assert.equal(server.calls.some((c) => c.path.includes('org_list') || c.path.includes('share_')), false);

  // 1. Listar grupos do perfil via ouvira_org_list
  const { groups } = await groupShare.listGroups();
  assert.equal(groups.length, 2);
  assert.equal(groups[0].id, GROUP_FAMILIA);
  assert.equal(groups[0].name, 'Família Estrada');
  assert.equal('extraServerField' in groups[0], false); // campo extra ignorado

  const orgCall = server.calls.find((c) => c.path === '/rest/v1/rpc/ouvira_org_list');
  assert.equal(orgCall.method, 'POST');
  assert.equal(orgCall.body.p_profile, PROFILE_A);
  assert.ok(isUuid(orgCall.body.p_device));

  // 2. Publicar exige confirmação explícita (sem confirmação -> zero rede)
  const shareBody = {
    items: [
      { title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 185_000 },
      { title: 'Maré Alta', artist: 'Lina', album: '', durationMs: 140_000 },
      { title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 185_000 },
    ],
  };
  const callsBeforeUnconfirmed = server.calls.length;
  await assert.rejects(
    () => groupShare.publishShare({ groupId: GROUP_FAMILIA, name: 'Estrada A-B-A', body: shareBody, confirmed: false }),
    /Confirme a revisão/,
  );
  assert.equal(server.calls.length, callsBeforeUnconfirmed);

  // 3. Falha transitória 503 seguida de retentativa usa o MESMO p_id (idempotente)
  server.nextHooks.push(({ rpc }) => (
    rpc === 'ouvira_share_publish' ? makeJsonResponse(503, { message: 'Indisponível temporariamente' }) : null
  ));
  await assert.rejects(
    () => groupShare.publishShare({ groupId: GROUP_FAMILIA, name: 'Estrada A-B-A', body: shareBody, confirmed: true }),
    /Indisponível/,
  );
  const firstPubCall = server.calls.filter((c) => c.path === '/rest/v1/rpc/ouvira_share_publish')[0];
  assert.ok(isUuid(firstPubCall.body.p_id));

  const published = await groupShare.publishShare({
    groupId: GROUP_FAMILIA,
    name: 'Estrada A-B-A',
    body: shareBody,
    confirmed: true,
  });
  const pubCalls = server.calls.filter((c) => c.path === '/rest/v1/rpc/ouvira_share_publish');
  assert.equal(pubCalls.length, 2);
  assert.equal(pubCalls[1].body.p_id, firstPubCall.body.p_id); // Mesmo p_id preservado no retry
  assert.equal(published.id, firstPubCall.body.p_id);

  // 4. Repetição idempotente explícita com mesmo p_id e mesmo conteúdo funciona
  const idempotent = await groupShare.publishShare({
    groupId: GROUP_FAMILIA,
    id: published.id,
    name: 'Estrada A-B-A',
    body: shareBody,
    confirmed: true,
  });
  assert.equal(idempotent.id, published.id);

  // 5. Nunca sobrescrever: mesmo p_id com outro conteúdo é bloqueado localmente
  await assert.rejects(
    () => groupShare.publishShare({
      groupId: GROUP_FAMILIA,
      id: published.id,
      name: 'Outro Nome',
      body: shareBody,
      confirmed: true,
    }),
    (err) => err.code === 'ID_OVERWRITE_BLOCKED',
  );

  // Mesmo se o servidor receber tentativa de sobrescrita direta (novo cliente), erro 22023 é respeitado
  const secondShareClient = new OuviraGroupShareClient({ syncClient, cryptoImpl: crypto.webcrypto });
  await assert.rejects(
    () => secondShareClient.publishShare({
      groupId: GROUP_FAMILIA,
      id: published.id,
      name: 'Tentativa Sobrescrever',
      body: shareBody,
      confirmed: true,
    }),
    (err) => err.code === 'INVALID_INPUT' && err.serverCode === '22023',
  );

  // 6. Sem permissão ADD_TRACK -> 42501 FORBIDDEN sem revogar o vínculo do dispositivo!
  await assert.rejects(
    () => groupShare.publishShare({
      groupId: GROUP_VIAGEM,
      name: 'Sem permissão',
      body: shareBody,
      confirmed: true,
    }),
    (err) => err.code === 'FORBIDDEN' && err.serverCode === '42501',
  );
  assert.equal(syncClient.isLinked, true); // Vínculo preservado!

  // 7. Listar seleções do grupo (ouvira_share_list) e consultar (ouvira_share_get)
  const listed = await groupShare.listShares(GROUP_FAMILIA);
  assert.equal(listed.items.length, 1);
  assert.deepEqual(listed.items[0], {
    id: published.id,
    name: 'Estrada A-B-A',
    count: 3,
    mine: true,
    canRemove: true,
  });

  const fetched = await groupShare.getShare(GROUP_FAMILIA, published.id);
  assert.equal(fetched.id, published.id);
  assert.equal(fetched.name, 'Estrada A-B-A');
  assert.equal(fetched.body.items.length, 3);
  assert.equal(fetched.body.items[0].title, 'Vento Sul');
  assert.equal(fetched.body.items[2].title, 'Vento Sul');
  assert.deepEqual(Object.keys(fetched.body.items[0]), ['title', 'artist', 'album', 'durationMs']);

  // 8. Retirar publicação exige confirmação e remove apenas a publicação (não toca fila local)
  await assert.rejects(
    () => groupShare.removeShare(GROUP_FAMILIA, published.id, { confirmed: false }),
    /Confirme explicitamente/,
  );
  const removed = await groupShare.removeShare(GROUP_FAMILIA, published.id, { confirmed: true });
  assert.equal(removed.removed, true);
  assert.equal(groupShare.getPublicSnapshot().shares.length, 0);
  assert.equal(groupShare.getPublicSnapshot().activeShare, null);
});

// =========================================================================
// 3. Correspondência local, bloqueio por ausência/ambiguidade/áudio de terceiros,
//    confirmação obrigatória e revalidação no servidor antes de reproduzir
// =========================================================================

test('0.2.4: correspondência local bloqueia ausência, ambiguidade e áudio de terceiros; revalida no servidor antes de aplicar', async () => {
  const server = createMockShareServer();
  const shareId = '44444444-4444-4444-8444-444444444441';
  const body = {
    items: [
      { title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 185_000 },
      { title: 'Farol', artist: '', album: '', durationMs: 120_000 },
      { title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 185_000 },
    ],
  };
  server.seedShare(GROUP_FAMILIA, {
    id: shareId,
    authorProfile: PROFILE_A,
    name: 'Seleção Revalidada',
    body,
  });

  const { groupShare } = await createLinkedClient(server, { profileId: PROFILE_A });
  const selection = await groupShare.getShare(GROUP_FAMILIA, shareId);

  const queue = new QueueEngine();
  queue.setQueue([
    { recordingId: 'rec_atual', title: 'Minha Faixa Atual', artist: 'Local', album: 'Meu', durationMs: 200_000 },
  ], 0);

  // Caso A: biblioteca incompleta (falta "Farol") -> bloqueia e preserva fila atual
  const incompleteLib = [
    { recordingId: 'rec_vento', sourceRefId: 'web-local:rec_vento', title: 'Vento Sul', artist: 'Caio Serra', album: 'Horizonte', durationMs: 185_000, available: true },
  ];
  const planMissing = planShareRecovery(selection, incompleteLib);
  assert.equal(planMissing.canApply, false);
  assert.equal(planMissing.missingCount, 1);

  const blockedMissing = await groupShare.confirmAndApplyShareSelection({
    groupId: GROUP_FAMILIA,
    shareId,
    expectedDigest: selection.digest,
    queueEngine: queue,
    localLibrary: incompleteLib,
    confirmed: true,
  });
  assert.equal(blockedMissing.ok, false);
  assert.equal(blockedMissing.code, 'INCOMPLETE_MATCH');
  assert.equal(queue.queue.length, 1);
  assert.equal(queue.queue[0].recordingId, 'rec_atual');

  // Caso B: faixa de áudio de terceiros (remoteUrl / https) NÃO é aceita como reprodução local autorizada
  const thirdPartyLib = [
    ...incompleteLib,
    {
      recordingId: 'rec_farol_remoto',
      sourceRefId: 'https://cdn.terceiros.invalid/farol.mp3',
      remoteUrl: 'https://cdn.terceiros.invalid/farol.mp3',
      title: 'Farol',
      artist: 'Desconhecido',
      album: '',
      durationMs: 120_000,
      available: true,
    },
  ];
  assert.equal(isTrackLocallyAuthorized(thirdPartyLib[1]), false);
  const planThirdParty = planShareRecovery(selection, thirdPartyLib);
  assert.equal(planThirdParty.canApply, false);
  assert.equal(planThirdParty.missingCount, 1);

  // Caso C: ambiguidade (duas faixas "Farol" locais autorizadas) -> bloqueia até escolher manualmente
  const ambiguousLib = [
    ...incompleteLib,
    { recordingId: 'rec_farol_1', sourceRefId: 'web-local:rec_farol_1', title: 'Farol', artist: 'Artista A', album: 'A', durationMs: 120_000, available: true },
    { recordingId: 'rec_farol_2', sourceRefId: 'web-local:rec_farol_2', title: 'Farol', artist: 'Artista B', album: 'B', durationMs: 121_000, available: true },
  ];
  const planAmb = planShareRecovery(selection, ambiguousLib);
  assert.equal(planAmb.canApply, false);
  assert.equal(planAmb.ambiguousCount, 1);

  // Resolve ambiguidade do índice 1 manualmente
  const planResolved = planShareRecovery(selection, ambiguousLib, { resolutions: { 1: 'rec_farol_2' } });
  assert.equal(planResolved.canApply, true);
  assert.equal(planResolved.matchedCount, 3);

  // Sem confirmação ou sem revalidação no servidor -> bloqueia sempre
  const noConfirm = applyConfirmedShareSelection(queue, planResolved, { confirmed: false, serverRevalidated: true });
  assert.equal(noConfirm.ok, false);
  assert.equal(noConfirm.code, 'CONFIRMATION_REQUIRED');

  const noRevalidate = applyConfirmedShareSelection(queue, planResolved, { confirmed: true, serverRevalidated: false });
  assert.equal(noRevalidate.ok, false);
  assert.equal(noRevalidate.code, 'REVALIDATION_REQUIRED');
  assert.equal(queue.queue[0].recordingId, 'rec_atual');

  // Caso D: acesso revogado no servidor entre a prévia e a confirmação -> revalidação BLOQUEIA e preserva fila!
  server.setAccess(PROFILE_A, GROUP_FAMILIA, { read: false });
  await assert.rejects(
    () => groupShare.confirmAndApplyShareSelection({
      groupId: GROUP_FAMILIA,
      shareId,
      expectedDigest: selection.digest,
      queueEngine: queue,
      localLibrary: ambiguousLib,
      resolutions: { 1: 'rec_farol_2' },
      confirmed: true,
    }),
    (err) => err.code === 'FORBIDDEN' && err.serverCode === '42501',
  );
  assert.equal(queue.queue.length, 1);
  assert.equal(queue.queue[0].recordingId, 'rec_atual');

  // Restaura permissão e testa revalidação bem-sucedida + preservação de repetições A, B, A e snapshot anterior
  server.setAccess(PROFILE_A, GROUP_FAMILIA, { read: true });
  const getCallsBefore = server.calls.filter((c) => c.path === '/rest/v1/rpc/ouvira_share_get').length;

  const applied = await groupShare.confirmAndApplyShareSelection({
    groupId: GROUP_FAMILIA,
    shareId,
    expectedDigest: selection.digest,
    queueEngine: queue,
    localLibrary: ambiguousLib,
    resolutions: { 1: 'rec_farol_2' },
    confirmed: true,
  });
  const getCallsAfter = server.calls.filter((c) => c.path === '/rest/v1/rpc/ouvira_share_get').length;
  assert.equal(getCallsAfter, getCallsBefore + 1); // Revalidou no servidor antes de aplicar!
  assert.equal(applied.ok, true);
  assert.equal(applied.appliedCount, 3);
  assert.deepEqual(
    queue.queue.map((item) => item.recordingId),
    ['rec_vento', 'rec_farol_2', 'rec_vento'], // Ordem e repetição A, B, A preservadas!
  );
  assert.notEqual(queue.queue[0].occurrenceId, queue.queue[2].occurrenceId);
  assert.equal(queue.savedSessions.length, 1); // Fila anterior salva nas sessões
});

// =========================================================================
// 4. Privacidade em disco (somente RAM), isolamento de perfis e modo visitante
// =========================================================================

test('0.2.4: zero metadados de grupos em disco, isolamento estrito entre perfis e modo visitante sem rede', async () => {
  const server = createMockShareServer();
  const sessionStore = createMemoryStorage();
  const { syncClient, groupShare } = await createLinkedClient(server, { profileId: PROFILE_A, sessionStore });

  const shareId = '55555555-5555-4555-8555-555555555551';
  server.seedShare(GROUP_FAMILIA, {
    id: shareId,
    authorProfile: PROFILE_A,
    name: 'Seleção Secreta Ram',
    body: {
      items: [{ title: 'Faixa Apenas Memoria', artist: 'Grupo X', album: 'Disco Ram', durationMs: 100_000 }],
    },
  });

  await groupShare.listGroups();
  await groupShare.listShares(GROUP_FAMILIA);
  await groupShare.getShare(GROUP_FAMILIA, shareId);

  // Inspeciona TODO o conteúdo persistido em sessionStore: nenhum dado de grupo ou seleção pode existir lá!
  const persistedDump = sessionStore.keys().map((k) => `${k}=${sessionStore.getItem(k)}`).join('\n');
  assert.equal(persistedDump.includes('Família Estrada'), false);
  assert.equal(persistedDump.includes(GROUP_FAMILIA), false);
  assert.equal(persistedDump.includes('Seleção Secreta Ram'), false);
  assert.equal(persistedDump.includes('Faixa Apenas Memoria'), false);

  // Troca de perfil (Perfil A -> Perfil B) limpa imediatamente toda a RAM e nunca mistura perfis
  await syncClient.registerDevice({
    profileId: PROFILE_B,
    profileName: 'Perfil Bruno',
    deviceLabel: 'Ouvira Web Perfil B',
  });
  const snapAfterSwitch = groupShare.getPublicSnapshot();
  assert.equal(snapAfterSwitch.groupsLoaded, false);
  assert.equal(snapAfterSwitch.groups.length, 0);
  assert.equal(snapAfterSwitch.shares.length, 0);
  assert.equal(snapAfterSwitch.activeShare, null);

  // Perfil B lista apenas seus próprios grupos
  const groupsB = await groupShare.listGroups();
  assert.equal(groupsB.groups.length, 1);
  assert.equal(groupsB.groups[0].id, GROUP_B_ONLY);

  // Logout limpa tudo da RAM imediatamente
  await syncClient.logout();
  const snapAfterLogout = groupShare.getPublicSnapshot();
  assert.equal(snapAfterLogout.linked, false);
  assert.equal(snapAfterLogout.groups.length, 0);
  assert.equal(snapAfterLogout.activeShare, null);

  // Modo visitante (configuração vazia): zero chamadas de rede
  let networkCalls = 0;
  const visitorSync = new OuviraSyncClient({
    config: { supabaseUrl: '', supabaseAnonKey: '', redirectUrl: '' },
    fetchImpl: async () => {
      networkCalls += 1;
      throw new Error('Modo visitante nunca deve acessar a rede');
    },
    sessionStore: createMemoryStorage(),
  });
  const visitorShare = new OuviraGroupShareClient({ syncClient: visitorSync });
  await assert.rejects(() => visitorShare.listGroups(), /Selecione um perfil pessoal/);
  assert.equal(networkCalls, 0);
});

// =========================================================================
// 5. Casos de borda: respostas não-objeto, seleção alterada na revalidação e troca em voo
// =========================================================================

test('0.2.4: rejeita respostas não-objeto, detecta seleção alterada na revalidação e bloqueia mistura em troca de perfil em voo', async () => {
  const server = createMockShareServer();
  const shareId = '66666666-6666-4666-8666-666666666661';
  server.seedShare(GROUP_FAMILIA, {
    id: shareId,
    authorProfile: PROFILE_A,
    name: 'Seleção Original',
    body: {
      items: [{ title: 'Faixa Um', artist: 'Artista', album: 'Disco', durationMs: 120_000 }],
    },
  });

  const { syncClient, groupShare } = await createLinkedClient(server, { profileId: PROFILE_A });

  // Resposta não-objeto (array) é rejeitada conforme contrato ("Todas as respostas são objetos")
  server.nextHooks.push(({ rpc }) => (rpc === 'ouvira_org_list' ? makeJsonResponse(200, []) : null));
  await assert.rejects(() => groupShare.listGroups(), /objeto JSON único/);

  // Se o conteúdo mudar no servidor entre a prévia e a confirmação, bloqueia e preserva a fila
  const preview = await groupShare.getShare(GROUP_FAMILIA, shareId);
  server.seedShare(GROUP_FAMILIA, {
    id: shareId,
    authorProfile: PROFILE_A,
    name: 'Seleção Alterada',
    body: {
      items: [{ title: 'Outra Faixa', artist: 'Artista', album: 'Disco', durationMs: 120_000 }],
    },
  });

  const queue = new QueueEngine();
  queue.setQueue([{ recordingId: 'rec_keep', title: 'Mantida', artist: 'Local', album: '', durationMs: 90_000 }], 0);
  const lib = [
    { recordingId: 'rec_1', sourceRefId: 'web-local:rec_1', title: 'Faixa Um', artist: 'Artista', album: 'Disco', durationMs: 120_000, available: true },
    { recordingId: 'rec_2', sourceRefId: 'web-local:rec_2', title: 'Outra Faixa', artist: 'Artista', album: 'Disco', durationMs: 120_000, available: true },
  ];

  const changed = await groupShare.confirmAndApplyShareSelection({
    groupId: GROUP_FAMILIA,
    shareId,
    expectedDigest: preview.digest,
    queueEngine: queue,
    localLibrary: lib,
    confirmed: true,
  });
  assert.equal(changed.ok, false);
  assert.equal(changed.code, 'SELECTION_CHANGED');
  assert.equal(queue.queue[0].recordingId, 'rec_keep');

  // Troca de perfil durante uma chamada em voo descarta a resposta atrasada e nunca mistura perfis
  let releaseHook;
  const hookEntered = new Promise((resolve) => {
    server.nextHooks.push(async ({ rpc }) => {
      if (rpc !== 'ouvira_org_list') return null;
      resolve();
      await new Promise((r) => { releaseHook = r; });
      return makeJsonResponse(200, {
        groups: [{ id: GROUP_FAMILIA, name: 'Grupo Atrasado Perfil A', parent: null, role: 'MEMBER', until: null, members: 2 }],
      });
    });
  });

  const inFlight = groupShare.listGroups();
  await hookEntered;
  await syncClient.registerDevice({ profileId: PROFILE_B, profileName: 'Perfil Bruno', deviceLabel: 'Web B' });
  releaseHook();

  await assert.rejects(() => inFlight, (err) => err.code === 'LINK_CHANGED' || err.code === 'PROFILE_CHANGED');
  assert.equal(groupShare.getPublicSnapshot().groups.length, 0);
});
