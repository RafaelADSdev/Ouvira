/**
 * Otimizações puras para bibliotecas e filas grandes no Ouvira Web 0.9.0:
 * - Paginação/janelamento determinístico de listas e grades (evita milhares de nós DOM por render).
 * - Índice de busca sem acentos com cache por assinatura (evita normalizar NFD a cada tecla).
 * - Fila de leitura de duração com concorrência limitada, cancelamento por escopo e lotes coalescidos
 *   (corrige o gargalo O(N²) de criar N elementos Audio e N re-renders simultâneos ao importar pastas grandes).
 *
 * Zero rede e zero persistência direta; compatível com Browser ESM e Node tests.
 */

import { folded } from './logic.mjs';

export const DEFAULT_TRACK_PAGE_SIZE = 100;
export const DEFAULT_GROUP_PAGE_SIZE = 60;
export const DEFAULT_QUEUE_PAGE_SIZE = 100;

export function clampPage(page, totalItems, pageSize = DEFAULT_TRACK_PAGE_SIZE) {
  const size = Math.max(1, Math.floor(Number(pageSize) || DEFAULT_TRACK_PAGE_SIZE));
  const total = Math.max(0, Math.floor(Number(totalItems) || 0));
  const pageCount = Math.max(1, Math.ceil(total / size));
  const numeric = Math.floor(Number(page) || 0);
  return Math.max(0, Math.min(numeric, pageCount - 1));
}

export function slicePage(items, page = 0, pageSize = DEFAULT_TRACK_PAGE_SIZE) {
  const list = Array.isArray(items) ? items : [];
  const size = Math.max(1, Math.floor(Number(pageSize) || DEFAULT_TRACK_PAGE_SIZE));
  const total = list.length;
  const pageCount = Math.max(1, Math.ceil(total / size));
  const safePage = clampPage(page, total, size);
  const startIndex = safePage * size;
  const endIndex = Math.min(total, startIndex + size);
  return {
    page: safePage,
    pageSize: size,
    pageCount,
    total,
    startIndex,
    endIndex,
    items: list.slice(startIndex, endIndex),
    hasPrev: safePage > 0,
    hasNext: safePage + 1 < pageCount,
  };
}

export function pageForItemIndex(index, totalItems, pageSize = DEFAULT_TRACK_PAGE_SIZE) {
  const size = Math.max(1, Math.floor(Number(pageSize) || DEFAULT_TRACK_PAGE_SIZE));
  const total = Math.max(0, Math.floor(Number(totalItems) || 0));
  if (total === 0 || !Number.isInteger(index) || index < 0) return 0;
  const boundedIndex = Math.min(index, total - 1);
  return clampPage(Math.floor(boundedIndex / size), total, size);
}

/**
 * Índice de busca sem acentos com cache fraco por faixa + assinatura de metadados exibidos.
 * Quando um metadado editado muda, a assinatura muda automaticamente sem deixar resultados obsoletos.
 */
export class TrackSearchIndex {
  constructor() {
    this._cache = new WeakMap();
    this.foldComputeCount = 0;
  }

  _haystack(track, display) {
    const title = display?.title ?? '';
    const artist = display?.artist ?? '';
    const album = display?.album ?? '';
    const folder = display?.folder ?? track?.folder ?? '';
    const sig = `${title}\u0000${artist}\u0000${album}\u0000${folder}`;

    if (track && typeof track === 'object') {
      const cached = this._cache.get(track);
      if (cached && cached.sig === sig) {
        return cached.hay;
      }
      const hay = folded(`${title} ${artist} ${album} ${folder}`);
      this.foldComputeCount += 1;
      this._cache.set(track, { sig, hay });
      return hay;
    }

    this.foldComputeCount += 1;
    return folded(`${title} ${artist} ${album} ${folder}`);
  }

  filter(tracks, query, {
    favoritesOnly = false,
    favoriteIds = null,
    displayFn = (t) => t,
  } = {}) {
    const list = Array.isArray(tracks) ? tracks : [];
    const needle = folded(query);
    const out = [];

    for (let i = 0; i < list.length; i += 1) {
      const raw = list[i];
      if (!raw) continue;
      if (favoritesOnly && !(favoriteIds && favoriteIds.has(raw.recordingId))) continue;
      const shown = displayFn(raw);
      if (!needle) {
        out.push(shown);
        continue;
      }
      const hay = this._haystack(raw, shown);
      if (hay.includes(needle)) {
        out.push(shown);
      }
    }
    return out;
  }
}

/**
 * Fila com concorrência limitada para leitura de metadados de duração de arquivos locais.
 * Evita criar centenas/milhares de elementos Audio e Object URLs simultâneos, revoga recursos
 * ao cancelar e agrupa notificações de conclusão em lotes para impedir re-renders O(N²).
 */
export class DurationProbeQueue {
  constructor({
    probeFn,
    onDuration = null,
    onBatchFlush = null,
    concurrency = 4,
    batchSize = 8,
    batchDelayMs = 120,
  } = {}) {
    if (typeof probeFn !== 'function') {
      throw new TypeError('DurationProbeQueue exige probeFn.');
    }
    this.probeFn = probeFn;
    this.onDuration = onDuration;
    this.onBatchFlush = onBatchFlush;
    this.concurrency = Math.max(1, Math.floor(Number(concurrency) || 4));
    this.batchSize = Math.max(1, Math.floor(Number(batchSize) || 8));
    this.batchDelayMs = Math.max(0, Math.floor(Number(batchDelayMs) || 0));

    this._generation = 0;
    this._pending = [];
    this._queuedIds = new Set();
    this._activeControllers = new Set();
    this._dirtyCount = 0;
    this._flushTimer = null;
    this._idleResolvers = [];

    this.stats = {
      enqueued: 0,
      completed: 0,
      failed: 0,
      cancelled: 0,
      maxActiveObserved: 0,
      flushes: 0,
    };
  }

  get pendingCount() {
    return this._pending.length;
  }

  get activeCount() {
    return this._activeControllers.size;
  }

  enqueue(track) {
    if (!track || !track.recordingId) return false;
    if (this._queuedIds.has(track.recordingId)) return false;
    this._queuedIds.add(track.recordingId);
    this._pending.push(track);
    this.stats.enqueued += 1;
    this._pump();
    return true;
  }

  enqueueMany(tracks) {
    if (!Array.isArray(tracks)) return 0;
    let added = 0;
    for (const track of tracks) {
      if (!track || !track.recordingId) continue;
      if (this._queuedIds.has(track.recordingId)) continue;
      this._queuedIds.add(track.recordingId);
      this._pending.push(track);
      this.stats.enqueued += 1;
      added += 1;
    }
    this._pump();
    return added;
  }

  cancelAll() {
    this._generation += 1;
    this.stats.cancelled += this._pending.length + this._activeControllers.size;
    this._pending.length = 0;
    this._queuedIds.clear();
    if (this._flushTimer !== null) {
      clearTimeout(this._flushTimer);
      this._flushTimer = null;
    }
    this._dirtyCount = 0;
    const controllers = [...this._activeControllers];
    this._activeControllers.clear();
    for (const ctrl of controllers) {
      ctrl.aborted = true;
      try {
        ctrl.abort?.();
      } catch {
        // Ignora erro de limpeza de probe cancelado
      }
    }
    this._resolveIdleIfDone();
  }

  whenIdle() {
    if (this._pending.length === 0 && this._activeControllers.size === 0 && this._flushTimer === null) {
      return Promise.resolve();
    }
    return new Promise((resolve) => {
      this._idleResolvers.push(resolve);
    });
  }

  _pump() {
    while (this._activeControllers.size < this.concurrency && this._pending.length > 0) {
      const track = this._pending.shift();
      this._startProbe(track);
    }
  }

  _startProbe(track) {
    const gen = this._generation;
    const ctrl = { aborted: false, abort: null };
    this._activeControllers.add(ctrl);
    if (this._activeControllers.size > this.stats.maxActiveObserved) {
      this.stats.maxActiveObserved = this._activeControllers.size;
    }

    let promise;
    try {
      promise = Promise.resolve(this.probeFn(track, ctrl));
    } catch (err) {
      promise = Promise.reject(err);
    }

    promise
      .then((durationMs) => {
        if (gen !== this._generation || ctrl.aborted) return;
        const ms = Number(durationMs);
        if (Number.isFinite(ms) && ms > 0) {
          this.stats.completed += 1;
          this.onDuration?.(track, Math.round(ms));
          this._dirtyCount += 1;
        }
      })
      .catch(() => {
        if (gen !== this._generation || ctrl.aborted) return;
        this.stats.failed += 1;
      })
      .finally(() => {
        this._activeControllers.delete(ctrl);
        if (gen === this._generation) {
          this._queuedIds.delete(track.recordingId);
          this._pump();
          this._scheduleFlush();
        }
        this._resolveIdleIfDone();
      });
  }

  _scheduleFlush() {
    const drained = this._pending.length === 0 && this._activeControllers.size === 0;
    if (this._dirtyCount <= 0) {
      if (drained) this._resolveIdleIfDone();
      return;
    }
    if (drained || this._dirtyCount >= this.batchSize || this.batchDelayMs === 0) {
      this._flushNow();
      return;
    }
    if (this._flushTimer === null) {
      this._flushTimer = setTimeout(() => {
        this._flushTimer = null;
        this._flushNow();
        this._resolveIdleIfDone();
      }, this.batchDelayMs);
    }
  }

  _flushNow() {
    if (this._flushTimer !== null) {
      clearTimeout(this._flushTimer);
      this._flushTimer = null;
    }
    const count = this._dirtyCount;
    if (count <= 0) return;
    this._dirtyCount = 0;
    this.stats.flushes += 1;
    this.onBatchFlush?.(count);
  }

  _resolveIdleIfDone() {
    if (this._pending.length === 0 && this._activeControllers.size === 0 && this._flushTimer === null) {
      const resolvers = this._idleResolvers.splice(0);
      for (const resolve of resolvers) resolve();
    }
  }
}
