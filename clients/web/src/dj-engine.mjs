import { folded, filterTracks } from './logic.mjs';

const DAY_MS = 86_400_000;
const compareText = (a, b) => a.localeCompare(b, 'pt-BR', { numeric: true });
const field = (track, key) => folded(track[key]);
const compareTitle = (a, b) => compareText(field(a, 'title'), field(b, 'title'))
  || compareText(a.recordingId, b.recordingId);

export const RULE_SORTS = Object.freeze({
  title: 'Título (A–Z)',
  artist: 'Artista (A–Z)',
  album: 'Álbum (A–Z)',
  longest: 'Maior duração',
  shortest: 'Menor duração',
});

export function normalizeRules(input = {}) {
  const text = (value) => typeof value === 'string' ? value.trim().slice(0, 120) : '';
  const limit = Number(input.limit);
  return {
    name: text(input.name).slice(0, 64),
    artist: text(input.artist),
    album: text(input.album),
    text: text(input.text),
    favoriteOnly: input.favoriteOnly === true,
    offlineOnly: input.offlineOnly === true,
    sort: Object.hasOwn(RULE_SORTS, input.sort) ? input.sort : 'title',
    limit: Number.isInteger(limit) && limit > 0 ? Math.min(limit, 200) : 30,
  };
}

export function evaluateRules(library, input, { favorites = new Set(), offlineOnly = false } = {}) {
  const rules = normalizeRules(input);
  const artist = folded(rules.artist);
  const album = folded(rules.album);
  const comparators = {
    title: compareTitle,
    artist: (a, b) => compareText(field(a, 'artist'), field(b, 'artist')),
    album: (a, b) => compareText(field(a, 'album'), field(b, 'album')),
    longest: (a, b) => (b.durationMs || 0) - (a.durationMs || 0),
    shortest: (a, b) => (a.durationMs || 0) - (b.durationMs || 0),
  };
  return filterTracks(library, rules.text, { favoritesOnly: rules.favoriteOnly, favoriteIds: favorites })
    .filter((track) => field(track, 'artist').includes(artist) && field(track, 'album').includes(album)
      && (!(offlineOnly || rules.offlineOnly) || track.offline))
    .sort((a, b) => comparators[rules.sort](a, b) || compareTitle(a, b))
    .slice(0, rules.limit);
}

function sameArtist(a, b) {
  const artist = field(a, 'artist');
  return artist && artist !== 'artista desconhecido' && artist === field(b, 'artist');
}

function sameAlbum(a, b) {
  const album = field(a, 'album');
  return album && !['sem album', 'arquivos locais'].includes(album) && album === field(b, 'album');
}

function diversify(ranked, limit) {
  const chosen = [];
  while (ranked.length && chosen.length < limit) {
    const previous = chosen.at(-1)?.track;
    const different = previous ? ranked.findIndex(({ track }) => !sameArtist(track, previous)) : 0;
    chosen.push(ranked.splice(Math.max(0, different), 1)[0]);
  }
  return chosen;
}

export function recommendTracks(library, {
  mode = 'mix', seedId = null, offlineOnly = false, favorites = new Set(),
  feedback = new Map(), history = null, now = Date.now(), limit = 25,
} = {}) {
  const seed = library.find((track) => track.recordingId === seedId);
  if (mode === 'radio' && !seed) return [];
  const date = new Date(now);
  const phase = Math.floor(date.getHours() / 6);
  const rotation = date.getDate() * 4 + phase;
  const phaseLabel = ['madrugada', 'manhã', 'tarde', 'noite'][phase];
  const previouslyHeard = history && [...history.values()].some((item) => item.listenedMs > 0);
  const ranked = [];
  const seen = new Set();
  const ordered = [...library].sort(compareTitle);
  for (const [index, track] of ordered.entries()) {
    const id = track.recordingId;
    const vote = feedback.get(id);
    if (seen.has(id) || vote === 'hide' || (offlineOnly && !track.offline)) continue;
    seen.add(id);

    const favorite = favorites.has(id);
    const stats = history?.get(id);
    const elapsed = stats?.lastHeardAt == null ? null : Math.floor((now - stats.lastHeardAt) / DAY_MS);
    let score = (vote === 'more' ? 6 : 0) + (favorite ? 2 : 0);
    let reason = favorite ? 'Favorita da sua biblioteca' : `Seleção da sua biblioteca para a ${phaseLabel}`;
    if (mode === 'radio') {
      if (id === seedId) continue;
      const artistMatch = sameArtist(track, seed);
      const albumMatch = sameAlbum(track, seed);
      score += (artistMatch ? 12 : 0) + (albumMatch ? 8 : 0);
      reason = albumMatch ? 'Mesmo álbum da faixa-base'
        : artistMatch ? 'Mesmo artista da faixa-base' : 'Variedade da sua biblioteca';
    } else if (mode === 'rediscover') {
      if (previouslyHeard && (elapsed === null || elapsed < 30)) continue;
      score += elapsed === null ? 0 : Math.min(elapsed / 10, 25);
      reason = previouslyHeard ? `Última escuta registrada há ${elapsed} dias`
        : favorite ? 'Favorita para revisitar' : 'Faixa da sua biblioteca para revisitar';
    } else if (stats?.recentMs > 0) {
      score += 3 + Math.min(stats.recentMs / 60_000, 9);
      reason = 'Entre suas escutas dos últimos 30 dias';
    }

    score += ((index + rotation) % ordered.length) / ordered.length;
    if (vote === 'more') reason += ' · Você pediu mais desta faixa';
    ranked.push({ track, reason, score });
  }
  ranked.sort((a, b) => b.score - a.score || compareTitle(a.track, b.track));
  return diversify(ranked, limit);
}
