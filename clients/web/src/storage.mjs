/**
 * Persistência local do Ouvira Web (checkpoint/retomada, preferências, favoritas, histórico e FileSystemHandles em IndexedDB).
 */

const CHECKPOINT_KEY = 'ouvira.web.checkpoint.v1';
const PREFS_KEY = 'ouvira.web.prefs.v1';
const FAVORITES_KEY = 'ouvira.web.favorites.v1';
const HISTORY_KEY = 'ouvira.web.history.v1';
const SESSION_META_KEY = 'ouvira.web.connect.host.v1';

const DB_NAME = 'ouvira-web-local';
const DB_VERSION = 1;
const STORE_HANDLES = 'handles';

const memoryStore = new Map();

function getBrowserLocalStorage() {
  try {
    if (typeof globalThis !== 'undefined' && globalThis.localStorage) {
      return globalThis.localStorage;
    }
  } catch {
    // Armazenamento local bloqueado pelo navegador (ex.: modo restrito ou política de privacidade)
  }
  return null;
}

function safeReadItem(key) {
  const storage = getBrowserLocalStorage();
  if (storage) {
    try {
      const value = storage.getItem(key);
      if (value !== null) return value;
    } catch {
      // Continua com fallback em memória
    }
  }
  return memoryStore.has(key) ? memoryStore.get(key) : null;
}

function safeWriteItem(key, value) {
  const text = String(value);
  memoryStore.set(key, text);
  const storage = getBrowserLocalStorage();
  if (!storage) return false;
  try {
    storage.setItem(key, text);
    return true;
  } catch {
    return false;
  }
}

function defaultOrigin() {
  try {
    if (typeof window !== 'undefined' && window.location?.origin && window.location.origin !== 'null') {
      return window.location.origin;
    }
  } catch {
    // Contexto sem location acessível
  }
  return '';
}

function safeParse(raw, fallback) {
  try {
    return raw ? JSON.parse(raw) : fallback;
  } catch {
    return fallback;
  }
}

export function loadPrefs() {
  const parsed = safeParse(safeReadItem(PREFS_KEY), {});
  const safeObj = parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  const dismissedMap = safeObj.welcomeDismissedByScope
    && typeof safeObj.welcomeDismissedByScope === 'object'
    && !Array.isArray(safeObj.welcomeDismissedByScope)
    ? safeObj.welcomeDismissedByScope
    : {};
  return {
    theme: 'escuro',
    volume: 0.85,
    eqPreset: 'Padrão',
    eqGains: [0, 0, 0, 0, 0],
    volumeUniform: false,
    crossfadeSec: 0,
    deviceName: 'Ouvira Web',
    connectBaseUrl: defaultOrigin(),
    ...safeObj,
    welcomeDismissedByScope: { ...dismissedMap },
  };
}

export function savePrefs(prefs) {
  return safeWriteItem(PREFS_KEY, JSON.stringify(prefs));
}

export function loadCheckpoint() {
  return safeParse(safeReadItem(CHECKPOINT_KEY), null);
}

export function saveCheckpoint(checkpoint) {
  return safeWriteItem(CHECKPOINT_KEY, JSON.stringify(checkpoint));
}

function favoritesKey(scopeId) {
  return scopeId === 'guest' ? FAVORITES_KEY : `${FAVORITES_KEY}.${scopeId}`;
}

export function loadFavorites(scopeId = 'guest') {
  const parsed = safeParse(safeReadItem(favoritesKey(scopeId)), []);
  return new Set(Array.isArray(parsed) ? parsed : []);
}

export function saveFavorites(set, scopeId = 'guest') {
  return safeWriteItem(favoritesKey(scopeId), JSON.stringify([...set]));
}

export function loadHistory() {
  const parsed = safeParse(safeReadItem(HISTORY_KEY), []);
  return Array.isArray(parsed) ? parsed : [];
}

export function saveHistory(list) {
  return safeWriteItem(HISTORY_KEY, JSON.stringify((Array.isArray(list) ? list : []).slice(0, 120)));
}

export function loadHostSessionMeta() {
  return safeParse(safeReadItem(SESSION_META_KEY), null);
}

export function saveHostSessionMeta(meta) {
  return safeWriteItem(SESSION_META_KEY, JSON.stringify(meta));
}

function openDb() {
  return new Promise((resolve) => {
    let idb;
    try {
      idb = typeof indexedDB !== 'undefined' ? indexedDB : null;
    } catch {
      resolve(null);
      return;
    }
    if (!idb || typeof idb.open !== 'function') {
      resolve(null);
      return;
    }
    try {
      const req = idb.open(DB_NAME, DB_VERSION);
      req.onupgradeneeded = () => {
        const db = req.result;
        if (!db.objectStoreNames.contains(STORE_HANDLES)) {
          db.createObjectStore(STORE_HANDLES, { keyPath: 'id' });
        }
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => resolve(null);
    } catch {
      resolve(null);
    }
  });
}

export async function saveDirectoryHandle(id, name, handle) {
  const db = await openDb();
  if (!db) return false;
  try {
    await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_HANDLES, 'readwrite');
      tx.objectStore(STORE_HANDLES).put({ id, name, handle, savedAt: Date.now() });
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error);
    });
    return true;
  } catch {
    return false;
  }
}

export async function listSavedDirectoryHandles() {
  const db = await openDb();
  if (!db) return [];
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_HANDLES, 'readonly');
      const req = tx.objectStore(STORE_HANDLES).getAll();
      req.onsuccess = () => resolve(req.result || []);
      req.onerror = () => reject(req.error);
    });
  } catch {
    return [];
  }
}

export async function removeDirectoryHandle(id) {
  const db = await openDb();
  if (!db) return false;
  try {
    await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE_HANDLES, 'readwrite');
      tx.objectStore(STORE_HANDLES).delete(id);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error);
    });
    return true;
  } catch {
    return false;
  }
}
