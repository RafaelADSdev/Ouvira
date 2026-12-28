/**
 * Testes comportamentais de Ouvira Web 0.9.0:
 * - Navegação agrupada, busca localizável por palavras-chave, teclado e celular.
 * - Estados vazios acionáveis em pt-BR (busca sem resultado vs biblioteca vazia vs favoritas/fila).
 * - Gargalos reais de listas grandes: janelamento/paginação, índice de busca sem acentos
 *   e fila de leitura de duração com concorrência limitada, lotes e cancelamento.
 * - Estabilidade de reprodução e escopo: pausa de play abortado, supressão de erro espúrio no clear(),
 *   sequência monotônica contra trocas concorrentes e limpeza de temporizador de sono ao trocar perfil.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  MOBILE_QUICK_VIEWS,
  NAV_GROUPS,
  allNavIds,
  describeEmptyState,
  filterNavGroups,
  findNavItem,
  nextNavFocusIndex,
} from '../../web/src/nav-catalog.mjs';
import {
  DEFAULT_QUEUE_PAGE_SIZE,
  DEFAULT_TRACK_PAGE_SIZE,
  DurationProbeQueue,
  TrackSearchIndex,
  clampPage,
  pageForItemIndex,
  slicePage,
} from '../../web/src/list-window.mjs';
import { AudioEngine } from '../../web/src/audio-engine.mjs';
import { QueueEngine } from '../../web/src/logic.mjs';
import { OuviraWebApp } from '../../web/src/app.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

test('0.9.0 Navegação agrupada: cobre todas as 17 seções, localiza por palavras-chave sem acentos e suporta teclado', () => {
  assert.equal(WEB_VERSION, '0.9.0');
  assert.equal(NAV_GROUPS.length, 4);

  const ids = allNavIds();
  assert.equal(ids.length, 17);
  assert.equal(new Set(ids).size, 17);

  for (const expected of [
    'songs', 'albums', 'artists', 'folders', 'favorites', 'library',
    'queue', 'audio', 'sessions', 'dj', 'listening',
    'downloads', 'integrations', 'recognition',
    'connect', 'sync', 'groups',
  ]) {
    assert.ok(findNavItem(expected), `Seção ${expected} precisa estar catalogada`);
  }

  // Atalhos rápidos no celular apontam para seções válidas
  for (const quickId of MOBILE_QUICK_VIEWS) {
    assert.ok(findNavItem(quickId));
  }

  // Busca sem acentos por nome, grupo e palavras-chave
  const eqSearch = filterNavGroups('equalizador');
  assert.equal(eqSearch.totalMatches, 1);
  assert.equal(eqSearch.groups[0].items[0].id, 'audio');

  const backupSearch = filterNavGroups('duplicatas');
  assert.equal(backupSearch.totalMatches, 1);
  assert.equal(backupSearch.groups[0].items[0].id, 'library');

  const micSearch = filterNavGroups('microfone');
  assert.equal(micSearch.totalMatches, 1);
  assert.equal(micSearch.groups[0].items[0].id, 'recognition');

  const travelSearch = filterNavGroups('Viágem');
  assert.equal(travelSearch.totalMatches, 1);
  assert.equal(travelSearch.groups[0].items[0].id, 'downloads');

  const m3uSearch = filterNavGroups('spotify');
  assert.equal(m3uSearch.totalMatches, 1);
  assert.equal(m3uSearch.groups[0].items[0].id, 'integrations');

  const remoteSearch = filterNavGroups('parear');
  assert.equal(remoteSearch.totalMatches, 1);
  assert.equal(remoteSearch.groups[0].items[0].id, 'connect');

  const emptySearch = filterNavGroups('nao-existe-secao-xyz');
  assert.equal(emptySearch.totalMatches, 0);
  assert.equal(emptySearch.groups.length, 0);

  // Movimentação por teclado com wrap-around e limites
  assert.equal(nextNavFocusIndex(0, 'ArrowDown', 5), 1);
  assert.equal(nextNavFocusIndex(4, 'ArrowDown', 5), 0);
  assert.equal(nextNavFocusIndex(0, 'ArrowUp', 5), 4);
  assert.equal(nextNavFocusIndex(2, 'Home', 5), 0);
  assert.equal(nextNavFocusIndex(2, 'End', 5), 4);
  assert.equal(nextNavFocusIndex(1, 'Enter', 5), -1);
  assert.equal(nextNavFocusIndex(0, 'ArrowDown', 0), -1);
});

test('0.9.0 Estados vazios acionáveis diferenciam busca sem resultado, biblioteca vazia, favoritas e fila', () => {
  const emptyLib = describeEmptyState('songs', { query: '', libraryCount: 0 });
  assert.equal(emptyLib.kind, 'library-empty');
  assert.deepEqual(emptyLib.actions.map((a) => a.id), ['files', 'folder', 'demo']);
  assert.match(emptyLib.body, /Google Drive/);
  assert.match(emptyLib.body, /upload silencioso/);

  const searchMiss = describeEmptyState('songs', { query: 'bachata', libraryCount: 240 });
  assert.equal(searchMiss.kind, 'search-empty');
  assert.match(searchMiss.body, /bachata/);
  assert.deepEqual(searchMiss.actions.map((a) => a.id), ['clear-search']);

  const favEmptyWithSongs = describeEmptyState('favorites', { query: '', libraryCount: 40 });
  assert.equal(favEmptyWithSongs.kind, 'favorites-empty');
  assert.deepEqual(favEmptyWithSongs.actions.map((a) => a.id), ['go-songs']);

  const favSearchMiss = describeEmptyState('favorites', { query: 'sol', libraryCount: 40 });
  assert.equal(favSearchMiss.kind, 'search-empty');
  assert.deepEqual(favSearchMiss.actions.map((a) => a.id), ['clear-search', 'go-songs']);

  const queueWithSongs = describeEmptyState('queue', { libraryCount: 12 });
  assert.equal(queueWithSongs.kind, 'queue-empty');
  assert.deepEqual(queueWithSongs.actions.map((a) => a.id), ['go-songs']);

  const queueWithoutSongs = describeEmptyState('queue', { libraryCount: 0 });
  assert.equal(queueWithoutSongs.kind, 'queue-empty-no-library');
  assert.deepEqual(queueWithoutSongs.actions.map((a) => a.id), ['files', 'demo']);

  const navEmpty = describeEmptyState('nav-filter', { query: 'xyz' });
  assert.equal(navEmpty.kind, 'nav-filter');
  assert.deepEqual(navEmpty.actions.map((a) => a.id), ['clear-nav-filter']);
});

test('0.9.0 Listas grandes: paginação limita nós renderizados e localiza faixa atual em fila extensa', () => {
  const bigTracks = Array.from({ length: 3000 }, (_, i) => ({
    recordingId: `rec_${i}`,
    title: `Faixa ${i + 1}`,
    artist: `Artista ${i % 50}`,
    album: `Álbum ${i % 30}`,
  }));

  const p0 = slicePage(bigTracks, 0, DEFAULT_TRACK_PAGE_SIZE);
  assert.equal(p0.items.length, DEFAULT_TRACK_PAGE_SIZE);
  assert.equal(p0.pageCount, 30);
  assert.equal(p0.startIndex, 0);
  assert.equal(p0.endIndex, 100);
  assert.equal(p0.hasPrev, false);
  assert.equal(p0.hasNext, true);

  // Página além do limite é ajustada quando a busca reduz os resultados
  assert.equal(clampPage(29, 12, DEFAULT_TRACK_PAGE_SIZE), 0);
  const narrowed = slicePage(bigTracks.slice(0, 12), 25, DEFAULT_TRACK_PAGE_SIZE);
  assert.equal(narrowed.page, 0);
  assert.equal(narrowed.items.length, 12);
  assert.equal(narrowed.pageCount, 1);

  // Localização direta da faixa atual em uma fila de 2.500 ocorrências
  const targetPage = pageForItemIndex(1542, 2500, DEFAULT_QUEUE_PAGE_SIZE);
  assert.equal(targetPage, 15);
  const queueWin = slicePage(bigTracks.slice(0, 2500), targetPage, DEFAULT_QUEUE_PAGE_SIZE);
  assert.equal(queueWin.startIndex, 1500);
  assert.equal(queueWin.items[42].recordingId, 'rec_1542');
});

test('0.9.0 Índice de busca sem acentos reutiliza normalização em bibliotecas grandes e invalida após edição', () => {
  const index = new TrackSearchIndex();
  const overrides = new Map();
  const tracks = Array.from({ length: 2000 }, (_, i) => ({
    recordingId: `rec_${i}`,
    title: i === 1337 ? 'Coração de Vidro' : `Tema Número ${i}`,
    artist: i === 1337 ? 'Maré Alta' : `Banda ${i % 40}`,
    album: `Disco ${i % 25}`,
    folder: `Pasta/${i % 10}`,
  }));
  const displayFn = (t) => (overrides.has(t.recordingId) ? { ...t, ...overrides.get(t.recordingId) } : t);

  // Múltiplas teclas digitadas em sequência não recomputam folded() para as 2.000 faixas
  assert.equal(index.filter(tracks, 'c', { displayFn }).length > 0, true);
  assert.equal(index.foldComputeCount, 2000);
  assert.equal(index.filter(tracks, 'cor', { displayFn }).length, 1);
  assert.equal(index.filter(tracks, 'coracao', { displayFn }).length, 1);
  assert.equal(index.filter(tracks, 'mare alta', { displayFn }).length, 1);
  assert.equal(index.foldComputeCount, 2000);

  // Edição de metadados invalida apenas a faixa alterada
  overrides.set('rec_1337', { title: 'Vento de Outono' });
  assert.equal(index.filter(tracks, 'coracao', { displayFn }).length, 0);
  const updated = index.filter(tracks, 'outono', { displayFn });
  assert.equal(updated.length, 1);
  assert.equal(updated[0].recordingId, 'rec_1337');
  assert.equal(index.foldComputeCount, 2001);
});

test('0.9.0 Fila de duração limita concorrência em lotes grandes, agrupa atualizações e cancela sondas em voo', async () => {
  const durations = new Map();
  let flushCount = 0;
  let activeNow = 0;

  const queue = new DurationProbeQueue({
    concurrency: 4,
    batchSize: 16,
    batchDelayMs: 5,
    probeFn: async (track) => {
      activeNow += 1;
      assert.ok(activeNow <= 4, `Concorrência excedeu o limite: ${activeNow}`);
      await new Promise((resolve) => setTimeout(resolve, 1));
      activeNow -= 1;
      return 120_000 + track.index;
    },
    onDuration: (track, ms) => durations.set(track.recordingId, ms),
    onBatchFlush: () => { flushCount += 1; },
  });

  const many = Array.from({ length: 120 }, (_, i) => ({ recordingId: `rec_${i}`, index: i }));
  assert.equal(queue.enqueueMany(many), 120);
  // Deduplicação enquanto na fila
  assert.equal(queue.enqueue(many[119]), false);

  await queue.whenIdle();
  assert.equal(durations.size, 120);
  assert.ok(queue.stats.maxActiveObserved <= 4);
  assert.ok(flushCount < 20, `Esperava lotes coalescidos (< 20 flushes), recebeu ${flushCount}`);

  // Cancelamento revoga sondas ativas e descarta resultados atrasados
  const abortedTracks = [];
  const lateResolvers = [];
  const lateDurations = [];
  const cancelQueue = new DurationProbeQueue({
    concurrency: 2,
    batchSize: 4,
    batchDelayMs: 0,
    probeFn: (track, ctrl) => new Promise((resolve) => {
      ctrl.abort = () => abortedTracks.push(track.recordingId);
      lateResolvers.push(() => resolve(99_000));
    }),
    onDuration: (track, ms) => lateDurations.push([track.recordingId, ms]),
  });
  cancelQueue.enqueueMany([
    { recordingId: 'a' },
    { recordingId: 'b' },
    { recordingId: 'c' },
  ]);
  assert.equal(cancelQueue.activeCount, 2);
  assert.equal(cancelQueue.pendingCount, 1);

  cancelQueue.cancelAll();
  assert.deepEqual(abortedTracks, ['a', 'b']);
  assert.equal(cancelQueue.activeCount, 0);
  assert.equal(cancelQueue.pendingCount, 0);

  // Resolvendo tardiamente após cancelAll: nenhum dado atrasado pode vazar
  for (const finish of lateResolvers) finish();
  await cancelQueue.whenIdle();
  assert.deepEqual(lateDurations, []);
});

test('0.9.0 Estabilidade AudioEngine: pausa áudio se canPlay() expirar durante play() e ignora erros espúrios no clear()', async (t) => {
  const listeners = new Map();
  let resolvePlay;
  let pauseCalls = 0;
  const playStates = [];
  const errors = [];

  class FakeAudio {
    constructor() {
      this.paused = true;
      this.volume = 1;
      this.currentTime = 0;
      this.duration = 120;
    }
    addEventListener(type, fn) {
      const list = listeners.get(type) || [];
      list.push(fn);
      listeners.set(type, list);
    }
    removeEventListener(type, fn) {
      const list = listeners.get(type) || [];
      listeners.set(type, list.filter((f) => f !== fn));
    }
    emit(type) {
      for (const fn of listeners.get(type) || []) fn();
    }
    load() {
      if (!this.src) {
        // Navegadores podem emitir error ao limpar src e chamar load()
        this.emit('error');
      }
    }
    removeAttribute(name) {
      if (name === 'src') this.src = '';
    }
    pause() {
      pauseCalls += 1;
      this.paused = true;
      this.emit('pause');
    }
    play() {
      this.paused = false;
      return new Promise((resolve) => { resolvePlay = resolve; });
    }
  }

  const origAudio = Object.getOwnPropertyDescriptor(globalThis, 'Audio');
  const origCreate = URL.createObjectURL;
  const origRevoke = URL.revokeObjectURL;
  let seq = 0;
  Object.defineProperty(globalThis, 'Audio', { configurable: true, value: FakeAudio });
  URL.createObjectURL = () => `blob:ouvira-090/${++seq}`;
  URL.revokeObjectURL = () => {};
  t.after(() => {
    if (origAudio) Object.defineProperty(globalThis, 'Audio', origAudio);
    else delete globalThis.Audio;
    URL.createObjectURL = origCreate;
    URL.revokeObjectURL = origRevoke;
  });

  const engine = new AudioEngine({
    onPlayState: (s) => playStates.push(s),
    onError: (msg) => errors.push(msg),
  });
  await engine.loadBlobOrFile(new Blob(['audio-local'], { type: 'audio/wav' }));

  // Simula troca de escopo/perfil enquanto audio.play() ainda está resolvendo
  let allowed = true;
  const pendingPlay = engine.play(() => allowed);
  allowed = false;
  resolvePlay();
  const res = await pendingPlay;

  assert.equal(res.ok, false);
  assert.equal(res.status, 'aborted');
  assert.equal(pauseCalls, 1, 'Áudio abortado em voo precisa ser pausado imediatamente');
  assert.equal(engine.audio.paused, true);
  assert.deepEqual(playStates, []);

  // clear() não dispara erro espúrio nem transição intermediária 'paused'
  engine.clear();
  assert.deepEqual(errors, []);
  assert.deepEqual(playStates, ['idle']);
});

test('0.9.0 Estabilidade de escopo e troca rápida: carga abortada não grava checkpoint e troca de escopo limpa temporizador de sono', async () => {
  const t1 = { recordingId: 'r1', title: 'Faixa 1', artist: 'A', album: 'X', durationMs: 60_000 };
  const t2 = { recordingId: 'r2', title: 'Faixa 2', artist: 'A', album: 'X', durationMs: 60_000 };
  const t3 = { recordingId: 'r3', title: 'Faixa 3', artist: 'A', album: 'X', durationMs: 60_000 };

  const queue = new QueueEngine();
  queue.setQueue([t1, t2, t3], 0);
  const scopeToken = { key: 'guest', scopeId: 'guest' };
  const blobResolvers = new Map();
  let checkpointCalls = 0;
  let connectPushCalls = 0;
  const loadedTracks = [];

  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    queue,
    playbackLoadSeq: 0,
    playbackStatus: 'playing',
    _pendingAutoplay: false,
    byRecordingId: new Map([[t1.recordingId, t1], [t2.recordingId, t2], [t3.recordingId, t3]]),
    namedQueues: { token: scopeToken },
    offlineDownloads: {
      getScope: () => ({ scopeId: 'guest' }),
      hasCopy: () => true,
      getPlayableBlob: (id) => new Promise((resolve) => {
        blobResolvers.set(id, () => resolve({ blob: new Blob([id], { type: 'audio/wav' }) }));
      }),
    },
    audio: {
      currentUrl: null,
      paused: false,
      positionMs: 0,
      async loadBlobOrFile(blob) {
        const url = `blob:${blob._id || loadedTracks.length + 1}`;
        this.currentUrl = url;
        loadedTracks.push(await blob.text());
      },
      clear() { this.currentUrl = null; },
    },
    listening: { onTrackChange() {}, onPause() {} },
    el: { autoplayBanner: {}, sleepTimer: { value: '30' } },
    async playCurrent() {
      this.playbackStatus = 'playing';
      return { ok: true, status: 'playing' };
    },
    updateMediaSession() {},
    renderAll() {},
    renderNowPlaying() {},
    persistCheckpoint() { checkpointCalls += 1; },
    pushConnectState() { connectPushCalls += 1; },
  });

  // Usuário clica "Próxima" duas vezes rapidamente enquanto r2 ainda aguarda leitura do IndexedDB
  const firstSkip = app.nextTrack();
  const secondSkip = app.nextTrack();
  assert.equal(app.queue.current.recordingId, 'r3');

  // Resolve r3 primeiro e depois o r2 atrasado
  blobResolvers.get('r3')();
  const secondRes = await secondSkip;
  blobResolvers.get('r2')();
  const firstRes = await firstSkip;

  assert.equal(secondRes.ok, true);
  assert.equal(firstRes.status, 'aborted');
  assert.deepEqual(loadedTracks, ['r3']);
  assert.equal(checkpointCalls, 1, 'Somente a troca vencedora grava checkpoint');
  assert.equal(connectPushCalls, 1, 'Somente a troca vencedora envia estado ao Connect');

  // Temporizador para dormir armado no visitante é limpo ao trocar de perfil/escopo
  let sleepFired = false;
  const scopeApp = Object.assign(Object.create(OuviraWebApp.prototype), {
    activeView: 'songs',
    queue: new QueueEngine(),
    playbackStatus: 'idle',
    sleepEndOfTrack: true,
    sleepTimeout: setTimeout(() => { sleepFired = true; }, 50_000),
    el: { sleepTimer: { value: '15' }, searchInput: { value: '' }, resumeBanner: { hidden: true } },
    syncClient: { getPublicSnapshot: () => ({ authenticated: true, activeProfile: { id: 'p2', name: 'Perfil 2' } }) },
    namedQueues: {
      token: { key: 'p2', scopeId: 'profile:p2' },
      activeId: 'primary',
      setScope: () => true,
      read: () => ({ queues: [{ id: 'primary', checkpoint: null }] }),
    },
    djStore: { setScope: () => false },
    libraryStore: { setScope: () => false },
    namedQueueView: { close() {} },
    audioCenter: { setScope() {} },
    listening: { setScope: () => ({ changed: false }), onPause() {} },
    integrations: { setScope: () => ({ changed: false }) },
    audio: { positionMs: 0, paused: true, currentUrl: null, clear() {} },
    byRecordingId: new Map(),
    checkResumeBanner() {},
    syncOfflineScope() {},
    resetQueuePlayback(next) { this.queue = next; },
  });

  scopeApp.syncListeningScope();
  assert.equal(scopeApp.sleepTimeout, null);
  assert.equal(scopeApp.sleepEndOfTrack, false);
  assert.equal(scopeApp.el.sleepTimer.value, '0');
  assert.equal(sleepFired, false);
});

test('0.9.0 Estrutura HTML/CSS: grupos acessíveis, celular, atalhos preservados, identidade Manrope e módulos puros sem rede', async () => {
  const [indexHtml, cssSource, navMod, listMod, appSource] = await Promise.all([
    fs.readFile(path.join(WEB_DIR, 'index.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'styles', 'ouvira.css'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'nav-catalog.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'list-window.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'app.mjs'), 'utf8'),
  ]);

  const stripComments = (src) => src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  const pureCode = stripComments(`${navMod}\n${listMod}`);

  // Zero rede e zero persistência direta nos módulos novos 0.9.0
  assert.equal(/\bfetch\b|\bXMLHttpRequest\b|\bWebSocket\b|\bEventSource\b|\bsendBeacon\b/.test(pureCode), false);
  assert.equal(/\blocalStorage\b|\bsessionStorage\b|\bindexedDB\b/.test(pureCode), false);

  // Navegação agrupada, localizador, skip-link e controles móveis no HTML
  assert.match(indexHtml, /class="skip-link"/);
  assert.match(indexHtml, /id="btn-nav-toggle"/);
  assert.match(indexHtml, /id="nav-panel"/);
  assert.match(indexHtml, /id="nav-filter"/);
  assert.match(indexHtml, /id="view-group-label"/);
  assert.match(indexHtml, /id="btn-clear-search"/);
  for (const group of NAV_GROUPS) {
    assert.match(indexHtml, new RegExp(`data-nav-group="${group.id}"`));
    assert.match(indexHtml, new RegExp(`data-nav-group-toggle="${group.id}"`));
    for (const item of group.items) {
      assert.match(indexHtml, new RegExp(`data-nav="${item.id}"`));
    }
  }
  for (const quickId of MOBILE_QUICK_VIEWS) {
    assert.match(indexHtml, new RegExp(`data-quick-nav="${quickId}"`));
  }

  // Identidade visual Manrope e temas preservados
  assert.match(cssSource, /font-family:\s*'Manrope'/);
  assert.match(cssSource, /\[data-theme="escuro"\]/);
  assert.match(cssSource, /\[data-theme="amoled"\]/);
  assert.match(cssSource, /\[data-theme="claro"\]/);
  assert.match(cssSource, /\.mobile-quick-nav/);
  assert.match(cssSource, /\.list-window-bar/);

  // Atalhos anteriores preservados + novos atalhos de foco sem apagar os existentes
  assert.match(appSource, /e\.code === 'Space'/);
  assert.match(appSource, /e\.code === 'ArrowRight' && e\.altKey/);
  assert.match(appSource, /e\.code === 'ArrowLeft' && e\.altKey/);
  assert.match(appSource, /e\.key\.toLowerCase\(\) === 'n'/);
  assert.match(appSource, /e\.key === '\/'/);
});
