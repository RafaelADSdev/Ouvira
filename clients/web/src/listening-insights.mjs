/**
 * Minha escuta e Replay local do Ouvira Web (0.2.5).
 *
 * Garantias de privacidade e precisão:
 * - 100% local neste navegador: zero chamadas de rede, zero envio a terceiros.
 * - Opt-in explícito desativado por padrão em todos os escopos (visitante, conta e cada perfil).
 * - Isolamento estrito por escopo (visitante vs conta vs perfil A vs perfil B), incluindo
 *   trocas de perfil, login e logout sem vazar dados ou tempo entre sessões.
 * - Medição real de tempo ouvido: ignora pausa, avanço/troca de faixa, seek (manual ou nativo)
 *   e travamentos de buffer; apenas tempo efetivo de reprodução ativa é contabilizado.
 * - Sanitização rigorosa: nunca grava caminhos de arquivo, URIs, e-mails ou tokens.
 * - Exclusão de dados exige confirmação explícita (`{ confirmed: true }`).
 */

import { folded } from './logic.mjs';
import { containsForbiddenSyncData, redactSecrets } from './sync-contract.mjs';

export const LISTENING_STORAGE_PREFIX = 'ouvira.web.listening.v1.';
export const LISTENING_SCHEMA_VERSION = 1;
export const LISTENING_PERIODS = Object.freeze(['7d', '30d', 'year']);

const MAX_RETENTION_DAYS = 740; // 365 dias atuais + 365 dias anteriores + margem
const MAX_TRACKS_PER_SCOPE = 500;
const MIN_FLUSH_MS = 1000;
const PERIODIC_FLUSH_MS = 5000;
const MAX_SINGLE_STEP_WALL_MS = 60_000;

const CONTROL_CHARS_RE = /[\u0000-\u001f\u007f]/g;
const WINDOWS_PATH_RE = /(?:^|[\s"'(\[])[a-z]:[\\/]|\\\\[a-z0-9._-]+\\[a-z0-9._$-]+/i;
const POSIX_PATH_RE = /(?:^|[\s"'(\[])\/(?:users|home|storage|sdcard|mnt|var|tmp|etc|opt|root|media|volumes|downloads|music|documents|android)\b/i;
const MULTI_SEG_PATH_RE = /(?:^|\s)(?:\/\S+\/\S+|[^/\s\\]+[\\/][^/\s\\]+[\\/]\S+)/;
const BACKSLASH_RE = /\\/;
const URI_SCHEME_RE = /\b(?:https?|file|content|ftp|ftps|data|blob|javascript|mailto|smb|sftp):(?:\/\/|:)/i;
const EMAIL_RE = /[^\s@]+@[^\s@]+\.[^\s@]+/i;
const TOKEN_MARKER_RE = /\b(?:bearer\s+\S+|sb_(?:secret|publishable)_[a-z0-9._-]+|eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}|(?:access_token|refresh_token|id_token|api_key|apikey|token|password|code_verifier)[=:]\S+)/i;
const SAFE_KEY_RE = /^[a-z0-9][a-z0-9_-]{1,63}$/i;

const DAY_MS = 24 * 60 * 60 * 1000;
const WEEKDAYS_PT = ['Dom', 'Seg', 'Ter', 'Qua', 'Qui', 'Sex', 'Sáb'];
const MONTHS_PT = ['Jan', 'Fev', 'Mar', 'Abr', 'Mai', 'Jun', 'Jul', 'Ago', 'Set', 'Out', 'Nov', 'Dez'];

function fnv1aHex(input) {
  const str = String(input ?? '');
  let hash = 2166136261;
  for (let i = 0; i < str.length; i += 1) {
    hash ^= str.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  return (hash >>> 0).toString(16).padStart(8, '0');
}

export function containsSensitiveListeningData(value) {
  const text = String(value ?? '');
  if (!text) return false;
  if (containsForbiddenSyncData(text)) return true;
  if (WINDOWS_PATH_RE.test(text)) return true;
  if (POSIX_PATH_RE.test(text)) return true;
  if (MULTI_SEG_PATH_RE.test(text)) return true;
  if (BACKSLASH_RE.test(text)) return true;
  if (URI_SCHEME_RE.test(text)) return true;
  if (EMAIL_RE.test(text)) return true;
  if (TOKEN_MARKER_RE.test(text)) return true;
  return false;
}

export function sanitizeListeningLabel(raw, fallback = 'Desconhecido', maxLen = 120) {
  const cleaned = String(raw ?? '')
    .replace(CONTROL_CHARS_RE, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!cleaned) return fallback;
  if (containsSensitiveListeningData(cleaned)) {
    return fallback;
  }
  const redacted = redactSecrets(cleaned).trim();
  if (!redacted || containsSensitiveListeningData(redacted)) {
    return fallback;
  }
  return redacted.slice(0, maxLen).trim() || fallback;
}

export function sanitizeTrackKey(rawKey, title = '', artist = '') {
  const candidate = String(rawKey ?? '').trim();
  if (
    candidate
    && SAFE_KEY_RE.test(candidate)
    && !containsSensitiveListeningData(candidate)
    && !/^sb_(?:secret|publishable)_/i.test(candidate)
  ) {
    return candidate;
  }
  const sig = `${folded(title)}|${folded(artist)}`;
  return `trk_${fnv1aHex(sig)}`;
}

export function sanitizeTrackMeta(track) {
  if (!track || typeof track !== 'object') return null;
  const title = sanitizeListeningLabel(track.title, 'Faixa local', 120);
  const artist = sanitizeListeningLabel(track.artist, 'Artista desconhecido', 120);
  const album = sanitizeListeningLabel(track.album, 'Sem álbum', 120);
  const key = sanitizeTrackKey(track.recordingId || track.trackKey || track.key, title, artist);
  const durationMs = Math.max(0, Math.min(86_400_000, Math.round(Number(track.durationMs) || 0)));
  return { key, title, artist, album, durationMs };
}

/**
 * Resolve o escopo local isolado de Minha escuta a partir do snapshot público da conta.
 * Nunca utiliza e-mail nem tokens na chave de armazenamento.
 */
export function resolveListeningScope(syncSnapshot) {
  if (!syncSnapshot || !syncSnapshot.authenticated) {
    return {
      scopeId: 'guest',
      kind: 'guest',
      label: 'Visitante local',
    };
  }
  if (syncSnapshot.activeProfile?.id) {
    const rawId = String(syncSnapshot.activeProfile.id).trim().toLowerCase();
    const safeId = SAFE_KEY_RE.test(rawId) && !containsSensitiveListeningData(rawId)
      ? rawId
      : `p_${fnv1aHex(rawId)}`;
    const safeName = sanitizeListeningLabel(syncSnapshot.activeProfile.name, 'Perfil pessoal', 60);
    return {
      scopeId: `profile_${safeId}`,
      kind: 'profile',
      label: `Perfil "${safeName}"`,
      profileName: safeName,
    };
  }
  if (syncSnapshot.user?.id) {
    const rawUserId = String(syncSnapshot.user.id).trim().toLowerCase();
    const safeUserHash = fnv1aHex(rawUserId);
    return {
      scopeId: `account_${safeUserHash}`,
      kind: 'account',
      label: 'Conta conectada (sem perfil ativo)',
    };
  }
  return {
    scopeId: 'guest',
    kind: 'guest',
    label: 'Visitante local',
  };
}

export function computePlayThresholdMs(durationMs) {
  const dur = Math.max(0, Number(durationMs) || 0);
  if (dur <= 0) return 5000;
  return Math.min(10_000, Math.max(3000, Math.round(dur * 0.25)));
}

export function toLocalDayKey(ms) {
  const d = new Date(Number(ms) || Date.now());
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${y}-${m}-${day}`;
}

export function parseLocalDayKey(dayKey) {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(dayKey || ''));
  if (!match) return null;
  const dt = new Date(Number(match[1]), Number(match[2]) - 1, Number(match[3]), 12, 0, 0, 0);
  if (Number.isNaN(dt.getTime())) return null;
  return dt;
}

function shiftDayKey(anchorMs, offsetDays) {
  const d = new Date(Number(anchorMs) || Date.now());
  d.setHours(12, 0, 0, 0);
  d.setDate(d.getDate() + offsetDays);
  return toLocalDayKey(d.getTime());
}

export function formatDurationPt(ms) {
  const totalSec = Math.max(0, Math.round((Number(ms) || 0) / 1000));
  if (totalSec < 60) return `${totalSec} s`;
  const totalMin = Math.floor(totalSec / 60);
  const remSec = totalSec % 60;
  if (totalMin < 60) {
    if (totalMin < 10 && remSec > 0) return `${totalMin} min ${remSec} s`;
    return `${totalMin} min`;
  }
  const hours = Math.floor(totalMin / 60);
  const remMin = totalMin % 60;
  return remMin > 0 ? `${hours} h ${remMin} min` : `${hours} h`;
}

export function formatDeltaPt(deltaMs, deltaPct, trend) {
  if (trend === 'empty') return 'Sem escuta registrada neste período';
  if (trend === 'new') return `Início no período (+${formatDurationPt(deltaMs)})`;
  if (trend === 'stable') return 'Ritmo estável em relação ao período anterior';
  if (trend === 'up') {
    const pct = Number.isFinite(deltaPct) ? ` (+${deltaPct}%)` : '';
    return `+${formatDurationPt(deltaMs)}${pct} vs período anterior`;
  }
  const pct = Number.isFinite(deltaPct) ? ` (${deltaPct}%)` : '';
  return `-${formatDurationPt(Math.abs(deltaMs))}${pct} vs período anterior`;
}

function classifyTrend(currentMs, previousMs) {
  if (currentMs <= 0 && previousMs <= 0) {
    return { trend: 'empty', trendLabel: 'Sem dados', deltaMs: 0, deltaPct: null };
  }
  const deltaMs = currentMs - previousMs;
  if (previousMs <= 0 && currentMs > 0) {
    return { trend: 'new', trendLabel: 'Em alta (novo)', deltaMs, deltaPct: null };
  }
  const deltaPct = Math.round((deltaMs / previousMs) * 100);
  if (Math.abs(deltaPct) < 5 && Math.abs(deltaMs) < 30_000) {
    return { trend: 'stable', trendLabel: 'Estável', deltaMs, deltaPct };
  }
  if (deltaMs > 0) {
    return { trend: 'up', trendLabel: 'Em alta', deltaMs, deltaPct };
  }
  return { trend: 'down', trendLabel: 'Em queda', deltaMs, deltaPct };
}

function createEmptyStoreState() {
  return {
    v: LISTENING_SCHEMA_VERSION,
    enabled: false, // Opt-in explícito desativado por padrão
    updatedAt: 0,
    tracks: {},
    daily: {},
  };
}

function createBrowserLocalStorageAdapter() {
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
    // Fallback em memória se localStorage estiver bloqueado
  }
  return createMemoryListeningStorage();
}

export function createMemoryListeningStorage() {
  const map = new Map();
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    keys: () => [...map.keys()],
  };
}

function sanitizeLoadedState(raw) {
  const base = createEmptyStoreState();
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return base;
  base.enabled = raw.enabled === true;
  base.updatedAt = Math.max(0, Number(raw.updatedAt) || 0);

  if (raw.tracks && typeof raw.tracks === 'object' && !Array.isArray(raw.tracks)) {
    for (const [key, meta] of Object.entries(raw.tracks)) {
      const clean = sanitizeTrackMeta({ ...meta, trackKey: key });
      if (clean) {
        base.tracks[clean.key] = {
          ...clean,
          lastDay: parseLocalDayKey(meta?.lastDay) ? String(meta.lastDay) : '',
        };
      }
    }
  }

  if (raw.daily && typeof raw.daily === 'object' && !Array.isArray(raw.daily)) {
    for (const [dayKey, entries] of Object.entries(raw.daily)) {
      if (!parseLocalDayKey(dayKey) || !entries || typeof entries !== 'object' || Array.isArray(entries)) {
        continue;
      }
      const cleanDay = {};
      for (const [rawTrackKey, bucket] of Object.entries(entries)) {
        const key = sanitizeTrackKey(rawTrackKey);
        const ms = Math.max(0, Math.min(DAY_MS, Math.round(Number(bucket?.ms) || 0)));
        const plays = Math.max(0, Math.min(1000, Math.round(Number(bucket?.plays) || 0)));
        const completions = Math.max(0, Math.min(1000, Math.round(Number(bucket?.completions) || 0)));
        if (ms > 0 || plays > 0) {
          cleanDay[key] = { ms, plays, completions };
        }
      }
      if (Object.keys(cleanDay).length > 0) {
        base.daily[dayKey] = cleanDay;
      }
    }
  }

  return base;
}

function pruneState(state, nowMs) {
  const cutoffKey = shiftDayKey(nowMs, -(MAX_RETENTION_DAYS - 1));
  const referencedKeys = new Set();

  for (const dayKey of Object.keys(state.daily)) {
    if (dayKey < cutoffKey) {
      delete state.daily[dayKey];
      continue;
    }
    const dayObj = state.daily[dayKey];
    for (const trackKey of Object.keys(dayObj)) {
      referencedKeys.add(trackKey);
    }
  }

  // Remove metadados órfãos ou excedentes
  for (const trackKey of Object.keys(state.tracks)) {
    if (!referencedKeys.has(trackKey)) {
      delete state.tracks[trackKey];
    }
  }
  const remaining = Object.keys(state.tracks);
  if (remaining.length > MAX_TRACKS_PER_SCOPE) {
    remaining.sort((a, b) => String(state.tracks[b]?.lastDay || '').localeCompare(String(state.tracks[a]?.lastDay || '')));
    for (const oldKey of remaining.slice(MAX_TRACKS_PER_SCOPE)) {
      delete state.tracks[oldKey];
    }
  }
}

function computeStreakDays(dailyMap, nowMs) {
  let streak = 0;
  const todayKey = toLocalDayKey(nowMs);
  const yesterdayKey = shiftDayKey(nowMs, -1);

  const hasDay = (k) => {
    const entries = dailyMap[k];
    if (!entries) return false;
    return Object.values(entries).some((b) => (b?.ms || 0) > 0);
  };

  let offset = hasDay(todayKey) ? 0 : (hasDay(yesterdayKey) ? -1 : null);
  if (offset === null) return 0;

  while (streak < MAX_RETENTION_DAYS) {
    const key = shiftDayKey(nowMs, offset);
    if (!hasDay(key)) break;
    streak += 1;
    offset -= 1;
  }
  return streak;
}

function buildLibraryLookup(library) {
  const byKey = new Map();
  const byTitleArtist = new Map();
  const safeList = [];
  if (!Array.isArray(library)) return { byKey, byTitleArtist, list: safeList };

  for (const item of library) {
    if (!item || typeof item !== 'object') continue;
    const clean = sanitizeTrackMeta(item);
    if (!clean) continue;
    const recId = String(item.recordingId || clean.key);
    const entry = { ...clean, recordingId: recId };
    safeList.push(entry);
    byKey.set(clean.key, entry);
    byTitleArtist.set(`${folded(clean.title)}|${folded(clean.artist)}`, entry);
  }
  return { byKey, byTitleArtist, list: safeList };
}

function generateLocalSuggestions({
  periodLabel,
  topTracks,
  topArtists,
  risingArtists,
  currentTrackTotals,
  previousTrackTotals,
  allTimeTracks,
  libraryLookup,
  favorites,
}) {
  const suggestions = [];
  const usedKeys = new Set();
  const favSet = favorites instanceof Set ? favorites : new Set(Array.isArray(favorites) ? favorites : []);

  const addSuggestion = (item) => {
    if (!item || usedKeys.has(item.trackKey) || suggestions.length >= 3) return;
    usedKeys.add(item.trackKey);
    suggestions.push(item);
  };

  // 1. Afinidade com artista em alta / mais ouvido (outra faixa do mesmo artista na biblioteca local)
  const priorityArtists = [...risingArtists, ...topArtists];
  for (const artistEntry of priorityArtists) {
    const artistFold = folded(artistEntry.artist);
    if (!artistFold || artistFold === folded('Artista desconhecido')) continue;
    const candidates = libraryLookup.list
      .filter((t) => folded(t.artist) === artistFold)
      .sort((a, b) => {
        const msA = currentTrackTotals.get(a.key)?.ms || 0;
        const msB = currentTrackTotals.get(b.key)?.ms || 0;
        return msA - msB;
      });
    const pick = candidates.find((c) => {
      const curMs = currentTrackTotals.get(c.key)?.ms || 0;
      const topTrackKey = topTracks[0]?.trackKey;
      return c.key !== topTrackKey && curMs < Math.max(artistEntry.listenedMs * 0.35, 15_000);
    });
    if (pick) {
      const pickCurMs = currentTrackTotals.get(pick.key)?.ms || 0;
      const isRising = artistEntry.trend === 'up' || artistEntry.trend === 'new';
      addSuggestion({
        kind: 'artist_affinity',
        trackKey: pick.key,
        recordingId: pick.recordingId,
        inLibrary: true,
        title: pick.title,
        artist: pick.artist,
        album: pick.album,
        reason: pickCurMs === 0
          ? `Você ouviu ${formatDurationPt(artistEntry.listenedMs)} de ${artistEntry.artist} (${periodLabel.toLowerCase()}), e esta faixa da sua biblioteca local ainda não tocou nesse período.`
          : `${artistEntry.artist} ${isRising ? 'está em alta' : 'lidera'} na sua escuta (${formatDurationPt(artistEntry.listenedMs)}), enquanto esta faixa teve apenas ${formatDurationPt(pickCurMs)}.`,
        factors: [
          isRising ? 'Artista em alta' : 'Artista favorito',
          'Biblioteca local',
          '100% no navegador',
        ],
      });
      break;
    }
  }

  // 2. Redescoberta: faixa bastante ouvida no período anterior, mas ausente no período atual
  const rediscoveryCandidates = [...previousTrackTotals.entries()]
    .filter(([key, prev]) => prev.ms >= 10_000 && !(currentTrackTotals.get(key)?.ms > 0))
    .sort((a, b) => b[1].ms - a[1].ms);

  for (const [key, prev] of rediscoveryCandidates) {
    const meta = allTimeTracks[key] || libraryLookup.byKey.get(key);
    if (!meta) continue;
    const libMatch = libraryLookup.byKey.get(key)
      || libraryLookup.byTitleArtist.get(`${folded(meta.title)}|${folded(meta.artist)}`)
      || null;
    addSuggestion({
      kind: 'rediscovery',
      trackKey: key,
      recordingId: libMatch?.recordingId || null,
      inLibrary: Boolean(libMatch),
      title: meta.title,
      artist: meta.artist,
      album: meta.album,
      reason: `Você ouviu ${formatDurationPt(prev.ms)} desta faixa no período anterior, mas ela não tocou nos ${periodLabel.toLowerCase()}.`,
      factors: [
        'Redescoberta local',
        libMatch ? 'Disponível agora' : 'Recarregue a pasta para tocar',
      ],
    });
    break;
  }

  // 3. Favorita local sem escuta recente neste período
  for (const libTrack of libraryLookup.list) {
    if (!favSet.has(libTrack.recordingId)) continue;
    const curMs = currentTrackTotals.get(libTrack.key)?.ms || 0;
    if (curMs > 0) continue;
    addSuggestion({
      kind: 'favorite_revisit',
      trackKey: libTrack.key,
      recordingId: libTrack.recordingId,
      inLibrary: true,
      title: libTrack.title,
      artist: libTrack.artist,
      album: libTrack.album,
      reason: `Marcada nas suas Favoritas locais, mas ainda sem tempo ouvido registrado em ${periodLabel.toLowerCase()}.`,
      factors: ['Favorita local', 'Sem escuta recente'],
    });
    break;
  }

  // 4. Complemento do mesmo álbum da faixa nº 1 ou faixa menos ouvida da biblioteca local
  if (suggestions.length < 3 && topTracks.length > 0 && libraryLookup.list.length > 0) {
    const topAlbumFold = folded(topTracks[0].album);
    const companion = libraryLookup.list.find((t) => (
      !usedKeys.has(t.key)
      && t.key !== topTracks[0].trackKey
      && topAlbumFold
      && folded(t.album) === topAlbumFold
    ));
    if (companion) {
      addSuggestion({
        kind: 'album_companion',
        trackKey: companion.key,
        recordingId: companion.recordingId,
        inLibrary: true,
        title: companion.title,
        artist: companion.artist,
        album: companion.album,
        reason: `Faz parte do álbum "${companion.album}", o mesmo da sua faixa nº 1 "${topTracks[0].title}" (${formatDurationPt(topTracks[0].listenedMs)}).`,
        factors: ['Mesmo álbum da nº 1', 'Biblioteca local'],
      });
    }
  }

  // 5. Fallback explicável: destaque em alta já ouvido (para Replay rápido)
  if (suggestions.length === 0 && topTracks.length > 0) {
    const lead = topTracks[0];
    addSuggestion({
      kind: 'rising_highlight',
      trackKey: lead.trackKey,
      recordingId: lead.recordingId,
      inLibrary: lead.inLibrary,
      title: lead.title,
      artist: lead.artist,
      album: lead.album,
      reason: `Sua faixa mais ouvida em ${periodLabel.toLowerCase()}, com ${formatDurationPt(lead.listenedMs)} de escuta real (${lead.sharePct}% do total).`,
      factors: ['Destaque do Replay', 'Baseado em tempo real'],
    });
  }

  return suggestions;
}

export class ListeningInsightsManager {
  constructor({
    storage = null,
    nowFn = () => Date.now(),
    onChange = null,
    initialScope = null,
  } = {}) {
    this._storage = storage || createBrowserLocalStorageAdapter();
    this._now = nowFn;
    this._onChange = typeof onChange === 'function' ? onChange : () => {};

    this._scope = initialScope ? resolveListeningScope(initialScope) : resolveListeningScope(null);
    this._state = this._loadScopeState(this._scope.scopeId);

    this._session = this._createEmptySession();
  }

  _createEmptySession() {
    return {
      track: null,
      active: false,
      seeking: false,
      buffering: false,
      lastPositionMs: 0,
      lastWallMs: null,
      sessionMs: 0,
      sessionPlayCounted: false,
      pendingMs: 0,
      pendingPlays: 0,
      pendingCompletions: 0,
    };
  }

  _storageKey(scopeId = this._scope.scopeId) {
    return `${LISTENING_STORAGE_PREFIX}${scopeId}`;
  }

  _loadScopeState(scopeId) {
    try {
      const raw = this._storage.getItem(this._storageKey(scopeId));
      if (!raw) return createEmptyStoreState();
      const parsed = JSON.parse(raw);
      return sanitizeLoadedState(parsed);
    } catch {
      return createEmptyStoreState();
    }
  }

  _persistScopeState({ removeIfEmptyDisabled = false } = {}) {
    const key = this._storageKey(this._scope.scopeId);
    const hasRecords = Object.keys(this._state.daily).length > 0;

    if (!this._state.enabled && !hasRecords && removeIfEmptyDisabled) {
      try {
        this._storage.removeItem(key);
      } catch {
        // Ignora erro de storage
      }
      return;
    }

    pruneState(this._state, this._now());
    this._state.updatedAt = this._now();
    const serialized = JSON.stringify(this._state);
    // Guarda final contra vazamento de caminhos ou tokens antes de persistir
    if (containsSensitiveListeningData(serialized)) {
      throw new Error('Bloqueado: dados sensíveis detectados antes de gravar Minha escuta.');
    }
    try {
      this._storage.setItem(key, serialized);
    } catch {
      // Nunca quebrar a reprodução se storage local estiver cheio/bloqueado
    }
  }

  _emit() {
    this._onChange(this.getStatusSnapshot());
  }

  get scope() {
    return { ...this._scope };
  }

  get enabled() {
    return this._state.enabled === true;
  }

  getStatusSnapshot() {
    const days = Object.keys(this._state.daily);
    let totalMsAll = 0;
    for (const dayKey of days) {
      for (const b of Object.values(this._state.daily[dayKey])) {
        totalMsAll += b.ms || 0;
      }
    }
    return {
      scope: { ...this._scope },
      enabled: this.enabled,
      hasData: totalMsAll > 0 || days.length > 0,
      totalMsAll,
      activeSessionMs: this._session.sessionMs,
      trackingActive: Boolean(this.enabled && this._session.active && !this._session.seeking && !this._session.buffering),
    };
  }

  /**
   * Opt-in explícito para o escopo ativo (visitante ou perfil).
   * Desativado por padrão; nunca ativa outros perfis.
   */
  setEnabled(nextEnabled, { currentTrack = null, isPlaying = false, positionMs = 0 } = {}) {
    const target = Boolean(nextEnabled);
    if (target === this._state.enabled) {
      return this.getStatusSnapshot();
    }

    if (!target) {
      // Ao desativar, interrompe contagem imediatamente e descarta pendentes não gravados
      this.flush();
      this._state.enabled = false;
      this._session = this._createEmptySession();
      this._persistScopeState({ removeIfEmptyDisabled: true });
    } else {
      this._state.enabled = true;
      this._persistScopeState();
      if (currentTrack) {
        this.onTrackChange(currentTrack, { startPositionMs: positionMs, isPlaying });
      }
    }

    this._emit();
    return this.getStatusSnapshot();
  }

  /**
   * Sincroniza o escopo ativo com trocas de perfil, login e logout.
   * Fecha/grava pendentes no escopo ANTERIOR antes de trocar, evitando mistura de dados.
   */
  setScope(syncSnapshot, { currentTrack = null, isPlaying = false, positionMs = 0 } = {}) {
    const nextScope = resolveListeningScope(syncSnapshot);
    if (nextScope.scopeId === this._scope.scopeId) {
      if (nextScope.label !== this._scope.label) {
        this._scope = nextScope;
        this._emit();
      }
      return { changed: false, scope: { ...this._scope } };
    }

    // 1. Grava qualquer escuta real pendente no escopo anterior (somente se ele tiver opt-in)
    this.flush();

    // 2. Zera totalmente o estado em memória antes de carregar o próximo escopo
    this._session = this._createEmptySession();
    this._scope = nextScope;
    this._state = this._loadScopeState(this._scope.scopeId);

    // 3. Reancora reprodução atual apenas no ponto presente (zero tempo herdado do escopo anterior)
    if (currentTrack && this._state.enabled) {
      this.onTrackChange(currentTrack, { startPositionMs: positionMs, isPlaying });
    }

    this._emit();
    return { changed: true, scope: { ...this._scope } };
  }

  /**
   * Apaga todos os registros locais do escopo atual. Exige confirmação explícita.
   */
  clearScopeData({ confirmed = false, disableOptIn = false } = {}) {
    if (confirmed !== true) {
      return {
        ok: false,
        cleared: false,
        error: 'Confirmação explícita obrigatória para apagar os dados de Minha escuta.',
      };
    }

    const keepEnabled = disableOptIn ? false : this._state.enabled;
    this._session = this._createEmptySession();
    this._state = createEmptyStoreState();
    this._state.enabled = keepEnabled;

    if (!keepEnabled) {
      try {
        this._storage.removeItem(this._storageKey(this._scope.scopeId));
      } catch {
        // Ignora erro de storage
      }
    } else {
      this._persistScopeState();
    }

    this._emit();
    return { ok: true, cleared: true, scope: { ...this._scope } };
  }

  // ===== Integração com o motor de áudio real =====

  onTrackChange(track, { startPositionMs = 0, isPlaying = false } = {}) {
    this.flush();
    this._session = this._createEmptySession();
    const clean = sanitizeTrackMeta(track);
    if (!clean) return;
    this._session.track = clean;
    this._session.lastPositionMs = Math.max(0, Number(startPositionMs) || 0);
    if (this._state.enabled && isPlaying) {
      this._session.active = true;
      this._session.lastWallMs = this._now();
    }
  }

  onPlay(track, positionMs = 0) {
    const clean = sanitizeTrackMeta(track);
    if (!clean) return;
    if (!this._session.track || this._session.track.key !== clean.key) {
      this.onTrackChange(clean, { startPositionMs: positionMs, isPlaying: false });
    } else if (clean.durationMs > 0 && !this._session.track.durationMs) {
      this._session.track.durationMs = clean.durationMs;
    }

    if (!this._state.enabled) {
      this._session.active = false;
      this._session.lastWallMs = null;
      return;
    }

    this._session.active = true;
    this._session.seeking = false;
    this._session.buffering = false;
    this._session.lastPositionMs = Math.max(0, Number(positionMs) || 0);
    this._session.lastWallMs = this._now();
  }

  onPause(positionMs = null) {
    if (
      this._state.enabled
      && this._session.active
      && !this._session.seeking
      && !this._session.buffering
      && positionMs != null
    ) {
      this.onTimeUpdate(positionMs);
    }
    this._session.active = false;
    this._session.lastWallMs = null;
    this.flush();
  }

  onBuffering(isBuffering, positionMs = null) {
    if (isBuffering) {
      if (
        this._state.enabled
        && this._session.active
        && !this._session.seeking
        && !this._session.buffering
        && positionMs != null
      ) {
        this.onTimeUpdate(positionMs);
      }
      this._session.buffering = true;
      this._session.lastWallMs = null;
      return;
    }

    this._session.buffering = false;
    if (this._state.enabled && this._session.active) {
      if (positionMs != null && Number.isFinite(Number(positionMs))) {
        this._session.lastPositionMs = Math.max(0, Number(positionMs));
      }
      this._session.lastWallMs = this._now();
    }
  }

  onSeekStart(positionMs = null) {
    if (
      this._state.enabled
      && this._session.active
      && !this._session.seeking
      && !this._session.buffering
      && positionMs != null
    ) {
      this.onTimeUpdate(positionMs);
    }
    this._session.seeking = true;
    this._session.lastWallMs = null;
    this.flush();
  }

  onSeekEnd(newPositionMs) {
    const pos = Math.max(0, Number(newPositionMs) || 0);
    this._session.seeking = false;
    this._session.lastPositionMs = pos;
    this._session.lastWallMs = (this._state.enabled && this._session.active && !this._session.buffering)
      ? this._now()
      : null;
  }

  onTimeUpdate(positionMs, durationMs = 0) {
    const pos = Math.max(0, Number(positionMs) || 0);
    if (!this._state.enabled || !this._session.active || !this._session.track) {
      this._session.lastPositionMs = pos;
      return 0;
    }
    if (this._session.seeking || this._session.buffering) {
      this._session.lastPositionMs = pos;
      return 0;
    }

    if (durationMs > 0 && !this._session.track.durationMs) {
      this._session.track.durationMs = Math.round(durationMs);
    }

    const now = this._now();
    if (this._session.lastWallMs == null) {
      this._session.lastPositionMs = pos;
      this._session.lastWallMs = now;
      return 0;
    }

    const wallDelta = now - this._session.lastWallMs;
    const mediaDelta = pos - this._session.lastPositionMs;
    this._session.lastPositionMs = pos;
    this._session.lastWallMs = now;

    // Ignora pausa, retrocesso, ticks duplicados ou saltos anômalos de relógio
    if (wallDelta <= 0 || mediaDelta <= 0 || wallDelta > MAX_SINGLE_STEP_WALL_MS) {
      return 0;
    }

    // Guarda contra avanço/seek não anunciado: progresso da mídia não pode disparar acima do tempo real
    const maxExpectedMedia = wallDelta * 1.45 + 750;
    if (mediaDelta > maxExpectedMedia) {
      return 0;
    }

    // Limita o crédito pelo menor valor entre avanço da mídia e tempo real decorrido
    const credited = Math.round(Math.min(mediaDelta, wallDelta + 250));
    if (credited <= 0) return 0;

    this._session.sessionMs += credited;
    this._session.pendingMs += credited;

    const threshold = computePlayThresholdMs(this._session.track.durationMs);
    if (!this._session.sessionPlayCounted && this._session.sessionMs >= threshold) {
      this._session.sessionPlayCounted = true;
      this._session.pendingPlays += 1;
    }

    if (this._session.pendingMs >= PERIODIC_FLUSH_MS || this._session.pendingPlays > 0) {
      this.flush();
    }

    return credited;
  }

  onEnded(finalPositionMs = null) {
    if (this._state.enabled && this._session.active && this._session.track) {
      if (finalPositionMs != null && !this._session.seeking && !this._session.buffering) {
        this.onTimeUpdate(finalPositionMs);
      }
      const threshold = computePlayThresholdMs(this._session.track.durationMs);
      if (this._session.sessionMs >= threshold) {
        if (!this._session.sessionPlayCounted) {
          this._session.sessionPlayCounted = true;
          this._session.pendingPlays += 1;
        }
        this._session.pendingCompletions += 1;
      }
    }
    this._session.active = false;
    this._session.lastWallMs = null;
    this.flush();
  }

  /**
   * Grava os milissegundos reais pendentes no balde diário local do escopo atual.
   * Nunca grava quando o opt-in está desativado.
   */
  flush() {
    if (!this._state.enabled || !this._session.track) {
      this._session.pendingMs = 0;
      this._session.pendingPlays = 0;
      this._session.pendingCompletions = 0;
      return false;
    }

    const ms = Math.round(this._session.pendingMs);
    const plays = this._session.pendingPlays;
    const completions = this._session.pendingCompletions;

    // Descarta cliques acidentais / avanços instantâneos (< 1 s sem reprodução efetiva)
    if (ms < MIN_FLUSH_MS && plays <= 0 && completions <= 0) {
      if (!this._session.active) {
        this._session.pendingMs = 0;
      }
      return false;
    }

    const track = this._session.track;
    const dayKey = toLocalDayKey(this._now());
    this._state.tracks[track.key] = {
      key: track.key,
      title: track.title,
      artist: track.artist,
      album: track.album,
      durationMs: track.durationMs,
      lastDay: dayKey,
    };

    if (!this._state.daily[dayKey]) {
      this._state.daily[dayKey] = {};
    }
    const existing = this._state.daily[dayKey][track.key] || { ms: 0, plays: 0, completions: 0 };
    existing.ms = Math.min(DAY_MS, existing.ms + Math.max(0, ms));
    existing.plays += Math.max(0, plays);
    existing.completions += Math.max(0, completions);
    this._state.daily[dayKey][track.key] = existing;

    this._session.pendingMs = 0;
    this._session.pendingPlays = 0;
    this._session.pendingCompletions = 0;

    this._persistScopeState();
    this._emit();
    return true;
  }

  getDjHistory(expectedScopeId, nowMs = this._now()) {
    if (!this.enabled || expectedScopeId !== this._scope.scopeId) return null;
    const history = new Map();
    const recentStart = shiftDayKey(nowMs, -29);
    for (const [day, entries] of Object.entries(this._state.daily)) {
      const date = parseLocalDayKey(day);
      if (!date) continue;
      date.setHours(0, 0, 0, 0);
      const dayStart = date.getTime();
      if (dayStart > nowMs) continue;
      for (const [id, bucket] of Object.entries(entries)) {
        if (!(bucket.ms > 0)) continue;
        const stats = history.get(id) ?? { listenedMs: 0, recentMs: 0, lastHeardAt: 0 };
        stats.listenedMs += bucket.ms;
        if (day >= recentStart) stats.recentMs += bucket.ms;
        stats.lastHeardAt = Math.max(stats.lastHeardAt, dayStart);
        history.set(id, stats);
      }
    }
    return history;
  }

  // ===== Relatório: Minha escuta, Tendências, Replay e Sugestão explicável local =====

  buildReport({
    period = '7d',
    library = [],
    favorites = new Set(),
    nowMs = this._now(),
  } = {}) {
    const validPeriod = LISTENING_PERIODS.includes(period) ? period : '7d';
    const periodDays = validPeriod === '7d' ? 7 : validPeriod === '30d' ? 30 : 365;
    const periodLabel = validPeriod === '7d'
      ? 'Últimos 7 dias'
      : validPeriod === '30d' ? 'Últimos 30 dias' : 'Último ano';

    const currentDayKeys = [];
    for (let i = periodDays - 1; i >= 0; i -= 1) {
      currentDayKeys.push(shiftDayKey(nowMs, -i));
    }
    const previousDayKeys = [];
    for (let i = periodDays * 2 - 1; i >= periodDays; i -= 1) {
      previousDayKeys.push(shiftDayKey(nowMs, -i));
    }

    const aggregateWindow = (keys) => {
      let totalMs = 0;
      let totalPlays = 0;
      let totalCompletions = 0;
      let activeDays = 0;
      const trackTotals = new Map();
      const artistTotals = new Map();
      const byDay = new Map();

      for (const dayKey of keys) {
        const dayEntries = this._state.daily[dayKey];
        let dayMs = 0;
        let dayPlays = 0;
        if (dayEntries) {
          for (const [trackKey, bucket] of Object.entries(dayEntries)) {
            const ms = Math.max(0, Number(bucket?.ms) || 0);
            const plays = Math.max(0, Number(bucket?.plays) || 0);
            const completions = Math.max(0, Number(bucket?.completions) || 0);
            if (ms <= 0 && plays <= 0) continue;

            totalMs += ms;
            totalPlays += plays;
            totalCompletions += completions;
            dayMs += ms;
            dayPlays += plays;

            const prevTrack = trackTotals.get(trackKey) || { ms: 0, plays: 0, completions: 0 };
            prevTrack.ms += ms;
            prevTrack.plays += plays;
            prevTrack.completions += completions;
            trackTotals.set(trackKey, prevTrack);

            const meta = this._state.tracks[trackKey] || {
              key: trackKey,
              title: 'Faixa local',
              artist: 'Artista desconhecido',
              album: 'Sem álbum',
            };
            const artistName = meta.artist || 'Artista desconhecido';
            const prevArtist = artistTotals.get(artistName) || {
              artist: artistName,
              ms: 0,
              plays: 0,
              trackKeys: new Set(),
            };
            prevArtist.ms += ms;
            prevArtist.plays += plays;
            prevArtist.trackKeys.add(trackKey);
            artistTotals.set(artistName, prevArtist);
          }
        }
        if (dayMs > 0) activeDays += 1;
        byDay.set(dayKey, { ms: dayMs, plays: dayPlays });
      }

      return { totalMs, totalPlays, totalCompletions, activeDays, trackTotals, artistTotals, byDay };
    };

    const current = aggregateWindow(currentDayKeys);
    const previous = aggregateWindow(previousDayKeys);
    const libraryLookup = buildLibraryLookup(library);

    // Série temporal para visualização (diária em 7d/30d; mensal nos últimos 12 meses para year)
    const series = [];
    if (validPeriod === 'year') {
      const anchor = new Date(nowMs);
      anchor.setDate(1);
      anchor.setHours(12, 0, 0, 0);
      const monthOrder = [];
      const monthBuckets = new Map();
      for (let i = 11; i >= 0; i -= 1) {
        const dt = new Date(anchor.getFullYear(), anchor.getMonth() - i, 1, 12, 0, 0, 0);
        const ym = `${dt.getFullYear()}-${String(dt.getMonth() + 1).padStart(2, '0')}`;
        monthOrder.push({ ym, label: `${MONTHS_PT[dt.getMonth()]}/${String(dt.getFullYear()).slice(-2)}` });
        monthBuckets.set(ym, { ms: 0, plays: 0 });
      }
      for (const dayKey of currentDayKeys) {
        const ym = dayKey.slice(0, 7);
        const bucket = monthBuckets.get(ym);
        const dayVal = current.byDay.get(dayKey);
        if (bucket && dayVal) {
          bucket.ms += dayVal.ms;
          bucket.plays += dayVal.plays;
        }
      }
      for (const m of monthOrder) {
        const b = monthBuckets.get(m.ym);
        series.push({ key: m.ym, label: m.label, listenedMs: b.ms, plays: b.plays });
      }
    } else {
      for (const dayKey of currentDayKeys) {
        const dt = parseLocalDayKey(dayKey);
        const val = current.byDay.get(dayKey) || { ms: 0, plays: 0 };
        const label = validPeriod === '7d' && dt
          ? `${WEEKDAYS_PT[dt.getDay()]} ${String(dt.getDate()).padStart(2, '0')}`
          : (dt ? `${String(dt.getDate()).padStart(2, '0')}/${String(dt.getMonth() + 1).padStart(2, '0')}` : dayKey);
        series.push({ key: dayKey, label, listenedMs: val.ms, plays: val.plays });
      }
    }

    const topTracks = [...current.trackTotals.entries()]
      .map(([trackKey, stats]) => {
        const meta = this._state.tracks[trackKey] || {
          key: trackKey,
          title: 'Faixa local',
          artist: 'Artista desconhecido',
          album: 'Sem álbum',
        };
        const prevMs = previous.trackTotals.get(trackKey)?.ms || 0;
        const trendInfo = classifyTrend(stats.ms, prevMs);
        const libMatch = libraryLookup.byKey.get(trackKey)
          || libraryLookup.byTitleArtist.get(`${folded(meta.title)}|${folded(meta.artist)}`)
          || null;
        return {
          trackKey,
          title: meta.title,
          artist: meta.artist,
          album: meta.album,
          listenedMs: stats.ms,
          plays: stats.plays,
          completions: stats.completions,
          sharePct: current.totalMs > 0 ? Math.round((stats.ms / current.totalMs) * 100) : 0,
          previousMs: prevMs,
          ...trendInfo,
          inLibrary: Boolean(libMatch),
          recordingId: libMatch?.recordingId || null,
        };
      })
      .sort((a, b) => (b.listenedMs - a.listenedMs) || (b.plays - a.plays) || a.title.localeCompare(b.title, 'pt-BR'))
      .slice(0, 10);

    const topArtists = [...current.artistTotals.values()]
      .map((stats) => {
        const prevMs = previous.artistTotals.get(stats.artist)?.ms || 0;
        const trendInfo = classifyTrend(stats.ms, prevMs);
        return {
          artist: stats.artist,
          listenedMs: stats.ms,
          plays: stats.plays,
          uniqueTracks: stats.trackKeys.size,
          sharePct: current.totalMs > 0 ? Math.round((stats.ms / current.totalMs) * 100) : 0,
          previousMs: prevMs,
          ...trendInfo,
        };
      })
      .sort((a, b) => (b.listenedMs - a.listenedMs) || (b.plays - a.plays) || a.artist.localeCompare(b.artist, 'pt-BR'))
      .slice(0, 10);

    const risingArtists = topArtists
      .filter((a) => a.deltaMs > 0 && (a.trend === 'up' || a.trend === 'new'))
      .sort((a, b) => b.deltaMs - a.deltaMs)
      .slice(0, 5);

    const risingTracks = topTracks
      .filter((t) => t.deltaMs > 0 && (t.trend === 'up' || t.trend === 'new'))
      .sort((a, b) => b.deltaMs - a.deltaMs)
      .slice(0, 5);

    const overallTrend = classifyTrend(current.totalMs, previous.totalMs);
    const streakDays = computeStreakDays(this._state.daily, nowMs);
    const hasAnyData = Object.keys(this._state.daily).some((d) =>
      Object.values(this._state.daily[d]).some((b) => (b?.ms || 0) > 0));

    // Replay resumido do período
    const leadTrack = topTracks[0] || null;
    const leadArtist = topArtists[0] || null;
    let focusProfile = 'Aguardando escuta';
    let focusExplanation = 'Ative Minha escuta e reproduza músicas locais para montar seu Replay.';
    if (leadArtist && current.totalMs > 0) {
      if (leadArtist.sharePct >= 55) {
        focusProfile = 'Escuta focada';
        focusExplanation = `${leadArtist.artist} concentrou ${leadArtist.sharePct}% do seu tempo real ouvido em ${periodLabel.toLowerCase()}.`;
      } else if (leadArtist.sharePct >= 28) {
        focusProfile = 'Escuta equilibrada';
        focusExplanation = `Boa mistura entre ${leadArtist.artist} (${leadArtist.sharePct}%) e outros ${Math.max(0, current.artistTotals.size - 1)} artista(s).`;
      } else {
        focusProfile = 'Escuta exploradora';
        focusExplanation = `Tempo bem distribuído entre ${current.artistTotals.size} artistas diferentes em ${periodLabel.toLowerCase()}.`;
      }
    }

    const currentYear = new Date(nowMs).getFullYear();
    const replayHeadline = validPeriod === 'year'
      ? `Replay ${currentYear} · Últimos 12 meses`
      : `Replay · ${periodLabel}`;

    const suggestions = generateLocalSuggestions({
      periodLabel,
      topTracks,
      topArtists,
      risingArtists,
      currentTrackTotals: current.trackTotals,
      previousTrackTotals: previous.trackTotals,
      allTimeTracks: this._state.tracks,
      libraryLookup,
      favorites,
    });

    return {
      scope: { ...this._scope },
      enabled: this.enabled,
      period: validPeriod,
      periodLabel,
      hasAnyData,
      summary: {
        totalMs: current.totalMs,
        previousTotalMs: previous.totalMs,
        ...overallTrend,
        trendDescription: formatDeltaPt(overallTrend.deltaMs, overallTrend.deltaPct, overallTrend.trend),
        totalPlays: current.totalPlays,
        totalCompletions: current.totalCompletions,
        uniqueTracks: current.trackTotals.size,
        uniqueArtists: current.artistTotals.size,
        activeDays: current.activeDays,
        periodDays,
        avgActiveDayMs: current.activeDays > 0 ? Math.round(current.totalMs / current.activeDays) : 0,
        streakDays,
      },
      series,
      topTracks,
      topArtists,
      risingTracks,
      risingArtists,
      replay: {
        headline: replayHeadline,
        topTrack: leadTrack,
        topArtist: leadArtist,
        focusProfile,
        focusExplanation,
        playableRecordingIds: topTracks.filter((t) => t.inLibrary && t.recordingId).map((t) => t.recordingId),
      },
      suggestions,
    };
  }
}
