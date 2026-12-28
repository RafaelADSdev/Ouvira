/**
 * Contrato puro da sincronização Ouvira 0.3.0 (docs/sync-v1.md e docs/contrato-0.2.4.md).
 * Compatível com Browser ESM e testes Node sem dependências externas.
 */

import { folded } from './logic.mjs';

export const WEB_VERSION = '0.5.0';
export const SYNC_MAX_ITEMS = 500;
export const SYNC_MAX_NAME_LEN = 80;
export const SYNC_MAX_META_LEN = 200;
export const SYNC_MAX_MS = 604_800_000;

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const ROOT_KEYS = Object.freeze(['kind', 'name', 'items', 'current', 'positionMs', 'shuffle', 'repeat']);
const ITEM_KEYS = Object.freeze(['id', 'title', 'artist', 'album', 'durationMs']);
const FORBIDDEN_CONFIG_KEYS = new Set([
  'serviceRoleKey',
  'service_role_key',
  'service_role',
  'supabaseServiceRoleKey',
  'secretKey',
  'secret_key',
  'jwtSecret',
  'jwt_secret',
]);

const EMAIL_RE = /[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}/i;
const URI_SCHEME_RE = /\b(?:https?|file|content|ftp|ftps|data|blob|javascript|mailto|smb|sftp):\/\//i;
const DATA_OR_MAIL_SCHEME_RE = /\b(?:data|blob|javascript|mailto):/i;
const WINDOWS_PATH_RE = /(?:^|[\s"'(\[])[a-z]:[\\/]|\\\\[a-z0-9._-]+\\[a-z0-9._$-]+/i;
const POSIX_PATH_RE = /(?:^|[\s"'(\[])\/(?:users|home|storage|sdcard|mnt|var|tmp|etc|opt|root|media|volumes)\//i;
const JWT_RE = /\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b/g;
const BEARER_RE = /\bBearer\s+[A-Za-z0-9._~+/-]+=*/gi;
const SECRET_KEY_RE = /\bsb_secret_[A-Za-z0-9._-]+\b/gi;
const QUERY_SECRET_RE = /([?&#](?:access_token|refresh_token|id_token|token|apikey|code|code_verifier)=)[^&#\s]+/gi;
const JSON_SECRET_RE = /("(?:access_token|refresh_token|id_token|code_verifier|password|apikey|authorization)"\s*:\s*")[^"]*(")/gi;

export function isUuid(value) {
  return typeof value === 'string' && UUID_RE.test(value);
}

export function generateUuid(cryptoImpl = globalThis.crypto) {
  if (cryptoImpl && typeof cryptoImpl.randomUUID === 'function') {
    return cryptoImpl.randomUUID();
  }
  if (!cryptoImpl || typeof cryptoImpl.getRandomValues !== 'function') {
    throw new Error('Gerador criptográfico indisponível para criar UUID.');
  }
  const bytes = new Uint8Array(16);
  cryptoImpl.getRandomValues(bytes);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = [...bytes].map((b) => b.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export function redactSecrets(input) {
  let text = String(input ?? '');
  text = text.replace(BEARER_RE, 'Bearer [redigido]');
  text = text.replace(JWT_RE, '[jwt-redigido]');
  text = text.replace(SECRET_KEY_RE, '[chave-redigida]');
  text = text.replace(QUERY_SECRET_RE, '$1[redigido]');
  text = text.replace(JSON_SECRET_RE, '$1[redigido]$2');
  return text;
}

function decodeBase64UrlToString(segment) {
  const padded = segment.replace(/-/g, '+').replace(/_/g, '/')
    + '='.repeat((4 - (segment.length % 4)) % 4);
  if (typeof Buffer !== 'undefined') {
    return Buffer.from(padded, 'base64').toString('utf8');
  }
  if (typeof atob === 'function') {
    const bin = atob(padded);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i += 1) bytes[i] = bin.charCodeAt(i);
    return new TextDecoder().decode(bytes);
  }
  return '';
}

const PRIVILEGED_JWT_ROLES = new Set([
  'service_role',
  'supabase_admin',
  'postgres',
  'authenticator',
  'supabase_auth_admin',
]);

export function decodeJwtPayload(token) {
  if (typeof token !== 'string') return null;
  const trimmed = token.trim();
  const parts = trimmed.split('.');
  if (parts.length !== 3 || !parts[0].startsWith('eyJ') || !parts[1]) {
    return null;
  }
  try {
    const parsed = JSON.parse(decodeBase64UrlToString(parts[1]));
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

export function classifySupabasePublicKey(key) {
  if (typeof key !== 'string') {
    return { valid: false, kind: 'invalid', forbidden: false, role: '', exp: null };
  }
  const trimmed = key.trim();
  if (!trimmed || /\s/.test(trimmed) || trimmed.length < 16) {
    return { valid: false, kind: 'invalid', forbidden: false, role: '', exp: null };
  }
  if (/^sb_secret_/i.test(trimmed)) {
    return { valid: false, kind: 'secret', forbidden: true, role: 'service_role', exp: null };
  }
  const parts = trimmed.split('.');
  if (parts.length === 3 && parts[0].startsWith('eyJ')) {
    const payload = decodeJwtPayload(trimmed);
    if (!payload) {
      return { valid: false, kind: 'invalid_jwt', forbidden: false, role: '', exp: null };
    }
    const role = String(payload.role || '').trim().toLowerCase();
    const exp = Number.isFinite(Number(payload.exp)) && Number(payload.exp) > 0
      ? Number(payload.exp) * 1000
      : null;
    if (PRIVILEGED_JWT_ROLES.has(role)) {
      return { valid: false, kind: 'service_role_jwt', forbidden: true, role, exp };
    }
    if (role === 'authenticated') {
      return { valid: false, kind: 'user_jwt', forbidden: false, role, exp };
    }
    if (role === 'anon') {
      return { valid: true, kind: 'anon_jwt', forbidden: false, role: 'anon', exp };
    }
    return { valid: true, kind: 'jwt', forbidden: false, role, exp };
  }
  if (/^sb_publishable_/i.test(trimmed)) {
    return { valid: true, kind: 'publishable', forbidden: false, role: 'anon', exp: null };
  }
  return { valid: true, kind: 'opaque', forbidden: false, role: '', exp: null };
}

export function isLikelyServiceRoleKey(key) {
  return classifySupabasePublicKey(key).forbidden;
}

export function parseGoTrueSettings(payload) {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return {
      ok: false,
      error: 'Resposta inesperada de /auth/v1/settings: objeto JSON esperado.',
    };
  }
  if (typeof payload.disable_signup !== 'boolean') {
    return {
      ok: false,
      error: 'Resposta de /auth/v1/settings sem campo booleano "disable_signup".',
    };
  }
  if (!payload.external || typeof payload.external !== 'object' || Array.isArray(payload.external)) {
    return {
      ok: false,
      error: 'Resposta de /auth/v1/settings sem bloco "external" válido.',
    };
  }

  const ext = payload.external;
  return {
    ok: true,
    settings: {
      disableSignup: payload.disable_signup === true,
      signupAllowed: payload.disable_signup === false,
      external: {
        email: ext.email !== false,
        google: ext.google === true,
        azure: ext.azure === true,
      },
      mailerAutoconfirm: typeof payload.mailer_autoconfirm === 'boolean' ? payload.mailer_autoconfirm : null,
    },
  };
}

export function computeEffectiveAuthCapabilities(config, serverSettings = null) {
  const enabled = Boolean(config?.enabled);
  const local = config?.providers || { email: false, google: false, azure: false };
  const checked = Boolean(serverSettings && typeof serverSettings === 'object');
  const serverEmailEnabled = !checked || serverSettings.external?.email !== false;

  return {
    serverChecked: checked,
    canSignInEmail: Boolean(enabled && local.email && serverEmailEnabled),
    canSignUp: Boolean(
      enabled
      && checked
      && local.email
      && serverSettings.disableSignup === false
      && serverSettings.external?.email !== false,
    ),
    canGoogle: Boolean(enabled && checked && local.google && serverSettings.external?.google === true),
    canMicrosoft: Boolean(enabled && checked && local.azure && serverSettings.external?.azure === true),
    canApple: false,
  };
}

export function validateSyncConfig(raw, { allowHttpLoopback = false } = {}) {
  const disabledBase = {
    enabled: false,
    supabaseUrl: '',
    supabaseAnonKey: '',
    keyKind: null,
    keyExp: null,
    redirectUrl: '',
    providers: { email: false, google: false, azure: false },
  };

  if (raw == null) {
    return { ...disabledBase, reason: 'not_configured', message: 'Sincronização desativada (modo visitante offline).' };
  }
  if (typeof raw !== 'object' || Array.isArray(raw)) {
    return { ...disabledBase, reason: 'invalid_config', error: 'Arquivo de configuração inválido.' };
  }

  for (const key of Object.keys(raw)) {
    if (FORBIDDEN_CONFIG_KEYS.has(key)) {
      return {
        ...disabledBase,
        reason: 'forbidden_secret',
        error: 'Configuração recusada: chave privilegiada (service_role/secret) não é permitida no cliente.',
      };
    }
  }

  const rawUrl = typeof raw.supabaseUrl === 'string' ? raw.supabaseUrl.trim() : '';
  const rawAnon = typeof raw.supabaseAnonKey === 'string' ? raw.supabaseAnonKey.trim() : '';
  const rawRedirect = typeof raw.redirectUrl === 'string' ? raw.redirectUrl.trim() : '';

  if (!rawUrl && !rawAnon) {
    return {
      ...disabledBase,
      reason: 'not_configured',
      message: 'Nenhum servidor de testes configurado. O Ouvira Web segue 100% local como visitante.',
    };
  }
  if (!rawUrl || !rawAnon) {
    return {
      ...disabledBase,
      reason: 'incomplete_config',
      error: 'Configuração incompleta: informe endereço HTTPS e chave pública (anon) no arquivo local.',
    };
  }

  let parsedUrl;
  try {
    parsedUrl = new URL(rawUrl);
  } catch {
    return { ...disabledBase, reason: 'invalid_url', error: 'Endereço Supabase inválido na configuração local.' };
  }

  const isLoopback = parsedUrl.hostname === '127.0.0.1' || parsedUrl.hostname === 'localhost' || parsedUrl.hostname === '[::1]';
  const protocolOk = parsedUrl.protocol === 'https:' || (allowHttpLoopback && parsedUrl.protocol === 'http:' && isLoopback);
  if (!protocolOk) {
    return {
      ...disabledBase,
      reason: 'insecure_url',
      error: 'O endereço da sincronização deve usar HTTPS.',
    };
  }
  if (parsedUrl.username || parsedUrl.password || parsedUrl.search || parsedUrl.hash) {
    return {
      ...disabledBase,
      reason: 'invalid_url',
      error: 'O endereço Supabase não pode conter credenciais, parâmetros ou fragmentos.',
    };
  }

  const keyInfo = classifySupabasePublicKey(rawAnon);
  if (keyInfo.forbidden) {
    return {
      ...disabledBase,
      reason: 'forbidden_service_role',
      error: 'Chave service_role/secreta bloqueada. Use somente a chave pública (anon/publishable).',
    };
  }
  if (!keyInfo.valid) {
    const detail = keyInfo.kind === 'user_jwt'
      ? 'Chave de sessão de usuário (authenticated) não pode ser usada como chave pública (anon).'
      : 'Chave pública (anon) inválida na configuração local.';
    return {
      ...disabledBase,
      reason: 'invalid_key',
      error: detail,
    };
  }

  let normalizedRedirect = '';
  if (rawRedirect) {
    try {
      const rUrl = new URL(rawRedirect);
      const rLoopback = rUrl.hostname === '127.0.0.1' || rUrl.hostname === 'localhost' || rUrl.hostname === '[::1]';
      const rProtoOk = rUrl.protocol === 'https:' || (rUrl.protocol === 'http:' && rLoopback);
      if (!rProtoOk || rUrl.username || rUrl.password || rUrl.search || rUrl.hash) {
        return {
          ...disabledBase,
          reason: 'invalid_redirect',
          error: 'URL de retorno PKCE inválida na configuração local.',
        };
      }
      normalizedRedirect = `${rUrl.origin}${rUrl.pathname}`;
    } catch {
      return {
        ...disabledBase,
        reason: 'invalid_redirect',
        error: 'URL de retorno PKCE malformada na configuração local.',
      };
    }
  }

  const rawProviders = raw.providers && typeof raw.providers === 'object' ? raw.providers : {};
  const providers = {
    email: rawProviders.email !== false,
    google: rawProviders.google !== false,
    azure: rawProviders.azure !== false,
  };
  // Apple permanece oculta conforme docs/sync-v1.md.

  const cleanBase = `${parsedUrl.origin}${parsedUrl.pathname}`.replace(/\/+$/, '');
  return {
    enabled: true,
    reason: 'configured',
    supabaseUrl: cleanBase,
    supabaseAnonKey: rawAnon,
    keyKind: keyInfo.kind,
    keyExp: keyInfo.exp,
    redirectUrl: normalizedRedirect,
    providers,
  };
}

export function containsForbiddenSyncData(value) {
  const text = String(value ?? '');
  if (!text) return false;
  if (EMAIL_RE.test(text)) return true;
  if (URI_SCHEME_RE.test(text) || DATA_OR_MAIL_SCHEME_RE.test(text)) return true;
  if (WINDOWS_PATH_RE.test(text) || POSIX_PATH_RE.test(text)) return true;
  if (JWT_RE.test(text)) {
    JWT_RE.lastIndex = 0;
    return true;
  }
  if (BEARER_RE.test(text)) {
    BEARER_RE.lastIndex = 0;
    return true;
  }
  if (SECRET_KEY_RE.test(text)) {
    SECRET_KEY_RE.lastIndex = 0;
    return true;
  }
  return false;
}

export function repeatToMedia3(mode) {
  if (mode === 'one' || mode === 1) return 1;
  if (mode === 'all' || mode === 2) return 2;
  return 0;
}

export function repeatFromMedia3(code) {
  if (code === 1 || code === 'one') return 'one';
  if (code === 2 || code === 'all') return 'all';
  return 'off';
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

export function validateQueueDocument(body) {
  const errors = [];
  if (!body || typeof body !== 'object' || Array.isArray(body)) {
    return { ok: false, errors: ['Documento de fila inválido: objeto JSON esperado.'] };
  }

  const keys = Object.keys(body);
  const extraRoot = keys.filter((k) => !ROOT_KEYS.includes(k));
  const missingRoot = ROOT_KEYS.filter((k) => !(k in body));
  if (extraRoot.length) {
    errors.push(`Campos extras proibidos na fila: ${extraRoot.join(', ')}.`);
  }
  if (missingRoot.length) {
    errors.push(`Campos obrigatórios ausentes na fila: ${missingRoot.join(', ')}.`);
  }

  if (body.kind !== 'queue') {
    errors.push('Campo "kind" deve ser exatamente "queue".');
  }

  if (typeof body.name !== 'string') {
    errors.push('Nome da fila deve ser texto.');
  } else {
    const trimmedName = body.name.trim();
    if (trimmedName.length < 1 || trimmedName.length > SYNC_MAX_NAME_LEN) {
      errors.push(`Nome da fila deve ter entre 1 e ${SYNC_MAX_NAME_LEN} caracteres.`);
    }
    if (containsForbiddenSyncData(trimmedName)) {
      errors.push('Nome da fila contém e-mail, URI, caminho local ou segredo proibido.');
    }
  }

  const normalizedItems = [];
  if (!Array.isArray(body.items)) {
    errors.push('Campo "items" deve ser uma lista.');
  } else if (body.items.length < 1 || body.items.length > SYNC_MAX_ITEMS) {
    errors.push(`A fila deve ter entre 1 e ${SYNC_MAX_ITEMS} ocorrências.`);
  } else {
    const seenIds = new Set();
    for (let i = 0; i < body.items.length; i += 1) {
      const item = body.items[i];
      if (!item || typeof item !== 'object' || Array.isArray(item)) {
        errors.push(`Item #${i + 1} inválido.`);
        continue;
      }
      if (!hasExactKeys(item, ITEM_KEYS)) {
        const extra = Object.keys(item).filter((k) => !ITEM_KEYS.includes(k));
        const missing = ITEM_KEYS.filter((k) => !(k in item));
        if (extra.length) errors.push(`Item #${i + 1} contém campos extras proibidos: ${extra.join(', ')}.`);
        if (missing.length) errors.push(`Item #${i + 1} sem campos obrigatórios: ${missing.join(', ')}.`);
      }

      if (!isUuid(item.id)) {
        errors.push(`Item #${i + 1} precisa de UUID válido em "id".`);
      } else if (seenIds.has(item.id.toLowerCase())) {
        errors.push(`UUID duplicado na ocorrência #${i + 1}.`);
      } else {
        seenIds.add(item.id.toLowerCase());
      }

      if (typeof item.title !== 'string' || item.title.trim().length < 1 || item.title.trim().length > SYNC_MAX_META_LEN) {
        errors.push(`Item #${i + 1}: título obrigatório com até ${SYNC_MAX_META_LEN} caracteres.`);
      } else if (containsForbiddenSyncData(item.title)) {
        errors.push(`Item #${i + 1}: título contém dado proibido (e-mail, URI, caminho local ou token).`);
      }

      if (typeof item.artist !== 'string' || item.artist.length > SYNC_MAX_META_LEN) {
        errors.push(`Item #${i + 1}: artista deve ser texto com até ${SYNC_MAX_META_LEN} caracteres.`);
      } else if (containsForbiddenSyncData(item.artist)) {
        errors.push(`Item #${i + 1}: artista contém dado proibido (e-mail, URI, caminho local ou token).`);
      }

      if (typeof item.album !== 'string' || item.album.length > SYNC_MAX_META_LEN) {
        errors.push(`Item #${i + 1}: álbum deve ser texto com até ${SYNC_MAX_META_LEN} caracteres.`);
      } else if (containsForbiddenSyncData(item.album)) {
        errors.push(`Item #${i + 1}: álbum contém dado proibido (e-mail, URI, caminho local ou token).`);
      }

      if (!Number.isInteger(item.durationMs) || item.durationMs < 0 || item.durationMs > SYNC_MAX_MS) {
        errors.push(`Item #${i + 1}: durationMs deve ser inteiro entre 0 e ${SYNC_MAX_MS}.`);
      }

      if (errors.length === 0) {
        normalizedItems.push({
          id: item.id,
          title: item.title.trim(),
          artist: item.artist.trim(),
          album: item.album.trim(),
          durationMs: item.durationMs,
        });
      }
    }
  }

  const itemCount = Array.isArray(body.items) ? body.items.length : 0;
  if (!Number.isInteger(body.current) || body.current < 0 || body.current >= itemCount) {
    errors.push('Índice "current" fora dos limites da fila.');
  }
  if (!Number.isInteger(body.positionMs) || body.positionMs < 0 || body.positionMs > SYNC_MAX_MS) {
    errors.push(`Campo "positionMs" deve ser inteiro entre 0 e ${SYNC_MAX_MS}.`);
  }
  if (typeof body.shuffle !== 'boolean') {
    errors.push('Campo "shuffle" deve ser booleano.');
  }
  if (!Number.isInteger(body.repeat) || ![0, 1, 2].includes(body.repeat)) {
    errors.push('Campo "repeat" deve ser 0, 1 ou 2 (Media3).');
  }

  if (errors.length > 0) {
    return { ok: false, errors };
  }

  return {
    ok: true,
    document: {
      kind: 'queue',
      name: body.name.trim(),
      items: normalizedItems,
      current: body.current,
      positionMs: body.positionMs,
      shuffle: body.shuffle,
      repeat: body.repeat,
    },
  };
}

function cleanMetadataField(raw, maxLen) {
  return String(raw ?? '').replace(/\s+/g, ' ').trim().slice(0, maxLen);
}

/**
 * Converte a fila local do QueueEngine para o formato exato de body em docs/sync-v1.md.
 * Nunca inclui recordingId, sourceRefId, caminhos locais, tokens ou campos extras.
 */
export function buildQueueDocumentFromEngine(
  queueEngine,
  { name = 'Fila Web', positionMs = null, cryptoImpl = globalThis.crypto } = {},
) {
  const queue = Array.isArray(queueEngine?.queue) ? queueEngine.queue : [];
  if (queue.length === 0) {
    return { ok: false, errors: ['A fila atual está vazia. Adicione músicas antes de enviar.'] };
  }
  if (queue.length > SYNC_MAX_ITEMS) {
    return { ok: false, errors: [`A fila atual tem ${queue.length} faixas; o limite é ${SYNC_MAX_ITEMS}.`] };
  }

  const usedIds = new Set();
  const items = queue.map((entry) => {
    let occUuid = isUuid(entry.occurrenceId) ? entry.occurrenceId : (isUuid(entry.syncOccurrenceId) ? entry.syncOccurrenceId : null);
    if (!occUuid || usedIds.has(occUuid.toLowerCase())) {
      occUuid = generateUuid(cryptoImpl);
    }
    usedIds.add(occUuid.toLowerCase());

    const rawDuration = Number(entry.durationMs);
    const durationMs = Number.isFinite(rawDuration)
      ? Math.max(0, Math.min(SYNC_MAX_MS, Math.round(rawDuration)))
      : 0;

    return {
      id: occUuid,
      title: cleanMetadataField(entry.title, SYNC_MAX_META_LEN),
      artist: cleanMetadataField(entry.artist, SYNC_MAX_META_LEN),
      album: cleanMetadataField(entry.album, SYNC_MAX_META_LEN),
      durationMs,
    };
  });

  const currentIdx = Number.isInteger(queueEngine.currentIndex) && queueEngine.currentIndex >= 0 && queueEngine.currentIndex < items.length
    ? queueEngine.currentIndex
    : 0;
  const rawPos = positionMs != null ? Number(positionMs) : Number(queueEngine.positionMs);
  const safePos = Number.isFinite(rawPos)
    ? Math.max(0, Math.min(SYNC_MAX_MS, Math.round(rawPos)))
    : 0;

  const candidate = {
    kind: 'queue',
    name: cleanMetadataField(name, SYNC_MAX_NAME_LEN),
    items,
    current: currentIdx,
    positionMs: safePos,
    shuffle: Boolean(queueEngine.shuffle),
    repeat: repeatToMedia3(queueEngine.repeat),
  };

  return validateQueueDocument(candidate);
}

export function canonicalJson(value) {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return `[${value.map((item) => canonicalJson(item)).join(',')}]`;
  }
  const keys = Object.keys(value).sort();
  return `{${keys.map((k) => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(',')}}`;
}

export function stablePayloadDigest(value) {
  const raw = canonicalJson(value);
  let h1 = 0xdeadbeef ^ raw.length;
  let h2 = 0x41c6ce57 ^ raw.length;
  for (let i = 0; i < raw.length; i += 1) {
    const ch = raw.charCodeAt(i);
    h1 = Math.imul(h1 ^ ch, 2654435761);
    h2 = Math.imul(h2 ^ ch, 1597334677);
  }
  h1 = Math.imul(h1 ^ (h1 >>> 16), 2246822507) ^ Math.imul(h2 ^ (h2 >>> 13), 3266489909);
  h2 = Math.imul(h2 ^ (h2 >>> 16), 2246822507) ^ Math.imul(h1 ^ (h1 >>> 13), 3266489909);
  return `${(h2 >>> 0).toString(16).padStart(8, '0')}${(h1 >>> 0).toString(16).padStart(8, '0')}:${raw.length}`;
}

function isUnknownArtist(normArtist) {
  return !normArtist || normArtist === 'artista desconhecido' || normArtist === 'unknown artist';
}

function durationCompatible(aMs, bMs, toleranceMs = 5000) {
  const a = Number(aMs) || 0;
  const b = Number(bMs) || 0;
  if (a <= 0 || b <= 0) return true;
  return Math.abs(a - b) <= toleranceMs;
}

export function matchSingleItem(remoteItem, availableTracks, manualRecordingId = null) {
  if (manualRecordingId) {
    const manual = availableTracks.find((t) => t.recordingId === manualRecordingId);
    if (manual) {
      return {
        status: 'matched',
        matchKind: 'manual',
        remoteItem,
        matchedTrack: manual,
        candidates: [manual],
        reason: 'Confirmada manualmente na biblioteca local.',
      };
    }
  }

  const rTitle = folded(remoteItem.title);
  const rArtist = folded(remoteItem.artist);
  const rAlbum = folded(remoteItem.album);

  const byTitle = availableTracks.filter((t) => folded(t.title) === rTitle);
  if (byTitle.length === 0) {
    return {
      status: 'missing',
      matchKind: 'none',
      remoteItem,
      matchedTrack: null,
      candidates: [],
      reason: 'Não encontrada na biblioteca local (indisponível).',
    };
  }

  // Tier 1: título + artista + álbum + duração compatível
  const tier1 = byTitle.filter((t) => {
    const artistOk = !rArtist || folded(t.artist) === rArtist;
    const albumOk = !rAlbum || folded(t.album) === rAlbum;
    return artistOk && albumOk && durationCompatible(remoteItem.durationMs, t.durationMs, 3500);
  });

  // Tier 2: título + artista + duração compatível (ignora diferença de pasta/álbum entre dispositivos)
  const tier2 = !isUnknownArtist(rArtist)
    ? byTitle.filter((t) => folded(t.artist) === rArtist && durationCompatible(remoteItem.durationMs, t.durationMs, 5000))
    : [];

  // Tier 3: título + artista ausente/desconhecido em um dos lados + duração compatível
  const tier3 = byTitle.filter((t) => {
    const tArtist = folded(t.artist);
    const artistRelaxed = isUnknownArtist(rArtist) || isUnknownArtist(tArtist);
    return artistRelaxed && durationCompatible(remoteItem.durationMs, t.durationMs, 5000);
  });

  let pool = [];
  let matchKind = 'exact';
  if (tier1.length > 0) {
    pool = tier1;
    matchKind = 'exact';
  } else if (tier2.length > 0) {
    pool = tier2;
    matchKind = 'title_artist';
  } else if (tier3.length > 0) {
    pool = tier3;
    matchKind = 'title_only';
  } else {
    // Há faixas com mesmo título, mas artista ou duração incompatíveis -> não substituir silenciosamente!
    return {
      status: 'missing',
      matchKind: 'incompatible',
      remoteItem,
      matchedTrack: null,
      candidates: [],
      reason: 'Nenhuma faixa local compatível em artista/duração (não substituída).',
    };
  }

  if (pool.length === 1) {
    return {
      status: 'matched',
      matchKind,
      remoteItem,
      matchedTrack: pool[0],
      candidates: pool,
      reason: matchKind === 'exact'
        ? 'Correspondência exata na biblioteca local.'
        : matchKind === 'title_artist'
          ? 'Correspondência por título e artista.'
          : 'Correspondência única por título.',
    };
  }

  // Se houver múltiplos candidatos, verifica se a duração desempata com folga
  if (remoteItem.durationMs > 0) {
    const ranked = pool
      .filter((t) => Number(t.durationMs) > 0)
      .map((t) => ({ track: t, diff: Math.abs(t.durationMs - remoteItem.durationMs) }))
      .sort((a, b) => a.diff - b.diff);
    if (ranked.length >= 2 && ranked[0].diff <= 1500 && ranked[1].diff >= 5000) {
      return {
        status: 'matched',
        matchKind: `${matchKind}_duration`,
        remoteItem,
        matchedTrack: ranked[0].track,
        candidates: [ranked[0].track],
        reason: 'Correspondência desempatada pela duração.',
      };
    }
  }

  return {
    status: 'ambiguous',
    matchKind: 'ambiguous',
    remoteItem,
    matchedTrack: null,
    candidates: pool,
    reason: `Encontradas ${pool.length} faixas parecidas. Escolha manualmente antes de confirmar.`,
  };
}

/**
 * Planeja a recuperação de uma fila sincronizada contra a biblioteca local sem alterar a fila atual.
 * Preserva ordem e repetições (A, B, A). Dúvidas ou ausências impedem substituição automática.
 */
export function planQueueRecovery(remoteDoc, localLibrary, { resolutions = {} } = {}) {
  if (!remoteDoc || remoteDoc.deleted || !remoteDoc.body) {
    return {
      ok: false,
      error: 'Documento remoto indisponível ou removido.',
      canApply: false,
      entries: [],
      totalCount: 0,
      matchedCount: 0,
      ambiguousCount: 0,
      missingCount: 0,
    };
  }

  const check = validateQueueDocument(remoteDoc.body);
  if (!check.ok) {
    return {
      ok: false,
      error: check.errors[0] || 'Documento de fila inválido.',
      canApply: false,
      entries: [],
      totalCount: 0,
      matchedCount: 0,
      ambiguousCount: 0,
      missingCount: 0,
    };
  }

  const body = check.document;
  const availableTracks = (Array.isArray(localLibrary) ? localLibrary : []).filter(
    (t) => t && t.available !== false,
  );

  const entries = body.items.map((remoteItem, index) => {
    const manualId = resolutions?.[remoteItem.id] || null;
    const result = matchSingleItem(remoteItem, availableTracks, manualId);
    return {
      index,
      remoteItemId: remoteItem.id,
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
    documentId: remoteDoc.id,
    version: remoteDoc.version,
    seq: remoteDoc.seq,
    name: body.name,
    body,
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
 * Aplica uma recuperação pré-visualizada SOMENTE com confirmação explícita e correspondência completa.
 * Nunca substitui faixas indisponíveis nem apaga a fila atual quando há dúvidas ou ausências.
 */
export function applyConfirmedQueueRecovery(
  queueEngine,
  recoveryPlan,
  { confirmed = false, trackToQueueItem = null, snapshotLabel = null } = {},
) {
  if (!confirmed) {
    return {
      ok: false,
      code: 'CONFIRMATION_REQUIRED',
      message: 'Confirmação explícita obrigatória antes de substituir a fila atual.',
    };
  }
  if (!recoveryPlan || !recoveryPlan.ok || !recoveryPlan.canApply) {
    return {
      ok: false,
      code: 'INCOMPLETE_MATCH',
      message: 'Há faixas indisponíveis ou com dúvida; a fila atual foi preservada sem alterações.',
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

  const nextItems = recoveryPlan.entries.map((entry) => ({
    ...mapTrack(entry.matchedTrack),
    occurrenceId: entry.remoteItemId,
    syncOccurrenceId: entry.remoteItemId,
  }));

  const saveLabel = queueEngine.queue.length > 0
    ? (snapshotLabel || `Antes de recuperar "${recoveryPlan.name}"`)
    : null;

  queueEngine.setQueue(nextItems, recoveryPlan.body.current, { saveCurrentLabel: saveLabel });
  queueEngine.positionMs = recoveryPlan.body.positionMs;
  queueEngine.setShuffle(recoveryPlan.body.shuffle);
  queueEngine.setRepeat(repeatFromMedia3(recoveryPlan.body.repeat));

  return {
    ok: true,
    appliedCount: nextItems.length,
    currentIndex: queueEngine.currentIndex,
    positionMs: queueEngine.positionMs,
    shuffle: queueEngine.shuffle,
    repeat: queueEngine.repeat,
  };
}
