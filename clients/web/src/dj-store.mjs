import { resolveListeningScope } from './listening-insights.mjs';
import { normalizeRules } from './dj-engine.mjs';
import { makeOccurrenceId } from './logic.mjs';

const STORAGE_PREFIX = 'ouvira.web.dj.v1.';
const isVote = (value) => value === 'more' || value === 'hide';
const validId = (value) => typeof value === 'string' && /^[\w.-]{1,160}$/.test(value);

function resolveDefaultStorage() {
  try {
    return globalThis.localStorage ?? null;
  } catch {
    return null;
  }
}

export class DjStore {
  constructor({ initialScope, storage = undefined } = {}) {
    this.storage = storage === undefined ? resolveDefaultStorage() : storage;
    this.setScope(initialScope);
  }

  setScope(snapshot) {
    const scope = resolveListeningScope(snapshot);
    const changed = scope.scopeId !== this.scope?.scopeId;
    this.scope = scope;
    if (changed) this.token = Object.freeze({ scopeId: scope.scopeId });
    return changed;
  }

  read() {
    let data;
    try {
      data = JSON.parse(this.storage?.getItem(STORAGE_PREFIX + this.scope.scopeId));
    } catch {
      data = null;
    }
    const votes = data?.votes && typeof data.votes === 'object' ? Object.entries(data.votes) : [];
    const playlists = Array.isArray(data?.playlists) ? data.playlists : [];
    const undo = data?.undo;
    return {
      feedback: new Map(votes.filter(([id, value]) => validId(id) && isVote(value))),
      playlists: playlists.filter((item) => validId(item?.id) && typeof item.name === 'string')
        .map(({ id, ...rules }) => ({ id, ...normalizeRules(rules) })),
      undo: validId(undo?.id) && isVote(undo.value) && (undo.previous === null || isVote(undo.previous)) ? undo : null,
    };
  }

  change(token, update) {
    if (token !== this.token) throw new Error('O perfil ativo mudou.');
    const state = this.read();
    const changed = update(state);
    if (!changed) return false;
    try {
      this.storage.setItem(STORAGE_PREFIX + this.scope.scopeId, JSON.stringify({
        votes: Object.fromEntries(state.feedback), playlists: state.playlists, undo: state.undo,
      }));
    } catch {
      throw new Error('O navegador não conseguiu salvar esta alteração neste perfil.');
    }
    return true;
  }

  vote(token, id, value) {
    if (!validId(id) || !isVote(value)) return false;
    return this.change(token, (state) => {
      const previous = state.feedback.get(id) ?? null;
      if (previous === value) return false;
      state.feedback.set(id, value);
      state.undo = { id, value, previous };
      return true;
    });
  }

  undoVote(token) {
    return this.change(token, (state) => {
      const undo = state.undo;
      if (!undo || state.feedback.get(undo.id) !== undo.value) return false;
      if (undo.previous) state.feedback.set(undo.id, undo.previous);
      else state.feedback.delete(undo.id);
      state.undo = null;
      return true;
    });
  }

  savePlaylist(token, input, id = null) {
    const rules = normalizeRules(input);
    if (!rules.name) throw new Error('Dê um nome à playlist.');
    const playlistId = id ?? makeOccurrenceId('rules', Date.now());
    this.change(token, (state) => {
      if (!id) state.playlists.push({ id: playlistId, ...rules });
      else {
        const index = state.playlists.findIndex((item) => item.id === id);
        if (index < 0) throw new Error('Essa playlist já foi removida.');
        state.playlists[index] = { id, ...rules };
      }
      return true;
    });
    return playlistId;
  }

  deletePlaylist(token, id) {
    return this.change(token, (state) => {
      const count = state.playlists.length;
      state.playlists = state.playlists.filter((item) => item.id !== id);
      return state.playlists.length !== count;
    });
  }
}
