import { containsForbiddenShareData } from './group-share.mjs';
import { folded } from './logic.mjs';
import { limitImportJsonDepth } from './playlist-integrations.mjs';

export const LIBRARY_BACKUP_BYTES = 8 * 1024 * 1024;
const MAX_MS = 604_800_000;
const TOLERANCE_MS = 3_000;
const META_FIELDS = ['title', 'artist', 'album'];
const BACKUP_FIELDS = ['format', 'version', 'tracks', 'playlists', 'sessions'];

function requireValue(condition, message) {
  if (!condition) throw new Error(message);
}

function fields(value, required, optional = []) {
  requireValue(value && typeof value === 'object' && !Array.isArray(value)
    && required.every((key) => Object.hasOwn(value, key))
    && Object.keys(value).every((key) => required.includes(key) || optional.includes(key)),
  'O backup tem campos ausentes ou desconhecidos.');
}

function safeText(value, max, required = true) {
  requireValue(typeof value === 'string' && value.length <= max, `Use textos com até ${max} caracteres.`);
  requireValue(!containsForbiddenShareData(value)
    && !/[\u0080-\u009f\u202a-\u202e\u2066-\u2069]/.test(value)
    && !/(?:^|\s)\.{1,2}\//.test(value)
    && !/\b(?:rec_|occ_|snap_|web-local:|web-offline:)[\w-]+/i.test(value),
  'Remova links, caminhos, identificadores e dados de acesso dos textos.');
  const clean = value.trim();
  requireValue(!required || clean.length > 0, 'Preencha o título ou nome.');
  return clean;
}

export function validateLibraryEdit(value) {
  fields(value, META_FIELDS);
  return {
    title: safeText(value.title, 200),
    artist: safeText(value.artist, 200, false),
    album: safeText(value.album, 200, false),
  };
}

function integer(value, max) {
  return Number.isInteger(value) && value >= 0 && value <= max;
}

function boundedArray(value, max, label) {
  requireValue(Array.isArray(value) && value.length <= max, `O backup aceita até ${max} ${label}.`);
  return value;
}

function validateBackup(data) {
  fields(data, BACKUP_FIELDS);
  requireValue(data.format === 'ouvira-library' && data.version === 1, 'Formato de backup da biblioteca incompatível.');
  const tracks = boundedArray(data.tracks, 20_000, 'faixas').map((track) => {
    fields(track, [...META_FIELDS, 'durationMs', 'favorite'], ['edit']);
    const { title, artist, album, durationMs, favorite, edit } = track;
    requireValue(integer(durationMs, MAX_MS) && typeof favorite === 'boolean', 'O backup tem uma duração ou favorita inválida.');
    const original = validateLibraryEdit({ title, artist, album });
    return { ...original, durationMs, favorite, ...(Object.hasOwn(track, 'edit') ? { edit: validateLibraryEdit(edit) } : {}) };
  });

  let totalItems = 0;
  const collection = (entry, session) => {
    fields(entry, session ? ['name', 'items', 'current', 'positionMs'] : ['name', 'items']);
    const name = safeText(entry.name, 80);
    const items = boundedArray(entry.items, 5_000, 'posições por lista ou sessão');
    totalItems += items.length;
    requireValue(totalItems <= 50_000, 'O backup aceita até 50.000 posições no total.');
    requireValue(items.length > 0 && items.every((index) => integer(index, tracks.length - 1)),
      'Uma lista ou sessão tem posições de faixa inválidas.');
    if (!session) return { name, items: [...items] };
    requireValue(integer(entry.current, items.length - 1) && integer(entry.positionMs, MAX_MS),
      'Uma sessão tem faixa atual ou posição de reprodução inválida.');
    return { name, items: [...items], current: entry.current, positionMs: entry.positionMs };
  };

  return {
    format: 'ouvira-library',
    version: 1,
    tracks,
    playlists: boundedArray(data.playlists, 200, 'playlists').map((entry) => collection(entry, false)),
    sessions: boundedArray(data.sessions, 100, 'sessões').map((entry) => collection(entry, true)),
  };
}

export function readLibraryBackup(bytes) {
  requireValue(bytes.byteLength <= LIBRARY_BACKUP_BYTES, 'O backup excede o limite de 8 MiB.');
  let data;
  try {
    const decoded = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    limitImportJsonDepth(decoded);
    data = JSON.parse(decoded);
  } catch {
    throw new Error('Escolha um backup JSON válido em UTF-8.');
  }
  return validateBackup(data);
}

export function writeLibraryBackup({ tracks, favorites, edits, playlists, sessions }) {
  const positions = new Map(tracks.map(({ recordingId }, index) => [recordingId, index]));
  let skippedCollections = 0;
  const encodeCollections = (entries) => entries.flatMap(({ name, items, current, positionMs }) => {
    if (!items.length || items.some((id) => !positions.has(id))) {
      skippedCollections += 1;
      return [];
    }
    return [{ name, items: items.map((id) => positions.get(id)), ...(current === undefined ? {} : { current, positionMs }) }];
  });
  const data = validateBackup({
    format: 'ouvira-library',
    version: 1,
    tracks: tracks.map(({ recordingId, title, artist, album, durationMs = 0 }) => ({
      title, artist, album, durationMs, favorite: favorites.has(recordingId),
      ...(edits.has(recordingId) ? { edit: edits.get(recordingId) } : {}),
    })),
    playlists: encodeCollections(playlists),
    sessions: encodeCollections(sessions),
  });
  const json = JSON.stringify(data);
  requireValue(new TextEncoder().encode(json).byteLength <= LIBRARY_BACKUP_BYTES, 'O backup excede o limite de 8 MiB.');
  return { json, skippedCollections };
}

function matchText(text) {
  return folded(text).replace(/\s+/g, ' ');
}

function trackKey(track) {
  const [title, artist, album] = META_FIELDS.map((field) => matchText(track[field]));
  const knownArtist = artist && !['artista desconhecido', 'google drive'].includes(artist);
  const knownAlbum = album && !['arquivos locais', 'pastas locais', 'sem album', 'album desconhecido', 'downloads offline'].includes(album);
  return title && (knownArtist || knownAlbum) ? JSON.stringify([title, artist, album]) : null;
}

function trackGroups(tracks) {
  const groups = new Map();
  for (const track of tracks) {
    const key = trackKey(track);
    if (!key) continue;
    if (!groups.has(key)) groups.set(key, { unknown: [], known: [] });
    const group = groups.get(key);
    (track.durationMs > 0 ? group.known : group.unknown).push(track);
  }
  for (const { known } of groups.values()) known.sort((a, b) => a.durationMs - b.durationMs);
  return groups;
}

function lowerBound(tracks, duration) {
  let low = 0;
  let high = tracks.length;
  while (low < high) {
    const middle = Math.floor((low + high) / 2);
    if (tracks[middle].durationMs < duration) low = middle + 1;
    else high = middle;
  }
  return low;
}

function matchTrack(track, group) {
  if (!group) return { status: 'missing' };
  const { unknown, known } = group;
  const start = track.durationMs ? lowerBound(known, track.durationMs - TOLERANCE_MS) : 0;
  const end = track.durationMs ? lowerBound(known, track.durationMs + TOLERANCE_MS + 1) : known.length;
  const count = unknown.length + end - start;
  if (count === 0) return { status: 'missing' };
  if (count > 1) return { status: 'ambiguous' };
  return { status: 'matched', id: (unknown[0] || known[start]).recordingId };
}

export function reviewLibraryDuplicates(tracks) {
  const result = [];
  for (const { unknown, known } of trackGroups(tracks).values()) {
    if (unknown.length) {
      if (unknown.length + known.length > 1) result.push([...unknown, ...known]);
      continue;
    }
    for (let start = 0, end; start < known.length; start = end) {
      end = start + 1;
      while (end < known.length && known[end].durationMs - known[end - 1].durationMs <= TOLERANCE_MS) end += 1;
      if (end - start > 1) result.push(known.slice(start, end));
    }
  }
  return result;
}

function sameEdit(first, second) {
  return Boolean(first && second && META_FIELDS.every((field) => first[field] === second[field]));
}

function collectionContent(entry) {
  return JSON.stringify([entry.items, entry.current, entry.positionMs]);
}

function planCollections(incoming, existing, matches) {
  const used = new Map();
  const previouslyImported = new Map();
  const register = (entry) => {
    const key = matchText(entry.name);
    const content = collectionContent(entry);
    if (!used.has(key)) used.set(key, new Set());
    used.get(key).add(content);
    if (entry.importName) {
      const source = matchText(entry.importName);
      if (!previouslyImported.has(source)) previouslyImported.set(source, new Set());
      previouslyImported.get(source).add(content);
    }
  };
  existing.forEach(register);
  return incoming.map((entry) => {
    const items = entry.items.map((index) => matches[index].id);
    if (items.some((id) => id === undefined)) return { name: entry.name, status: 'incomplete' };
    const collection = { ...entry, items, importName: entry.name };
    const content = collectionContent(collection);
    if (previouslyImported.get(matchText(entry.name))?.has(content)) return { name: entry.name, status: 'existing' };
    for (let count = 1; ; count += 1) {
      const suffix = count === 1 ? '' : ` (${count})`;
      const name = entry.name.slice(0, 80 - suffix.length).replace(/[\uD800-\uDBFF]$/, '').trimEnd() + suffix;
      const occupied = used.get(matchText(name));
      if (occupied?.has(content)) return { name: entry.name, status: 'existing' };
      if (!occupied) {
        collection.name = name;
        register(collection);
        return { name: entry.name, status: 'add', collection };
      }
    }
  });
}

export function planLibraryRestore(data, { tracks, favorites, edits, playlists, sessions }) {
  const groups = trackGroups(tracks);
  const matches = data.tracks.map((track) => matchTrack(track, groups.get(trackKey(track))));
  const claims = new Map();
  for (const { id } of matches) {
    if (id !== undefined) claims.set(id, (claims.get(id) || 0) + 1);
  }
  const trackResults = matches.map((match, index) => {
    const incoming = data.tracks[index];
    if (match.status !== 'matched') return match;
    if (claims.get(match.id) > 1) return { status: 'ambiguous' };
    const local = edits.get(match.id);
    return {
      ...match,
      addFavorite: incoming.favorite && !favorites.has(match.id),
      edit: incoming.edit && !local ? incoming.edit : null,
      editConflict: Boolean(incoming.edit && local && !sameEdit(local, incoming.edit)),
    };
  });
  return {
    tracks: trackResults,
    playlists: planCollections(data.playlists, playlists, trackResults),
    sessions: planCollections(data.sessions, sessions, trackResults),
  };
}
