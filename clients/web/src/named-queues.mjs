import { resolveListeningScope } from './listening-insights.mjs';
import { makeOccurrenceId } from './logic.mjs';

const PRIMARY = 'primary';
const PREFIX = 'ouvira.web.named-queues.v1.';

function queueName(value) {
  const name = String(value ?? '').trim();
  if (!name || name.length > 64) throw new Error('Use um nome de 1 a 64 caracteres.');
  return name;
}

export function captureNamedQueue(engine, positionMs = engine.positionMs) {
  const { savedSessions, ...checkpoint } = engine.toCheckpoint();
  return { ...checkpoint, positionMs };
}

function resolveDefaultStorage() {
  try {
    return globalThis.localStorage ?? null;
  } catch {
    return null;
  }
}

export class NamedQueues {
  constructor({ snapshot, legacy, storage = undefined } = {}) {
    this.storage = storage === undefined ? resolveDefaultStorage() : storage;
    this.legacy = legacy;
    this.setScope(snapshot);
  }

  setScope(snapshot, beforeChange) {
    const scope = resolveListeningScope(snapshot);
    const owner = scope.kind === 'guest' ? '' : String(snapshot.user?.id ?? '').trim().toLowerCase();
    const key = PREFIX + JSON.stringify([owner, scope.scopeId]);
    if (this.token?.key !== key) beforeChange?.();
    this.scope = scope;
    if (this.token?.key === key) return false;
    this.token = Object.freeze({ key, scopeId: this.scope.scopeId });
    this.activeId = this.read().activeId;
    return true;
  }

  read() {
    let state;
    try {
      state = JSON.parse(this.storage?.getItem(this.token.key));
    } catch {
      // Se o armazenamento estiver bloqueado, o player continua em memória.
    }
    if (Array.isArray(state?.queues) && state.queues.some((row) => row?.id === state.activeId)
        && state.queues.every((row) => typeof row?.id === 'string' && typeof row.name === 'string'
          && (row.checkpoint == null || Array.isArray(row.checkpoint.queue)))) return state;
    const checkpoint = this.scope.kind === 'guest' ? this.legacy : null;
    return { activeId: PRIMARY, queues: [{ id: PRIMARY, name: 'Principal', checkpoint }] };
  }

  write(token, state) {
    if (token !== this.token) throw new Error('A conta ou o perfil mudou. Abra a ação novamente.');
    try {
      this.storage.setItem(token.key, JSON.stringify(state));
    } catch {
      throw new Error('O navegador bloqueou a gravação da fila ou ficou sem espaço.');
    }
  }

  capture(checkpoint) {
    const state = this.read();
    const current = state.queues.find(({ id }) => id === this.activeId);
    if (!current) return false;
    current.checkpoint = checkpoint;
    this.write(this.token, state);
    return true;
  }

  rename(token, id, value) {
    const state = this.read();
    const row = state.queues.find((entry) => entry.id === id);
    if (!row) throw new Error('Esta fila já foi excluída.');
    row.name = queueName(value);
    this.write(token, state);
  }

  prepare(token, { id, createName, deleteId } = {}) {
    if (token !== this.token) throw new Error('A conta ou o perfil mudou. Abra a ação novamente.');
    const state = this.read();
    if (deleteId && state.queues.length === 1) throw new Error('Mantenha pelo menos uma fila.');
    if (deleteId && !state.queues.some((row) => row.id === deleteId)) throw new Error('Esta fila já foi excluída.');
    const created = createName !== undefined;
    const target = created
      ? { id: makeOccurrenceId('queue', Date.now()), name: queueName(createName), checkpoint: null }
      : state.queues.find((row) => row.id === id);
    if (!target) throw new Error('Esta fila já foi excluída.');
    return {
      token, target, created, deleteId, outgoingId: this.activeId,
      checkpointVersion: JSON.stringify(target.checkpoint),
    };
  }

  commit(plan, outgoing) {
    const { token, outgoingId, deleteId, target, created, checkpointVersion } = plan;
    if (token !== this.token) throw new Error('A conta ou o perfil mudou durante a troca.');
    const state = this.read();
    const destination = created ? target : state.queues.find(({ id }) => id === target.id);
    if (outgoingId !== this.activeId || !destination || JSON.stringify(destination.checkpoint) !== checkpointVersion
        || (deleteId && (!state.queues.some(({ id }) => id === deleteId) || state.queues.length < 2))) {
      throw new Error('As filas mudaram durante a troca. Tente novamente.');
    }
    const current = state.queues.find(({ id }) => id === outgoingId);
    if (current && current !== destination) current.checkpoint = outgoing;
    if (created) state.queues.push(destination);
    if (deleteId) state.queues = state.queues.filter(({ id }) => id !== deleteId);
    state.activeId = destination.id;
    this.write(token, state);
    this.activeId = destination.id;
    return destination;
  }

  remove(token, id) {
    const state = this.read();
    if (state.queues.length < 2 || id === this.activeId) throw new Error('Escolha outra fila ativa antes de excluir esta.');
    const queues = state.queues.filter((row) => row.id !== id);
    if (queues.length === state.queues.length) throw new Error('Esta fila já foi excluída.');
    const activeId = state.activeId === id ? (queues.find((row) => row.id === this.activeId)?.id ?? queues[0].id) : state.activeId;
    this.write(token, { queues, activeId });
  }
}

export async function prepareNamedPlayback(checkpoint, { resolve, isCurrent, stillAvailable }) {
  const sources = new Map();
  for (const item of checkpoint?.queue ?? []) {
    if (!isCurrent()) throw new Error('A conta, o perfil ou a fila mudou durante a troca.');
    if (!sources.has(item.recordingId)) {
      const source = await resolve(item.recordingId);
      if (!isCurrent()) throw new Error('A conta, o perfil ou a fila mudou durante a troca.');
      if (!source) throw missingFile(item);
      sources.set(item.recordingId, source);
    }
  }
  if (!isCurrent()) throw new Error('A conta, o perfil ou a fila mudou durante a troca.');
  const missing = checkpoint?.queue.find((item) => !stillAvailable(item.recordingId, sources.get(item.recordingId)));
  if (missing) throw missingFile(missing);
  const current = checkpoint?.queue[checkpoint.currentIndex];
  return current ? sources.get(current.recordingId) : null;
}

function missingFile(item) {
  return new Error(`Arquivo indisponível: “${item.title || 'Faixa sem título'}”. Reabra o arquivo ou recupere a cópia offline.`);
}
