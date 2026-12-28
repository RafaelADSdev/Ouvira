/**
 * Reconhecimento acústico 100% local via Web Audio API (Ouvira Web 0.8.0 · docs/contrato-0.8.0.md).
 *
 * Garantias estritas de privacidade e recursos:
 * - Zero chamadas de rede: nunca envia áudio, PCM, trechos ou impressões acústicas.
 * - Zero gravação de PCM ou impressões em disco (somente memória RAM isolada por escopo).
 * - Processa exclusivamente faixas locais explicitamente escolhidas pelo usuário no escopo ativo.
 * - Microfone exige consentimento explícito e ação consciente; nunca inicia ao abrir a tela.
 * - Libera imediatamente MediaStreamTracks e AudioContext ao terminar, cancelar, ocultar aba,
 *   sair da página, navegar para fora ou trocar de conta/perfil (incluindo perfil protegido).
 * - Tolera deslocamento temporal, diferenças de ganho e ruído moderado; abstém-se em ambiguidade.
 */

import { resolveListeningScope } from './listening-insights.mjs';
import { isProtectedProfile } from './metadata-services.mjs';

export const ACOUSTIC_SAMPLE_RATE = 11025;
export const REFERENCE_MAX_SECONDS = 120;
export const SAMPLE_MAX_SECONDS = 10;

export const FINGERPRINT_VERSION = 1;
const FINGERPRINT_MAGIC = Object.freeze([0x4f, 0x56, 0x41, 0x31]); // 'OVA1'
const HEADER_BYTES = 12;
const RECORD_BYTES = 5;

const FFT_SIZE = 512;
const HOP_SIZE = 256;
export const FRAME_DURATION_MS = (HOP_SIZE / ACOUSTIC_SAMPLE_RATE) * 1000;

const MIN_NON_SILENT_FRAMES = 8;
const MIN_SIGNAL_RMS = 1e-4;
const MIN_FRAME_RMS = 0.005;
const MIN_SAMPLE_LANDMARKS = 8;
const MIN_ALIGNED_HITS = 10;
const MIN_COVERAGE = 0.06;
const MIN_RELIABLE_SCORE = 30;
const AMBIGUITY_SCORE_MARGIN = 12;
const AMBIGUITY_HIT_RATIO = 0.82;
const MAX_LANDMARKS_PER_TRACK = 14_000;
const MAX_OCCURRENCES_PER_HASH = 24;
const FAN_OUT = 4;
const TARGET_MIN_DT = 3;
const TARGET_MAX_DT = 64;

const FREQ_BANDS = Object.freeze([
  [4, 12],
  [12, 24],
  [24, 48],
  [48, 96],
  [96, 160],
  [160, 240],
]);

// Tabelas pré-calculadas para FFT radix-2 de 512 pontos e janela de Hann
const HANN_WINDOW = new Float32Array(FFT_SIZE);
const BIT_REV = new Uint16Array(FFT_SIZE);
const COS_TABLE = new Float32Array(FFT_SIZE / 2);
const SIN_TABLE = new Float32Array(FFT_SIZE / 2);

(() => {
  const bits = Math.log2(FFT_SIZE);
  for (let i = 0; i < FFT_SIZE; i += 1) {
    HANN_WINDOW[i] = 0.5 * (1 - Math.cos((2 * Math.PI * i) / (FFT_SIZE - 1)));
    let rev = 0;
    let x = i;
    for (let b = 0; b < bits; b += 1) {
      rev = (rev << 1) | (x & 1);
      x >>= 1;
    }
    BIT_REV[i] = rev;
  }
  for (let i = 0; i < FFT_SIZE / 2; i += 1) {
    const angle = (-2 * Math.PI * i) / FFT_SIZE;
    COS_TABLE[i] = Math.cos(angle);
    SIN_TABLE[i] = Math.sin(angle);
  }
})();

function fft512(re, im) {
  for (let i = 0; i < FFT_SIZE; i += 1) {
    const j = BIT_REV[i];
    if (j > i) {
      const tr = re[i];
      re[i] = re[j];
      re[j] = tr;
      const ti = im[i];
      im[i] = im[j];
      im[j] = ti;
    }
  }
  for (let size = 2; size <= FFT_SIZE; size <<= 1) {
    const half = size >> 1;
    const step = FFT_SIZE / size;
    for (let start = 0; start < FFT_SIZE; start += size) {
      for (let k = 0; k < half; k += 1) {
        const tw = k * step;
        const wr = COS_TABLE[tw];
        const wi = SIN_TABLE[tw];
        const idx = start + k + half;
        const xr = re[idx] * wr - im[idx] * wi;
        const xi = re[idx] * wi + im[idx] * wr;
        const base = start + k;
        re[idx] = re[base] - xr;
        im[idx] = im[base] - xi;
        re[base] += xr;
        im[base] += xi;
      }
    }
  }
}

/**
 * Converte um ou mais canais PCM para mono normalizado (-1..+1) em 11025 Hz,
 * limitado à duração máxima informada.
 */
export function resampleToMono11025(channelsInput, sourceSampleRate = ACOUSTIC_SAMPLE_RATE, maxSeconds = REFERENCE_MAX_SECONDS) {
  const rate = Number(sourceSampleRate);
  if (!Number.isFinite(rate) || rate <= 0) {
    return new Float32Array(0);
  }
  const channels = Array.isArray(channelsInput)
    ? channelsInput.filter((ch) => ch && ch.length > 0)
    : (channelsInput && channelsInput.length > 0 ? [channelsInput] : []);
  if (!channels.length) return new Float32Array(0);

  const maxSec = Math.max(0.25, Math.min(REFERENCE_MAX_SECONDS, Number(maxSeconds) || REFERENCE_MAX_SECONDS));
  const maxSourceSamples = Math.min(channels[0].length, Math.floor(rate * maxSec));
  if (maxSourceSamples <= 0) return new Float32Array(0);

  // Mixagem para mono
  const mono = new Float32Array(maxSourceSamples);
  const invCh = 1 / channels.length;
  for (let i = 0; i < maxSourceSamples; i += 1) {
    let sum = 0;
    for (let c = 0; c < channels.length; c += 1) {
      const sample = channels[c][i];
      if (Number.isFinite(sample)) sum += sample;
    }
    mono[i] = sum * invCh;
  }

  let out;
  const maxTargetSamples = Math.floor(ACOUSTIC_SAMPLE_RATE * maxSec);
  if (Math.abs(rate - ACOUSTIC_SAMPLE_RATE) < 1) {
    out = mono.length > maxTargetSamples ? mono.slice(0, maxTargetSamples) : mono;
  } else {
    const ratio = rate / ACOUSTIC_SAMPLE_RATE;
    const outLen = Math.min(maxTargetSamples, Math.floor(mono.length / ratio));
    out = new Float32Array(outLen);
    if (ratio > 1) {
      // Decimação com média de bloco (anti-aliasing simples e determinístico)
      for (let i = 0; i < outLen; i += 1) {
        const start = Math.floor(i * ratio);
        const end = Math.min(mono.length, Math.max(start + 1, Math.floor((i + 1) * ratio)));
        let acc = 0;
        for (let s = start; s < end; s += 1) acc += mono[s];
        out[i] = acc / (end - start);
      }
    } else {
      // Interpolação linear para taxas abaixo de 11025 Hz
      for (let i = 0; i < outLen; i += 1) {
        const pos = i * ratio;
        const idx = Math.floor(pos);
        const frac = pos - idx;
        const a = mono[idx] || 0;
        const b = mono[Math.min(mono.length - 1, idx + 1)] || 0;
        out[i] = a + (b - a) * frac;
      }
    }
  }

  // Remove offset DC e verifica energia mínima
  let mean = 0;
  for (let i = 0; i < out.length; i += 1) mean += out[i];
  mean /= Math.max(1, out.length);

  let sumSq = 0;
  let peak = 0;
  for (let i = 0; i < out.length; i += 1) {
    const v = out[i] - mean;
    out[i] = v;
    sumSq += v * v;
    const abs = Math.abs(v);
    if (abs > peak) peak = abs;
  }
  const rms = Math.sqrt(sumSq / Math.max(1, out.length));
  if (rms < MIN_SIGNAL_RMS || peak < MIN_SIGNAL_RMS) {
    return new Float32Array(0);
  }

  // Normaliza para faixa -1..+1 (invariante ao volume de gravação)
  const scale = 1 / peak;
  for (let i = 0; i < out.length; i += 1) {
    out[i] = Math.max(-1, Math.min(1, out[i] * scale));
  }
  return out;
}

/**
 * Gera uma impressão acústica binária versionada e compacta (sem armazenar PCM).
 * Retorna Uint8Array vazio se o áudio for insuficiente ou silencioso.
 */
export function fingerprintPcm(pcmInput) {
  if (!pcmInput || typeof pcmInput.length !== 'number' || pcmInput.length < FFT_SIZE * 2) {
    return new Uint8Array(0);
  }
  const maxSamples = ACOUSTIC_SAMPLE_RATE * REFERENCE_MAX_SECONDS;
  const len = Math.min(pcmInput.length, maxSamples);

  // Verificação rápida de silêncio e normalização segura caso o chamador envie PCM bruto
  let sumSq = 0;
  let peak = 0;
  for (let i = 0; i < len; i += 1) {
    const v = Number.isFinite(pcmInput[i]) ? pcmInput[i] : 0;
    sumSq += v * v;
    const abs = Math.abs(v);
    if (abs > peak) peak = abs;
  }
  const rms = Math.sqrt(sumSq / Math.max(1, len));
  if (rms < MIN_SIGNAL_RMS || peak < MIN_SIGNAL_RMS) {
    return new Uint8Array(0);
  }
  const normScale = peak > 0 ? 1 / peak : 1;

  const frameCount = Math.min(65535, Math.floor((len - FFT_SIZE) / HOP_SIZE) + 1);
  if (frameCount < MIN_NON_SILENT_FRAMES) {
    return new Uint8Array(0);
  }

  const re = new Float32Array(FFT_SIZE);
  const im = new Float32Array(FFT_SIZE);
  const mag = new Float32Array(FFT_SIZE / 2);

  const peaks = []; // { t, f }
  let nonSilentFrames = 0;

  for (let frame = 0; frame < frameCount; frame += 1) {
    const base = frame * HOP_SIZE;
    let frameSq = 0;
    for (let i = 0; i < FFT_SIZE; i += 1) {
      const sample = (Number.isFinite(pcmInput[base + i]) ? pcmInput[base + i] : 0) * normScale;
      frameSq += sample * sample;
      re[i] = sample * HANN_WINDOW[i];
      im[i] = 0;
    }
    const frameRms = Math.sqrt(frameSq / FFT_SIZE);
    if (frameRms < MIN_FRAME_RMS) continue;
    nonSilentFrames += 1;

    fft512(re, im);

    let magSum = 0;
    for (let k = 4; k <= 240; k += 1) {
      const m = Math.log1p(Math.hypot(re[k], im[k]));
      mag[k] = m;
      magSum += m;
    }
    const frameMean = magSum / (240 - 4 + 1);
    const threshold = Math.max(0.08, frameMean * 1.35);

    const bandPeaks = [];
    for (let b = 0; b < FREQ_BANDS.length; b += 1) {
      const [lo, hi] = FREQ_BANDS[b];
      let bestK = -1;
      let bestM = threshold;
      for (let k = lo; k < hi; k += 1) {
        const m = mag[k];
        if (m > bestM && m >= mag[k - 1] && m >= mag[k + 1]) {
          bestM = m;
          bestK = k;
        }
      }
      if (bestK >= 0) {
        bandPeaks.push({ k: bestK, m: bestM });
      }
    }

    if (!bandPeaks.length) continue;
    bandPeaks.sort((a, b) => b.m - a.m);
    const top = bandPeaks.slice(0, 3);
    const seenBin = new Set();
    for (const p of top) {
      const fBin = Math.min(255, p.k);
      if (seenBin.has(fBin)) continue;
      seenBin.add(fBin);
      peaks.push({ t: frame, f: fBin });
    }
  }

  if (nonSilentFrames < MIN_NON_SILENT_FRAMES || peaks.length < 4) {
    return new Uint8Array(0);
  }

  // Gera pares (landmarks) tempo-frequência resistentes a deslocamento (hash de 21 bits em 3 bytes)
  const rawLandmarks = [];
  for (let i = 0; i < peaks.length; i += 1) {
    const anchor = peaks[i];
    let paired = 0;
    for (let j = i + 1; j < peaks.length && paired < FAN_OUT; j += 1) {
      const target = peaks[j];
      const dt = target.t - anchor.t;
      if (dt < TARGET_MIN_DT) continue;
      if (dt > TARGET_MAX_DT) break;
      const dtBin = Math.min(31, (dt - TARGET_MIN_DT) >> 1);
      const hash = ((anchor.f & 0xff) << 13) | ((target.f & 0xff) << 5) | (dtBin & 0x1f);
      rawLandmarks.push({ hash, t: anchor.t });
      paired += 1;
    }
  }

  if (rawLandmarks.length < MIN_SAMPLE_LANDMARKS) {
    return new Uint8Array(0);
  }

  // Compactação determinística caso ultrapasse o teto por faixa
  let landmarks = rawLandmarks;
  if (rawLandmarks.length > MAX_LANDMARKS_PER_TRACK) {
    const step = rawLandmarks.length / MAX_LANDMARKS_PER_TRACK;
    landmarks = [];
    for (let i = 0; i < MAX_LANDMARKS_PER_TRACK; i += 1) {
      landmarks.push(rawLandmarks[Math.floor(i * step)]);
    }
  }

  const out = new Uint8Array(HEADER_BYTES + landmarks.length * RECORD_BYTES);
  out[0] = FINGERPRINT_MAGIC[0];
  out[1] = FINGERPRINT_MAGIC[1];
  out[2] = FINGERPRINT_MAGIC[2];
  out[3] = FINGERPRINT_MAGIC[3];
  out[4] = FINGERPRINT_VERSION;
  out[5] = 0;
  out[6] = (frameCount >>> 8) & 0xff;
  out[7] = frameCount & 0xff;
  out[8] = (landmarks.length >>> 24) & 0xff;
  out[9] = (landmarks.length >>> 16) & 0xff;
  out[10] = (landmarks.length >>> 8) & 0xff;
  out[11] = landmarks.length & 0xff;

  let offset = HEADER_BYTES;
  for (let i = 0; i < landmarks.length; i += 1) {
    const { hash, t } = landmarks[i];
    out[offset] = (hash >>> 16) & 0xff;
    out[offset + 1] = (hash >>> 8) & 0xff;
    out[offset + 2] = hash & 0xff;
    out[offset + 3] = (t >>> 8) & 0xff;
    out[offset + 4] = t & 0xff;
    offset += RECORD_BYTES;
  }
  return out;
}

/**
 * Decodifica impressão binária tolerando truncamento ou dados corrompidos sem lançar exceções.
 */
export function decodeFingerprint(input) {
  const bytes = input instanceof Uint8Array
    ? input
    : (input instanceof ArrayBuffer ? new Uint8Array(input) : null);
  if (!bytes || bytes.byteLength < HEADER_BYTES) {
    return { valid: false, version: 0, frameCount: 0, landmarks: [] };
  }
  for (let i = 0; i < 4; i += 1) {
    if (bytes[i] !== FINGERPRINT_MAGIC[i]) {
      return { valid: false, version: 0, frameCount: 0, landmarks: [] };
    }
  }
  const version = bytes[4];
  if (version !== FINGERPRINT_VERSION) {
    return { valid: false, version, frameCount: 0, landmarks: [] };
  }
  const frameCount = (bytes[6] << 8) | bytes[7];
  const declaredCount = ((bytes[8] << 24) | (bytes[9] << 16) | (bytes[10] << 8) | bytes[11]) >>> 0;
  const availableRecords = Math.floor((bytes.byteLength - HEADER_BYTES) / RECORD_BYTES);
  const count = Math.min(declaredCount, availableRecords, MAX_LANDMARKS_PER_TRACK);
  const landmarks = new Array(count);
  let offset = HEADER_BYTES;
  for (let i = 0; i < count; i += 1) {
    const hash = (bytes[offset] << 16) | (bytes[offset + 1] << 8) | bytes[offset + 2];
    const t = (bytes[offset + 3] << 8) | bytes[offset + 4];
    landmarks[i] = { hash, t };
    offset += RECORD_BYTES;
  }
  return {
    valid: true,
    version,
    frameCount,
    truncated: availableRecords < declaredCount,
    landmarks,
  };
}

function scoreReferenceAgainstSample(sampleLandmarks, refBytes) {
  const ref = decodeFingerprint(refBytes);
  if (!ref.valid || ref.landmarks.length < MIN_SAMPLE_LANDMARKS) return null;

  // Índice invertido temporário da referência
  const refIndex = new Map();
  for (let i = 0; i < ref.landmarks.length; i += 1) {
    const { hash, t } = ref.landmarks[i];
    let list = refIndex.get(hash);
    if (!list) {
      list = [];
      refIndex.set(hash, list);
    }
    if (list.length < MAX_OCCURRENCES_PER_HASH) {
      list.push(t);
    }
  }

  // Histograma de deslocamento (delta = tRef - tSample) em bins de 2 quadros (~46 ms)
  const binVotes = new Map(); // bin -> Set<sampleIdx>
  const binDeltaSum = new Map(); // bin -> { sum, count }

  for (let idx = 0; idx < sampleLandmarks.length; idx += 1) {
    const { hash, t: tSample } = sampleLandmarks[idx];
    const refTimes = refIndex.get(hash);
    if (!refTimes) continue;
    for (let r = 0; r < refTimes.length; r += 1) {
      const delta = refTimes[r] - tSample;
      const bin = Math.floor(delta / 2);
      let votes = binVotes.get(bin);
      if (!votes) {
        votes = new Set();
        binVotes.set(bin, votes);
      }
      if (!votes.has(idx)) {
        votes.add(idx);
        const acc = binDeltaSum.get(bin);
        if (acc) {
          acc.sum += delta;
          acc.count += 1;
        } else {
          binDeltaSum.set(bin, { sum: delta, count: 1 });
        }
      }
    }
  }

  if (binVotes.size === 0) return null;

  // Avalia janela deslizante de 2 bins adjacentes para absorver desalinhamento sub-quadro
  let bestBin = 0;
  let bestAligned = 0;
  const candidateScores = new Map();

  for (const bin of binVotes.keys()) {
    const curr = binVotes.get(bin);
    const next = binVotes.get(bin + 1);
    let combined;
    if (!next) {
      combined = curr.size;
    } else {
      const merged = new Set(curr);
      for (const idx of next) merged.add(idx);
      combined = merged.size;
    }
    candidateScores.set(bin, combined);
    if (combined > bestAligned) {
      bestAligned = combined;
      bestBin = bin;
    }
  }

  if (bestAligned < MIN_ALIGNED_HITS) return null;

  let secondInternal = 0;
  for (const [bin, count] of candidateScores.entries()) {
    if (Math.abs(bin - bestBin) > 3 && count > secondInternal) {
      secondInternal = count;
    }
  }

  const coverage = bestAligned / Math.max(1, sampleLandmarks.length);
  if (coverage < MIN_COVERAGE) return null;

  // Exige pico temporal nítido frente ao ruído de fundo interno (evita falsos positivos por colisões aleatórias)
  const peakRatio = secondInternal > 0 ? bestAligned / secondInternal : 4;
  if (peakRatio < 1.35 && coverage < 0.25) return null;

  const countFactor = Math.min(1, bestAligned / 32);
  const covFactor = Math.min(1, coverage / 0.35);
  const sharpFactor = Math.min(1, Math.max(0.5, (peakRatio - 1) / 1.5));
  const score = Math.min(100, Math.round(100 * (0.35 * countFactor + 0.50 * covFactor + 0.15 * sharpFactor)));

  if (score < MIN_RELIABLE_SCORE) return null;

  // Média ponderada do deslocamento real na janela vencedora
  const a0 = binDeltaSum.get(bestBin);
  const a1 = binDeltaSum.get(bestBin + 1);
  const totalSum = (a0?.sum || 0) + (a1?.sum || 0);
  const totalCount = (a0?.count || 0) + (a1?.count || 0);
  const meanDeltaFrames = totalCount > 0 ? totalSum / totalCount : bestBin * 2;
  const offsetMs = Math.max(0, Math.round(meanDeltaFrames * FRAME_DURATION_MS));

  return {
    offsetMs,
    score,
    aligned: bestAligned,
    coverage: Number(coverage.toFixed(3)),
  };
}

/**
 * Compara um trecho PCM (11025 Hz mono) contra um mapa { id -> Uint8Array } de impressões locais.
 * Devolve candidatos confiáveis ordenados e sinaliza abstenção quando houver ambiguidade.
 */
export function identifyAcousticSample(samplePcm, referencesInput) {
  const sampleBytes = fingerprintPcm(samplePcm);
  const sample = decodeFingerprint(sampleBytes);
  if (!sample.valid || sample.landmarks.length < MIN_SAMPLE_LANDMARKS) {
    return {
      status: 'insufficient_audio',
      abstained: true,
      best: null,
      candidates: [],
      message: 'Trecho muito curto ou silencioso para comparação acústica local.',
    };
  }

  const entries = referencesInput instanceof Map
    ? [...referencesInput.entries()]
    : Object.entries(referencesInput || {});

  if (!entries.length) {
    return {
      status: 'no_references',
      abstained: true,
      best: null,
      candidates: [],
      message: 'Escolha e indexe ao menos uma faixa local antes de comparar.',
    };
  }

  const candidates = [];
  for (const [id, refBytes] of entries) {
    const scored = scoreReferenceAgainstSample(sample.landmarks, refBytes);
    if (!scored) continue;
    candidates.push({ id, ...scored });
  }

  candidates.sort((a, b) => (
    b.score - a.score
    || b.aligned - a.aligned
    || String(a.id).localeCompare(String(b.id))
  ));

  if (!candidates.length) {
    return {
      status: 'no_match',
      abstained: false,
      best: null,
      candidates: [],
      message: 'Nenhuma correspondência confiável encontrada entre as faixas locais escolhidas.',
    };
  }

  if (candidates.length >= 2) {
    const first = candidates[0];
    const second = candidates[1];
    const scoreDiff = first.score - second.score;
    const hitRatio = second.aligned / Math.max(1, first.aligned);
    if (scoreDiff < AMBIGUITY_SCORE_MARGIN || hitRatio >= AMBIGUITY_HIT_RATIO) {
      return {
        status: 'ambiguous',
        abstained: true,
        best: null,
        candidates: candidates.slice(0, 5),
        message: 'Resultado ambíguo entre mais de uma faixa local escolhida. O Ouvira optou por não adivinhar; revise os candidatos abaixo.',
      };
    }
  }

  return {
    status: 'match',
    abstained: false,
    best: candidates[0],
    candidates: candidates.slice(0, 5),
    message: 'Correspondência local encontrada com confiança suficiente.',
  };
}

/**
 * Decodificador WAV PCM puro (8/16/24-bit inteiro ou 32-bit float) usado como fallback
 * quando Web Audio AudioContext não está disponível (ex.: testes Node).
 */
export function decodeWavBufferToMono11025(arrayBuffer, maxSeconds = REFERENCE_MAX_SECONDS) {
  const bytes = arrayBuffer instanceof Uint8Array
    ? arrayBuffer
    : new Uint8Array(arrayBuffer);
  if (bytes.byteLength < 44) {
    throw new Error('Arquivo de áudio WAV inválido ou incompleto.');
  }
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const tag = (offset) => String.fromCharCode(
    bytes[offset],
    bytes[offset + 1],
    bytes[offset + 2],
    bytes[offset + 3],
  );
  if (tag(0) !== 'RIFF' || tag(8) !== 'WAVE') {
    throw new Error('Formato WAV não reconhecido.');
  }

  let audioFormat = 0;
  let numChannels = 0;
  let sampleRate = 0;
  let bitsPerSample = 0;
  let dataOffset = -1;
  let dataSize = 0;

  let pos = 12;
  while (pos + 8 <= bytes.byteLength) {
    const chunkId = tag(pos);
    const chunkSize = view.getUint32(pos + 4, true);
    const chunkDataStart = pos + 8;
    if (chunkId === 'fmt ' && chunkSize >= 16 && chunkDataStart + 16 <= bytes.byteLength) {
      audioFormat = view.getUint16(chunkDataStart, true);
      numChannels = view.getUint16(chunkDataStart + 2, true);
      sampleRate = view.getUint32(chunkDataStart + 4, true);
      bitsPerSample = view.getUint16(chunkDataStart + 14, true);
    } else if (chunkId === 'data') {
      dataOffset = chunkDataStart;
      dataSize = Math.min(chunkSize, bytes.byteLength - chunkDataStart);
      break;
    }
    pos = chunkDataStart + chunkSize + (chunkSize & 1);
  }

  if ((audioFormat !== 1 && audioFormat !== 3) || numChannels < 1 || numChannels > 8 || sampleRate <= 0 || dataOffset < 0) {
    throw new Error('WAV não suportado para decodificação local.');
  }

  const bytesPerSample = bitsPerSample / 8;
  if (![1, 2, 3, 4].includes(bytesPerSample)) {
    throw new Error('Profundidade de bits WAV não suportada.');
  }
  const frameStride = numChannels * bytesPerSample;
  const totalFrames = Math.floor(dataSize / frameStride);
  const maxFrames = Math.min(totalFrames, Math.floor(sampleRate * maxSeconds));
  const channels = Array.from({ length: numChannels }, () => new Float32Array(maxFrames));

  for (let frame = 0; frame < maxFrames; frame += 1) {
    const frameBase = dataOffset + frame * frameStride;
    for (let ch = 0; ch < numChannels; ch += 1) {
      const p = frameBase + ch * bytesPerSample;
      let val = 0;
      if (audioFormat === 3 && bitsPerSample === 32) {
        val = view.getFloat32(p, true);
      } else if (bitsPerSample === 8) {
        val = (bytes[p] - 128) / 128;
      } else if (bitsPerSample === 16) {
        val = view.getInt16(p, true) / 32768;
      } else if (bitsPerSample === 24) {
        let s = bytes[p] | (bytes[p + 1] << 8) | (bytes[p + 2] << 16);
        if (s & 0x800000) s |= ~0xffffff;
        val = s / 8388608;
      } else if (bitsPerSample === 32) {
        val = view.getInt32(p, true) / 2147483648;
      }
      channels[ch][frame] = val;
    }
  }

  return resampleToMono11025(channels, sampleRate, maxSeconds);
}

/**
 * Codifica PCM mono Float32 em um ArrayBuffer WAV 16-bit (útil para testes sintéticos locais).
 */
export function encodeMonoWavBuffer(pcm, sampleRate = ACOUSTIC_SAMPLE_RATE) {
  const numSamples = pcm.length;
  const buffer = new ArrayBuffer(44 + numSamples * 2);
  const view = new DataView(buffer);
  const writeStr = (offset, str) => {
    for (let i = 0; i < str.length; i += 1) view.setUint8(offset + i, str.charCodeAt(i));
  };
  writeStr(0, 'RIFF');
  view.setUint32(4, 36 + numSamples * 2, true);
  writeStr(8, 'WAVE');
  writeStr(12, 'fmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  writeStr(36, 'data');
  view.setUint32(40, numSamples * 2, true);
  for (let i = 0; i < numSamples; i += 1) {
    const s = Math.max(-1, Math.min(1, Number(pcm[i]) || 0));
    view.setInt16(44 + i * 2, Math.round(s * 32767), true);
  }
  return buffer;
}

/**
 * Decodifica um File/Blob/ArrayBuffer de áudio local para PCM mono 11025 Hz via Web Audio API,
 * liberando imediatamente o AudioContext após a decodificação.
 */
export async function decodeLocalAudioToPcm11025(source, {
  maxSeconds = REFERENCE_MAX_SECONDS,
  AudioContextCtor = globalThis.AudioContext || globalThis.webkitAudioContext,
} = {}) {
  if (!source) {
    throw new Error('Nenhum arquivo local selecionado para decodificação.');
  }
  const arrayBuffer = source instanceof ArrayBuffer
    ? source.slice(0)
    : (ArrayBuffer.isView(source)
      ? source.buffer.slice(source.byteOffset, source.byteOffset + source.byteLength)
      : (typeof source.arrayBuffer === 'function' ? await source.arrayBuffer() : null));

  if (!arrayBuffer || arrayBuffer.byteLength === 0) {
    throw new Error('Arquivo de áudio vazio ou ilegível.');
  }

  if (typeof AudioContextCtor === 'function') {
    let ctx = null;
    try {
      ctx = new AudioContextCtor();
      const decoded = await ctx.decodeAudioData(arrayBuffer.slice(0));
      const chCount = Math.max(1, Number(decoded.numberOfChannels) || 1);
      const channels = [];
      for (let c = 0; c < chCount; c += 1) {
        channels.push(decoded.getChannelData(c));
      }
      return resampleToMono11025(channels, decoded.sampleRate || ACOUSTIC_SAMPLE_RATE, maxSeconds);
    } finally {
      if (ctx && typeof ctx.close === 'function') {
        await ctx.close().catch(() => {});
      }
    }
  }

  return decodeWavBufferToMono11025(arrayBuffer, maxSeconds);
}

export function formatMicrophoneErrorPt(error) {
  const name = error?.name || '';
  if (name === 'NotAllowedError' || name === 'PermissionDeniedError') {
    return 'Permissão de microfone recusada no navegador. Você ainda pode comparar um arquivo de trecho local.';
  }
  if (name === 'NotFoundError' || name === 'DevicesNotFoundError') {
    return 'Nenhum microfone foi encontrado neste aparelho.';
  }
  if (name === 'NotReadableError' || name === 'TrackStartError') {
    return 'O microfone está em uso por outro aplicativo ou indisponível no momento.';
  }
  if (name === 'SecurityError') {
    return 'O navegador exige contexto seguro (HTTPS ou localhost) para acessar o microfone.';
  }
  return error?.message || 'Não foi possível capturar áudio do microfone.';
}

/**
 * Controlador de captura curta do microfone via Web Audio (máx. 10 s), com
 * liberação garantida de MediaStreamTracks e AudioContext em qualquer saída/cancelamento.
 */
export class MicrophoneCaptureController {
  constructor({
    mediaDevices = globalThis.navigator?.mediaDevices,
    AudioContextCtor = globalThis.AudioContext || globalThis.webkitAudioContext,
    setTimeoutFn = globalThis.setTimeout,
    clearTimeoutFn = globalThis.clearTimeout,
    setIntervalFn = globalThis.setInterval,
    clearIntervalFn = globalThis.clearInterval,
  } = {}) {
    this._mediaDevices = mediaDevices;
    this._AudioContextCtor = AudioContextCtor;
    this._setTimeout = setTimeoutFn;
    this._clearTimeout = clearTimeoutFn;
    this._setInterval = setIntervalFn;
    this._clearInterval = clearIntervalFn;

    this._active = false;
    this._captureId = 0;
    this._stream = null;
    this._audioCtx = null;
    this._sourceNode = null;
    this._processorNode = null;
    this._gainNode = null;
    this._chunks = [];
    this._sampleRate = ACOUSTIC_SAMPLE_RATE;
    this._stopTimer = null;
    this._progressTimer = null;
    this._resolveActive = null;
  }

  get isSupported() {
    return Boolean(
      this._mediaDevices
      && typeof this._mediaDevices.getUserMedia === 'function'
      && typeof this._AudioContextCtor === 'function',
    );
  }

  get isCapturing() {
    return this._active;
  }

  _releaseMediaResources({ clearChunks = true } = {}) {
    if (this._stopTimer !== null) {
      this._clearTimeout(this._stopTimer);
      this._stopTimer = null;
    }
    if (this._progressTimer !== null) {
      this._clearInterval(this._progressTimer);
      this._progressTimer = null;
    }
    if (this._processorNode) {
      try {
        this._processorNode.onaudioprocess = null;
        this._processorNode.disconnect();
      } catch {
        // ignora erro ao desconectar
      }
      this._processorNode = null;
    }
    if (this._sourceNode) {
      try {
        this._sourceNode.disconnect();
      } catch {
        // ignora erro ao desconectar
      }
      this._sourceNode = null;
    }
    if (this._gainNode) {
      try {
        this._gainNode.disconnect();
      } catch {
        // ignora erro ao desconectar
      }
      this._gainNode = null;
    }
    if (this._stream) {
      try {
        for (const track of this._stream.getTracks()) {
          track.stop();
        }
      } catch {
        // ignora erro ao parar faixas
      }
      this._stream = null;
    }
    if (this._audioCtx) {
      const ctx = this._audioCtx;
      this._audioCtx = null;
      if (typeof ctx.close === 'function') {
        Promise.resolve(ctx.close()).catch(() => {});
      }
    }
    if (clearChunks) {
      this._chunks.length = 0;
    }
    this._active = false;
  }

  cancel(reason = 'Captura cancelada e microfone liberado.') {
    this._captureId += 1;
    const resolver = this._resolveActive;
    this._resolveActive = null;
    this._releaseMediaResources({ clearChunks: true });
    if (resolver) {
      resolver({ ok: false, cancelled: true, code: 'CANCELLED', message: reason, pcm: new Float32Array(0) });
    }
  }

  finishEarly() {
    if (!this._active || !this._resolveActive) return;
    const resolver = this._resolveActive;
    this._resolveActive = null;
    const pcm = this._collectAndClearPcm();
    this._releaseMediaResources({ clearChunks: true });
    resolver({ ok: true, cancelled: false, pcm });
  }

  _collectAndClearPcm() {
    const total = this._chunks.reduce((sum, ch) => sum + ch.length, 0);
    const merged = new Float32Array(total);
    let offset = 0;
    for (const chunk of this._chunks) {
      merged.set(chunk, offset);
      offset += chunk.length;
    }
    this._chunks.length = 0;
    return resampleToMono11025(merged, this._sampleRate, SAMPLE_MAX_SECONDS);
  }

  async capture({
    consentGranted = false,
    protectedProfile = false,
    maxSeconds = SAMPLE_MAX_SECONDS,
    onProgress = null,
  } = {}) {
    if (protectedProfile) {
      return {
        ok: false,
        code: 'PROTECTED_PROFILE',
        message: 'Perfis protegidos não podem usar reconhecimento acústico nem microfone.',
        pcm: new Float32Array(0),
      };
    }
    if (!consentGranted) {
      return {
        ok: false,
        code: 'CONSENT_REQUIRED',
        message: 'Autorize o reconhecimento local antes de iniciar o microfone.',
        pcm: new Float32Array(0),
      };
    }
    if (!this.isSupported) {
      return {
        ok: false,
        code: 'UNSUPPORTED',
        message: 'Microfone ou Web Audio API indisponível neste navegador. Use a comparação por arquivo local.',
        pcm: new Float32Array(0),
      };
    }

    if (this._active) {
      this.cancel('Captura anterior encerrada.');
    }

    const durationSec = Math.max(1, Math.min(SAMPLE_MAX_SECONDS, Math.round(Number(maxSeconds) || SAMPLE_MAX_SECONDS)));
    const myCaptureId = this._captureId + 1;
    this._captureId = myCaptureId;
    this._active = true;
    this._chunks = [];

    let stream;
    try {
      try {
        stream = await this._mediaDevices.getUserMedia({
          audio: {
            channelCount: 1,
            echoCancellation: false,
            noiseSuppression: false,
            autoGainControl: false,
          },
          video: false,
        });
      } catch (err) {
        if (err?.name === 'OverconstrainedError') {
          stream = await this._mediaDevices.getUserMedia({ audio: true, video: false });
        } else {
          throw err;
        }
      }
    } catch (error) {
      if (this._captureId === myCaptureId) {
        this._active = false;
      }
      return {
        ok: false,
        code: error?.name || 'MIC_ERROR',
        message: formatMicrophoneErrorPt(error),
        pcm: new Float32Array(0),
      };
    }

    // Guarda contra cancelamento/troca de perfil ocorrido enquanto o prompt de permissão estava aberto
    if (this._captureId !== myCaptureId) {
      try {
        for (const track of stream.getTracks()) track.stop();
      } catch {
        // ignora
      }
      return {
        ok: false,
        cancelled: true,
        code: 'CANCELLED',
        message: 'Captura cancelada antes de iniciar e microfone liberado.',
        pcm: new Float32Array(0),
      };
    }

    this._stream = stream;

    return new Promise((resolve) => {
      this._resolveActive = resolve;

      try {
        const ctx = new this._AudioContextCtor();
        this._audioCtx = ctx;
        this._sampleRate = Number(ctx.sampleRate) || ACOUSTIC_SAMPLE_RATE;
        const maxSourceSamples = Math.floor(this._sampleRate * durationSec);
        let collectedSamples = 0;

        const source = ctx.createMediaStreamSource(stream);
        const processor = ctx.createScriptProcessor(4096, 1, 1);
        const silentGain = ctx.createGain();
        silentGain.gain.value = 0;

        this._sourceNode = source;
        this._processorNode = processor;
        this._gainNode = silentGain;

        const startedAt = Date.now();
        onProgress?.({ elapsedSec: 0, maxSeconds: durationSec, fraction: 0 });

        const complete = () => {
          if (this._captureId !== myCaptureId || !this._resolveActive) return;
          const resolver = this._resolveActive;
          this._resolveActive = null;
          onProgress?.({ elapsedSec: durationSec, maxSeconds: durationSec, fraction: 1 });
          const pcm = this._collectAndClearPcm();
          this._releaseMediaResources({ clearChunks: true });
          resolver({ ok: true, cancelled: false, pcm });
        };

        processor.onaudioprocess = (event) => {
          if (this._captureId !== myCaptureId) return;
          const input = event?.inputBuffer?.getChannelData?.(0);
          if (!input || !input.length) return;
          const remaining = maxSourceSamples - collectedSamples;
          if (remaining <= 0) {
            complete();
            return;
          }
          const copyLen = Math.min(input.length, remaining);
          this._chunks.push(new Float32Array(input.subarray(0, copyLen)));
          collectedSamples += copyLen;
          if (collectedSamples >= maxSourceSamples) {
            complete();
          }
        };

        source.connect(processor);
        processor.connect(silentGain);
        silentGain.connect(ctx.destination);

        this._progressTimer = this._setInterval(() => {
          if (this._captureId !== myCaptureId) return;
          const elapsedSec = Math.min(durationSec, Math.floor((Date.now() - startedAt) / 1000));
          onProgress?.({ elapsedSec, maxSeconds: durationSec, fraction: elapsedSec / durationSec });
        }, 250);

        this._stopTimer = this._setTimeout(complete, durationSec * 1000 + 80);
      } catch (error) {
        this._resolveActive = null;
        this._releaseMediaResources({ clearChunks: true });
        resolve({
          ok: false,
          code: error?.name || 'WEB_AUDIO_ERROR',
          message: formatMicrophoneErrorPt(error),
          pcm: new Float32Array(0),
        });
      }
    });
  }
}

/**
 * Sessão de reconhecimento local estritamente isolada por escopo (visitante/conta/perfil),
 * mantida somente em memória RAM, com consentimento explícito e liberação garantida de microfone.
 */
export class AcousticRecognitionSession {
  constructor({
    initialSnapshot = null,
    scopeToken = null,
    micController = null,
    decodeAudio = decodeLocalAudioToPcm11025,
    onChange = null,
  } = {}) {
    this._mic = micController || new MicrophoneCaptureController();
    this._decodeAudio = decodeAudio;
    this._onChange = onChange;

    this._scope = resolveListeningScope(initialSnapshot);
    this._protected = isProtectedProfile(initialSnapshot);
    this._scopeToken = scopeToken || Object.freeze({ scopeId: this._scope.scopeId, protected: this._protected });
    this._opGen = 0;

    this._consentGranted = false;
    this._selectedIds = new Set();
    this._index = new Map(); // recordingId -> { fingerprint: Uint8Array, durationMs, indexedAt }
    this._busy = false;
    this._busyLabel = '';
    this._captureProgress = null; // { elapsedSec, maxSeconds, fraction }
    this._lastResult = null;
    this._lastError = '';
  }

  get scope() {
    return this._scope;
  }

  get scopeToken() {
    return this._scopeToken;
  }

  get isProtected() {
    return this._protected;
  }

  get consentGranted() {
    return this._consentGranted;
  }

  get isCapturing() {
    return this._mic.isCapturing;
  }

  get isMicSupported() {
    return this._mic.isSupported;
  }

  getSnapshot() {
    return {
      scope: { ...this._scope },
      protectedProfile: this._protected,
      consentGranted: this._consentGranted,
      selectedIds: [...this._selectedIds],
      indexedIds: [...this._index.keys()],
      indexedCount: this._index.size,
      busy: this._busy,
      busyLabel: this._busyLabel,
      capturing: this._mic.isCapturing,
      micSupported: this._mic.isSupported,
      captureProgress: this._captureProgress ? { ...this._captureProgress } : null,
      lastResult: this._lastResult ? { ...this._lastResult, candidates: [...(this._lastResult.candidates || [])] } : null,
      lastError: this._lastError,
    };
  }

  _emit() {
    this._onChange?.(this.getSnapshot());
  }

  /**
   * Atualiza o escopo ativo; em qualquer troca de conta, perfil ou proteção,
   * encerra o microfone imediatamente e limpa índice, seleção, consentimento e resultados.
   */
  setScope(syncSnapshot, nextToken = null) {
    const nextScope = resolveListeningScope(syncSnapshot);
    const nextProtected = isProtectedProfile(syncSnapshot);
    const changed = nextScope.scopeId !== this._scope.scopeId
      || nextProtected !== this._protected
      || (nextToken && nextToken !== this._scopeToken);

    if (!changed) return false;

    this._opGen += 1;
    this._mic.cancel('Microfone liberado após troca de perfil ou conta.');
    this._scope = nextScope;
    this._protected = nextProtected;
    this._scopeToken = nextToken || Object.freeze({ scopeId: nextScope.scopeId, protected: nextProtected });
    this._consentGranted = false;
    this._selectedIds.clear();
    this._index.clear();
    this._busy = false;
    this._busyLabel = '';
    this._captureProgress = null;
    this._lastResult = null;
    this._lastError = '';
    this._emit();
    return true;
  }

  setConsent(granted) {
    if (this._protected) {
      this._consentGranted = false;
      this._lastError = 'Perfis protegidos não podem ativar o reconhecimento local.';
      this._emit();
      return { ok: false, code: 'PROTECTED_PROFILE', message: this._lastError };
    }
    const next = Boolean(granted);
    if (!next) {
      this.clearAll({ revokeConsent: true, reason: 'Consentimento revogado; índice e microfone liberados.' });
      return { ok: true, consentGranted: false };
    }
    this._consentGranted = true;
    this._lastError = '';
    this._emit();
    return { ok: true, consentGranted: true };
  }

  setTrackSelected(recordingId, selected) {
    if (!recordingId) return;
    if (selected) {
      this._selectedIds.add(recordingId);
    } else {
      this._selectedIds.delete(recordingId);
      this._index.delete(recordingId);
    }
    this._emit();
  }

  setSelectedTracks(ids = []) {
    const next = new Set(ids.filter(Boolean));
    this._selectedIds = next;
    for (const id of [...this._index.keys()]) {
      if (!next.has(id)) this._index.delete(id);
    }
    this._emit();
  }

  pruneToAvailableIds(availableIds) {
    const allowed = new Set(availableIds || []);
    let changed = false;
    for (const id of [...this._selectedIds]) {
      if (!allowed.has(id)) {
        this._selectedIds.delete(id);
        changed = true;
      }
    }
    for (const id of [...this._index.keys()]) {
      if (!allowed.has(id)) {
        this._index.delete(id);
        changed = true;
      }
    }
    if (changed) this._emit();
  }

  stopCapture(reason = 'Microfone parado e liberado.') {
    if (this._mic.isCapturing) {
      this._mic.cancel(reason);
      this._busy = false;
      this._busyLabel = '';
      this._captureProgress = null;
      this._lastError = reason;
      this._emit();
    }
  }

  finishCaptureEarly() {
    if (this._mic.isCapturing) {
      this._mic.finishEarly();
    }
  }

  handlePageHidden() {
    if (this._mic.isCapturing) {
      this.stopCapture('Microfone liberado automaticamente ao ocultar a página.');
    }
  }

  clearAll({ revokeConsent = false, reason = '' } = {}) {
    this._opGen += 1;
    this._mic.cancel(reason || 'Índice e captura limpos.');
    this._index.clear();
    this._selectedIds.clear();
    this._lastResult = null;
    this._busy = false;
    this._busyLabel = '';
    this._captureProgress = null;
    if (revokeConsent) {
      this._consentGranted = false;
    }
    this._lastError = reason || '';
    this._emit();
  }

  dispose() {
    this.clearAll({ revokeConsent: false, reason: '' });
  }

  _guardReady({ requireIndex = false } = {}) {
    if (this._protected) {
      return { ok: false, code: 'PROTECTED_PROFILE', message: 'Perfis protegidos não podem usar reconhecimento acústico.' };
    }
    if (!this._consentGranted) {
      return { ok: false, code: 'CONSENT_REQUIRED', message: 'Confirme o consentimento explícito para processar áudio localmente.' };
    }
    if (requireIndex && this._index.size === 0) {
      return { ok: false, code: 'NO_REFERENCES', message: 'Escolha e indexe ao menos uma faixa local antes de comparar.' };
    }
    return { ok: true };
  }

  /**
   * Gera impressões compactas em memória exclusivamente para as faixas locais escolhidas
   * e autorizadas no escopo ativo. O PCM decodificado é descartado imediatamente após gerar a impressão.
   */
  async indexSelectedTracks(authorizedTracks = [], { getAudioBlob = null, decodeOpts = {} } = {}) {
    const check = this._guardReady({ requireIndex: false });
    if (!check.ok) {
      this._lastError = check.message;
      this._emit();
      return check;
    }

    const chosen = authorizedTracks.filter((t) => t && this._selectedIds.has(t.recordingId));
    if (!chosen.length) {
      const msg = 'Selecione ao menos uma faixa local autorizada para indexar.';
      this._lastError = msg;
      this._emit();
      return { ok: false, code: 'NO_SELECTION', message: msg };
    }

    const myGen = this._opGen + 1;
    this._opGen = myGen;
    const myToken = this._scopeToken;
    this._busy = true;
    this._busyLabel = `Indexando ${chosen.length} faixa(s) localmente…`;
    this._lastError = '';
    this._emit();

    const nextIndex = new Map();
    const skipped = [];

    try {
      for (let i = 0; i < chosen.length; i += 1) {
        if (this._opGen !== myGen || this._scopeToken !== myToken) {
          return { ok: false, code: 'SCOPE_CHANGED', message: 'Indexação descartada porque o perfil ou estado mudou.' };
        }
        const track = chosen[i];
        this._busyLabel = `Indexando faixa ${i + 1} de ${chosen.length}…`;
        this._emit();

        let source = track.file || null;
        if (!source && typeof getAudioBlob === 'function') {
          source = await getAudioBlob(track);
        }
        if (this._opGen !== myGen || this._scopeToken !== myToken) {
          return { ok: false, code: 'SCOPE_CHANGED', message: 'Indexação descartada porque o perfil ou estado mudou.' };
        }
        if (!source) {
          skipped.push(track.recordingId);
          continue;
        }

        let pcm = null;
        try {
          pcm = await this._decodeAudio(source, { ...decodeOpts, maxSeconds: REFERENCE_MAX_SECONDS });
          if (this._opGen !== myGen || this._scopeToken !== myToken) {
            pcm = null;
            return { ok: false, code: 'SCOPE_CHANGED', message: 'Indexação descartada porque o perfil ou estado mudou.' };
          }
          const fp = fingerprintPcm(pcm);
          pcm = null; // Descarta PCM imediatamente — nunca guarda PCM
          if (fp.byteLength > 0) {
            nextIndex.set(track.recordingId, {
              fingerprint: fp,
              durationMs: track.durationMs || 0,
              indexedAt: Date.now(),
            });
          } else {
            skipped.push(track.recordingId);
          }
        } catch {
          pcm = null;
          skipped.push(track.recordingId);
        }
      }

      if (this._opGen !== myGen || this._scopeToken !== myToken) {
        return { ok: false, code: 'SCOPE_CHANGED', message: 'Indexação descartada porque o perfil ou estado mudou.' };
      }

      this._index = nextIndex;
      this._lastResult = null;
      if (nextIndex.size === 0) {
        this._lastError = 'Nenhuma faixa escolhida pôde ser indexada (verifique se o áudio não está silencioso).';
      }
      return {
        ok: nextIndex.size > 0,
        indexedCount: nextIndex.size,
        skippedIds: skipped,
        message: nextIndex.size > 0
          ? `${nextIndex.size} faixa(s) indexada(s) em memória neste escopo.`
          : this._lastError,
      };
    } finally {
      if (this._opGen === myGen && this._scopeToken === myToken) {
        this._busy = false;
        this._busyLabel = '';
        this._emit();
      }
    }
  }

  _comparePcmInternal(pcm, sourceKind) {
    const refs = new Map();
    for (const [id, entry] of this._index.entries()) {
      refs.set(id, entry.fingerprint);
    }
    const result = identifyAcousticSample(pcm, refs);
    this._lastResult = {
      ...result,
      sourceKind,
      comparedCount: refs.size,
      comparedAt: Date.now(),
    };
    this._lastError = '';
    return this._lastResult;
  }

  /**
   * Compara um trecho PCM já decodificado em memória contra o índice local do escopo ativo.
   */
  comparePcm(samplePcm, { sourceKind = 'pcm' } = {}) {
    const check = this._guardReady({ requireIndex: true });
    if (!check.ok) {
      this._lastError = check.message;
      this._emit();
      return { ok: false, ...check };
    }
    const result = this._comparePcmInternal(samplePcm, sourceKind);
    this._emit();
    return { ok: true, result };
  }

  /**
   * Decodifica um arquivo de trecho escolhido explicitamente pelo usuário (até 10 s)
   * e compara localmente contra as faixas indexadas.
   */
  async compareAudioFile(file, { decodeOpts = {} } = {}) {
    const check = this._guardReady({ requireIndex: true });
    if (!check.ok) {
      this._lastError = check.message;
      this._emit();
      return check;
    }
    if (!file) {
      const msg = 'Escolha um arquivo de áudio local para comparar.';
      this._lastError = msg;
      this._emit();
      return { ok: false, code: 'NO_FILE', message: msg };
    }

    const myGen = this._opGen + 1;
    this._opGen = myGen;
    const myToken = this._scopeToken;
    this._busy = true;
    this._busyLabel = 'Decodificando e comparando trecho local…';
    this._lastError = '';
    this._emit();

    let pcm = null;
    try {
      pcm = await this._decodeAudio(file, { ...decodeOpts, maxSeconds: SAMPLE_MAX_SECONDS });
      if (this._opGen !== myGen || this._scopeToken !== myToken) {
        pcm = null;
        return { ok: false, code: 'SCOPE_CHANGED', message: 'Comparação descartada após mudança de perfil.' };
      }
      const result = this._comparePcmInternal(pcm, 'file');
      pcm = null;
      return { ok: true, result };
    } catch (error) {
      pcm = null;
      if (this._opGen === myGen && this._scopeToken === myToken) {
        this._lastError = error?.message || 'Não foi possível decodificar o arquivo de trecho escolhido.';
      }
      return { ok: false, code: 'DECODE_ERROR', message: this._lastError };
    } finally {
      if (this._opGen === myGen && this._scopeToken === myToken) {
        this._busy = false;
        this._busyLabel = '';
        this._emit();
      }
    }
  }

  /**
   * Inicia captura consciente do microfone (até 10 s) via Web Audio e compara localmente.
   */
  async captureAndCompareMicrophone({ maxSeconds = SAMPLE_MAX_SECONDS } = {}) {
    const check = this._guardReady({ requireIndex: true });
    if (!check.ok) {
      this._lastError = check.message;
      this._emit();
      return check;
    }

    const myGen = this._opGen + 1;
    this._opGen = myGen;
    const myToken = this._scopeToken;
    this._busy = true;
    this._busyLabel = 'Escutando trecho curto pelo microfone (somente local)…';
    this._captureProgress = { elapsedSec: 0, maxSeconds: Math.min(SAMPLE_MAX_SECONDS, maxSeconds), fraction: 0 };
    this._lastError = '';
    this._emit();

    try {
      const cap = await this._mic.capture({
        consentGranted: this._consentGranted,
        protectedProfile: this._protected,
        maxSeconds,
        onProgress: (progress) => {
          if (this._opGen !== myGen || this._scopeToken !== myToken) return;
          this._captureProgress = progress;
          this._emit();
        },
      });

      if (this._opGen !== myGen || this._scopeToken !== myToken) {
        return { ok: false, cancelled: true, code: 'SCOPE_CHANGED', message: 'Captura descartada após mudança de perfil.' };
      }

      if (!cap.ok) {
        this._lastError = cap.message || 'Captura interrompida.';
        return { ok: false, cancelled: Boolean(cap.cancelled), code: cap.code, message: this._lastError };
      }

      const result = this._comparePcmInternal(cap.pcm, 'microphone');
      return { ok: true, result };
    } finally {
      if (this._opGen === myGen && this._scopeToken === myToken) {
        this._busy = false;
        this._busyLabel = '';
        this._captureProgress = null;
        this._emit();
      }
    }
  }
}
