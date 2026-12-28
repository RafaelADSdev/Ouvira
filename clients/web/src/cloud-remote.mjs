/**
 * Cliente Ouvira Connect Remoto pela Conta (Ouvira 0.2.2 · frente Neon).
 *
 * Transporte via RPC Supabase (backend/ouvira/005_connect.sql):
 * - public.ouvira_connect_presence (ativação voluntária opt-in + heartbeat com expiração curta)
 * - public.ouvira_connect_devices  (lista aparelhos do perfil com presença e estado sanitizado)
 * - public.ouvira_connect_send     (comandos idempotentes por UUID e temporários por TTL)
 * - public.ouvira_connect_poll     (polling limitado em primeiro plano para o aparelho opt-in)
 * - public.ouvira_connect_ack      (recibo de execução + estado atualizado opcional)
 * - public.ouvira_connect_status   (consulta recibo de comando enviado/recebido)
 * - public.ouvira_connect_revoke   (revoga aparelho no perfil, encerra presença e rejeita pendências)
 *
 * Garantias:
 * - Opt-in voluntário: começa desligado; só aceita comandos após ativação explícita.
 * - Polling limitado somente em primeiro plano (pausa imediatamente quando a aba sai de foco).
 * - Privacidade estrita: zero caminhos locais, e-mails, URIs, tokens, IDs locais ou mídia.
 * - Preserva 100% o controle LAN/local (ConnectHostClient/ConnectRemoteClient) e modos offline.
 *
 * Contrato JSON exato (referência também para futura integração Windows):
 * - Estado (`p_state`):
 *   {
 *     "playing": true,
 *     "playbackStatus": "playing", // "idle" | "playing" | "paused" | "awaiting_interaction" | "unavailable"
 *     "title": "Faixa",
 *     "artist": "Artista",
 *     "album": "Disco",
 *     "positionMs": 12000,
 *     "durationMs": 180000,
 *     "volumePct": 85,
 *     "shuffle": false,
 *     "repeat": 0,                 // Media3: 0=off, 1=one, 2=all
 *     "queueSize": 4,
 *     "currentIndex": 0            // -1 quando fila vazia ou sem faixa ativa
 *   }
 * - Comandos (`p_type`, `p_payload`):
 *   "play" | "pause" | "toggle" | "next" | "previous" -> {}
 *   "seek"        -> { "positionMs": 0..604800000 }
 *   "set_volume"  -> { "volumePct": 0..100 }
 *   "set_shuffle" -> { "enabled": true | false }
 *   "set_repeat"  -> { "mode": 0 | 1 | 2 }
 */

import {
  SYNC_MAX_META_LEN,
  SYNC_MAX_MS,
  containsForbiddenSyncData,
  generateUuid,
  isUuid,
  redactSecrets,
  repeatToMedia3,
} from './sync-contract.mjs';

export const CLOUD_CONNECT_PROTOCOL_VERSION = 'ouvira-cloud-connect/1';
export const CLOUD_PLATFORMS = Object.freeze(['android', 'web', 'windows', 'tv']);
export const CLOUD_PLAYBACK_STATUSES = Object.freeze([
  'idle',
  'playing',
  'paused',
  'awaiting_interaction',
  'unavailable',
]);
export const CLOUD_COMMAND_TYPES = Object.freeze([
  'play',
  'pause',
  'toggle',
  'next',
  'previous',
  'seek',
  'set_volume',
  'set_shuffle',
  'set_repeat',
]);
export const CLOUD_ACK_STATUSES = Object.freeze([
  'executed',
  'awaiting_interaction',
  'rejected',
  'expired',
]);

export const DEFAULT_PRESENCE_TTL_SEC = 45;
export const DEFAULT_COMMAND_TTL_SEC = 30;
export const DEFAULT_HOST_POLL_MS = 3500;
export const DEFAULT_HEARTBEAT_MS = 15000;
export const DEFAULT_DEVICES_POLL_MS = 8000;

const STATE_KEYS = Object.freeze([
  'playing',
  'playbackStatus',
  'title',
  'artist',
  'album',
  'positionMs',
  'durationMs',
  'volumePct',
  'shuffle',
  'repeat',
  'queueSize',
  'currentIndex',
]);

const CONTROL_CHARS_RE = /[\u0000-\u001f\u007f]/g;
const AUDIO_PATH_TAIL_RE = /[\\/][^\\/]*\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc|m3u8?)\s*$/i;
const EXTRA_FORBIDDEN_RE = /\b(?:www\.\S+|[a-z0-9-]+\.(?:com|net|org|app|io|gl|be|br|ly|co)(?::[0-9]+)?\/\S+|(?:spotify|magnet|urn):\S)/i;

function hasExactKeys(obj, keys) {
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return false;
  const actual = Object.keys(obj);
  if (actual.length !== keys.length) return false;
  for (const k of actual) {
    if (!keys.includes(k)) return false;
  }
  return true;
}

export function containsForbiddenRemoteText(value) {
  const text = String(value ?? '');
  if (!text) return false;
  if (CONTROL_CHARS_RE.test(text)) {
    CONTROL_CHARS_RE.lastIndex = 0;
    return true;
  }
  CONTROL_CHARS_RE.lastIndex = 0;
  if (containsForbiddenSyncData(text)) return true;
  if (AUDIO_PATH_TAIL_RE.test(text)) return true;
  if (EXTRA_FORBIDDEN_RE.test(text)) return true;
  return false;
}

/**
 * Sanitiza texto livre vindo de arquivos locais para exibição/estado remoto,
 * garantindo que metadados com caminho/URL/token nunca vazem nem travem o heartbeat.
 */
export function sanitizeRemoteText(raw, maxLen = SYNC_MAX_META_LEN) {
  const normalized = String(raw ?? '')
    .replace(CONTROL_CHARS_RE, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!normalized || containsForbiddenRemoteText(normalized)) {
    return '';
  }
  const clean = redactSecrets(normalized).slice(0, maxLen).trim();
  if (containsForbiddenRemoteText(clean)) {
    return '';
  }
  return clean;
}

export function buildCloudPlaybackState(raw = {}) {
  const queueSize = Number.isInteger(raw.queueSize)
    ? Math.max(0, Math.min(5000, raw.queueSize))
    : (Array.isArray(raw.queue) ? Math.max(0, Math.min(5000, raw.queue.length)) : 0);

  let currentIndex = Number.isInteger(raw.currentIndex) ? raw.currentIndex : -1;
  if (queueSize === 0 || currentIndex < -1 || currentIndex >= queueSize) {
    currentIndex = -1;
  }

  const rawStatus = typeof raw.playbackStatus === 'string' ? raw.playbackStatus : '';
  const playing = Boolean(raw.playing);
  const playbackStatus = CLOUD_PLAYBACK_STATUSES.includes(rawStatus)
    ? rawStatus
    : (playing ? 'playing' : (queueSize > 0 ? 'paused' : 'idle'));

  const clampMs = (v) => {
    const n = Number(v);
    if (!Number.isFinite(n)) return 0;
    return Math.max(0, Math.min(SYNC_MAX_MS, Math.round(n)));
  };

  let volumePct = 100;
  if (Number.isFinite(Number(raw.volumePct))) {
    volumePct = Math.max(0, Math.min(100, Math.round(Number(raw.volumePct))));
  } else if (Number.isFinite(Number(raw.volume))) {
    const v = Number(raw.volume);
    volumePct = Math.max(0, Math.min(100, Math.round(v <= 1 ? v * 100 : v)));
  }

  return {
    playing,
    playbackStatus,
    title: sanitizeRemoteText(raw.title ?? '', SYNC_MAX_META_LEN),
    artist: sanitizeRemoteText(raw.artist ?? '', SYNC_MAX_META_LEN),
    album: sanitizeRemoteText(raw.album ?? '', SYNC_MAX_META_LEN),
    positionMs: clampMs(raw.positionMs),
    durationMs: clampMs(raw.durationMs),
    volumePct,
    shuffle: Boolean(raw.shuffle),
    repeat: repeatToMedia3(raw.repeat),
    queueSize,
    currentIndex,
  };
}

export function validateCloudPlaybackState(state) {
  const errors = [];
  if (!hasExactKeys(state, STATE_KEYS)) {
    return { ok: false, errors: ['Estado de reprodução deve conter exatamente os campos permitidos.'] };
  }
  if (typeof state.playing !== 'boolean') errors.push('playing deve ser booleano.');
  if (!CLOUD_PLAYBACK_STATUSES.includes(state.playbackStatus)) {
    errors.push('playbackStatus inválido.');
  }
  for (const field of ['title', 'artist', 'album']) {
    const val = state[field];
    if (typeof val !== 'string' || val.length > SYNC_MAX_META_LEN || containsForbiddenRemoteText(val)) {
      errors.push(`Campo ${field} inválido ou contém dado privado proibido.`);
    }
  }
  if (!Number.isInteger(state.positionMs) || state.positionMs < 0 || state.positionMs > SYNC_MAX_MS) {
    errors.push('positionMs inválido.');
  }
  if (!Number.isInteger(state.durationMs) || state.durationMs < 0 || state.durationMs > SYNC_MAX_MS) {
    errors.push('durationMs inválido.');
  }
  if (!Number.isInteger(state.volumePct) || state.volumePct < 0 || state.volumePct > 100) {
    errors.push('volumePct deve ser inteiro entre 0 e 100.');
  }
  if (typeof state.shuffle !== 'boolean') errors.push('shuffle deve ser booleano.');
  if (!Number.isInteger(state.repeat) || ![0, 1, 2].includes(state.repeat)) {
    errors.push('repeat deve ser 0, 1 ou 2 (Media3).');
  }
  if (!Number.isInteger(state.queueSize) || state.queueSize < 0 || state.queueSize > 5000) {
    errors.push('queueSize inválido.');
  }
  const idxOk = Number.isInteger(state.currentIndex)
    && (state.currentIndex === -1 || (state.queueSize > 0 && state.currentIndex >= 0 && state.currentIndex < state.queueSize));
  if (!idxOk) errors.push('currentIndex fora dos limites de queueSize.');

  return errors.length ? { ok: false, errors } : { ok: true, state: { ...state } };
}

export function normalizeCloudCommandInput(type, payload = {}) {
  const cleanType = String(type || '').trim();
  const src = payload && typeof payload === 'object' && !Array.isArray(payload) ? payload : {};
  switch (cleanType) {
    case 'play':
    case 'pause':
    case 'toggle':
    case 'next':
    case 'previous':
      return { type: cleanType, payload: {} };
    case 'seek': {
      const pos = Math.max(0, Math.min(SYNC_MAX_MS, Math.round(Number(src.positionMs ?? 0))));
      return { type: cleanType, payload: { positionMs: pos } };
    }
    case 'set_volume': {
      let pct;
      if (src.volumePct !== undefined) {
        pct = Math.round(Number(src.volumePct));
      } else if (src.volume !== undefined) {
        const v = Number(src.volume);
        pct = Math.round(v <= 1 ? v * 100 : v);
      } else {
        pct = NaN;
      }
      return { type: cleanType, payload: { volumePct: Math.max(0, Math.min(100, pct)) } };
    }
    case 'set_shuffle':
      return { type: cleanType, payload: { enabled: Boolean(src.enabled) } };
    case 'set_repeat':
      return { type: cleanType, payload: { mode: repeatToMedia3(src.mode) } };
    default:
      return { type: cleanType, payload: src };
  }
}

export function validateCloudCommandPayload(type, payload = {}) {
  if (!CLOUD_COMMAND_TYPES.includes(type)) {
    return { ok: false, error: `Tipo de comando inválido: ${type}` };
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return { ok: false, error: 'Payload de comando deve ser objeto JSON.' };
  }
  switch (type) {
    case 'play':
    case 'pause':
    case 'toggle':
    case 'next':
    case 'previous':
      if (Object.keys(payload).length !== 0) {
        return { ok: false, error: `Comando ${type} não aceita campos extras no payload.` };
      }
      return { ok: true, payload: {} };
    case 'seek':
      if (!hasExactKeys(payload, ['positionMs']) || !Number.isInteger(payload.positionMs) || payload.positionMs < 0 || payload.positionMs > SYNC_MAX_MS) {
        return { ok: false, error: 'seek exige positionMs inteiro entre 0 e 604800000.' };
      }
      return { ok: true, payload: { positionMs: payload.positionMs } };
    case 'set_volume':
      if (!hasExactKeys(payload, ['volumePct']) || !Number.isInteger(payload.volumePct) || payload.volumePct < 0 || payload.volumePct > 100) {
        return { ok: false, error: 'set_volume exige volumePct inteiro entre 0 e 100.' };
      }
      return { ok: true, payload: { volumePct: payload.volumePct } };
    case 'set_shuffle':
      if (!hasExactKeys(payload, ['enabled']) || typeof payload.enabled !== 'boolean') {
        return { ok: false, error: 'set_shuffle exige enabled booleano.' };
      }
      return { ok: true, payload: { enabled: payload.enabled } };
    case 'set_repeat':
      if (!hasExactKeys(payload, ['mode']) || !Number.isInteger(payload.mode) || ![0, 1, 2].includes(payload.mode)) {
        return { ok: false, error: 'set_repeat exige mode 0, 1 ou 2.' };
      }
      return { ok: true, payload: { mode: payload.mode } };
    default:
      return { ok: false, error: 'Tipo de comando desconhecido.' };
  }
}

function defaultIsForeground() {
  if (typeof document === 'undefined') return true;
  return document.visibilityState !== 'hidden';
}

function parseIsoMs(iso) {
  if (typeof iso !== 'string' || !iso) return 0;
  const ms = Date.parse(iso);
  return Number.isFinite(ms) ? ms : 0;
}

export class OuviraCloudRemoteClient {
  constructor({
    syncClient,
    platform = 'web',
    getPlaybackState = () => buildCloudPlaybackState(),
    onExecuteCommand = null,
    onChange = null,
    onError = null,
    onRevoked = null,
    cryptoImpl = globalThis.crypto,
    nowFn = () => Date.now(),
    isForegroundFn = defaultIsForeground,
    hostPollIntervalMs = DEFAULT_HOST_POLL_MS,
    heartbeatIntervalMs = DEFAULT_HEARTBEAT_MS,
    devicesPollIntervalMs = DEFAULT_DEVICES_POLL_MS,
    presenceTtlSec = DEFAULT_PRESENCE_TTL_SEC,
    commandTtlSec = DEFAULT_COMMAND_TTL_SEC,
    maxConsecutiveErrors = 5,
    timerApi = globalThis,
  } = {}) {
    if (!syncClient) {
      throw new Error('OuviraCloudRemoteClient requer syncClient.');
    }
    this.syncClient = syncClient;
    this.platform = CLOUD_PLATFORMS.includes(platform) ? platform : 'web';
    this._getPlaybackState = typeof getPlaybackState === 'function' ? getPlaybackState : () => buildCloudPlaybackState();
    this._onExecuteCommand = typeof onExecuteCommand === 'function' ? onExecuteCommand : null;
    this._onChange = typeof onChange === 'function' ? onChange : () => {};
    this._onError = typeof onError === 'function' ? onError : () => {};
    this._onRevoked = typeof onRevoked === 'function' ? onRevoked : () => {};
    this._crypto = cryptoImpl;
    this._now = nowFn;
    this._isForeground = isForegroundFn;
    this._timer = timerApi;

    this.hostPollIntervalMs = Math.max(1500, Number(hostPollIntervalMs) || DEFAULT_HOST_POLL_MS);
    this.heartbeatIntervalMs = Math.max(5000, Number(heartbeatIntervalMs) || DEFAULT_HEARTBEAT_MS);
    this.devicesPollIntervalMs = Math.max(3000, Number(devicesPollIntervalMs) || DEFAULT_DEVICES_POLL_MS);
    this.presenceTtlSec = Math.max(5, Math.min(120, Math.round(Number(presenceTtlSec) || DEFAULT_PRESENCE_TTL_SEC)));
    this.commandTtlSec = Math.max(5, Math.min(60, Math.round(Number(commandTtlSec) || DEFAULT_COMMAND_TTL_SEC)));
    this.maxConsecutiveErrors = Math.max(1, Number(maxConsecutiveErrors) || 5);

    this.hostEnabled = false;
    this.hostExpiresAt = null;
    this.controllerPolling = false;
    this.selectedTargetId = null;
    this.devices = [];
    this.serverNow = null;
    this.sentCommands = [];
    this.receivedCommands = [];
    this.lastError = '';
    this.consecutiveErrors = 0;

    this._hostPollTimer = null;
    this._heartbeatTimer = null;
    this._devicesTimer = null;
    this._statePushTimer = null;
    this._pollInFlight = false;
    this._processedCommands = new Set();
  }

  get isLinked() {
    return Boolean(this.syncClient?.isLinked);
  }

  get selectedTarget() {
    if (!this.selectedTargetId) return null;
    return this.devices.find((d) => d.id === this.selectedTargetId) || null;
  }

  getPublicSnapshot() {
    return {
      protocolVersion: CLOUD_CONNECT_PROTOCOL_VERSION,
      linked: this.isLinked,
      hostEnabled: this.hostEnabled,
      hostExpiresAt: this.hostExpiresAt,
      foreground: Boolean(this._isForeground()),
      controllerPolling: this.controllerPolling,
      selectedTargetId: this.selectedTargetId,
      selectedTarget: this.selectedTarget ? { ...this.selectedTarget } : null,
      serverNow: this.serverNow,
      devices: this.devices.map((d) => ({ ...d, state: d.state ? { ...d.state } : null })),
      sentCommands: this.sentCommands.map((c) => ({ ...c })),
      receivedCommands: this.receivedCommands.map((c) => ({ ...c })),
      lastError: this.lastError,
    };
  }

  _emit() {
    this._onChange(this.getPublicSnapshot());
  }

  _handleAccessFailure(err, { ownOperation = true } = {}) {
    const safeMsg = redactSecrets(err?.message || 'Falha no Ouvira Connect remoto.');
    this.lastError = safeMsg;
    if (err?.code === 'DEVICE_REVOKED' || (ownOperation && (err?.status === 403 || err?.code === '42501'))) {
      this.stopAll({ clearError: false });
      this._onRevoked('Este aparelho perdeu o acesso remoto ou foi revogado. Vincule novamente se desejar.');
      this._emit();
      return true;
    }
    this._onError(safeMsg);
    this._emit();
    return false;
  }

  async setHostEnabled(enabled) {
    if (!this.isLinked) {
      throw new Error('Vincule este navegador a uma Conta Ouvira antes de ativar o controle remoto.');
    }
    const want = Boolean(enabled);
    if (!want) {
      this._stopHostTimers();
      this.hostEnabled = false;
      this.hostExpiresAt = null;
      this.lastError = '';
      try {
        const res = await this.syncClient.callLinkedRpc('connect_presence', {
          p_enabled: false,
          p_platform: this.platform,
          p_state: null,
          p_ttl_sec: this.presenceTtlSec,
        });
        this.serverNow = res.serverNow || this.serverNow;
      } catch (err) {
        this._handleAccessFailure(err, { ownOperation: true });
      }
      this._emit();
      return { enabled: false };
    }

    const state = buildCloudPlaybackState(this._getPlaybackState());
    const check = validateCloudPlaybackState(state);
    if (!check.ok) {
      throw new Error(check.errors[0]);
    }
    try {
      const res = await this.syncClient.callLinkedRpc('connect_presence', {
        p_enabled: true,
        p_platform: this.platform,
        p_state: check.state,
        p_ttl_sec: this.presenceTtlSec,
      });
      this.hostEnabled = Boolean(res.enabled);
      this.hostExpiresAt = res.expiresAt || null;
      this.serverNow = res.serverNow || this.serverNow;
      this.lastError = '';
      this.consecutiveErrors = 0;
      if (this.hostEnabled && this._isForeground()) {
        this._startHostTimers();
      }
      this._emit();
      return res;
    } catch (err) {
      this.hostEnabled = false;
      this.hostExpiresAt = null;
      this._stopHostTimers();
      this._handleAccessFailure(err, { ownOperation: true });
      throw err;
    }
  }

  async pushHostStateNow() {
    if (!this.hostEnabled || !this.isLinked || !this._isForeground()) return null;
    const state = buildCloudPlaybackState(this._getPlaybackState());
    const check = validateCloudPlaybackState(state);
    if (!check.ok) return null;
    try {
      const res = await this.syncClient.callLinkedRpc('connect_presence', {
        p_enabled: true,
        p_platform: this.platform,
        p_state: check.state,
        p_ttl_sec: this.presenceTtlSec,
      });
      this.hostExpiresAt = res.expiresAt || this.hostExpiresAt;
      this.serverNow = res.serverNow || this.serverNow;
      this.consecutiveErrors = 0;
      this.lastError = '';
      this._emit();
      return res;
    } catch (err) {
      this._recordPollingError(err);
      return null;
    }
  }

  scheduleStatePush(delayMs = 1200) {
    if (!this.hostEnabled || !this.isLinked || !this._isForeground()) return;
    if (this._statePushTimer) return;
    this._statePushTimer = this._timer.setTimeout(() => {
      this._statePushTimer = null;
      this.pushHostStateNow().catch(() => {});
    }, Math.max(250, delayMs));
  }

  async refreshDevices() {
    if (!this.isLinked) {
      this.devices = [];
      this.selectedTargetId = null;
      this._emit();
      return { devices: [] };
    }
    try {
      const res = await this.syncClient.callLinkedRpc('connect_devices', {});
      if (!Array.isArray(res.devices)) {
        throw new Error('Resposta inválida de ouvira_connect_devices.');
      }
      this.serverNow = res.serverNow || this.serverNow;
      this.devices = res.devices.map((d) => ({
        id: d.id,
        label: String(d.label || 'Aparelho'),
        revoked: Boolean(d.revoked),
        self: Boolean(d.self),
        platform: d.platform || null,
        online: Boolean(d.online),
        acceptCommands: Boolean(d.acceptCommands),
        updatedAt: d.updatedAt || null,
        expiresAt: d.expiresAt || null,
        state: d.state && typeof d.state === 'object' ? d.state : null,
      }));
      if (this.selectedTargetId) {
        const target = this.devices.find((d) => d.id === this.selectedTargetId);
        if (!target || target.revoked) {
          this.selectedTargetId = null;
        }
      }
      this.consecutiveErrors = 0;
      this.lastError = '';
      this._emit();
      return { devices: this.devices, serverNow: this.serverNow };
    } catch (err) {
      this._handleAccessFailure(err, { ownOperation: true });
      throw err;
    }
  }

  selectTarget(deviceId) {
    if (!deviceId) {
      this.selectedTargetId = null;
      this._emit();
      return;
    }
    const found = this.devices.find((d) => d.id === deviceId && !d.self && !d.revoked);
    this.selectedTargetId = found ? found.id : null;
    this._emit();
  }

  async sendCommand(targetDeviceId, type, payload = {}, { commandId = null, ttlSec = this.commandTtlSec } = {}) {
    if (!this.isLinked) {
      throw new Error('Vincule uma Conta Ouvira antes de enviar comandos remotos.');
    }
    if (!isUuid(targetDeviceId)) {
      throw new Error('Identificador do aparelho de destino inválido.');
    }
    const normalized = normalizeCloudCommandInput(type, payload);
    const check = validateCloudCommandPayload(normalized.type, normalized.payload);
    if (!check.ok) {
      throw new Error(check.error);
    }
    const cmdId = commandId || generateUuid(this._crypto);
    if (!isUuid(cmdId)) {
      throw new Error('commandId inválido (UUID esperado).');
    }
    const boundedTtl = Math.max(1, Math.min(60, Math.round(Number(ttlSec) || DEFAULT_COMMAND_TTL_SEC)));

    const entry = this._upsertSentCommand({
      id: cmdId,
      target: targetDeviceId,
      type: normalized.type,
      payload: check.payload,
      status: 'sending',
      message: 'Enviando comando…',
      ttlSec: boundedTtl,
      deduplicated: false,
      retryable: false,
      createdAt: new Date(this._now()).toISOString(),
    });
    this._emit();

    try {
      const res = await this.syncClient.callLinkedRpc('connect_send', {
        p_target: targetDeviceId,
        p_command: cmdId,
        p_type: normalized.type,
        p_payload: check.payload,
        p_ttl_sec: boundedTtl,
      });
      this.serverNow = res.serverNow || this.serverNow;
      const cmd = res.command || {};
      this._upsertSentCommand({
        ...entry,
        status: cmd.status || 'pending',
        message: cmd.message || (res.deduplicated ? 'Reenvio deduplicado' : 'Aguardando aparelho'),
        createdAt: cmd.createdAt || entry.createdAt,
        expiresAt: cmd.expiresAt || null,
        ackedAt: cmd.ackedAt || null,
        deduplicated: Boolean(res.deduplicated),
        retryable: false,
      });
      this.lastError = '';
      this._emit();
      return { deduplicated: Boolean(res.deduplicated), command: cmd, serverNow: this.serverNow };
    } catch (err) {
      const safeMsg = redactSecrets(err?.message || 'Falha ao enviar comando.');
      this._upsertSentCommand({
        ...entry,
        status: 'failed',
        message: safeMsg,
        retryable: Boolean(err?.transient),
      });
      this.lastError = safeMsg;
      this._emit();
      if (err?.code === 'DEVICE_REVOKED') {
        this.stopAll({ clearError: false });
        this._onRevoked(safeMsg);
      }
      throw err;
    }
  }

  async retrySentCommand(commandId) {
    const existing = this.sentCommands.find((c) => c.id === commandId);
    if (!existing) {
      throw new Error('Comando anterior não encontrado para reenvio.');
    }
    return this.sendCommand(existing.target, existing.type, existing.payload, {
      commandId: existing.id,
      ttlSec: existing.ttlSec || this.commandTtlSec,
    });
  }

  async checkCommandStatus(commandId) {
    if (!this.isLinked) {
      throw new Error('Conta não vinculada.');
    }
    if (!isUuid(commandId)) {
      throw new Error('commandId inválido.');
    }
    const res = await this.syncClient.callLinkedRpc('connect_status', {
      p_command: commandId,
    });
    this.serverNow = res.serverNow || this.serverNow;
    const cmd = res.command;
    if (cmd?.id) {
      const prev = this.sentCommands.find((c) => c.id === cmd.id);
      if (prev) {
        this._upsertSentCommand({
          ...prev,
          status: cmd.status,
          message: cmd.message || prev.message,
          expiresAt: cmd.expiresAt || prev.expiresAt,
          ackedAt: cmd.ackedAt || prev.ackedAt,
          retryable: false,
        });
        this._emit();
      }
    }
    return res;
  }

  async pollHostCommands() {
    if (!this.hostEnabled || !this.isLinked || !this._isForeground() || this._pollInFlight) {
      return { enabled: this.hostEnabled, commands: [] };
    }
    this._pollInFlight = true;
    try {
      const res = await this.syncClient.callLinkedRpc('connect_poll', { p_limit: 10 });
      this.serverNow = res.serverNow || this.serverNow;
      this.consecutiveErrors = 0;

      if (!res.enabled) {
        this.hostEnabled = false;
        this.hostExpiresAt = null;
        this._stopHostTimers();
        this._emit();
        return { enabled: false, commands: [] };
      }

      const commands = Array.isArray(res.commands) ? res.commands : [];
      const serverMs = parseIsoMs(res.serverNow);
      for (const cmd of commands) {
        if (!cmd?.id || this._processedCommands.has(cmd.id)) continue;
        this._rememberProcessed(cmd.id);

        const expMs = parseIsoMs(cmd.expiresAt);
        let status = 'executed';
        let message = 'Executado.';

        if (expMs > 0 && serverMs > 0 && expMs <= serverMs) {
          status = 'expired';
          message = 'Comando expirou antes da execução.';
        } else if (!this._onExecuteCommand) {
          status = 'rejected';
          message = 'Execução local indisponível.';
        } else {
          try {
            const outcome = await this._onExecuteCommand(cmd);
            status = CLOUD_ACK_STATUSES.includes(outcome?.status) ? outcome.status : 'executed';
            message = sanitizeRemoteText(outcome?.message || 'Executado.', 160) || 'Executado.';
          } catch (execErr) {
            status = 'rejected';
            message = sanitizeRemoteText(execErr?.message || 'Erro ao executar comando.', 160) || 'Erro ao executar comando.';
          }
        }

        const freshState = buildCloudPlaybackState(this._getPlaybackState());
        const ackRes = await this.syncClient.callLinkedRpc('connect_ack', {
          p_command: cmd.id,
          p_status: status,
          p_message: message,
          p_state: freshState,
        });
        const finalCmd = ackRes.command || { ...cmd, status, message };
        this.receivedCommands.unshift({
          id: finalCmd.id,
          sender: finalCmd.sender,
          type: finalCmd.type,
          status: finalCmd.status,
          message: finalCmd.message || message,
          ackedAt: finalCmd.ackedAt || this.serverNow,
        });
        if (this.receivedCommands.length > 20) this.receivedCommands.length = 20;
      }

      if (commands.length > 0) {
        this._emit();
      }
      return { enabled: true, commands };
    } catch (err) {
      this._recordPollingError(err);
      return { enabled: this.hostEnabled, commands: [], error: redactSecrets(err?.message || 'Erro no polling.') };
    } finally {
      this._pollInFlight = false;
    }
  }

  async revokeDevice(targetDeviceId) {
    if (!this.isLinked) {
      throw new Error('Conta não vinculada.');
    }
    if (!isUuid(targetDeviceId)) {
      throw new Error('UUID de aparelho inválido para revogação.');
    }
    const res = await this.syncClient.callLinkedRpc('connect_revoke', {
      p_target: targetDeviceId,
    });
    this.serverNow = res.serverNow || this.serverNow;
    this.syncClient.notifyDeviceRevoked?.(targetDeviceId);
    if (res.selfRevoked) {
      this.stopAll({ clearError: true });
      this._onRevoked('Vínculo deste aparelho revogado. Crie um novo vínculo para usar o Connect remoto.');
      this._emit();
      return res;
    }
    if (this.selectedTargetId === targetDeviceId) {
      this.selectedTargetId = null;
    }
    await this.refreshDevices().catch(() => {});
    return res;
  }

  startControllerPolling() {
    if (!this.isLinked) return;
    this.controllerPolling = true;
    this._stopDevicesTimer();
    if (this._isForeground()) {
      this._startDevicesTimer();
    }
    this._emit();
  }

  stopControllerPolling() {
    this.controllerPolling = false;
    this._stopDevicesTimer();
    this._emit();
  }

  handleVisibilityChange() {
    if (!this._isForeground()) {
      // Nunca realiza polling em segundo plano.
      this._stopHostTimers();
      this._stopDevicesTimer();
      this._emit();
      return;
    }

    if (!this.isLinked) return;
    if (this.hostEnabled) {
      this.pushHostStateNow().catch(() => {});
      this._startHostTimers();
    }
    if (this.controllerPolling) {
      this.refreshDevices().catch(() => {});
      this._startDevicesTimer();
    }
    this._emit();
  }

  stopAll({ clearError = true } = {}) {
    this._stopHostTimers();
    this._stopDevicesTimer();
    this.hostEnabled = false;
    this.hostExpiresAt = null;
    this.controllerPolling = false;
    this.selectedTargetId = null;
    this.devices = [];
    this.consecutiveErrors = 0;
    if (clearError) this.lastError = '';
    this._emit();
  }

  dispose() {
    this.stopAll({ clearError: true });
  }

  _startHostTimers() {
    this._stopHostTimers();
    if (!this.hostEnabled || !this.isLinked || !this._isForeground()) return;
    this._hostPollTimer = this._timer.setInterval(() => {
      if (!this._isForeground() || !this.hostEnabled || !this.isLinked) {
        this._stopHostTimers();
        return;
      }
      this.pollHostCommands().catch(() => {});
    }, this.hostPollIntervalMs);
    this._heartbeatTimer = this._timer.setInterval(() => {
      if (!this._isForeground() || !this.hostEnabled || !this.isLinked) {
        this._stopHostTimers();
        return;
      }
      this.pushHostStateNow().catch(() => {});
    }, this.heartbeatIntervalMs);
  }

  _stopHostTimers() {
    if (this._hostPollTimer) {
      this._timer.clearInterval(this._hostPollTimer);
      this._hostPollTimer = null;
    }
    if (this._heartbeatTimer) {
      this._timer.clearInterval(this._heartbeatTimer);
      this._heartbeatTimer = null;
    }
    if (this._statePushTimer) {
      this._timer.clearTimeout(this._statePushTimer);
      this._statePushTimer = null;
    }
  }

  _startDevicesTimer() {
    this._stopDevicesTimer();
    if (!this.controllerPolling || !this.isLinked || !this._isForeground()) return;
    this._devicesTimer = this._timer.setInterval(() => {
      if (!this._isForeground() || !this.controllerPolling || !this.isLinked) {
        this._stopDevicesTimer();
        return;
      }
      this.refreshDevices().catch(() => {});
    }, this.devicesPollIntervalMs);
  }

  _stopDevicesTimer() {
    if (this._devicesTimer) {
      this._timer.clearInterval(this._devicesTimer);
      this._devicesTimer = null;
    }
  }

  _recordPollingError(err) {
    if (this._handleAccessFailure(err, { ownOperation: true })) return;
    this.consecutiveErrors += 1;
    if (this.consecutiveErrors >= this.maxConsecutiveErrors) {
      this._stopHostTimers();
      this.hostEnabled = false;
      this.hostExpiresAt = null;
      this.lastError = 'Polling pausado após falhas repetidas de conexão. Ative novamente quando a rede estabilizar.';
      this._onError(this.lastError);
      this._emit();
    }
  }

  _rememberProcessed(commandId) {
    this._processedCommands.add(commandId);
    if (this._processedCommands.size > 300) {
      const oldest = this._processedCommands.values().next().value;
      this._processedCommands.delete(oldest);
    }
  }

  _upsertSentCommand(entry) {
    const idx = this.sentCommands.findIndex((c) => c.id === entry.id);
    if (idx >= 0) {
      this.sentCommands[idx] = { ...this.sentCommands[idx], ...entry };
      return this.sentCommands[idx];
    }
    this.sentCommands.unshift(entry);
    if (this.sentCommands.length > 20) this.sentCommands.length = 20;
    return entry;
  }
}
