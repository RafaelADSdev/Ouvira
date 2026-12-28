/**
 * Testes comportamentais do Ouvira Web 1.0.0:
 * - Experiência de primeiro uso elegante e dispensável na biblioteca vazia (isolada por escopo).
 * - Acesso permanente à versão 1.0.0, compromissos de privacidade e diagnóstico local de recursos.
 * - Zero rede automática, zero dados pessoais e zero telemetria.
 * - Resiliência na inicialização com localStorage, sessionStorage e IndexedDB bloqueados ou corrompidos.
 * - Preservação da navegação 0.9.0 (4 grupos, 17 seções), perfis e temas visuais.
 */

import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { WEB_VERSION } from '../../web/src/sync-contract.mjs';
import {
  PRIVACY_GUARANTEES,
  buildAboutDiagnosticsModel,
  buildFirstUseGuide,
  formatBytesCompactPt,
  isWelcomeDismissed,
  probeLocalCapabilities,
  sanitizeScopeDisplay,
  setWelcomeDismissed,
  shouldShowFirstUseGuide,
} from '../../web/src/welcome-diagnostics.mjs';
import {
  listSavedDirectoryHandles,
  loadCheckpoint,
  loadFavorites,
  loadHistory,
  loadHostSessionMeta,
  loadPrefs,
  removeDirectoryHandle,
  saveCheckpoint,
  saveDirectoryHandle,
  saveFavorites,
  saveHistory,
  saveHostSessionMeta,
  savePrefs,
} from '../../web/src/storage.mjs';
import { LibraryStore } from '../../web/src/library-store.mjs';
import { NamedQueues } from '../../web/src/named-queues.mjs';
import { DjStore } from '../../web/src/dj-store.mjs';
import { IndexedDbOfflineVault, OfflineDownloadsManager } from '../../web/src/offline-downloads.mjs';
import { ListeningInsightsManager } from '../../web/src/listening-insights.mjs';
import { PlaylistIntegrationsStore } from '../../web/src/playlist-integrations.mjs';
import { OuviraSyncClient } from '../../web/src/sync-client.mjs';
import { loadLibraryArtwork } from '../../web/src/library-artwork.mjs';
import { NAV_GROUPS, allNavIds } from '../../web/src/nav-catalog.mjs';
import { OuviraWebApp } from '../../web/src/app.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WEB_DIR = path.resolve(__dirname, '..', '..', 'web');

function makeMemoryStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    size: () => map.size,
  };
}

test('1.0.0 Primeiro uso dispensável: aparece só na biblioteca vazia, isola perfis e oferece ações úteis', () => {
  assert.equal(WEB_VERSION, '1.0.0');

  // Exibição condicional estrita
  assert.equal(shouldShowFirstUseGuide({ libraryCount: 0, searchQuery: '', activeView: 'songs', dismissed: false }), true);
  assert.equal(shouldShowFirstUseGuide({ libraryCount: 3, searchQuery: '', activeView: 'songs', dismissed: false }), false);
  assert.equal(shouldShowFirstUseGuide({ libraryCount: 0, searchQuery: 'jazz', activeView: 'songs', dismissed: false }), false);
  assert.equal(shouldShowFirstUseGuide({ libraryCount: 0, searchQuery: '', activeView: 'downloads', dismissed: false }), false);
  assert.equal(shouldShowFirstUseGuide({ libraryCount: 0, searchQuery: '', activeView: 'songs', dismissed: true }), false);

  // Dispensar e reativar isolado por escopo (visitante vs perfis)
  const prefs = { welcomeDismissedByScope: {} };
  assert.equal(isWelcomeDismissed(prefs, 'guest'), false);
  assert.equal(isWelcomeDismissed(prefs, 'profile:a'), false);

  prefs.welcomeDismissedByScope = setWelcomeDismissed(prefs, 'guest', true);
  assert.equal(isWelcomeDismissed(prefs, 'guest'), true);
  assert.equal(isWelcomeDismissed(prefs, 'profile:a'), false);

  prefs.welcomeDismissedByScope = setWelcomeDismissed(prefs, 'guest', false);
  assert.equal(isWelcomeDismissed(prefs, 'guest'), false);

  // Conteúdo e ações úteis (arquivos, offline, configurações e privacidade/diagnóstico)
  const guide = buildFirstUseGuide({ scopeLabel: 'Visitante local', storageDegraded: false });
  assert.equal(guide.version, '1.0.0');
  assert.equal(guide.storageNotice, null);
  const actionIds = guide.cards.flatMap((c) => c.actions.map((a) => a.id));
  assert.deepEqual(actionIds, ['files', 'folder', 'demo', 'go-downloads', 'go-audio', 'open-about']);

  // Aviso calmo quando o armazenamento está restrito
  const degradedGuide = buildFirstUseGuide({ scopeLabel: 'Perfil Casa', storageDegraded: true });
  assert.match(degradedGuide.storageNotice, /em memória/i);
});

test('1.0.0 Diagnóstico local de recursos e privacidade: sem rede automática, sem dados pessoais e sem telemetria', async (t) => {
  const origFetch = globalThis.fetch;
  globalThis.fetch = () => {
    throw new Error('Rede não pode ser acionada durante diagnóstico local.');
  };
  t.after(() => {
    globalThis.fetch = origFetch;
  });

  // Cenário completo disponível
  const ls = makeMemoryStorage();
  const ss = makeMemoryStorage();
  const fullDiag = await probeLocalCapabilities({
    localStorage: ls,
    sessionStorage: ss,
    indexedDB: { open() {} },
    storageManager: {
      estimate: async () => ({ usage: 12 * 1024 * 1024, quota: 2 * 1024 * 1024 * 1024 }),
      persisted: async () => true,
    },
    supportsWebAudio: true,
    supportsDirectoryPicker: true,
    supportsMediaSession: true,
    supportsOutputSelection: true,
    supportsRemotePlayback: true,
    supportsMicrophone: true,
    nowFn: () => 1_700_000_000_000,
  });

  assert.equal(fullDiag.version, '1.0.0');
  assert.equal(fullDiag.storageDegraded, false);
  assert.equal(fullDiag.localStorageOk, true);
  assert.equal(fullDiag.sessionStorageOk, true);
  assert.equal(fullDiag.indexedDbOk, true);
  assert.equal(fullDiag.summary.availableCount, fullDiag.summary.total);
  assert.equal(fullDiag.summary.unavailableCount, 0);
  // Sonda limpa a própria chave temporária sem deixar resíduos
  assert.equal(ls.size(), 0);
  assert.equal(ss.size(), 0);
  assert.match(fullDiag.storageEstimate.label, /12,0 MB usados de 2,0 GB · persistente/);

  // Cenário com armazenamento bloqueado (SecurityError) e recursos limitados
  const blockedDiag = await probeLocalCapabilities({
    getLocalStorage: () => { throw new DOMException('Blocked', 'SecurityError'); },
    getSessionStorage: () => { throw new DOMException('Blocked', 'SecurityError'); },
    getIndexedDb: () => { throw new DOMException('Blocked', 'SecurityError'); },
    storageManager: {
      estimate: async () => { throw new Error('Storage denied'); },
    },
    supportsWebAudio: false,
    supportsDirectoryPicker: false,
    supportsMediaSession: false,
    supportsOutputSelection: false,
    supportsRemotePlayback: false,
    supportsMicrophone: false,
  });

  assert.equal(blockedDiag.storageDegraded, true);
  assert.equal(blockedDiag.localStorageOk, false);
  assert.equal(blockedDiag.sessionStorageOk, false);
  assert.equal(blockedDiag.indexedDbOk, false);
  assert.ok(blockedDiag.summary.unavailableCount >= 3);
  assert.equal(blockedDiag.items.find((i) => i.id === 'local-storage').status, 'unavailable');
  assert.equal(blockedDiag.items.find((i) => i.id === 'indexed-db').status, 'unavailable');
  assert.equal(blockedDiag.items.find((i) => i.id === 'directory-picker').status, 'fallback');

  // Sanitização contra vazamento de dados pessoais no modelo de Sobre/Privacidade
  assert.equal(sanitizeScopeDisplay('maria@exemplo.com'), 'Perfil ativo');
  assert.equal(sanitizeScopeDisplay('C:\\Users\\Maria\\Musicas'), 'Perfil ativo');
  assert.equal(sanitizeScopeDisplay('https://privado.local/token'), 'Perfil ativo');
  assert.equal(sanitizeScopeDisplay('Perfil Sala'), 'Perfil Sala');

  const about = buildAboutDiagnosticsModel({
    diagnostics: blockedDiag,
    scopeLabel: 'maria@exemplo.com',
    libraryCount: 14,
    offlineCount: 2,
    welcomeDismissed: true,
    theme: 'amoled',
  });
  assert.equal(about.version, '1.0.0');
  assert.equal(about.scopeLabel, 'Perfil ativo');
  assert.equal(about.privacy, PRIVACY_GUARANTEES);
  assert.equal(about.privacy.length, 4);
  assert.equal(about.theme, 'amoled');
  assert.deepEqual(
    about.quickActions.map((a) => a.id),
    ['files', 'folder', 'demo', 'go-downloads', 'go-audio', 'go-library', 'go-sync'],
  );
  assert.equal(formatBytesCompactPt(512), '512 B');
  assert.equal(formatBytesCompactPt(2048), '2,0 KB');
});

test('1.0.0 Inicialização resiliente com localStorage, sessionStorage e IndexedDB bloqueados ou corrompidos', async (t) => {
  const origLocal = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
  const origSession = Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage');
  const origIdb = Object.getOwnPropertyDescriptor(globalThis, 'indexedDB');
  const origWindow = Object.getOwnPropertyDescriptor(globalThis, 'window');

  const throwSecurity = () => {
    const err = new Error('Storage access is denied for this document.');
    err.name = 'SecurityError';
    throw err;
  };

  Object.defineProperty(globalThis, 'localStorage', { configurable: true, get: throwSecurity });
  Object.defineProperty(globalThis, 'sessionStorage', { configurable: true, get: throwSecurity });
  Object.defineProperty(globalThis, 'indexedDB', { configurable: true, get: throwSecurity });
  Object.defineProperty(globalThis, 'window', {
    configurable: true,
    value: {
      get localStorage() { throwSecurity(); },
      get sessionStorage() { throwSecurity(); },
      location: { origin: 'null' },
    },
  });

  t.after(() => {
    const restore = (key, desc) => {
      if (desc) Object.defineProperty(globalThis, key, desc);
      else delete globalThis[key];
    };
    restore('localStorage', origLocal);
    restore('sessionStorage', origSession);
    restore('indexedDB', origIdb);
    restore('window', origWindow);
  });

  // storage.mjs funciona em memória sem lançar
  const prefs = loadPrefs();
  assert.equal(prefs.theme, 'escuro');
  assert.equal(prefs.connectBaseUrl, '');
  prefs.theme = 'amoled';
  prefs.welcomeDismissedByScope = setWelcomeDismissed(prefs, 'guest', true);
  assert.equal(savePrefs(prefs), false);
  assert.equal(loadPrefs().theme, 'amoled');
  assert.equal(isWelcomeDismissed(loadPrefs(), 'guest'), true);

  assert.equal(saveCheckpoint({ queue: [], currentIndex: -1, positionMs: 0 }), false);
  assert.deepEqual(loadCheckpoint(), { queue: [], currentIndex: -1, positionMs: 0 });
  assert.equal(saveFavorites(new Set(['rec_1']), 'guest'), false);
  assert.equal(loadFavorites('guest').has('rec_1'), true);
  assert.equal(saveHistory([{ id: '1' }]), false);
  assert.equal(loadHistory().length, 1);
  assert.equal(saveHostSessionMeta({ sessionId: 'sess_1' }), false);
  assert.equal(loadHostSessionMeta().sessionId, 'sess_1');

  assert.deepEqual(await listSavedDirectoryHandles(), []);
  assert.equal(await saveDirectoryHandle('d1', 'Pasta', {}), false);
  assert.equal(await removeDirectoryHandle('d1'), false);

  // Stores centrais da inicialização sobrevivem a getters bloqueados
  const libraryStore = new LibraryStore({ snapshot: null });
  assert.equal(libraryStore.state.favorites.has('rec_1'), true);
  assert.deepEqual(libraryStore.loadNativeSessions([{ label: 'Sessão' }]), [{ label: 'Sessão' }]);
  assert.equal(libraryStore.saveNativeSessions([]), false);

  const namedQueues = new NamedQueues({ snapshot: null, legacy: null });
  assert.equal(namedQueues.activeId, 'primary');
  assert.equal(namedQueues.read().queues.length, 1);

  const djStore = new DjStore({ initialScope: null });
  assert.equal(djStore.read().playlists.length, 0);

  const listening = new ListeningInsightsManager({ initialScope: null });
  assert.equal(listening.enabled, false);

  const integrations = new PlaylistIntegrationsStore({ initialScope: null });
  assert.deepEqual(integrations.list(), []);

  const syncClient = new OuviraSyncClient({ config: null });
  assert.equal(syncClient.isAuthenticated, false);

  const offline = new OfflineDownloadsManager({ initialScope: null });
  assert.equal(offline.isConsentGranted(), false);
  const vault = new IndexedDbOfflineVault();
  assert.equal(vault.isSupported(), false);
  await assert.rejects(() => vault.listScopeMeta('guest'), /IndexedDB indisponível/);

  await assert.rejects(() => loadLibraryArtwork('guest'), /Storage access is denied|IndexedDB/);

  // Também resiste a JSON corrompido em localStorage sem quebrar inicialização
  const corruptedStorage = {
    getItem: () => '{json-invalido',
    setItem: () => {},
  };
  const corruptedLibrary = new LibraryStore({ snapshot: null, storage: corruptedStorage, legacyFavorites: () => [] });
  assert.equal(corruptedLibrary.state.favorites.size, 0);
  assert.deepEqual(corruptedLibrary.loadNativeSessions(), []);
});

test('1.0.0 Fluxo dispensável na UI: primeiro uso oculta ao dispensar e preserva estado vazio 0.9.0', () => {
  const renderedHtml = [];
  const toasts = [];
  const viewContent = {
    _html: '',
    set innerHTML(val) {
      this._html = val;
      renderedHtml.push(val);
    },
    get innerHTML() {
      return this._html;
    },
    querySelectorAll() {
      return [];
    },
  };

  const app = Object.assign(Object.create(OuviraWebApp.prototype), {
    activeView: 'songs',
    library: [],
    searchQuery: '',
    prefs: { theme: 'escuro', welcomeDismissedByScope: {} },
    localDiagnostics: { storageDegraded: false },
    listening: { scope: { scopeId: 'guest', label: 'Visitante local' } },
    el: { viewContent, aboutDialog: null },
    renderView() {
      this.renderTrackList([], { emptyKind: 'songs' });
    },
    toast(msg) {
      toasts.push(msg);
    },
  });

  // 1. Primeira visita com biblioteca vazia exibe guia de primeiro uso 1.0.0
  app.renderTrackList([], { emptyKind: 'songs' });
  assert.match(viewContent.innerHTML, /id="first-use-guide"/);
  assert.match(viewContent.innerHTML, /id="btn-dismiss-welcome"/);
  assert.match(viewContent.innerHTML, /data-empty-action="go-downloads"/);
  assert.match(viewContent.innerHTML, /data-empty-action="open-about"/);

  // 2. Ao dispensar, alterna para o estado vazio compacto 0.9.0
  app.setCurrentScopeWelcomeDismissed(true);
  assert.match(viewContent.innerHTML, /class="panel empty-state"/);
  assert.doesNotMatch(viewContent.innerHTML, /id="first-use-guide"/);
  assert.equal(toasts.length, 1);

  // 3. Ao reativar no painel permanente de versão/diagnóstico, volta a aparecer na biblioteca vazia
  app.setCurrentScopeWelcomeDismissed(false);
  assert.match(viewContent.innerHTML, /id="first-use-guide"/);
});

test('1.0.0 Estrutura HTML/CSS/módulo puro: acesso permanente, zero rede em welcome-diagnostics.mjs e navegação 0.9.0 preservada', async () => {
  const [indexHtml, cssSource, welcomeMod, manifestRaw] = await Promise.all([
    fs.readFile(path.join(WEB_DIR, 'index.html'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'styles', 'ouvira.css'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'src', 'welcome-diagnostics.mjs'), 'utf8'),
    fs.readFile(path.join(WEB_DIR, 'manifest.webmanifest'), 'utf8'),
  ]);

  const stripComments = (src) => src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  const code = stripComments(welcomeMod);

  // Módulo 1.0.0 estritamente sem rede automática e sem telemetria
  assert.equal(/\bfetch\b|\bXMLHttpRequest\b|\bWebSocket\b|\bEventSource\b|\bsendBeacon\b/.test(code), false);

  // Versão 1.0.0 consistente e sem referências de versão antiga no título/manifesto
  assert.match(indexHtml, /<title>Ouvira Web 1\.0\.0 · Player e biblioteca local<\/title>/);
  assert.match(indexHtml, /Web 1\.0\.0 · Local/);
  assert.match(JSON.parse(manifestRaw).description, /^Ouvira Web 1\.0\.0\b/);

  // Acesso permanente à versão, privacidade e diagnóstico local (desktop + mobile)
  assert.match(indexHtml, /id="btn-brand-about"/);
  assert.match(indexHtml, /id="btn-open-about"/);
  assert.match(indexHtml, /<dialog id="about-diagnostics-dialog"[^>]+aria-labelledby="about-dialog-title"/);
  assert.match(indexHtml, /id="btn-close-about"/);
  assert.match(indexHtml, /id="about-dialog-body"/);

  // Estilos 1.0.0 presentes junto com identidade Manrope e temas
  assert.match(cssSource, /\.first-use-hero/);
  assert.match(cssSource, /\.about-dialog/);
  assert.match(cssSource, /\.diag-badge/);
  assert.match(cssSource, /font-family:\s*'Manrope'/);
  assert.match(cssSource, /\[data-theme="escuro"\]/);
  assert.match(cssSource, /\[data-theme="amoled"\]/);
  assert.match(cssSource, /\[data-theme="claro"\]/);

  // Navegação 0.9.0 intacta (4 grupos, 17 seções)
  assert.equal(NAV_GROUPS.length, 4);
  assert.equal(allNavIds().length, 17);
});
