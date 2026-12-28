import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { QueueEngine } from '../../web/src/logic.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';
import {
  PlaylistIntegrationsStore,
  createMemoryIntegrationsStorage,
  parseImportFile,
} from '../../web/src/playlist-integrations.mjs';
import {
  AvailabilityStatus,
  BatchStatus,
  DownloadItemStatus,
  OFFLINE_STORAGE_PREFIX,
  OfflineDownloadError,
  OfflineDownloadsManager,
  applyConfirmedOfflinePlayback,
  createMemoryOfflineStorage,
  createMemoryOfflineVault,
  filterManagedCopies,
  formatBytesPt,
  isLocalAuthorizedAudioSource,
  planOfflineOnlyPlayback,
} from '../../web/src/offline-downloads.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

function makeLocalTrack(id, title, artist, album, sizeBytes = 4096, extra = {}) {
  const bytes = new Uint8Array(sizeBytes);
  for (let i = 0; i < Math.min(sizeBytes, 32); i += 1) bytes[i] = (i + id.charCodeAt(id.length - 1)) & 0xff;
  const blob = new Blob([bytes], { type: 'audio/wav' });
  Object.defineProperty(blob, 'name', { value: `${artist} - ${title}.wav`, configurable: true });
  Object.defineProperty(blob, 'lastModified', { value: extra.lastModified ?? 1_700_000_000_000, configurable: true });
  return {
    recordingId: id,
    sourceRefId: `web-local:${id}`,
    title,
    artist,
    album,
    fileName: `${artist} - ${title}.wav`,
    durationMs: extra.durationMs ?? 180_000,
    file: blob,
    lyrics: extra.lyrics ?? [],
    available: true,
    ...extra,
  };
}

function makeFakeUrlApi() {
  let seq = 0;
  const active = new Map();
  const revoked = [];
  return {
    active,
    revoked,
    createObjectURL(blob) {
      seq += 1;
      const url = `blob:ouvira-test/${seq}`;
      active.set(url, blob);
      return url;
    },
    revokeObjectURL(url) {
      active.delete(url);
      revoked.push(url);
    },
  };
}

test('0.3.0 versão, ausência total de rede em offline-downloads.mjs e bloqueio de áudio remoto', async () => {
  assert.equal(WEB_VERSION, '0.3.0');
  assert.equal(formatBytesPt(0), '0 B');
  assert.equal(formatBytesPt(1536), '1,5 KB');

  const source = await fs.readFile(path.join(WEB_DIR, 'src', 'offline-downloads.mjs'), 'utf8');
  const executable = source
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/\/\/.*$/gm, '');
  assert.equal(/\bfetch\b|\bXMLHttpRequest\b|\bWebSocket\b|\bEventSource\b|\bsendBeacon\b/.test(executable), false);

  const origFetch = globalThis.fetch;
  let fetchCalled = false;
  globalThis.fetch = () => {
    fetchCalled = true;
    throw new Error('Rede proibida no módulo de Downloads 0.3.0');
  };

  try {
    const vault = createMemoryOfflineVault();
    const storage = createMemoryOfflineStorage();
    const mgr = new OfflineDownloadsManager({ vault, storage });
    await mgr.loadScope();
    mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' });

    // Rejeita fontes remotas / URLs de internet / faixas sem Blob local
    const remoteTrack = {
      recordingId: 'rec_remote_01',
      title: 'Faixa Remota',
      artist: 'Servidor',
      album: 'Nuvem',
      remoteUrl: 'https://cdn.example.com/audio.mp3',
      file: new Blob([new Uint8Array(1024)], { type: 'audio/mpeg' }),
    };
    const streamRefTrack = {
      recordingId: 'rec_remote_02',
      title: 'Stream',
      artist: 'Rádio',
      album: 'Ao Vivo',
      sourceRefId: 'https://stream.example.com/live.aac',
      file: new Blob([new Uint8Array(1024)], { type: 'audio/aac' }),
    };
    assert.equal(isLocalAuthorizedAudioSource(remoteTrack), false);
    assert.equal(isLocalAuthorizedAudioSource(streamRefTrack), false);

    const res = await mgr.enqueueTracks([remoteTrack, streamRefTrack], {
      label: 'Tentativa remota',
      expectedScopeId: 'guest',
    });
    assert.equal(res.queuedCount, 0);
    assert.equal(res.rejectedCount, 2);
    assert.equal(mgr.listManagedCopies().length, 0);
    assert.equal(fetchCalled, false);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('0.3.0 Consentimento explícito obrigatório, sanitização contra tokens/caminhos/e-mails e verificação de cota/espaço', async () => {
  const vault = createMemoryOfflineVault({
    quotaBytes: 50_000,
    baseUsageBytes: 10_000,
  });
  const storage = createMemoryOfflineStorage();
  const mgr = new OfflineDownloadsManager({
    vault,
    storage,
    safetyReserveBytes: 5_000, // 10% de 50_000 = 5_000 -> livres para download = 35_000
  });
  await mgr.loadScope();

  assert.equal(mgr.isConsentGranted(), false);
  const trackSmall = makeLocalTrack('rec_small', 'Coração', 'Lina', 'Verão', 12_000);

  // Sem consentimento -> bloqueado
  await assert.rejects(
    () => mgr.enqueueTracks([trackSmall], { expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'CONSENT_REQUIRED',
  );

  // Sem confirmação explícita -> bloqueado
  assert.throws(
    () => mgr.grantConsent({ confirmed: false, expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'CONFIRMATION_REQUIRED',
  );

  mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' });
  assert.equal(mgr.isConsentGranted(), true);

  // Verifica cota antes de baixar
  const q1 = await mgr.checkQuota();
  assert.equal(q1.quotaBytes, 50_000);
  assert.equal(q1.usageBytes, 10_000);
  assert.equal(q1.availableBytes, 40_000);
  assert.equal(q1.safetyReserveBytes, 5_000);
  assert.equal(q1.usableForDownloadsBytes, 35_000);
  assert.equal(mgr.canFitBytes(12_000, q1).ok, true);
  assert.equal(mgr.canFitBytes(40_000, q1).ok, false);

  // Sanitização bloqueia caminhos, tokens e e-mails em metadados persistidos
  const dirtyTrack = makeLocalTrack(
    'rec_dirty',
    'C:\\Users\\Rafael\\Musicas\\segredo.mp3',
    'Bearer eyJhbGciOiJIUzI1NiJ9.aaaaaaaaaa.bbbbbbbbbb',
    'sigilo@example.com',
    8_000,
  );
  dirtyTrack.fileName = '/home/rafael/musicas/Vento Sul.wav';

  const bigTrack = makeLocalTrack('rec_too_big', 'Sinfonia Gigante', 'Orquestra', 'Completo', 40_000);

  const batchRes = await mgr.enqueueTracks([trackSmall, dirtyTrack, bigTrack], {
    label: 'Teste cota e privacidade',
    expectedScopeId: 'guest',
  });
  assert.equal(batchRes.queuedCount, 2);
  assert.equal(batchRes.rejectedCount, 1);
  assert.equal(mgr.listManagedCopies().length, 2);
  assert.equal(mgr.hasCopy('rec_too_big'), false);
  assert.equal(batchRes.batch.failedCount, 1);
  assert.match(batchRes.batch.items.find((i) => i.recordingId === 'rec_too_big').error, /Espaço insuficiente/i);

  // Confere que nada sensível foi gravado no cofre IndexedDB nem no storage
  const rawRecords = vault.getRawRecords();
  const dumpedVault = JSON.stringify(rawRecords.map(({ blob: _b, ...meta }) => meta));
  assert.equal(dumpedVault.includes('C:\\Users'), false);
  assert.equal(dumpedVault.includes('/home/rafael'), false);
  assert.equal(dumpedVault.includes('eyJhbGci'), false);
  assert.equal(dumpedVault.includes('sigilo@example.com'), false);
  assert.equal(rawRecords.find((r) => r.recordingId === 'rec_dirty').fileName, 'Vento Sul.wav');

  const dumpedStorage = JSON.stringify(storage.dump());
  assert.equal(dumpedStorage.includes('eyJhbGci'), false);
  assert.equal(dumpedStorage.includes('C:\\Users'), false);
});

test('0.3.0 Controle em lote: progresso, pausar, continuar, cancelar e repetir falhas', async () => {
  let yieldCount = 0;
  let onYieldHook = null;
  const vault = createMemoryOfflineVault({
    quotaBytes: 5_000_000,
    failRecordingIds: ['rec_b'],
  });
  const storage = createMemoryOfflineStorage();
  const mgr = new OfflineDownloadsManager({
    vault,
    storage,
    stepYield: async () => {
      yieldCount += 1;
      if (typeof onYieldHook === 'function') {
        await onYieldHook(yieldCount);
      }
    },
  });
  await mgr.loadScope();
  mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' });

  const tA = makeLocalTrack('rec_a', 'Aurora', 'Lina', 'Disco 1', 10_000);
  const tB = makeLocalTrack('rec_b', 'Brisa', 'Lina', 'Disco 1', 12_000);
  const tC = makeLocalTrack('rec_c', 'Cais', 'Lina', 'Disco 1', 14_000);

  // Pausa ao iniciar o segundo item
  onYieldHook = (n) => {
    if (n === 2) mgr.pauseBatch();
  };

  await mgr.enqueueTracks([tA, tB, tC], { label: 'Lote Pausável', expectedScopeId: 'guest' });
  const pausedSnap = mgr.getBatchSnapshot();
  assert.equal(pausedSnap.status, BatchStatus.PAUSED);
  assert.equal(pausedSnap.completedCount, 1);
  assert.equal(pausedSnap.pendingCount, 2);
  assert.equal(mgr.hasCopy('rec_a'), true);
  assert.equal(mgr.hasCopy('rec_b'), false);
  assert.equal(mgr.hasCopy('rec_c'), false);

  // Continua lote: rec_b falha por erro simulado, rec_c conclui!
  onYieldHook = null;
  await mgr.resumeBatch({ expectedScopeId: 'guest' });
  const afterResume = mgr.getBatchSnapshot();
  assert.equal(afterResume.status, BatchStatus.COMPLETED_WITH_ERRORS);
  assert.equal(afterResume.completedCount, 2);
  assert.equal(afterResume.failedCount, 1);
  assert.equal(mgr.hasCopy('rec_c'), true);
  assert.equal(mgr.hasCopy('rec_b'), false);

  // Corrige falha transitória e repete apenas falhas
  vault.setFailRecording('rec_b', false);
  const retryRes = await mgr.retryFailed({
    libraryById: new Map([tA, tB, tC].map((t) => [t.recordingId, t])),
    expectedScopeId: 'guest',
  });
  assert.equal(retryRes.ok, true);
  assert.equal(retryRes.retriedCount, 1);
  assert.equal(retryRes.batch.status, BatchStatus.COMPLETED);
  assert.equal(retryRes.batch.progressPct, 100);
  assert.equal(mgr.hasCopy('rec_b'), true);

  // Cancelamento em voo preserva cópias anteriores e marca pendentes como canceladas
  const tD = makeLocalTrack('rec_d', 'Duna', 'Caio', 'Disco 2', 10_000);
  const tE = makeLocalTrack('rec_e', 'Eco', 'Caio', 'Disco 2', 10_000);
  yieldCount = 0;
  onYieldHook = (n) => {
    if (n === 1) mgr.cancelBatch();
  };
  await mgr.enqueueTracks([tD, tE], { label: 'Lote Cancelável', expectedScopeId: 'guest' });
  const canceledSnap = mgr.getBatchSnapshot();
  assert.equal(canceledSnap.status, BatchStatus.CANCELED);
  assert.equal(canceledSnap.canceledCount, 2);
  assert.equal(mgr.hasCopy('rec_d'), false);
  assert.equal(mgr.hasCopy('rec_a'), true);
});

test('0.3.0 Listas importadas (0.2.6) Sempre offline por escopo, reavaliação sem loops e preservação de A B A e pendências', async () => {
  const intStorage = createMemoryIntegrationsStorage();
  const intStore = new PlaylistIntegrationsStore({ storage: intStorage });
  const doc = parseImportFile('viagem.json', JSON.stringify({
    name: 'Estrada A B A',
    items: [
      { track: { trackName: 'Vento Sul', artistName: 'Caio Serra', albumName: 'Horizonte', duration_ms: 180_000 } },
      { track: { trackName: 'Faixa Pendente', artistName: 'Desconhecido', albumName: '' } },
      { track: { trackName: 'Maré Alta', artistName: 'Nora Luz', albumName: 'Costa', duration_ms: 200_000 } },
      { track: { trackName: 'Vento Sul', artistName: 'Caio Serra', albumName: 'Horizonte', duration_ms: 180_000 } },
    ],
  }));
  const savedPlaylist = intStore.add(doc.lists[0].draft(), { confirmed: true }).saved;

  const vault = createMemoryOfflineVault({ quotaBytes: 5_000_000 });
  const offStorage = createMemoryOfflineStorage();
  let putCalls = 0;
  const wrappedVault = {
    ...vault,
    async putCopy(rec) {
      putCalls += 1;
      return vault.putCopy(rec);
    },
  };

  let onChangeCalls = 0;
  const mgr = new OfflineDownloadsManager({
    vault: wrappedVault,
    storage: offStorage,
    onChange: () => {
      onChangeCalls += 1;
    },
  });
  await mgr.loadScope();

  // Sem consentimento -> não permite marcar Sempre offline
  assert.throws(
    () => mgr.setPlaylistAlwaysOffline(savedPlaylist, true, { confirmed: true, expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'CONSENT_REQUIRED',
  );

  mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' });

  // Sem confirmação explícita -> não permite marcar Sempre offline
  assert.throws(
    () => mgr.setPlaylistAlwaysOffline(savedPlaylist, true, { confirmed: false, expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'CONFIRMATION_REQUIRED',
  );

  // Com confirmação explícita -> regra persiste no escopo
  mgr.setPlaylistAlwaysOffline(savedPlaylist, true, { confirmed: true, expectedScopeId: 'guest' });
  assert.equal(mgr.isPlaylistAlwaysOffline(savedPlaylist.id), true);

  // Fase 1: usuário abre apenas "Vento Sul" (presente 2x na playlist A B A)
  const vento = makeLocalTrack('rec_vento', 'Vento Sul', 'Caio Serra', 'Horizonte', 15_000);
  const re1 = await mgr.reevaluateAlwaysOfflinePlaylists({
    playlists: intStore.list(),
    library: [vento],
    expectedScopeId: 'guest',
  });
  assert.equal(re1.ran, true);
  assert.equal(re1.queuedCount, 1); // deduplicado no IndexedDB (1 blob)
  assert.equal(putCalls, 1);

  // Repetir reavaliação com a mesma biblioteca -> ZERO novas gravações (anti-loop!)
  const re2 = await mgr.reevaluateAlwaysOfflinePlaylists({
    playlists: intStore.list(),
    library: [vento],
    expectedScopeId: 'guest',
  });
  assert.equal(re2.queuedCount, 0);
  assert.equal(re2.reason, 'up_to_date');
  assert.equal(putCalls, 1);

  // Fase 2: usuário carrega "Maré Alta" que falha uma vez -> reavaliação subsequente NÃO entra em loop!
  const mare = makeLocalTrack('rec_mare', 'Maré Alta', 'Nora Luz', 'Costa', 16_000, { durationMs: 200_000 });
  vault.setFailRecording('rec_mare', true);
  const reFail1 = await mgr.reevaluateAlwaysOfflinePlaylists({
    playlists: intStore.list(),
    library: [vento, mare],
    expectedScopeId: 'guest',
  });
  assert.equal(reFail1.queuedCount, 1);
  assert.equal(putCalls, 2);
  assert.equal(mgr.hasCopy('rec_mare'), false);

  const reFail2 = await mgr.reevaluateAlwaysOfflinePlaylists({
    playlists: intStore.list(),
    library: [vento, mare],
    expectedScopeId: 'guest',
  });
  assert.equal(reFail2.queuedCount, 0);
  assert.equal(putCalls, 2); // Anti-loop garantiu que não tentou de novo sozinho!

  // Quando o usuário autoriza repetir falhas após resolver o erro, copia com sucesso
  vault.setFailRecording('rec_mare', false);
  const reRetry = await mgr.reevaluateAlwaysOfflinePlaylists({
    playlists: intStore.list(),
    library: [vento, mare],
    expectedScopeId: 'guest',
    allowRetryFailed: true,
  });
  assert.equal(reRetry.queuedCount, 1);
  assert.equal(mgr.hasCopy('rec_mare'), true);

  // Relatório de disponibilidade preserva A B A e pendência!
  const queue = new QueueEngine();
  queue.setQueue([vento, mare, vento], 0);
  const report = mgr.buildAvailabilityReport({
    queue,
    playlists: intStore.list(),
    library: [vento, mare],
  });
  assert.equal(report.queue.totalOccurrences, 3);
  assert.equal(report.queue.offlineReadyOccurrences, 3);
  assert.equal(report.queue.occurrences[0].recordingId, 'rec_vento');
  assert.equal(report.queue.occurrences[2].recordingId, 'rec_vento');
  assert.notEqual(report.queue.occurrences[0].occurrenceId, report.queue.occurrences[2].occurrenceId);

  const plRep = report.playlists[0];
  assert.equal(plRep.alwaysOffline, true);
  assert.equal(plRep.totalOccurrences, 4);
  assert.equal(plRep.offlineReadyOccurrences, 3); // Vento (0), Maré (2), Vento (3)
  assert.equal(plRep.pendingOccurrences, 1); // Faixa Pendente (1) preservada!
  assert.equal(intStore.getById(savedPlaylist.id).entries.length, 4);
  assert.ok(onChangeCalls > 0);
});

test('0.3.0 Reinício sem reabrir arquivos: hidrata cópias offline, reproduz e preserva fila A B A', async () => {
  const vault = createMemoryOfflineVault({ quotaBytes: 10_000_000 });
  const storage = createMemoryOfflineStorage();
  const urlApi1 = makeFakeUrlApi();

  // Sessão 1: salva cópias no IndexedDB e grava checkpoint A, B, A
  const mgr1 = new OfflineDownloadsManager({ vault, storage, urlApi: urlApi1 });
  await mgr1.loadScope();
  mgr1.grantConsent({ confirmed: true, expectedScopeId: 'guest' });
  const tA = makeLocalTrack('rec_a', 'Aurora', 'Lina', 'Estúdio', 8192, {
    lyrics: [{ time: 1000, line: 'Verso offline' }],
  });
  const tB = makeLocalTrack('rec_b', 'Brisa', 'Caio', 'Estúdio', 6144);
  const tC = makeLocalTrack('rec_c', 'Somente Sessão', 'Nora', 'Estúdio', 4096);
  await mgr1.enqueueTracks([tA, tB], { expectedScopeId: 'guest' });

  const q1 = new QueueEngine();
  q1.setQueue([tA, tC, tB, tA], 1);
  q1.positionMs = 23_000;
  const checkpoint = q1.toCheckpoint();

  // Sessão 2 (após reiniciar navegador — zero arquivos abertos no SO!)
  const urlApi2 = makeFakeUrlApi();
  const mgr2 = new OfflineDownloadsManager({ vault, storage, urlApi: urlApi2 });
  await mgr2.loadScope();

  assert.equal(mgr2.isConsentGranted(), true);
  assert.equal(mgr2.listManagedCopies().length, 2);

  // Hidrata biblioteca a partir do IndexedDB sem reabrir arquivos
  const { library, byRecordingId } = mgr2.reconcileLibraryTracks([]);
  assert.equal(library.length, 2);
  assert.equal(byRecordingId.get('rec_a').file, null);
  assert.equal(byRecordingId.get('rec_a').managedOffline, true);
  assert.equal(byRecordingId.get('rec_a').lyrics.length, 1);

  // Reproduz diretamente do IndexedDB (Blob + Object URL gerenciada)
  const playable = await mgr2.createManagedObjectUrl('rec_a', { expectedScopeId: 'guest' });
  assert.ok(playable);
  assert.equal(playable.blob.size, 8192);
  assert.equal(mgr2.getActiveObjectUrlCount(), 1);
  assert.equal(urlApi2.active.size, 1);

  // Relatório na Sessão 2 após reinício com fila A, C(indisponível), B, A
  const q2 = new QueueEngine(checkpoint);
  const report2 = mgr2.buildAvailabilityReport({ queue: q2, library });
  assert.equal(report2.queue.totalOccurrences, 4);
  assert.equal(report2.queue.offlineReadyOccurrences, 3);
  assert.equal(report2.queue.unavailableOccurrences, 1);
  assert.equal(report2.queue.occurrences[1].status, AvailabilityStatus.UNAVAILABLE);

  // Reprodução somente offline confirmada preserva A B A e salva fila anterior
  const plan = planOfflineOnlyPlayback(report2.queue.occurrences, {
    byRecordingId,
    hasOfflineCopy: (id) => mgr2.hasCopy(id),
  });
  assert.equal(plan.playableCount, 3);
  assert.equal(plan.skippedCount, 1);

  const denied = applyConfirmedOfflinePlayback(q2, plan, { confirmed: false });
  assert.equal(denied.ok, false);
  assert.equal(q2.queue.length, 4);

  const applied = applyConfirmedOfflinePlayback(q2, plan, { confirmed: true });
  assert.equal(applied.ok, true);
  assert.deepEqual(q2.queue.map((x) => x.recordingId), ['rec_a', 'rec_b', 'rec_a']);
  assert.notEqual(q2.queue[0].occurrenceId, q2.queue[2].occurrenceId);
  assert.equal(q2.savedSessions.length, 1);
  assert.equal(q2.savedSessions[0].queue.length, 4);

  // Filtro sem acentos nas cópias gerenciadas
  assert.equal(filterManagedCopies(mgr2.listManagedCopies(), 'estudio aurora').length, 1);
});

test('0.3.0 Remoção apenas de cópias gerenciadas após confirmação e isolamento estrito entre visitante, conta e perfis', async () => {
  const vault = createMemoryOfflineVault({ quotaBytes: 10_000_000 });
  const storage = createMemoryOfflineStorage();
  const urlApi = makeFakeUrlApi();

  const guestSnap = { authenticated: false, user: null, activeProfile: null };
  const accountOnlySnap = { authenticated: true, user: { id: 'usr-9', email: 'privado@example.com' }, activeProfile: null };
  const profileASnap = {
    authenticated: true,
    user: { id: 'usr-9', email: 'privado@example.com' },
    activeProfile: { id: 'prof-a', name: 'Rafael' },
  };
  const profileBSnap = {
    authenticated: true,
    user: { id: 'usr-9', email: 'privado@example.com' },
    activeProfile: { id: 'prof-b', name: 'Convidado' },
  };

  // Injeta registro NÃO gerenciado no cofre para garantir que nunca seja removido
  vault.injectUnmanagedRecord('guest::rec_unmanaged', {
    scopeId: 'guest',
    recordingId: 'rec_unmanaged',
    managed: false,
    title: 'Registro externo',
    sizeBytes: 100,
  });

  const mgr = new OfflineDownloadsManager({ vault, storage, urlApi, initialScope: guestSnap });
  await mgr.loadScope();
  mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' });

  const tGuest = makeLocalTrack('rec_guest', 'Faixa Visitante', 'Artista G', 'Álbum G', 4096);
  await mgr.enqueueTracks([tGuest], { expectedScopeId: 'guest' });
  await mgr.createManagedObjectUrl('rec_guest', { expectedScopeId: 'guest' });
  assert.equal(mgr.getActiveObjectUrlCount(), 1);
  assert.equal(urlApi.active.size, 1);

  // Recusa remover sem confirmação
  await assert.rejects(
    () => mgr.removeManagedCopy('rec_guest', { confirmed: false, expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'CONFIRMATION_REQUIRED',
  );
  // Recusa remover registro não gerenciado
  await assert.rejects(
    () => mgr.removeManagedCopy('rec_unmanaged', { confirmed: true, expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'NOT_MANAGED',
  );

  // Troca Visitante -> Conta (sem perfil): revoga URLs de objeto e isola cópias!
  const swAccount = await mgr.setScope(accountOnlySnap);
  assert.equal(swAccount.changed, true);
  assert.equal(swAccount.revokedUrls, 1);
  assert.equal(urlApi.active.size, 0);
  assert.equal(mgr.getActiveObjectUrlCount(), 0);
  assert.equal(mgr.isConsentGranted(), false);
  assert.equal(mgr.listManagedCopies().length, 0);

  // Conta (sem perfil) não lê cópia do Visitante
  assert.equal(await mgr.getPlayableBlob('rec_guest'), null);

  // Troca Conta -> Perfil A
  await mgr.setScope(profileASnap);
  assert.equal(mgr.getScope().scopeId, 'profile_prof-a');
  // Guarda de escopo bloqueia ação com expectedScopeId antigo
  assert.throws(
    () => mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' }),
    (err) => err instanceof OfflineDownloadError && err.code === 'SCOPE_MISMATCH',
  );
  mgr.grantConsent({ confirmed: true, expectedScopeId: 'profile_prof-a' });
  const tProfA = makeLocalTrack('rec_profa', 'Faixa Perfil A', 'Artista A', 'Álbum A', 5120);
  await mgr.enqueueTracks([tProfA], { expectedScopeId: 'profile_prof-a' });
  await mgr.createManagedObjectUrl('rec_profa', { expectedScopeId: 'profile_prof-a' });
  assert.equal(urlApi.active.size, 1);

  // Hidrata biblioteca do Perfil A
  const libA = mgr.reconcileLibraryTracks([]);
  assert.equal(libA.library.length, 1);
  assert.equal(libA.library[0].recordingId, 'rec_profa');

  // Troca Perfil A -> Perfil B: revoga Object URL do Perfil A e limpa biblioteca somente-offline do Perfil A!
  const swB = await mgr.setScope(profileBSnap);
  assert.equal(swB.changed, true);
  assert.equal(swB.revokedUrls, 1);
  assert.equal(urlApi.active.size, 0);
  assert.equal(mgr.listManagedCopies().length, 0);

  const libB = mgr.reconcileLibraryTracks(libA.library);
  assert.equal(libB.library.length, 0); // Cópia offline do Perfil A foi removida da memória!

  // Logout (volta para Visitante): cópia do Visitante intacta e Perfil A intacto no cofre
  await mgr.setScope(guestSnap);
  assert.equal(mgr.listManagedCopies().length, 1);
  assert.equal(mgr.hasCopy('rec_guest'), true);

  // Remoção de todas as cópias gerenciadas do Visitante após confirmação:
  // preserva registro não gerenciado e preserva cópia do Perfil A!
  const clearGuest = await mgr.removeAllManagedCopies({ confirmed: true, expectedScopeId: 'guest' });
  assert.equal(clearGuest.removedCount, 1);
  assert.equal(mgr.listManagedCopies().length, 0);
  assert.ok(vault.getRawRecords().some((r) => r.key === 'guest::rec_unmanaged'));
  assert.ok(vault.getRawRecords().some((r) => r.key === 'profile_prof-a::rec_profa'));

  // Confere que nenhuma chave/valor no storage contém e-mail privado
  for (const [k, v] of Object.entries(storage.dump())) {
    assert.ok(k.startsWith(OFFLINE_STORAGE_PREFIX));
    assert.equal(k.includes('privado@example.com'), false);
    assert.equal(v.includes('privado@example.com'), false);
  }
});

test('0.3.0 Regressão: troca de escopo em voo cancela lote sem vazar cópia, QuotaExceededError durante escrita e AudioEngine.clear() revoga Object URL', async () => {
  // 1) Troca de escopo durante lote em voo cancela lote e impede vazamento para o novo escopo
  const vault = createMemoryOfflineVault({ quotaBytes: 10_000_000 });
  const storage = createMemoryOfflineStorage();
  const guestSnap = { authenticated: false, user: null, activeProfile: null };
  const profileBSnap = {
    authenticated: true,
    user: { id: 'usr-9', email: 'sigilo@example.com' },
    activeProfile: { id: 'prof-b', name: 'Perfil B' },
  };

  let switched = false;
  let mgr;
  mgr = new OfflineDownloadsManager({
    vault,
    storage,
    initialScope: guestSnap,
    stepYield: async () => {
      if (!switched) {
        switched = true;
        await mgr.setScope(profileBSnap);
      }
    },
  });
  await mgr.loadScope();
  mgr.grantConsent({ confirmed: true, expectedScopeId: 'guest' });
  const t1 = makeLocalTrack('rec_inflight', 'Em Voo', 'Artista', 'Álbum', 4096);
  await mgr.enqueueTracks([t1], { expectedScopeId: 'guest' });
  assert.equal(mgr.getScope().scopeId, 'profile_prof-b');
  assert.equal(mgr.listManagedCopies().length, 0);
  assert.equal(vault.getRawRecords().length, 0);

  // 2) QuotaExceededError lançado durante putCopy (mesmo sem estimativa prévia) falha com mensagem clara e preserva anteriores
  const vaultQuota = createMemoryOfflineVault({ quotaBytes: 12_000, baseUsageBytes: 0 });
  const mgrQuota = new OfflineDownloadsManager({
    vault: vaultQuota,
    storage: createMemoryOfflineStorage(),
    estimateStorage: async () => ({ usage: 0, quota: 0 }), // simula navegador sem cota prévia
    safetyReserveBytes: 0,
  });
  await mgrQuota.loadScope();
  mgrQuota.grantConsent({ confirmed: true, expectedScopeId: 'guest' });
  const okTrack = makeLocalTrack('rec_ok', 'Cabe', 'Artista', 'Álbum', 8_000);
  const overflowTrack = makeLocalTrack('rec_over', 'Estoura Cota', 'Artista', 'Álbum', 8_000);
  const qRes = await mgrQuota.enqueueTracks([okTrack, overflowTrack], { expectedScopeId: 'guest' });
  assert.equal(qRes.batch.status, BatchStatus.COMPLETED_WITH_ERRORS);
  assert.equal(mgrQuota.hasCopy('rec_ok'), true);
  assert.equal(mgrQuota.hasCopy('rec_over'), false);
  assert.match(qRes.batch.items[1].error, /cota excedida|espaço insuficiente/i);

  // 3) AudioEngine.clear() pausa áudio, limpa src e revoga Object URL ativa
  const { AudioEngine } = await import('../../web/src/audio-engine.mjs');
  const origAudio = globalThis.Audio;
  const origCreate = URL.createObjectURL;
  const origRevoke = URL.revokeObjectURL;
  const revokedUrls = [];
  let pausedCount = 0;
  let removedSrc = false;
  let playStates = [];

  globalThis.Audio = class FakeAudio extends EventTarget {
    constructor() {
      super();
      this.src = '';
      this.paused = false;
      this.currentTime = 12;
      this.duration = 120;
      this.volume = 1;
      this.readyState = 1;
    }
    load() {}
    pause() {
      this.paused = true;
      pausedCount += 1;
    }
    removeAttribute(attr) {
      if (attr === 'src') {
        removedSrc = true;
        this.src = '';
      }
    }
  };
  URL.createObjectURL = () => 'blob:ouvira-clear-test/1';
  URL.revokeObjectURL = (u) => {
    revokedUrls.push(u);
  };

  try {
    const engine = new AudioEngine({
      onPlayState: (s) => playStates.push(s),
    });
    await engine.loadBlobOrFile(new Blob([new Uint8Array(64)], { type: 'audio/wav' }), 0);
    assert.equal(engine.currentUrl, 'blob:ouvira-clear-test/1');

    engine.clear();
    assert.equal(engine.currentUrl, null);
    assert.equal(pausedCount, 1);
    assert.equal(removedSrc, true);
    assert.deepEqual(revokedUrls, ['blob:ouvira-clear-test/1']);
    assert.equal(playStates.at(-1), 'idle');

    // A troca de perfil pode acontecer antes dos metadados da faixa anterior.
    engine.audio.readyState = 0;
    const pending = engine.loadBlobOrFile(new Blob(['test']), 30000);
    engine.clear();
    await pending;
    engine.audio.currentTime = 0;
    engine.audio.dispatchEvent(new Event('loadedmetadata'));
    assert.equal(engine.audio.currentTime, 0);
    assert.equal(engine.currentUrl, null);
  } finally {
    globalThis.Audio = origAudio;
    URL.createObjectURL = origCreate;
    URL.revokeObjectURL = origRevoke;
  }
});
