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

function safeParse(raw, fallback) {
  try {
    return raw ? JSON.parse(raw) : fallback;
  } catch {
    return fallback;
  }
}

export function loadPrefs() {
  return {
    theme: 'escuro',
    volume: 0.85,
    eqPreset: 'Padrão',
    eqGains: [0, 0, 0, 0, 0],
    volumeUniform: false,
    crossfadeSec: 0,
    deviceName: 'Ouvira Web',
    connectBaseUrl: window.location.origin,
    ...safeParse(localStorage.getItem(PREFS_KEY), {}),
  };
}

export function savePrefs(prefs) {
  localStorage.setItem(PREFS_KEY, JSON.stringify(prefs));
}

export function loadCheckpoint() {
  return safeParse(localStorage.getItem(CHECKPOINT_KEY), null);
}

export function saveCheckpoint(checkpoint) {
  localStorage.setItem(CHECKPOINT_KEY, JSON.stringify(checkpoint));
}

function favoritesKey(scopeId) {
  return scopeId === 'guest' ? FAVORITES_KEY : `${FAVORITES_KEY}.${scopeId}`;
}

export function loadFavorites(scopeId = 'guest') {
  return new Set(safeParse(localStorage.getItem(favoritesKey(scopeId)), []));
}

export function saveFavorites(set, scopeId = 'guest') {
  localStorage.setItem(favoritesKey(scopeId), JSON.stringify([...set]));
}

export function loadHistory() {
  return safeParse(localStorage.getItem(HISTORY_KEY), []);
}

export function saveHistory(list) {
  localStorage.setItem(HISTORY_KEY, JSON.stringify(list.slice(0, 120)));
}

export function loadHostSessionMeta() {
  return safeParse(localStorage.getItem(SESSION_META_KEY), null);
}

export function saveHostSessionMeta(meta) {
  localStorage.setItem(SESSION_META_KEY, JSON.stringify(meta));
}

function openDb() {
  return new Promise((resolve, reject) => {
    if (typeof indexedDB === 'undefined') {
      resolve(null);
      return;
    }
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_HANDLES)) {
        db.createObjectStore(STORE_HANDLES, { keyPath: 'id' });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

export async function saveDirectoryHandle(id, name, handle) {
  const db = await openDb();
  if (!db) return;
  await new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_HANDLES, 'readwrite');
    tx.objectStore(STORE_HANDLES).put({ id, name, handle, savedAt: Date.now() });
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
}

export async function listSavedDirectoryHandles() {
  const db = await openDb();
  if (!db) return [];
  return new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_HANDLES, 'readonly');
    const req = tx.objectStore(STORE_HANDLES).getAll();
    req.onsuccess = () => resolve(req.result || []);
    req.onerror = () => reject(req.error);
  });
}

export async function removeDirectoryHandle(id) {
  const db = await openDb();
  if (!db) return;
  await new Promise((resolve, reject) => {
    const tx = db.transaction(STORE_HANDLES, 'readwrite');
    tx.objectStore(STORE_HANDLES).delete(id);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
}
