/**
 * Sugestões locais de metadados por nome de arquivo e busca oficial por links HTTPS
 * (Ouvira Web 0.8.0 · docs/contrato-0.8.0.md).
 *
 * Garantias:
 * - Zero chamadas de rede, zero proxy externo, zero OAuth novo, zero gravação em disco.
 * - Sugestões por nome de arquivo são locais, revisáveis e reversíveis (nunca alteram arquivos originais).
 * - Na Web (onde o navegador controla o User-Agent), utiliza links HTTPS diretos para as páginas
 *   oficiais de pesquisa (MusicBrainz, Spotify, YouTube Music e Deezer) e o editor local de capas.
 * - Bloqueia URLs arbitrárias, caminhos, nomes de arquivo privados, IDs internos, tokens e e-mails.
 * - Perfis protegidos não podem usar consultas externas nem reconhecimento acústico.
 */

import { folded } from './logic.mjs';
import { containsForbiddenSyncData } from './sync-contract.mjs';
import { containsForbiddenShareData } from './group-share.mjs';
import { validateLibraryEdit } from './library-backup.mjs';

export const EXTERNAL_SEARCH_MAX_LEN = 160;

const CONTROL_OR_BIDI_RE = /[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/;
const URL_OR_DOMAIN_RE = /\b(?:https?|file|content|ftp|ftps|data|blob|javascript|mailto|smb|sftp):(?:\/\/|:)|\bwww\.[a-z0-9-]+(?:\.[a-z]{2,})+/i;
const PATH_RE = /(?:^|[\s"'(\[])(?:[a-z]:[\\/]|\\\\[a-z0-9._-]+\\|\/(?:users|home|storage|sdcard|mnt|var|tmp|etc|opt|root|media|volumes|downloads|music|documents|android)\b|\.{1,2}[\\/])|[\\]/i;
const MULTI_SLASH_PATH_RE = /(?:^|\s)\/?[^\s/]+\/[^\s/]+\/[^\s/]+/;
const PRIVATE_FILE_EXT_RE = /\.(?:mp3|wav|flac|m4a|ogg|opus|aac|webm|wma|aiff?|alac|lrc|json|csv|m3u8?|txt|pdf|docx?|xlsx?|png|jpe?g|webp|zip|rar|7z|exe|apk|aab|p12|pem|key|env)\b/i;
const INTERNAL_ID_RE = /\b(?:rec_[a-z0-9_-]+|occ_[a-z0-9_-]+|snap_[a-z0-9_-]+|trk_[a-f0-9]{6,}|(?:web-local|web-offline|local-synth):[^\s]+)\b/i;
const UUID_RE = /\b[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\b/i;
const LONG_HEX_ID_RE = /\b[0-9a-f]{24,}\b/i;
const EMAIL_RE = /[^\s@]+@[^\s@]+\.[^\s@]{2,}/i;
const TOKEN_RE = /\b(?:bearer\s+\S+|sb_(?:secret|publishable)_[a-z0-9._-]+|eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}|(?:access_token|refresh_token|id_token|api_key|apikey|token|password|secret|code_verifier)\s*[=:]\s*\S+)/i;

const GENERIC_ARTISTS = new Set([
  '',
  'artista desconhecido',
  'desconhecido',
  'sem artista',
  'unknown',
  'unknown artist',
  'varios artistas',
]);

const GENERIC_FOLDERS = new Set([
  '',
  'arquivos locais',
  'demonstracao local',
  'downloads',
  'download',
  'music',
  'musicas',
  'audio',
  'audios',
  'sem album',
  'sem categoria',
]);

const AUDIO_EXT_STRIP_RE = /\.(?:mp3|wav|flac|m4a|ogg|opus|aac|webm|wma|aiff?|alac)$/i;
const TRACK_PREFIX_RE = /^(?:(?:\[\s*\d{1,3}\s*]|\(\s*\d{1,3}\s*\)|\d{1,2}\s*[-x.]\s*\d{1,3}|\d{1,3})\s*[-._)]\s*|\d{1,3}\s+)/;

export const OFFICIAL_MUSIC_SERVICES = Object.freeze([
  Object.freeze({
    id: 'musicbrainz_recording',
    name: 'MusicBrainz (Gravações)',
    host: 'musicbrainz.org',
    kind: 'metadata',
    description: 'Pesquisa pública oficial de gravações e metadados no MusicBrainz.',
    buildUrl: (query) => `https://musicbrainz.org/search?query=${encodeURIComponent(query)}&type=recording`,
  }),
  Object.freeze({
    id: 'musicbrainz_release',
    name: 'MusicBrainz (Álbuns e capas)',
    host: 'musicbrainz.org',
    kind: 'covers',
    description: 'Pesquisa oficial de lançamentos e capas (Cover Art Archive). Aplique a capa localmente pelo editor de faixa.',
    buildUrl: (query) => `https://musicbrainz.org/search?query=${encodeURIComponent(query)}&type=release`,
  }),
  Object.freeze({
    id: 'spotify',
    name: 'Spotify',
    host: 'open.spotify.com',
    kind: 'streaming',
    description: 'Página oficial de pesquisa no Spotify. Sem OAuth novo nem sincronização de streaming.',
    buildUrl: (query) => `https://open.spotify.com/search/${encodeURIComponent(query)}`,
  }),
  Object.freeze({
    id: 'youtube_music',
    name: 'YouTube Music',
    host: 'music.youtube.com',
    kind: 'streaming',
    description: 'Página oficial de pesquisa no YouTube Music. Use Integrações locais para importar listas.',
    buildUrl: (query) => `https://music.youtube.com/search?q=${encodeURIComponent(query)}`,
  }),
  Object.freeze({
    id: 'deezer',
    name: 'Deezer',
    host: 'www.deezer.com',
    kind: 'streaming',
    description: 'Página oficial de pesquisa na Deezer.',
    buildUrl: (query) => `https://www.deezer.com/search/${encodeURIComponent(query)}`,
  }),
]);

const ALLOWED_OFFICIAL_HOSTS = new Set(OFFICIAL_MUSIC_SERVICES.map((svc) => svc.host));

/**
 * Identifica se o perfil ativo ou o snapshot da conta indica um perfil protegido/restrito.
 * Conforme docs/contrato-0.8.0.md, perfis protegidos não podem usar consultas externas nem reconhecimento.
 */
export function isProtectedProfile(syncSnapshot) {
  if (!syncSnapshot || typeof syncSnapshot !== 'object') return false;
  if (syncSnapshot.protectedProfile === true || syncSnapshot.accessRestricted === true) {
    return true;
  }
  const profile = syncSnapshot.activeProfile;
  if (!profile || typeof profile !== 'object') return false;
  return profile.protected === true
    || profile.isProtected === true
    || profile.is_protected === true
    || profile.restricted === true
    || profile.kids === true
    || profile.parental === true
    || profile.accessMode === 'protected'
    || profile.role === 'kids';
}

function cleanSegment(text) {
  let out = String(text ?? '')
    .replace(CONTROL_OR_BIDI_RE, ' ')
    .trim();
  // Converte underscores em espaços quando não há espaços normais (ex.: "01_Caio_Serra_-_Vento_Sul")
  if (out.includes('_') && (!out.includes(' ') || out.split('_').length > out.split(' ').length)) {
    out = out.replace(/_/g, ' ');
  }
  return out.replace(/\s+/g, ' ').trim();
}

function sanitizeOptionalMetadataField(value, fallback = '') {
  const cleaned = cleanSegment(value).slice(0, 200);
  if (!cleaned) return fallback;
  try {
    return validateLibraryEdit({ title: 'Valido', artist: cleaned, album: '' }).artist;
  } catch {
    return fallback;
  }
}

/**
 * Gera uma sugestão revisável de título, artista e álbum a partir do nome do arquivo local
 * (nunca altera arquivos originais nem aplica automaticamente sem escolha do usuário).
 */
export function suggestMetadataFromTrack(track, displayedTrack = null) {
  if (!track || typeof track !== 'object') {
    return {
      ok: false,
      code: 'NO_TRACK',
      message: 'Selecione uma faixa local para gerar sugestões.',
      suggestion: null,
      changedFields: [],
    };
  }

  const rawFileName = String(track.fileName || track.file?.name || '').trim();
  // Extrai somente o nome-base do arquivo (descarta qualquer segmento de diretório)
  const leafName = rawFileName.replace(/^.*[\\/]/, '').trim();
  const baseNoExt = leafName.replace(AUDIO_EXT_STRIP_RE, '').trim();

  const current = displayedTrack || track;
  const folderLeaf = String(track.folder || '').split(/[\\/]/).at(-1)?.trim() || '';
  const safeFolderAlbum = !GENERIC_FOLDERS.has(folded(folderLeaf))
    ? sanitizeOptionalMetadataField(folderLeaf, '')
    : '';

  let rawTitle = '';
  let rawArtist = '';
  let rawAlbum = '';
  let sourceNote = '';

  if (baseNoExt) {
    const normalizedBase = cleanSegment(baseNoExt);
    const withoutTrackNum = cleanSegment(normalizedBase.replace(TRACK_PREFIX_RE, '')) || normalizedBase;
    const parts = withoutTrackNum.split(/\s+[-–—]\s+/).map((p) => cleanSegment(p)).filter(Boolean);

    if (parts.length >= 3) {
      rawArtist = parts[0];
      rawAlbum = parts[1];
      rawTitle = parts.slice(2).join(' - ');
      sourceNote = 'Padrão detectado no nome do arquivo: Artista - Álbum - Título.';
    } else if (parts.length === 2) {
      rawArtist = parts[0];
      rawTitle = parts[1];
      rawAlbum = safeFolderAlbum || current.album || '';
      sourceNote = 'Padrão detectado no nome do arquivo: Artista - Título.';
    } else {
      rawTitle = withoutTrackNum;
      rawArtist = !GENERIC_ARTISTS.has(folded(current.artist)) ? current.artist : '';
      rawAlbum = safeFolderAlbum || current.album || '';
      sourceNote = 'Título limpo sugerido a partir do nome do arquivo (sem prefixo numérico/extensão).';
    }
  } else {
    rawTitle = cleanSegment(current.title || '');
    rawArtist = !GENERIC_ARTISTS.has(folded(current.artist)) ? cleanSegment(current.artist) : '';
    rawAlbum = safeFolderAlbum || cleanSegment(current.album || '');
    sourceNote = 'Sugestão baseada nos metadados atuais da faixa local.';
  }

  const fallbackTitle = sanitizeOptionalMetadataField(current.title, 'Faixa local') || 'Faixa local';
  const title = sanitizeOptionalMetadataField(rawTitle, fallbackTitle) || fallbackTitle;
  const artist = sanitizeOptionalMetadataField(rawArtist, '');
  const album = sanitizeOptionalMetadataField(rawAlbum, '');

  const suggestion = validateLibraryEdit({ title, artist, album });
  const changedFields = [];
  if (suggestion.title !== String(current.title || '').trim()) changedFields.push('title');
  if (suggestion.artist !== String(current.artist || '').trim()) changedFields.push('artist');
  if (suggestion.album !== String(current.album || '').trim()) changedFields.push('album');

  return {
    ok: true,
    suggestion,
    sourceName: leafName ? cleanSegment(baseNoExt).slice(0, 120) : '',
    sourceNote,
    changedFields,
    hasChanges: changedFields.length > 0,
  };
}

/**
 * Monta um termo inicial seguro de pesquisa a partir dos metadados exibidos (título e artista),
 * sem jamais incluir nomes de arquivo, caminhos, URLs ou identificadores internos.
 */
export function buildInitialSearchTerms(track) {
  if (!track || typeof track !== 'object') return '';
  const title = sanitizeOptionalMetadataField(track.title, '');
  const artistRaw = sanitizeOptionalMetadataField(track.artist, '');
  const artist = GENERIC_ARTISTS.has(folded(artistRaw)) ? '' : artistRaw;
  const combined = [title, artist].filter(Boolean).join(' ').trim().slice(0, EXTERNAL_SEARCH_MAX_LEN);
  const check = validateExternalSearchQuery(combined);
  return check.ok ? check.query : '';
}

/**
 * Valida estritamente o termo de busca externa antes de gerar qualquer link oficial.
 * Bloqueia URLs arbitrárias, caminhos, nomes de arquivo privados, IDs internos, tokens e e-mails.
 */
export function validateExternalSearchQuery(rawQuery) {
  if (typeof rawQuery !== 'string') {
    return { ok: false, code: 'EMPTY', message: 'Digite um termo de busca antes de abrir um serviço oficial.' };
  }
  if (CONTROL_OR_BIDI_RE.test(rawQuery)) {
    return { ok: false, code: 'FORBIDDEN_CHARS', message: 'Remova caracteres de controle ou direção ocultos do termo de busca.' };
  }
  const query = rawQuery.replace(/\s+/g, ' ').trim();
  if (!query) {
    return { ok: false, code: 'EMPTY', message: 'Digite título, artista ou álbum para pesquisar.' };
  }
  if (query.length > EXTERNAL_SEARCH_MAX_LEN) {
    return { ok: false, code: 'TOO_LONG', message: `Use um termo de busca com até ${EXTERNAL_SEARCH_MAX_LEN} caracteres.` };
  }
  if (URL_OR_DOMAIN_RE.test(query)) {
    return { ok: false, code: 'FORBIDDEN_URL', message: 'URLs arbitrárias não são permitidas na busca oficial.' };
  }
  if (EMAIL_RE.test(query)) {
    return { ok: false, code: 'FORBIDDEN_EMAIL', message: 'Remova endereços de e-mail do termo de busca.' };
  }
  if (TOKEN_RE.test(query)) {
    return { ok: false, code: 'FORBIDDEN_TOKEN', message: 'Remova tokens, chaves ou credenciais do termo de busca.' };
  }
  if (PATH_RE.test(query) || MULTI_SLASH_PATH_RE.test(query)) {
    return { ok: false, code: 'FORBIDDEN_PATH', message: 'Caminhos de pasta não podem ser enviados em buscas externas.' };
  }
  if (PRIVATE_FILE_EXT_RE.test(query)) {
    return { ok: false, code: 'FORBIDDEN_FILENAME', message: 'Remova nomes e extensões de arquivo (como .mp3 ou .flac) antes de buscar.' };
  }
  if (INTERNAL_ID_RE.test(query) || UUID_RE.test(query) || LONG_HEX_ID_RE.test(query)) {
    return { ok: false, code: 'FORBIDDEN_ID', message: 'Identificadores internos não podem ser enviados em buscas externas.' };
  }
  if (containsForbiddenSyncData(query) || containsForbiddenShareData(query)) {
    return { ok: false, code: 'FORBIDDEN_DATA', message: 'O termo contém dados privados ou inválidos para consulta externa.' };
  }
  return { ok: true, query };
}

/**
 * Verifica que uma URL gerada é estritamente HTTPS e aponta para um host oficial permitido.
 */
export function isAllowedOfficialSearchUrl(urlString) {
  try {
    const parsed = new URL(String(urlString));
    return parsed.protocol === 'https:'
      && ALLOWED_OFFICIAL_HOSTS.has(parsed.hostname)
      && !parsed.username
      && !parsed.password;
  } catch {
    return false;
  }
}

/**
 * Prepara os links HTTPS oficiais de pesquisa com transparência explícita do que será enviado e a quem.
 * Exige confirmação consciente (`confirmed: true`) e bloqueia perfis protegidos.
 */
export function prepareOfficialSearchLinks(rawQuery, {
  syncSnapshot = null,
  confirmed = false,
} = {}) {
  if (isProtectedProfile(syncSnapshot)) {
    return {
      ok: false,
      code: 'PROTECTED_PROFILE',
      message: 'Perfis protegidos não podem usar consultas externas.',
      query: '',
      disclosure: null,
      links: [],
    };
  }

  const check = validateExternalSearchQuery(rawQuery);
  if (!check.ok) {
    return {
      ok: false,
      code: check.code,
      message: check.message,
      query: '',
      disclosure: null,
      links: [],
    };
  }

  const disclosure = {
    sentText: check.query,
    destinations: OFFICIAL_MUSIC_SERVICES.map((svc) => ({
      id: svc.id,
      name: svc.name,
      host: svc.host,
      kind: svc.kind,
    })),
    summary: `Ao clicar em um serviço oficial, somente o texto "${check.query}" será aberto na página HTTPS oficial escolhida. Nenhum áudio, impressão acústica, nome de arquivo, caminho, e-mail ou token é enviado.`,
  };

  if (!confirmed) {
    return {
      ok: true,
      confirmed: false,
      code: 'CONFIRMATION_REQUIRED',
      query: check.query,
      disclosure,
      links: [],
    };
  }

  const links = OFFICIAL_MUSIC_SERVICES.map((svc) => {
    const url = svc.buildUrl(check.query);
    if (!isAllowedOfficialSearchUrl(url)) {
      throw new Error(`URL oficial inválida para ${svc.name}.`);
    }
    return {
      id: svc.id,
      name: svc.name,
      host: svc.host,
      kind: svc.kind,
      description: svc.description,
      url,
    };
  });

  return {
    ok: true,
    confirmed: true,
    code: 'OK',
    query: check.query,
    disclosure,
    links,
  };
}
