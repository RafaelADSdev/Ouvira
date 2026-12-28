import { isLocalAuthorizedAudioSource } from './offline-downloads.mjs';

/**
 * O acesso a arquivos abertos para o DJ vale no escopo que os escolheu.
 * Cópias gerenciadas são consultadas no cofre existente.
 */
export class DjAudio {
  constructor({ store, downloads, getTrack }) {
    this.store = store;
    this.downloads = downloads;
    this.getTrack = getTrack;
    this.files = new Map();
  }

  grant(token, track) {
    if (token !== this.store.token || !isLocalAuthorizedAudioSource(track)) return;
    if (!this.files.has(token.scopeId)) this.files.set(token.scopeId, new Map());
    this.files.get(token.scopeId).set(track.recordingId, track.file);
  }

  canAccess(token) {
    return token === this.store.token && this.downloads.getScope().scopeId === token.scopeId;
  }

  getSource(token, id, { offlineOnly = false } = {}) {
    if (!this.canAccess(token)) return null;
    const track = this.getTrack(id);
    if (!track || track.available === false || track.localAuthorized === false) return null;
    const offline = this.downloads.hasCopy(id);
    const file = this.files.get(token.scopeId)?.get(id);
    if (!offlineOnly && file && isLocalAuthorizedAudioSource({ ...track, file })) {
      return { track, blob: file, offline };
    }
    if (offline) return { track, blob: null, offline };
    return null;
  }

  eligible(library, token) {
    return library.flatMap((track) => {
      const source = this.getSource(token, track.recordingId);
      return source ? [{ ...track, offline: source.offline }] : [];
    });
  }

  async resolve(token, id, options) {
    const source = this.getSource(token, id, options);
    if (!source) return null;
    if (source.blob) return { blob: source.blob, fromOffline: false };
    let loaded;
    try {
      loaded = await this.downloads.getPlayableBlob(id, { expectedScopeId: token.scopeId });
    } catch {
      return null;
    }
    if (!this.canAccess(token) || !this.downloads.hasCopy(id) || loaded?.meta?.scopeId !== token.scopeId
        || loaded.meta.recordingId !== id || !loaded.meta.managed
        || !isLocalAuthorizedAudioSource({ file: loaded.blob })) return null;
    return { blob: loaded.blob, fromOffline: true };
  }
}

export async function prepareDjPlayback(ids, { audio, token, offlineOnly, isCurrent }) {
  const tracks = [];
  for (const id of new Set(ids)) {
    if (!isCurrent()) return null;
    const source = await audio.resolve(token, id, { offlineOnly });
    if (!isCurrent()) return null;
    const track = audio.getSource(token, id, { offlineOnly })?.track;
    if (!source || !track) continue;
    tracks.push(track);
  }
  return { tracks };
}

export function applyDjPlayback(queue, items, { token, offlineOnly, positionMs, label }) {
  if (!items.length) return false;
  const previous = queue.temporaryPlayback;
  if (!previous && queue.current) queue.positionMs = positionMs;
  const snapshotId = previous?.snapshotId
    ?? queue.saveSnapshot('Antes do Ouvira DJ')?.snapshotId;
  queue.setQueue(items, 0);
  // A sessão começa na ordem da prévia e percorre a seleção uma vez.
  if (queue.shuffle) queue.setShuffle(false);
  if (queue.repeat !== 'off') queue.setRepeat('off');
  queue.temporaryPlayback = { token, offlineOnly, snapshotId, label };
  return true;
}

export function restoreBeforeDj(queue) {
  const { snapshotId } = queue.temporaryPlayback;
  if (snapshotId && queue.restoreSnapshot(snapshotId)) return true;
  queue.setQueue([]);
  return false;
}
