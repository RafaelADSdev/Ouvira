/**
 * Integrações e importação/exportação de playlists do Ouvira Web (0.2.6).
 *
 * Garantias de segurança, privacidade e compatibilidade:
 * - 100% local neste navegador: zero chamadas de rede, zero APIs externas, zero scraping.
 * - Compatível com o contrato JSON v1 do Ouvira Android (`ImportLibraryStore.kt` + `PlaylistImport.kt`).
 * - Suporta Spotify JSON, YouTube Takeout CSV (com mapeamento de colunas), M3U/M3U8 de arquivos
 *   e Backup Ouvira JSON v1 (importação e exportação).
 * - Rejeita manifestos HLS (`#EXT-X-*`), URLs de streaming e arquivos acima de 8 MB.
 * - Sanitização estrita: nunca persiste nem exporta caminhos de disco, URLs, e-mails ou segredos.
 * - Armazenamento isolado pelo escopo ativo de Minha escuta (visitante, conta ou perfil).
 * - Preserva ordem, repetições intencionais (A, B, A), ausentes e fila anterior na reprodução confirmada.
 */

import { folded } from './logic.mjs';
import { generateUuid, redactSecrets } from './sync-contract.mjs';
import {
  containsSensitiveListeningData,
  resolveListeningScope,
} from './listening-insights.mjs';

export const IMPORT_BACKUP_FORMAT = 'ouvira-imported-playlists';
export const IMPORT_BACKUP_VERSION = 1;
export const IMPORT_LIMIT_BYTES = 8 * 1024 * 1024;
export const IMPORT_LIMIT_ENTRIES = 20_000;
export const IMPORT_LIMIT_LISTS = 200;
export const IMPORT_MAX_JSON_DEPTH = 48;
export const IMPORT_MAX_CSV_COLUMNS = 128;
export const IMPORT_MAX_TEXT_LEN = 512;
export const INTEGRATIONS_STORAGE_PREFIX = 'ouvira.web.integrations.v1.';

export const ImportMatchKind = Object.freeze({
  FOUND: 'FOUND',
  REVIEW: 'REVIEW',
  MISSING: 'MISSING',
  UNAVAILABLE: 'UNAVAILABLE',
});

export const CSV_FIELDS = Object.freeze([
  Object.freeze({
    key: 'title',
    label: 'Título',
    aliases: Object.freeze(['track name', 'title', 'name', 'video title', 'song', 'track', 'titulo', 'musica', 'nome']),
  }),
  Object.freeze({
    key: 'artist',
    label: 'Artista',
    aliases: Object.freeze(['artist', 'artist name', 'artists', 'channel title', 'channel', 'artista', 'autor']),
  }),
  Object.freeze({
    key: 'album',
    label: 'Álbum',
    aliases: Object.freeze(['album', 'album name']),
  }),
  Object.freeze({
    key: 'videoId',
    label: 'ID do vídeo',
    aliases: Object.freeze(['video id', 'videoid', 'youtube id', 'id do video']),
  }),
]);

export class ImportFileError extends Error {
  constructor(message) {
    super(String(message || 'Erro ao processar arquivo de playlist.'));
    this.name = 'ImportFileError';
  }
}

const CONTROL_CHARS_RE = /[\u0000-\u001f\u007f]/g;
const CONTROL_CHAR_TEST_RE = /[\u0000-\u001f\u007f]/;
const WHITESPACE_RE = /\s+/g;
const BACKUP_ID_RE = /^(?:[0-9a-f]{64}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/;
const REFERENCE_RE = /^(?:spotify:(?:track|episode):[A-Za-z0-9]{22}|YouTube [A-Za-z0-9_-]{11}|[0-9]{1,20})$/;
const SPOTIFY_URI_RE = /^spotify:(?:track|episode):[A-Za-z0-9]{22}$/;
const YOUTUBE_ID_RE = /^[A-Za-z0-9_-]{11}$/;
const SAFE_LOCAL_SONG_ID_RE = /^[a-z0-9][a-z0-9_:-]{1,95}$/i;
const STREAM_URI_SCHEME_RE = /^[a-z][a-z0-9+.-]*:\/\//i;
const ALTERNATE_VERSION_RE = /\b(live|ao vivo|acoustic|acustic[oa]|unplugged|remix|remaster(?:ed|izad[oa])?|radio edit|explicit|instrumental|extended|demo)\b/g;

// ===== SHA-256 síncrono puro (FIPS 180-4) para IDs determinísticos compatíveis com Android =====

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

export function sha256Hex(input) {
  const bytes = typeof input === 'string'
    ? new TextEncoder().encode(input)
    : (input instanceof Uint8Array ? input : new Uint8Array(input));
  const bitLen = bytes.length * 8;
  const paddedLen = Math.ceil((bytes.length + 9) / 64) * 64;
  const padded = new Uint8Array(paddedLen);
  padded.set(bytes);
  padded[bytes.length] = 0x80;
  const view = new DataView(padded.buffer);
  const hiBits = Math.floor(bitLen / 0x100000000);
  const loBits = bitLen >>> 0;
  view.setUint32(paddedLen - 8, hiBits, false);
  view.setUint32(paddedLen - 4, loBits, false);

  let h0 = 0x6a09e667;
  let h1 = 0xbb67ae85;
  let h2 = 0x3c6ef372;
  let h3 = 0xa54ff53a;
  let h4 = 0x510e527f;
  let h5 = 0x9b05688c;
  let h6 = 0x1f83d9ab;
  let h7 = 0x5be0cd19;

  const w = new Uint32Array(64);
  for (let offset = 0; offset < paddedLen; offset += 64) {
    for (let i = 0; i < 16; i += 1) {
      w[i] = view.getUint32(offset + i * 4, false);
    }
    for (let i = 16; i < 64; i += 1) {
      const s0 = ((w[i - 15] >>> 7) | (w[i - 15] << 25))
        ^ ((w[i - 15] >>> 18) | (w[i - 15] << 14))
        ^ (w[i - 15] >>> 3);
      const s1 = ((w[i - 2] >>> 17) | (w[i - 2] << 15))
        ^ ((w[i - 2] >>> 19) | (w[i - 2] << 13))
        ^ (w[i - 2] >>> 10);
      w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
    }

    let a = h0;
    let b = h1;
    let c = h2;
    let d = h3;
    let e = h4;
    let f = h5;
    let g = h6;
    let h = h7;

    for (let i = 0; i < 64; i += 1) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const ch = (e & f) ^ (~e & g);
      const temp1 = (h + S1 + ch + SHA256_K[i] + w[i]) >>> 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (S0 + maj) >>> 0;

      h = g;
      g = f;
      f = e;
      e = (d + temp1) >>> 0;
      d = c;
      c = b;
      b = a;
      a = (temp1 + temp2) >>> 0;
    }

    h0 = (h0 + a) >>> 0;
    h1 = (h1 + b) >>> 0;
    h2 = (h2 + c) >>> 0;
    h3 = (h3 + d) >>> 0;
    h4 = (h4 + e) >>> 0;
    h5 = (h5 + f) >>> 0;
    h6 = (h6 + g) >>> 0;
    h7 = (h7 + h) >>> 0;
  }

  return [h0, h1, h2, h3, h4, h5, h6, h7]
    .map((n) => n.toString(16).padStart(8, '0'))
    .join('');
}

// ===== Sanitização e normalização =====

export function importText(raw) {
  if (typeof raw !== 'string') return '';
  return raw.replace(CONTROL_CHARS_RE, ' ').trim().slice(0, IMPORT_MAX_TEXT_LEN);
}

export function sanitizeSafeImportText(raw, fallback = '') {
  const cleaned = importText(raw);
  if (!cleaned) return fallback;
  if (containsSensitiveListeningData(cleaned)) return fallback;
  const redacted = redactSecrets(cleaned).trim();
  if (!redacted || redacted !== cleaned || containsSensitiveListeningData(redacted)) {
    return fallback;
  }
  return redacted.slice(0, IMPORT_MAX_TEXT_LEN).trim() || fallback;
}

export function sanitizeImportReference(raw) {
  const cleaned = importText(raw);
  return REFERENCE_RE.test(cleaned) ? cleaned : '';
}

export function sanitizeImportFileName(raw) {
  if (typeof raw !== 'string') return '';
  let candidate = raw.replace(CONTROL_CHARS_RE, '').trim();
  if (!candidate) return '';
  if (/^file:\/\//i.test(candidate)) {
    candidate = candidate.slice(7);
  }
  const slashIdx = Math.max(candidate.lastIndexOf('/'), candidate.lastIndexOf('\\'));
  if (slashIdx >= 0) {
    candidate = candidate.slice(slashIdx + 1);
  }
  candidate = candidate.split('?')[0].split('#')[0].trim();
  if (candidate.includes('%')) {
    try {
      const decoded = decodeURIComponent(candidate);
      if (!CONTROL_CHAR_TEST_RE.test(decoded) && !decoded.includes('/') && !decoded.includes('\\') && !decoded.includes(':')) {
        candidate = decoded.trim();
      }
    } catch {
      // Mantém original se percent-encoding for inválido
    }
  }
  candidate = candidate.slice(0, IMPORT_MAX_TEXT_LEN).trim();
  if (!candidate || candidate.includes('/') || candidate.includes('\\') || candidate.includes(':')) {
    return '';
  }
  if (containsSensitiveListeningData(candidate)) {
    return '';
  }
  return candidate;
}

function sanitizeLocalSongId(raw) {
  const candidate = typeof raw === 'string' ? raw.trim() : '';
  if (!candidate || !SAFE_LOCAL_SONG_ID_RE.test(candidate) || containsSensitiveListeningData(candidate)) {
    return '';
  }
  return candidate;
}

export function normalizeImportTrack(raw = {}) {
  const src = raw && typeof raw === 'object' ? raw : {};
  const durationNum = Number(src.duration);
  const duration = Number.isFinite(durationNum) && durationNum > 0
    ? Math.min(86_400_000 * 7, Math.trunc(durationNum))
    : 0;
  return {
    title: sanitizeSafeImportText(src.title, ''),
    artist: sanitizeSafeImportText(src.artist, ''),
    album: sanitizeSafeImportText(src.album, ''),
    duration,
    reference: sanitizeImportReference(src.reference),
    fileName: sanitizeImportFileName(src.fileName),
  };
}

export function trackDisplayLabel(track) {
  const t = track || {};
  if (t.title) return t.title;
  if (t.fileName) {
    const idx = t.fileName.lastIndexOf('.');
    const base = idx > 0 ? t.fileName.slice(0, idx) : t.fileName;
    if (base.trim()) return base.trim();
  }
  if (t.reference) return t.reference;
  return 'Faixa sem título';
}

export function matchKey(value) {
  return folded(value).replace(WHITESPACE_RE, ' ');
}

export function baseTitleKey(titleKey) {
  return String(titleKey || '')
    .split(' (')[0]
    .split(' [')[0]
    .split(' - ')[0]
    .trim();
}

export function toImportTrackJson(track) {
  const normalized = normalizeImportTrack(track);
  return {
    title: normalized.title,
    artist: normalized.artist,
    album: normalized.album,
    duration: normalized.duration,
    reference: normalized.reference,
    fileName: normalized.fileName,
  };
}

export function buildPlaylistDraft(name, tracks) {
  const safeName = sanitizeSafeImportText(name, 'Playlist importada');
  const normalizedTracks = (Array.isArray(tracks) ? tracks : []).map((t) => normalizeImportTrack(t));
  const payload = JSON.stringify({
    name: safeName,
    tracks: normalizedTracks.map(toImportTrackJson),
  });
  const id = sha256Hex(payload);
  return {
    id,
    name: safeName,
    entries: normalizedTracks.map((track) => ({ track, choice: null })),
  };
}

// ===== Decodificação segura e limites =====

function toUint8Array(input) {
  if (input instanceof Uint8Array) return input;
  if (input instanceof ArrayBuffer) return new Uint8Array(input);
  if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
  if (typeof input === 'string') return new TextEncoder().encode(input);
  throw new ImportFileError('Conteúdo de arquivo inválido.');
}

export function decodeImportBytes(bytesOrString, { legacy = false } = {}) {
  const bytes = toUint8Array(bytesOrString);
  if (bytes.byteLength > IMPORT_LIMIT_BYTES) {
    throw new ImportFileError('O arquivo ultrapassa 8 MB.');
  }
  let encoding = 'utf-8';
  if (bytes.byteLength >= 2 && bytes[0] === 0xff && bytes[1] === 0xfe) {
    encoding = 'utf-16le';
  } else if (bytes.byteLength >= 2 && bytes[0] === 0xfe && bytes[1] === 0xff) {
    encoding = 'utf-16be';
  }

  try {
    const decoded = new TextDecoder(encoding, { fatal: true }).decode(bytes);
    return decoded.startsWith('\uFEFF') ? decoded.slice(1) : decoded;
  } catch {
    if (legacy && encoding === 'utf-8') {
      try {
        const decoded = new TextDecoder('windows-1252').decode(bytes);
        return decoded.startsWith('\uFEFF') ? decoded.slice(1) : decoded;
      } catch {
        throw new ImportFileError('A codificação do arquivo não é compatível. Exporte em UTF-8.');
      }
    }
    throw new ImportFileError('A codificação do arquivo não é compatível. Exporte em UTF-8.');
  }
}

export function limitImportJsonDepth(body) {
  const text = String(body ?? '');
  let depth = 0;
  let quote = null;
  let escaped = false;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (escaped) {
      escaped = false;
    } else if (quote !== null && ch === '\\') {
      escaped = true;
    } else if (quote !== null && ch === quote) {
      quote = null;
    } else if (quote !== null) {
      // dentro de string
    } else if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '{' || ch === '[') {
      depth += 1;
      if (depth > IMPORT_MAX_JSON_DEPTH) {
        throw new ImportFileError('O JSON contém níveis demais.');
      }
    } else if (ch === '}' || ch === ']') {
      depth -= 1;
      if (depth < 0) {
        throw new ImportFileError('A estrutura JSON é inválida.');
      }
    }
  }
  if (depth !== 0 || quote !== null) {
    throw new ImportFileError('A estrutura JSON está incompleta.');
  }
}

export function validateImportSize(listsCount, tracksCount) {
  if (listsCount === 0 || tracksCount === 0) {
    throw new ImportFileError('Nenhuma playlist com faixas foi encontrada.');
  }
  if (listsCount > IMPORT_LIMIT_LISTS || tracksCount > IMPORT_LIMIT_ENTRIES) {
    throw new ImportFileError('Use até 200 playlists e 20 mil faixas por arquivo.');
  }
}

// ===== Parser Spotify JSON =====

function spotifyReference(track) {
  if (!track || typeof track !== 'object') return '';
  const raw = importText(track.uri) || importText(track.trackUri);
  return SPOTIFY_URI_RE.test(raw) ? raw : '';
}

function parseSpotifyTrack(item) {
  if (!item || typeof item !== 'object' || Array.isArray(item)) {
    return normalizeImportTrack({});
  }
  const track = (item.track && typeof item.track === 'object' && !Array.isArray(item.track) ? item.track : null)
    || (item.localTrack && typeof item.localTrack === 'object' && !Array.isArray(item.localTrack) ? item.localTrack : null)
    || (item.episode && typeof item.episode === 'object' && !Array.isArray(item.episode) ? item.episode : null)
    || item;

  const firstArtist = Array.isArray(track.artists) && track.artists[0] && typeof track.artists[0] === 'object'
    ? track.artists[0].name
    : '';
  const artist = sanitizeSafeImportText(track.artistName, '')
    || sanitizeSafeImportText(firstArtist, '');
  const album = sanitizeSafeImportText(track.albumName, '')
    || sanitizeSafeImportText(track.album?.name, '');
  const title = sanitizeSafeImportText(track.trackName, '')
    || sanitizeSafeImportText(track.name, '')
    || sanitizeSafeImportText(track.episodeName, '');
  const durationMs = Number(track.duration_ms);
  return normalizeImportTrack({
    title,
    artist,
    album,
    duration: Number.isFinite(durationMs) && durationMs > 0 ? Math.trunc(durationMs) : 0,
    reference: spotifyReference(track),
    fileName: '',
  });
}

export function parseSpotifyJson(body, fallbackName = 'Playlist importada') {
  limitImportJsonDepth(body);
  let parsed;
  try {
    parsed = JSON.parse(body);
  } catch {
    throw new ImportFileError('O arquivo JSON está malformado.');
  }

  let groups;
  if (Array.isArray(parsed)) {
    groups = parsed;
  } else if (parsed && typeof parsed === 'object') {
    if (Object.prototype.hasOwnProperty.call(parsed, 'format')) {
      throw new ImportFileError('Para um backup do Ouvira, use Restaurar backup.');
    }
    groups = Array.isArray(parsed.playlists) ? parsed.playlists : [parsed];
  } else {
    throw new ImportFileError('Estrutura JSON de playlist incompatível.');
  }

  if (groups.length > IMPORT_LIMIT_LISTS) {
    throw new ImportFileError('O arquivo contém mais de 200 playlists.');
  }

  let total = 0;
  const lists = [];
  for (let i = 0; i < groups.length; i += 1) {
    const group = groups[i];
    if (!group || typeof group !== 'object' || Array.isArray(group)) {
      throw new ImportFileError('Estrutura JSON de playlist incompatível.');
    }
    const items = Array.isArray(group.items)
      ? group.items
      : (Array.isArray(group.tracks)
        ? group.tracks
        : (Array.isArray(group.tracks?.items) ? group.tracks.items : null));
    if (!items) {
      throw new ImportFileError('O JSON não contém itens de uma playlist Spotify.');
    }
    total += items.length;
    if (total > IMPORT_LIMIT_ENTRIES) {
      throw new ImportFileError('O arquivo contém mais de 20 mil faixas.');
    }
    const name = sanitizeSafeImportText(group.name, sanitizeSafeImportText(fallbackName, 'Playlist importada'));
    const tracks = items.map((row) => parseSpotifyTrack(row));
    if (tracks.length > 0) {
      lists.push({
        name,
        tracks,
        draft: () => buildPlaylistDraft(name, tracks),
      });
    }
  }
  validateImportSize(lists.length, lists.reduce((acc, l) => acc + l.tracks.length, 0));
  return lists;
}

// ===== Parser YouTube Takeout CSV com mapeamento de colunas =====

function detectCsvDelimiter(body) {
  let quoted = false;
  const counts = { ',': 0, ';': 0, '\t': 0 };
  for (let i = 0; i < body.length; i += 1) {
    const ch = body[i];
    if (ch === '"') quoted = !quoted;
    if (!quoted && (ch === '\n' || ch === '\r')) break;
    if (!quoted && Object.prototype.hasOwnProperty.call(counts, ch)) {
      counts[ch] += 1;
    }
  }
  let best = ',';
  for (const delim of [',', ';', '\t']) {
    if (counts[delim] > counts[best]) best = delim;
  }
  return best;
}

function parseCsvRecords(body, delimiter) {
  const rows = [];
  const fields = [];
  let field = '';
  let quoted = false;
  let closed = false;

  const endField = () => {
    if (fields.length >= IMPORT_MAX_CSV_COLUMNS) {
      throw new ImportFileError('Use um CSV com até 128 colunas.');
    }
    fields.push(field);
    field = '';
    closed = false;
  };

  const endRow = () => {
    endField();
    if (fields.some((cell) => cell.trim().length > 0)) {
      rows.push([...fields]);
    }
    fields.length = 0;
    if (rows.length > IMPORT_LIMIT_ENTRIES + 4) {
      throw new ImportFileError('O CSV contém mais de 20 mil faixas.');
    }
  };

  let index = 0;
  while (index < body.length) {
    const ch = body[index];
    index += 1;
    if (quoted && ch === '"' && body[index] === '"') {
      field += '"';
      index += 1;
    } else if (quoted && ch === '"') {
      quoted = false;
      closed = true;
    } else if (quoted) {
      field += ch;
    } else if (ch === delimiter) {
      endField();
    } else if (ch === '\n' || ch === '\r') {
      if (ch === '\r' && body[index] === '\n') index += 1;
      endRow();
    } else if (ch === '"' && field.length === 0 && !closed) {
      quoted = true;
    } else if (closed && /\s/.test(ch)) {
      // ignora espaços após fechamento de aspas
    } else if (closed || ch === '"') {
      throw new ImportFileError('Confira as aspas e o separador do CSV.');
    } else {
      field += ch;
    }
  }

  if (quoted) {
    throw new ImportFileError('Há um campo CSV com aspas abertas.');
  }
  if (field.length > 0 || fields.length > 0 || closed) {
    endRow();
  }
  return rows;
}

export class ImportCsvDocument {
  constructor(name, columns, rows) {
    this.name = sanitizeSafeImportText(name, 'Playlist importada');
    this.columns = columns.map((col, idx) => sanitizeSafeImportText(col, `Coluna ${idx + 1}`));
    this.rows = rows;
    this.rowCount = rows.length;
    this.defaults = {};
    for (const field of CSV_FIELDS) {
      this.defaults[field.key] = columns.findIndex((col) => field.aliases.includes(folded(col)));
    }
  }

  sampleRows(limit = 3) {
    return this.rows.slice(0, limit).map((row) => row.map((cell) => sanitizeSafeImportText(cell, '')));
  }

  buildPlaylist(mapping = this.defaults, customName = null) {
    const map = {
      title: Number.isInteger(mapping?.title) ? mapping.title : -1,
      artist: Number.isInteger(mapping?.artist) ? mapping.artist : -1,
      album: Number.isInteger(mapping?.album) ? mapping.album : -1,
      videoId: Number.isInteger(mapping?.videoId) ? mapping.videoId : -1,
    };
    const tracks = this.rows.map((row) => {
      const valueAt = (idx) => (idx >= 0 && idx < row.length ? importText(row[idx]) : '');
      const rawVideoId = valueAt(map.videoId);
      const reference = YOUTUBE_ID_RE.test(rawVideoId) ? `YouTube ${rawVideoId}` : '';
      return normalizeImportTrack({
        title: valueAt(map.title),
        artist: valueAt(map.artist),
        album: valueAt(map.album),
        duration: 0,
        reference,
        fileName: '',
      });
    });

    if (!tracks.some((t) => t.title.length > 0 || t.reference.length > 0)) {
      throw new ImportFileError('Mapeie uma coluna com o título ou o ID do vídeo.');
    }

    const name = sanitizeSafeImportText(customName || this.name, 'Playlist importada');
    return {
      name,
      tracks,
      draft: () => buildPlaylistDraft(name, tracks),
    };
  }
}

export function parseImportCsv(fallbackName, body) {
  const delimiter = detectCsvDelimiter(body);
  const records = parseCsvRecords(body, delimiter);
  const header = records[0];
  if (!header) {
    throw new ImportFileError('Nenhum cabeçalho CSV foi encontrado.');
  }

  const titleAliases = CSV_FIELDS.find((f) => f.key === 'title').aliases;
  const videoAliases = CSV_FIELDS.find((f) => f.key === 'videoId').aliases;

  const hasMetadata = header.some((col) => folded(col) === 'playlist id');
  const secondHeader = (hasMetadata && !header.some((col) => videoAliases.includes(folded(col))))
    ? records.findIndex((row) => row.some((col) => videoAliases.includes(folded(col))))
    : -1;
  const start = Math.max(0, secondHeader);
  const nameIndex = header.findIndex((col) => titleAliases.includes(folded(col)));
  const playlistName = secondHeader > 1 && nameIndex >= 0
    ? sanitizeSafeImportText(records[1]?.[nameIndex], '')
    : '';
  const rows = records.slice(start + 1);
  validateImportSize(1, rows.length);

  const rawColumns = records[start];
  const width = Math.max(rawColumns.length, ...rows.map((r) => r.length));
  const columns = Array.from({ length: width }, (_, idx) => importText(rawColumns[idx] || ''));
  return new ImportCsvDocument(playlistName || fallbackName, columns, rows);
}

// ===== Parser M3U / M3U8 de arquivos (rejeita HLS e streaming) =====

export function parseM3uTracks(body) {
  const tracks = [];
  let metadata = normalizeImportTrack({});
  const lines = String(body ?? '').split(/\r?\n/);

  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i].trim();
    if (!line) continue;

    if (/^#EXT-X-/i.test(line)) {
      throw new ImportFileError('Este M3U8 é um manifesto HLS. Escolha uma playlist de arquivos.');
    }

    if (/^#EXTINF:/i.test(line)) {
      const header = line.slice(8);
      const commaIdx = header.indexOf(',');
      const durationRaw = (commaIdx >= 0 ? header.slice(0, commaIdx) : header).trim().split(/\s+/)[0];
      const durationSec = Number(durationRaw);
      const validDurationMs = Number.isFinite(durationSec) && durationSec >= 0 && durationSec <= 86_400
        ? Math.trunc(durationSec * 1000)
        : 0;
      const label = commaIdx >= 0 ? importText(header.slice(commaIdx + 1)) : '';
      const dashIdx = label.indexOf(' - ');
      if (dashIdx >= 0) {
        metadata = normalizeImportTrack({
          artist: label.slice(0, dashIdx).trim(),
          title: label.slice(dashIdx + 3).trim(),
          duration: validDurationMs,
        });
      } else {
        metadata = normalizeImportTrack({
          title: label,
          duration: validDurationMs,
        });
      }
      continue;
    }

    if (line.startsWith('#')) {
      continue;
    }

    // Rejeita qualquer URL de streaming ou rede (http, https, rtsp, rtmp, mms, udp, etc.)
    if (STREAM_URI_SCHEME_RE.test(line) && !/^file:\/\//i.test(line)) {
      throw new ImportFileError('Este M3U/M3U8 contém endereços de streaming ou rede. Escolha uma playlist de arquivos.');
    }

    const fileName = sanitizeImportFileName(line);
    tracks.push(normalizeImportTrack({ ...metadata, fileName }));
    metadata = normalizeImportTrack({});
    if (tracks.length > IMPORT_LIMIT_ENTRIES) {
      throw new ImportFileError('O arquivo contém mais de 20 mil faixas.');
    }
  }

  return tracks;
}

// ===== Ponto de entrada unificado de importação por arquivo =====

export function parseImportFile(fileName, bytesOrString) {
  const safeInputName = String(fileName ?? '').replace(/^.*[\\/]/, '').trim();
  const dotIdx = safeInputName.lastIndexOf('.');
  const extension = dotIdx >= 0 ? safeInputName.slice(dotIdx + 1).toLowerCase() : '';
  const baseFallback = dotIdx > 0 ? safeInputName.slice(0, dotIdx) : safeInputName;
  const fallback = sanitizeSafeImportText(baseFallback, 'Playlist importada');

  const body = decodeImportBytes(bytesOrString, {
    legacy: extension === 'csv' || extension === 'm3u',
  }).trimStart();

  if (!body.trim()) {
    throw new ImportFileError('O arquivo está vazio.');
  }

  if (extension === 'csv') {
    return { kind: 'csv', lists: [], csv: parseImportCsv(fallback, body) };
  }

  if (body.startsWith('{') || body.startsWith('[')) {
    const lists = parseSpotifyJson(body, fallback);
    return { kind: 'playlists', lists, csv: null };
  }

  if (
    extension === 'm3u'
    || extension === 'm3u8'
    || /^#EXTM3U\b/i.test(body)
    || /^#EXTINF:/i.test(body)
    || /^#EXT-X-/i.test(body)
  ) {
    const tracks = parseM3uTracks(body);
    validateImportSize(tracks.length > 0 ? 1 : 0, tracks.length);
    const list = {
      name: fallback,
      tracks,
      draft: () => buildPlaylistDraft(fallback, tracks),
    };
    return { kind: 'playlists', lists: [list], csv: null };
  }

  throw new ImportFileError('Escolha um arquivo Spotify JSON, YouTube Takeout CSV ou M3U/M3U8 de arquivos.');
}

// ===== Backup Ouvira JSON v1 (exato: ImportLibraryStore.kt) =====

export function encodeImportBackup(lists, { includeLocalIds = false } = {}) {
  const safeLists = (Array.isArray(lists) ? lists : []).map((list) => ({
    id: String(list.id || ''),
    name: sanitizeSafeImportText(list.name, 'Playlist importada'),
    entries: (Array.isArray(list.entries) ? list.entries : []).map((entry) => {
      const obj = {
        track: toImportTrackJson(entry.track),
      };
      if (entry.choice && entry.choice.recording) {
        obj.recording = toImportTrackJson(entry.choice.recording);
        if (includeLocalIds) {
          const safeSongId = sanitizeLocalSongId(entry.choice.songId);
          if (safeSongId) obj.songId = safeSongId;
        }
      }
      return obj;
    }),
  }));

  return JSON.stringify({
    format: IMPORT_BACKUP_FORMAT,
    version: IMPORT_BACKUP_VERSION,
    playlists: safeLists,
  });
}

export function decodeImportBackup(body, { includeLocalIds = false } = {}) {
  limitImportJsonDepth(body);
  let root;
  try {
    root = JSON.parse(body);
  } catch {
    throw new ImportFileError('Este arquivo não é um backup compatível do Ouvira.');
  }
  if (
    !root
    || typeof root !== 'object'
    || Array.isArray(root)
    || importText(root.format) !== IMPORT_BACKUP_FORMAT
    || root.version !== IMPORT_BACKUP_VERSION
    || !Array.isArray(root.playlists)
  ) {
    throw new ImportFileError('Este arquivo não é um backup compatível do Ouvira.');
  }

  const playlists = root.playlists;
  if (playlists.length === 0) return [];
  if (playlists.length > IMPORT_LIMIT_LISTS) {
    throw new ImportFileError('O backup contém mais de 200 playlists.');
  }

  let total = 0;
  const seenIds = new Set();
  const result = playlists.map((playlist) => {
    if (!playlist || typeof playlist !== 'object' || Array.isArray(playlist)) {
      throw new ImportFileError('Uma playlist do backup contém dados inválidos.');
    }
    const id = importText(playlist.id);
    const rows = playlist.entries;
    if (!Array.isArray(rows) || rows.length === 0 || !BACKUP_ID_RE.test(id)) {
      throw new ImportFileError('Uma playlist do backup contém dados inválidos.');
    }
    total += rows.length;
    if (total > IMPORT_LIMIT_ENTRIES) {
      throw new ImportFileError('Uma playlist do backup contém dados inválidos.');
    }
    if (seenIds.has(id)) {
      throw new ImportFileError('O backup repete uma playlist.');
    }
    seenIds.add(id);

    const name = sanitizeSafeImportText(playlist.name, 'Playlist importada');
    const entries = rows.map((row) => {
      if (!row || typeof row !== 'object' || Array.isArray(row) || !row.track || typeof row.track !== 'object') {
        throw new ImportFileError('Uma playlist do backup contém dados inválidos.');
      }
      const track = normalizeImportTrack(row.track);
      let choice = null;
      if (row.recording && typeof row.recording === 'object' && !Array.isArray(row.recording)) {
        const songId = includeLocalIds ? sanitizeLocalSongId(row.songId) : '';
        choice = {
          songId,
          recording: normalizeImportTrack(row.recording),
        };
      }
      return { track, choice };
    });

    return { id, name, entries };
  });

  return result;
}

export function writeImportBackup(lists) {
  return encodeImportBackup(lists, { includeLocalIds: false });
}

export function readImportBackup(bytesOrString) {
  const body = decodeImportBytes(bytesOrString, { legacy: false });
  const lists = decodeImportBackup(body, { includeLocalIds: false });
  validateImportSize(lists.length, lists.reduce((acc, l) => acc + l.entries.length, 0));
  return lists;
}

// ===== Correspondência local sem confundir versões (`ImportMatches.kt`) =====

export function trackToImportRecording(song) {
  const rawArtist = String(song?.artist || '');
  const artist = (rawArtist === 'Artista desconhecido' || rawArtist === 'Google Drive') ? '' : rawArtist;
  const rawAlbum = String(song?.album || '');
  const album = (rawAlbum === 'Sem álbum' || rawAlbum === 'Arquivos locais') ? '' : rawAlbum;
  const duration = Math.max(0, Math.trunc(Number(song?.durationMs ?? song?.duration) || 0));
  return normalizeImportTrack({
    title: song?.title || '',
    artist,
    album,
    duration,
    reference: '',
    fileName: '',
  });
}

export function songAsImportChoice(song) {
  return {
    songId: sanitizeLocalSongId(song?.recordingId || song?.id || ''),
    recording: trackToImportRecording(song),
  };
}

function getSongId(song) {
  return String(song?.recordingId || song?.id || '');
}

function getSongFileName(song) {
  return sanitizeImportFileName(song?.fileName || song?.file?.name || '');
}

function confirmsTrack(wanted, offered) {
  const wantedTitle = matchKey(wanted.title);
  const offeredTitle = matchKey(offered.title);
  if (!wantedTitle || wantedTitle !== offeredTitle) return false;

  const wantedArtist = matchKey(wanted.artist);
  const offeredArtist = matchKey(offered.artist);
  if (!wantedArtist || wantedArtist !== offeredArtist) return false;

  const wantedAlbum = matchKey(wanted.album);
  const offeredAlbum = matchKey(offered.album);
  if (wantedAlbum && offeredAlbum && wantedAlbum !== offeredAlbum) return false;

  // Não confunde faixa de estúdio com álbum ao vivo/acústico/remix/remaster etc.
  if (!wantedAlbum && offeredAlbum) {
    ALTERNATE_VERSION_RE.lastIndex = 0;
    let m;
    while ((m = ALTERNATE_VERSION_RE.exec(offeredAlbum)) !== null) {
      if (!wantedTitle.includes(m[0])) return false;
    }
  }

  const wantedDuration = Number(wanted.duration) || 0;
  const offeredDuration = Number(offered.duration) || 0;
  if (wantedDuration > 0 && offeredDuration > 0 && Math.abs(wantedDuration - offeredDuration) > 3_000) {
    return false;
  }
  return true;
}

function singleMatching(items, predicate) {
  let found = null;
  for (let i = 0; i < items.length; i += 1) {
    if (predicate(items[i])) {
      if (found !== null) return null; // ambíguo: exige revisão manual
      found = items[i];
    }
  }
  return found;
}

export class ImportMatcher {
  constructor(library = []) {
    this.available = (Array.isArray(library) ? library : []).filter((song) => (
      song && song.available !== false && !song.hidden
    ));
    this.byId = new Map();
    this.recordings = new Map();
    this.byTitle = new Map();
    this.byFile = new Map();
    this.versions = new Map();

    const pushMap = (map, key, song) => {
      if (!key) return;
      const arr = map.get(key);
      if (arr) arr.push(song);
      else map.set(key, [song]);
    };

    for (const song of this.available) {
      const id = getSongId(song);
      if (id) this.byId.set(id, song);
      const rec = trackToImportRecording(song);
      this.recordings.set(song, rec);
      const titleKey = matchKey(song.title);
      pushMap(this.byTitle, titleKey, song);
      pushMap(this.versions, baseTitleKey(titleKey), song);
      const fileName = getSongFileName(song);
      if (fileName) {
        pushMap(this.byFile, matchKey(fileName), song);
      }
    }
  }

  _candidates(track) {
    const t = track || {};
    const title = matchKey(t.title);
    const fileName = String(t.fileName || '');
    const dotIdx = fileName.lastIndexOf('.');
    const fileBase = dotIdx > 0 ? fileName.slice(0, dotIdx) : fileName;
    const fileTitle = matchKey(fileBase);
    const fileKey = matchKey(fileName);

    const seen = new Set();
    const out = [];
    const addAll = (list) => {
      if (!list) return;
      for (const song of list) {
        if (!seen.has(song)) {
          seen.add(song);
          out.push(song);
        }
      }
    };

    addAll(this.byTitle.get(title));
    addAll(this.byTitle.get(fileTitle));
    addAll(this.byFile.get(fileKey));
    if (title) {
      addAll(this.versions.get(baseTitleKey(title)));
    }
    return out;
  }

  match(entry) {
    const choice = entry?.choice || null;
    if (choice) {
      const selected = choice.songId ? this.byId.get(choice.songId) : null;
      if (selected && this.recordings.has(selected)) {
        return { kind: ImportMatchKind.FOUND, song: selected, suggestions: [] };
      }
      const suggestions = this._candidates(choice.recording);
      const recovered = singleMatching(suggestions, (s) => confirmsTrack(choice.recording, this.recordings.get(s)));
      if (recovered) {
        return { kind: ImportMatchKind.FOUND, song: recovered, suggestions: [] };
      }
      return { kind: ImportMatchKind.UNAVAILABLE, song: null, suggestions: suggestions.slice(0, 50) };
    }

    const suggestions = this._candidates(entry?.track);
    const exact = singleMatching(suggestions, (s) => confirmsTrack(entry.track, this.recordings.get(s)));
    if (exact) {
      return { kind: ImportMatchKind.FOUND, song: exact, suggestions: [] };
    }
    if (suggestions.length > 0) {
      return { kind: ImportMatchKind.REVIEW, song: null, suggestions: suggestions.slice(0, 50) };
    }
    return { kind: ImportMatchKind.MISSING, song: null, suggestions: [] };
  }

  matchAll(entries = []) {
    return entries.map((entry) => this.match(entry));
  }

  search(query, { limit = 50 } = {}) {
    const words = matchKey(query).split(' ').filter(Boolean);
    const out = [];
    for (const song of this.available) {
      if (words.length > 0) {
        const hay = matchKey(`${song.title || ''} ${song.artist || ''} ${song.album || ''} ${song.folder || ''} ${getSongFileName(song)}`);
        if (!words.every((w) => hay.includes(w))) continue;
      }
      out.push(song);
      if (out.length >= limit) break;
    }
    return out;
  }
}

export function filterPlaylistEntries(playlist, matches, query = '', { pendingOnly = false } = {}) {
  const entries = Array.isArray(playlist?.entries) ? playlist.entries : [];
  const words = matchKey(query).split(' ').filter(Boolean);
  const result = [];

  for (let position = 0; position < entries.length; position += 1) {
    const entry = entries[position];
    const match = matches?.[position] || { kind: ImportMatchKind.MISSING, song: null, suggestions: [] };
    if (pendingOnly && match.kind === ImportMatchKind.FOUND) continue;
    if (words.length > 0) {
      const hay = matchKey([
        entry.track?.title,
        entry.track?.artist,
        entry.track?.album,
        entry.track?.reference,
        entry.track?.fileName,
        entry.choice?.recording?.title,
        entry.choice?.recording?.artist,
        match.song?.title,
        match.song?.artist,
        match.song?.album,
      ].filter(Boolean).join(' '));
      if (!words.every((w) => hay.includes(w))) continue;
    }
    result.push({ position, entry, match });
  }
  return result;
}

export function filterSavedPlaylists(playlists = [], query = '') {
  const words = matchKey(query).split(' ').filter(Boolean);
  if (words.length === 0) return [...playlists];
  return playlists.filter((list) => {
    const titleHay = matchKey(list.name);
    if (words.every((w) => titleHay.includes(w))) return true;
    return (list.entries || []).some((entry) => {
      const hay = matchKey(`${list.name} ${entry.track?.title || ''} ${entry.track?.artist || ''} ${entry.track?.album || ''} ${entry.track?.fileName || ''}`);
      return words.every((w) => hay.includes(w));
    });
  });
}

// ===== Reprodução confirmada preservando A B A, ausentes e fila anterior =====

export function planImportedPlaylistPlayback(playlist, matches, libraryById = null) {
  const entries = Array.isArray(playlist?.entries) ? playlist.entries : [];
  const playable = [];
  let missingCount = 0;
  let reviewCount = 0;
  let unavailableCount = 0;

  for (let i = 0; i < entries.length; i += 1) {
    const match = matches?.[i];
    if (match?.kind === ImportMatchKind.FOUND && match.song) {
      const songId = getSongId(match.song);
      const liveSong = libraryById && songId ? libraryById.get(songId) : match.song;
      if (liveSong && liveSong.available !== false) {
        playable.push({ position: i, song: liveSong });
        continue;
      }
      unavailableCount += 1;
      continue;
    }
    if (match?.kind === ImportMatchKind.REVIEW) reviewCount += 1;
    else if (match?.kind === ImportMatchKind.UNAVAILABLE) unavailableCount += 1;
    else missingCount += 1;
  }

  return {
    playlistId: playlist?.id || '',
    playlistName: playlist?.name || 'Playlist importada',
    totalCount: entries.length,
    foundCount: playable.length,
    missingCount,
    reviewCount,
    unavailableCount,
    skippedCount: entries.length - playable.length,
    playable,
  };
}

export function applyConfirmedImportPlayback(queueEngine, plan, { confirmed = false, trackToQueueItem } = {}) {
  if (!confirmed) {
    return { ok: false, reason: 'confirmation_required', appliedCount: 0 };
  }
  if (!plan || !Array.isArray(plan.playable) || plan.playable.length === 0) {
    return { ok: false, reason: 'no_playable_tracks', appliedCount: 0 };
  }

  const mapItem = typeof trackToQueueItem === 'function'
    ? trackToQueueItem
    : (song) => ({
      recordingId: getSongId(song),
      title: song.title || 'Faixa',
      artist: song.artist || 'Artista desconhecido',
      album: song.album || 'Sem álbum',
      durationMs: Number(song.durationMs ?? song.duration) || 0,
    });

  const items = plan.playable.map((slot) => mapItem(slot.song));
  const previousQueueCount = queueEngine.queue.length;
  const label = `Antes da playlist "${String(plan.playlistName || 'Importada').slice(0, 38)}"`;
  queueEngine.setQueue(items, 0, {
    saveCurrentLabel: previousQueueCount > 0 ? label : null,
  });

  return {
    ok: true,
    appliedCount: items.length,
    skippedCount: plan.skippedCount || 0,
    preservedPreviousQueue: previousQueueCount > 0,
  };
}

// ===== Persistência local isolada pelo escopo de Minha escuta =====

export function createMemoryIntegrationsStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    keys: () => [...map.keys()],
    dump: () => Object.fromEntries(map.entries()),
  };
}

function createBrowserIntegrationsStorage() {
  try {
    if (typeof window !== 'undefined' && window.localStorage) {
      window.localStorage.getItem('__ouvira_probe__');
      return {
        getItem: (k) => window.localStorage.getItem(k),
        setItem: (k, v) => window.localStorage.setItem(k, v),
        removeItem: (k) => window.localStorage.removeItem(k),
      };
    }
  } catch {
    // Fallback seguro em memória
  }
  return createMemoryIntegrationsStorage();
}

function clonePlaylist(list) {
  return {
    id: list.id,
    name: list.name,
    entries: list.entries.map((entry) => ({
      track: { ...entry.track },
      choice: entry.choice
        ? { songId: entry.choice.songId, recording: { ...entry.choice.recording } }
        : null,
    })),
  };
}

function withoutLocalIdsSignature(list) {
  return JSON.stringify({
    name: list.name,
    entries: list.entries.map((entry) => ({
      track: toImportTrackJson(entry.track),
      recording: entry.choice ? toImportTrackJson(entry.choice.recording) : null,
    })),
  });
}

export class PlaylistIntegrationsStore {
  constructor({ storage = null, initialScope = null, onChange = null } = {}) {
    this.storage = storage || createBrowserIntegrationsStorage();
    this.onChange = typeof onChange === 'function' ? onChange : null;
    this.scope = resolveListeningScope(initialScope);
    this._lists = this._loadScope(this.scope.scopeId);
  }

  _storageKey(scopeId = this.scope.scopeId) {
    return `${INTEGRATIONS_STORAGE_PREFIX}${scopeId}`;
  }

  _loadScope(scopeId) {
    try {
      const raw = this.storage.getItem(this._storageKey(scopeId));
      if (!raw) return [];
      return decodeImportBackup(raw, { includeLocalIds: true });
    } catch {
      return [];
    }
  }

  _assertScope(expectedScopeId) {
    if (expectedScopeId && expectedScopeId !== this.scope.scopeId) {
      throw new ImportFileError('O escopo ativo mudou. Revise a playlist no escopo atual.');
    }
  }

  _persist(nextLists) {
    if (nextLists.length > 0) {
      validateImportSize(nextLists.length, nextLists.reduce((acc, l) => acc + l.entries.length, 0));
    }
    const encoded = encodeImportBackup(nextLists, { includeLocalIds: true });
    if (new TextEncoder().encode(encoded).byteLength > IMPORT_LIMIT_BYTES) {
      throw new ImportFileError('O catálogo importado ultrapassa 8 MB.');
    }
    if (nextLists.length === 0) {
      this.storage.removeItem(this._storageKey());
    } else {
      this.storage.setItem(this._storageKey(), encoded);
    }
    this._lists = nextLists;
    if (this.onChange) this.onChange(this.getSnapshot());
  }

  setScope(syncSnapshot) {
    const nextScope = resolveListeningScope(syncSnapshot);
    const changed = nextScope.scopeId !== this.scope.scopeId || nextScope.label !== this.scope.label;
    const scopeIdChanged = nextScope.scopeId !== this.scope.scopeId;
    this.scope = nextScope;
    if (scopeIdChanged) {
      this._lists = this._loadScope(nextScope.scopeId);
    }
    if (changed && this.onChange) {
      this.onChange(this.getSnapshot());
    }
    return { changed: scopeIdChanged, scope: { ...this.scope } };
  }

  getScope() {
    return { ...this.scope };
  }

  list() {
    return this._lists.map(clonePlaylist);
  }

  getById(playlistId) {
    const found = this._lists.find((l) => l.id === playlistId);
    return found ? clonePlaylist(found) : null;
  }

  getSnapshot() {
    return {
      scope: { ...this.scope },
      count: this._lists.length,
      totalEntries: this._lists.reduce((acc, l) => acc + l.entries.length, 0),
    };
  }

  add(playlist, { confirmed = false, expectedScopeId = null } = {}) {
    if (!confirmed) {
      throw new ImportFileError('Confirme a prévia antes de salvar a playlist.');
    }
    this._assertScope(expectedScopeId);
    if (!playlist || !BACKUP_ID_RE.test(String(playlist.id || '')) || !Array.isArray(playlist.entries) || playlist.entries.length === 0) {
      throw new ImportFileError('Playlist inválida para salvar.');
    }
    const existing = this._lists.find((l) => l.id === playlist.id);
    if (existing) {
      return {
        saved: clonePlaylist(existing),
        alreadyExisted: true,
        lists: this.list(),
      };
    }
    const sanitized = {
      id: playlist.id,
      name: sanitizeSafeImportText(playlist.name, 'Playlist importada'),
      entries: playlist.entries.map((entry) => ({
        track: normalizeImportTrack(entry.track),
        choice: entry.choice && entry.choice.recording
          ? {
            songId: sanitizeLocalSongId(entry.choice.songId),
            recording: normalizeImportTrack(entry.choice.recording),
          }
          : null,
      })),
    };
    const next = [...this._lists, sanitized];
    this._persist(next);
    return {
      saved: clonePlaylist(sanitized),
      alreadyExisted: false,
      lists: this.list(),
    };
  }

  choose(playlistId, position, choice, { expectedScopeId = null } = {}) {
    this._assertScope(expectedScopeId);
    const listIdx = this._lists.findIndex((l) => l.id === playlistId);
    if (listIdx < 0) {
      throw new ImportFileError('Playlist não encontrada neste escopo.');
    }
    const target = this._lists[listIdx];
    if (!Number.isInteger(position) || position < 0 || position >= target.entries.length) {
      throw new ImportFileError('Ocorrência da faixa fora do intervalo da playlist.');
    }
    const safeChoice = choice && choice.recording
      ? {
        songId: sanitizeLocalSongId(choice.songId),
        recording: normalizeImportTrack(choice.recording),
      }
      : null;

    const nextLists = this._lists.map((list, idx) => {
      if (idx !== listIdx) return list;
      return {
        ...list,
        entries: list.entries.map((entry, pos) => (
          pos === position ? { ...entry, choice: safeChoice } : entry
        )),
      };
    });
    this._persist(nextLists);
    return this.getById(playlistId);
  }

  remove(playlistId, { confirmed = false, expectedScopeId = null } = {}) {
    if (!confirmed) {
      throw new ImportFileError('Confirme antes de remover a playlist salva.');
    }
    this._assertScope(expectedScopeId);
    const nextLists = this._lists.filter((l) => l.id !== playlistId);
    if (nextLists.length === this._lists.length) {
      return { removed: false, lists: this.list() };
    }
    this._persist(nextLists);
    return { removed: true, lists: this.list() };
  }

  restore(backupLists, { confirmed = false, expectedScopeId = null } = {}) {
    if (!confirmed) {
      throw new ImportFileError('Confirme antes de restaurar o backup de playlists.');
    }
    this._assertScope(expectedScopeId);
    const incoming = Array.isArray(backupLists) ? backupLists : [];
    if (incoming.length === 0) {
      throw new ImportFileError('Nenhuma playlist encontrada no backup.');
    }

    const merged = this._lists.map(clonePlaylist);
    const contents = new Set(merged.map(withoutLocalIdsSignature));
    const ids = new Set(merged.map((l) => l.id));
    let addedCount = 0;

    for (const rawList of incoming) {
      const sanitized = {
        id: BACKUP_ID_RE.test(String(rawList.id || '')) ? rawList.id : generateUuid().toLowerCase(),
        name: sanitizeSafeImportText(rawList.name, 'Playlist importada'),
        entries: (Array.isArray(rawList.entries) ? rawList.entries : []).map((entry) => ({
          track: normalizeImportTrack(entry.track),
          choice: entry.choice && entry.choice.recording
            ? { songId: '', recording: normalizeImportTrack(entry.choice.recording) }
            : null,
        })),
      };
      if (sanitized.entries.length === 0) continue;
      const sig = withoutLocalIdsSignature(sanitized);
      if (contents.has(sig)) continue;
      contents.add(sig);
      let id = sanitized.id;
      while (ids.has(id)) {
        id = generateUuid().toLowerCase();
      }
      ids.add(id);
      merged.push({ ...sanitized, id });
      addedCount += 1;
    }

    this._persist(merged);
    return {
      addedCount,
      totalCount: merged.length,
      lists: this.list(),
    };
  }

  exportBackup() {
    if (this._lists.length === 0) {
      throw new ImportFileError('Salve uma playlist antes de exportar.');
    }
    return writeImportBackup(this._lists);
  }
}
