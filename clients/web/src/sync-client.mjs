/**
 * Cliente Supabase Auth (GoTrue v2: convidado e-mail/senha + Google/Microsoft PKCE)
 * e RPC de sincronização do Ouvira 0.2.4 seguindo docs/sync-v1.md e docs/contrato-0.2.4.md.
 *
 * Higiene de segurança:
 * - Sem chave service_role; apenas chave pública (anon JWT / publishable) via configuração confiável local.
 * - Diagnóstico manual via GET /auth/v1/settings com apikey, sem redirecionamentos e com timeout.
 * - Tokens ficam somente em memória e opcionalmente em sessionStorage da aba ativa;
 *   NUNCA em localStorage, arquivos, logs, URLs ou respostas públicas.
 * - Logout limpa tokens, verificadores PKCE e estado da conta imediatamente.
 */

import {
  computeEffectiveAuthCapabilities,
  decodeJwtPayload,
  generateUuid,
  isUuid,
  parseGoTrueSettings,
  redactSecrets,
  stablePayloadDigest,
  validateQueueDocument,
  validateSyncConfig,
} from './sync-contract.mjs';

const AUTH_STORAGE_KEY = 'ouvira.web.sync.auth.v1';
const PKCE_STORAGE_KEY = 'ouvira.web.sync.pkce.v1';
const STATE_STORAGE_KEY = 'ouvira.web.sync.state.v1';
const PKCE_TTL_MS = 15 * 60 * 1000;
const ALLOWED_OAUTH_PROVIDERS = new Set(['google', 'azure']);

export const DEFAULT_DIAGNOSTIC_TIMEOUT_MS = 8000;
export const DEFAULT_REQUEST_TIMEOUT_MS = 15000;

function createBrowserSessionAdapter() {
  try {
    if (typeof window !== 'undefined' && window.sessionStorage) {
      window.sessionStorage.getItem('__ouvira_probe__');
      return {
        getItem: (k) => window.sessionStorage.getItem(k),
        setItem: (k, v) => window.sessionStorage.setItem(k, v),
        removeItem: (k) => window.sessionStorage.removeItem(k),
      };
    }
  } catch {
    // Fallback em memória se sessionStorage estiver bloqueado
  }
  return createMemoryStorage();
}

export function createMemoryStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    keys: () => [...map.keys()],
  };
}

function toBase64Url(bytes) {
  if (typeof Buffer !== 'undefined') {
    return Buffer.from(bytes)
      .toString('base64')
      .replace(/\+/g, '-')
      .replace(/\//g, '_')
      .replace(/=+$/, '');
  }
  let bin = '';
  for (let i = 0; i < bytes.length; i += 1) {
    bin += String.fromCharCode(bytes[i]);
  }
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export async function createPkcePair(cryptoImpl = globalThis.crypto) {
  if (!cryptoImpl?.getRandomValues || !cryptoImpl?.subtle?.digest) {
    throw new Error('Web Crypto API indisponível para autenticação PKCE.');
  }
  const randomBytes = new Uint8Array(48);
  cryptoImpl.getRandomValues(randomBytes);
  const codeVerifier = toBase64Url(randomBytes);
  const encoded = new TextEncoder().encode(codeVerifier);
  const digest = await cryptoImpl.subtle.digest('SHA-256', encoded);
  const codeChallenge = toBase64Url(new Uint8Array(digest));
  return { codeVerifier, codeChallenge, method: 's256' };
}

function safeJsonParse(raw, fallback = null) {
  try {
    return raw ? JSON.parse(raw) : fallback;
  } catch {
    return fallback;
  }
}

function createEmptySyncState() {
  return {
    profiles: [],
    activeProfile: null,      // { id, name }
    activeDeviceId: null,     // UUID do vínculo atual
    activeDeviceLabel: '',
    revokedDeviceIds: [],     // UUIDs revogados (nunca reativar)
    devices: [],              // [{ id, label, revoked }]
    cursor: 0,                // cursor monotônico avançado APENAS pelo pull
    documents: {},            // docId -> { id, version, seq, deleted, body }
    outbox: [],               // operações pendentes/falhas com p_op fixo
    conflicts: {},            // docId -> { docId, localOp, remoteDocument, detectedAt }
    lastPullAt: null,
  };
}

const GOTRUE_ERROR_MESSAGES_PT = Object.freeze({
  invalid_credentials: 'E-mail ou senha inválidos.',
  invalid_grant: 'Credenciais inválidas ou sessão expirada.',
  email_not_confirmed: 'E-mail ainda não confirmado no servidor.',
  signup_disabled: 'Cadastro de novas contas está desativado neste servidor privado.',
  user_already_exists: 'Já existe uma conta cadastrada com este e-mail.',
  email_exists: 'Já existe uma conta cadastrada com este e-mail.',
  weak_password: 'A senha não atende aos requisitos mínimos do servidor.',
  provider_disabled: 'Este provedor de login está desativado no servidor.',
  oauth_provider_not_supported: 'Este provedor OAuth não é suportado pelo servidor.',
  refresh_token_not_found: 'Sessão expirada ou revogada. Entre novamente na sua conta.',
  refresh_token_already_used: 'Sessão encerrada por rotação de token. Entre novamente na sua conta.',
  session_not_found: 'Sessão não encontrada no servidor. Entre novamente na sua conta.',
  session_expired: 'Sessão expirada no servidor. Entre novamente na sua conta.',
  bad_jwt: 'Sessão inválida ou expirada. Entre novamente na sua conta.',
  user_banned: 'Esta conta está bloqueada no servidor.',
  over_request_rate_limit: 'Muitas tentativas em sequência. Aguarde um momento antes de tentar novamente.',
  over_email_send_rate_limit: 'Limite de envio de e-mails atingido. Aguarde um momento.',
});

const SESSION_INVALID_ERROR_CODES = new Set([
  'session_not_found',
  'session_expired',
  'bad_jwt',
  'invalid_jwt',
  'user_not_found',
]);

function extractGoTrueErrorCode(payload) {
  if (!payload || typeof payload !== 'object') return '';
  return String(payload.error_code || payload.error || '').trim().toLowerCase();
}

function extractSafeErrorMessage(payload, status) {
  const errCode = extractGoTrueErrorCode(payload);
  const raw = payload?.msg
    || payload?.error_description
    || payload?.message
    || payload?.error
    || '';
  const rawLower = String(raw).trim().toLowerCase();

  if (errCode && GOTRUE_ERROR_MESSAGES_PT[errCode]) {
    return GOTRUE_ERROR_MESSAGES_PT[errCode];
  }
  if (rawLower === 'invalid login credentials') {
    return GOTRUE_ERROR_MESSAGES_PT.invalid_credentials;
  }
  if (rawLower === 'email not confirmed') {
    return GOTRUE_ERROR_MESSAGES_PT.email_not_confirmed;
  }
  if (rawLower.includes('signups not allowed') || rawLower.includes('signup is disabled')) {
    return GOTRUE_ERROR_MESSAGES_PT.signup_disabled;
  }
  if (status === 429) {
    return GOTRUE_ERROR_MESSAGES_PT.over_request_rate_limit;
  }

  const fallback = raw || (status ? `Erro HTTP ${status}` : 'Falha de comunicação com o servidor.');
  return redactSecrets(String(fallback));
}

function isRevokedDeviceError(status, message, pgCode = '') {
  const lower = String(message || '').toLowerCase();
  const code = String(pgCode || '').trim();
  if ((status === 403 || status === 400 || status === 409) && (lower.includes('revok') || lower.includes('revog'))) {
    return true;
  }
  if (status === 403 && (lower.includes('aparelho sem acesso') || (code === '42501' && lower.includes('aparelho')))) {
    return true;
  }
  return false;
}

function isSessionInvalidResponse(status, payload) {
  if (status === 401) return true;
  if (status === 403) {
    const code = extractGoTrueErrorCode(payload);
    if (SESSION_INVALID_ERROR_CODES.has(code)) return true;
    const msg = String(payload?.msg || payload?.message || '').toLowerCase();
    if (msg.includes('session') && (msg.includes('not exist') || msg.includes('not found') || msg.includes('expired'))) {
      return true;
    }
  }
  return false;
}

function isRedirectResponse(res) {
  if (!res) return false;
  if (res.redirected === true || res.type === 'opaqueredirect') return true;
  return typeof res.status === 'number' && res.status >= 300 && res.status < 400;
}

function isRedirectError(err) {
  const msg = String(err?.message || err?.cause?.message || '').toLowerCase();
  return msg.includes('redirect');
}

function isTransientHttpStatus(status) {
  return status === 0 || status === 408 || status === 429 || (status >= 500 && status <= 599);
}

export class SyncHttpError extends Error {
  constructor(message, { status = 0, code = 'SYNC_ERROR', transient = false, serverCode = '' } = {}) {
    super(redactSecrets(message));
    this.name = 'SyncHttpError';
    this.status = status;
    this.code = code;
    this.transient = transient;
    this.serverCode = serverCode;
  }
}

export async function loadTrustedSyncConfig(
  { url = '/sync-config.json', fetchImpl = globalThis.fetch, allowHttpLoopback = false } = {},
) {
  if (typeof fetchImpl !== 'function') {
    return validateSyncConfig(null);
  }
  try {
    const res = await fetchImpl(url, { cache: 'no-store', redirect: 'error' });
    if (isRedirectResponse(res) || !res.ok) {
      return validateSyncConfig(null);
    }
    const raw = await res.json();
    return validateSyncConfig(raw, { allowHttpLoopback });
  } catch {
    return validateSyncConfig(null);
  }
}

export class OuviraSyncClient {
  constructor({
    config = null,
    allowHttpLoopback = false,
    fetchImpl = globalThis.fetch,
    cryptoImpl = globalThis.crypto,
    sessionStore = null,
    nowFn = () => Date.now(),
    onChange = null,
    diagnosticTimeoutMs = DEFAULT_DIAGNOSTIC_TIMEOUT_MS,
    requestTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
  } = {}) {
    this._fetch = fetchImpl;
    this._crypto = cryptoImpl;
    this._store = sessionStore || createBrowserSessionAdapter();
    this._now = nowFn;
    this._onChange = typeof onChange === 'function' ? onChange : () => {};
    this._diagnosticTimeoutMs = Math.max(20, Number(diagnosticTimeoutMs) || DEFAULT_DIAGNOSTIC_TIMEOUT_MS);
    this._requestTimeoutMs = Math.max(20, Number(requestTimeoutMs) || DEFAULT_REQUEST_TIMEOUT_MS);
    this._refreshPromise = null;

    this.config = validateSyncConfig(config, { allowHttpLoopback });
    this._auth = null; // { accessToken, refreshToken, expiresAt, user: { id, email } }
    this._state = createEmptySyncState();
    this._serverSettings = null;
    this._diagnostic = null;

    this._restoreFromSession();
  }

  setConfig(rawConfig, { allowHttpLoopback = false } = {}) {
    const previous = this.config;
    this.config = validateSyncConfig(rawConfig, { allowHttpLoopback });
    const originChanged = !this.config.enabled || previous.supabaseUrl !== this.config.supabaseUrl;
    if (originChanged || previous.supabaseAnonKey !== this.config.supabaseAnonKey) {
      this._serverSettings = null;
      this._diagnostic = null;
    }
    if (!this.config.enabled || (previous.enabled && previous.supabaseUrl !== this.config.supabaseUrl)) {
      this._clearSessionDataOnly();
    } else if (!previous.enabled) {
      this._restoreFromSession();
    }
    this._emit();
    return this.config;
  }

  get isConfigured() {
    return Boolean(this.config?.enabled);
  }

  get isAuthenticated() {
    return Boolean(this.config?.enabled && this._auth?.accessToken);
  }

  get isLinked() {
    return Boolean(
      this.isAuthenticated
      && this._state.activeProfile?.id
      && this._state.activeDeviceId
      && !this._isDeviceRevoked(this._state.activeDeviceId),
    );
  }

  get cursor() {
    return this._state.cursor;
  }

  _isDeviceRevoked(deviceId) {
    if (!deviceId) return false;
    return this._state.revokedDeviceIds.includes(String(deviceId).toLowerCase());
  }

  _markDeviceRevoked(deviceId) {
    if (!deviceId) return;
    const norm = String(deviceId).toLowerCase();
    if (!this._state.revokedDeviceIds.includes(norm)) {
      this._state.revokedDeviceIds.push(norm);
    }
    if (this._state.activeDeviceId && this._state.activeDeviceId.toLowerCase() === norm) {
      this._state.activeDeviceId = null;
    }
    this._state.devices = this._state.devices.map((d) => (
      d.id.toLowerCase() === norm ? { ...d, revoked: true } : d
    ));
  }

  _emit() {
    this._onChange(this.getPublicSnapshot());
  }

  _persistSession() {
    try {
      if (this._auth?.accessToken) {
        this._store.setItem(AUTH_STORAGE_KEY, JSON.stringify({ ...this._auth, origin: this.config.supabaseUrl }));
      } else {
        this._store.removeItem(AUTH_STORAGE_KEY);
      }
      if (this._auth?.accessToken) {
        this._store.setItem(STATE_STORAGE_KEY, JSON.stringify({ ...this._state, owner: this._auth.user.id, origin: this.config.supabaseUrl }));
      } else {
        this._store.removeItem(STATE_STORAGE_KEY);
      }
    } catch {
      // Nunca quebrar o player se sessionStorage falhar
    }
  }

  _restoreFromSession() {
    if (!this.config.enabled) return;
    let rawAuth = null;
    try {
      rawAuth = this._store.getItem(AUTH_STORAGE_KEY);
    } catch {
      return;
    }
    const auth = safeJsonParse(rawAuth, null);
    if (auth && auth.origin === this.config.supabaseUrl && typeof auth.accessToken === 'string' && auth.accessToken.length > 0) {
      this._auth = {
        accessToken: auth.accessToken,
        refreshToken: typeof auth.refreshToken === 'string' ? auth.refreshToken : '',
        expiresAt: Number(auth.expiresAt) || 0,
        user: {
          id: typeof auth.user?.id === 'string' ? auth.user.id : '',
          email: typeof auth.user?.email === 'string' ? auth.user.email : '',
        },
      };
      let rawState = null;
      try {
        rawState = this._store.getItem(STATE_STORAGE_KEY);
      } catch {
        rawState = null;
      }
      const st = safeJsonParse(rawState, null);
      if (st && st.owner === this._auth.user.id && st.origin === this.config.supabaseUrl) {
        this._state = {
          ...createEmptySyncState(),
          ...st,
          cursor: Number.isInteger(st.cursor) && st.cursor >= 0 ? st.cursor : 0,
          revokedDeviceIds: Array.isArray(st.revokedDeviceIds) ? st.revokedDeviceIds : [],
          outbox: Array.isArray(st.outbox) ? st.outbox : [],
          documents: st.documents && typeof st.documents === 'object' ? st.documents : {},
          conflicts: st.conflicts && typeof st.conflicts === 'object' ? st.conflicts : {},
        };
      }
    }
  }

  _clearSessionDataOnly() {
    if (this._auth) {
      this._auth.accessToken = '';
      this._auth.refreshToken = '';
    }
    this._auth = null;
    this._state = createEmptySyncState();
    this._refreshPromise = null;
    try {
      this._store.removeItem(AUTH_STORAGE_KEY);
      this._store.removeItem(PKCE_STORAGE_KEY);
      this._store.removeItem(STATE_STORAGE_KEY);
    } catch {
      // Ignora erro de storage
    }
  }

  _cloneServerSettings() {
    if (!this._serverSettings) return null;
    return {
      disableSignup: this._serverSettings.disableSignup,
      signupAllowed: this._serverSettings.signupAllowed,
      external: { ...this._serverSettings.external },
      mailerAutoconfirm: this._serverSettings.mailerAutoconfirm,
    };
  }

  _cloneDiagnostic() {
    if (!this._diagnostic) return null;
    return {
      ...this._diagnostic,
      settings: this._diagnostic.settings
        ? {
            disableSignup: this._diagnostic.settings.disableSignup,
            signupAllowed: this._diagnostic.settings.signupAllowed,
            external: { ...this._diagnostic.settings.external },
            mailerAutoconfirm: this._diagnostic.settings.mailerAutoconfirm,
          }
        : null,
      capabilities: computeEffectiveAuthCapabilities(this.config, this._serverSettings),
    };
  }

  /**
   * Snapshot seguro para UI e diagnóstico: NUNCA expõe access_token, refresh_token,
   * code_verifier nem supabaseAnonKey.
   */
  getPublicSnapshot() {
    const activeDocuments = Object.values(this._state.documents)
      .filter((d) => d && !d.deleted && d.body)
      .sort((a, b) => (b.seq || 0) - (a.seq || 0));

    return {
      configured: this.isConfigured,
      configReason: this.config.reason,
      configError: this.config.error || null,
      configMessage: this.config.message || null,
      keyKind: this.config.keyKind || null,
      providers: { ...this.config.providers }, // email, google, azure (Apple nunca exposta)
      serverSettings: this._cloneServerSettings(),
      diagnostic: this._cloneDiagnostic(),
      capabilities: computeEffectiveAuthCapabilities(this.config, this._serverSettings),
      authenticated: this.isAuthenticated,
      linked: this.isLinked,
      sessionExpiresAt: this._auth?.expiresAt || null,
      user: this._auth?.user ? { id: this._auth.user.id, email: this._auth.user.email } : null,
      profiles: this._state.profiles.map((p) => ({ ...p })),
      activeProfile: this._state.activeProfile ? { ...this._state.activeProfile } : null,
      activeDeviceId: this._state.activeDeviceId,
      activeDeviceLabel: this._state.activeDeviceLabel,
      devices: this._state.devices.map((d) => ({ ...d })),
      cursor: this._state.cursor,
      lastPullAt: this._state.lastPullAt,
      documents: activeDocuments,
      allDocumentsById: { ...this._state.documents },
      outbox: this._state.outbox.map((op) => ({
        opId: op.opId,
        docId: op.docId,
        baseVersion: op.baseVersion,
        deleted: op.deleted,
        name: op.body?.name || (op.deleted ? 'Exclusão de fila' : 'Fila'),
        itemCount: op.body?.items?.length || 0,
        status: op.status,
        attempts: op.attempts,
        lastError: op.lastError ? redactSecrets(op.lastError) : null,
        createdAt: op.createdAt,
      })),
      conflicts: Object.values(this._state.conflicts).map((c) => ({
        docId: c.docId,
        detectedAt: c.detectedAt,
        localName: c.localOp?.body?.name || 'Fila local',
        localItemCount: c.localOp?.body?.items?.length || 0,
        localDeleted: Boolean(c.localOp?.deleted),
        remoteDocument: c.remoteDocument || null,
      })),
    };
  }

  _assertConfigured() {
    if (!this.isConfigured) {
      throw new SyncHttpError(
        this.config.error || 'Sincronização desativada. Configure clients/web/sync-config.json para ativar.',
        { status: 0, code: 'NOT_CONFIGURED' },
      );
    }
    if (typeof this._fetch !== 'function') {
      throw new SyncHttpError('Cliente HTTP (fetch) indisponível.', { status: 0, code: 'NO_FETCH' });
    }
  }

  _assertAuthenticated() {
    this._assertConfigured();
    if (!this._auth?.accessToken) {
      throw new SyncHttpError('Faça login na sua conta Ouvira antes de sincronizar.', {
        status: 401,
        code: 'UNAUTHENTICATED',
      });
    }
  }

  _assertLinked() {
    this._assertAuthenticated();
    if (!this._state.activeProfile?.id || !this._state.activeDeviceId) {
      throw new SyncHttpError('Selecione um perfil pessoal e vincule este navegador antes de sincronizar.', {
        status: 400,
        code: 'NOT_LINKED',
      });
    }
    if (this._isDeviceRevoked(this._state.activeDeviceId)) {
      throw new SyncHttpError('Este vínculo foi revogado e não pode ser reativado. Crie um novo vínculo.', {
        status: 403,
        code: 'DEVICE_REVOKED',
      });
    }
  }

  async _fetchWithGuards(url, init = {}, { timeoutMs = this._requestTimeoutMs, networkPrefix = 'Sem conexão com o servidor' } = {}) {
    const limitMs = Math.max(20, Number(timeoutMs) || this._requestTimeoutMs);
    const controller = typeof AbortController === 'function' ? new AbortController() : null;
    let timedOut = false;
    let timer = null;

    const timeoutPromise = new Promise((_, reject) => {
      timer = setTimeout(() => {
        timedOut = true;
        if (controller) {
          try {
            controller.abort(new Error('TIMEOUT'));
          } catch {
            // Ignora erro de abort em ambiente parcial
          }
        }
        reject(new SyncHttpError(`Tempo limite esgotado (${limitMs} ms) ao comunicar com o servidor.`, {
          status: 0,
          code: 'TIMEOUT',
          transient: true,
        }));
      }, limitMs);
      if (typeof timer?.unref === 'function') {
        timer.unref();
      }
    });

    const requestInit = {
      ...init,
      redirect: 'error',
    };
    if (controller && !requestInit.signal) {
      requestInit.signal = controller.signal;
    }

    let res;
    try {
      res = await Promise.race([
        Promise.resolve().then(() => this._fetch(url, requestInit)),
        timeoutPromise,
      ]);
    } catch (err) {
      if (err instanceof SyncHttpError) {
        throw err;
      }
      if (timedOut || err?.name === 'AbortError' || err?.name === 'TimeoutError') {
        throw new SyncHttpError(`Tempo limite esgotado (${limitMs} ms) ao comunicar com o servidor.`, {
          status: 0,
          code: 'TIMEOUT',
          transient: true,
        });
      }
      if (isRedirectError(err)) {
        throw new SyncHttpError('Redirecionamento HTTP bloqueado por segurança.', {
          status: 0,
          code: 'REDIRECT_BLOCKED',
          transient: false,
        });
      }
      throw new SyncHttpError(`${networkPrefix}: ${err?.message || 'erro de rede'}`, {
        status: 0,
        code: 'NETWORK_ERROR',
        transient: true,
      });
    } finally {
      if (timer !== null) {
        clearTimeout(timer);
      }
    }

    if (isRedirectResponse(res)) {
      throw new SyncHttpError('Redirecionamento HTTP bloqueado por segurança.', {
        status: typeof res.status === 'number' ? res.status : 0,
        code: 'REDIRECT_BLOCKED',
        transient: false,
      });
    }
    return res;
  }

  /**
   * Diagnóstico manual via GET /auth/v1/settings com chave pública (apikey),
   * sem seguir redirecionamentos e com timeout explícito.
   * Nunca é chamado no modo visitante (sem configuração).
   */
  async diagnoseServer({ timeoutMs = this._diagnosticTimeoutMs } = {}) {
    this._assertConfigured();
    const startedAt = this._now();
    const keyExpired = Boolean(this.config.keyExp && this.config.keyExp <= startedAt);

    const finish = ({ ok, httpStatus = 0, code = 'OK', error = null, settings = null }) => {
      const checkedAt = new Date(this._now()).toISOString();
      const latencyMs = Math.max(0, Math.round(this._now() - startedAt));
      this._serverSettings = ok ? settings : null;
      const capabilities = computeEffectiveAuthCapabilities(this.config, this._serverSettings);
      this._diagnostic = {
        ok,
        checkedAt,
        latencyMs,
        httpStatus,
        code,
        error: error ? redactSecrets(error) : null,
        keyKind: this.config.keyKind || null,
        keyExpired,
        settings: this._cloneServerSettings(),
        capabilities,
      };
      this._emit();
      return this._cloneDiagnostic();
    };

    let res;
    try {
      res = await this._fetchWithGuards(
        `${this.config.supabaseUrl}/auth/v1/settings`,
        {
          method: 'GET',
          headers: {
            apikey: this.config.supabaseAnonKey,
            Accept: 'application/json',
          },
        },
        {
          timeoutMs,
          networkPrefix: 'Sem conexão ao diagnosticar /auth/v1/settings',
        },
      );
    } catch (err) {
      return finish({
        ok: false,
        httpStatus: err?.status || 0,
        code: err?.code || 'NETWORK_ERROR',
        error: err?.message || 'Falha de comunicação ao verificar o servidor.',
      });
    }

    const json = await res.json().catch(() => null);
    if (!res.ok) {
      return finish({
        ok: false,
        httpStatus: res.status,
        code: res.status === 401 || res.status === 403 ? 'UNAUTHORIZED' : 'HTTP_ERROR',
        error: extractSafeErrorMessage(json, res.status),
      });
    }

    const parsed = parseGoTrueSettings(json);
    if (!parsed.ok) {
      return finish({
        ok: false,
        httpStatus: res.status,
        code: 'INVALID_SETTINGS',
        error: parsed.error,
      });
    }

    return finish({
      ok: true,
      httpStatus: res.status,
      code: 'OK',
      error: null,
      settings: parsed.settings,
    });
  }

  async _authRequest(path, { method = 'POST', body = null, bearer = null, timeoutMs = this._requestTimeoutMs } = {}) {
    this._assertConfigured();
    const headers = {
      apikey: this.config.supabaseAnonKey,
      Accept: 'application/json',
    };
    if (body !== null) {
      headers['Content-Type'] = 'application/json';
    }
    if (bearer) {
      headers.Authorization = `Bearer ${bearer}`;
    }

    const res = await this._fetchWithGuards(
      `${this.config.supabaseUrl}${path}`,
      {
        method,
        headers,
        body: body !== null ? JSON.stringify(body) : undefined,
      },
      {
        timeoutMs,
        networkPrefix: 'Sem conexão com o servidor de autenticação',
      },
    );

    let json = null;
    if (res.status !== 204) {
      json = await res.json().catch(() => null);
    }

    if (!res.ok) {
      const serverCode = extractGoTrueErrorCode(json);
      throw new SyncHttpError(extractSafeErrorMessage(json, res.status), {
        status: res.status,
        code: isSessionInvalidResponse(res.status, json) ? 'UNAUTHORIZED' : 'AUTH_ERROR',
        transient: isTransientHttpStatus(res.status),
        serverCode,
      });
    }
    return json;
  }

  _extractSessionPayload(payload) {
    if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
      return null;
    }
    if (typeof payload.access_token === 'string' && payload.access_token.trim()) {
      return {
        ...payload,
        user: payload.user && typeof payload.user === 'object' ? payload.user : null,
      };
    }
    if (
      payload.session
      && typeof payload.session === 'object'
      && typeof payload.session.access_token === 'string'
      && payload.session.access_token.trim()
    ) {
      return {
        ...payload.session,
        user: (payload.session.user && typeof payload.session.user === 'object')
          ? payload.session.user
          : (payload.user && typeof payload.user === 'object' ? payload.user : null),
      };
    }
    return null;
  }

  _computeSessionExpiryMs(session, jwtPayload) {
    const rawExpiresAt = session.expires_at;
    if (rawExpiresAt !== null && rawExpiresAt !== undefined && rawExpiresAt !== '') {
      const numeric = Number(rawExpiresAt);
      if (Number.isFinite(numeric) && numeric > 0) {
        return numeric > 1e12 ? Math.round(numeric) : Math.round(numeric * 1000);
      }
    }
    const rawExpiresIn = session.expires_in;
    if (rawExpiresIn !== null && rawExpiresIn !== undefined && rawExpiresIn !== '') {
      const sec = Number(rawExpiresIn);
      if (Number.isFinite(sec) && sec > 0) {
        return Math.round(this._now() + sec * 1000);
      }
    }
    if (jwtPayload && Number.isFinite(Number(jwtPayload.exp)) && Number(jwtPayload.exp) > 0) {
      return Math.round(Number(jwtPayload.exp) * 1000);
    }
    return this._now() + 3600 * 1000;
  }

  _applyAuthPayload(payload) {
    const session = this._extractSessionPayload(payload);
    if (!session) {
      throw new SyncHttpError('Resposta de autenticação sem sessão válida.', { code: 'INVALID_AUTH_RESPONSE' });
    }
    if (session.token_type && String(session.token_type).trim().toLowerCase() !== 'bearer') {
      throw new SyncHttpError('Tipo de token incompatível na resposta de autenticação.', {
        code: 'INVALID_AUTH_RESPONSE',
      });
    }

    const accessToken = session.access_token.trim();
    const jwtPayload = decodeJwtPayload(accessToken);
    const expiresAt = this._computeSessionExpiryMs(session, jwtPayload);

    const prevUserId = this._auth?.user?.id || '';
    const nextUserId = (typeof session.user?.id === 'string' && session.user.id.trim())
      ? session.user.id.trim()
      : (typeof jwtPayload?.sub === 'string' && jwtPayload.sub.trim() ? jwtPayload.sub.trim() : prevUserId);
    const nextEmail = (typeof session.user?.email === 'string' && session.user.email.trim())
      ? session.user.email.trim()
      : (typeof jwtPayload?.email === 'string' && jwtPayload.email.trim()
          ? jwtPayload.email.trim()
          : (this._auth?.user?.email || ''));

    if (prevUserId && nextUserId && prevUserId !== nextUserId) {
      this._state = createEmptySyncState();
    }

    const nextRefreshToken = (typeof session.refresh_token === 'string' && session.refresh_token.trim())
      ? session.refresh_token.trim()
      : (this._auth?.refreshToken || '');

    this._auth = {
      accessToken,
      refreshToken: nextRefreshToken,
      expiresAt,
      user: { id: nextUserId, email: nextEmail },
    };
    this._persistSession();
    this._emit();
    return { user: { ...this._auth.user }, expiresAt };
  }

  // ===== Autenticação: Convidado E-mail/Senha e OAuth PKCE (Google / Microsoft) =====

  async signInWithPassword(email, password) {
    this._assertConfigured();
    if (!this.config.providers.email) {
      throw new SyncHttpError('Login por e-mail e senha desativado nesta configuração.', { code: 'PROVIDER_DISABLED' });
    }
    if (this._serverSettings && !this._serverSettings.external.email) {
      throw new SyncHttpError('Login por e-mail e senha está desativado neste servidor.', { code: 'PROVIDER_DISABLED' });
    }
    const cleanEmail = String(email || '').trim();
    const rawPassword = String(password || '');
    if (!cleanEmail || !rawPassword) {
      throw new SyncHttpError('Informe e-mail e senha para entrar.', { code: 'INVALID_CREDENTIALS' });
    }
    const payload = await this._authRequest('/auth/v1/token?grant_type=password', {
      method: 'POST',
      body: { email: cleanEmail, password: rawPassword },
    });
    return this._applyAuthPayload(payload);
  }

  async signUpWithPassword(email, password) {
    this._assertConfigured();
    if (!this.config.providers.email) {
      throw new SyncHttpError('Cadastro por e-mail e senha desativado nesta configuração.', { code: 'PROVIDER_DISABLED' });
    }
    if (this._serverSettings && !this._serverSettings.signupAllowed) {
      throw new SyncHttpError('Cadastro de novas contas está desativado neste servidor privado.', {
        code: 'SIGNUP_DISABLED',
      });
    }
    if (this._serverSettings && !this._serverSettings.external.email) {
      throw new SyncHttpError('Cadastro por e-mail está desativado neste servidor.', { code: 'PROVIDER_DISABLED' });
    }
    const cleanEmail = String(email || '').trim();
    const rawPassword = String(password || '');
    if (!cleanEmail || rawPassword.length < 6) {
      throw new SyncHttpError('Informe um e-mail válido e uma senha com pelo menos 6 caracteres.', {
        code: 'INVALID_CREDENTIALS',
      });
    }
    const payload = await this._authRequest('/auth/v1/signup', {
      method: 'POST',
      body: { email: cleanEmail, password: rawPassword },
    });
    if (this._extractSessionPayload(payload)) {
      const applied = this._applyAuthPayload(payload);
      return { ok: true, needsConfirmation: false, ...applied };
    }
    return {
      ok: true,
      needsConfirmation: true,
      message: 'Conta criada. Verifique seu e-mail para confirmar antes de entrar.',
    };
  }

  async fetchCurrentUser({ retryAuth = true } = {}) {
    this._assertAuthenticated();
    if (this._auth.expiresAt && this._auth.refreshToken && (this._auth.expiresAt - this._now() < 60_000)) {
      await this.refreshSession();
    }
    try {
      const payload = await this._authRequest('/auth/v1/user', {
        method: 'GET',
        bearer: this._auth.accessToken,
      });
      const rawUser = payload?.user && typeof payload.user === 'object' ? payload.user : payload;
      if (!rawUser || typeof rawUser !== 'object' || typeof rawUser.id !== 'string' || !rawUser.id.trim()) {
        throw new SyncHttpError('Resposta de /auth/v1/user sem usuário válido.', { code: 'INVALID_AUTH_RESPONSE' });
      }
      const nextId = rawUser.id.trim();
      const nextEmail = typeof rawUser.email === 'string' ? rawUser.email.trim() : (this._auth.user?.email || '');
      if (this._auth.user?.id && this._auth.user.id !== nextId) {
        this._state = createEmptySyncState();
      }
      this._auth = {
        ...this._auth,
        user: { id: nextId, email: nextEmail },
      };
      this._persistSession();
      this._emit();
      return { user: { ...this._auth.user } };
    } catch (err) {
      if (err?.code === 'UNAUTHORIZED') {
        if (retryAuth && this._auth?.refreshToken) {
          await this.refreshSession();
          return this.fetchCurrentUser({ retryAuth: false });
        }
        this._clearSessionDataOnly();
        this._emit();
      }
      throw err;
    }
  }

  async beginOAuthPkce(provider, { redirectUrl = null } = {}) {
    this._assertConfigured();
    const normalized = String(provider || '').trim().toLowerCase();
    if (!ALLOWED_OAUTH_PROVIDERS.has(normalized)) {
      throw new SyncHttpError('Provedor OAuth não permitido. Use Google ou Microsoft.', {
        code: 'PROVIDER_NOT_ALLOWED',
      });
    }
    if (!this.config.providers[normalized]) {
      throw new SyncHttpError(`Login com ${normalized === 'azure' ? 'Microsoft' : 'Google'} desativado nesta configuração.`, {
        code: 'PROVIDER_DISABLED',
      });
    }
    if (this._serverSettings && !this._serverSettings.external[normalized]) {
      throw new SyncHttpError(`Login com ${normalized === 'azure' ? 'Microsoft' : 'Google'} não está habilitado neste servidor.`, {
        code: 'PROVIDER_DISABLED',
      });
    }

    const fallbackRedirect = this.config.redirectUrl
      || (typeof window !== 'undefined' ? `${window.location.origin}${window.location.pathname}` : '');
    const targetRedirect = String(redirectUrl || fallbackRedirect || '').trim();
    if (!targetRedirect) {
      throw new SyncHttpError('URL de retorno PKCE não definida.', { code: 'MISSING_REDIRECT' });
    }

    let parsedRedirect;
    try {
      parsedRedirect = new URL(targetRedirect);
    } catch {
      throw new SyncHttpError('URL de retorno PKCE inválida.', { code: 'INVALID_REDIRECT' });
    }
    const cleanRedirect = `${parsedRedirect.origin}${parsedRedirect.pathname}`;

    const pkce = await createPkcePair(this._crypto);
    const state = generateUuid(this._crypto);
    this._store.setItem(PKCE_STORAGE_KEY, JSON.stringify({
      provider: normalized,
      codeVerifier: pkce.codeVerifier,
      state,
      origin: this.config.supabaseUrl,
      redirectTo: cleanRedirect,
      createdAt: this._now(),
    }));

    const params = new URLSearchParams({
      provider: normalized,
      redirect_to: `${cleanRedirect}?attempt=${encodeURIComponent(state)}`,
      code_challenge: pkce.codeChallenge,
      code_challenge_method: 's256',
    });
    if (normalized === 'azure') {
      params.set('scopes', 'email');
    }

    return {
      provider: normalized,
      authorizeUrl: `${this.config.supabaseUrl}/auth/v1/authorize?${params.toString()}`,
    };
  }

  async completeOAuthPkceCallback(currentHref, { replaceUrlFn = null } = {}) {
    let url;
    try {
      url = new URL(currentHref);
    } catch {
      return { handled: false };
    }

    const search = url.searchParams;
    const hashParams = new URLSearchParams(url.hash.startsWith('#') ? url.hash.slice(1) : url.hash);

    const hasCode = search.has('code');
    const hasImplicitToken = ['access_token','refresh_token','id_token','token'].some(k=>hashParams.has(k) || search.has(k));
    const hasError = search.has('error') || hashParams.has('error');

    if (!hasCode && !hasImplicitToken && !hasError) {
      return { handled: false };
    }

    // Limpa imediatamente códigos/tokens/erros da URL para nunca vazarem em histórico ou barra de endereço.
    const cleanUrl = new URL(url.href);
    for (const key of ['code', 'error', 'error_description', 'state', 'attempt', 'access_token', 'refresh_token', 'id_token', 'token']) {
      cleanUrl.searchParams.delete(key);
    }
    if (hasImplicitToken || hashParams.has('error')) {
      cleanUrl.hash = '';
    }
    const cleanHref = `${cleanUrl.pathname}${cleanUrl.search}${cleanUrl.hash}`;
    if (typeof replaceUrlFn === 'function') {
      replaceUrlFn(cleanHref);
    } else if (typeof window !== 'undefined' && window.history?.replaceState) {
      window.history.replaceState(null, '', cleanHref);
    }

    if (hasImplicitToken) {
      this._store.removeItem(PKCE_STORAGE_KEY);
      return {
        handled: true,
        ok: false,
        error: 'Retorno implícito com token na URL foi recusado. Use somente o fluxo PKCE.',
      };
    }

    if (hasError) {
      this._store.removeItem(PKCE_STORAGE_KEY);
      const errMsg = search.get('error_description')
        || hashParams.get('error_description')
        || search.get('error')
        || hashParams.get('error')
        || 'Autenticação cancelada.';
      return { handled: true, ok: false, error: redactSecrets(errMsg) };
    }

    const code = (search.get('code') || '').trim();
    const pending = safeJsonParse(this._store.getItem(PKCE_STORAGE_KEY), null);
    this._store.removeItem(PKCE_STORAGE_KEY);

    if (!this.isConfigured) {
      return { handled: true, ok: false, error: 'Sincronização desativada na configuração local.' };
    }
    if (!code || !pending?.codeVerifier || pending.origin !== this.config.supabaseUrl || !pending.state || search.get('attempt') !== pending.state ||
        pending.redirectTo !== url.origin + url.pathname || search.getAll('code').length !== 1 ||
        (this._now() - Number(pending.createdAt || 0)) > PKCE_TTL_MS) {
      return {
        handled: true,
        ok: false,
        error: 'Sessão PKCE expirada ou ausente. Inicie o login novamente.',
      };
    }

    try {
      const payload = await this._authRequest('/auth/v1/token?grant_type=pkce', {
        method: 'POST',
        body: {
          auth_code: code,
          code_verifier: pending.codeVerifier,
        },
      });
      const applied = this._applyAuthPayload(payload);
      return { handled: true, ok: true, provider: pending.provider, ...applied };
    } catch (err) {
      return { handled: true, ok: false, error: redactSecrets(err?.message || 'Falha ao concluir login PKCE.') };
    }
  }

  async refreshSession() {
    this._assertConfigured();
    if (!this._auth?.refreshToken) {
      throw new SyncHttpError('Sessão expirada. Entre novamente na sua conta.', {
        status: 401,
        code: 'NO_REFRESH_TOKEN',
      });
    }
    if (this._refreshPromise) {
      return this._refreshPromise;
    }

    this._refreshPromise = (async () => {
      try {
        const payload = await this._authRequest('/auth/v1/token?grant_type=refresh_token', {
          method: 'POST',
          body: { refresh_token: this._auth.refreshToken },
        });
        return this._applyAuthPayload(payload);
      } catch (err) {
        if (!err?.transient) {
          this._clearSessionDataOnly();
          this._emit();
        }
        throw err;
      } finally {
        this._refreshPromise = null;
      }
    })();

    return this._refreshPromise;
  }

  async logout() {
    const token = this._auth?.accessToken || '';
    const canNotifyServer = this.isConfigured && Boolean(token) && typeof this._fetch === 'function';

    // Limpa estado local imediatamente (mesmo se a chamada de logout falhar/offline).
    this._clearSessionDataOnly();
    this._emit();

    if (canNotifyServer) {
      try {
        await this._fetchWithGuards(
          `${this.config.supabaseUrl}/auth/v1/logout?scope=local`,
          {
            method: 'POST',
            headers: {
              apikey: this.config.supabaseAnonKey,
              Authorization: `Bearer ${token}`,
              Accept: 'application/json',
            },
          },
          { timeoutMs: Math.min(5000, this._requestTimeoutMs) },
        );
      } catch {
        // Logout local já garantido sem vazamento de tokens
      }
    }
    return { ok: true };
  }

  // ===== Transporte RPC (docs/sync-v1.md) =====

  async _callRpc(rpcName, params = {}, { retryAuth = true } = {}) {
    this._assertAuthenticated();

    if (this._auth.expiresAt && this._auth.refreshToken && (this._auth.expiresAt - this._now() < 60_000)) {
      await this.refreshSession();
    }

    const res = await this._fetchWithGuards(
      `${this.config.supabaseUrl}/rest/v1/rpc/${rpcName}`,
      {
        method: 'POST',
        headers: {
          apikey: this.config.supabaseAnonKey,
          Authorization: `Bearer ${this._auth.accessToken}`,
          'Content-Type': 'application/json',
          Accept: 'application/json',
        },
        body: JSON.stringify(params),
      },
      {
        timeoutMs: this._requestTimeoutMs,
        networkPrefix: `Erro de rede ao chamar ${rpcName}`,
      },
    );

    if (res.status === 401 && retryAuth && this._auth?.refreshToken) {
      await this.refreshSession();
      return this._callRpc(rpcName, params, { retryAuth: false });
    }

    const json = await res.json().catch(() => null);
    if (!res.ok) {
      const msg = extractSafeErrorMessage(json, res.status);
      const pgCode = typeof json?.code === 'string' ? json.code.trim() : '';
      if (isRevokedDeviceError(res.status, msg, pgCode)) {
        if (this._state.activeDeviceId) {
          this._markDeviceRevoked(this._state.activeDeviceId);
          this._persistSession();
          this._emit();
        }
        throw new SyncHttpError('Vínculo deste dispositivo foi revogado. Crie um novo vínculo para continuar.', {
          status: res.status,
          code: 'DEVICE_REVOKED',
          transient: false,
          serverCode: pgCode,
        });
      }
      const errCode = res.status === 401
        ? 'UNAUTHORIZED'
        : pgCode === '42501'
          ? 'FORBIDDEN'
          : pgCode === '22023'
            ? 'INVALID_INPUT'
            : 'RPC_ERROR';
      throw new SyncHttpError(msg, {
        status: res.status,
        code: errCode,
        transient: isTransientHttpStatus(res.status),
        serverCode: pgCode,
      });
    }

    if (!json || typeof json !== 'object' || Array.isArray(json)) {
      throw new SyncHttpError(`Resposta inesperada da função ${rpcName}: esperado objeto JSON único.`, {
        status: res.status,
        code: 'INVALID_RPC_RESPONSE',
      });
    }
    return json;
  }

  async listProfiles() {
    const res = await this._callRpc('ouvira_profiles', {});
    if (!Array.isArray(res.profiles)) {
      throw new SyncHttpError('Resposta inválida de ouvira_profiles.', { code: 'INVALID_RPC_RESPONSE' });
    }
    const profiles = res.profiles
      .filter((p) => p && isUuid(p.id) && typeof p.name === 'string')
      .map((p) => ({ id: p.id, name: p.name.trim() }));
    this._state.profiles = profiles;
    this._persistSession();
    this._emit();
    return { profiles };
  }

  async registerDevice({
    profileId = null,
    profileName = 'Principal',
    deviceLabel = 'Ouvira Web',
    deviceId = null,
  } = {}) {
    this._assertAuthenticated();
    if (profileId !== null && !isUuid(profileId)) {
      throw new SyncHttpError('Identificador de perfil inválido (UUID esperado).', { code: 'INVALID_PROFILE' });
    }
    const cleanName = String(profileName || 'Principal').trim().slice(0, 64) || 'Principal';
    const cleanLabel = String(deviceLabel || 'Ouvira Web').trim().slice(0, 64) || 'Ouvira Web';

    let targetDeviceId = deviceId;
    if (targetDeviceId !== null) {
      if (!isUuid(targetDeviceId)) {
        throw new SyncHttpError('Identificador de dispositivo inválido (UUID esperado).', { code: 'INVALID_DEVICE' });
      }
      if (this._isDeviceRevoked(targetDeviceId)) {
        throw new SyncHttpError('Dispositivo revogado não pode ser reativado. Gere um novo vínculo.', {
          status: 403,
          code: 'DEVICE_REVOKED',
        });
      }
    } else {
      targetDeviceId = generateUuid(this._crypto);
    }

    const res = await this._callRpc('ouvira_register', {
      p_name: cleanName,
      p_profile: profileId,
      p_device: targetDeviceId,
      p_label: cleanLabel,
    });

    if (!res.profile || !isUuid(res.profile.id) || typeof res.profile.name !== 'string' || !isUuid(res.device)) {
      throw new SyncHttpError('Resposta inválida de ouvira_register.', { code: 'INVALID_RPC_RESPONSE' });
    }

    const switchingProfile = this._state.activeProfile && this._state.activeProfile.id !== res.profile.id;
    if (switchingProfile) {
      this._state.cursor = 0;
      this._state.documents = {};
      this._state.outbox = [];
      this._state.conflicts = {};
      this._state.devices = [];
      this._state.lastPullAt = null;
    }

    this._state.activeProfile = { id: res.profile.id, name: res.profile.name.trim() };
    this._state.activeDeviceId = res.device;
    this._state.activeDeviceLabel = cleanLabel;

    if (!this._state.profiles.some((p) => p.id === res.profile.id)) {
      this._state.profiles = [...this._state.profiles, { ...this._state.activeProfile }];
    }

    this._persistSession();
    this._emit();
    return { profile: { ...this._state.activeProfile }, device: res.device };
  }

  async listDevices() {
    this._assertAuthenticated();
    if (!this._state.activeProfile?.id) {
      throw new SyncHttpError('Selecione um perfil pessoal primeiro.', { code: 'NO_PROFILE' });
    }
    const res = await this._callRpc('ouvira_devices', {
      p_profile: this._state.activeProfile.id,
    });
    if (!Array.isArray(res.devices)) {
      throw new SyncHttpError('Resposta inválida de ouvira_devices.', { code: 'INVALID_RPC_RESPONSE' });
    }
    const devices = res.devices
      .filter((d) => d && isUuid(d.id) && typeof d.label === 'string')
      .map((d) => ({ id: d.id, label: d.label.trim(), revoked: Boolean(d.revoked) }));

    for (const dev of devices) {
      if (dev.revoked) {
        this._markDeviceRevoked(dev.id);
      }
    }
    this._state.devices = devices;
    this._persistSession();
    this._emit();
    return { devices };
  }

  async revokeDevice(targetDeviceId) {
    this._assertAuthenticated();
    if (!this._state.activeProfile?.id) {
      throw new SyncHttpError('Selecione um perfil pessoal primeiro.', { code: 'NO_PROFILE' });
    }
    if (!isUuid(targetDeviceId)) {
      throw new SyncHttpError('UUID de dispositivo inválido para revogação.', { code: 'INVALID_DEVICE' });
    }
    const res = await this._callRpc('ouvira_revoke', {
      p_profile: this._state.activeProfile.id,
      p_device: targetDeviceId,
    });
    if (res.revoked !== true) {
      throw new SyncHttpError('O servidor não confirmou a revogação do dispositivo.', { code: 'REVOKE_FAILED' });
    }
    this._markDeviceRevoked(targetDeviceId);
    this._persistSession();
    this._emit();
    return { revoked: true, selfRevoked: !this._state.activeDeviceId };
  }

  async pull({ maxPages = 100 } = {}) {
    this._assertLinked();
    let pagesFetched = 0;
    let receivedCount = 0;
    let more = true;

    while (more) {
      if (pagesFetched >= maxPages) {
        throw new SyncHttpError('Limite de paginação do pull atingido.', { code: 'PULL_PAGINATION_LIMIT' });
      }
      const prevCursor = this._state.cursor;
      const res = await this._callRpc('ouvira_pull', {
        p_profile: this._state.activeProfile.id,
        p_device: this._state.activeDeviceId,
        p_after: prevCursor,
      });

      if (!Number.isInteger(res.cursor) || res.cursor < 0 || typeof res.more !== 'boolean' || !Array.isArray(res.documents)) {
        throw new SyncHttpError('Resposta inválida de ouvira_pull.', { code: 'INVALID_RPC_RESPONSE' });
      }
      if (res.cursor < prevCursor) {
        throw new SyncHttpError('Cursor regressivo recusado pelo cliente.', { code: 'CURSOR_REGRESSION' });
      }
      if (res.more && res.cursor <= prevCursor) {
        throw new SyncHttpError('Paginação inconsistente: more=true sem avanço de cursor.', {
          code: 'CURSOR_STALLED',
        });
      }

      const page = res.documents.map(raw => this._validateServerDocument(raw));
      let seen = prevCursor;
      for (const row of page) {
        if (row.seq <= seen || row.seq > res.cursor) {
          throw new SyncHttpError('Sequência da página inválida.', { code: 'INVALID_PAGE' });
        }
        seen = row.seq;
      }
      if (seen !== res.cursor) throw new SyncHttpError('Página incompleta.', { code: 'INVALID_PAGE' });
      for (const row of page) {
        if ((this._state.documents[row.id]?.version ?? 0) < row.version) this._state.documents[row.id] = row;
        receivedCount += 1;
      }

      // O cursor monotônico avança SOMENTE aqui no pull.
      this._state.cursor = res.cursor;
      this._state.lastPullAt = new Date(this._now()).toISOString();
      pagesFetched += 1;
      more = res.more;
    }

    this._persistSession();
    this._emit();
    return {
      cursor: this._state.cursor,
      pagesFetched,
      receivedCount,
      documents: this.getPublicSnapshot().documents,
    };
  }

  _validateServerDocument(rawDoc) {
    if (!rawDoc || typeof rawDoc !== 'object' || !isUuid(rawDoc.id)) {
      throw new SyncHttpError('Documento remoto sem UUID válido.', { code: 'INVALID_REMOTE_DOC' });
    }
    if (!Number.isInteger(rawDoc.version) || rawDoc.version < 1) {
      throw new SyncHttpError('Documento remoto com versão inválida.', { code: 'INVALID_REMOTE_DOC' });
    }
    if (!Number.isInteger(rawDoc.seq) || rawDoc.seq < 1) {
      throw new SyncHttpError('Documento remoto com seq inválido.', { code: 'INVALID_REMOTE_DOC' });
    }
    if (typeof rawDoc.deleted !== 'boolean') {
      throw new SyncHttpError('Documento remoto sem flag deleted válida.', { code: 'INVALID_REMOTE_DOC' });
    }
    if (rawDoc.deleted) {
      if (rawDoc.body !== null) {
        throw new SyncHttpError('Tombstone remoto precisa ter body null.', { code: 'INVALID_REMOTE_DOC' });
      }
      return {
        id: rawDoc.id,
        version: rawDoc.version,
        seq: rawDoc.seq,
        deleted: true,
        body: null,
      };
    }

    const check = validateQueueDocument(rawDoc.body);
    if (!check.ok) {
      throw new SyncHttpError(`Documento remoto rejeitado pelo contrato: ${check.errors[0]}`, {
        code: 'INVALID_REMOTE_DOC',
      });
    }
    return {
      id: rawDoc.id,
      version: rawDoc.version,
      seq: rawDoc.seq,
      deleted: false,
      body: check.document,
    };
  }

  async pushQueueDocument({ body, docId = null, baseVersion = 0, deleted = false } = {}) {
    this._assertLinked();

    if (docId !== null && !isUuid(docId)) {
      throw new SyncHttpError('UUID do documento inválido.', { code: 'INVALID_DOC_ID' });
    }
    if (!Number.isInteger(baseVersion) || baseVersion < 0) {
      throw new SyncHttpError('Versão base (p_base) deve ser inteiro >= 0.', { code: 'INVALID_BASE_VERSION' });
    }

    let cleanBody = null;
    if (deleted) {
      if (body !== null && body !== undefined) {
        throw new SyncHttpError('Exclusão (tombstone) exige p_body igual a null.', { code: 'INVALID_TOMBSTONE' });
      }
      cleanBody = null;
    } else {
      const check = validateQueueDocument(body);
      if (!check.ok) {
        throw new SyncHttpError(check.errors.join(' '), { code: 'INVALID_QUEUE_DOCUMENT' });
      }
      cleanBody = check.document;
    }

    const targetDocId = docId || generateUuid(this._crypto);
    const opId = generateUuid(this._crypto);
    const op = {
      opId,
      docId: targetDocId,
      baseVersion,
      deleted: Boolean(deleted),
      body: cleanBody,
      payloadDigest: stablePayloadDigest({
        docId: targetDocId,
        baseVersion,
        deleted: Boolean(deleted),
        body: cleanBody,
      }),
      createdAt: new Date(this._now()).toISOString(),
      attempts: 0,
      lastError: null,
      status: 'pending',
    };

    this._state.outbox.push(op);
    this._persistSession();
    this._emit();

    return this._executeOutboxOp(op);
  }

  async _executeOutboxOp(op) {
    this._assertLinked();

    // Guarda local de idempotência: nunca reutilizar p_op com conteúdo alterado!
    const currentDigest = stablePayloadDigest({
      docId: op.docId,
      baseVersion: op.baseVersion,
      deleted: op.deleted,
      body: op.body,
    });
    if (currentDigest !== op.payloadDigest) {
      throw new SyncHttpError('Reuso de p_op com conteúdo diferente bloqueado localmente.', {
        code: 'OP_IDEMPOTENCY_VIOLATION',
      });
    }

    const cursorBeforePush = this._state.cursor;
    op.attempts += 1;
    op.status = 'sending';
    this._persistSession();

    try {
      const res = await this._callRpc('ouvira_push', {
        p_profile: this._state.activeProfile.id,
        p_device: this._state.activeDeviceId,
        p_op: op.opId,
        p_id: op.docId,
        p_base: op.baseVersion,
        p_body: op.body,
        p_deleted: op.deleted,
      });

      if (res.status === 'applied') {
        const validatedDoc = this._validateServerDocument(res.document);
        this._state.outbox = this._state.outbox.filter((item) => item.opId !== op.opId);
        this._state.documents[validatedDoc.id] = validatedDoc;
        delete this._state.conflicts[validatedDoc.id];
        // Garantia explícita: push NUNCA adianta o cursor de pull.
        this._state.cursor = cursorBeforePush;
        this._persistSession();
        this._emit();
        return {
          status: 'applied',
          document: validatedDoc,
          cursor: this._state.cursor,
        };
      }

      if (res.status === 'conflict') {
        const remoteDoc = res.document === null ? null : this._validateServerDocument(res.document);
        this._state.outbox = this._state.outbox.filter((item) => item.opId !== op.opId);
        const conflict = {
          docId: op.docId,
          localOp: {
            opId: op.opId,
            docId: op.docId,
            baseVersion: op.baseVersion,
            deleted: op.deleted,
            body: op.body,
          },
          remoteDocument: remoteDoc,
          detectedAt: new Date(this._now()).toISOString(),
        };
        this._state.conflicts[op.docId] = conflict;
        // Conflito não substitui a cópia local automaticamente e não adianta o cursor.
        this._state.cursor = cursorBeforePush;
        this._persistSession();
        this._emit();
        return {
          status: 'conflict',
          conflict,
          document: remoteDoc,
          cursor: this._state.cursor,
        };
      }

      throw new SyncHttpError(`Status inesperado de ouvira_push: ${String(res.status)}`, {
        code: 'INVALID_RPC_RESPONSE',
      });
    } catch (err) {
      if (err?.transient) {
        op.status = 'failed';
        op.lastError = redactSecrets(err.message || 'Falha temporária no envio.');
        this._persistSession();
        this._emit();
        return {
          status: 'retry_pending',
          opId: op.opId,
          attempts: op.attempts,
          error: op.lastError,
          cursor: this._state.cursor,
        };
      }
      if (err?.code === 'DEVICE_REVOKED') {
        op.status = 'failed';
        op.lastError = redactSecrets(err.message);
        this._persistSession();
        this._emit();
      } else if (err?.code !== 'OP_IDEMPOTENCY_VIOLATION') {
        // Erro permanente (ex.: validação/reuso rejeitado): remove ou marca falha sem alterar cursor
        op.status = 'failed';
        op.lastError = redactSecrets(err?.message || 'Envio rejeitado.');
        this._persistSession();
        this._emit();
      }
      throw err;
    }
  }

  async retryPendingOp(opId) {
    const op = this._state.outbox.find((item) => item.opId === opId);
    if (!op) {
      throw new SyncHttpError('Operação pendente não encontrada.', { code: 'OP_NOT_FOUND' });
    }
    return this._executeOutboxOp(op);
  }

  async retryAllPendingOps() {
    const ops = [...this._state.outbox];
    const results = [];
    for (const op of ops) {
      try {
        const res = await this._executeOutboxOp(op);
        results.push({ opId: op.opId, ...res });
      } catch (err) {
        results.push({ opId: op.opId, status: 'error', error: redactSecrets(err?.message || 'Erro ao reenviar.') });
      }
    }
    return results;
  }

  discardPendingOp(opId) {
    const before = this._state.outbox.length;
    this._state.outbox = this._state.outbox.filter((item) => item.opId !== opId);
    if (this._state.outbox.length !== before) {
      this._persistSession();
      this._emit();
      return true;
    }
    return false;
  }

  async resolveConflictKeepLocal(docId) {
    const conflict = this._state.conflicts[docId];
    if (!conflict) {
      throw new SyncHttpError('Conflito não encontrado para este documento.', { code: 'CONFLICT_NOT_FOUND' });
    }
    const nextBase = conflict.remoteDocument ? conflict.remoteDocument.version : 0;
    const res = await this.pushQueueDocument({
      docId,
      baseVersion: nextBase,
      body: conflict.localOp.deleted ? null : conflict.localOp.body,
      deleted: conflict.localOp.deleted,
    });
    if (res.status === 'retry_pending') {
      delete this._state.conflicts[docId];
      this._persistSession();
      this._emit();
    }
    return res;
  }

  resolveConflictAcceptRemote(docId) {
    const conflict = this._state.conflicts[docId];
    if (!conflict) {
      throw new SyncHttpError('Conflito não encontrado para este documento.', { code: 'CONFLICT_NOT_FOUND' });
    }
    const remoteDoc = conflict.remoteDocument || null;
    if (remoteDoc) {
      this._state.documents[remoteDoc.id] = remoteDoc;
    }
    delete this._state.conflicts[docId];
    this._persistSession();
    this._emit();
    return {
      ok: true,
      remoteDocument: remoteDoc,
    };
  }

  // ===== Transporte RPC genérico vinculado ao perfil/dispositivo ativo (0.2.2 / 0.2.4) =====

  async callLinkedRpc(method, params = {}) {
    this._assertLinked();
    const cleanMethod = String(method || '').trim();
    const allowedRpc = /^(connect_(presence|devices|send|status|poll|ack|revoke)|org_list|share_(list|publish|get|remove))$/.test(cleanMethod);
    if (!allowedRpc) {
      throw new SyncHttpError('Nome de função RPC inválido.', { code: 'INVALID_RPC_NAME' });
    }
    const body = params && typeof params === 'object' && !Array.isArray(params) ? { ...params } : {};
    body.p_profile = this._state.activeProfile.id;
    body.p_device = this._state.activeDeviceId;
    const result = await this._callRpc(`ouvira_${cleanMethod}`, body);
    this._assertLinked();
    if (this._state.activeProfile.id !== body.p_profile || this._state.activeDeviceId !== body.p_device) {
      throw new SyncHttpError('O vínculo mudou durante a solicitação.', { code: 'LINK_CHANGED' });
    }
    return result;
  }

  notifyDeviceRevoked(deviceId) {
    if (!isUuid(deviceId)) return;
    this._markDeviceRevoked(deviceId);
    this._persistSession();
    this._emit();
  }
}
