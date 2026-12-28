/**
 * Lógica pura compartilhada do Player Web (compatível com Browser ESM e testes Node).
 * Espelha as regras do Android (`Logic.kt`) e contratos do Ouvira 0.2.0 (`orquestracao-0.2.0.md`).
 */

export function folded(input) {
  return String(input ?? '')
    .toLowerCase()
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .trim();
}

export function millisText(ms) {
  const totalSec = Math.max(0, Math.floor((Number(ms) || 0) / 1000));
  const tail = String(totalSec % 60).padStart(2, '0');
  if (totalSec >= 3600) {
    const h = Math.floor(totalSec / 3600);
    const m = String(Math.floor((totalSec % 3600) / 60)).padStart(2, '0');
    return `${h}:${m}:${tail}`;
  }
  return `${Math.floor(totalSec / 60)}:${tail}`;
}

const LRC_STAMP = /\[(\d+):(\d{2})(?:[.:](\d{1,3}))?]/g;

/**
 * Parser LRC fiel ao `parseLyrics` de `Logic.kt`.
 */
export function parseLyrics(input) {
  const text = String(input ?? '');
  const offsetMatch = text.match(/\[offset:([+-]?\d+)]/i);
  const offset = offsetMatch ? Number(offsetMatch[1]) || 0 : 0;
  const result = [];

  for (const rawLine of text.split(/\r?\n/)) {
    const words = rawLine.replace(LRC_STAMP, '').trim();
    if (!words) continue;
    LRC_STAMP.lastIndex = 0;
    let match;
    while ((match = LRC_STAMP.exec(rawLine)) !== null) {
      const minutes = Number(match[1]);
      const seconds = Number(match[2]);
      const frac = (match[3] || '0').padEnd(3, '0').slice(0, 3);
      if (!Number.isFinite(minutes) || !Number.isFinite(seconds) || seconds >= 60) continue;
      const time = Math.max(0, minutes * 60000 + seconds * 1000 + Number(frac) - offset);
      result.push({ time, line: words });
    }
  }
  result.sort((a, b) => a.time - b.time);
  return result;
}

export function activeLyricIndex(lyrics, positionMs) {
  if (!Array.isArray(lyrics) || lyrics.length === 0) return -1;
  let idx = -1;
  for (let i = 0; i < lyrics.length; i += 1) {
    if (lyrics[i].time <= positionMs) idx = i;
    else break;
  }
  return idx;
}

/**
 * Infere título e artista limpos a partir do nome do arquivo quando tags não estão presentes.
 */
export function parseTrackFilename(fileName, folderName = 'Arquivos locais') {
  const base = String(fileName ?? 'Música').replace(/\.[^.]+$/, '').trim() || 'Música';
  const cleaned = base.replace(/^\d{1,3}\s*[-._)]\s*/, '').trim() || base;
  const parts = cleaned.split(/\s+[-–—]\s+/);
  if (parts.length >= 2) {
    return {
      artist: parts[0].trim() || 'Artista desconhecido',
      title: parts.slice(1).join(' - ').trim() || cleaned,
      album: folderName || 'Arquivos locais',
    };
  }
  return {
    artist: 'Artista desconhecido',
    title: cleaned,
    album: folderName || 'Arquivos locais',
  };
}

/**
 * Gera um identificador determinístico de gravação sem expor caminho absoluto do sistema.
 */
export function makeRecordingId(name, size = 0, lastModified = 0) {
  const raw = `${folded(name)}|${Number(size) || 0}|${Number(lastModified) || 0}`;
  let hash = 2166136261;
  for (let i = 0; i < raw.length; i += 1) {
    hash ^= raw.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  return `rec_${(hash >>> 0).toString(16).padStart(8, '0')}`;
}

export function makeOccurrenceId(recordingId, counter = 1) {
  const rand = Math.random().toString(36).slice(2, 6);
  return `occ_${counter}_${recordingId}_${rand}`;
}

/**
 * Motor puro da fila de reprodução do Ouvira.
 * Preserva repetições intencionais (ex.: A, B, A), ordem sorteada do aleatório, repetição e histórico de sessões salvas.
 */
export class QueueEngine {
  constructor(initial = {}) {
    this.queueVersion = initial.queueVersion || 1;
    this.queue = Array.isArray(initial.queue) ? initial.queue.map((x) => ({ ...x })) : [];
    this.currentIndex = Number.isInteger(initial.currentIndex) ? initial.currentIndex : (this.queue.length ? 0 : -1);
    this.positionMs = Math.max(0, Number(initial.positionMs) || 0);
    this.shuffle = Boolean(initial.shuffle);
    this.shuffleOrder = Array.isArray(initial.shuffleOrder) ? [...initial.shuffleOrder] : [];
    this.repeat = ['off', 'all', 'one'].includes(initial.repeat) ? initial.repeat : 'off';
    this.offlineOnly = initial.offlineOnly === true;
    this.savedSessions = Array.isArray(initial.savedSessions) ? [...initial.savedSessions] : [];
    this.temporaryPlayback = null;
    this._occCounter = this.queue.length;
  }

  get current() {
    if (this.currentIndex < 0 || this.currentIndex >= this.queue.length) return null;
    return this.queue[this.currentIndex];
  }

  setQueue(tracks, startIndex = 0, { saveCurrentLabel = null, offlineOnly = false } = {}) {
    if (saveCurrentLabel && this.queue.length > 0) {
      this.saveSnapshot(saveCurrentLabel);
    }
    this.temporaryPlayback = null;
    this.offlineOnly = offlineOnly;
    this.queue = tracks.map((t) => {
      this._occCounter += 1;
      return {
        ...t,
        occurrenceId: t.occurrenceId || makeOccurrenceId(t.recordingId, this._occCounter),
      };
    });
    this.currentIndex = this.queue.length ? Math.max(0, Math.min(startIndex, this.queue.length - 1)) : -1;
    this.positionMs = 0;
    this.queueVersion += 1;
    if (this.shuffle) {
      this._rebuildShuffleOrder(this.current?.occurrenceId || null);
    } else {
      this.shuffleOrder = [];
    }
    return this.current;
  }

  append(track) {
    this._occCounter += 1;
    const entry = {
      ...track,
      occurrenceId: makeOccurrenceId(track.recordingId, this._occCounter),
    };
    this.queue.push(entry);
    if (this.currentIndex < 0) this.currentIndex = 0;
    if (this.shuffle) this.shuffleOrder.push(entry.occurrenceId);
    this.queueVersion += 1;
    return entry;
  }

  playNext(track) {
    this._occCounter += 1;
    const entry = {
      ...track,
      occurrenceId: makeOccurrenceId(track.recordingId, this._occCounter),
    };
    const insertAt = this.currentIndex >= 0 ? this.currentIndex + 1 : 0;
    this.queue.splice(insertAt, 0, entry);
    if (this.currentIndex < 0) this.currentIndex = 0;
    if (this.shuffle) {
      const curPos = this.shuffleOrder.indexOf(this.current?.occurrenceId);
      if (curPos >= 0) this.shuffleOrder.splice(curPos + 1, 0, entry.occurrenceId);
      else this.shuffleOrder.push(entry.occurrenceId);
    }
    this.queueVersion += 1;
    return entry;
  }

  removeOccurrence(occurrenceId) {
    const idx = this.queue.findIndex((item) => item.occurrenceId === occurrenceId);
    if (idx < 0) return false;
    this.queue.splice(idx, 1);
    this.shuffleOrder = this.shuffleOrder.filter((id) => id !== occurrenceId);
    if (this.queue.length === 0) {
      this.currentIndex = -1;
      this.positionMs = 0;
    } else if (idx < this.currentIndex) {
      this.currentIndex -= 1;
    } else if (idx === this.currentIndex) {
      this.currentIndex = Math.min(this.currentIndex, this.queue.length - 1);
      this.positionMs = 0;
    }
    this.queueVersion += 1;
    return true;
  }

  moveOccurrence(occurrenceId, delta) {
    const idx = this.queue.findIndex((item) => item.occurrenceId === occurrenceId);
    const target = idx + delta;
    if (idx < 0 || target < 0 || target >= this.queue.length) return false;
    const currentId = this.current?.occurrenceId || null;
    const [item] = this.queue.splice(idx, 1);
    this.queue.splice(target, 0, item);
    if (currentId) {
      this.currentIndex = this.queue.findIndex((x) => x.occurrenceId === currentId);
    }
    this.queueVersion += 1;
    return true;
  }

  selectOccurrence(occurrenceId) {
    const idx = this.queue.findIndex((item) => item.occurrenceId === occurrenceId);
    if (idx < 0) return null;
    this.currentIndex = idx;
    this.positionMs = 0;
    return this.current;
  }

  setShuffle(enabled) {
    this.shuffle = Boolean(enabled);
    if (this.shuffle) {
      this._rebuildShuffleOrder(this.current?.occurrenceId || null);
    } else {
      this.shuffleOrder = [];
    }
    this.queueVersion += 1;
  }

  setRepeat(mode) {
    if (['off', 'all', 'one'].includes(mode)) {
      this.repeat = mode;
      this.queueVersion += 1;
    }
  }

  cycleRepeat() {
    const nextMap = { off: 'all', all: 'one', one: 'off' };
    this.setRepeat(nextMap[this.repeat] || 'off');
    return this.repeat;
  }

  next({ automatic = false } = {}) {
    if (this.queue.length === 0) return null;
    if (automatic && this.repeat === 'one') {
      this.positionMs = 0;
      return this.current;
    }

    if (this.shuffle && this.shuffleOrder.length === this.queue.length) {
      const pos = this.shuffleOrder.indexOf(this.current?.occurrenceId);
      const nextPos = pos + 1;
      if (nextPos < this.shuffleOrder.length) {
        return this.selectOccurrence(this.shuffleOrder[nextPos]);
      }
      if (this.repeat === 'all') {
        return this.selectOccurrence(this.shuffleOrder[0]);
      }
      return null;
    }

    if (this.currentIndex + 1 < this.queue.length) {
      this.currentIndex += 1;
      this.positionMs = 0;
      return this.current;
    }
    if (this.repeat === 'all') {
      this.currentIndex = 0;
      this.positionMs = 0;
      return this.current;
    }
    return null;
  }

  previous({ restartThresholdMs = 3500 } = {}) {
    if (this.queue.length === 0) return null;
    if (this.positionMs > restartThresholdMs) {
      this.positionMs = 0;
      return this.current;
    }

    if (this.shuffle && this.shuffleOrder.length === this.queue.length) {
      const pos = this.shuffleOrder.indexOf(this.current?.occurrenceId);
      const prevPos = pos - 1;
      if (prevPos >= 0) {
        return this.selectOccurrence(this.shuffleOrder[prevPos]);
      }
      if (this.repeat === 'all') {
        return this.selectOccurrence(this.shuffleOrder[this.shuffleOrder.length - 1]);
      }
      this.positionMs = 0;
      return this.current;
    }

    if (this.currentIndex > 0) {
      this.currentIndex -= 1;
      this.positionMs = 0;
      return this.current;
    }
    if (this.repeat === 'all') {
      this.currentIndex = this.queue.length - 1;
      this.positionMs = 0;
      return this.current;
    }
    this.positionMs = 0;
    return this.current;
  }

  saveSnapshot(label) {
    if (this.temporaryPlayback || this.queue.length === 0) return null;
    const snapshot = {
      snapshotId: `snap_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
      label: String(label || 'Sessão salva').slice(0, 64),
      savedAt: Date.now(),
      queue: this.queue.map((x) => ({ ...x })),
      currentIndex: this.currentIndex,
      positionMs: this.positionMs,
      shuffle: this.shuffle,
      shuffleOrder: [...this.shuffleOrder],
      repeat: this.repeat,
      offlineOnly: this.offlineOnly,
    };
    this.savedSessions.unshift(snapshot);
    if (this.savedSessions.length > 12) this.savedSessions.length = 12;
    return snapshot;
  }

  restoreSnapshot(snapshotId) {
    const idx = snapshotId
      ? this.savedSessions.findIndex((s) => s.snapshotId === snapshotId)
      : 0;
    if (idx < 0) return null;
    this.temporaryPlayback = null;
    const snap = this.savedSessions[idx];
    this.queue = snap.queue.map((x) => ({ ...x }));
    this.currentIndex = Math.max(0, Math.min(snap.currentIndex, this.queue.length - 1));
    this.positionMs = snap.positionMs || 0;
    this.shuffle = Boolean(snap.shuffle);
    this.shuffleOrder = Array.isArray(snap.shuffleOrder) ? [...snap.shuffleOrder] : [];
    this.repeat = snap.repeat || 'off';
    this.offlineOnly = snap.offlineOnly === true;
    this.queueVersion += 1;
    return snap;
  }

  toCheckpoint() {
    return {
      queueVersion: this.queueVersion,
      queue: this.queue.map((x) => ({
        occurrenceId: x.occurrenceId,
        recordingId: x.recordingId,
        title: x.title,
        artist: x.artist,
        album: x.album,
        durationMs: x.durationMs || 0,
      })),
      currentIndex: this.currentIndex,
      currentOccurrenceId: this.current?.occurrenceId || null,
      positionMs: this.positionMs,
      shuffle: this.shuffle,
      shuffleOrder: [...this.shuffleOrder],
      repeat: this.repeat,
      offlineOnly: this.offlineOnly,
      savedSessions: this.savedSessions.slice(0, 8),
      savedAt: Date.now(),
    };
  }

  _rebuildShuffleOrder(anchorId) {
    const ids = this.queue.map((x) => x.occurrenceId);
    const rest = anchorId ? ids.filter((id) => id !== anchorId) : [...ids];
    for (let i = rest.length - 1; i > 0; i -= 1) {
      const j = Math.floor(Math.random() * (i + 1));
      [rest[i], rest[j]] = [rest[j], rest[i]];
    }
    this.shuffleOrder = anchorId && ids.includes(anchorId) ? [anchorId, ...rest] : rest;
  }
}

export function filterTracks(tracks, query, { favoritesOnly = false, favoriteIds = new Set() } = {}) {
  const needle = folded(query);
  return tracks.filter((t) => {
    if (favoritesOnly && !favoriteIds.has(t.recordingId)) return false;
    if (!needle) return true;
    const hay = folded(`${t.title} ${t.artist} ${t.album} ${t.folder || ''}`);
    return hay.includes(needle);
  });
}
