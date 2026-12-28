/**
 * Seleção para amigos v1 (Ouvira 0.7.0 · docs/contrato-0.7.0.md).
 *
 * Garantias:
 * - Arquivo UTF-8 `.ouvira.json` com formato exato:
 *   {"format":"ouvira-selection","version":1,"name":"Encontro","items":[{"title":"Brisa","artist":"Lia","album":"","durationMs":123000}]}
 * - Reusa as regras de validação, privacidade, limites e correspondência de `group-share.mjs` (0.2.4):
 *   nome 1..64, 1..500 itens, arquivo até 256 KiB, textos até 200 caracteres, título obrigatório,
 *   duração inteira 0..604800000 ms, rejeição de campos extras, caminhos, URLs, e-mails, tokens e IDs.
 * - Nunca inclui áudio, capas, chaves, tokens ou localização.
 * - Exportação somente após prévia e confirmação explícita, com suporte opcional à Web Share API de arquivo.
 * - Importação com prévia de ausências/ambiguidades, associação local segura e restauração confirmada
 *   somente com perfil/escopo atual revalidado e todas as ocorrências identificadas e autorizadas localmente,
 *   preservando a fila anterior e a ordem A–B–A.
 * - Funciona também no modo visitante e sem servidor; zero chamadas de rede e zero gravação em disco.
 */

import { folded } from './logic.mjs';
import { stablePayloadDigest } from './sync-contract.mjs';
import {
  SHARE_MAX_BODY_BYTES,
  SHARE_MAX_ITEMS,
  SHARE_MAX_META_LEN,
  SHARE_MAX_MS,
  SHARE_MAX_NAME_LEN,
  SHARE_MIN_ITEMS,
  SHARE_MIN_NAME_LEN,
  buildShareDraftFromQueue,
  containsForbiddenShareData,
  isTrackLocallyAuthorized,
  planShareRecovery,
  utf8ByteLength,
  validateShareBody,
  validateShareName,
} from './group-share.mjs';
import { limitImportJsonDepth } from './playlist-integrations.mjs';

export const FRIEND_SELECTION_FORMAT = 'ouvira-selection';
export const FRIEND_SELECTION_VERSION = 1;
export const FRIEND_SELECTION_EXT = '.ouvira.json';
export const FRIEND_SELECTION_MIME = 'application/json';
export const FRIEND_SELECTION_MIN_NAME_LEN = SHARE_MIN_NAME_LEN;
export const FRIEND_SELECTION_MAX_NAME_LEN = SHARE_MAX_NAME_LEN;
export const FRIEND_SELECTION_MIN_ITEMS = SHARE_MIN_ITEMS;
export const FRIEND_SELECTION_MAX_ITEMS = SHARE_MAX_ITEMS;
export const FRIEND_SELECTION_MAX_BYTES = SHARE_MAX_BODY_BYTES; // 256 KiB exatos
export const FRIEND_SELECTION_MAX_META_LEN = SHARE_MAX_META_LEN; // 200 caracteres
export const FRIEND_SELECTION_MAX_MS = SHARE_MAX_MS; // 604_800_000 ms

const ROOT_KEYS = Object.freeze(['format', 'version', 'name', 'items']);
const MAX_JSON_DEPTH = 16;

// Guardas adicionais de privacidade sobre `containsForbiddenShareData` (0.2.4)
const BIDI_OR_C1_RE = /[\u0080-\u009f\u202a-\u202e\u2066-\u2069]/;
const RELATIVE_PATH_RE = /(?:^|\s)\.{1,2}\//;
const INTERNAL_ID_RE = /\b(?:rec_|occ_|snap_|song_|drive_|web-local:|web-offline:|spotify:(?:track|episode):)[\w:-]*/i;
const LONG_HEX_ID_RE = /\b(?=[0-9a-f]*[0-9])(?=[0-9a-f]*[a-f])[0-9a-f]{32,}\b/i;
const SENSITIVE_KV_RE = /\b(?:api[_-]?key|access_token|refresh_token|id_token|session[_-]?id|device[_-]?id|profile[_-]?id|file[_-]?id|song[_-]?id|drive[_-]?id|secret[_-]?key|client_secret|password|passwd)[=:]/i;

export function containsForbiddenFriendData(value) {
  const text = String(value ?? '');
  if (!text) return false;
  if (containsForbiddenShareData(text)) return true;
  if (BIDI_OR_C1_RE.test(text)) return true;
  if (RELATIVE_PATH_RE.test(text)) return true;
  if (INTERNAL_ID_RE.test(text)) return true;
  if (LONG_HEX_ID_RE.test(text)) return true;
  if (SENSITIVE_KV_RE.test(text)) return true;
  return false;
}

export function validateFriendSelectionName(rawName) {
  const base = validateShareName(rawName);
  if (!base.ok) return base;
  if (containsForbiddenFriendData(base.name)) {
    return {
      ok: false,
      name: '',
      error: 'Nome da seleção contém link, endereço, caminho, ID ou token proibido.',
    };
  }
  return base;
}

export function validateFriendSelectionDocument(doc) {
  const errors = [];
  if (!doc || typeof doc !== 'object' || Array.isArray(doc)) {
    return {
      ok: false,
      document: null,
      json: '',
      byteLength: 0,
      errors: ['Seleção inválida: objeto JSON esperado.'],
    };
  }

  const keys = Object.keys(doc);
  const extraKeys = keys.filter((key) => !ROOT_KEYS.includes(key));
  const missingKeys = ROOT_KEYS.filter((key) => !Object.hasOwn(doc, key));
  if (extraKeys.length > 0) {
    errors.push(`Campos extras proibidos na seleção: ${extraKeys.join(', ')}.`);
  }
  if (missingKeys.length > 0) {
    errors.push(`Campos obrigatórios ausentes na seleção: ${missingKeys.join(', ')}.`);
  }

  if (doc.format !== FRIEND_SELECTION_FORMAT) {
    errors.push(`Formato incompatível: esperado "${FRIEND_SELECTION_FORMAT}".`);
  }
  if (!Number.isInteger(doc.version) || doc.version !== FRIEND_SELECTION_VERSION) {
    errors.push(`Versão incompatível: esperado ${FRIEND_SELECTION_VERSION}.`);
  }

  const nameCheck = validateFriendSelectionName(doc.name);
  if (!nameCheck.ok && nameCheck.error) {
    errors.push(nameCheck.error);
  }

  const bodyCheck = validateShareBody({ items: doc.items }, { allowExtraKeys: false });
  if (!bodyCheck.ok) {
    errors.push(...bodyCheck.errors);
  } else {
    for (let i = 0; i < bodyCheck.body.items.length; i += 1) {
      const item = bodyCheck.body.items[i];
      if (containsForbiddenFriendData(item.title)) {
        errors.push(`Faixa #${i + 1}: título contém caminho, URL, e-mail, ID ou token proibido.`);
      }
      if (containsForbiddenFriendData(item.artist)) {
        errors.push(`Faixa #${i + 1}: artista contém caminho, URL, e-mail, ID ou token proibido.`);
      }
      if (containsForbiddenFriendData(item.album)) {
        errors.push(`Faixa #${i + 1}: álbum contém caminho, URL, e-mail, ID ou token proibido.`);
      }
    }
  }

  if (errors.length > 0) {
    return {
      ok: false,
      document: null,
      json: '',
      byteLength: 0,
      errors,
    };
  }

  const normalized = {
    format: FRIEND_SELECTION_FORMAT,
    version: FRIEND_SELECTION_VERSION,
    name: nameCheck.name,
    items: bodyCheck.body.items.map((item) => ({
      title: item.title,
      artist: item.artist,
      album: item.album,
      durationMs: item.durationMs,
    })),
  };

  const json = JSON.stringify(normalized);
  const byteLength = utf8ByteLength(json);
  if (byteLength > FRIEND_SELECTION_MAX_BYTES) {
    return {
      ok: false,
      document: null,
      json: '',
      byteLength,
      errors: [`A seleção excede o limite máximo de 256 KiB (${byteLength} bytes).`],
    };
  }

  return {
    ok: true,
    document: normalized,
    json,
    byteLength,
    errors: [],
  };
}

export function makeFriendSelectionFileName(name) {
  const slug = folded(name || '')
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 48);
  return `${slug || 'selecao-ouvira'}${FRIEND_SELECTION_EXT}`;
}

/**
 * Monta um rascunho revisável da fila atual para exportação em `.ouvira.json`.
 * Preserva exatamente a ordem e as repetições (A, B, A) e remove qualquer campo privado.
 */
export function buildFriendSelectionDraftFromQueue(
  queueOrItems,
  { name = 'Seleção para amigos', displayTrack = null } = {},
) {
  const rawList = Array.isArray(queueOrItems)
    ? queueOrItems
    : (Array.isArray(queueOrItems?.queue) ? queueOrItems.queue : []);

  const mapped = typeof displayTrack === 'function'
    ? rawList.map((entry) => {
        const shown = displayTrack(entry) || entry;
        return {
          title: shown?.title ?? entry?.title ?? '',
          artist: shown?.artist ?? entry?.artist ?? '',
          album: shown?.album ?? entry?.album ?? '',
          durationMs: entry?.durationMs ?? shown?.durationMs ?? 0,
        };
      })
    : rawList;

  const baseDraft = buildShareDraftFromQueue(mapped, { name });
  const candidateDoc = {
    format: FRIEND_SELECTION_FORMAT,
    version: FRIEND_SELECTION_VERSION,
    name: baseDraft.name,
    items: baseDraft.body.items,
  };
  const checked = validateFriendSelectionDocument(candidateDoc);

  return {
    ok: checked.ok,
    name: checked.ok ? checked.document.name : baseDraft.name,
    items: checked.ok ? checked.document.items : baseDraft.body.items,
    document: checked.document,
    json: checked.ok ? checked.json : JSON.stringify(candidateDoc),
    byteLength: checked.ok ? checked.byteLength : utf8ByteLength(JSON.stringify(candidateDoc)),
    errors: checked.errors,
  };
}

/**
 * Serializa a seleção revisada em UTF-8 `.ouvira.json` somente após confirmação explícita.
 */
export function serializeFriendSelection(draft, { confirmed = false } = {}) {
  if (confirmed !== true) {
    return {
      ok: false,
      code: 'CONFIRMATION_REQUIRED',
      fileName: '',
      mimeType: FRIEND_SELECTION_MIME,
      json: '',
      bytes: null,
      byteLength: 0,
      document: null,
      errors: ['Confirme a prévia da seleção antes de exportar o arquivo .ouvira.json.'],
    };
  }

  const ALLOWED_DRAFT_WRAPPER_KEYS = new Set([
    'format', 'version', 'name', 'items',
    'confirmed', 'ok', 'document', 'json', 'byteLength', 'errors', 'scopeToken',
  ]);
  const candidate = draft && typeof draft === 'object' && !Array.isArray(draft)
    ? {
        format: Object.hasOwn(draft, 'format') ? draft.format : FRIEND_SELECTION_FORMAT,
        version: Object.hasOwn(draft, 'version') ? draft.version : FRIEND_SELECTION_VERSION,
        name: draft.name,
        items: draft.items,
        ...Object.fromEntries(
          Object.keys(draft)
            .filter((k) => !ALLOWED_DRAFT_WRAPPER_KEYS.has(k))
            .map((k) => [k, draft[k]]),
        ),
      }
    : null;

  const checked = validateFriendSelectionDocument(candidate);
  if (!checked.ok) {
    return {
      ok: false,
      code: 'INVALID_SELECTION',
      fileName: '',
      mimeType: FRIEND_SELECTION_MIME,
      json: '',
      bytes: null,
      byteLength: checked.byteLength,
      document: null,
      errors: checked.errors,
    };
  }

  const bytes = new TextEncoder().encode(checked.json);
  return {
    ok: true,
    code: null,
    fileName: makeFriendSelectionFileName(checked.document.name),
    mimeType: FRIEND_SELECTION_MIME,
    json: checked.json,
    bytes,
    byteLength: bytes.byteLength,
    document: checked.document,
    errors: [],
  };
}

/**
 * Lê e valida um arquivo `.ouvira.json` em UTF-8 (bytes ou texto), sem alterar a fila.
 */
export function parseFriendSelectionInput(input) {
  let text = '';
  let rawByteLength = 0;

  if (typeof input === 'string') {
    rawByteLength = utf8ByteLength(input);
    if (rawByteLength > FRIEND_SELECTION_MAX_BYTES) {
      return {
        ok: false,
        code: 'FILE_TOO_LARGE',
        document: null,
        byteLength: rawByteLength,
        digest: null,
        errors: [`O arquivo excede o limite de 256 KiB (${rawByteLength} bytes).`],
      };
    }
    text = input;
  } else if (input instanceof Uint8Array || input instanceof ArrayBuffer || ArrayBuffer.isView(input)) {
    const view = input instanceof ArrayBuffer
      ? new Uint8Array(input)
      : new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
    rawByteLength = view.byteLength;
    if (rawByteLength > FRIEND_SELECTION_MAX_BYTES) {
      return {
        ok: false,
        code: 'FILE_TOO_LARGE',
        document: null,
        byteLength: rawByteLength,
        digest: null,
        errors: [`O arquivo excede o limite de 256 KiB (${rawByteLength} bytes).`],
      };
    }
    try {
      text = new TextDecoder('utf-8', { fatal: true }).decode(view);
    } catch {
      return {
        ok: false,
        code: 'INVALID_UTF8',
        document: null,
        byteLength: rawByteLength,
        digest: null,
        errors: ['O arquivo precisa estar codificado em UTF-8 válido.'],
      };
    }
  } else {
    return {
      ok: false,
      code: 'INVALID_INPUT',
      document: null,
      byteLength: 0,
      digest: null,
      errors: ['Entrada inválida: forneça um arquivo .ouvira.json em UTF-8.'],
    };
  }

  let parsed;
  try {
    limitImportJsonDepth(text, MAX_JSON_DEPTH);
    parsed = JSON.parse(text);
    checkSelectionTokens(text);
  } catch {
    return {
      ok: false,
      code: 'INVALID_JSON',
      document: null,
      byteLength: rawByteLength,
      digest: null,
      errors: ['Escolha um arquivo .ouvira.json com JSON válido em UTF-8.'],
    };
  }

  const checked = validateFriendSelectionDocument(parsed);
  if (!checked.ok) {
    return {
      ok: false,
      code: 'INVALID_SELECTION',
      document: null,
      byteLength: rawByteLength,
      digest: null,
      errors: checked.errors,
    };
  }

  return {
    ok: true,
    code: null,
    document: checked.document,
    byteLength: checked.byteLength,
    digest: stablePayloadDigest(checked.document),
    errors: [],
  };
}

// JSON.parse normalizes 1.0 to 1 and discards repeated keys. Android and Windows
// reject both. Visit the original tokens only after the JSON syntax check.
function checkSelectionTokens(text) {
  const objects = [];
  for (const match of text.matchAll(/"(?:[^"\\]|\\.)*"\s*:?|[{}]|-?\d+(?:\.\d+)?(?:[Ee][+-]?\d+)?/g)) {
    const token = match[0];
    if (token === '{') objects.push(new Set());
    else if (token === '}') objects.pop();
    else if (token.endsWith(':')) {
      const name = JSON.parse(token.slice(0, -1));
      const keys = objects.at(-1);
      if (keys.has(name)) throw new SyntaxError('Campo repetido');
      keys.add(name);
    } else if (token[0] !== '"' && /[.Ee]/.test(token)) {
      throw new SyntaxError('Número inteiro obrigatório');
    }
  }
}

function projectAuthorizedLibrary(localLibrary, isTrackAuthorized, displayTrack) {
  const authCheck = typeof isTrackAuthorized === 'function' ? isTrackAuthorized : isTrackLocallyAuthorized;
  const list = Array.isArray(localLibrary) ? localLibrary : [];
  const rawById = new Map();
  const projected = [];

  for (const track of list) {
    if (!track || !authCheck(track)) continue;
    rawById.set(track.recordingId, track);
    if (typeof displayTrack === 'function') {
      const shown = displayTrack(track) || track;
      projected.push({
        ...track,
        title: shown.title ?? track.title,
        artist: shown.artist ?? track.artist,
        album: shown.album ?? track.album,
      });
    } else {
      projected.push(track);
    }
  }

  return { rawById, projected };
}

/**
 * Planeja a importação de uma seleção para amigos contra a biblioteca local autorizada,
 * reusando `planShareRecovery` de `group-share.mjs`. Não altera a fila atual.
 */
export function planFriendSelectionImport(
  selectionDoc,
  localLibrary,
  {
    resolutions = {},
    isTrackAuthorized = isTrackLocallyAuthorized,
    displayTrack = null,
  } = {},
) {
  const checked = validateFriendSelectionDocument(selectionDoc);
  if (!checked.ok) {
    return {
      ok: false,
      error: checked.errors[0] || 'Seleção para amigos inválida.',
      name: '',
      digest: null,
      document: null,
      canApply: false,
      hasIssues: true,
      entries: [],
      authorizedTracks: [],
      totalCount: 0,
      matchedCount: 0,
      ambiguousCount: 0,
      missingCount: 0,
    };
  }

  const { rawById, projected } = projectAuthorizedLibrary(localLibrary, isTrackAuthorized, displayTrack);
  const sharePlan = planShareRecovery(
    {
      name: checked.document.name,
      body: { items: checked.document.items },
      digest: stablePayloadDigest(checked.document),
    },
    projected,
    {
      resolutions,
      isTrackAuthorized: () => true, // Já filtrado por authCheck acima
    },
  );

  const entries = sharePlan.entries.map((entry) => {
    const manualSelectedId = resolutions?.[entry.index] || resolutions?.[String(entry.index)] || null;
    const realTrack = entry.matchedTrack ? (rawById.get(entry.matchedTrack.recordingId) || null) : null;
    return {
      ...entry,
      matchedTrack: realTrack,
      candidates: (entry.candidates || [])
        .map((cand) => rawById.get(cand.recordingId) || cand)
        .filter(Boolean),
      manualSelectedId: manualSelectedId && rawById.has(manualSelectedId) ? manualSelectedId : null,
    };
  });

  const matchedCount = entries.filter((e) => e.status === 'matched' && e.matchedTrack).length;
  const ambiguousCount = entries.filter((e) => e.status === 'ambiguous').length;
  const missingCount = entries.filter((e) => e.status === 'missing').length;
  const hasIssues = ambiguousCount > 0 || missingCount > 0 || matchedCount !== entries.length;
  const canApply = entries.length > 0 && !hasIssues;

  return {
    ok: true,
    error: null,
    name: checked.document.name,
    digest: stablePayloadDigest(checked.document),
    document: checked.document,
    entries,
    authorizedTracks: projected,
    totalCount: entries.length,
    matchedCount,
    ambiguousCount,
    missingCount,
    hasIssues,
    canApply,
  };
}

/**
 * Aplica uma seleção para amigos na fila SOMENTE quando:
 * - houver confirmação explícita (`confirmed === true`),
 * - o escopo/perfil atual for revalidado (`getCurrentScopeToken() === expectedScopeToken`),
 * - o arquivo/documento continuar válido,
 * - TODAS as ocorrências estiverem identificadas e autorizadas localmente.
 *
 * Preserva a fila anterior como sessão restaurável e mantém a ordem exata (inclusive A–B–A).
 */
export function applyConfirmedFriendSelection({
  queueEngine,
  selectionDoc,
  localLibrary,
  resolutions = {},
  confirmed = false,
  expectedScopeToken = null,
  getCurrentScopeToken = null,
  trackToQueueItem = null,
  isTrackAuthorized = isTrackLocallyAuthorized,
  displayTrack = null,
  snapshotLabel = null,
  currentPositionMs = null,
} = {}) {
  if (confirmed !== true) {
    return {
      ok: false,
      code: 'CONFIRMATION_REQUIRED',
      message: 'Confirmação explícita obrigatória antes de substituir a fila atual.',
    };
  }

  if (!expectedScopeToken || typeof getCurrentScopeToken !== 'function') {
    return {
      ok: false,
      code: 'SCOPE_REVALIDATION_REQUIRED',
      message: 'Revalidação do perfil atual obrigatória antes de restaurar esta seleção.',
    };
  }

  const currentScopeToken = getCurrentScopeToken();
  if (!currentScopeToken || currentScopeToken !== expectedScopeToken) {
    return {
      ok: false,
      code: 'SCOPE_CHANGED',
      message: 'A conta ou o perfil mudou desde a prévia. Importe e revise novamente no perfil atual.',
    };
  }

  if (!queueEngine || typeof queueEngine.setQueue !== 'function') {
    return {
      ok: false,
      code: 'INVALID_QUEUE',
      message: 'Fila do reprodutor indisponível.',
    };
  }

  const authCheck = typeof isTrackAuthorized === 'function' ? isTrackAuthorized : isTrackLocallyAuthorized;
  const plan = planFriendSelectionImport(selectionDoc, localLibrary, {
    resolutions,
    isTrackAuthorized: authCheck,
    displayTrack,
  });

  if (!plan.ok || !plan.canApply) {
    return {
      ok: false,
      code: 'INCOMPLETE_MATCH',
      plan,
      message: 'Há faixas ausentes ou com dúvida na biblioteca local autorizada; a fila atual foi preservada.',
    };
  }

  // Revalida cada ocorrência contra a biblioteca ao vivo e autorização local
  const liveById = new Map(
    (Array.isArray(localLibrary) ? localLibrary : [])
      .filter((t) => t && t.recordingId)
      .map((t) => [t.recordingId, t]),
  );

  for (const entry of plan.entries) {
    const liveTrack = entry.matchedTrack ? liveById.get(entry.matchedTrack.recordingId) : null;
    if (!liveTrack || !authCheck(liveTrack)) {
      return {
        ok: false,
        code: 'LOCAL_PLAYBACK_UNAUTHORIZED',
        plan,
        message: 'Uma ou mais faixas não estão autorizadas localmente neste perfil; a fila atual foi preservada.',
      };
    }
  }

  // Revalida o escopo imediatamente antes de mutar a fila
  if (getCurrentScopeToken() !== expectedScopeToken) {
    return {
      ok: false,
      code: 'SCOPE_CHANGED',
      message: 'A conta ou o perfil mudou durante a confirmação; a fila atual foi preservada.',
    };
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

  if (Number.isFinite(currentPositionMs) && queueEngine.queue.length > 0 && !queueEngine.temporaryPlayback) {
    queueEngine.positionMs = Math.max(0, Math.round(currentPositionMs));
  }

  const hadPreviousQueue = queueEngine.queue.length > 0;
  const hadTemporary = Boolean(queueEngine.temporaryPlayback);
  const saveLabel = hadPreviousQueue && !hadTemporary
    ? (snapshotLabel || `Antes de "${plan.name}"`)
    : null;

  const nextItems = plan.entries.map((entry) => mapTrack(liveById.get(entry.matchedTrack.recordingId)));
  queueEngine.setQueue(nextItems, 0, { saveCurrentLabel: saveLabel });
  queueEngine.positionMs = 0;

  return {
    ok: true,
    code: null,
    name: plan.name,
    appliedCount: nextItems.length,
    currentIndex: queueEngine.currentIndex,
    positionMs: queueEngine.positionMs,
    previousSnapshotId: (hadPreviousQueue || hadTemporary) ? (queueEngine.savedSessions[0]?.snapshotId || null) : null,
    plan,
  };
}

/**
 * Detecta suporte real à Web Share API de arquivo no navegador (sem simular compartilhamento).
 */
export function canShareFriendSelectionFile({
  navigatorImpl = globalThis.navigator,
  FileCtor = globalThis.File,
} = {}) {
  if (!navigatorImpl || typeof navigatorImpl.share !== 'function' || typeof FileCtor !== 'function') {
    return false;
  }
  if (typeof navigatorImpl.canShare !== 'function') {
    return false;
  }
  try {
    const probe = new FileCtor(['{}'], `teste${FRIEND_SELECTION_EXT}`, { type: FRIEND_SELECTION_MIME });
    return Boolean(navigatorImpl.canShare({ files: [probe] }));
  } catch {
    return false;
  }
}

/**
 * Compartilha um arquivo `.ouvira.json` já confirmado usando a Web Share API nativa.
 */
export async function shareFriendSelectionFile(
  exported,
  {
    navigatorImpl = globalThis.navigator,
    FileCtor = globalThis.File,
  } = {},
) {
  if (!exported?.ok || !exported.json || !exported.fileName) {
    return {
      ok: false,
      cancelled: false,
      unsupported: false,
      message: 'Exporte e confirme a prévia antes de compartilhar o arquivo.',
    };
  }

  if (!navigatorImpl || typeof navigatorImpl.share !== 'function' || typeof FileCtor !== 'function') {
    return {
      ok: false,
      cancelled: false,
      unsupported: true,
      message: 'Este navegador não suporta compartilhar arquivos pela Web Share API. Use o download em .ouvira.json.',
    };
  }

  const file = new FileCtor([exported.json], exported.fileName, { type: FRIEND_SELECTION_MIME });
  if (typeof navigatorImpl.canShare === 'function') {
    let allowed = false;
    try {
      allowed = Boolean(navigatorImpl.canShare({ files: [file] }));
    } catch {
      allowed = false;
    }
    if (!allowed) {
      return {
        ok: false,
        cancelled: false,
        unsupported: true,
        message: 'Este navegador não permite compartilhar arquivos .ouvira.json pela Web Share API. Baixe o arquivo diretamente.',
      };
    }
  }

  try {
    await navigatorImpl.share({
      title: `Seleção Ouvira: ${exported.document?.name || exported.fileName}`,
      text: `Seleção de metadados do Ouvira (${exported.document?.items?.length || 0} faixa(s), sem áudio).`,
      files: [file],
    });
    return {
      ok: true,
      cancelled: false,
      unsupported: false,
      fileName: exported.fileName,
      message: `Arquivo "${exported.fileName}" compartilhado.`,
    };
  } catch (err) {
    if (err?.name === 'AbortError') {
      return {
        ok: false,
        cancelled: true,
        unsupported: false,
        message: 'Compartilhamento cancelado.',
      };
    }
    return {
      ok: false,
      cancelled: false,
      unsupported: err?.name === 'NotAllowedError' || err?.name === 'TypeError',
      message: 'Não foi possível compartilhar pela Web Share API. Você pode baixar o arquivo .ouvira.json normalmente.',
    };
  }
}
