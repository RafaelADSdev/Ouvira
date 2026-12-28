import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { OuviraWebApp } from '../../web/src/app.mjs';
import { AudioEngine } from '../../web/src/audio-engine.mjs';
import { AudioCenter, audioEqKey, readAudioEq, readAudioScope } from '../../web/src/audio-center.mjs';
import { QueueEngine } from '../../web/src/logic.mjs';
import { NamedQueues, captureNamedQueue } from '../../web/src/named-queues.mjs';
import { TrackLeveler, trackAttenuation } from '../../web/src/track-level.mjs';

function pcm(amplitude) {
  const data = new Float32Array(400).fill(amplitude);
  return { sampleRate: 1_000, numberOfChannels: 1, length: data.length, getChannelData: () => data };
}

test('Volume uniforme aproxima faixas fortes do alvo e deixa faixas quietas ou silenciosas no ganho original', () => {
  assert.ok(Math.abs(trackAttenuation(pcm(0.5)) - 0.251785) < 0.00001);
  assert.ok(trackAttenuation(pcm(0.9)) < trackAttenuation(pcm(0.5)));
  assert.equal(trackAttenuation(pcm(0.05)), 1);
  assert.equal(trackAttenuation(pcm(0)), 1);
});

test('Motor Web Audio aplica atenuação no caminho do sinal e seleciona a saída do mesmo contexto do EQ', async (t) => {
  const nodes = [];
  const routing = [];
  const sinkCalls = [];
  function node(name) {
    return {
      name,
      connect(next) { routing.push([name, next.name]); },
      frequency: {},
      Q: {},
      gain: {
        value: 1, cancelScheduledValues() {},
        setValueAtTime(value) { this.value = value; },
        setTargetAtTime(value) { this.value = value; },
      },
    };
  }
  class FakeAudio {
    constructor() { this.volume = 0.8; }
    addEventListener() {}
    load() {}
    async play() {}
    pause() {}
    removeAttribute() {}
  }
  class FakeContext {
    constructor() {
      this.state = 'running';
      this.currentTime = 1;
      this.destination = node('destino');
    }
    createMediaElementSource() { return node('mídia'); }
    createBiquadFilter() { return node(`eq-${nodes.push('banda')}`); }
    createGain() {
      this.level = node('ganho');
      return this.level;
    }
    async setSinkId(output) {
      if (output === 'indisponível') throw new Error('NotFoundError');
      sinkCalls.push(output);
    }
    async decodeAudioData() { return pcm(0.5); }
  }
  for (const [key, value] of [['Audio', FakeAudio], ['window', { AudioContext: FakeContext }]]) {
    const previous = Object.getOwnPropertyDescriptor(globalThis, key);
    Object.defineProperty(globalThis, key, { configurable: true, value });
    t.after(() => {
      if (previous) Object.defineProperty(globalThis, key, previous);
      else delete globalThis[key];
    });
  }
  let measured;
  const finished = new Promise((resolve) => { measured = resolve; });
  const engine = new AudioEngine({ onLevel: ({ kind }) => { if (kind === 'measured') measured(); } });
  t.after(() => engine.clear());
  assert.equal(engine.leveler.enabled, false);
  await engine.loadBlobOrFile(new Blob(['arquivo local']));
  await engine.play();
  assert.equal(engine.audioCtx.level.gain.value, 1);
  assert.deepEqual(routing.find(([name]) => name === 'mídia'), ['mídia', 'ganho']);
  assert.deepEqual(routing.find(([name]) => name === 'ganho'), ['ganho', 'eq-1']);
  assert.deepEqual(routing.at(-2), ['eq-5', 'destino']);
  engine.setVolumeUniform(true);
  await finished;
  assert.ok(engine.audioCtx.level.gain.value < 0.26);
  assert.equal(engine.volume, 0.8);
  await engine.setOutput('fone-usb');
  await assert.rejects(engine.setOutput('indisponível'));
  assert.equal(engine.outputId, 'fone-usb');
  await engine.setOutput('');
  assert.deepEqual(sinkCalls, ['fone-usb', '']);
  engine.setVolumeUniform(false);
  assert.equal(engine.audioCtx.level.gain.value, 1);
});

test('Troca de faixa descarta o resultado atrasado da análise anterior', async () => {
  const first = new Blob(['forte']);
  const second = new Blob(['quieta']);
  let started;
  const began = new Promise((resolve) => { started = resolve; });
  let finishFirst;
  let measured;
  const measuredSecond = new Promise((resolve) => { measured = resolve; });
  const level = new TrackLeveler((status) => { if (status.kind === 'measured') measured(status); });
  let calls = 0;
  level.connect({
    currentTime: 1,
    async decodeAudioData() {
      calls += 1;
      if (calls === 2) return pcm(0.04);
      return new Promise((resolve) => { finishFirst = resolve; started(); });
    },
  }, { gain: { cancelScheduledValues() {}, setValueAtTime() {}, setTargetAtTime() {} } });
  level.setEnabled(true);
  level.setSource(first);
  await began;
  level.setSource(second);
  finishFirst(pcm(0.8));
  assert.deepEqual(await measuredSecond, { kind: 'measured', gain: 1 });
});

test('Equalizador migra os ajustes anteriores e isola saídas e perfis manuais', () => {
  const prefs = {
    eqPreset: 'Personalizado', eqGains: [3, 2, 1, 0, -1],
    audioEqualizers: {
      [audioEqKey('fone-usb', 'default')]: { preset: 'Personalizado', gains: [7, 6, 5, 4, 3] },
      [audioEqKey('', 'headphones')]: { preset: 'Personalizado', gains: [4, 5, 6, 7, 8] },
    },
  };
  assert.deepEqual(readAudioEq(prefs, '', 'default').gains, [3, 2, 1, 0, -1]);
  assert.deepEqual(readAudioEq(prefs, 'fone-usb', 'car').gains, [7, 6, 5, 4, 3]);
  assert.deepEqual(readAudioEq(prefs, 'outro-fone', 'default').gains, [0, 0, 0, 0, 0]);
  assert.deepEqual(readAudioEq(prefs, '', 'headphones').gains, [4, 5, 6, 7, 8]);
  assert.deepEqual(readAudioEq(prefs, '', 'car').gains, [0, 0, 0, 0, 0]);
});

test('Volume uniforme e equalizador usam ajustes do escopo atual e descartam seleção de saída pendente de outro perfil', async () => {
  const guest = { key: 'visitante', scopeId: 'guest' };
  const profile = { key: 'perfil', scopeId: 'profile_um' };
  const prefs = {
    eqPreset: 'Rock',
    audioByScope: { perfil: { volumeUniform: true, soundProfile: 'car' } },
  };
  assert.equal(readAudioScope(prefs, guest).eqPreset, 'Rock');
  assert.equal(readAudioScope(prefs, guest).volumeUniform, undefined);
  assert.equal(readAudioScope(prefs, profile).volumeUniform, true);
  assert.deepEqual(readAudioScope(prefs, { key: 'outro', scopeId: 'profile_dois' }), {});
  let complete;
  const center = Object.assign(Object.create(AudioCenter.prototype), {
    token: guest,
    profile: 'default',
    audio: { setOutput() { assert.fail('A escolha antiga perdeu o escopo.'); } },
    updateOutputs() {},
  });
  const pending = center.changeOutput(() => new Promise((resolve) => { complete = resolve; }));
  center.token = profile;
  complete('fone-usb');
  await pending;
  assert.equal(center.changingOutput, false);
});

const track = (id) => ({ recordingId: id, title: id, file: new Blob([id]) });
const profile = (user, id) => ({ authenticated: true, user: { id: user }, activeProfile: id ? { id, name: id } : null });

function queueFixture({ offlineOnly = false } = {}) {
  const a = track('A');
  const b = track('B');
  const map = new Map();
  const storage = { getItem: (key) => map.get(key) ?? null, setItem: (key, value) => map.set(key, value) };
  const queue = new QueueEngine();
  queue.setQueue([a, b, a], 2, { offlineOnly });
  queue.setShuffle(true);
  queue.setRepeat('one');
  queue.positionMs = 1500;
  const namedQueues = new NamedQueues({ legacy: queue.toCheckpoint(), storage });
  const files = new Map([[a.recordingId, a], [b.recordingId, b]]);
  const copies = new Map(files);
  const reads = [];
  const loads = [];
  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    activeView: 'queue', queue, namedQueues, byRecordingId: files,
    audio: { currentUrl: 'blob:anterior', positionMs: 4567 }, playbackOccurrence: queue.current,
    offlineDownloads: {
      getScope: () => namedQueues.scope,
      hasCopy: (id) => copies.has(id),
      async getPlayableBlob(id, { expectedScopeId }) {
        reads.push(id);
        return { blob: copies.get(id)?.file, meta: { scopeId: expectedScopeId, recordingId: id, managed: true } };
      },
    },
    el: { resumeBanner: {} },
    resetQueuePlayback(next) { this.queue = next; this.audio.currentUrl = null; },
    async loadCurrentTrack(options) { loads.push(options); },
    renderAll() {}, pushConnectState() {},
  });
  return { app, queue, namedQueues, copies, reads, loads, storage };
}

test('Trocar a fila captura o instante real e restaura A–B–A, ocorrência, modos e fontes offline', async () => {
  const { app, queue, namedQueues, reads, loads, storage } = queueFixture({ offlineOnly: true });
  const token = namedQueues.token;
  await app.switchNamedQueue(namedQueues.prepare(token, { createName: 'Viagem nova' }));
  assert.deepEqual(app.queue.queue, []);
  assert.equal(namedQueues.read().queues.find(({ id }) => id === 'primary').checkpoint.positionMs, 4567);
  const newId = namedQueues.activeId;
  namedQueues.rename(token, newId, 'Manhã');
  await app.switchNamedQueue(namedQueues.prepare(token, { id: 'primary' }));
  assert.deepEqual(reads, ['A', 'B']);
  assert.deepEqual(app.queue.queue.map(({ recordingId }) => recordingId), ['A', 'B', 'A']);
  assert.equal(app.queue.current.occurrenceId, queue.queue[2].occurrenceId);
  assert.equal(app.queue.positionMs, 4567);
  assert.equal(app.queue.repeat, 'one');
  assert.equal(app.queue.offlineOnly, true);
  assert.deepEqual(app.queue.shuffleOrder, queue.shuffleOrder);
  assert.equal(loads[0].startPositionMs, 4567);
  assert.equal(loads[0].namedSource.fromOffline, true);
  const afterReload = new NamedQueues({ storage });
  assert.equal(afterReload.activeId, 'primary');
  assert.equal(afterReload.read().queues.find(({ id }) => id === newId).name, 'Manhã');
  await app.switchNamedQueue(namedQueues.prepare(token, { id: newId, deleteId: 'primary' }));
  assert.deepEqual(namedQueues.read().queues.map(({ name }) => name), ['Manhã']);
});

test('Arquivo indisponível na fila de destino bloqueia a troca e mantém posição e armazenamento da fila atual', async () => {
  const { app, namedQueues, copies, loads } = queueFixture({ offlineOnly: true });
  const token = namedQueues.token;
  await app.switchNamedQueue(namedQueues.prepare(token, { createName: 'Atual' }));
  copies.delete('B');
  const before = namedQueues.read();
  const outgoing = app.queue;
  await assert.rejects(app.switchNamedQueue(namedQueues.prepare(token, { id: 'primary' })), /indisponível.*B/);
  assert.equal(app.queue, outgoing);
  assert.deepEqual(namedQueues.read(), before);
  assert.equal(loads.length, 0);
});

test('Falha na gravação da troca mantém a reprodução e o estado persistido', async () => {
  const { app, namedQueues, queue, storage } = queueFixture();
  const before = namedQueues.read();
  storage.setItem = () => { throw new Error('QuotaExceededError'); };
  await assert.rejects(app.switchNamedQueue(namedQueues.prepare(namedQueues.token, { createName: 'Outra fila' })), /sem espaço/);
  assert.equal(app.queue, queue);
  assert.equal(app.audio.currentUrl, 'blob:anterior');
  assert.deepEqual(namedQueues.read(), before);
});

test('Troca de conta ou perfil durante leitura offline bloqueia a troca mesmo ao regressar ao escopo anterior', async () => {
  const { app, namedQueues, loads } = queueFixture({ offlineOnly: true });
  const token = namedQueues.token;
  await app.switchNamedQueue(namedQueues.prepare(token, { createName: 'Visitante' }));
  const before = namedQueues.read();
  let resolveRead;
  app.offlineDownloads.getPlayableBlob = () => new Promise((resolve) => { resolveRead = resolve; });
  const switching = app.switchNamedQueue(namedQueues.prepare(token, { id: 'primary' }));
  namedQueues.setScope(profile('alguém', 'comum'));
  const accountToken = namedQueues.token;
  assert.equal(namedQueues.read().queues[0].checkpoint, null);
  namedQueues.rename(accountToken, 'primary', 'Do perfil');
  namedQueues.setScope(profile('outra-conta', 'comum'));
  assert.equal(namedQueues.read().queues[0].name, 'Principal');
  namedQueues.setScope(profile('alguém'));
  assert.equal(namedQueues.read().queues[0].name, 'Principal');
  namedQueues.setScope(null);
  resolveRead(null);
  await assert.rejects(switching, /conta, o perfil ou a fila mudou/);
  assert.throws(() => namedQueues.rename(token, 'primary', 'Antiga'), /perfil mudou/);
  assert.deepEqual(namedQueues.read(), before);
  assert.equal(loads.length, 0);
});

test('Central de áudio e filas apresentam controles rotulados e limites em português', async () => {
  const read = (path) => readFile(new URL(`../../web/${path}`, import.meta.url), 'utf8');
  const [html, audio, queues] = await Promise.all([
    read('index.html'), read('src/audio-center.mjs'), read('src/named-queue-view.mjs'),
  ]);
  assert.match(html, /data-nav="audio"/);
  assert.match(html, /<dialog[^>]+aria-labelledby="named-queue-dialog-title"/);
  assert.match(html, /<label for="named-queue-name"/);
  assert.match(audio, /<label for="audio-output"/);
  assert.match(audio, /<label for="audio-profile"/);
  assert.match(audio, /Atenuar faixas mais fortes/);
  assert.match(audio, /até 32 MiB/);
  assert.match(queues, /abre a escolhida em pausa/);
  assert.doesNotMatch(audio + queues, /\b(?:fetch|XMLHttpRequest|WebSocket)\b/);
});
