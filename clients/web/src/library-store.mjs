import { resolveListeningScope } from './listening-insights.mjs';
import { loadFavorites } from './storage.mjs';
import { planLibraryRestore, readLibraryBackup, validateLibraryEdit } from './library-backup.mjs';

const PREFIX = 'ouvira.web.library.v1.';

export class LibraryStore {
  constructor({ snapshot, storage = globalThis.localStorage, legacyFavorites = loadFavorites } = {}) {
    this.storage = storage;
    this.legacyFavorites = legacyFavorites;
    this.setScope(snapshot);
  }

  setScope(snapshot) {
    this.scope = resolveListeningScope(snapshot);
    const owner = this.scope.kind === 'guest' ? '' : String(snapshot.user?.id ?? '').trim().toLowerCase();
    const key = PREFIX + JSON.stringify([owner, this.scope.scopeId]);
    if (this.token?.key === key) return false;
    this.token = Object.freeze({ key });
    this.reload();
    return true;
  }

  reload() {
    const raw = this.storage.getItem(this.token.key);
    const state = raw ? JSON.parse(raw) : {};
    this.state = {
      favorites: new Set(state.favorites ?? this.legacyFavorites(this.scope.scopeId)),
      edits: new Map(state.edits ?? []),
      playlists: state.playlists ?? [],
      sessions: state.sessions ?? [],
    };
  }

  assertScope(token) {
    if (token !== this.token) throw new Error('O perfil mudou. Abra a ação novamente.');
  }

  write(state) {
    const serialized = JSON.stringify({
      ...state,
      favorites: [...state.favorites],
      edits: [...state.edits],
    });
    try {
      this.storage.setItem(this.token.key, serialized);
    } catch {
      throw new Error('O navegador ficou sem espaço ou bloqueou a gravação da biblioteca.');
    }
    this.state = state;
  }

  toggleFavorite(id) {
    this.reload();
    const favorites = new Set(this.state.favorites);
    if (favorites.has(id)) favorites.delete(id);
    else favorites.add(id);
    this.write({ ...this.state, favorites });
  }

  saveEdit(token, track, values) {
    this.assertScope(token);
    this.reload();
    const edits = new Map(this.state.edits);
    if (values === null) edits.delete(track.recordingId);
    else edits.set(track.recordingId, validateLibraryEdit(values));
    this.write({ ...this.state, edits });
  }

  displayTrack(track) {
    const edit = this.state.edits.get(track.recordingId);
    return edit ? { ...track, ...edit } : track;
  }

  preview(token, bytes, context) {
    this.assertScope(token);
    return this.plan(token, readLibraryBackup(bytes), context);
  }

  plan(token, backup, context) {
    this.assertScope(token);
    this.reload();
    return {
      token,
      backup,
      result: planLibraryRestore(backup, {
        ...this.state,
        tracks: context.tracks,
        playlists: [...this.state.playlists, ...context.playlists],
        sessions: [...this.state.sessions, ...context.sessions],
      }),
    };
  }

  restore(preview, context) {
    const fresh = this.plan(preview.token, preview.backup, context);
    if (JSON.stringify(fresh.result) !== JSON.stringify(preview.result)) {
      return { changed: true, preview: fresh };
    }
    const { tracks, playlists, sessions } = fresh.result;
    const favorites = new Set(this.state.favorites);
    const edits = new Map(this.state.edits);
    for (const { id, addFavorite, edit } of tracks) {
      if (addFavorite) favorites.add(id);
      if (edit) edits.set(id, edit);
    }
    this.write({
      favorites,
      edits,
      playlists: this.state.playlists.concat(playlists.flatMap(({ collection }) => collection ? [collection] : [])),
      sessions: this.state.sessions.concat(sessions.flatMap(({ collection }) => collection ? [collection] : [])),
    });
    return { changed: false };
  }

  loadNativeSessions(legacyGuestSessions = []) {
    const raw = this.storage.getItem(this.token.key + '.sessions');
    return raw ? JSON.parse(raw) : (this.scope.kind === 'guest' ? legacyGuestSessions : []);
  }

  saveNativeSessions(sessions) {
    const key = this.token.key + '.sessions';
    const raw = JSON.stringify(sessions);
    try {
      if (this.storage.getItem(key) !== raw) this.storage.setItem(key, raw);
      return true;
    } catch {
      return false;
    }
  }
}
