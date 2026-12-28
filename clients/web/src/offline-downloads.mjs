/**
 * Downloads gerenciados e Modo Viagem 2.0 do Ouvira Web (0.3.0).
 *
 * Garantias de segurança, privacidade e operação offline:
 * - 100% local neste navegador: zero chamadas de rede, zero serviços externos, zero fetch de áudio da internet.
 * - Opera exclusivamente sobre arquivos locais já escolhidos pelo usuário (Blob/File autorizados em sessão).
 * - Cópias gerenciadas gravadas no IndexedDB somente após consentimento explícito por escopo.
 * - Verifica cota e espaço disponível (StorageManager / estimador) antes e durante lotes.
 * - Controle completo em lote: progresso, pausar, continuar, cancelar e repetir falhas.
 * - Regras persistentes de listas importadas "Sempre offline" por escopo, sob confirmação explícita,
 *   com reavaliação anti-loop após carregar novas músicas.
 * - Relatório de disponibilidade preservando repetições (A, B, A) e pendências das playlists.
 * - Reprodução de cópias offline após reiniciar sem reabrir arquivos originais.
 * - Remoção restrita a cópias gerenciadas pelo Ouvira no escopo ativo, sempre após confirmação explícita.
 * - Isolamento estrito entre Visitante, Conta e Perfis, cancelando lotes em voo e revogando
 *   reprodução offline e URLs de objeto ao trocar de escopo.
 * - Nunca persiste tokens, e-mails, URLs ou caminhos de disco no IndexedDB ou localStorage.
 */

import { folded } from './logic.mjs';
import { redactSecrets } from './sync-contract.mjs';
import {
  containsSensitiveListeningData,
  resolveListeningScope,
  sanitizeListeningLabel,
  sanitizeTrackKey,
} from './listening-insights.mjs';
import {
  ImportMatchKind,
  ImportMatcher,
  sanitizeImportFileName,
} from './playlist-integrations.mjs';

export const OFFLINE_DB_NAME = 'ouvira-web-offline-v1';
export const OFFLINE_DB_VERSION = 1;
export const OFFLINE_STORE_COPIES = 'managed_copies';
export const OFFLINE_STORAGE_PREFIX = 'ouvira.web.offline.v1.';
export const OFFLINE_SCHEMA_VERSION = 1;
export const OFFLINE_MAX_SINGLE_BYTES = 250 * 1024 * 1024; // 250 MiB por faixa
export const OFFLINE_DEFAULT_RESERVE_BYTES = 20 * 1024 * 1024; // 20 MiB de reserva de segurança
export const OFFLINE_MAX_LYRIC_LINES = 2000;

export const DownloadItemStatus = Object.freeze({
  QUEUED: 'queued',
  COPYING: 'copying',
  PAUSED: 'paused',
  DONE: 'done',
  FAILED: 'failed',
  CANCELED: 'canceled',
  SKIPPED: 'skipped',
});

export const BatchStatus = Object.freeze({
  IDLE: 'idle',
  RUNNING: 'running',
  PAUSED: 'paused',
  COMPLETED: 'completed',
  COMPLETED_WITH_ERRORS: 'completed_with_errors',
  CANCELED: 'canceled',
});

export const AvailabilityStatus = Object.freeze({
  OFFLINE_READY: 'offline_ready',
  SESSION_ONLY: 'session_only',
  UNAVAILABLE: 'unavailable',
});

const REMOTE_SCHEME_RE = /^(?:https?|ftp|ftps|rtsp|rtmp|mms|ws|wss|smb|sftp):\/\//i;
const SAFE_AUDIO_MIME_TYPES = new Set([
  'audio/mpeg',
  'audio/mp3',
  'audio/wav',
  'audio/x-wav',
  'audio/wave',
  'audio/ogg',
  'audio/flac',
  'audio/x-flac',
  'audio/mp4',
  'audio/m4a',
  'audio/x-m4a',
  'audio/aac',
  'audio/opus',
  'audio/webm',
]);
const EXT_TO_MIME = Object.freeze({
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.ogg': 'audio/ogg',
  '.flac': 'audio/flac',
  '.m4a': 'audio/mp4',
  '.mp4': 'audio/mp4',
  '.aac': 'audio/aac',
  '.opus': 'audio/opus',
  '.webm': 'audio/webm',
});
const SAFE_PLAYLIST_ID_RE = /^(?:[0-9a-f]{64}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|[a-z0-9_-]{4,64})$/i;

export class OfflineDownloadError extends Error {
  constructor(message, code = 'OFFLINE_ERROR') {
    super(String(message || 'Erro nos Downloads offline.'));
    this.name = 'OfflineDownloadError';
    this.code = code;
  }
}

export function formatBytesPt(bytes) {
  const n = Math.max(0, Number(bytes) || 0);
  if (n < 1024) return `${Math.round(n)} B`;
  const kb = n / 1024;
  if (kb < 1024) return `${kb.toFixed(kb >= 100 ? 0 : 1).replace('.', ',')} KB`;
  const mb = kb / 1024;
  if (mb < 1024) return `${mb.toFixed(mb >= 100 ? 0 : 1).replace('.', ',')} MB`;
  const gb = mb / 1024;
  return `${gb.toFixed(2).replace('.', ',')} GB`;
}

export function sanitizeAudioMimeType(rawMime, fileName = '') {
  const cleaned = String(rawMime ?? '').split(';')[0].trim().toLowerCase();
  if (SAFE_AUDIO_MIME_TYPES.has(cleaned)) {
    return cleaned;
  }
  const cleanName = sanitizeImportFileName(fileName);
  const dotIdx = cleanName.lastIndexOf('.');
  if (dotIdx >= 0) {
    const ext = cleanName.slice(dotIdx).toLowerCase();
    if (EXT_TO_MIME[ext]) return EXT_TO_MIME[ext];
  }
  return 'audio/mpeg';
}

export function sanitizeOfflineLyrics(lyrics) {
  if (!Array.isArray(lyrics) || lyrics.length === 0) return [];
  const out = [];
  for (const item of lyrics.slice(0, OFFLINE_MAX_LYRIC_LINES)) {
    if (!item || typeof item !== 'object') continue;
    const time = Math.max(0, Math.min(86_400_000, Math.round(Number(item.time) || 0)));
    const rawLine = String(item.line ?? '').trim();
    if (!rawLine || containsSensitiveListeningData(rawLine)) continue;
    const line = sanitizeListeningLabel(rawLine, '', 240);
    if (line) out.push({ time, line });
  }
  return out;
}

export function sanitizeOfflineMeta(track) {
  if (!track || typeof track !== 'object') {
    throw new OfflineDownloadError('Faixa inválida para cópia offline.', 'INVALID_TRACK');
  }
  const title = sanitizeListeningLabel(track.title, 'Faixa local', 120);
  const artist = sanitizeListeningLabel(track.artist, 'Artista desconhecido', 120);
  const album = sanitizeListeningLabel(track.album, 'Downloads offline', 120);
  const recordingId = sanitizeTrackKey(track.recordingId || track.key, title, artist);
  const fileName = sanitizeImportFileName(track.fileName || track.file?.name || `${title}.audio`) || 'faixa-local.audio';
  const durationMs = Math.max(0, Math.min(86_400_000, Math.round(Number(track.durationMs) || 0)));
  const lyrics = sanitizeOfflineLyrics(track.lyrics);
  return {
    recordingId,
    title,
    artist,
    album,
    fileName,
    durationMs,
    lyrics,
  };
}

function sanitizePlaylistId(raw) {
  const id = String(raw ?? '').trim();
  if (!id || !SAFE_PLAYLIST_ID_RE.test(id) || containsSensitiveListeningData(id)) {
    return '';
  }
  return id;
}

function isBlobLike(value) {
  if (!value || typeof value !== 'object') return false;
  if (typeof Blob !== 'undefined' && value instanceof Blob) return true;
  return typeof value.size === 'number' && typeof value.arrayBuffer === 'function';
}

/**
 * Garante que a fonte de áudio é exclusivamente um arquivo/Blob local já escolhido pelo usuário.
 * Bloqueia qualquer URL remota, esquema de rede ou fonte não autorizada.
 */
export function isLocalAuthorizedAudioSource(track) {
  if (!track || typeof track !== 'object') return false;
  if (track.available === false || track.localAuthorized === false) return false;
  if (typeof track.remoteUrl === 'string' && track.remoteUrl.trim().length > 0) return false;
  if (typeof track.url === 'string' && REMOTE_SCHEME_RE.test(track.url.trim())) return false;
  if (typeof track.sourceUrl === 'string' && track.sourceUrl.trim().length > 0) return false;
  if (typeof track.sourceRefId === 'string' && REMOTE_SCHEME_RE.test(track.sourceRefId.trim())) return false;
  const blob = track.file || track.blob || null;
  if (!isBlobLike(blob)) return false;
  if (!Number.isFinite(blob.size) || blob.size <= 0) return false;
  return true;
}

function makeVaultKey(scopeId, recordingId) {
  return `${scopeId}::${recordingId}`;
}

async function detachCleanBlob(sourceBlob, mimeType) {
  // Cria um novo Blob desacoplado do objeto File do SO (zero caminho/handle retido).
  const ab = await sourceBlob.arrayBuffer();
  const bytes = new Uint8Array(ab);
  if (bytes.byteLength <= 0) {
    throw new OfflineDownloadError('O arquivo local selecionado está vazio.', 'EMPTY_SOURCE');
  }
  if (typeof Blob !== 'undefined') {
    return {
      blob: new Blob([bytes], { type: mimeType }),
      sizeBytes: bytes.byteLength,
    };
  }
  return {
    blob: {
      size: bytes.byteLength,
      type: mimeType,
      async arrayBuffer() {
        return bytes.slice().buffer;
      },
    },
    sizeBytes: bytes.byteLength,
  };
}

function isQuotaError(err) {
  if (!err) return false;
  if (err.code === 'QUOTA_EXCEEDED') return true;
  if (err.name === 'QuotaExceededError' || err.name === 'NS_ERROR_DOM_QUOTA_REACHED') return true;
  return /quota|espaço insuficiente|storage full/i.test(String(err.message || ''));
}

// ===== Armazenamento de preferências / consentimento / listas Sempre offline por escopo =====

export function createMemoryOfflineStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem(key) {
      return map.has(key) ? map.get(key) : null;
    },
    setItem(key, value) {
      map.set(String(key), String(value));
    },
    removeItem(key) {
      map.delete(String(key));
    },
    keys() {
      return [...map.keys()];
    },
    dump() {
      return Object.fromEntries(map.entries());
    },
  };
}

function getDefaultStorage() {
  try {
    if (typeof localStorage !== 'undefined' && localStorage) {
      localStorage.getItem('__ouvira_probe__');
      return {
        getItem: (k) => localStorage.getItem(k),
        setItem: (k, v) => localStorage.setItem(k, v),
        removeItem: (k) => localStorage.removeItem(k),
      };
    }
  } catch {
    // Fallback em memória se localStorage estiver bloqueado pelo navegador
  }
  return createMemoryOfflineStorage();
}

function defaultScopeConfig() {
  return {
    version: OFFLINE_SCHEMA_VERSION,
    consentGranted: false,
    consentGrantedAt: null,
    alwaysOfflinePlaylists: {},
  };
}

function sanitizeScopeConfig(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return defaultScopeConfig();
  }
  const consentGranted = raw.consentGranted === true;
  const consentGrantedAt = consentGranted && Number.isFinite(Number(raw.consentGrantedAt))
    ? Math.max(0, Math.trunc(Number(raw.consentGrantedAt)))
    : null;
  const alwaysOfflinePlaylists = {};
  if (raw.alwaysOfflinePlaylists && typeof raw.alwaysOfflinePlaylists === 'object' && !Array.isArray(raw.alwaysOfflinePlaylists)) {
    for (const [rawId, entry] of Object.entries(raw.alwaysOfflinePlaylists)) {
      const id = sanitizePlaylistId(rawId);
      if (!id || !entry || entry.enabled !== true) continue;
      alwaysOfflinePlaylists[id] = {
        enabled: true,
        confirmedAt: Number.isFinite(Number(entry.confirmedAt)) ? Math.max(0, Math.trunc(Number(entry.confirmedAt))) : 0,
        label: sanitizeListeningLabel(entry.label, 'Playlist importada', 120),
      };
    }
  }
  return {
    version: OFFLINE_SCHEMA_VERSION,
    consentGranted,
    consentGrantedAt,
    alwaysOfflinePlaylists,
  };
}

// ===== Cofre IndexedDB (Browser) e Cofre em Memória (Node / Testes) =====

export class IndexedDbOfflineVault {
  constructor({ dbName = OFFLINE_DB_NAME, dbVersion = OFFLINE_DB_VERSION, storeName = OFFLINE_STORE_COPIES } = {}) {
    this.dbName = dbName;
    this.dbVersion = dbVersion;
    this.storeName = storeName;
    this._dbPromise = null;
  }

  isSupported() {
    try {
      return typeof indexedDB !== 'undefined' && indexedDB !== null && typeof indexedDB.open === 'function';
    } catch {
      return false;
    }
  }

  async _open() {
    if (!this.isSupported()) {
      throw new OfflineDownloadError('IndexedDB indisponível neste navegador.', 'STORAGE_UNAVAILABLE');
    }
    if (this._dbPromise) return this._dbPromise;
    this._dbPromise = new Promise((resolve, reject) => {
      let req;
      try {
        req = indexedDB.open(this.dbName, this.dbVersion);
      } catch (err) {
        this._dbPromise = null;
        reject(err || new OfflineDownloadError('Não foi possível abrir o IndexedDB.', 'STORAGE_UNAVAILABLE'));
        return;
      }
      req.onupgradeneeded = () => {
        const db = req.result;
        if (!db.objectStoreNames.contains(this.storeName)) {
          const store = db.createObjectStore(this.storeName, { keyPath: 'key' });
          store.createIndex('by_scope', 'scopeId', { unique: false });
        }
      };
      req.onsuccess = () => {
        const db = req.result;
        db.onversionchange = () => {
          db.close();
          this._dbPromise = null;
        };
        resolve(db);
      };
      req.onerror = () => {
        this._dbPromise = null;
        reject(req.error || new OfflineDownloadError('Não foi possível abrir o IndexedDB.', 'STORAGE_UNAVAILABLE'));
      };
    });
    return this._dbPromise;
  }

  async putCopy(record) {
    const db = await this._open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(this.storeName, 'readwrite');
      tx.objectStore(this.storeName).put(record);
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(tx.error || new OfflineDownloadError('Gravação cancelada no IndexedDB.', 'WRITE_ABORTED'));
      tx.onerror = () => reject(tx.error || new OfflineDownloadError('Falha ao gravar cópia no IndexedDB.', 'WRITE_FAILED'));
    });
  }

  async getCopy(scopeId, recordingId) {
    const db = await this._open();
    const key = makeVaultKey(scopeId, recordingId);
    return new Promise((resolve, reject) => {
      const tx = db.transaction(this.storeName, 'readonly');
      const req = tx.objectStore(this.storeName).get(key);
      req.onsuccess = () => {
        const rec = req.result || null;
        if (!rec || rec.scopeId !== scopeId || rec.managed !== true) {
          resolve(null);
          return;
        }
        resolve(rec);
      };
      req.onerror = () => reject(req.error);
    });
  }

  async listScopeMeta(scopeId) {
    const db = await this._open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(this.storeName, 'readonly');
      const store = tx.objectStore(this.storeName);
      const index = store.index('by_scope');
      const req = index.getAll(scopeId);
      req.onsuccess = () => {
        const rows = Array.isArray(req.result) ? req.result : [];
        resolve(
          rows
            .filter((r) => r && r.scopeId === scopeId && r.managed === true)
            .map((r) => stripBlobFromRecord(r)),
        );
      };
      req.onerror = () => reject(req.error);
    });
  }

  async deleteManagedCopy(scopeId, recordingId) {
    const db = await this._open();
    const key = makeVaultKey(scopeId, recordingId);
    return new Promise((resolve, reject) => {
      const tx = db.transaction(this.storeName, 'readwrite');
      const store = tx.objectStore(this.storeName);
      const getReq = store.get(key);
      let deleted = false;
      getReq.onsuccess = () => {
        const rec = getReq.result;
        if (rec && rec.scopeId === scopeId && rec.managed === true) {
          store.delete(key);
          deleted = true;
        }
      };
      tx.oncomplete = () => resolve(deleted);
      tx.onerror = () => reject(tx.error);
    });
  }

  async deleteAllManagedInScope(scopeId) {
    const db = await this._open();
    return new Promise((resolve, reject) => {
      const tx = db.transaction(this.storeName, 'readwrite');
      const store = tx.objectStore(this.storeName);
      const index = store.index('by_scope');
      const req = index.getAll(scopeId);
      let removedCount = 0;
      req.onsuccess = () => {
        const rows = Array.isArray(req.result) ? req.result : [];
        for (const rec of rows) {
          if (rec && rec.scopeId === scopeId && rec.managed === true) {
            store.delete(rec.key);
            removedCount += 1;
          }
        }
      };
      tx.oncomplete = () => resolve(removedCount);
      tx.onerror = () => reject(tx.error);
    });
  }
}

function stripBlobFromRecord(rec) {
  return {
    key: rec.key,
    scopeId: rec.scopeId,
    recordingId: rec.recordingId,
    managed: rec.managed === true,
    title: rec.title,
    artist: rec.artist,
    album: rec.album,
    fileName: rec.fileName,
    durationMs: rec.durationMs || 0,
    sizeBytes: rec.sizeBytes || 0,
    mimeType: rec.mimeType || 'audio/mpeg',
    lyrics: Array.isArray(rec.lyrics) ? rec.lyrics : [],
    savedAt: rec.savedAt || 0,
  };
}

/**
 * Cofre em memória compatível com a interface do IndexedDbOfflineVault para testes Node
 * (permite simular reinício, cota excedida, falhas transitórias e registros não gerenciados).
 */
export function createMemoryOfflineVault({
  quotaBytes = 200 * 1024 * 1024,
  baseUsageBytes = 0,
  failRecordingIds = [],
  onBeforePut = null,
} = {}) {
  const records = new Map();
  const failSet = new Set(failRecordingIds);
  let dynamicQuotaBytes = quotaBytes;
  let dynamicBaseUsage = baseUsageBytes;

  const totalStoredBytes = () => {
    let sum = 0;
    for (const rec of records.values()) {
      sum += Number(rec.sizeBytes) || 0;
    }
    return sum;
  };

  return {
    isSupported() {
      return true;
    },
    setQuotaBytes(n) {
      dynamicQuotaBytes = n;
    },
    setBaseUsageBytes(n) {
      dynamicBaseUsage = n;
    },
    setFailRecording(recordingId, shouldFail) {
      if (shouldFail) failSet.add(recordingId);
      else failSet.delete(recordingId);
    },
    injectUnmanagedRecord(key, rawRecord) {
      records.set(key, { ...rawRecord, key });
    },
    getRawRecords() {
      return [...records.values()];
    },
    estimateStorage() {
      return Promise.resolve({
        usage: dynamicBaseUsage + totalStoredBytes(),
        quota: dynamicQuotaBytes,
      });
    },
    async putCopy(record) {
      if (typeof onBeforePut === 'function') {
        await onBeforePut(record);
      }
      if (failSet.has(record.recordingId)) {
        const err = new Error('Falha simulada ao gravar cópia no IndexedDB.');
        err.code = 'SIMULATED_WRITE_ERROR';
        throw err;
      }
      const existing = records.get(record.key);
      const delta = (Number(record.sizeBytes) || 0) - (existing ? Number(existing.sizeBytes) || 0 : 0);
      const projected = dynamicBaseUsage + totalStoredBytes() + Math.max(0, delta);
      if (Number.isFinite(dynamicQuotaBytes) && dynamicQuotaBytes >= 0 && projected > dynamicQuotaBytes) {
        const err = new Error('Cota de armazenamento excedida.');
        err.name = 'QuotaExceededError';
        throw err;
      }
      records.set(record.key, { ...record });
    },
    async getCopy(scopeId, recordingId) {
      const rec = records.get(makeVaultKey(scopeId, recordingId));
      if (!rec || rec.scopeId !== scopeId || rec.managed !== true) return null;
      return { ...rec };
    },
    async listScopeMeta(scopeId) {
      const out = [];
      for (const rec of records.values()) {
        if (rec && rec.scopeId === scopeId && rec.managed === true) {
          out.push(stripBlobFromRecord(rec));
        }
      }
      return out.sort((a, b) => (b.savedAt || 0) - (a.savedAt || 0));
    },
    async deleteManagedCopy(scopeId, recordingId) {
      const key = makeVaultKey(scopeId, recordingId);
      const rec = records.get(key);
      if (!rec || rec.scopeId !== scopeId || rec.managed !== true) {
        return false;
      }
      records.delete(key);
      return true;
    },
    async deleteAllManagedInScope(scopeId) {
      let removed = 0;
      for (const [key, rec] of [...records.entries()]) {
        if (rec && rec.scopeId === scopeId && rec.managed === true) {
          records.delete(key);
          removed += 1;
        }
      }
      return removed;
    },
  };
}

// ===== Gerenciador de Downloads & Modo Viagem 2.0 =====

export class OfflineDownloadsManager {
  constructor({
    vault = null,
    storage = null,
    estimateStorage = null,
    urlApi = null,
    initialScope = null,
    safetyReserveBytes = OFFLINE_DEFAULT_RESERVE_BYTES,
    maxSingleCopyBytes = OFFLINE_MAX_SINGLE_BYTES,
    nowFn = () => Date.now(),
    stepYield = () => Promise.resolve(),
    onChange = null,
  } = {}) {
    this.vault = vault || new IndexedDbOfflineVault();
    this.storage = storage || getDefaultStorage();
    let defaultEstimate = null;
    if (typeof this.vault.estimateStorage === 'function') {
      defaultEstimate = () => this.vault.estimateStorage();
    } else {
      try {
        if (typeof navigator !== 'undefined' && navigator.storage && typeof navigator.storage.estimate === 'function') {
          defaultEstimate = () => navigator.storage.estimate();
        }
      } catch {
        defaultEstimate = null;
      }
    }
    this.estimateStorage = estimateStorage || defaultEstimate;
    this.urlApi = urlApi || (typeof URL !== 'undefined' ? URL : null);
    this.safetyReserveBytes = Math.max(0, Number(safetyReserveBytes) || 0);
    this.maxSingleCopyBytes = Math.max(1024, Number(maxSingleCopyBytes) || OFFLINE_MAX_SINGLE_BYTES);
    this.nowFn = nowFn;
    this.stepYield = stepYield;
    this.onChange = typeof onChange === 'function' ? onChange : null;

    this._scope = resolveListeningScope(initialScope);
    this._scopeGeneration = 1;
    this._config = this._loadScopeConfig(this._scope.scopeId);
    this._copiesById = new Map(); // recordingId -> sanitized meta (active scope only)
    this._loadedScopeId = null;
    this._activeObjectUrls = new Map(); // url -> { recordingId, scopeId }

    // Lote atual
    this._batch = null;
    this._batchSources = new Map(); // jobId -> { track, sourceBlob }
    this._batchRunning = false;
    this._batchCounter = 0;
    this._runPromise = null;

    // Anti-loop para reavaliação de listas "Sempre offline"
    this._reevaluating = false;
    this._failedAlwaysOfflineSignatures = new Map(); // `${playlistId}::${recordingId}` -> fileSignature

    // Última verificação de cota
    this._lastQuota = null;
  }

  _storageKey(scopeId = this._scope.scopeId) {
    return `${OFFLINE_STORAGE_PREFIX}${scopeId}`;
  }

  _loadScopeConfig(scopeId) {
    try {
      const raw = this.storage.getItem(this._storageKey(scopeId));
      if (!raw) return defaultScopeConfig();
      const parsed = JSON.parse(raw);
      return sanitizeScopeConfig(parsed);
    } catch {
      return defaultScopeConfig();
    }
  }

  _saveScopeConfig() {
    const clean = sanitizeScopeConfig(this._config);
    const serialized = JSON.stringify(clean);
    if (containsSensitiveListeningData(serialized)) {
      throw new OfflineDownloadError('Configuração offline bloqueada por conter dados sensíveis.', 'PRIVACY_BLOCKED');
    }
    this._config = clean;
    this.storage.setItem(this._storageKey(this._scope.scopeId), serialized);
  }

  _emitChange() {
    if (this.onChange) {
      this.onChange(this.getSnapshot());
    }
  }

  _assertScope(expectedScopeId) {
    if (expectedScopeId && expectedScopeId !== this._scope.scopeId) {
      throw new OfflineDownloadError(
        'O escopo ativo mudou. Confirme novamente a ação no escopo atual.',
        'SCOPE_MISMATCH',
      );
    }
  }

  getScope() {
    return { ...this._scope };
  }

  isConsentGranted() {
    return this._config.consentGranted === true;
  }

  getManagedBytes() {
    let sum = 0;
    for (const meta of this._copiesById.values()) {
      sum += Number(meta.sizeBytes) || 0;
    }
    return sum;
  }

  listManagedCopies() {
    return [...this._copiesById.values()].map((m) => ({ ...m }));
  }

  hasCopy(recordingId) {
    return this._copiesById.has(String(recordingId || ''));
  }

  getCopyMeta(recordingId) {
    const meta = this._copiesById.get(String(recordingId || ''));
    return meta ? { ...meta } : null;
  }

  listAlwaysOfflinePlaylists() {
    return Object.entries(this._config.alwaysOfflinePlaylists || {}).map(([playlistId, entry]) => ({
      playlistId,
      enabled: entry.enabled === true,
      confirmedAt: entry.confirmedAt || 0,
      label: entry.label || 'Playlist importada',
    }));
  }

  isPlaylistAlwaysOffline(playlistId) {
    const id = sanitizePlaylistId(playlistId);
    if (!id) return false;
    return this._config.alwaysOfflinePlaylists?.[id]?.enabled === true;
  }

  getActiveObjectUrlCount() {
    return this._activeObjectUrls.size;
  }

  /**
   * Revoga todas as URLs de objeto gerenciadas por este módulo.
   */
  revokeAllObjectUrls() {
    let revoked = 0;
    for (const url of [...this._activeObjectUrls.keys()]) {
      if (this.urlApi && typeof this.urlApi.revokeObjectURL === 'function') {
        try {
          this.urlApi.revokeObjectURL(url);
        } catch {
          // Ignora falha de revogação já encerrada
        }
      }
      this._activeObjectUrls.delete(url);
      revoked += 1;
    }
    return revoked;
  }

  revokeObjectUrlsForRecording(recordingId) {
    let revoked = 0;
    for (const [url, meta] of [...this._activeObjectUrls.entries()]) {
      if (meta.recordingId === recordingId) {
        if (this.urlApi && typeof this.urlApi.revokeObjectURL === 'function') {
          try {
            this.urlApi.revokeObjectURL(url);
          } catch {
            // Ignora
          }
        }
        this._activeObjectUrls.delete(url);
        revoked += 1;
      }
    }
    return revoked;
  }

  /**
   * Carrega o cofre IndexedDB do escopo ativo (usado na inicialização / após reinício).
   */
  async loadScope(scopeSnapshot = null) {
    if (scopeSnapshot) {
      this._scope = resolveListeningScope(scopeSnapshot);
      this._config = this._loadScopeConfig(this._scope.scopeId);
    }
    const gen = this._scopeGeneration;
    const targetScopeId = this._scope.scopeId;
    let metas = [];
    if (this.vault.isSupported()) {
      try {
        metas = await this.vault.listScopeMeta(targetScopeId);
      } catch {
        metas = [];
      }
    }
    if (gen !== this._scopeGeneration || targetScopeId !== this._scope.scopeId) {
      return { stale: true, scope: this.getScope(), count: 0 };
    }
    this._copiesById.clear();
    for (const meta of metas) {
      if (meta && meta.scopeId === targetScopeId && meta.managed === true) {
        this._copiesById.set(meta.recordingId, meta);
      }
    }
    this._loadedScopeId = targetScopeId;
    await this.checkQuota();
    if (gen !== this._scopeGeneration) {
      return { stale: true, scope: this.getScope(), count: 0 };
    }
    this._emitChange();
    return {
      stale: false,
      scope: this.getScope(),
      count: this._copiesById.size,
      copies: this.listManagedCopies(),
    };
  }

  /**
   * Troca o escopo ativo (visitante / conta / perfil / logout):
   * - Cancela imediatamente qualquer lote em andamento ou pausado.
   * - Revoga todas as URLs de objeto offline do escopo anterior.
   * - Limpa cópias em memória e falhas de reavaliação do escopo anterior.
   * - Carrega configuração e cópias gerenciadas isoladas do novo escopo.
   */
  async setScope(syncSnapshot) {
    const nextScope = resolveListeningScope(syncSnapshot);
    const changed = nextScope.scopeId !== this._scope.scopeId || this._loadedScopeId !== nextScope.scopeId;
    if (!changed) {
      if (nextScope.label !== this._scope.label) {
        this._scope = nextScope;
        this._emitChange();
      }
      return { changed: false, revokedUrls: 0, canceledBatch: false, scope: this.getScope() };
    }

    const previousScopeId = this._scope.scopeId;
    this._scopeGeneration += 1;
    const canceledBatch = this._abortBatchForScopeChange();
    const revokedUrls = this.revokeAllObjectUrls();
    this._copiesById.clear();
    this._failedAlwaysOfflineSignatures.clear();
    this._reevaluating = false;

    this._scope = nextScope;
    this._config = this._loadScopeConfig(nextScope.scopeId);

    const loadRes = await this.loadScope();
    return {
      changed: true,
      previousScopeId,
      scope: this.getScope(),
      revokedUrls,
      canceledBatch,
      stale: loadRes.stale,
      count: loadRes.count,
    };
  }

  _abortBatchForScopeChange() {
    if (!this._batch) return false;
    const wasActive = this._batch.status === BatchStatus.RUNNING || this._batch.status === BatchStatus.PAUSED;
    for (const item of this._batch.items) {
      if (item.status === DownloadItemStatus.QUEUED || item.status === DownloadItemStatus.COPYING || item.status === DownloadItemStatus.PAUSED) {
        item.status = DownloadItemStatus.CANCELED;
        item.error = 'Lote encerrado pela troca de escopo.';
      }
    }
    this._batch.status = BatchStatus.CANCELED;
    this._batch.finishedAt = this.nowFn();
    this._batchSources.clear();
    this._batchRunning = false;
    this._batch = null;
    return wasActive;
  }

  // ===== Consentimento =====

  grantConsent({ confirmed = false, expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    if (confirmed !== true) {
      throw new OfflineDownloadError(
        'Confirme o consentimento para gravar cópias locais autorizadas no IndexedDB deste navegador.',
        'CONFIRMATION_REQUIRED',
      );
    }
    this._config.consentGranted = true;
    this._config.consentGrantedAt = this.nowFn();
    this._saveScopeConfig();
    this._emitChange();
    return { ok: true, scope: this.getScope(), consentGranted: true };
  }

  revokeConsent({ confirmed = false, expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    if (confirmed !== true) {
      throw new OfflineDownloadError('Confirme para revogar o consentimento de novos downloads offline.', 'CONFIRMATION_REQUIRED');
    }
    if (this._batch && (this._batch.status === BatchStatus.RUNNING || this._batch.status === BatchStatus.PAUSED)) {
      this.cancelBatch();
    }
    this._config.consentGranted = false;
    this._config.consentGrantedAt = null;
    this._saveScopeConfig();
    this._emitChange();
    return { ok: true, scope: this.getScope(), consentGranted: false };
  }

  // ===== Cota e espaço =====

  async checkQuota() {
    const managedBytes = this.getManagedBytes();
    let supported = false;
    let usageBytes = managedBytes;
    let quotaBytes = null;
    let persisted = null;

    if (typeof this.estimateStorage === 'function') {
      try {
        const est = await this.estimateStorage();
        if (est && typeof est === 'object') {
          supported = true;
          if (Number.isFinite(Number(est.usage)) && Number(est.usage) >= 0) {
            usageBytes = Math.max(managedBytes, Math.trunc(Number(est.usage)));
          }
          if (Number.isFinite(Number(est.quota)) && Number(est.quota) > 0) {
            quotaBytes = Math.trunc(Number(est.quota));
          }
        }
      } catch {
        supported = false;
      }
    }

    if (typeof navigator !== 'undefined' && navigator.storage && typeof navigator.storage.persisted === 'function') {
      try {
        persisted = Boolean(await navigator.storage.persisted());
      } catch {
        persisted = null;
      }
    }

    const effectiveReserve = quotaBytes !== null
      ? Math.min(this.safetyReserveBytes, Math.floor(quotaBytes * 0.1))
      : this.safetyReserveBytes;
    const availableBytes = quotaBytes !== null ? Math.max(0, quotaBytes - usageBytes) : null;
    const usableForDownloadsBytes = availableBytes !== null ? Math.max(0, availableBytes - effectiveReserve) : null;
    const percentUsed = quotaBytes !== null && quotaBytes > 0
      ? Math.min(100, Math.round((usageBytes / quotaBytes) * 100))
      : null;

    let status = 'unknown';
    if (quotaBytes !== null) {
      if (usableForDownloadsBytes === 0) status = 'full';
      else if (percentUsed >= 85 || usableForDownloadsBytes < 25 * 1024 * 1024) status = 'low';
      else status = 'ok';
    }

    this._lastQuota = {
      supported,
      usageBytes,
      quotaBytes,
      availableBytes,
      managedBytes,
      safetyReserveBytes: effectiveReserve,
      usableForDownloadsBytes,
      percentUsed,
      persisted,
      status,
      checkedAt: this.nowFn(),
    };
    return { ...this._lastQuota };
  }

  canFitBytes(requiredBytes, quota = this._lastQuota) {
    const need = Math.max(0, Number(requiredBytes) || 0);
    if (need <= 0) {
      return { ok: true, reason: '' };
    }
    if (need > this.maxSingleCopyBytes) {
      return {
        ok: false,
        code: 'FILE_TOO_LARGE',
        reason: `Arquivo de ${formatBytesPt(need)} excede o limite de ${formatBytesPt(this.maxSingleCopyBytes)} por cópia offline.`,
      };
    }
    if (quota && quota.quotaBytes !== null && quota.usableForDownloadsBytes !== null) {
      if (need > quota.usableForDownloadsBytes) {
        return {
          ok: false,
          code: 'QUOTA_EXCEEDED',
          reason: `Espaço insuficiente no navegador: precisa de ${formatBytesPt(need)}, mas há ${formatBytesPt(quota.usableForDownloadsBytes)} livres para downloads (com reserva de segurança de ${formatBytesPt(quota.safetyReserveBytes)}).`,
        };
      }
    }
    return { ok: true, reason: '' };
  }

  // ===== Regras "Sempre offline" para playlists importadas (0.2.6) =====

  setPlaylistAlwaysOffline(playlist, enabled, { confirmed = false, expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    const playlistId = sanitizePlaylistId(typeof playlist === 'string' ? playlist : playlist?.id);
    if (!playlistId) {
      throw new OfflineDownloadError('Playlist importada inválida.', 'INVALID_PLAYLIST');
    }

    if (enabled) {
      if (!this.isConsentGranted()) {
        throw new OfflineDownloadError(
          'Ative e confirme o consentimento de cópias no IndexedDB antes de marcar listas como Sempre offline.',
          'CONSENT_REQUIRED',
        );
      }
      if (confirmed !== true) {
        throw new OfflineDownloadError(
          'Confirme para manter esta playlist importada sempre offline neste escopo.',
          'CONFIRMATION_REQUIRED',
        );
      }
      const label = sanitizeListeningLabel(
        typeof playlist === 'object' ? playlist?.name : '',
        'Playlist importada',
        120,
      );
      this._config.alwaysOfflinePlaylists[playlistId] = {
        enabled: true,
        confirmedAt: this.nowFn(),
        label,
      };
    } else {
      delete this._config.alwaysOfflinePlaylists[playlistId];
      for (const key of [...this._failedAlwaysOfflineSignatures.keys()]) {
        if (key.startsWith(`${playlistId}::`)) {
          this._failedAlwaysOfflineSignatures.delete(key);
        }
      }
    }

    this._saveScopeConfig();
    this._emitChange();
    return {
      ok: true,
      playlistId,
      enabled: Boolean(enabled),
      scope: this.getScope(),
    };
  }

  pruneRemovedPlaylistRule(playlistId) {
    const id = sanitizePlaylistId(playlistId);
    if (!id || !this._config.alwaysOfflinePlaylists?.[id]) return false;
    delete this._config.alwaysOfflinePlaylists[id];
    for (const key of [...this._failedAlwaysOfflineSignatures.keys()]) {
      if (key.startsWith(`${id}::`)) {
        this._failedAlwaysOfflineSignatures.delete(key);
      }
    }
    this._saveScopeConfig();
    this._emitChange();
    return true;
  }

  // ===== Controle em lote: enfileirar, pausar, continuar, cancelar, repetir falhas =====

  async enqueueTracks(tracks, {
    label = 'Modo Viagem 2.0',
    expectedScopeId = null,
    sourceKind = 'manual',
    playlistId = null,
    autoRun = true,
  } = {}) {
    this._assertScope(expectedScopeId);
    if (!this.isConsentGranted()) {
      throw new OfflineDownloadError(
        'Consentimento obrigatório antes de gravar cópias locais no IndexedDB.',
        'CONSENT_REQUIRED',
      );
    }
    if (!this.vault.isSupported()) {
      throw new OfflineDownloadError('IndexedDB indisponível neste navegador.', 'STORAGE_UNAVAILABLE');
    }

    const inputList = Array.isArray(tracks) ? tracks : [];
    const scopeId = this._scope.scopeId;
    const batchLabel = sanitizeListeningLabel(label, 'Modo Viagem 2.0', 96);
    const safePlaylistId = playlistId ? sanitizePlaylistId(playlistId) : null;

    const quota = await this.checkQuota();
    if (this._scope.scopeId !== scopeId) {
      throw new OfflineDownloadError('O escopo ativo mudou durante a preparação do lote.', 'SCOPE_MISMATCH');
    }

    // Se já há lote ativo no mesmo escopo, anexa novos itens únicos; caso contrário inicia novo lote.
    const reuseActive = this._batch
      && this._batch.scopeId === scopeId
      && (this._batch.status === BatchStatus.RUNNING || this._batch.status === BatchStatus.PAUSED);

    if (!reuseActive) {
      this._batchCounter += 1;
      this._batchSources.clear();
      this._batch = {
        batchId: `batch_${this._batchCounter}_${this.nowFn().toString(36)}`,
        scopeId,
        label: batchLabel,
        status: BatchStatus.IDLE,
        items: [],
        startedAt: this.nowFn(),
        updatedAt: this.nowFn(),
        finishedAt: null,
      };
    }

    const existingIdsInBatch = new Set(
      this._batch.items
        .filter((it) => it.status === DownloadItemStatus.QUEUED || it.status === DownloadItemStatus.COPYING || it.status === DownloadItemStatus.PAUSED)
        .map((it) => it.recordingId),
    );
    const seenInputIds = new Set();

    let queuedCount = 0;
    let skippedCount = 0;
    let rejectedCount = 0;
    let projectedNewBytes = 0;

    for (const rawTrack of inputList) {
      if (!rawTrack || typeof rawTrack !== 'object') continue;
      let meta;
      try {
        meta = sanitizeOfflineMeta(rawTrack);
      } catch {
        rejectedCount += 1;
        continue;
      }

      // Deduplicação física no cofre (preservando A, B, A na fila/playlist!)
      if (seenInputIds.has(meta.recordingId) || existingIdsInBatch.has(meta.recordingId)) {
        continue;
      }
      seenInputIds.add(meta.recordingId);

      // Já possui cópia gerenciada offline neste escopo -> pula sem loop
      if (this._copiesById.has(meta.recordingId)) {
        skippedCount += 1;
        if (!reuseActive) {
          this._batch.items.push({
            jobId: `job_${this._batch.items.length + 1}_${meta.recordingId}`,
            recordingId: meta.recordingId,
            title: meta.title,
            artist: meta.artist,
            album: meta.album,
            sizeBytes: this._copiesById.get(meta.recordingId).sizeBytes || 0,
            copiedBytes: this._copiesById.get(meta.recordingId).sizeBytes || 0,
            status: DownloadItemStatus.SKIPPED,
            error: '',
            attempts: 0,
            sourceKind,
            playlistId: safePlaylistId,
            fileSignature: '',
          });
        }
        continue;
      }

      if (!isLocalAuthorizedAudioSource(rawTrack)) {
        rejectedCount += 1;
        this._batch.items.push({
          jobId: `job_${this._batch.items.length + 1}_${meta.recordingId}`,
          recordingId: meta.recordingId,
          title: meta.title,
          artist: meta.artist,
          album: meta.album,
          sizeBytes: 0,
          copiedBytes: 0,
          status: DownloadItemStatus.FAILED,
          error: 'Somente arquivos locais já escolhidos pelo usuário podem ser copiados (sem áudio remoto).',
          attempts: 1,
          sourceKind,
          playlistId: safePlaylistId,
          fileSignature: '',
        });
        continue;
      }

      const sourceBlob = rawTrack.file || rawTrack.blob;
      const sizeBytes = Math.max(0, Math.trunc(Number(sourceBlob.size) || 0));
      const fileSignature = `${sizeBytes}:${Number(sourceBlob.lastModified) || 0}`;
      const fitCheck = this.canFitBytes(projectedNewBytes + sizeBytes, quota);

      const jobId = `job_${this._batch.items.length + 1}_${meta.recordingId}`;
      if (!fitCheck.ok) {
        rejectedCount += 1;
        this._batch.items.push({
          jobId,
          recordingId: meta.recordingId,
          title: meta.title,
          artist: meta.artist,
          album: meta.album,
          sizeBytes,
          copiedBytes: 0,
          status: DownloadItemStatus.FAILED,
          error: fitCheck.reason,
          attempts: 1,
          sourceKind,
          playlistId: safePlaylistId,
          fileSignature,
        });
        this._batchSources.set(jobId, { track: rawTrack, sourceBlob, meta });
        if (safePlaylistId) {
          this._failedAlwaysOfflineSignatures.set(`${safePlaylistId}::${meta.recordingId}`, fileSignature);
        }
        continue;
      }

      projectedNewBytes += sizeBytes;
      queuedCount += 1;
      existingIdsInBatch.add(meta.recordingId);
      this._batch.items.push({
        jobId,
        recordingId: meta.recordingId,
        title: meta.title,
        artist: meta.artist,
        album: meta.album,
        sizeBytes,
        copiedBytes: 0,
        status: reuseActive && this._batch.status === BatchStatus.PAUSED
          ? DownloadItemStatus.PAUSED
          : DownloadItemStatus.QUEUED,
        error: '',
        attempts: 0,
        sourceKind,
        playlistId: safePlaylistId,
        fileSignature,
      });
      this._batchSources.set(jobId, { track: rawTrack, sourceBlob, meta });
    }

    this._batch.updatedAt = this.nowFn();
    if (queuedCount === 0 && !reuseActive) {
      const hasFailed = this._batch.items.some((it) => it.status === DownloadItemStatus.FAILED);
      this._batch.status = hasFailed ? BatchStatus.COMPLETED_WITH_ERRORS : BatchStatus.COMPLETED;
      this._batch.finishedAt = this.nowFn();
      this._emitChange();
      return {
        ok: !hasFailed,
        queuedCount: 0,
        skippedCount,
        rejectedCount,
        batch: this.getBatchSnapshot(),
      };
    }

    if (!reuseActive) {
      this._batch.status = BatchStatus.RUNNING;
    }
    this._emitChange();

    if (autoRun && this._batch.status === BatchStatus.RUNNING && !this._batchRunning) {
      this._runPromise = this._processBatch();
      await this._runPromise;
    }

    return {
      ok: true,
      queuedCount,
      skippedCount,
      rejectedCount,
      batch: this.getBatchSnapshot(),
    };
  }

  /**
   * Inicia o processamento do lote sem aguardar término (útil para testes de pausa/cancelamento em voo).
   */
  startBatchProcessing() {
    if (!this._batch || this._batchRunning) return this._runPromise;
    if (this._batch.status === BatchStatus.PAUSED) {
      return this.resumeBatch();
    }
    if (this._batch.status === BatchStatus.RUNNING) {
      this._runPromise = this._processBatch();
      return this._runPromise;
    }
    return Promise.resolve();
  }

  pauseBatch() {
    if (!this._batch || this._batch.status !== BatchStatus.RUNNING) {
      return { ok: false, status: this._batch?.status || BatchStatus.IDLE };
    }
    this._batch.status = BatchStatus.PAUSED;
    for (const item of this._batch.items) {
      if (item.status === DownloadItemStatus.QUEUED) {
        item.status = DownloadItemStatus.PAUSED;
      }
    }
    this._batch.updatedAt = this.nowFn();
    this._emitChange();
    return { ok: true, status: BatchStatus.PAUSED };
  }

  async resumeBatch({ expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    if (!this._batch || this._batch.status !== BatchStatus.PAUSED) {
      return { ok: false, status: this._batch?.status || BatchStatus.IDLE };
    }
    if (!this.isConsentGranted()) {
      throw new OfflineDownloadError('Consentimento revogado. Ative novamente para continuar.', 'CONSENT_REQUIRED');
    }
    this._batch.status = BatchStatus.RUNNING;
    for (const item of this._batch.items) {
      if (item.status === DownloadItemStatus.PAUSED) {
        item.status = DownloadItemStatus.QUEUED;
      }
    }
    this._batch.updatedAt = this.nowFn();
    this._emitChange();
    if (!this._batchRunning) {
      this._runPromise = this._processBatch();
      await this._runPromise;
    }
    return { ok: true, batch: this.getBatchSnapshot() };
  }

  cancelBatch() {
    if (!this._batch) return { ok: false };
    const active = this._batch.status === BatchStatus.RUNNING || this._batch.status === BatchStatus.PAUSED;
    if (!active) return { ok: false, status: this._batch.status };
    this._batch.status = BatchStatus.CANCELED;
    for (const item of this._batch.items) {
      if (
        item.status === DownloadItemStatus.QUEUED
        || item.status === DownloadItemStatus.PAUSED
        || item.status === DownloadItemStatus.COPYING
      ) {
        item.status = DownloadItemStatus.CANCELED;
        item.error = 'Cancelado pelo usuário.';
      }
    }
    this._batch.updatedAt = this.nowFn();
    this._batch.finishedAt = this.nowFn();
    this._emitChange();
    return { ok: true, batch: this.getBatchSnapshot() };
  }

  async retryFailed({ libraryById = null, expectedScopeId = null, autoRun = true } = {}) {
    this._assertScope(expectedScopeId);
    if (!this._batch) return { ok: false, retriedCount: 0 };
    if (!this.isConsentGranted()) {
      throw new OfflineDownloadError('Consentimento obrigatório para repetir downloads.', 'CONSENT_REQUIRED');
    }

    let retriedCount = 0;
    for (const item of this._batch.items) {
      if (item.status !== DownloadItemStatus.FAILED) continue;
      const freshTrack = libraryById instanceof Map ? libraryById.get(item.recordingId) : null;
      const cached = this._batchSources.get(item.jobId);
      const trackToUse = freshTrack && isLocalAuthorizedAudioSource(freshTrack)
        ? freshTrack
        : (cached && isLocalAuthorizedAudioSource(cached.track) ? cached.track : null);

      if (!trackToUse) {
        item.error = 'Reabra o arquivo local original na biblioteca para repetir este download.';
        continue;
      }

      const sourceBlob = trackToUse.file || trackToUse.blob;
      const meta = sanitizeOfflineMeta(trackToUse);
      this._batchSources.set(item.jobId, { track: trackToUse, sourceBlob, meta });
      item.sizeBytes = Math.max(0, Math.trunc(Number(sourceBlob.size) || 0));
      item.copiedBytes = 0;
      item.status = DownloadItemStatus.QUEUED;
      item.error = '';
      if (item.playlistId) {
        this._failedAlwaysOfflineSignatures.delete(`${item.playlistId}::${item.recordingId}`);
      }
      retriedCount += 1;
    }

    if (retriedCount === 0) {
      this._emitChange();
      return { ok: false, retriedCount: 0, batch: this.getBatchSnapshot() };
    }

    this._batch.status = BatchStatus.RUNNING;
    this._batch.finishedAt = null;
    this._batch.updatedAt = this.nowFn();
    this._emitChange();

    if (autoRun && !this._batchRunning) {
      this._runPromise = this._processBatch();
      await this._runPromise;
    }

    return { ok: true, retriedCount, batch: this.getBatchSnapshot() };
  }

  clearBatchSummary() {
    if (!this._batch) return false;
    if (this._batch.status === BatchStatus.RUNNING || this._batch.status === BatchStatus.PAUSED) {
      return false;
    }
    this._batch = null;
    this._batchSources.clear();
    this._emitChange();
    return true;
  }

  async _processBatch() {
    if (this._batchRunning || !this._batch) return;
    this._batchRunning = true;
    const batch = this._batch;
    const gen = this._scopeGeneration;
    const scopeId = batch.scopeId;

    try {
      for (const item of batch.items) {
        if (gen !== this._scopeGeneration || this._batch !== batch) return;
        if (batch.status !== BatchStatus.RUNNING) return;
        if (item.status !== DownloadItemStatus.QUEUED) continue;

        item.status = DownloadItemStatus.COPYING;
        item.attempts += 1;
        item.error = '';
        batch.updatedAt = this.nowFn();
        this._emitChange();

        await this.stepYield();

        if (gen !== this._scopeGeneration || this._batch !== batch) return;
        if (batch.status === BatchStatus.PAUSED) {
          item.status = DownloadItemStatus.PAUSED;
          batch.updatedAt = this.nowFn();
          this._emitChange();
          return;
        }
        if (batch.status === BatchStatus.CANCELED) {
          item.status = DownloadItemStatus.CANCELED;
          item.error = 'Cancelado pelo usuário.';
          batch.updatedAt = this.nowFn();
          this._emitChange();
          return;
        }

        const entry = this._batchSources.get(item.jobId);
        if (!entry || !isLocalAuthorizedAudioSource(entry.track)) {
          item.status = DownloadItemStatus.FAILED;
          item.error = 'Arquivo local indisponível para cópia.';
          if (item.playlistId) {
            this._failedAlwaysOfflineSignatures.set(`${item.playlistId}::${item.recordingId}`, item.fileSignature || 'missing');
          }
          batch.updatedAt = this.nowFn();
          this._emitChange();
          continue;
        }

        try {
          const quota = await this.checkQuota();
          if (gen !== this._scopeGeneration || this._batch !== batch) return;
          const fit = this.canFitBytes(item.sizeBytes, quota);
          if (!fit.ok) {
            throw new OfflineDownloadError(fit.reason, fit.code || 'QUOTA_EXCEEDED');
          }

          const mimeType = sanitizeAudioMimeType(entry.sourceBlob.type, entry.meta.fileName);
          const { blob, sizeBytes } = await detachCleanBlob(entry.sourceBlob, mimeType);

          if (gen !== this._scopeGeneration || this._batch !== batch) return;
          if (batch.status === BatchStatus.CANCELED) {
            item.status = DownloadItemStatus.CANCELED;
            item.error = 'Cancelado pelo usuário.';
            this._emitChange();
            return;
          }

          const savedAt = this.nowFn();
          const record = {
            key: makeVaultKey(scopeId, entry.meta.recordingId),
            scopeId,
            recordingId: entry.meta.recordingId,
            managed: true,
            title: entry.meta.title,
            artist: entry.meta.artist,
            album: entry.meta.album,
            fileName: entry.meta.fileName,
            durationMs: entry.meta.durationMs,
            sizeBytes,
            mimeType,
            lyrics: entry.meta.lyrics,
            savedAt,
            blob,
          };

          await this.vault.putCopy(record);

          // Se o escopo mudou durante a escrita, remove imediatamente o registro órfão do escopo anterior
          if (gen !== this._scopeGeneration) {
            await this.vault.deleteManagedCopy(scopeId, entry.meta.recordingId).catch(() => {});
            return;
          }

          this._copiesById.set(entry.meta.recordingId, stripBlobFromRecord(record));
          item.sizeBytes = sizeBytes;
          item.copiedBytes = sizeBytes;
          item.status = DownloadItemStatus.DONE;
          item.error = '';
          if (item.playlistId) {
            this._failedAlwaysOfflineSignatures.delete(`${item.playlistId}::${item.recordingId}`);
          }
          batch.updatedAt = this.nowFn();
          this._emitChange();
        } catch (err) {
          if (gen !== this._scopeGeneration || this._batch !== batch) return;
          item.status = DownloadItemStatus.FAILED;
          item.copiedBytes = 0;
          item.error = isQuotaError(err)
            ? (err instanceof OfflineDownloadError
              ? err.message
              : 'Espaço insuficiente no armazenamento do navegador (cota excedida).')
            : redactSecrets(err?.message || 'Não foi possível copiar o arquivo para o IndexedDB.');
          if (item.playlistId) {
            this._failedAlwaysOfflineSignatures.set(`${item.playlistId}::${item.recordingId}`, item.fileSignature || 'failed');
          }
          batch.updatedAt = this.nowFn();
          this._emitChange();
        }
      }

      if (gen !== this._scopeGeneration || this._batch !== batch) return;
      if (batch.status === BatchStatus.RUNNING) {
        const hasFailed = batch.items.some((it) => it.status === DownloadItemStatus.FAILED);
        batch.status = hasFailed ? BatchStatus.COMPLETED_WITH_ERRORS : BatchStatus.COMPLETED;
        batch.finishedAt = this.nowFn();
        batch.updatedAt = this.nowFn();
        await this.checkQuota();
        this._emitChange();
      }
    } finally {
      this._batchRunning = false;
    }
  }

  getBatchSnapshot() {
    if (!this._batch) return null;
    const items = this._batch.items.map((it) => ({ ...it }));
    let completedCount = 0;
    let failedCount = 0;
    let canceledCount = 0;
    let skippedCount = 0;
    let pendingCount = 0;
    let totalBytes = 0;
    let copiedBytes = 0;

    for (const it of items) {
      totalBytes += Number(it.sizeBytes) || 0;
      if (it.status === DownloadItemStatus.DONE) {
        completedCount += 1;
        copiedBytes += Number(it.sizeBytes) || 0;
      } else if (it.status === DownloadItemStatus.SKIPPED) {
        skippedCount += 1;
        copiedBytes += Number(it.sizeBytes) || 0;
      } else if (it.status === DownloadItemStatus.FAILED) {
        failedCount += 1;
      } else if (it.status === DownloadItemStatus.CANCELED) {
        canceledCount += 1;
      } else {
        pendingCount += 1;
        copiedBytes += Number(it.copiedBytes) || 0;
      }
    }

    const actionableTotal = items.length;
    const settled = completedCount + skippedCount + failedCount + canceledCount;
    const progressPct = totalBytes > 0
      ? Math.min(100, Math.round((copiedBytes / totalBytes) * 100))
      : (actionableTotal > 0 ? Math.min(100, Math.round((settled / actionableTotal) * 100)) : 100);

    return {
      batchId: this._batch.batchId,
      scopeId: this._batch.scopeId,
      label: this._batch.label,
      status: this._batch.status,
      items,
      totalCount: items.length,
      completedCount,
      failedCount,
      canceledCount,
      skippedCount,
      pendingCount,
      totalBytes,
      copiedBytes,
      progressPct,
      startedAt: this._batch.startedAt,
      updatedAt: this._batch.updatedAt,
      finishedAt: this._batch.finishedAt,
    };
  }

  // ===== Reavaliação anti-loop para listas importadas "Sempre offline" =====

  async reevaluateAlwaysOfflinePlaylists({
    playlists = [],
    library = [],
    matcher = null,
    expectedScopeId = null,
    allowRetryFailed = false,
  } = {}) {
    this._assertScope(expectedScopeId);
    if (this._reevaluating) {
      return { ran: false, reason: 'already_running', queuedCount: 0, playlistsChecked: 0 };
    }
    if (!this.isConsentGranted()) {
      return { ran: false, reason: 'consent_required', queuedCount: 0, playlistsChecked: 0 };
    }
    const enabledRules = Object.entries(this._config.alwaysOfflinePlaylists || {})
      .filter(([, rule]) => rule && rule.enabled === true)
      .map(([id]) => id);
    if (enabledRules.length === 0) {
      return { ran: false, reason: 'no_rules', queuedCount: 0, playlistsChecked: 0 };
    }

    const enabledSet = new Set(enabledRules);
    const targetPlaylists = (Array.isArray(playlists) ? playlists : []).filter((p) => p && enabledSet.has(p.id));
    if (targetPlaylists.length === 0) {
      return { ran: false, reason: 'no_matching_playlists', queuedCount: 0, playlistsChecked: 0 };
    }

    this._reevaluating = true;
    const gen = this._scopeGeneration;
    const scopeId = this._scope.scopeId;
    try {
      const localLibrary = Array.isArray(library) ? library : [];
      const activeMatcher = matcher || new ImportMatcher(localLibrary);
      const byId = new Map(localLibrary.map((t) => [t.recordingId, t]));

      const activeQueuedIds = new Set(
        (this._batch?.items || [])
          .filter((it) => it.status === DownloadItemStatus.QUEUED || it.status === DownloadItemStatus.COPYING || it.status === DownloadItemStatus.PAUSED)
          .map((it) => it.recordingId),
      );

      const toEnqueue = [];
      const seenTrackIds = new Set();
      let firstPlaylistId = null;

      for (const playlist of targetPlaylists) {
        const matches = activeMatcher.matchAll(playlist.entries || []);
        for (const m of matches) {
          if (m.kind !== ImportMatchKind.FOUND || !m.song) continue;
          const recId = m.song.recordingId;
          if (!recId || seenTrackIds.has(recId) || this._copiesById.has(recId) || activeQueuedIds.has(recId)) {
            continue;
          }
          const track = byId.get(recId);
          // Somente arquivos locais abertos nesta sessão (nunca re-copia faixa já hidratada do IndexedDB)
          if (!track || !isLocalAuthorizedAudioSource(track)) continue;

          const sourceBlob = track.file || track.blob;
          const sig = `${Math.trunc(Number(sourceBlob.size) || 0)}:${Number(sourceBlob.lastModified) || 0}`;
          const failKey = `${playlist.id}::${recId}`;
          if (!allowRetryFailed && this._failedAlwaysOfflineSignatures.get(failKey) === sig) {
            continue;
          }

          seenTrackIds.add(recId);
          if (!firstPlaylistId) firstPlaylistId = playlist.id;
          toEnqueue.push(track);
        }
      }

      if (gen !== this._scopeGeneration || this._scope.scopeId !== scopeId) {
        return { ran: false, reason: 'scope_changed', queuedCount: 0, playlistsChecked: targetPlaylists.length };
      }

      if (toEnqueue.length === 0) {
        return { ran: true, reason: 'up_to_date', queuedCount: 0, playlistsChecked: targetPlaylists.length };
      }

      const res = await this.enqueueTracks(toEnqueue, {
        label: targetPlaylists.length === 1
          ? `Sempre offline · ${targetPlaylists[0].name}`
          : `Sempre offline (${targetPlaylists.length} playlists)`,
        expectedScopeId: scopeId,
        sourceKind: 'always_offline_playlist',
        playlistId: firstPlaylistId,
      });
      return {
        ran: true,
        reason: 'enqueued',
        queuedCount: res.queuedCount,
        rejectedCount: res.rejectedCount,
        playlistsChecked: targetPlaylists.length,
        batch: res.batch,
      };
    } finally {
      this._reevaluating = false;
    }
  }

  // ===== Reprodução offline após reinício sem reabrir arquivos =====

  async getPlayableBlob(recordingId, { expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    const scopeId = this._scope.scopeId;
    const gen = this._scopeGeneration;
    const rec = await this.vault.getCopy(scopeId, String(recordingId || ''));
    if (gen !== this._scopeGeneration || this._scope.scopeId !== scopeId) {
      throw new OfflineDownloadError('O escopo ativo mudou durante a leitura offline.', 'SCOPE_MISMATCH');
    }
    if (!rec || rec.managed !== true || rec.scopeId !== scopeId || !rec.blob) {
      return null;
    }
    return {
      blob: rec.blob,
      meta: stripBlobFromRecord(rec),
    };
  }

  async createManagedObjectUrl(recordingId, { expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    const scopeId = this._scope.scopeId;
    const loaded = await this.getPlayableBlob(recordingId, { expectedScopeId: scopeId });
    if (!loaded) return null;
    if (!this.urlApi || typeof this.urlApi.createObjectURL !== 'function') {
      throw new OfflineDownloadError('API de URL de objeto indisponível neste ambiente.', 'URL_UNAVAILABLE');
    }
    const url = this.urlApi.createObjectURL(loaded.blob);
    this._activeObjectUrls.set(url, { recordingId: loaded.meta.recordingId, scopeId });
    return { url, meta: loaded.meta, blob: loaded.blob };
  }

  /**
   * Hidrata cópias offline do escopo ativo na biblioteca (permite tocar após reiniciar sem reabrir arquivos)
   * e remove entradas somente-offline de escopos antigos.
   */
  reconcileLibraryTracks(currentLibrary, { tintFor = null } = {}) {
    const scopeId = this._scope.scopeId;
    const nextLibrary = [];
    const byId = new Map();

    // 1) Mantém faixas com arquivo aberto nesta sessão (e atualiza flag managedOffline para o escopo ativo)
    for (const track of (Array.isArray(currentLibrary) ? currentLibrary : [])) {
      if (!track || !track.recordingId) continue;
      const hasSessionFile = isLocalAuthorizedAudioSource(track);
      const copyMeta = this._copiesById.get(track.recordingId) || null;
      if (hasSessionFile) {
        const updated = {
          ...track,
          managedOffline: Boolean(copyMeta),
          offlineCopy: Boolean(copyMeta),
          offlineScopeId: copyMeta ? scopeId : null,
          sizeBytes: copyMeta ? copyMeta.sizeBytes : (track.file?.size || track.sizeBytes || 0),
          available: true,
        };
        nextLibrary.push(updated);
        byId.set(updated.recordingId, updated);
      } else if (copyMeta) {
        // Cópia somente-offline válida no escopo ativo
        const updated = {
          ...track,
          title: copyMeta.title,
          artist: copyMeta.artist,
          album: copyMeta.album,
          fileName: copyMeta.fileName,
          durationMs: copyMeta.durationMs || track.durationMs || 0,
          lyrics: copyMeta.lyrics?.length ? copyMeta.lyrics : (track.lyrics || []),
          file: null,
          managedOffline: true,
          offlineCopy: true,
          offlineScopeId: scopeId,
          sizeBytes: copyMeta.sizeBytes || 0,
          available: true,
        };
        nextLibrary.push(updated);
        byId.set(updated.recordingId, updated);
      }
      // Se não tem arquivo aberto E não está no cofre do escopo ativo -> descartada (isolamento!)
    }

    // 2) Hidrata cópias offline do escopo ativo que ainda não estão na biblioteca
    for (const copyMeta of this._copiesById.values()) {
      if (byId.has(copyMeta.recordingId)) continue;
      const hydrated = {
        recordingId: copyMeta.recordingId,
        sourceRefId: `web-offline:${copyMeta.recordingId}`,
        title: copyMeta.title,
        artist: copyMeta.artist,
        album: copyMeta.album,
        folder: 'Downloads offline',
        fileName: copyMeta.fileName,
        durationMs: copyMeta.durationMs || 0,
        file: null,
        offlineCopy: true,
        managedOffline: true,
        offlineScopeId: scopeId,
        sizeBytes: copyMeta.sizeBytes || 0,
        lyrics: Array.isArray(copyMeta.lyrics) ? copyMeta.lyrics : [],
        coverTint: typeof tintFor === 'function' ? tintFor(copyMeta.recordingId) : 'linear-gradient(135deg,#5a3e9e,#1f1b38)',
        available: true,
      };
      nextLibrary.push(hydrated);
      byId.set(hydrated.recordingId, hydrated);
    }

    return { library: nextLibrary, byRecordingId: byId };
  }

  // ===== Remoção restrita a cópias gerenciadas após confirmação =====

  async removeManagedCopy(recordingId, { confirmed = false, expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    if (confirmed !== true) {
      throw new OfflineDownloadError(
        'Confirme explicitamente antes de remover uma cópia gerenciada offline.',
        'CONFIRMATION_REQUIRED',
      );
    }
    const id = String(recordingId || '').trim();
    if (!id) {
      throw new OfflineDownloadError('Identificador da cópia inválido.', 'INVALID_TRACK');
    }
    const scopeId = this._scope.scopeId;
    const deleted = await this.vault.deleteManagedCopy(scopeId, id);
    if (!deleted) {
      throw new OfflineDownloadError(
        'Apenas cópias gerenciadas pelo Ouvira no escopo ativo podem ser removidas.',
        'NOT_MANAGED',
      );
    }
    this._copiesById.delete(id);
    const revokedUrls = this.revokeObjectUrlsForRecording(id);
    await this.checkQuota();
    this._emitChange();
    return { ok: true, recordingId: id, revokedUrls, scope: this.getScope() };
  }

  async removeAllManagedCopies({ confirmed = false, expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    if (confirmed !== true) {
      throw new OfflineDownloadError(
        'Confirme explicitamente antes de remover todas as cópias gerenciadas deste escopo.',
        'CONFIRMATION_REQUIRED',
      );
    }
    const scopeId = this._scope.scopeId;
    if (this._batch && (this._batch.status === BatchStatus.RUNNING || this._batch.status === BatchStatus.PAUSED)) {
      this.cancelBatch();
    }
    const removedCount = await this.vault.deleteAllManagedInScope(scopeId);
    this._copiesById.clear();
    const revokedUrls = this.revokeAllObjectUrls();
    this._failedAlwaysOfflineSignatures.clear();
    await this.checkQuota();
    this._emitChange();
    return { ok: true, removedCount, revokedUrls, scope: this.getScope() };
  }

  // ===== Relatório de Disponibilidade (Modo Viagem 2.0) =====

  buildAvailabilityReport({
    queue = null,
    playlists = [],
    library = [],
    matcher = null,
    quota = null,
  } = {}) {
    const localLibrary = Array.isArray(library) ? library : [];
    const byId = new Map(localLibrary.map((t) => [t.recordingId, t]));
    const activeMatcher = matcher || new ImportMatcher(localLibrary);
    const quotaInfo = quota || this._lastQuota;

    // 1) Relatório da fila atual preservando cada ocorrência (A, B, A)
    const rawQueue = Array.isArray(queue?.queue)
      ? queue.queue
      : (Array.isArray(queue) ? queue : []);
    const queueOccurrences = [];
    const queueDownloadCandidates = [];
    const queueDownloadSeen = new Set();
    let queueOfflineReady = 0;
    let queueSessionOnly = 0;
    let queueUnavailable = 0;
    let queueMissingBytes = 0;

    for (let i = 0; i < rawQueue.length; i += 1) {
      const item = rawQueue[i];
      if (!item) continue;
      const hasOffline = this._copiesById.has(item.recordingId);
      const track = byId.get(item.recordingId) || null;
      const hasSession = Boolean(track && isLocalAuthorizedAudioSource(track));

      let status = AvailabilityStatus.UNAVAILABLE;
      if (hasOffline) {
        status = AvailabilityStatus.OFFLINE_READY;
        queueOfflineReady += 1;
      } else if (hasSession) {
        status = AvailabilityStatus.SESSION_ONLY;
        queueSessionOnly += 1;
        if (!queueDownloadSeen.has(item.recordingId)) {
          queueDownloadSeen.add(item.recordingId);
          queueDownloadCandidates.push(track);
          queueMissingBytes += Math.max(0, Math.trunc(Number((track.file || track.blob)?.size) || 0));
        }
      } else {
        queueUnavailable += 1;
      }

      queueOccurrences.push({
        index: i,
        occurrenceId: item.occurrenceId || `occ_${i}`,
        recordingId: item.recordingId,
        title: item.title || track?.title || 'Faixa',
        artist: item.artist || track?.artist || 'Artista desconhecido',
        album: item.album || track?.album || '',
        status,
        sizeBytes: hasOffline
          ? (this._copiesById.get(item.recordingId)?.sizeBytes || 0)
          : (hasSession ? Math.trunc(Number((track.file || track.blob)?.size) || 0) : 0),
      });
    }

    const queueReadyPct = rawQueue.length > 0
      ? Math.round((queueOfflineReady / rawQueue.length) * 100)
      : 100;

    // 2) Relatório das playlists importadas (0.2.6) preservando A, B, A e pendências
    const playlistReports = [];
    const alwaysOfflineMissingTracks = [];
    const alwaysOfflineMissingSeen = new Set();

    for (const playlist of (Array.isArray(playlists) ? playlists : [])) {
      if (!playlist || !playlist.id) continue;
      const matches = activeMatcher.matchAll(playlist.entries || []);
      const alwaysOffline = this.isPlaylistAlwaysOffline(playlist.id);
      let offlineReadyCount = 0;
      let sessionOnlyCount = 0;
      let pendingCount = 0;
      let missingBytes = 0;
      const downloadCandidates = [];
      const seenCandidate = new Set();

      const occurrences = matches.map((m, pos) => {
        const entry = playlist.entries[pos];
        if (m.kind === ImportMatchKind.FOUND && m.song) {
          const recId = m.song.recordingId;
          const hasOffline = this._copiesById.has(recId);
          const track = byId.get(recId) || null;
          const hasSession = Boolean(track && isLocalAuthorizedAudioSource(track));

          if (hasOffline) {
            offlineReadyCount += 1;
            return { position: pos, entry, matchKind: m.kind, recordingId: recId, status: AvailabilityStatus.OFFLINE_READY };
          }
          if (hasSession) {
            sessionOnlyCount += 1;
            if (!seenCandidate.has(recId)) {
              seenCandidate.add(recId);
              downloadCandidates.push(track);
              missingBytes += Math.max(0, Math.trunc(Number((track.file || track.blob)?.size) || 0));
            }
            if (alwaysOffline && !alwaysOfflineMissingSeen.has(recId)) {
              alwaysOfflineMissingSeen.add(recId);
              alwaysOfflineMissingTracks.push(track);
            }
            return { position: pos, entry, matchKind: m.kind, recordingId: recId, status: AvailabilityStatus.SESSION_ONLY };
          }
        }
        pendingCount += 1;
        return {
          position: pos,
          entry,
          matchKind: m.kind,
          recordingId: m.song?.recordingId || null,
          status: AvailabilityStatus.UNAVAILABLE,
        };
      });

      const total = occurrences.length;
      const readyPct = total > 0 ? Math.round((offlineReadyCount / total) * 100) : 100;
      playlistReports.push({
        id: playlist.id,
        name: playlist.name,
        alwaysOffline,
        totalOccurrences: total,
        offlineReadyOccurrences: offlineReadyCount,
        sessionOnlyOccurrences: sessionOnlyCount,
        pendingOccurrences: pendingCount,
        canDownloadCount: downloadCandidates.length,
        downloadCandidates,
        missingBytes,
        readyPct,
        tripReady: total > 0 && offlineReadyCount === total,
        occurrences,
      });
    }

    // 3) Faixas da biblioteca ainda somente na sessão
    const sessionOnlyLibraryTracks = localLibrary.filter(
      (t) => isLocalAuthorizedAudioSource(t) && !this._copiesById.has(t.recordingId),
    );
    const offlineOnlyHydratedCount = localLibrary.filter(
      (t) => t.managedOffline === true && !isLocalAuthorizedAudioSource(t),
    ).length;

    return {
      scope: this.getScope(),
      consentGranted: this.isConsentGranted(),
      quota: quotaInfo ? { ...quotaInfo } : null,
      managedCopiesCount: this._copiesById.size,
      managedBytes: this.getManagedBytes(),
      libraryCount: localLibrary.length,
      sessionOnlyLibraryCount: sessionOnlyLibraryTracks.length,
      sessionOnlyLibraryTracks,
      offlineOnlyHydratedCount,
      queue: {
        totalOccurrences: rawQueue.length,
        offlineReadyOccurrences: queueOfflineReady,
        sessionOnlyOccurrences: queueSessionOnly,
        unavailableOccurrences: queueUnavailable,
        readyForTripPct: queueReadyPct,
        tripReady: rawQueue.length > 0 && queueOfflineReady === rawQueue.length,
        canDownloadCount: queueDownloadCandidates.length,
        downloadCandidates: queueDownloadCandidates,
        missingBytes: queueMissingBytes,
        occurrences: queueOccurrences,
      },
      playlists: playlistReports,
      alwaysOfflineCount: playlistReports.filter((p) => p.alwaysOffline).length,
      alwaysOfflinePendingDownloadTracks: alwaysOfflineMissingTracks,
      batch: this.getBatchSnapshot(),
    };
  }

  getSnapshot() {
    return {
      scope: this.getScope(),
      consentGranted: this.isConsentGranted(),
      managedCount: this._copiesById.size,
      managedBytes: this.getManagedBytes(),
      alwaysOfflineCount: Object.keys(this._config.alwaysOfflinePlaylists || {}).length,
      quota: this._lastQuota ? { ...this._lastQuota } : null,
      batch: this.getBatchSnapshot(),
    };
  }
}

/**
 * Filtra cópias gerenciadas por busca sem acentos.
 */
export function filterManagedCopies(copies, query) {
  const tokens = folded(query).split(/\s+/).filter(Boolean);
  if (tokens.length === 0) return Array.isArray(copies) ? [...copies] : [];
  return (Array.isArray(copies) ? copies : []).filter((c) => {
    const hay = folded(`${c.title} ${c.artist} ${c.album} ${c.fileName || ''}`);
    return tokens.every((tok) => hay.includes(tok));
  });
}

/**
 * Planeja reprodução somente das ocorrências disponíveis offline de uma fila ou playlist,
 * preservando ordem e repetições intencionais (A, B, A).
 */
export function planOfflineOnlyPlayback(occurrences, { byRecordingId, hasOfflineCopy, label = 'Modo Viagem offline' } = {}) {
  const playable = [];
  let skippedCount = 0;
  for (const item of (Array.isArray(occurrences) ? occurrences : [])) {
    const recId = item?.recordingId || null;
    if (recId && typeof hasOfflineCopy === 'function' && hasOfflineCopy(recId)) {
      const track = byRecordingId instanceof Map ? byRecordingId.get(recId) : null;
      if (track) {
        playable.push(track);
        continue;
      }
    }
    skippedCount += 1;
  }
  return {
    label,
    playable,
    playableCount: playable.length,
    skippedCount,
    totalCount: playable.length + skippedCount,
  };
}

/**
 * Aplica o plano offline confirmado à QueueEngine preservando fila anterior em savedSessions e repetições A, B, A.
 */
export function applyConfirmedOfflinePlayback(queueEngine, plan, { confirmed = false, trackToQueueItem = null } = {}) {
  if (confirmed !== true) {
    return { ok: false, code: 'CONFIRMATION_REQUIRED', appliedCount: 0, preservedPreviousQueue: false };
  }
  if (!plan || !Array.isArray(plan.playable) || plan.playable.length === 0) {
    return { ok: false, code: 'NO_OFFLINE_TRACKS', appliedCount: 0, preservedPreviousQueue: false };
  }
  const hadPrevious = queueEngine.queue.length > 0;
  const mapTrack = typeof trackToQueueItem === 'function'
    ? trackToQueueItem
    : (t) => ({
      recordingId: t.recordingId,
      sourceRefId: t.sourceRefId || `web-offline:${t.recordingId}`,
      title: t.title,
      artist: t.artist,
      album: t.album,
      durationMs: t.durationMs || 0,
      available: true,
    });
  const items = plan.playable.map((t) => mapTrack(t));
  queueEngine.setQueue(items, 0, {
    saveCurrentLabel: hadPrevious ? `Antes do ${plan.label || 'Modo Viagem offline'}` : null,
    offlineOnly: true,
  });
  return {
    ok: true,
    appliedCount: items.length,
    skippedCount: plan.skippedCount || 0,
    preservedPreviousQueue: hadPrevious,
  };
}
