/**
 * Compartilhamento de seleções por grupos (Ouvira 0.2.4 · docs/contrato-0.2.4.md).
 *
 * Garantias:
 * - Cada integrante mantém sua própria fonte de áudio autorizada (local, pastas sincronizadas
 *   de Google Drive, Dropbox, OneDrive ou NAS pelo seletor do SO — distinto de OAuth direto).
 * - Publicações enviam SOMENTE metadados revisados (título, artista, álbum, durationMs),
 *   sempre com confirmação explícita do usuário e autorização verificada no servidor.
 * - Bloqueia links, endereços, áudio, IDs de arquivo/UUIDs, tokens e caminhos.
 * - Nenhuma cópia de metadados de grupos é gravada em disco (somente RAM; zero localStorage,
 *   zero sessionStorage, zero IndexedDB).
 * - Zero consultas em segundo plano: apenas chamadas sob demanda iniciadas pelo usuário.
 * - Isolamento estrito por perfil/vínculo: nunca mistura perfis; limpa RAM ao trocar/sair.
 * - Revalidação obrigatória no servidor (share_get) + checagem de autorização local antes
 *   de substituir a fila ou liberar reprodução.
 */

import {
  SYNC_MAX_META_LEN,
  SYNC_MAX_MS,
  containsForbiddenSyncData,
  generateUuid,
  isUuid,
  matchSingleItem,
  redactSecrets,
  stablePayloadDigest,
} from './sync-contract.mjs';
import { SyncHttpError } from './sync-client.mjs';

export const SHARE_MIN_NAME_LEN = 1;
export const SHARE_MAX_NAME_LEN = 64;
export const SHARE_MIN_ITEMS = 1;
export const SHARE_MAX_ITEMS = 500;
export const SHARE_MAX_BODY_BYTES = 256 * 1024; // 256 KiB exatos
export const SHARE_MAX_META_LEN = SYNC_MAX_META_LEN; // 200 (ouvira.collection_ref)
export const SHARE_MAX_MS = SYNC_MAX_MS; // 604_800_000 (ouvira.sync_integer)

const SHARE_BODY_KEYS = Object.freeze(['items']);
const SHARE_ITEM_KEYS = Object.freeze(['title', 'artist', 'album', 'durationMs']);

// Espelha ouvira.collection_text (backend/ouvira/004_collection.sql) + guardas adicionais de privacidade.
const CONTROL_OR_BACKSLASH_RE = /[\u0000-\u001f\u007f\\]/;
const LEADING_SLASH_PATH_RE = /(?:^|\s)\/\S/;
const MULTI_SEGMENT_PATH_RE = /(?:^|\s)[^/\s]+\/[^/\s]+\/\S/;
const EMAIL_ANY_RE = /[^\s@]+@[^\s@]+/;
const DOMAIN_OR_HOST_RE = /\b(?:[a-z0-9-]+\.)+[a-z]{2,63}(?:[/?#]|$)/i;
const IPV4_RE = /\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?:[/:]|$)/;
const EMBEDDED_UUID_RE = /\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b/i;
const TOKEN_MARKER_RE = /\b(?:bearer\s|sb_(?:secret|publishable)_|eyj[a-z0-9_-]+\.[a-z0-9_-]+\.)/i;
const TOKEN_KV_RE = /\b(?:access_token|refresh_token|id_token|api_key|token)[=:]/i;
const REMOTE_AUDIO_SCHEME_RE = /^(?:https?|ftp|ftps|rtsp|rtmp|mms|ws|wss|smb|sftp):\/\//i;

const ROLE_LABELS_PT = Object.freeze({
  OWNER: 'Proprietário',
  ADMIN: 'Administrador',
  MODERATOR: 'Moderador',
  COLLABORATOR: 'Colaborador',
  MEMBER: 'Membro',
  GUEST: 'Convidado',
});

export function groupRoleLabel(role) {
  const key = String(role || '').trim().toUpperCase();
  return ROLE_LABELS_PT[key] || (key || 'Acesso herdado');
}

export function utf8ByteLength(text) {
  const raw = String(text ?? '');
  if (typeof TextEncoder === 'function') {
    return new TextEncoder().encode(raw).length;
  }
  if (typeof Buffer !== 'undefined') {
    return Buffer.byteLength(raw, 'utf8');
  }
  return unescape(encodeURIComponent(raw)).length;
}

function hasExactKeys(obj, allowedKeys) {
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return false;
  const keys = Object.keys(obj);
  if (keys.length !== allowedKeys.length) return false;
  for (const key of keys) {
    if (!allowedKeys.includes(key)) return false;
  }
  return true;
}

/**
 * Bloqueia links, endereços, caminhos, e-mails, UUIDs/IDs de arquivo, tokens e caracteres de controle
 * em qualquer campo textual de compartilhamento (ouvira.collection_text da 004).
 */
export function containsForbiddenShareData(value) {
  const text = String(value ?? '');
  if (!text) return false;
  if (containsForbiddenSyncData(text)) return true;
  if (CONTROL_OR_BACKSLASH_RE.test(text)) return true;
  if (LEADING_SLASH_PATH_RE.test(text)) return true;
  if (MULTI_SEGMENT_PATH_RE.test(text)) return true;
  if (EMAIL_ANY_RE.test(text)) return true;
  if (DOMAIN_OR_HOST_RE.test(text)) return true;
  if (IPV4_RE.test(text)) return true;
  if (EMBEDDED_UUID_RE.test(text)) return true;
  if (TOKEN_MARKER_RE.test(text)) return true;
  if (TOKEN_KV_RE.test(text)) return true;
  return false;
}

export function validateShareName(rawName) {
  if (typeof rawName !== 'string') {
    return { ok: false, name: '', error: 'Nome da seleção deve ser texto.' };
  }
  if (CONTROL_OR_BACKSLASH_RE.test(rawName)) {
    return { ok: false, name: '', error: 'Nome da seleção não pode conter caracteres de controle ou barras invertidas.' };
  }
  const trimmed = rawName.trim();
  if (trimmed.length < SHARE_MIN_NAME_LEN || trimmed.length > SHARE_MAX_NAME_LEN) {
    return {
      ok: false,
      name: '',
      error: `Nome da seleção deve ter entre ${SHARE_MIN_NAME_LEN} e ${SHARE_MAX_NAME_LEN} caracteres.`,
    };
  }
  if (containsForbiddenShareData(trimmed)) {
    return {
      ok: false,
      name: '',
      error: 'Nome da seleção contém link, endereço, caminho, ID de arquivo ou token proibido.',
    };
  }
  return { ok: true, name: trimmed, error: null };
}

/**
 * Valida p_body do contrato 0.2.4:
 *   {"items":[{"title":"Faixa","artist":"Artista","album":"Álbum","durationMs":150000}]}
 * - 1 a 500 itens, no máximo 256 KiB em UTF-8
 * - ouvira.collection_ref da 004 (título obrigatório, artista e álbum podem estar vazios)
 * - ordem e repetições preservadas
 * - allowExtraKeys=false (padrão, envio): exige chaves exatas
 * - allowExtraKeys=true (leitura do servidor): ignora campos adicionais
 */
export function validateShareBody(body, { allowExtraKeys = false } = {}) {
  const errors = [];
  if (!body || typeof body !== 'object' || Array.isArray(body)) {
    return {
      ok: false,
      body: null,
      byteLength: 0,
      errors: ['Corpo da seleção inválido: objeto JSON esperado.'],
    };
  }

  if (!allowExtraKeys) {
    const extraRoot = Object.keys(body).filter((k) => !SHARE_BODY_KEYS.includes(k));
    if (extraRoot.length > 0) {
      errors.push(`Campos extras proibidos na seleção: ${extraRoot.join(', ')}.`);
    }
  }
  if (!('items' in body) || !Array.isArray(body.items)) {
    errors.push('Campo "items" obrigatório e deve ser uma lista.');
    return { ok: false, body: null, byteLength: 0, errors };
  }

  if (body.items.length < SHARE_MIN_ITEMS || body.items.length > SHARE_MAX_ITEMS) {
    errors.push(`A seleção deve ter entre ${SHARE_MIN_ITEMS} e ${SHARE_MAX_ITEMS} faixas.`);
    return { ok: false, body: null, byteLength: 0, errors };
  }

  const normalizedItems = [];
  for (let i = 0; i < body.items.length; i += 1) {
    const item = body.items[i];
    if (!item || typeof item !== 'object' || Array.isArray(item)) {
      errors.push(`Faixa #${i + 1} inválida.`);
      continue;
    }

    if (!allowExtraKeys && !hasExactKeys(item, SHARE_ITEM_KEYS)) {
      const extra = Object.keys(item).filter((k) => !SHARE_ITEM_KEYS.includes(k));
      const missing = SHARE_ITEM_KEYS.filter((k) => !(k in item));
      if (extra.length) {
        errors.push(`Faixa #${i + 1} contém campos extras proibidos: ${extra.join(', ')}.`);
      }
      if (missing.length) {
        errors.push(`Faixa #${i + 1} sem campos obrigatórios: ${missing.join(', ')}.`);
      }
    }

    const rawTitle = item.title;
    if (typeof rawTitle !== 'string') {
      errors.push(`Faixa #${i + 1}: título obrigatório.`);
    } else if (CONTROL_OR_BACKSLASH_RE.test(rawTitle)) {
      errors.push(`Faixa #${i + 1}: título contém caractere proibido.`);
    } else {
      const t = rawTitle.trim();
      if (t.length < 1 || t.length > SHARE_MAX_META_LEN) {
        errors.push(`Faixa #${i + 1}: título obrigatório com até ${SHARE_MAX_META_LEN} caracteres.`);
      } else if (containsForbiddenShareData(t)) {
        errors.push(`Faixa #${i + 1}: título contém link, endereço, caminho, ID ou token proibido.`);
      }
    }

    const rawArtist = item.artist === undefined && allowExtraKeys ? '' : item.artist;
    if (typeof rawArtist !== 'string') {
      errors.push(`Faixa #${i + 1}: artista deve ser texto (pode estar vazio).`);
    } else if (CONTROL_OR_BACKSLASH_RE.test(rawArtist)) {
      errors.push(`Faixa #${i + 1}: artista contém caractere proibido.`);
    } else {
      const a = rawArtist.trim();
      if (a.length > SHARE_MAX_META_LEN) {
        errors.push(`Faixa #${i + 1}: artista excede ${SHARE_MAX_META_LEN} caracteres.`);
      } else if (containsForbiddenShareData(a)) {
        errors.push(`Faixa #${i + 1}: artista contém link, endereço, caminho, ID ou token proibido.`);
      }
    }

    const rawAlbum = item.album === undefined && allowExtraKeys ? '' : item.album;
    if (typeof rawAlbum !== 'string') {
      errors.push(`Faixa #${i + 1}: álbum deve ser texto (pode estar vazio).`);
    } else if (CONTROL_OR_BACKSLASH_RE.test(rawAlbum)) {
      errors.push(`Faixa #${i + 1}: álbum contém caractere proibido.`);
    } else {
      const al = rawAlbum.trim();
      if (al.length > SHARE_MAX_META_LEN) {
        errors.push(`Faixa #${i + 1}: álbum excede ${SHARE_MAX_META_LEN} caracteres.`);
      } else if (containsForbiddenShareData(al)) {
        errors.push(`Faixa #${i + 1}: álbum contém link, endereço, caminho, ID ou token proibido.`);
      }
    }

    if (!Number.isInteger(item.durationMs) || item.durationMs < 0 || item.durationMs > SHARE_MAX_MS) {
      errors.push(`Faixa #${i + 1}: durationMs deve ser inteiro entre 0 e ${SHARE_MAX_MS}.`);
    }

    if (errors.length === 0) {
      normalizedItems.push({
        title: rawTitle.trim(),
        artist: rawArtist.trim(),
        album: rawAlbum.trim(),
        durationMs: item.durationMs,
      });
    }
  }

  if (errors.length > 0) {
    return { ok: false, body: null, byteLength: 0, errors };
  }

  const normalizedBody = { items: normalizedItems };
  const byteLength = utf8ByteLength(JSON.stringify(normalizedBody));
  if (byteLength > SHARE_MAX_BODY_BYTES) {
    return {
      ok: false,
      body: null,
      byteLength,
      errors: [`A seleção excede o limite máximo de 256 KiB (${byteLength} bytes).`],
    };
  }

  return {
    ok: true,
    body: normalizedBody,
    byteLength,
    errors: [],
  };
}

function cleanTextForDraft(raw, maxLen) {
  return String(raw ?? '').replace(/[\u0000-\u001f\u007f]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, maxLen);
}

/**
 * Cria um rascunho revisável de metadados a partir da fila atual do QueueEngine ou de uma lista de faixas.
 * Remove qualquer campo privado (recordingId, sourceRefId, caminhos, file, coverTint, lyrics, etc.)
 * e preserva exatamente a ordem e as repetições (ex.: A, B, A).
 */
export function buildShareDraftFromQueue(queueOrItems, { name = 'Seleção Web' } = {}) {
  const source = Array.isArray(queueOrItems)
    ? queueOrItems
    : (Array.isArray(queueOrItems?.queue) ? queueOrItems.queue : []);

  const items = source.map((entry) => {
    const rawDuration = Number(entry?.durationMs);
    const durationMs = Number.isFinite(rawDuration)
      ? Math.max(0, Math.min(SHARE_MAX_MS, Math.round(rawDuration)))
      : 0;
    return {
      title: cleanTextForDraft(entry?.title, SHARE_MAX_META_LEN),
      artist: cleanTextForDraft(entry?.artist, SHARE_MAX_META_LEN),
      album: cleanTextForDraft(entry?.album, SHARE_MAX_META_LEN),
      durationMs,
    };
  });

  const cleanName = cleanTextForDraft(name, SHARE_MAX_NAME_LEN);
  const nameCheck = validateShareName(cleanName);
  const bodyCheck = validateShareBody({ items }, { allowExtraKeys: false });

  return {
    ok: nameCheck.ok && bodyCheck.ok,
    name: nameCheck.ok ? nameCheck.name : cleanName,
    body: bodyCheck.ok ? bodyCheck.body : { items },
    byteLength: bodyCheck.byteLength || utf8ByteLength(JSON.stringify({ items })),
    errors: [
      ...(nameCheck.error ? [nameCheck.error] : []),
      ...bodyCheck.errors,
    ],
  };
}

/**
 * Verifica se uma faixa da biblioteca local tem reprodução local autorizada.
 * Bloqueia áudio remoto de terceiros e itens indisponíveis ou marcados sem permissão local.
 */
export function isTrackLocallyAuthorized(track) {
  if (!track || typeof track !== 'object') return false;
  if (track.available === false) return false;
  if (track.localAuthorized === false) return false;
  if (typeof track.remoteUrl === 'string' && track.remoteUrl.trim().length > 0) return false;
  if (typeof track.sourceRefId === 'string' && REMOTE_AUDIO_SCHEME_RE.test(track.sourceRefId.trim())) {
    return false;
  }
  return true;
}

/**
 * Planeja a correspondência local de uma seleção compartilhada sem alterar a fila atual.
 * - Preserva ordem e repetições (ex.: A, B, A).
 * - Considera somente faixas locais autorizadas (sem áudio de terceiros).
 * - Bloqueia substituição se faltar qualquer correspondência ou houver ambiguidade.
 * - Permite resolução manual por índice da ocorrência (resolutions[index] = recordingId).
 */
export function planShareRecovery(
  shareSelection,
  localLibrary,
  { resolutions = {}, isTrackAuthorized = isTrackLocallyAuthorized } = {},
) {
  if (!shareSelection || !shareSelection.body) {
    return {
      ok: false,
      error: 'Seleção compartilhada indisponível.',
      canApply: false,
      entries: [],
      totalCount: 0,
      matchedCount: 0,
      ambiguousCount: 0,
      missingCount: 0,
    };
  }

  const check = validateShareBody(shareSelection.body, { allowExtraKeys: true });
  if (!check.ok) {
    return {
      ok: false,
      error: check.errors[0] || 'Metadados da seleção compartilhada inválidos.',
      canApply: false,
      entries: [],
      totalCount: 0,
      matchedCount: 0,
      ambiguousCount: 0,
      missingCount: 0,
    };
  }

  const authCheck = typeof isTrackAuthorized === 'function' ? isTrackAuthorized : isTrackLocallyAuthorized;
  const authorizedTracks = (Array.isArray(localLibrary) ? localLibrary : []).filter((track) => authCheck(track));

  const entries = check.body.items.map((remoteItem, index) => {
    const manualId = resolutions?.[index] || resolutions?.[String(index)] || null;
    const result = matchSingleItem(remoteItem, authorizedTracks, manualId);
    return {
      index,
      ...result,
    };
  });

  const matchedCount = entries.filter((e) => e.status === 'matched').length;
  const ambiguousCount = entries.filter((e) => e.status === 'ambiguous').length;
  const missingCount = entries.filter((e) => e.status === 'missing').length;
  const hasIssues = ambiguousCount > 0 || missingCount > 0;
  const canApply = entries.length > 0 && matchedCount === entries.length && !hasIssues;

  return {
    ok: true,
    groupId: shareSelection.groupId || null,
    shareId: shareSelection.id || null,
    name: String(shareSelection.name || 'Seleção compartilhada').trim(),
    digest: shareSelection.digest || stablePayloadDigest({
      name: String(shareSelection.name || '').trim(),
      body: check.body,
    }),
    body: check.body,
    entries,
    totalCount: entries.length,
    matchedCount,
    ambiguousCount,
    missingCount,
    hasIssues,
    canApply,
  };
}

/**
 * Aplica uma seleção compartilhada pré-visualizada SOMENTE com:
 * - confirmação explícita do usuário (confirmed === true),
 * - revalidação prévia no servidor (serverRevalidated === true),
 * - correspondência completa e sem ambiguidade,
 * - autorização local de todas as faixas correspondidas.
 */
export function applyConfirmedShareSelection(
  queueEngine,
  plan,
  {
    confirmed = false,
    serverRevalidated = false,
    trackToQueueItem = null,
    snapshotLabel = null,
    isTrackAuthorized = isTrackLocallyAuthorized,
  } = {},
) {
  if (!confirmed) {
    return {
      ok: false,
      code: 'CONFIRMATION_REQUIRED',
      message: 'Confirmação explícita obrigatória antes de substituir a fila atual.',
    };
  }
  if (!serverRevalidated) {
    return {
      ok: false,
      code: 'REVALIDATION_REQUIRED',
      message: 'Revalidação no servidor obrigatória antes de aplicar e reproduzir esta seleção.',
    };
  }
  if (!plan || !plan.ok || !plan.canApply) {
    return {
      ok: false,
      code: 'INCOMPLETE_MATCH',
      message: 'Há faixas indisponíveis ou com dúvida; a fila atual foi preservada sem alterações.',
    };
  }

  const authCheck = typeof isTrackAuthorized === 'function' ? isTrackAuthorized : isTrackLocallyAuthorized;
  for (const entry of plan.entries) {
    if (!entry.matchedTrack || !authCheck(entry.matchedTrack)) {
      return {
        ok: false,
        code: 'LOCAL_PLAYBACK_UNAUTHORIZED',
        message: 'Uma ou mais faixas não possuem reprodução local autorizada; a fila atual foi preservada.',
      };
    }
  }

  const mapTrack = typeof trackToQueueItem === 'function'
    ? trackToQueueItem
    : (track) => ({
        recordingId: track.recordingId,
        sourceRefId: track.sourceRefId || `web-local:${track.recordingId}`,
        title: track.title,
        artist: track.artist,
        album: track.album,
        durationMs: track.durationMs || 0,
        available: true,
        hasLyrics: Boolean(track.lyrics?.length),
        coverTint: track.coverTint || null,
      });

  const nextItems = plan.entries.map((entry) => mapTrack(entry.matchedTrack));
  const saveLabel = queueEngine.queue.length > 0
    ? (snapshotLabel || `Antes da seleção "${plan.name}"`)
    : null;

  queueEngine.setQueue(nextItems, 0, { saveCurrentLabel: saveLabel });
  queueEngine.positionMs = 0;

  return {
    ok: true,
    appliedCount: nextItems.length,
    currentIndex: queueEngine.currentIndex,
    positionMs: queueEngine.positionMs,
  };
}

function normalizeGroupRow(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  if (!isUuid(raw.id) || typeof raw.name !== 'string' || !raw.name.trim()) return null;
  return {
    id: raw.id,
    name: raw.name.trim(),
    parent: isUuid(raw.parent) ? raw.parent : null,
    role: typeof raw.role === 'string' && raw.role.trim() ? raw.role.trim().toUpperCase() : null,
    until: typeof raw.until === 'string' ? raw.until : null,
    members: Number.isInteger(raw.members) && raw.members >= 0 ? raw.members : null,
  };
}

function normalizeShareListRow(raw) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  if (!isUuid(raw.id) || typeof raw.name !== 'string' || !raw.name.trim()) return null;
  const count = Number.isInteger(raw.count) && raw.count >= 0 ? raw.count : 0;
  return {
    id: raw.id,
    name: raw.name.trim(),
    count,
    mine: Boolean(raw.mine),
    canRemove: Boolean(raw.canRemove),
  };
}

/**
 * Cliente em memória (RAM apenas) para grupos e compartilhamento Ouvira 0.2.4.
 * Nunca grava metadados de grupos em localStorage, sessionStorage ou IndexedDB.
 * Nunca faz consultas em segundo plano.
 */
export class OuviraGroupShareClient {
  constructor({
    syncClient,
    cryptoImpl = globalThis.crypto,
    onChange = null,
  } = {}) {
    if (!syncClient || typeof syncClient.callLinkedRpc !== 'function') {
      throw new Error('OuviraGroupShareClient requer um OuviraSyncClient válido.');
    }
    this._sync = syncClient;
    this._crypto = cryptoImpl;
    this._onChange = typeof onChange === 'function' ? onChange : () => {};

    // Estado estritamente em memória (RAM), isolado por perfil+dispositivo.
    this._ownerKey = null;
    this._groups = [];
    this._groupsLoaded = false;
    this._selectedGroupId = null;
    this._sharesByGroup = new Map();       // groupId -> ShareListItem[]
    this._activeShare = null;              // { groupId, id, name, body, mine, canRemove, digest }
    this._pendingPublishes = new Map();    // digest -> { id, groupId, name, body }
    this._publishedDigests = new Map();    // lower(shareId) -> digest
  }

  _currentOwnerKey() {
    const snap = this._sync.getPublicSnapshot();
    if (!snap.linked || !snap.activeProfile?.id || !snap.activeDeviceId) {
      return null;
    }
    return `${snap.activeProfile.id.toLowerCase()}:${snap.activeDeviceId.toLowerCase()}`;
  }

  _emit() {
    this._onChange(this.getPublicSnapshot());
  }

  clearMemory({ notify = true } = {}) {
    const hadData = Boolean(
      this._ownerKey
      || this._groups.length
      || this._groupsLoaded
      || this._selectedGroupId
      || this._sharesByGroup.size
      || this._activeShare
      || this._pendingPublishes.size
      || this._publishedDigests.size,
    );
    this._ownerKey = null;
    this._groups = [];
    this._groupsLoaded = false;
    this._selectedGroupId = null;
    this._sharesByGroup.clear();
    this._activeShare = null;
    this._pendingPublishes.clear();
    this._publishedDigests.clear();
    if (notify && hadData) {
      this._emit();
    }
  }

  /**
   * Garante isolamento de perfil: se o perfil/vínculo mudou ou saiu da conta,
   * descarta imediatamente todo estado em memória.
   */
  syncWithAccountState() {
    const current = this._currentOwnerKey();
    if (!current || (this._ownerKey && this._ownerKey !== current)) {
      this.clearMemory({ notify: true });
    }
    return current;
  }

  _assertOwnerScope() {
    const current = this.syncWithAccountState();
    if (!current) {
      throw new SyncHttpError('Selecione um perfil pessoal e vincule este navegador antes de consultar grupos.', {
        status: 400,
        code: 'NOT_LINKED',
      });
    }
    this._ownerKey = current;
    return current;
  }

  _assertSameOwnerAfterCall(expectedOwner) {
    const current = this._currentOwnerKey();
    if (!current || current !== expectedOwner) {
      this.clearMemory({ notify: true });
      throw new SyncHttpError('O perfil ou vínculo mudou durante a operação; dados de grupos foram limpos.', {
        status: 409,
        code: 'PROFILE_CHANGED',
      });
    }
  }

  selectGroup(groupId) {
    this._assertOwnerScope();
    if (groupId === null || groupId === '') {
      this._selectedGroupId = null;
      this._activeShare = null;
      this._emit();
      return null;
    }
    if (!isUuid(groupId)) {
      throw new SyncHttpError('Identificador de grupo inválido (UUID esperado).', {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }
    if (this._selectedGroupId !== groupId) {
      this._selectedGroupId = groupId;
      this._activeShare = null;
      this._emit();
    }
    return groupId;
  }

  clearActiveShare() {
    if (this._activeShare) {
      this._activeShare = null;
      this._emit();
    }
  }

  getPublicSnapshot() {
    const current = this._currentOwnerKey();
    if (!current || (this._ownerKey && this._ownerKey !== current)) {
      this.clearMemory({ notify: false });
    }
    const selectedShares = this._selectedGroupId && this._sharesByGroup.has(this._selectedGroupId)
      ? this._sharesByGroup.get(this._selectedGroupId).map((item) => ({ ...item }))
      : [];

    return {
      linked: Boolean(current),
      groupsLoaded: this._groupsLoaded,
      groups: this._groups.map((g) => ({ ...g })),
      selectedGroupId: this._selectedGroupId,
      selectedGroup: this._groups.find((g) => g.id === this._selectedGroupId) || null,
      sharesLoadedForSelected: Boolean(this._selectedGroupId && this._sharesByGroup.has(this._selectedGroupId)),
      shares: selectedShares,
      activeShare: this._activeShare
        ? {
            groupId: this._activeShare.groupId,
            id: this._activeShare.id,
            name: this._activeShare.name,
            mine: this._activeShare.mine,
            canRemove: this._activeShare.canRemove,
            digest: this._activeShare.digest,
            body: {
              items: this._activeShare.body.items.map((it) => ({ ...it })),
            },
          }
        : null,
      pendingPublishCount: this._pendingPublishes.size,
    };
  }

  // ===== Chamadas explícitas ao contrato 0.2.4 (sempre sob demanda) =====

  async listGroups() {
    const owner = this._assertOwnerScope();
    const res = await this._sync.callLinkedRpc('org_list', {});
    this._assertSameOwnerAfterCall(owner);

    if (!Array.isArray(res.groups)) {
      throw new SyncHttpError('Resposta inválida de ouvira_org_list: lista "groups" esperada.', {
        code: 'INVALID_RPC_RESPONSE',
      });
    }

    const groups = res.groups.map(normalizeGroupRow).filter(Boolean);
    this._groups = groups;
    this._groupsLoaded = true;
    if (this._selectedGroupId && !groups.some((g) => g.id === this._selectedGroupId)) {
      this._selectedGroupId = null;
      this._activeShare = null;
    }
    this._emit();
    return { groups: groups.map((g) => ({ ...g })) };
  }

  async listShares(groupId) {
    const owner = this._assertOwnerScope();
    if (!isUuid(groupId)) {
      throw new SyncHttpError('Identificador de grupo inválido (UUID esperado).', {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }

    const res = await this._sync.callLinkedRpc('share_list', { p_group: groupId });
    this._assertSameOwnerAfterCall(owner);

    if (!Array.isArray(res.items)) {
      throw new SyncHttpError('Resposta inválida de ouvira_share_list: lista "items" esperada.', {
        code: 'INVALID_RPC_RESPONSE',
      });
    }

    const items = res.items.map(normalizeShareListRow).filter(Boolean);
    this._selectedGroupId = groupId;
    this._sharesByGroup.set(groupId, items);
    if (this._activeShare && this._activeShare.groupId === groupId) {
      if (!items.some((item) => item.id.toLowerCase() === this._activeShare.id.toLowerCase())) {
        this._activeShare = null;
      }
    }
    this._emit();
    return { groupId, items: items.map((item) => ({ ...item })) };
  }

  async publishShare({ groupId, id = null, name, body, confirmed = false } = {}) {
    const owner = this._assertOwnerScope();
    if (confirmed !== true) {
      throw new SyncHttpError('Confirme a revisão dos metadados antes de publicar no grupo.', {
        status: 400,
        code: 'CONFIRMATION_REQUIRED',
      });
    }
    if (!isUuid(groupId)) {
      throw new SyncHttpError('Selecione um grupo válido antes de publicar.', {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }

    const nameCheck = validateShareName(name);
    if (!nameCheck.ok) {
      throw new SyncHttpError(nameCheck.error, {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }

    const bodyCheck = validateShareBody(body, { allowExtraKeys: false });
    if (!bodyCheck.ok) {
      throw new SyncHttpError(bodyCheck.errors[0] || 'Metadados da seleção inválidos.', {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }

    const payloadDigest = stablePayloadDigest({
      groupId: groupId.toLowerCase(),
      name: nameCheck.name,
      body: bodyCheck.body,
    });

    let targetId = id;
    if (targetId !== null && targetId !== undefined) {
      if (!isUuid(targetId)) {
        throw new SyncHttpError('Identificador p_id da publicação inválido (UUID esperado).', {
          status: 400,
          code: 'INVALID_INPUT',
        });
      }
      const existingDigest = this._publishedDigests.get(targetId.toLowerCase());
      if (existingDigest && existingDigest !== payloadDigest) {
        throw new SyncHttpError('Nunca sobrescreva uma publicação existente com outro conteúdo. Use um novo identificador.', {
          status: 400,
          code: 'ID_OVERWRITE_BLOCKED',
        });
      }
    } else {
      const pending = this._pendingPublishes.get(payloadDigest);
      if (pending) {
        targetId = pending.id;
      } else {
        targetId = generateUuid(this._crypto);
        this._pendingPublishes.set(payloadDigest, {
          id: targetId,
          groupId,
          name: nameCheck.name,
          body: bodyCheck.body,
        });
      }
    }

    try {
      const res = await this._sync.callLinkedRpc('share_publish', {
        p_group: groupId,
        p_id: targetId,
        p_name: nameCheck.name,
        p_body: bodyCheck.body,
      });
      this._assertSameOwnerAfterCall(owner);

      if (!isUuid(res.id)) {
        throw new SyncHttpError('Resposta inválida de ouvira_share_publish: campo "id" UUID esperado.', {
          code: 'INVALID_RPC_RESPONSE',
        });
      }

      this._pendingPublishes.delete(payloadDigest);
      this._publishedDigests.set(res.id.toLowerCase(), payloadDigest);
      this._emit();

      return {
        id: res.id,
        groupId,
        name: nameCheck.name,
        count: bodyCheck.body.items.length,
        byteLength: bodyCheck.byteLength,
      };
    } catch (err) {
      // Se erro permanente de entrada/autorização, descarta p_id pendente; se transitório, mantém para retry idempotente.
      if (!err?.transient) {
        this._pendingPublishes.delete(payloadDigest);
      }
      throw err;
    }
  }

  async getShare(groupId, shareId) {
    const owner = this._assertOwnerScope();
    if (!isUuid(groupId) || !isUuid(shareId)) {
      throw new SyncHttpError('Identificador de grupo ou seleção inválido (UUID esperado).', {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }

    const res = await this._sync.callLinkedRpc('share_get', {
      p_group: groupId,
      p_id: shareId,
    });
    this._assertSameOwnerAfterCall(owner);

    if (!isUuid(res.id) || res.id.toLowerCase() !== shareId.toLowerCase()) {
      throw new SyncHttpError('Resposta inválida de ouvira_share_get: identificador divergente.', {
        code: 'INVALID_RPC_RESPONSE',
      });
    }
    const nameCheck = validateShareName(res.name);
    if (!nameCheck.ok) {
      throw new SyncHttpError(`Seleção remota rejeitada: ${nameCheck.error}`, {
        code: 'INVALID_REMOTE_SHARE',
      });
    }
    const bodyCheck = validateShareBody(res.body, { allowExtraKeys: true });
    if (!bodyCheck.ok) {
      throw new SyncHttpError(`Corpo da seleção remota rejeitado: ${bodyCheck.errors[0]}`, {
        code: 'INVALID_REMOTE_SHARE',
      });
    }

    const normalized = {
      groupId,
      id: res.id,
      name: nameCheck.name,
      body: bodyCheck.body,
      mine: Boolean(res.mine),
      canRemove: Boolean(res.canRemove),
      digest: stablePayloadDigest({ name: nameCheck.name, body: bodyCheck.body }),
    };

    this._activeShare = normalized;
    this._emit();

    return {
      ...normalized,
      body: {
        items: normalized.body.items.map((it) => ({ ...it })),
      },
    };
  }

  async removeShare(groupId, shareId, { confirmed = false } = {}) {
    const owner = this._assertOwnerScope();
    if (confirmed !== true) {
      throw new SyncHttpError('Confirme explicitamente antes de retirar a publicação do grupo.', {
        status: 400,
        code: 'CONFIRMATION_REQUIRED',
      });
    }
    if (!isUuid(groupId) || !isUuid(shareId)) {
      throw new SyncHttpError('Identificador de grupo ou seleção inválido (UUID esperado).', {
        status: 400,
        code: 'INVALID_INPUT',
      });
    }

    const res = await this._sync.callLinkedRpc('share_remove', {
      p_group: groupId,
      p_id: shareId,
    });
    this._assertSameOwnerAfterCall(owner);

    if (res.removed !== true) {
      throw new SyncHttpError('O servidor não confirmou a retirada da publicação.', {
        code: 'INVALID_RPC_RESPONSE',
      });
    }

    const list = this._sharesByGroup.get(groupId);
    if (Array.isArray(list)) {
      this._sharesByGroup.set(
        groupId,
        list.filter((item) => item.id.toLowerCase() !== shareId.toLowerCase()),
      );
    }
    if (this._activeShare && this._activeShare.id.toLowerCase() === shareId.toLowerCase()) {
      this._activeShare = null;
    }
    this._publishedDigests.delete(shareId.toLowerCase());
    this._emit();

    return { removed: true, groupId, id: shareId };
  }

  /**
   * Revalida no servidor (share_get) ANTES de substituir a fila ou liberar reprodução.
   * Bloqueia se não confirmado, se autorização no servidor falhar, se o conteúdo mudou,
   * se faltar correspondência, houver ambiguidade ou faixa sem reprodução local autorizada.
   */
  async confirmAndApplyShareSelection({
    groupId,
    shareId,
    expectedDigest = null,
    queueEngine,
    localLibrary,
    resolutions = {},
    confirmed = false,
    trackToQueueItem = null,
    isTrackAuthorized = isTrackLocallyAuthorized,
  } = {}) {
    if (confirmed !== true) {
      return {
        ok: false,
        code: 'CONFIRMATION_REQUIRED',
        message: 'Confirmação explícita obrigatória antes de substituir a fila atual.',
      };
    }

    const fresh = await this.getShare(groupId, shareId);
    if (expectedDigest && fresh.digest !== expectedDigest) {
      return {
        ok: false,
        code: 'SELECTION_CHANGED',
        share: fresh,
        message: 'A seleção foi alterada no servidor. Revise novamente a prévia antes de confirmar.',
      };
    }

    const plan = planShareRecovery(fresh, localLibrary, { resolutions, isTrackAuthorized });
    if (!plan.ok || !plan.canApply) {
      return {
        ok: false,
        code: 'INCOMPLETE_MATCH',
        share: fresh,
        plan,
        message: 'Há faixas indisponíveis ou com dúvida na biblioteca local; a fila atual foi preservada.',
      };
    }

    const applied = applyConfirmedShareSelection(queueEngine, plan, {
      confirmed: true,
      serverRevalidated: true,
      trackToQueueItem,
      isTrackAuthorized,
    });
    if (!applied.ok) {
      return {
        ...applied,
        share: fresh,
        plan,
      };
    }

    return {
      ...applied,
      share: fresh,
      plan,
    };
  }
}

export function formatShareErrorPt(err) {
  if (!err) return 'Erro na operação de compartilhamento.';
  if (err.serverCode === '42501' || err.code === 'FORBIDDEN') {
    return redactSecrets(err.message || 'Sem permissão neste grupo ou acesso revogado no servidor.');
  }
  if (err.serverCode === '22023' || err.code === 'INVALID_INPUT') {
    return redactSecrets(err.message || 'Dados inválidos para publicação ou consulta no grupo.');
  }
  return redactSecrets(err.message || 'Falha na operação de compartilhamento.');
}
