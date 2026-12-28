/**
 * Testes automatizados de Ouvira Web 0.8.0 (docs/contrato-0.8.0.md):
 * - Reconhecimento acústico local via Web Audio usando sinais sintéticos não musicais:
 *   impressão binária compacta, tolerância a truncamento, deslocamento temporal, ganho/ruído
 *   e abstenção obrigatória em caso de ambiguidade.
 * - Consentimento explícito, escolha explícita de faixas locais, captura de microfone com
 *   liberação imediata ao concluir/cancelar/ocultar/sair/trocar perfil, isolamento e limpeza.
 * - Sugestões revisáveis de metadados por nome de arquivo (reversíveis, sem alterar arquivo original)
 *   e integração com o editor existente de capas.
 * - Busca oficial por links HTTPS (MusicBrainz, Spotify, YouTube Music e Deezer) com bloqueio de
 *   dados privados, divulgação transparente em tela e bloqueio em perfis protegidos.
 * - Ausência total de rede, scripts externos ou envio/gravação de áudio em disco.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { RecognitionView } from '../../web/src/recognition-view.mjs';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';
import { LibraryStore } from '../../web/src/library-store.mjs';

test('Reconhecimento recupera a cópia gerenciada e descarta leituras após trocar o perfil', async () => {
  const track = { recordingId: 'local' };
  const token = { scopeId: 'guest' };
  const blob = new Blob(['local']);
  const view = Object.create(RecognitionView.prototype);
  view.app = {
    library: [track], isLibraryTrack: () => true, namedQueues: { token },
    async resolveNamedQueueSource(id, activeToken) {
      assert.equal(id, track.recordingId);
      assert.equal(activeToken, token);
      return { blob, fromOffline: true };
    },
  };
  view.session = {
    async indexSelectedTracks(tracks, { getAudioBlob }) {
      assert.deepEqual(tracks, [track]);
      assert.equal(await getAudioBlob(track), blob);
      const pending = getAudioBlob(track);
      view.app.namedQueues.token = { scopeId: 'other' };
      assert.equal(await pending, null);
      assert.equal(await getAudioBlob(track), null);
    },
  };
  await view.handleIndexSelected();
});
import {
  ACOUSTIC_SAMPLE_RATE,
  AcousticRecognitionSession,
  FINGERPRINT_VERSION,
  MicrophoneCaptureController,
  SAMPLE_MAX_SECONDS,
  decodeFingerprint,
  decodeLocalAudioToPcm11025,
  decodeWavBufferToMono11025,
  encodeMonoWavBuffer,
  fingerprintPcm,
  identifyAcousticSample,
  resampleToMono11025,
} from '../../web/src/acoustic-recognition.mjs';
import {
  OFFICIAL_MUSIC_SERVICES,
  buildInitialSearchTerms,
  isAllowedOfficialSearchUrl,
  isProtectedProfile,
  prepareOfficialSearchLinks,
  suggestMetadataFromTrack,
  validateExternalSearchQuery,
} from '../../web/src/metadata-services.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

/**
 * Gera um sinal sintético não musical (sequência determinística de pulsos FSK / multifrequência)
 * para testes acústicos reproduzíveis sem usar áudio ou mídia real.
 */
function generateSyntheticNonMusicalSignal(seed, durationSec = 14, sampleRate = ACOUSTIC_SAMPLE_RATE) {
  let state = (seed >>> 0) || 1;
  const nextRand = () => {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return state / 0x100000000;
  };

  const totalSamples = Math.floor(durationSec * sampleRate);
  const out = new Float32Array(totalSamples);
  const slotSamples = Math.floor(sampleRate * 0.22); // janelas de 220 ms
  const numSlots = Math.ceil(totalSamples / slotSamples);

  const slots = [];
  for (let s = 0; s < numSlots; s += 1) {
    // 3 portadoras não musicais espalhadas em bandas distintas
    const f1 = 180 + Math.floor(nextRand() * 280);
    const f2 = 620 + Math.floor(nextRand() * 750);
    const f3 = 1650 + Math.floor(nextRand() * 1900);
    const sweep = (nextRand() - 0.5) * 140;
    slots.push({ f1, f2, f3, sweep });
  }

  for (let i = 0; i < totalSamples; i += 1) {
    const slotIdx = Math.min(numSlots - 1, Math.floor(i / slotSamples));
    const local = (i - slotIdx * slotSamples) / slotSamples;
    const t = i / sampleRate;
    const { f1, f2, f3, sweep } = slots[slotIdx];
    const env = Math.sin(Math.PI * Math.min(1, Math.max(0, local)));
    const signal =
      Math.sin(2 * Math.PI * (f1 + sweep * local * 0.25) * t) * 0.42
      + Math.sin(2 * Math.PI * (f2 + sweep * local * 0.5) * t) * 0.34
      + Math.sin(2 * Math.PI * (f3 - sweep * local * 0.35) * t) * 0.24;
    out[i] = signal * (0.25 + 0.75 * env) * 0.8;
  }
  return out;
}

function addDeterministicNoise(pcm, noiseAmplitude = 0.08, seed = 999) {
  let state = seed >>> 0;
  const out = new Float32Array(pcm.length);
  for (let i = 0; i < pcm.length; i += 1) {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    const n = ((state / 0x100000000) * 2 - 1) * noiseAmplitude;
    out[i] = Math.max(-1, Math.min(1, pcm[i] + n));
  }
  return out;
}

function createFakeMemoryStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
  };
}

function createFakeMicEnvironment({
  chunksToEmit = [],
  sampleRate = ACOUSTIC_SAMPLE_RATE,
  delayGetUserMedia = false,
  getUserMediaError = null,
} = {}) {
  const trackStops = [];
  let ctxClosed = 0;
  let disconnected = 0;
  let pendingGUMResolve = null;
  let lastProcessor = null;

  const mediaDevices = {
    getUserMedia() {
      if (getUserMediaError) return Promise.reject(getUserMediaError);
      const makeStream = () => ({
        getTracks: () => [
          {
            kind: 'audio',
            readyState: 'live',
            stop() {
              this.readyState = 'ended';
              trackStops.push(Date.now());
            },
          },
        ],
      });
      if (delayGetUserMedia) {
        return new Promise((resolve) => {
          pendingGUMResolve = () => resolve(makeStream());
        });
      }
      return Promise.resolve(makeStream());
    },
  };

  class FakeAudioContext {
    constructor() {
      this.sampleRate = sampleRate;
      this.destination = { kind: 'destination' };
    }

    createMediaStreamSource() {
      return {
        connect() {},
        disconnect() { disconnected += 1; },
      };
    }

    createScriptProcessor() {
      const node = {
        onaudioprocess: null,
        connect() {},
        disconnect() { disconnected += 1; },
      };
      lastProcessor = node;
      return node;
    }

    createGain() {
      return {
        gain: { value: 1 },
        connect() {},
        disconnect() { disconnected += 1; },
      };
    }

    close() {
      ctxClosed += 1;
      return Promise.resolve();
    }
  }

  return {
    mediaDevices,
    FakeAudioContext,
    resolveDelayedGUM() {
      pendingGUMResolve?.();
    },
    emitChunks(chunks = chunksToEmit) {
      if (!lastProcessor?.onaudioprocess) return;
      for (const chunk of chunks) {
        if (!lastProcessor.onaudioprocess) break;
        lastProcessor.onaudioprocess({
          inputBuffer: {
            getChannelData: () => chunk,
          },
        });
      }
    },
    getStats: () => ({
      trackStops: trackStops.length,
      ctxClosed,
      disconnected,
    }),
  };
}

// =========================================================================
// 1. Impressão acústica compacta, tolerância a deslocamento, ruído e ambiguidade
// =========================================================================

test('0.8.0 Reconhecimento local: impressão compacta, truncamento seguro, deslocamento temporal e abstenção em ambiguidade', async () => {
  assert.equal(WEB_VERSION, '1.0.0');

  // Silêncio e áudio muito curto geram impressão vazia
  assert.equal(fingerprintPcm(new Float32Array(ACOUSTIC_SAMPLE_RATE * 2)).byteLength, 0);
  assert.equal(fingerprintPcm(new Float32Array(128)).byteLength, 0);

  // Sinais sintéticos não musicais distintos (A, B, C, D)
  const sigA = generateSyntheticNonMusicalSignal(101, 14);
  const sigB = generateSyntheticNonMusicalSignal(202, 14);
  const sigC = generateSyntheticNonMusicalSignal(303, 14);
  const sigD = generateSyntheticNonMusicalSignal(404, 6);

  const fpA = fingerprintPcm(sigA);
  const fpB = fingerprintPcm(sigB);
  const fpC = fingerprintPcm(sigC);

  assert.ok(fpA.byteLength > 24);
  assert.ok(fpB.byteLength > 24);
  assert.ok(fpC.byteLength > 24);
  assert.ok(fpB.byteLength < sigB.byteLength / 4, 'Impressão deve ser bem mais compacta que o PCM');

  const decodedB = decodeFingerprint(fpB);
  assert.equal(decodedB.valid, true);
  assert.equal(decodedB.version, FINGERPRINT_VERSION);
  assert.equal(decodedB.truncated, false);
  assert.ok(decodedB.landmarks.length > 50);

  // Tolerância a truncamento sem lançar exceção
  const truncatedBytes = fpB.slice(0, Math.floor(fpB.byteLength / 2));
  const decodedTrunc = decodeFingerprint(truncatedBytes);
  assert.equal(decodedTrunc.valid, true);
  assert.equal(decodedTrunc.truncated, true);
  assert.ok(decodedTrunc.landmarks.length > 10);
  assert.equal(decodeFingerprint(new Uint8Array([1, 2, 3])).valid, false);

  const refs = new Map([
    ['track_a', fpA],
    ['track_b', fpB],
    ['track_c', fpC],
  ]);

  // Trecho deslocado em 4,2 s dentro de B, com ganho reduzido (0,3x) e ruído moderado
  const offsetSec = 4.2;
  const startIdx = Math.floor(offsetSec * ACOUSTIC_SAMPLE_RATE);
  const clipLen = Math.floor(5.0 * ACOUSTIC_SAMPLE_RATE);
  const rawClip = sigB.slice(startIdx, startIdx + clipLen).map((v) => v * 0.3);
  const noisyClip = addDeterministicNoise(rawClip, 0.03, 777);

  const identified = identifyAcousticSample(noisyClip, refs);
  assert.equal(identified.status, 'match');
  assert.equal(identified.abstained, false);
  assert.equal(identified.best?.id, 'track_b');
  assert.ok(identified.best.score >= 55, `Esperava score alto, recebeu ${identified.best.score}`);
  assert.ok(
    Math.abs(identified.best.offsetMs - 4200) <= 350,
    `Esperava offset ~4200 ms, recebeu ${identified.best.offsetMs} ms`,
  );

  // Sinal D não relacionado não produz falso positivo
  const unmatched = identifyAcousticSample(sigD, refs);
  assert.equal(unmatched.status, 'no_match');
  assert.equal(unmatched.best, null);

  // Ambiguidade: duas referências idênticas ou quase idênticas -> abstenção obrigatória
  const ambiguousRefs = new Map([
    ['track_b_orig', fpB],
    ['track_b_copy', fpB.slice()],
    ['track_a', fpA],
  ]);
  const ambiguousRes = identifyAcousticSample(noisyClip, ambiguousRefs);
  assert.equal(ambiguousRes.status, 'ambiguous');
  assert.equal(ambiguousRes.abstained, true);
  assert.equal(ambiguousRes.best, null);
  assert.ok(ambiguousRes.candidates.length >= 2);

  // Decodificação via Web Audio mock (44100 Hz estéreo -> reamostragem 11025 Hz mono) + fechamento do AudioContext
  const sig44k = generateSyntheticNonMusicalSignal(202, 6, 44100);
  let closedCount = 0;
  class MockDecodeAudioContext {
    async decodeAudioData() {
      return {
        numberOfChannels: 2,
        sampleRate: 44100,
        getChannelData: () => sig44k,
      };
    }

    async close() {
      closedCount += 1;
    }
  }
  const decodedViaWebAudio = await decodeLocalAudioToPcm11025(new ArrayBuffer(64), {
    maxSeconds: 6,
    AudioContextCtor: MockDecodeAudioContext,
  });
  assert.equal(closedCount, 1);
  assert.ok(Math.abs(decodedViaWebAudio.length - 6 * ACOUSTIC_SAMPLE_RATE) <= 2);

  // Codificação/decodificação WAV pura de fallback
  const wavBuf = encodeMonoWavBuffer(sigB.slice(0, ACOUSTIC_SAMPLE_RATE * 5), ACOUSTIC_SAMPLE_RATE);
  const decodedWav = decodeWavBufferToMono11025(wavBuf, 5);
  assert.equal(decodedWav.length, ACOUSTIC_SAMPLE_RATE * 5);
  assert.equal(resampleToMono11025([], 11025).length, 0);
});

// =========================================================================
// 2. Consentimento, seleção explícita, microfone, isolamento de perfil e limpeza
// =========================================================================

test('0.8.0 Sessão local: consentimento explícito, escolha de faixas, liberação de microfone, isolamento e perfil protegido', async () => {
  const sigA = generateSyntheticNonMusicalSignal(501, 10);
  const sigB = generateSyntheticNonMusicalSignal(602, 10);
  const wavA = encodeMonoWavBuffer(sigA, ACOUSTIC_SAMPLE_RATE);
  const wavB = encodeMonoWavBuffer(sigB, ACOUSTIC_SAMPLE_RATE);

  const trackA = { recordingId: 'rec_synth_a', title: 'Sinal A', artist: 'Lab', album: 'Testes', durationMs: 10_000, file: { arrayBuffer: async () => wavA } };
  const trackB = { recordingId: 'rec_synth_b', title: 'Sinal B', artist: 'Lab', album: 'Testes', durationMs: 10_000, file: { arrayBuffer: async () => wavB } };

  // 2.1 Sem consentimento: indexação e comparação bloqueadas
  const fakeMic = createFakeMicEnvironment();
  const micCtrl = new MicrophoneCaptureController({
    mediaDevices: fakeMic.mediaDevices,
    AudioContextCtor: fakeMic.FakeAudioContext,
  });
  const session = new AcousticRecognitionSession({
    initialSnapshot: { authenticated: false },
    micController: micCtrl,
    decodeAudio: (src, opts) => decodeLocalAudioToPcm11025(src, { ...opts, AudioContextCtor: undefined }),
  });

  assert.equal(session.consentGranted, false);
  session.setTrackSelected(trackA.recordingId, true);
  const blockedIndex = await session.indexSelectedTracks([trackA, trackB]);
  assert.equal(blockedIndex.ok, false);
  assert.equal(blockedIndex.code, 'CONSENT_REQUIRED');

  // 2.2 Com consentimento: apenas a faixa explicitamente selecionada (A) é indexada; B fica de fora
  assert.equal(session.setConsent(true).ok, true);
  const indexed = await session.indexSelectedTracks([trackA, trackB]);
  assert.equal(indexed.ok, true);
  assert.equal(indexed.indexedCount, 1);
  assert.deepEqual(session.getSnapshot().indexedIds, ['rec_synth_a']);

  // 2.3 Comparação de arquivo de trecho escolhido pelo usuário (recorte de A deslocado em 3 s)
  const sampleClipA = encodeMonoWavBuffer(sigA.slice(ACOUSTIC_SAMPLE_RATE * 3, ACOUSTIC_SAMPLE_RATE * 8), ACOUSTIC_SAMPLE_RATE);
  const fileMatch = await session.compareAudioFile({ arrayBuffer: async () => sampleClipA });
  assert.equal(fileMatch.ok, true);
  assert.equal(fileMatch.result.status, 'match');
  assert.equal(fileMatch.result.best.id, 'rec_synth_a');
  assert.ok(Math.abs(fileMatch.result.best.offsetMs - 3000) <= 350);

  // 2.4 Captura via microfone (Web Audio): identifica trecho e libera MediaStreamTrack + AudioContext imediatamente
  const chunkSize = 4096;
  const micSlice = sigA.slice(ACOUSTIC_SAMPLE_RATE * 2, ACOUSTIC_SAMPLE_RATE * 7);
  const micChunks = [];
  for (let i = 0; i < micSlice.length; i += chunkSize) {
    micChunks.push(micSlice.slice(i, i + chunkSize));
  }
  const capturePromise = session.captureAndCompareMicrophone({ maxSeconds: 5 });
  await Promise.resolve();
  await Promise.resolve();
  fakeMic.emitChunks(micChunks);
  session.finishCaptureEarly();
  const micRes = await capturePromise;

  assert.equal(micRes.ok, true);
  assert.equal(micRes.result.status, 'match');
  assert.equal(micRes.result.best.id, 'rec_synth_a');
  assert.equal(session.isCapturing, false);
  assert.ok(fakeMic.getStats().trackStops >= 1, 'MediaStreamTrack deve ser parado');
  assert.ok(fakeMic.getStats().ctxClosed >= 1, 'AudioContext deve ser fechado');

  // 2.5 Ocultar página (visibilitychange -> hidden) cancela e libera microfone imediatamente
  const beforeStops = fakeMic.getStats().trackStops;
  const beforeCloses = fakeMic.getStats().ctxClosed;
  const hiddenCapture = session.captureAndCompareMicrophone({ maxSeconds: SAMPLE_MAX_SECONDS });
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(session.isCapturing, true);
  session.handlePageHidden();
  const hiddenRes = await hiddenCapture;
  assert.equal(hiddenRes.ok, false);
  assert.equal(hiddenRes.cancelled, true);
  assert.equal(session.isCapturing, false);
  assert.equal(fakeMic.getStats().trackStops, beforeStops + 1);
  assert.equal(fakeMic.getStats().ctxClosed, beforeCloses + 1);

  // 2.6 Troca de perfil durante getUserMedia pendente libera stream tardio, limpa índice e isola escopos
  const delayedEnv = createFakeMicEnvironment({ delayGetUserMedia: true });
  const delayedCtrl = new MicrophoneCaptureController({
    mediaDevices: delayedEnv.mediaDevices,
    AudioContextCtor: delayedEnv.FakeAudioContext,
  });
  const scopedSession = new AcousticRecognitionSession({
    initialSnapshot: { authenticated: true, activeProfile: { id: '11111111-1111-4111-8111-111111111111', name: 'Perfil A' } },
    micController: delayedCtrl,
    decodeAudio: (src, opts) => decodeLocalAudioToPcm11025(src, { ...opts, AudioContextCtor: undefined }),
  });
  scopedSession.setConsent(true);
  scopedSession.setTrackSelected(trackA.recordingId, true);
  await scopedSession.indexSelectedTracks([trackA]);
  assert.equal(scopedSession.getSnapshot().indexedCount, 1);

  const pendingCap = scopedSession.captureAndCompareMicrophone({ maxSeconds: 5 });
  await Promise.resolve();
  // Troca para Perfil B enquanto o prompt de microfone ainda não resolveu
  const changed = scopedSession.setScope({
    authenticated: true,
    activeProfile: { id: '22222222-2222-4222-8222-222222222222', name: 'Perfil B' },
  });
  assert.equal(changed, true);
  // Mesmo que o navegador resolva a permissão tardiamente, a track é parada imediatamente
  delayedEnv.resolveDelayedGUM();
  const delayedRes = await pendingCap;
  assert.equal(delayedRes.ok, false);
  assert.equal(delayedEnv.getStats().trackStops, 1, 'Stream resolvido tardiamente deve ser parado imediatamente');
  assert.equal(scopedSession.consentGranted, false);
  assert.equal(scopedSession.getSnapshot().indexedCount, 0);
  assert.equal(scopedSession.getSnapshot().selectedIds.length, 0);
  assert.equal(scopedSession.getSnapshot().lastResult, null);

  // 2.7 Perfil protegido bloqueia consentimento, indexação e microfone
  const protectedSnap = {
    authenticated: true,
    activeProfile: { id: '33333333-3333-4333-8333-333333333333', name: 'Infantil', protected: true },
  };
  assert.equal(isProtectedProfile(protectedSnap), true);
  scopedSession.setScope(protectedSnap);
  assert.equal(scopedSession.isProtected, true);
  assert.equal(scopedSession.setConsent(true).code, 'PROTECTED_PROFILE');
  assert.equal((await scopedSession.indexSelectedTracks([trackA])).code, 'PROTECTED_PROFILE');
  assert.equal((await scopedSession.captureAndCompareMicrophone()).code, 'PROTECTED_PROFILE');

  // 2.8 Limpeza explícita
  session.clearAll({ revokeConsent: true });
  assert.equal(session.consentGranted, false);
  assert.equal(session.getSnapshot().indexedCount, 0);
  assert.equal(session.getSnapshot().lastResult, null);
});

// =========================================================================
// 3. Sugestões locais de metadados por nome de arquivo e edição reversível
// =========================================================================

test('0.8.0 Sugestões de metadados por nome de arquivo: limpa prefixos, não altera arquivo original e salva reversível por perfil', () => {
  const track1 = {
    recordingId: 'rec_meta_1',
    title: '03 - Caio Serra - Vento Sul',
    artist: 'Artista desconhecido',
    album: 'Arquivos locais',
    folder: 'Viagem',
    fileName: '03 - Caio Serra - Vento Sul.mp3',
  };
  const s1 = suggestMetadataFromTrack(track1);
  assert.equal(s1.ok, true);
  assert.deepEqual(s1.suggestion, {
    title: 'Vento Sul',
    artist: 'Caio Serra',
    album: 'Viagem',
  });
  assert.equal(s1.hasChanges, true);
  // Nunca modifica o objeto original automaticamente
  assert.equal(track1.artist, 'Artista desconhecido');

  // Padrão Artista - Álbum - Título com underscores e caminho privado descartado
  const track2 = {
    recordingId: 'rec_meta_2',
    title: 'faixa',
    artist: '',
    album: '',
    folder: 'Downloads',
    fileName: 'C:\\Users\\Lia\\02_Lia_Mar_-_Mar_Aberto_-_Brisa_Forte.flac',
  };
  const s2 = suggestMetadataFromTrack(track2);
  assert.equal(s2.ok, true);
  assert.deepEqual(s2.suggestion, {
    title: 'Brisa Forte',
    artist: 'Lia Mar',
    album: 'Mar Aberto',
  });

  // Persistência local isolada e reversível via LibraryStore
  const storage = createFakeMemoryStorage();
  const store = new LibraryStore({
    snapshot: { authenticated: false },
    storage,
    legacyFavorites: () => new Set(),
  });
  store.saveEdit(store.token, track1, s1.suggestion);
  assert.deepEqual(store.displayTrack(track1).artist, 'Caio Serra');
  assert.deepEqual(store.displayTrack(track1).title, 'Vento Sul');

  // Reversível para os dados originais
  store.saveEdit(store.token, track1, null);
  assert.equal(store.displayTrack(track1).artist, 'Artista desconhecido');
});

// =========================================================================
// 4. Busca oficial por links HTTPS (MusicBrainz, Spotify, YouTube Music, Deezer)
// =========================================================================

test('0.8.0 Busca oficial: links HTTPS MusicBrainz/Spotify/YouTube Music, bloqueio de dados privados, confirmação e perfil protegido', () => {
  const initialTerms = buildInitialSearchTerms({
    recordingId: 'rec_priv_99',
    title: 'Vento Sul',
    artist: 'Caio Serra',
    fileName: 'C:\\Musicas\\01 - Vento Sul.mp3',
  });
  assert.equal(initialTerms, 'Vento Sul Caio Serra');

  // Termo válido sem confirmação: exibe divulgação mas não libera links ainda
  const unconfirmed = prepareOfficialSearchLinks('Vento Sul Caio Serra', { confirmed: false });
  assert.equal(unconfirmed.ok, true);
  assert.equal(unconfirmed.confirmed, false);
  assert.equal(unconfirmed.code, 'CONFIRMATION_REQUIRED');
  assert.equal(unconfirmed.links.length, 0);
  assert.equal(unconfirmed.disclosure.sentText, 'Vento Sul Caio Serra');
  assert.ok(unconfirmed.disclosure.destinations.some((d) => d.host === 'musicbrainz.org'));
  assert.ok(unconfirmed.disclosure.destinations.some((d) => d.host === 'open.spotify.com'));
  assert.ok(unconfirmed.disclosure.destinations.some((d) => d.host === 'music.youtube.com'));

  // Com confirmação consciente: libera links HTTPS oficiais verificados
  const confirmed = prepareOfficialSearchLinks('Vento Sul Caio Serra', { confirmed: true });
  assert.equal(confirmed.ok, true);
  assert.equal(confirmed.confirmed, true);
  assert.equal(confirmed.links.length, OFFICIAL_MUSIC_SERVICES.length);

  const byId = new Map(confirmed.links.map((l) => [l.id, l]));
  assert.equal(byId.get('musicbrainz_recording').url, 'https://musicbrainz.org/search?query=Vento%20Sul%20Caio%20Serra&type=recording');
  assert.equal(byId.get('musicbrainz_release').url, 'https://musicbrainz.org/search?query=Vento%20Sul%20Caio%20Serra&type=release');
  assert.equal(byId.get('spotify').url, 'https://open.spotify.com/search/Vento%20Sul%20Caio%20Serra');
  assert.equal(byId.get('youtube_music').url, 'https://music.youtube.com/search?q=Vento%20Sul%20Caio%20Serra');

  for (const link of confirmed.links) {
    assert.equal(isAllowedOfficialSearchUrl(link.url), true);
  }
  assert.equal(isAllowedOfficialSearchUrl('http://musicbrainz.org/search?query=a'), false);
  assert.equal(isAllowedOfficialSearchUrl('https://proxy.terceiro.invalid/search?q=a'), false);

  // Bloqueio estrito de URLs, caminhos, nomes de arquivo privados, IDs internos, e-mails, tokens e bidi
  const forbiddenQueries = [
    'https://open.spotify.com/track/abc',
    'www.exemplo.com/faixa',
    'C:\\Users\\Lia\\Brisa.mp3',
    '/storage/emulated/0/Music/Brisa.mp3',
    '../privado/musica',
    '01 - Brisa.mp3',
    'backup.json',
    'rec_local_12345',
    'web-local:rec_1234',
    '11111111-1111-4111-8111-111111111111',
    'a3f8c901b2d4e5f60718293a4b5c6d7e',
    'pessoa@exemplo.invalid',
    'Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig',
    'access_token=segredo123',
    'Brisa\u202Egpj',
  ];
  for (const bad of forbiddenQueries) {
    const res = validateExternalSearchQuery(bad);
    assert.equal(res.ok, false, `Deveria bloquear termo: ${bad}`);
    const prep = prepareOfficialSearchLinks(bad, { confirmed: true });
    assert.equal(prep.ok, false);
    assert.equal(prep.links.length, 0);
  }

  // Perfil protegido bloqueado nas consultas externas
  const blockedProtected = prepareOfficialSearchLinks('Vento Sul', {
    syncSnapshot: { authenticated: true, activeProfile: { id: 'p1', name: 'Criança', isProtected: true } },
    confirmed: true,
  });
  assert.equal(blockedProtected.ok, false);
  assert.equal(blockedProtected.code, 'PROTECTED_PROFILE');
  assert.equal(blockedProtected.links.length, 0);
});

// =========================================================================
// 5. Privacidade absoluta, ausência de rede/scripts externos e UI acessível pt-BR
// =========================================================================

test('0.8.0 Módulos novos sem rede/disco, sem scripts externos e UI acessível em pt-BR conectada ao editor de capas', async () => {
  const [indexHtml, remoteHtml, acousticSrc, metaSrc, viewSrc, libraryViewSrc, appSrc] = await Promise.all([
    fs.readFile(path.join(WEB_DIR, 'index.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'remote.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'acoustic-recognition.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'metadata-services.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'recognition-view.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'library-view.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'app.mjs'), 'utf8'),
  ]);

  const stripComments = (src) => src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  const combinedNewCode = stripComments(`${acousticSrc}\n${metaSrc}\n${viewSrc}`);

  // Zero chamadas de rede e zero escrita em storage/IndexedDB nos módulos 0.8.0
  assert.equal(/\bfetch\b|\bXMLHttpRequest\b|\bWebSocket\b|\bEventSource\b|\bsendBeacon\b/.test(combinedNewCode), false);
  assert.equal(/\blocalStorage\b|\bsessionStorage\b|\bindexedDB\b/.test(combinedNewCode), false);

  // Zero scripts externos no HTML
  assert.equal(/<script[^>]+src=["']https?:\/\//i.test(indexHtml + remoteHtml), false);

  // Navegação, picker de trecho, sugestão no editor existente e lifecycle de microfone
  assert.match(indexHtml, /data-nav="recognition"/);
  assert.match(indexHtml, /id="badge-recognition"/);
  assert.match(indexHtml, /id="recognition-sample-picker"/);
  assert.match(indexHtml, /data-suggest-filename/);
  assert.match(libraryViewSrc, /applyFilenameSuggestionToForm/);

  assert.match(appSrc, /RecognitionView/);
  assert.match(appSrc, /handlePageHidden/);
  assert.match(appSrc, /handleScopeChange/);
  assert.match(appSrc, /recognitionView\?\.dispose\(\)/);
  assert.match(appSrc, /recognitionView\?\.stopCapture/);

  // Controles acessíveis em pt-BR (consentimento, seleção, microfone, arquivo, metadados, editor de capas e busca oficial)
  assert.match(viewSrc, /id="recognition-consent-check"/);
  assert.match(viewSrc, /id="btn-rec-index"/);
  assert.match(viewSrc, /id="btn-rec-mic-start"/);
  assert.match(viewSrc, /id="btn-rec-mic-stop"/);
  assert.match(viewSrc, /id="btn-rec-pick-sample"/);
  assert.match(viewSrc, /id="btn-rec-clear-all"/);
  assert.match(viewSrc, /id="metadata-track-select"/);
  assert.match(viewSrc, /id="btn-meta-apply"/);
  assert.match(viewSrc, /id="btn-meta-restore"/);
  assert.match(viewSrc, /id="btn-meta-open-editor"/);
  assert.match(viewSrc, /openEditor/);
  assert.match(viewSrc, /id="official-search-query"/);
  assert.match(viewSrc, /id="official-search-confirm"/);
  assert.match(viewSrc, /id="official-search-disclosure"/);
  assert.match(viewSrc, /O que será enviado e para quem/);
  assert.match(viewSrc, /rel="noopener noreferrer"/);
  assert.match(viewSrc, /btn-official-open-integrations/);
});
