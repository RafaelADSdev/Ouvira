import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';

import { OuviraWebApp } from '../../web/src/app.mjs';
import { AudioEngine } from '../../web/src/audio-engine.mjs';
import { evaluateRules, recommendTracks } from '../../web/src/dj-engine.mjs';
import { DjAudio, prepareDjPlayback } from '../../web/src/dj-playback.mjs';
import { DjStore } from '../../web/src/dj-store.mjs';
import {
  ListeningInsightsManager, createMemoryListeningStorage, resolveListeningScope,
} from '../../web/src/listening-insights.mjs';
import { filterTracks, QueueEngine } from '../../web/src/logic.mjs';
import {
  createMemoryOfflineStorage, createMemoryOfflineVault, OfflineDownloadsManager,
} from '../../web/src/offline-downloads.mjs';

const account = { authenticated: true, user: { id: 'account-a' } };
const otherAccount = { authenticated: true, user: { id: 'account-b' } };
const scopeA = { ...account, activeProfile: { id: 'profile-a', name: 'Lina' } };
const scopeB = { ...account, activeProfile: { id: 'profile-b', name: 'Nora' } };
const NOW = new Date(2026, 11, 28, 13).getTime();
const day = 86_400_000;

function song(recordingId, title, artist = 'Lina', album = 'Verão', extra = {}) {
  return {
    recordingId, title, artist, album, fileName: `${title}.wav`,
    durationMs: 180_000, file: new Blob([new Uint8Array(1024)], { type: 'audio/wav' }), ...extra,
  };
}

const idsOf = (picks) => picks.map(({ track }) => track.recordingId);

test('Rádio por faixa encontrada sem acentos, diversidade de artistas e explicação por faixa', () => {
  const seed = song('seed', 'Coração');
  const a = song('a', 'Farol');
  const b = song('b', 'Horizonte', 'Lina', 'Outono');
  const c = song('c', 'Vento', 'Rui', 'Norte', { offline: true });
  const library = [seed, a, b, c, b];
  const [match] = filterTracks(library, 'coracao');
  const options = { mode: 'radio', seedId: match.recordingId, now: NOW };
  const picks = recommendTracks(library, options);
  assert.deepEqual(idsOf(picks), ['a', 'c', 'b']);
  assert.match(picks[0].reason, /Mesmo álbum/);
  assert.match(picks[1].reason, /Variedade/);
  assert.match(picks[2].reason, /Mesmo artista/);
  assert.deepEqual(idsOf(recommendTracks(library, { ...options, offlineOnly: true })), ['c']);
  assert.deepEqual(recommendTracks(library, { ...options, seedId: 'ausente' }), []);
});

test('Mix e Redescobertas usam escuta real quando autorizada e metadados como alternativa', () => {
  const older = song('old', 'Em órbita');
  const recent = song('recent', 'Recente', 'Outra artista');
  const never = song('never', 'Sem escuta', 'Rui');
  const library = [older, recent, never];
  const favorites = new Set(['never']);
  const history = new Map([
    ['old', { listenedMs: 20_000, recentMs: 0, lastHeardAt: NOW - 95 * day }],
    ['recent', { listenedMs: 25_000, recentMs: 25_000, lastHeardAt: NOW - day }],
  ]);
  const mix = recommendTracks(library, { history, favorites, now: NOW });
  assert.equal(mix[0].track.recordingId, 'recent');
  assert.match(mix[0].reason, /escutas dos últimos 30 dias/);
  const rediscovered = recommendTracks(library, { mode: 'rediscover', history, favorites, now: NOW });
  assert.deepEqual(idsOf(rediscovered), ['old']);
  assert.match(rediscovered[0].reason, /95 dias/);

  for (const mode of ['mix', 'rediscover']) {
    const fallback = recommendTracks(library, { mode, favorites, now: NOW });
    assert.equal(fallback[0].track.recordingId, 'never');
    assert.ok(fallback.every(({ reason }) => !/escuta|dias sem ouvir/.test(reason)));
  }
});

test('Minha escuta só expõe histórico ao DJ para o escopo autorizado, inclusive após revogação', () => {
  let now = NOW;
  const storage = createMemoryListeningStorage();
  const listening = new ListeningInsightsManager({ storage, nowFn: () => now });
  const track = song('recording', 'Maré');
  assert.equal(listening.getDjHistory('guest'), null);
  listening.setEnabled(true);
  listening.onTrackChange(track);
  listening.onPlay(track, 0);
  for (let second = 1; second <= 12; second += 1) {
    now += 1_000;
    listening.onTimeUpdate(second * 1_000, track.durationMs);
  }
  listening.onPause(12_000);
  assert.equal(listening.getDjHistory('guest').get('recording').recentMs, 12_000);
  assert.equal(listening.getDjHistory(resolveListeningScope(scopeA).scopeId), null);
  listening.setEnabled(false);
  assert.equal(listening.getDjHistory('guest'), null);
  listening.setScope(scopeA);
  listening.setEnabled(true);
  assert.equal(listening.getDjHistory(listening.scope.scopeId).size, 0);
  listening.setScope(null);
  assert.equal(listening.getDjHistory('guest'), null);
});

test('Feedback, desfazer e playlists persistem e não cruzam visitante, conta ou perfil', () => {
  const storage = createMemoryListeningStorage();
  const dj = new DjStore({ storage });
  const guestToken = dj.token;
  const a = song('a', 'Alvorada');
  const b = song('b', 'Beira-mar', 'Rui');
  const guestList = dj.savePlaylist(guestToken, { name: 'Caminhada', limit: 5 });
  dj.vote(guestToken, 'b', 'more');
  assert.equal(recommendTracks([a, b], { feedback: dj.read().feedback, now: NOW })[0].track, b);
  dj.vote(guestToken, 'b', 'hide');
  assert.deepEqual(idsOf(recommendTracks([a, b], { feedback: dj.read().feedback, now: NOW })), ['a']);
  for (const snapshot of [account, scopeA, scopeB, otherAccount]) {
    dj.setScope(snapshot);
    assert.equal(dj.read().feedback.size, 0);
    assert.deepEqual(dj.read().playlists, []);
    assert.equal(dj.undoVote(dj.token), false);
    assert.throws(() => dj.vote(guestToken, 'b', 'more'), /perfil/);
    dj.savePlaylist(dj.token, { name: 'Outra seleção' });
  }
  dj.setScope(null);
  assert.throws(() => dj.undoVote(guestToken), /perfil/);
  const reloaded = new DjStore({ storage });
  assert.equal(reloaded.read().feedback.get('b'), 'hide');
  assert.equal(reloaded.read().playlists[0].id, guestList);
  assert.equal(reloaded.undoVote(reloaded.token), true);
  assert.equal(reloaded.read().feedback.get('b'), 'more');
  assert.equal(reloaded.undoVote(reloaded.token), false);
});

test('Regras são reavaliadas com filtros combinados, ordenação e limite, com edição e exclusão persistentes', () => {
  const a = song('a', 'Coração Azul', 'André', 'Verão', { offline: true, durationMs: 160_000 });
  const b = song('b', 'Coração Verde', 'André', 'Verão', { offline: true, durationMs: 210_000 });
  const c = song('c', 'Coração Novo', 'André', 'Verão', { offline: false, durationMs: 220_000 });
  const others = [song('d', 'Coração', 'Nora'), song('e', 'Coração', 'André', 'Inverno')];
  const storage = createMemoryListeningStorage();
  const dj = new DjStore({ storage, initialScope: scopeA });
  const id = dj.savePlaylist(dj.token, {
    name: 'Verão de André', artist: 'andre', album: 'verao', text: 'coracao', favoriteOnly: true,
    offlineOnly: true, sort: 'longest', limit: 1,
  });
  const favorites = new Set(['a', 'b', 'c', 'd', 'e']);
  const list = [a, b, c, ...others];
  assert.deepEqual(evaluateRules(list, dj.read().playlists[0], { favorites }), [b]);
  favorites.delete('b');
  assert.deepEqual(evaluateRules(list, dj.read().playlists[0], { favorites }), [a]);
  const reloaded = new DjStore({ storage, initialScope: scopeA });
  reloaded.savePlaylist(reloaded.token, {
    ...reloaded.read().playlists[0], name: 'Verão', sort: 'shortest', limit: 10, favoriteOnly: false,
  }, id);
  assert.deepEqual(evaluateRules(list, reloaded.read().playlists[0]), [a, b]);
  assert.equal(reloaded.deletePlaylist(reloaded.token, id), true);
  assert.deepEqual(dj.read().playlists, []);
  assert.throws(() => reloaded.savePlaylist(reloaded.token, { name: ' ' }), /nome/);
  assert.throws(() => reloaded.savePlaylist(reloaded.token, { name: 'Apagada' }, id), /removida/);
});

async function fixture(t) {
  const local = song('local', 'Local');
  const copy = song('copy', 'Cópia', 'Rui');
  const remote = song('remote', 'Externa', 'Mara', 'Norte', { remoteUrl: 'https://example.test/track.wav' });
  const storage = createMemoryOfflineStorage();
  const vault = createMemoryOfflineVault();
  const downloads = new OfflineDownloadsManager({ vault, storage });
  await downloads.loadScope();
  downloads.grantConsent({ confirmed: true, expectedScopeId: 'guest' });
  await downloads.enqueueTracks([copy], { expectedScopeId: 'guest', autoRun: false });
  await downloads.startBatchProcessing();
  const store = new DjStore({ storage });
  const library = [local, copy, remote];
  const byId = new Map(library.map((track) => [track.recordingId, track]));
  const djAudio = new DjAudio({ store, downloads, getTrack: (id) => byId.get(id) });
  for (const track of library) djAudio.grant(store.token, track);
  t.after(() => downloads.revokeAllObjectUrls());
  return { local, copy, remote, store, library, byId, djAudio, downloads, vault };
}

test('Revalidação verifica arquivos reais, apenas cópias no filtro, e invalida troca de perfil em voo', async (t) => {
  const { copy, local, remote, store, library, djAudio, downloads, vault } = await fixture(t);
  const token = store.token;
  const offline = await djAudio.resolve(token, copy.recordingId, { offlineOnly: true });
  assert.ok(offline.fromOffline);
  assert.notEqual(offline.blob, copy.file);
  assert.equal(await djAudio.resolve(token, local.recordingId, { offlineOnly: true }), null);
  assert.equal(await djAudio.resolve(token, remote.recordingId), null);

  const getCopy = vault.getCopy.bind(vault);
  let resumeRead;
  vault.getCopy = (...args) => new Promise((resolve) => {
    resumeRead = () => resolve(getCopy(...args));
  });
  const plan = prepareDjPlayback([copy.recordingId], {
    audio: djAudio, token, offlineOnly: true, isCurrent: () => token === store.token,
  });
  store.setScope(scopeB);
  await downloads.setScope(scopeB);
  assert.deepEqual(djAudio.eligible(library, store.token), []);
  resumeRead();
  assert.equal(await plan, null);
  store.setScope(null);
  await downloads.setScope(null);
  assert.equal(await djAudio.resolve(token, local.recordingId), null);
  assert.equal((await djAudio.resolve(store.token, local.recordingId)).blob, local.file);
});

test('Player toca o Blob gerenciado, revalida a próxima faixa e recupera a fila anterior com posição e repetições', async (t) => {
  const { copy, local, store, byId, djAudio, downloads } = await fixture(t);
  const queue = new QueueEngine();
  queue.setQueue([local, copy, local], 2);
  queue.setShuffle(true);
  queue.setRepeat('all');
  const previous = queue.toCheckpoint();
  const audio = {
    currentUrl: 'blob:original', positionMs: 47_000, blobs: [],
    async loadBlobOrFile(blob, positionMs) {
      this.blobs.push(blob);
      this.currentUrl = `blob:${this.blobs.length}`;
      this.positionMs = positionMs;
    },
    play: async (guard) => ({ ok: guard?.() ?? true, status: 'playing' }),
    pause() {},
    clear() { this.currentUrl = null; },
  };
  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    activeView: 'dj', queue, audio, djAudio, offlineDownloads: downloads, byRecordingId: byId,
    el: { autoplayBanner: { hidden: true } },
    listening: { enabled: false, onPause() {}, onTrackChange() {} },
    persistCheckpoint() {}, updateMediaSession() {}, renderAll() {}, renderNowPlaying() {}, pushConnectState() {}, toast() {},
  });
  const token = store.token;
  const selection = {
    token, picks: [{ track: copy }], label: 'Playlist offline', offlineOnly: true, isPreviewCurrent: () => true,
  };
  await app.playDjSelection(selection);
  assert.equal(queue.current.recordingId, 'copy');
  assert.equal(queue.shuffle, false);
  assert.equal(queue.repeat, 'off');
  assert.equal(app.currentPlaybackFromOffline, true);
  assert.notEqual(audio.blobs[0], copy.file);
  assert.equal(queue.savedSessions[0].positionMs, 47_000);
  assert.equal(queue.saveSnapshot('Temporária'), null);
  await downloads.removeManagedCopy(copy.recordingId, { confirmed: true, expectedScopeId: 'guest' });
  assert.equal((await app.loadCurrentTrack({ autoplay: true })).status, 'unavailable');
  assert.equal(audio.blobs.length, 1);
  await app.restoreDjQueue();
  assert.equal(queue.temporaryPlayback, null);
  assert.deepEqual(queue.queue.map((item) => item.occurrenceId), previous.queue.map((item) => item.occurrenceId));
  assert.deepEqual(queue.shuffleOrder, previous.shuffleOrder);
  assert.equal(queue.repeat, 'all');
  assert.equal(queue.positionMs, 47_000);
  await app.playDjSelection(selection);
  assert.equal(queue.temporaryPlayback, null);
  assert.equal(audio.blobs.length, 2);
});

test('AudioEngine revalida após liberar o contexto de áudio e antes de iniciar a reprodução', async () => {
  let resume;
  let active = true;
  let played = false;
  const engine = Object.assign(Object.create(AudioEngine.prototype), {
    _ensureEqGraph() {},
    audioCtx: { state: 'suspended', resume: () => new Promise((resolve) => { resume = resolve; }) },
    audio: { async play() { played = true; } },
  });
  const pending = engine.play(() => active);
  active = false;
  resume();
  assert.equal((await pending).status, 'aborted');
  assert.equal(played, false);
});

test('Revogar Minha escuta durante a preparação descarta a seleção baseada no histórico', async (t) => {
  const { copy, local, store, djAudio, vault } = await fixture(t);
  const queue = new QueueEngine();
  queue.setQueue([local], 0);
  const getCopy = vault.getCopy.bind(vault);
  let resumeRead;
  vault.getCopy = (...args) => new Promise((resolve) => {
    resumeRead = () => resolve(getCopy(...args));
  });
  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    activeView: 'dj', queue, djAudio, listening: { enabled: true },
    loadCurrentTrack() { assert.fail('A seleção perdeu o consentimento.'); },
  });
  const pending = app.playDjSelection({
    token: store.token, picks: [{ track: copy }], label: 'Redescobertas',
    offlineOnly: true, usesHistory: true, isPreviewCurrent: () => true,
  });
  app.listening.enabled = false;
  resumeRead();
  await pending;
  assert.equal(queue.current.recordingId, local.recordingId);
  assert.equal(queue.temporaryPlayback, null);
});

test('Controles do DJ em PT-BR e sem clientes de rede no DJ', async () => {
  const read = (name) => readFile(new URL(`../../web/src/dj-${name}.mjs`, import.meta.url), 'utf8');
  const sources = await Promise.all(['engine', 'store', 'playback', 'view'].map(read));
  const view = sources.at(-1);
  for (const label of ['Mix do momento', 'Redescobertas', 'Rádio', 'Faixa-base', 'Usar faixa atual', 'Quero mais',
    'Não sugerir', 'Desfazer última avaliação', 'Só cópias offline', 'Playlists por regras', 'Voltar à fila anterior']) {
    assert.ok(view.includes(label), label);
  }
  assert.doesNotMatch(sources.join('\n'), /\b(fetch|XMLHttpRequest|WebSocket|EventSource|sendBeacon)\b/);
});
