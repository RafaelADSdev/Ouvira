/**
 * Experiência de primeiro uso dispensável, compromissos de privacidade
 * e diagnóstico local de recursos do Ouvira Web 1.0.0.
 *
 * Regras de projeto:
 * - Zero chamadas de rede (sem fetch, XHR, WebSocket, EventSource ou sendBeacon).
 * - Zero telemetria e zero dados pessoais (sem e-mail, tokens, caminhos locais ou identificadores externos).
 * - Tolerante a armazenamento bloqueado ou indisponível (localStorage, sessionStorage, IndexedDB).
 * - Compatível com Browser ESM e testes Node sem dependências externas.
 */

import { WEB_VERSION } from './sync-contract.mjs';

const PROBE_KEY = '__ouvira_web_diag_probe__';

export const PRIVACY_GUARANTEES = Object.freeze([
  Object.freeze({
    id: 'zero-telemetry',
    title: 'Zero telemetria e zero rastreamento',
    detail: 'O Ouvira Web não coleta métricas de uso, não usa scripts de terceiros e não envia relatórios em segundo plano.',
  }),
  Object.freeze({
    id: 'no-auto-network',
    title: 'Sem rede automática para sua biblioteca',
    detail: 'Boas-vindas, reprodução local, configurações e diagnóstico funcionam 100% no navegador. Conta, sincronização e busca oficial só ocorrem quando você aciona.',
  }),
  Object.freeze({
    id: 'local-audio',
    title: 'Seus arquivos permanecem no aparelho',
    detail: 'Músicas, letras (.lrc) e pastas selecionadas são lidas localmente, sem upload silencioso. Cópias offline no IndexedDB exigem consentimento explícito.',
  }),
  Object.freeze({
    id: 'scoped-profiles',
    title: 'Visitante e perfis isolados',
    detail: 'Favoritas, filas, equalizador, Minha escuta e downloads ficam separados por escopo ativo e podem ser limpos a qualquer momento.',
  }),
]);

export function sanitizeScopeDisplay(scopeLabel) {
  const raw = String(scopeLabel ?? '').trim();
  if (!raw) return 'Visitante local';
  if (/@|https?:\/\/|file:\/\/|[a-z]:\\|\/users\/|\/home\/|bearer\s+/i.test(raw)) {
    return 'Perfil ativo';
  }
  return raw.slice(0, 64);
}

export function normalizeScopeKey(scopeId) {
  const raw = String(scopeId ?? '').trim();
  return raw ? raw.slice(0, 80) : 'guest';
}

export function isWelcomeDismissed(prefs, scopeId = 'guest') {
  const key = normalizeScopeKey(scopeId);
  const map = prefs?.welcomeDismissedByScope;
  if (map && typeof map === 'object' && !Array.isArray(map)) {
    return map[key] === true;
  }
  return false;
}

export function setWelcomeDismissed(prefs, scopeId = 'guest', dismissed = true) {
  const key = normalizeScopeKey(scopeId);
  const prev = prefs?.welcomeDismissedByScope;
  const nextMap = prev && typeof prev === 'object' && !Array.isArray(prev) ? { ...prev } : {};
  if (dismissed) {
    nextMap[key] = true;
  } else {
    delete nextMap[key];
  }
  return nextMap;
}

export function shouldShowFirstUseGuide({
  libraryCount = 0,
  searchQuery = '',
  activeView = 'songs',
  dismissed = false,
} = {}) {
  return activeView === 'songs'
    && Number(libraryCount) === 0
    && String(searchQuery ?? '').trim().length === 0
    && dismissed !== true;
}

export function buildFirstUseGuide({
  scopeLabel = 'Visitante local',
  storageDegraded = false,
} = {}) {
  const safeScope = sanitizeScopeDisplay(scopeLabel);
  return {
    version: WEB_VERSION,
    eyebrow: `Ouvira Web ${WEB_VERSION} · Primeiro uso`,
    title: 'Sua biblioteca local, privada e pronta para ouvir',
    subtitle: `Você está em ${safeScope}. Abra músicas do seu aparelho ou teste localmente agora — sem conta obrigatória, sem telemetria e sem rede automática.`,
    storageNotice: storageDegraded
      ? 'O navegador restringiu parte do armazenamento local. Você pode abrir e ouvir músicas normalmente nesta sessão; preferências e retomada ficam em memória até a gravação ser liberada.'
      : null,
    dismissLabel: 'Dispensar guia',
    cards: [
      {
        id: 'files',
        step: '1',
        title: 'Arquivos e pastas locais',
        body: 'Escolha arquivos de áudio, letras (.lrc) ou pastas locais e sincronizadas (Drive, Dropbox, OneDrive e NAS pelo seletor do sistema). Arrastar e soltar também funciona.',
        actions: [
          { id: 'files', label: 'Selecionar arquivos', primary: true },
          { id: 'folder', label: 'Abrir pasta', primary: false },
          { id: 'demo', label: 'Faixas de teste (local)', primary: false },
        ],
      },
      {
        id: 'offline',
        step: '2',
        title: 'Reprodução offline',
        body: 'No Modo Viagem, você pode autorizar cópias locais gerenciadas no IndexedDB para ouvir novamente sem precisar reabrir os arquivos a cada visita.',
        actions: [
          { id: 'go-downloads', label: 'Downloads e Modo Viagem', primary: false },
        ],
      },
      {
        id: 'settings',
        step: '3',
        title: 'Configurações, tema e diagnóstico',
        body: 'Personalize equalizador de 5 bandas, volume uniforme, tema visual (Escuro, AMOLED ou Claro) e confira privacidade e recursos do navegador.',
        actions: [
          { id: 'go-audio', label: 'Central de áudio', primary: false },
          { id: 'open-about', label: 'Versão, privacidade e diagnóstico', primary: false },
        ],
      },
    ],
  };
}

export function formatBytesCompactPt(bytes) {
  const n = Number(bytes);
  if (!Number.isFinite(n) || n < 0) return 'Indisponível';
  if (n < 1024) return `${Math.round(n)} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let value = n / 1024;
  let unitIdx = 0;
  while (value >= 1024 && unitIdx < units.length - 1) {
    value /= 1024;
    unitIdx += 1;
  }
  const decimals = value >= 100 ? 0 : 1;
  return `${value.toFixed(decimals).replace('.', ',')} ${units[unitIdx]}`;
}

function probeWebStorageArea(getter) {
  try {
    const area = getter();
    if (!area || typeof area.getItem !== 'function' || typeof area.setItem !== 'function' || typeof area.removeItem !== 'function') {
      return { ok: false, reason: 'missing' };
    }
    area.setItem(PROBE_KEY, '1');
    const readBack = area.getItem(PROBE_KEY);
    area.removeItem(PROBE_KEY);
    return readBack === '1' ? { ok: true, reason: 'ok' } : { ok: false, reason: 'mismatch' };
  } catch (err) {
    const name = err?.name || 'Error';
    return {
      ok: false,
      reason: name === 'QuotaExceededError' ? 'quota' : 'blocked',
    };
  }
}

function probeIndexedDbSupport(env) {
  if (env.indexedDbFailed === true) {
    return { ok: false, reason: 'blocked' };
  }
  try {
    const idb = typeof env.getIndexedDb === 'function'
      ? env.getIndexedDb()
      : ('indexedDB' in env ? env.indexedDB : globalThis.indexedDB);
    if (!idb || typeof idb.open !== 'function') {
      return { ok: false, reason: 'missing' };
    }
    return { ok: true, reason: 'ok' };
  } catch {
    return { ok: false, reason: 'blocked' };
  }
}

async function probeStorageEstimate(env) {
  try {
    const storageManager = 'storageManager' in env
      ? env.storageManager
      : (typeof env.navigator !== 'undefined' ? env.navigator?.storage : globalThis.navigator?.storage);
    if (!storageManager || typeof storageManager.estimate !== 'function') {
      return {
        available: false,
        usageBytes: null,
        quotaBytes: null,
        persisted: null,
        label: 'Estimativa indisponível neste navegador',
      };
    }
    const est = await storageManager.estimate();
    const usage = Number.isFinite(Number(est?.usage)) ? Math.max(0, Number(est.usage)) : null;
    const quota = Number.isFinite(Number(est?.quota)) ? Math.max(0, Number(est.quota)) : null;
    let persisted = null;
    if (typeof storageManager.persisted === 'function') {
      try {
        persisted = Boolean(await storageManager.persisted());
      } catch {
        persisted = null;
      }
    }
    const usageText = usage !== null ? formatBytesCompactPt(usage) : 'Uso desconhecido';
    const quotaText = quota !== null ? formatBytesCompactPt(quota) : 'Cota desconhecida';
    const persistSuffix = persisted === true ? ' · persistente' : '';
    return {
      available: true,
      usageBytes: usage,
      quotaBytes: quota,
      persisted,
      label: `${usageText} usados de ${quotaText}${persistSuffix}`,
    };
  } catch {
    return {
      available: false,
      usageBytes: null,
      quotaBytes: null,
      persisted: null,
      label: 'Estimativa bloqueada pelo navegador',
    };
  }
}

/**
 * Executa diagnóstico 100% local das capacidades do navegador relevantes ao Ouvira Web.
 * Sem chamadas de rede, sem leitura de dados pessoais e sem gravação permanente.
 */
export async function probeLocalCapabilities(env = {}) {
  const nowFn = typeof env.nowFn === 'function' ? env.nowFn : () => Date.now();
  const win = 'window' in env ? env.window : (typeof window !== 'undefined' ? window : globalThis);
  const nav = 'navigator' in env ? env.navigator : (typeof navigator !== 'undefined' ? navigator : {});

  const localRes = probeWebStorageArea(() => (
    typeof env.getLocalStorage === 'function'
      ? env.getLocalStorage()
      : ('localStorage' in env ? env.localStorage : globalThis.localStorage)
  ));
  const sessionRes = probeWebStorageArea(() => (
    typeof env.getSessionStorage === 'function'
      ? env.getSessionStorage()
      : ('sessionStorage' in env ? env.sessionStorage : globalThis.sessionStorage)
  ));
  const idbRes = probeIndexedDbSupport(env);
  const estimate = await probeStorageEstimate(env);

  let hasWebAudio = false;
  try {
    hasWebAudio = Boolean(
      'supportsWebAudio' in env
        ? env.supportsWebAudio
        : (win?.AudioContext || win?.webkitAudioContext || globalThis.AudioContext || globalThis.webkitAudioContext),
    );
  } catch {
    hasWebAudio = false;
  }

  let hasDirectoryPicker = false;
  try {
    hasDirectoryPicker = Boolean(
      'supportsDirectoryPicker' in env
        ? env.supportsDirectoryPicker
        : typeof win?.showDirectoryPicker === 'function',
    );
  } catch {
    hasDirectoryPicker = false;
  }

  let hasMediaSession = false;
  try {
    hasMediaSession = Boolean(
      'supportsMediaSession' in env
        ? env.supportsMediaSession
        : (nav && 'mediaSession' in nav && nav.mediaSession),
    );
  } catch {
    hasMediaSession = false;
  }

  let hasOutputSelection = false;
  try {
    hasOutputSelection = Boolean(
      'supportsOutputSelection' in env
        ? env.supportsOutputSelection
        : (
          typeof globalThis.HTMLMediaElement?.prototype?.setSinkId === 'function'
          || typeof globalThis.AudioContext?.prototype?.setSinkId === 'function'
        ),
    );
  } catch {
    hasOutputSelection = false;
  }

  const hasRemotePlayback = Boolean(env.supportsRemotePlayback);

  let hasMic = false;
  try {
    hasMic = Boolean(
      'supportsMicrophone' in env
        ? env.supportsMicrophone
        : typeof nav?.mediaDevices?.getUserMedia === 'function',
    );
  } catch {
    hasMic = false;
  }

  const items = [
    {
      id: 'local-storage',
      label: 'Preferências e filas (localStorage)',
      status: localRes.ok ? 'ok' : 'unavailable',
      statusLabel: localRes.ok ? 'Disponível' : 'Indisponível',
      detail: localRes.ok
        ? 'Preferências, tema, favoritas, filas nomeadas e retomada podem ser salvos localmente.'
        : (localRes.reason === 'quota'
          ? 'Sem espaço disponível no armazenamento local. O player segue funcional em memória.'
          : 'Bloqueado ou indisponível neste navegador. O player segue funcional em memória nesta aba.'),
    },
    {
      id: 'session-storage',
      label: 'Sessão temporária da aba (sessionStorage)',
      status: sessionRes.ok ? 'ok' : 'unavailable',
      statusLabel: sessionRes.ok ? 'Disponível' : 'Indisponível',
      detail: sessionRes.ok
        ? 'Sessões temporárias da aba (como pareamento remoto opcional) funcionam normalmente.'
        : 'Indisponível nesta aba; qualquer estado temporário permanece apenas em memória.',
    },
    {
      id: 'indexed-db',
      label: 'Banco offline local (IndexedDB)',
      status: idbRes.ok ? 'ok' : 'unavailable',
      statusLabel: idbRes.ok ? 'Disponível' : 'Indisponível',
      detail: idbRes.ok
        ? 'Cópias offline do Modo Viagem, capas personalizadas e pastas lembradas estão suportadas.'
        : 'Bloqueado ou indisponível. Reprodução de arquivos abertos continua funcionando sem cópias offline.',
    },
    {
      id: 'storage-estimate',
      label: 'Espaço local estimado (Storage API)',
      status: estimate.available ? 'ok' : 'fallback',
      statusLabel: estimate.available ? 'Disponível' : 'Limitado',
      detail: estimate.label,
    },
    {
      id: 'web-audio',
      label: 'Processamento de áudio local (Web Audio)',
      status: hasWebAudio ? 'ok' : 'fallback',
      statusLabel: hasWebAudio ? 'Disponível' : 'Básico',
      detail: hasWebAudio
        ? 'Equalizador de 5 bandas e volume uniforme local ativos neste navegador.'
        : 'Reprodução HTML5 básica ativa; equalizador e volume uniforme exigem Web Audio.',
    },
    {
      id: 'directory-picker',
      label: 'Acesso direto a pastas (File System Access)',
      status: hasDirectoryPicker ? 'ok' : 'fallback',
      statusLabel: hasDirectoryPicker ? 'Disponível' : 'Alternativa ativa',
      detail: hasDirectoryPicker
        ? 'Permite abrir e lembrar pastas locais com reabertura autorizada.'
        : 'Usa o seletor padrão de arquivos e pastas do navegador (compatível com todos os navegadores).',
    },
    {
      id: 'output-selection',
      label: 'Seleção de saída de áudio',
      status: hasOutputSelection ? 'ok' : 'fallback',
      statusLabel: hasOutputSelection ? 'Disponível' : 'Padrão do sistema',
      detail: hasOutputSelection
        ? 'Permite alternar saídas de áudio autorizadas na Central de áudio.'
        : 'Reproduz na saída padrão do sistema; perfis manuais de equalizador seguem disponíveis.',
    },
    {
      id: 'media-session',
      label: 'Controles de mídia do sistema (Media Session)',
      status: hasMediaSession ? 'ok' : 'unavailable',
      statusLabel: hasMediaSession ? 'Disponível' : 'Indisponível',
      detail: hasMediaSession
        ? 'Teclas multimídia e tela de bloqueio podem controlar a reprodução local.'
        : 'Controles de mídia nativos não expostos neste navegador.',
    },
    {
      id: 'remote-playback',
      label: 'Reprodução remota (Remote Playback API)',
      status: hasRemotePlayback ? 'ok' : 'unavailable',
      statusLabel: hasRemotePlayback ? 'Disponível' : 'Indisponível',
      detail: hasRemotePlayback
        ? 'Receptores compatíveis podem ser escolhidos sob sua ação na barra do player.'
        : 'API não suportada neste navegador; Ouvira Connect local continua disponível.',
    },
    {
      id: 'microphone',
      label: 'Microfone para reconhecimento local',
      status: hasMic ? 'ok' : 'fallback',
      statusLabel: hasMic ? 'Disponível (sob permissão)' : 'Somente arquivo',
      detail: hasMic
        ? 'Reconhecimento acústico local pode escutar o microfone somente quando você autorizar.'
        : 'Microfone indisponível; você ainda pode identificar trechos por arquivo de áudio local.',
    },
  ];

  let availableCount = 0;
  let fallbackCount = 0;
  let unavailableCount = 0;
  for (const item of items) {
    if (item.status === 'ok') availableCount += 1;
    else if (item.status === 'fallback') fallbackCount += 1;
    else unavailableCount += 1;
  }

  return {
    version: WEB_VERSION,
    checkedAt: nowFn(),
    storageDegraded: !localRes.ok || !idbRes.ok,
    localStorageOk: localRes.ok,
    sessionStorageOk: sessionRes.ok,
    indexedDbOk: idbRes.ok,
    summary: {
      total: items.length,
      availableCount,
      fallbackCount,
      unavailableCount,
    },
    storageEstimate: estimate,
    items,
  };
}

export function buildAboutDiagnosticsModel({
  diagnostics = null,
  scopeLabel = 'Visitante local',
  libraryCount = 0,
  offlineCount = 0,
  welcomeDismissed = false,
  theme = 'escuro',
} = {}) {
  const safeScope = sanitizeScopeDisplay(scopeLabel);
  const safeTracks = Math.max(0, Math.trunc(Number(libraryCount) || 0));
  const safeOffline = Math.max(0, Math.trunc(Number(offlineCount) || 0));
  const safeTheme = ['escuro', 'amoled', 'claro'].includes(theme) ? theme : 'escuro';

  return {
    appName: 'Ouvira Web',
    version: WEB_VERSION,
    scopeLabel: safeScope,
    libraryCount: safeTracks,
    offlineCount: safeOffline,
    welcomeDismissed: Boolean(welcomeDismissed),
    theme: safeTheme,
    privacy: PRIVACY_GUARANTEES,
    diagnostics,
    quickActions: [
      { id: 'files', label: 'Selecionar arquivos', group: 'arquivos', primary: true },
      { id: 'folder', label: 'Abrir pasta', group: 'arquivos', primary: false },
      { id: 'demo', label: 'Faixas de teste (local)', group: 'arquivos', primary: false },
      { id: 'go-downloads', label: 'Downloads e Modo Viagem', group: 'offline', primary: false },
      { id: 'go-audio', label: 'Central de áudio', group: 'config', primary: false },
      { id: 'go-library', label: 'Central de biblioteca', group: 'config', primary: false },
      { id: 'go-sync', label: 'Perfis e conta (opcional)', group: 'config', primary: false },
    ],
  };
}
