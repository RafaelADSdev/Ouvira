/**
 * Ouvira Connect v1 — Contrato compartilhado entre Web, Windows e futura integração Android/TV.
 * Zero dependências externas; compatível com Node.js (ESM) e navegador.
 */

export const PROTOCOL_VERSION = 'ouvira-connect/1';

export const COMMAND_TYPES = Object.freeze([
  'play',
  'pause',
  'toggle',
  'next',
  'previous',
  'seek',
  'set_volume',
  'set_shuffle',
  'set_repeat',
  'play_occurrence',
  'queue_add',
  'queue_remove',
  'queue_move',
  'transfer_prepare',
  'transfer_commit',
  'restore_previous_session',
]);

export const REPEAT_MODES = Object.freeze(['off', 'all', 'one']);

export const TRANSFER_MODES = Object.freeze([
  'replace_save_previous',
  'current_only',
  'append',
  'replace',
]);

export const DEFAULT_PAIR_CODE_TTL_MS = 5 * 60 * 1000;      // 5 minutos
export const DEFAULT_PAIR_SESSION_TTL_MS = 60 * 60 * 1000;  // 60 minutos
export const DEFAULT_COMMAND_TTL_MS = 30 * 1000;            // 30 segundos
export const MAX_COMMAND_TTL_MS = 5 * 60 * 1000;            // 5 minutos
export const MAX_RECEIPT_HISTORY = 500;

export const ERROR_CODES = Object.freeze({
  BAD_REQUEST: 'BAD_REQUEST',
  UNAUTHORIZED: 'UNAUTHORIZED',
  FORBIDDEN: 'FORBIDDEN',
  NOT_FOUND: 'NOT_FOUND',
  PAIR_CODE_INVALID: 'PAIR_CODE_INVALID',
  PAIR_CODE_EXPIRED: 'PAIR_CODE_EXPIRED',
  PAIR_CODE_USED: 'PAIR_CODE_USED',
  PAIR_REVOKED: 'PAIR_REVOKED',
  PAIR_EXPIRED: 'PAIR_EXPIRED',
  COMMAND_INVALID: 'COMMAND_INVALID',
  COMMAND_EXPIRED: 'COMMAND_EXPIRED',
  TARGET_MISMATCH: 'TARGET_MISMATCH',
  SESSION_OFFLINE: 'SESSION_OFFLINE',
  RECORDING_UNAVAILABLE: 'RECORDING_UNAVAILABLE',
  CONFLICT: 'CONFLICT',
});

/**
 * Normaliza texto para busca sem acentos, espelhando `String.folded()` do Android (`Logic.kt`).
 */
export function folded(input) {
  return String(input ?? '')
    .toLowerCase()
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .trim();
}

/**
 * Remove campos sensíveis (caminhos locais, credenciais, tokens, e-mails) de qualquer objeto de faixa.
 * Regra de orquestracao-0.2.0.md: clientes remotos nunca recebem caminhos privados ou credenciais.
 */
export function sanitizeTrack(track, index = 0) {
  const title = String(track?.title ?? 'Faixa sem título').trim() || 'Faixa sem título';
  const artist = String(track?.artist ?? 'Artista desconhecido').trim() || 'Artista desconhecido';
  const album = String(track?.album ?? 'Álbum desconhecido').trim() || 'Álbum desconhecido';
  const recordingId = String(track?.recordingId ?? track?.id ?? `rec_${index + 1}`);
  const occurrenceId = String(track?.occurrenceId ?? `occ_${index + 1}_${recordingId}`);
  const durationMs = Math.max(0, Math.round(Number(track?.durationMs ?? 0) || 0));
  return {
    occurrenceId,
    recordingId,
    sourceRefId: track?.sourceRefId ? String(track.sourceRefId) : `local:${recordingId}`,
    title,
    artist,
    album,
    durationMs,
    available: track?.available !== false,
    hasLyrics: Boolean(track?.hasLyrics),
    coverTint: track?.coverTint ? String(track.coverTint) : null,
  };
}

/**
 * Sanitiza estado público de sessão para transmissão pelo Connect.
 */
export function sanitizeSessionState(raw = {}) {
  const queue = Array.isArray(raw.queue)
    ? raw.queue.map((item, i) => sanitizeTrack(item, i))
    : [];
  const rawIndex = Number.isInteger(raw.currentIndex) ? raw.currentIndex : -1;
  const currentIndex = queue.length === 0
    ? -1
    : Math.max(0, Math.min(rawIndex < 0 ? 0 : rawIndex, queue.length - 1));
  const current = currentIndex >= 0 ? queue[currentIndex] : null;
  const durationMs = Math.max(0, Math.round(Number(raw.durationMs ?? current?.durationMs ?? 0) || 0));
  const positionMs = Math.max(0, Math.round(Number(raw.positionMs ?? 0) || 0));
  const repeat = REPEAT_MODES.includes(raw.repeat) ? raw.repeat : 'off';
  const statusList = ['idle', 'playing', 'paused', 'awaiting_interaction', 'unavailable'];
  const playbackStatus = statusList.includes(raw.playbackStatus)
    ? raw.playbackStatus
    : (raw.playing ? 'playing' : 'paused');

  return {
    queueVersion: Math.max(1, Number(raw.queueVersion ?? 1) || 1),
    queue,
    currentIndex,
    currentOccurrenceId: current?.occurrenceId ?? null,
    currentRecordingId: current?.recordingId ?? null,
    playing: playbackStatus === 'playing',
    playbackStatus,
    positionMs: durationMs > 0 ? Math.min(positionMs, durationMs) : positionMs,
    durationMs,
    volume: Math.max(0, Math.min(1, Number.isFinite(Number(raw.volume)) ? Number(raw.volume) : 0.85)),
    shuffle: Boolean(raw.shuffle),
    shuffleOrder: Array.isArray(raw.shuffleOrder) ? raw.shuffleOrder.map(String) : [],
    repeat,
    availableRecordingIds: Array.isArray(raw.availableRecordingIds)
      ? [...new Set(raw.availableRecordingIds.map(String))]
      : [...new Set(queue.filter((q) => q.available).map((q) => q.recordingId))],
    savedSessionCount: Math.max(0, Number(raw.savedSessionCount ?? 0) || 0),
    updatedAt: Number(raw.updatedAt) || Date.now(),
  };
}

/**
 * Valida envelope de comando antes do despacho.
 */
export function validateCommandEnvelope(body, now = Date.now()) {
  if (!body || typeof body !== 'object') {
    return { ok: false, code: ERROR_CODES.COMMAND_INVALID, message: 'Corpo do comando inválido.' };
  }
  const commandId = String(body.commandId ?? '').trim();
  if (!commandId || commandId.length > 128) {
    return { ok: false, code: ERROR_CODES.COMMAND_INVALID, message: 'commandId obrigatório (até 128 caracteres).' };
  }
  const type = String(body.type ?? '').trim();
  if (!COMMAND_TYPES.includes(type)) {
    return { ok: false, code: ERROR_CODES.COMMAND_INVALID, message: `Tipo de comando não suportado: ${type || '(vazio)'}.` };
  }
  const targetSessionId = String(body.targetSessionId ?? '').trim();
  if (!targetSessionId) {
    return { ok: false, code: ERROR_CODES.COMMAND_INVALID, message: 'targetSessionId obrigatório.' };
  }
  // Delivery may be delayed. Never renew a command just because the transport reconnected.
  const issuedAt = Number(body.issuedAt) || now;
  const ttl = Number(body.ttlMs ?? DEFAULT_COMMAND_TTL_MS);
  const expiresAt = Math.min(Number(body.expiresAt ?? Infinity),
    Math.min(issuedAt, now) + Math.min(ttl, MAX_COMMAND_TTL_MS));
  if (!Number.isFinite(expiresAt)) {
    return { ok: false, code: ERROR_CODES.COMMAND_INVALID, message: 'Prazo inválido.' };
  }
  if (expiresAt <= now) {
    return {
      ok: false,
      code: ERROR_CODES.COMMAND_EXPIRED,
      message: 'Comando expirado antes da entrega; nenhuma ação foi executada.',
    };
  }
  return {
    ok: true,
    command: {
      commandId,
      type,
      targetSessionId,
      payload: body.payload && typeof body.payload === 'object' ? body.payload : {},
      issuedAt: Number(body.issuedAt) || now,
      expiresAt,
    },
  };
}
