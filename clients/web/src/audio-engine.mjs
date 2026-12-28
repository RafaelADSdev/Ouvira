/**
 * Motor de áudio do Ouvira Web:
 * - Reprodução real de arquivos locais via HTMLAudioElement + Object URLs gerenciados.
 * - Equalizador real de 5 bandas via Web Audio API (8 estilos + Padrão + Personalizado, espelhando o Android).
 * - Detecção explícita de bloqueio de autoplay em comandos remotos (`awaiting_interaction`).
 * - Gerador local de WAV PCM sintetizado (zero áudio de terceiros) para validação imediata sem MP3 externos.
 */

import { TrackLeveler } from './track-level.mjs';

export const EQ_BANDS = [60, 230, 910, 3600, 14000];

export const EQ_PRESETS = Object.freeze({
  'Padrão': [0, 0, 0, 0, 0],
  'Pop': [-1, 2, 4, 2, -1],
  'Rock': [4, 2, -1, 3, 4],
  'Clássica': [3, 1, -1, 2, 3],
  'Jazz': [2, 1, 2, 1, 3],
  'Acústica': [2, 3, 1, 2, 1],
  'Grave reforçado': [6, 4, 0, 0, -1],
  'Voz': [-2, 1, 4, 3, 0],
  'Eletrônica': [5, 2, 0, 3, 5],
  'Personalizado': [0, 0, 0, 0, 0],
});

/**
 * Gera um Blob WAV PCM 16-bit mono em memória com progressão harmônica suave (100% original/matemático).
 */
export function synthesizeDemoWavBlob({ frequencies = [261.63, 329.63, 392.0, 523.25], durationSec = 14, sampleRate = 22050 } = {}) {
  const numSamples = Math.floor(durationSec * sampleRate);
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

  const stepSec = durationSec / frequencies.length;
  for (let i = 0; i < numSamples; i += 1) {
    const t = i / sampleRate;
    const idx = Math.min(frequencies.length - 1, Math.floor(t / stepSec));
    const localT = t - idx * stepSec;
    const f = frequencies[idx];
    const fadeIn = Math.min(1, localT / 0.08);
    const fadeOut = Math.min(1, Math.max(0, (stepSec - localT) / 0.14));
    const env = fadeIn * fadeOut * 0.28;
    const wave =
      Math.sin(2 * Math.PI * f * t) * 0.62 +
      Math.sin(2 * Math.PI * f * 1.5 * t) * 0.24 +
      Math.sin(2 * Math.PI * f * 2.0 * t) * 0.14;
    const sample = Math.max(-1, Math.min(1, wave * env));
    view.setInt16(44 + i * 2, Math.round(sample * 32767), true);
  }

  return new Blob([buffer], { type: 'audio/wav' });
}

export class AudioEngine {
  constructor({ onTimeUpdate, onEnded, onPlayState, onMetadata, onError, onSeeking, onSeeked, onBuffering, onLevel } = {}) {
    this.audio = new Audio();
    this.audio.preload = 'metadata';
    this.audio.crossOrigin = 'anonymous';
    this.currentUrl = null;
    this.audioCtx = null;
    this.filters = [];
    this.eqGains = [0, 0, 0, 0, 0];
    this.awaitingInteraction = false;
    this._clearing = false;
    this.leveler = new TrackLeveler(onLevel);
    this.outputId = '';

    this.callbacks = { onTimeUpdate, onEnded, onPlayState, onMetadata, onError, onSeeking, onSeeked, onBuffering };

    const isActiveSource = () => !this._clearing && Boolean(this.currentUrl);

    this.audio.addEventListener('timeupdate', () => {
      if (!isActiveSource()) return;
      this.callbacks.onTimeUpdate?.(this.positionMs, this.durationMs);
    });
    this.audio.addEventListener('loadedmetadata', () => {
      if (!isActiveSource()) return;
      this.callbacks.onMetadata?.(this.durationMs);
    });
    this.audio.addEventListener('ended', () => {
      if (!isActiveSource()) return;
      this.callbacks.onEnded?.();
    });
    this.audio.addEventListener('play', () => {
      if (!isActiveSource()) return;
      this.awaitingInteraction = false;
      this.callbacks.onPlayState?.('playing');
    });
    this.audio.addEventListener('playing', () => {
      if (!isActiveSource()) return;
      this.callbacks.onBuffering?.(false, this.positionMs);
    });
    this.audio.addEventListener('waiting', () => {
      if (!isActiveSource()) return;
      this.callbacks.onBuffering?.(true, this.positionMs);
    });
    this.audio.addEventListener('stalled', () => {
      if (!isActiveSource()) return;
      this.callbacks.onBuffering?.(true, this.positionMs);
    });
    this.audio.addEventListener('seeking', () => {
      if (!isActiveSource()) return;
      this.callbacks.onSeeking?.(this.positionMs);
    });
    this.audio.addEventListener('seeked', () => {
      if (!isActiveSource()) return;
      this.callbacks.onSeeked?.(this.positionMs);
    });
    this.audio.addEventListener('pause', () => {
      if (!isActiveSource()) return;
      if (!this.awaitingInteraction) {
        this.callbacks.onPlayState?.('paused');
      }
    });
    this.audio.addEventListener('error', () => {
      if (!isActiveSource()) return;
      this.callbacks.onError?.('Não foi possível decodificar este arquivo de áudio no navegador.');
    });
  }

  get positionMs() {
    return Math.max(0, Math.round((this.audio.currentTime || 0) * 1000));
  }

  get durationMs() {
    return Number.isFinite(this.audio.duration) ? Math.max(0, Math.round(this.audio.duration * 1000)) : 0;
  }

  get paused() {
    return this.audio.paused;
  }

  get volume() {
    return this.audio.volume;
  }

  setVolume(v) {
    this.audio.volume = Math.max(0, Math.min(1, Number(v) || 0));
  }

  _ensureEqGraph() {
    if (this.audioCtx || typeof window === 'undefined') return;
    const Ctx = window.AudioContext || window.webkitAudioContext;
    if (!Ctx) return;
    let context;
    try {
      context = new Ctx();
      const level = context.createGain();
      const filters = EQ_BANDS.map((freq, idx) => {
        const biquad = context.createBiquadFilter();
        biquad.type = idx === 0 ? 'lowshelf' : (idx === EQ_BANDS.length - 1 ? 'highshelf' : 'peaking');
        biquad.frequency.value = freq;
        biquad.Q.value = 1.1;
        biquad.gain.value = this.eqGains[idx] || 0;
        return biquad;
      });
      let node = level;
      for (const filter of filters) {
        node.connect(filter);
        node = filter;
      }
      node.connect(context.destination);
      context.createMediaElementSource(this.audio).connect(level);
      this.audioCtx = context;
      this.filters = filters;
      this.leveler.connect(context, level);
    } catch {
      if (!this.audioCtx) context?.close().catch(() => {});
    }
  }

  get supportsWebAudio() {
    return Boolean(globalThis.window?.AudioContext || globalThis.window?.webkitAudioContext);
  }

  get supportsOutputSelection() {
    const Ctx = globalThis.window?.AudioContext || globalThis.window?.webkitAudioContext;
    return typeof (this.audioCtx ?? Ctx?.prototype)?.setSinkId === 'function';
  }

  async setOutput(id) {
    if (id === this.outputId) return;
    this._ensureEqGraph();
    if (!this.supportsOutputSelection || !this.audioCtx) throw new Error('O navegador não permite escolher a saída de áudio.');
    await this.audioCtx.setSinkId(id);
    this.outputId = id;
  }

  setEqGains(gains) {
    this.eqGains = EQ_BANDS.map((_, i) => Math.max(-12, Math.min(12, Number(gains?.[i]) || 0)));
    for (let i = 0; i < this.filters.length; i += 1) {
      this.filters[i].gain.value = this.eqGains[i];
    }
  }

  setVolumeUniform(enabled) {
    this.leveler.setEnabled(enabled);
  }

  async loadBlobOrFile(blobOrFile, startPositionMs = 0) {
    this.cancelPendingSeek?.();
    this.leveler.setSource(blobOrFile);
    if (this.currentUrl) {
      URL.revokeObjectURL(this.currentUrl);
      this.currentUrl = null;
    }
    this.currentUrl = URL.createObjectURL(blobOrFile);
    this.audio.src = this.currentUrl;
    this.audio.load();
    if (startPositionMs > 0) {
      await new Promise((resolve) => {
        const finish = () => {
          this.audio.removeEventListener('loadedmetadata', apply);
          this.audio.removeEventListener('error', finish);
          this.cancelPendingSeek = null;
          resolve();
        };
        const apply = () => {
          try {
            this.audio.currentTime = startPositionMs / 1000;
          } catch {
            // Ignora se ainda não seekable
          }
          finish();
        };
        this.cancelPendingSeek = finish;
        this.audio.addEventListener('error', finish, { once: true });
        if (this.audio.readyState >= 1) apply();
        else this.audio.addEventListener('loadedmetadata', apply, { once: true });
      });
    }
  }

  async play(canPlay = () => true) {
    const urlAtStart = this.currentUrl;
    if (!canPlay()) return { ok: false, status: 'aborted' };
    this._ensureEqGraph();
    if (!this.audioCtx && this.leveler?.enabled) this.leveler.apply('unsupported', 1);
    if (this.audioCtx && this.audioCtx.state === 'suspended') {
      try {
        await this.audioCtx.resume();
      } catch {
        // Segue tentando reproduzir
      }
    }
    if (!canPlay() || this.currentUrl !== urlAtStart) return { ok: false, status: 'aborted' };
    try {
      await this.audio.play();
      if (!canPlay() || this.currentUrl !== urlAtStart) {
        if (this.currentUrl === urlAtStart) {
          this._clearing = true;
          try {
            this.audio.pause?.();
          } catch {
            // Ignora erro ao pausar reprodução abortada
          } finally {
            this._clearing = false;
          }
        }
        return { ok: false, status: 'aborted' };
      }
      this.awaitingInteraction = false;
      return { ok: true, status: 'playing' };
    } catch (err) {
      if (!canPlay() || this.currentUrl !== urlAtStart) return { ok: false, status: 'aborted' };
      if (err?.name === 'NotAllowedError') {
        this.awaitingInteraction = true;
        this.callbacks.onPlayState?.('awaiting_interaction');
        return {
          ok: false,
          status: 'awaiting_interaction',
          message: 'O navegador bloqueou a reprodução automática. Toque em "Liberar áudio nesta aba".',
        };
      }
      return {
        ok: false,
        status: 'error',
        message: err?.message || 'Erro ao iniciar a reprodução.',
      };
    }
  }

  pause() {
    this.awaitingInteraction = false;
    this.audio.pause();
  }

  /**
   * Interrompe a reprodução atual, limpa o elemento de áudio e revoga a Object URL ativa.
   * Essencial ao trocar de escopo (visitante/conta/perfil) ou remover a cópia offline em reprodução.
   */
  clear() {
    this._clearing = true;
    try {
      this.cancelPendingSeek?.();
      this.leveler.setSource(null);
      this.awaitingInteraction = false;
      try {
        this.audio.pause();
      } catch {
        // Ignora erro em ambiente sem reprodução ativa
      }
      if (this.currentUrl) {
        try {
          URL.revokeObjectURL(this.currentUrl);
        } catch {
          // Ignora revogação redundante
        }
        this.currentUrl = null;
      }
      try {
        this.audio.removeAttribute('src');
        this.audio.load();
      } catch {
        this.audio.src = '';
      }
    } finally {
      this._clearing = false;
    }
    this.callbacks.onPlayState?.('idle');
  }

  seek(positionMs) {
    this.callbacks.onSeeking?.(this.positionMs);
    const sec = Math.max(0, (Number(positionMs) || 0) / 1000);
    if (Number.isFinite(this.audio.duration) && this.audio.duration > 0) {
      this.audio.currentTime = Math.min(sec, this.audio.duration);
    } else {
      this.audio.currentTime = sec;
    }
  }
}
