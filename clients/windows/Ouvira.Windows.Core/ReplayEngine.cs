using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public enum ReplayPeriod
{
    Last7Days = 7,
    Last30Days = 30,
    Annual = 365,
}

public sealed record ReplayScope(string ScopeKey, string DisplayLabel, bool IsGuest)
{
    public const string GuestScopeKey = "guest";

    public static readonly ReplayScope Guest = new(GuestScopeKey, "Visitante local", IsGuest: true);

    public static ReplayScope ForAccount(Guid userId, Guid? profileId, string? profileName = null, string? accountLabel = null)
    {
        var userHash = HashShort(userId.ToString("N"));
        if (profileId.HasValue)
        {
            var profileHash = HashShort(profileId.Value.ToString("N"));
            var cleanProfile = ReplaySanitizer.SanitizeLabel(profileName, "Perfil pessoal", maxLen: 48);
            return new ReplayScope(
                $"acct_{userHash}_prof_{profileHash}",
                $"Perfil \"{cleanProfile}\" (isolado)",
                IsGuest: false);
        }

        var cleanAccount = ReplaySanitizer.SanitizeLabel(accountLabel, "Conta conectada", maxLen: 48);
        return new ReplayScope(
            $"acct_{userHash}",
            $"Conta \"{cleanAccount}\" sem perfil (isolado)",
            IsGuest: false);
    }

    public static string HashShort(string input)
    {
        var bytes = SHA256.HashData(Encoding.UTF8.GetBytes(input ?? string.Empty));
        return Convert.ToHexString(bytes.AsSpan(0, 8)).ToLowerInvariant();
    }
}

public sealed class ReplayListeningEntry
{
    public string Day { get; set; } = string.Empty;
    public string RecordingId { get; set; } = string.Empty;
    public string Title { get; set; } = "Faixa sem título";
    public string Artist { get; set; } = "Artista desconhecido";
    public string Album { get; set; } = "Álbum desconhecido";
    public long ListenedMs { get; set; }
    public int PlayCount { get; set; }
    public long LastPlayedAtMs { get; set; }
}

public sealed class ReplayScopeStore
{
    public bool OptIn { get; set; }
    public long UpdatedAtMs { get; set; }
    public List<ReplayListeningEntry> Entries { get; set; } = [];
}

public sealed class ReplayDocument
{
    public int SchemaVersion { get; set; } = 1;
    public Dictionary<string, ReplayScopeStore> Scopes { get; set; } = new(StringComparer.Ordinal);
}

public sealed record ReplayTrackItem(
    int Rank,
    string RecordingId,
    string Title,
    string Artist,
    string Album,
    long ListenedMs,
    int PlayCount,
    long LastPlayedAtMs,
    double SharePercent);

public sealed record ReplayArtistItem(
    int Rank,
    string Artist,
    long ListenedMs,
    int PlayCount,
    int DistinctTracks,
    double SharePercent);

public sealed record ReplaySuggestion(
    string? RecordingId,
    string Title,
    string Artist,
    string ReasonCode,
    string Explanation,
    bool CanPlayNow);

public sealed record ReplaySummary(
    string ScopeKey,
    ReplayPeriod Period,
    bool OptIn,
    long TotalListenedMs,
    int TotalPlays,
    int DistinctTracks,
    int DistinctArtists,
    IReadOnlyList<ReplayTrackItem> TopTracks,
    IReadOnlyList<ReplayArtistItem> TopArtists,
    ReplaySuggestion? Suggestion);

/// <summary>
/// Garante que registros de estatísticas locais nunca contenham caminhos de arquivo,
/// URLs, e-mails, tokens, dados de áudio ou caracteres de controle.
/// </summary>
public static partial class ReplaySanitizer
{
    [GeneratedRegex(@"^rec_[0-9a-f]{8,16}$", RegexOptions.IgnoreCase)]
    private static partial Regex SafeRecordingIdRegex();

    [GeneratedRegex(@"[\u0000-\u001F\u007F]")]
    private static partial Regex ControlCharsRegex();

    [GeneratedRegex(@"[a-z]:[\\/]", RegexOptions.IgnoreCase)]
    private static partial Regex WindowsDrivePathRegex();

    [GeneratedRegex(@"\\\\[^\s\\]+\\")]
    private static partial Regex UncPathRegex();

    [GeneratedRegex(@"(?:^|[\s""'(])~?/(?:storage|sdcard|emulated|data|mnt|media|home|users|volumes|private|system|root|var|tmp|etc)(?:/|$)", RegexOptions.IgnoreCase)]
    private static partial Regex UnixPathRegex();

    [GeneratedRegex(@"[a-z][a-z0-9+.-]*://", RegexOptions.IgnoreCase)]
    private static partial Regex SchemeUriRegex();

    [GeneratedRegex(@"\b(?:content|file|mailto|magnet|blob|urn|data):\S*", RegexOptions.IgnoreCase)]
    private static partial Regex SpecialUriRegex();

    [GeneratedRegex(@"\b(?:bearer\s+|sb_(?:secret|publishable)_|eyj[a-z0-9_-]{8,}\.[a-z0-9_-]{8,}\.)", RegexOptions.IgnoreCase)]
    private static partial Regex TokenPrefixRegex();

    [GeneratedRegex(@"\b(?:access_token|refresh_token|id_token|api_key)\s*[=:]", RegexOptions.IgnoreCase)]
    private static partial Regex TokenKeyRegex();

    [GeneratedRegex(@"[^\s@""']+@[^\s@""']+\.[^\s@""']+")]
    private static partial Regex EmailRegex();

    [GeneratedRegex(@"(?:data:audio/|\bRIFF.{4}WAVE\b|base64,[A-Za-z0-9+/=]{24,})", RegexOptions.IgnoreCase)]
    private static partial Regex AudioBlobRegex();

    [GeneratedRegex(@"\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc)\s*$", RegexOptions.IgnoreCase)]
    private static partial Regex AudioExtensionTailRegex();

    public static bool IsForbiddenText(string? value)
    {
        if (string.IsNullOrEmpty(value)) return false;
        return WindowsDrivePathRegex().IsMatch(value)
            || UncPathRegex().IsMatch(value)
            || UnixPathRegex().IsMatch(value)
            || SchemeUriRegex().IsMatch(value)
            || SpecialUriRegex().IsMatch(value)
            || TokenPrefixRegex().IsMatch(value)
            || TokenKeyRegex().IsMatch(value)
            || EmailRegex().IsMatch(value)
            || AudioBlobRegex().IsMatch(value);
    }

    public static string SanitizeLabel(string? raw, string fallback, int maxLen = 120)
    {
        if (string.IsNullOrWhiteSpace(raw)) return fallback;
        var cleaned = ControlCharsRegex().Replace(raw, " ").Trim();
        if (cleaned.Length == 0) return fallback;
        if (IsForbiddenText(cleaned)) return fallback;
        if (AudioExtensionTailRegex().IsMatch(cleaned) && (cleaned.Contains('/') || cleaned.Contains('\\')))
        {
            return fallback;
        }
        return cleaned.Length <= maxLen ? cleaned : cleaned[..maxLen].TrimEnd();
    }

    public static string SanitizeRecordingId(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return $"rec_{ReplayScope.HashShort("empty")}";
        var trimmed = raw.Trim();
        if (SafeRecordingIdRegex().IsMatch(trimmed) && !IsForbiddenText(trimmed))
        {
            return trimmed.ToLowerInvariant();
        }
        return $"rec_{ReplayScope.HashShort(trimmed)}";
    }

    public static string SanitizeScopeKey(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return ReplayScope.GuestScopeKey;
        var trimmed = raw.Trim().ToLowerInvariant();
        if (trimmed == ReplayScope.GuestScopeKey) return ReplayScope.GuestScopeKey;
        if (Regex.IsMatch(trimmed, @"^(?:acct_[0-9a-f]{16}(?:_prof_[0-9a-f]{16})?|scope_[0-9a-f]{16})$"))
        {
            return trimmed;
        }
        return $"scope_{ReplayScope.HashShort(trimmed)}";
    }

    public static bool ContainsSensitiveLeak(string json)
    {
        if (string.IsNullOrEmpty(json)) return false;
        return WindowsDrivePathRegex().IsMatch(json)
            || json.Contains(@"\\", StringComparison.Ordinal)
            || UnixPathRegex().IsMatch(json)
            || SchemeUriRegex().IsMatch(json)
            || SpecialUriRegex().IsMatch(json)
            || TokenPrefixRegex().IsMatch(json)
            || TokenKeyRegex().IsMatch(json)
            || EmailRegex().IsMatch(json)
            || AudioBlobRegex().IsMatch(json);
    }
}

/// <summary>
/// Armazena e agrega estatísticas locais reais (Replay) com opt-in explícito,
/// isolamento estrito por escopo (visitante vs. conta/perfil) e limpeza completa.
/// </summary>
public sealed class ReplayEngine
{
    public const int MaxRetainedDays = 400;
    public const int DefaultTopLimit = 10;

    private readonly Func<DateTimeOffset> _nowUtc;
    private ReplayDocument _doc = new();

    public ReplayEngine(Func<DateTimeOffset>? nowUtc = null)
    {
        _nowUtc = nowUtc ?? (() => DateTimeOffset.UtcNow);
    }

    public bool IsOptIn(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _doc.Scopes.TryGetValue(key, out var store) && store.OptIn;
    }

    public void SetOptIn(string scopeKey, bool enabled)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var store = GetOrCreateScope(key);
        store.OptIn = enabled;
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
    }

    public bool RecordListening(
        string scopeKey,
        string recordingId,
        string title,
        string artist,
        string album,
        long listenedMs,
        bool incrementPlayCount,
        DateTimeOffset? atUtc = null)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store) || !store.OptIn)
        {
            return false;
        }
        if (listenedMs <= 0 && !incrementPlayCount)
        {
            return false;
        }

        var now = atUtc ?? _nowUtc();
        var day = FormatDay(now);
        var safeId = ReplaySanitizer.SanitizeRecordingId(recordingId);
        var safeTitle = ReplaySanitizer.SanitizeLabel(title, "Faixa sem título");
        var safeArtist = ReplaySanitizer.SanitizeLabel(artist, "Artista desconhecido");
        var safeAlbum = ReplaySanitizer.SanitizeLabel(album, "Álbum desconhecido");
        var safeDelta = Math.Max(0L, listenedMs);

        var entry = store.Entries.FirstOrDefault(e => e.Day == day && e.RecordingId == safeId);
        if (entry is null)
        {
            entry = new ReplayListeningEntry
            {
                Day = day,
                RecordingId = safeId,
                Title = safeTitle,
                Artist = safeArtist,
                Album = safeAlbum,
                ListenedMs = safeDelta,
                PlayCount = incrementPlayCount ? 1 : 0,
                LastPlayedAtMs = now.ToUnixTimeMilliseconds(),
            };
            store.Entries.Add(entry);
        }
        else
        {
            entry.Title = safeTitle;
            entry.Artist = safeArtist;
            entry.Album = safeAlbum;
            entry.ListenedMs += safeDelta;
            if (incrementPlayCount) entry.PlayCount++;
            if (now.ToUnixTimeMilliseconds() > entry.LastPlayedAtMs)
            {
                entry.LastPlayedAtMs = now.ToUnixTimeMilliseconds();
            }
        }

        store.UpdatedAtMs = now.ToUnixTimeMilliseconds();
        PruneOldEntries(store, now);
        return true;
    }

    public int ClearScope(string scopeKey, bool resetOptIn = false)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store)) return 0;
        var removed = store.Entries.Count;
        store.Entries.Clear();
        if (resetOptIn) store.OptIn = false;
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
        return removed;
    }

    public int GetEntryCount(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _doc.Scopes.TryGetValue(key, out var store) ? store.Entries.Count : 0;
    }

    private sealed record TrackRankRow(
        string RecordingId,
        string Title,
        string Artist,
        string Album,
        long ListenedMs,
        int PlayCount,
        long LastPlayedAtMs);

    private sealed record ArtistRankRow(
        string Artist,
        string FoldedArtist,
        long ListenedMs,
        int PlayCount,
        int DistinctTracks);

    public ReplaySummary BuildSummary(
        string scopeKey,
        ReplayPeriod period,
        IReadOnlyList<LocalTrack>? library = null,
        int topLimit = DefaultTopLimit)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var optIn = IsOptIn(key);
        if (!_doc.Scopes.TryGetValue(key, out var store) || store.Entries.Count == 0)
        {
            return new ReplaySummary(
                key,
                period,
                optIn,
                TotalListenedMs: 0,
                TotalPlays: 0,
                DistinctTracks: 0,
                DistinctArtists: 0,
                TopTracks: [],
                TopArtists: [],
                Suggestion: BuildEmptySuggestion(optIn, period, library));
        }

        var now = _nowUtc();
        var cutoffDay = FormatDay(now.AddDays(-((int)period - 1)));
        var inPeriod = store.Entries
            .Where(e => string.CompareOrdinal(e.Day, cutoffDay) >= 0 && (e.ListenedMs > 0 || e.PlayCount > 0))
            .ToList();

        if (inPeriod.Count == 0)
        {
            return new ReplaySummary(
                key,
                period,
                optIn,
                TotalListenedMs: 0,
                TotalPlays: 0,
                DistinctTracks: 0,
                DistinctArtists: 0,
                TopTracks: [],
                TopArtists: [],
                Suggestion: BuildEmptySuggestion(optIn, period, library));
        }

        var totalMs = inPeriod.Sum(e => e.ListenedMs);
        var totalPlays = inPeriod.Sum(e => e.PlayCount);

        var trackGroups = inPeriod
            .GroupBy(e => e.RecordingId, StringComparer.Ordinal)
            .Select(g =>
            {
                var latest = g.OrderByDescending(x => x.LastPlayedAtMs).First();
                var ms = g.Sum(x => x.ListenedMs);
                var plays = g.Sum(x => x.PlayCount);
                return new TrackRankRow(
                    g.Key,
                    latest.Title,
                    latest.Artist,
                    latest.Album,
                    ms,
                    plays,
                    latest.LastPlayedAtMs);
            })
            .OrderByDescending(x => x.ListenedMs)
            .ThenByDescending(x => x.PlayCount)
            .ThenBy(x => x.Title, StringComparer.OrdinalIgnoreCase)
            .ToList();

        var artistGroups = inPeriod
            .GroupBy(e => TextLogic.Folded(e.Artist), StringComparer.Ordinal)
            .Select(g =>
            {
                var sample = g.OrderByDescending(x => x.LastPlayedAtMs).First();
                var ms = g.Sum(x => x.ListenedMs);
                var plays = g.Sum(x => x.PlayCount);
                var distinct = g.Select(x => x.RecordingId).Distinct(StringComparer.Ordinal).Count();
                return new ArtistRankRow(
                    sample.Artist,
                    g.Key,
                    ms,
                    plays,
                    distinct);
            })
            .OrderByDescending(x => x.ListenedMs)
            .ThenByDescending(x => x.PlayCount)
            .ThenBy(x => x.Artist, StringComparer.OrdinalIgnoreCase)
            .ToList();

        var topTracks = trackGroups
            .Take(Math.Max(1, topLimit))
            .Select((t, i) => new ReplayTrackItem(
                Rank: i + 1,
                t.RecordingId,
                t.Title,
                t.Artist,
                t.Album,
                t.ListenedMs,
                t.PlayCount,
                t.LastPlayedAtMs,
                totalMs > 0 ? Math.Round(t.ListenedMs * 100.0 / totalMs, 1) : 0.0))
            .ToList();

        var topArtists = artistGroups
            .Take(Math.Max(1, topLimit))
            .Select((a, i) => new ReplayArtistItem(
                Rank: i + 1,
                a.Artist,
                a.ListenedMs,
                a.PlayCount,
                a.DistinctTracks,
                totalMs > 0 ? Math.Round(a.ListenedMs * 100.0 / totalMs, 1) : 0.0))
            .ToList();

        var suggestion = BuildExplainableSuggestion(period, trackGroups, artistGroups, library, now);

        return new ReplaySummary(
            key,
            period,
            optIn,
            totalMs,
            totalPlays,
            trackGroups.Count,
            artistGroups.Count,
            topTracks,
            topArtists,
            suggestion);
    }

    public ReplayDocument ExportDocument()
    {
        var copy = new ReplayDocument { SchemaVersion = 1 };
        foreach (var (rawKey, store) in _doc.Scopes)
        {
            var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
            copy.Scopes[key] = new ReplayScopeStore
            {
                OptIn = store.OptIn,
                UpdatedAtMs = store.UpdatedAtMs,
                Entries = store.Entries
                    .Where(e => e.ListenedMs > 0 || e.PlayCount > 0)
                    .Select(e => new ReplayListeningEntry
                    {
                        Day = string.IsNullOrWhiteSpace(e.Day) ? FormatDay(_nowUtc()) : e.Day,
                        RecordingId = ReplaySanitizer.SanitizeRecordingId(e.RecordingId),
                        Title = ReplaySanitizer.SanitizeLabel(e.Title, "Faixa sem título"),
                        Artist = ReplaySanitizer.SanitizeLabel(e.Artist, "Artista desconhecido"),
                        Album = ReplaySanitizer.SanitizeLabel(e.Album, "Álbum desconhecido"),
                        ListenedMs = Math.Max(0L, e.ListenedMs),
                        PlayCount = Math.Max(0, e.PlayCount),
                        LastPlayedAtMs = Math.Max(0L, e.LastPlayedAtMs),
                    })
                    .ToList(),
            };
        }
        return copy;
    }

    public void LoadDocument(ReplayDocument? doc)
    {
        _doc = new ReplayDocument { SchemaVersion = 1 };
        if (doc?.Scopes is null) return;

        foreach (var (rawKey, rawStore) in doc.Scopes)
        {
            if (rawStore is null) continue;
            var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
            var clean = new ReplayScopeStore
            {
                OptIn = rawStore.OptIn,
                UpdatedAtMs = Math.Max(0L, rawStore.UpdatedAtMs),
                Entries = (rawStore.Entries ?? [])
                    .Where(e => e is not null && (e.ListenedMs > 0 || e.PlayCount > 0))
                    .Select(e => new ReplayListeningEntry
                    {
                        Day = string.IsNullOrWhiteSpace(e.Day) ? FormatDay(_nowUtc()) : e.Day.Trim(),
                        RecordingId = ReplaySanitizer.SanitizeRecordingId(e.RecordingId),
                        Title = ReplaySanitizer.SanitizeLabel(e.Title, "Faixa sem título"),
                        Artist = ReplaySanitizer.SanitizeLabel(e.Artist, "Artista desconhecido"),
                        Album = ReplaySanitizer.SanitizeLabel(e.Album, "Álbum desconhecido"),
                        ListenedMs = Math.Max(0L, e.ListenedMs),
                        PlayCount = Math.Max(0, e.PlayCount),
                        LastPlayedAtMs = Math.Max(0L, e.LastPlayedAtMs),
                    })
                    .ToList(),
            };
            PruneOldEntries(clean, _nowUtc());
            _doc.Scopes[key] = clean;
        }
    }

    public static string PeriodLabel(ReplayPeriod period) => period switch
    {
        ReplayPeriod.Last7Days => "últimos 7 dias",
        ReplayPeriod.Last30Days => "últimos 30 dias",
        ReplayPeriod.Annual => "último ano (365 dias)",
        _ => "período",
    };

    private ReplayScopeStore GetOrCreateScope(string key)
    {
        if (!_doc.Scopes.TryGetValue(key, out var store))
        {
            store = new ReplayScopeStore { OptIn = false, UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds() };
            _doc.Scopes[key] = store;
        }
        return store;
    }

    private static void PruneOldEntries(ReplayScopeStore store, DateTimeOffset nowUtc)
    {
        var minDay = FormatDay(nowUtc.AddDays(-MaxRetainedDays));
        store.Entries.RemoveAll(e => string.CompareOrdinal(e.Day, minDay) < 0);
    }

    private static string FormatDay(DateTimeOffset dt) =>
        dt.ToUniversalTime().ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);

    private static ReplaySuggestion? BuildEmptySuggestion(
        bool optIn,
        ReplayPeriod period,
        IReadOnlyList<LocalTrack>? library)
    {
        if (!optIn)
        {
            return new ReplaySuggestion(
                RecordingId: null,
                Title: "Ative o registro local (opt-in)",
                Artist: "Privacidade em primeiro lugar",
                ReasonCode: "opt_in_required",
                Explanation: "Nenhuma escuta é registrada enquanto a opção estiver desligada. Ative o opt-in acima para começar a gerar Replay e sugestões locais.",
                CanPlayNow: false);
        }

        var firstPlayable = library?.FirstOrDefault(IsPlayableLocal);
        if (firstPlayable is not null)
        {
            return new ReplaySuggestion(
                RecordingId: firstPlayable.RecordingId,
                Title: ReplaySanitizer.SanitizeLabel(firstPlayable.Title, "Faixa sem título"),
                Artist: ReplaySanitizer.SanitizeLabel(firstPlayable.Artist, "Artista desconhecido"),
                ReasonCode: "cold_start",
                Explanation: $"Ainda não há tempo real de escuta nos {PeriodLabel(period)}. Comece por esta faixa disponível na sua biblioteca local.",
                CanPlayNow: true);
        }

        return new ReplaySuggestion(
            RecordingId: null,
            Title: "Sem dados neste período",
            Artist: "Biblioteca local",
            ReasonCode: "no_data",
            Explanation: $"Ainda não há registros de escuta real nos {PeriodLabel(period)}. Adicione músicas locais e ouça para ver sugestões explicáveis.",
            CanPlayNow: false);
    }

    private static ReplaySuggestion BuildExplainableSuggestion(
        ReplayPeriod period,
        IReadOnlyList<TrackRankRow> tracks,
        IReadOnlyList<ArtistRankRow> artists,
        IReadOnlyList<LocalTrack>? library,
        DateTimeOffset nowUtc)
    {
        var availableById = (library ?? [])
            .Where(IsPlayableLocal)
            .GroupBy(t => ReplaySanitizer.SanitizeRecordingId(t.RecordingId), StringComparer.Ordinal)
            .ToDictionary(g => g.Key, g => g.First(), StringComparer.Ordinal);
        var heardIds = tracks.Select(t => t.RecordingId).ToHashSet(StringComparer.Ordinal);
        var pLabel = PeriodLabel(period);

        // 1. Descoberta local: faixa ainda não ouvida no período do artista mais ouvido
        if (artists.Count > 0 && library is { Count: > 0 })
        {
            var topArtist = artists[0];
            if (!string.IsNullOrEmpty(topArtist.FoldedArtist))
            {
                var unplayed = library.FirstOrDefault(t =>
                    IsPlayableLocal(t) &&
                    TextLogic.Folded(t.Artist) == topArtist.FoldedArtist &&
                    !heardIds.Contains(ReplaySanitizer.SanitizeRecordingId(t.RecordingId)));

                if (unplayed is not null)
                {
                    return new ReplaySuggestion(
                        unplayed.RecordingId,
                        ReplaySanitizer.SanitizeLabel(unplayed.Title, "Faixa sem título"),
                        ReplaySanitizer.SanitizeLabel(unplayed.Artist, "Artista desconhecido"),
                        "artist_discovery",
                        $"Porque você ouviu {topArtist.Artist} por {TextLogic.MillisText(topArtist.ListenedMs)} ({topArtist.PlayCount} reprodução(ões)) nos {pLabel} e esta faixa ainda não foi ouvida neste período.",
                        CanPlayNow: true);
                }
            }
        }

        // 2. Redescoberta: faixa ouvida no período mas parada há pelo menos 2 dias
        var twoDaysAgoMs = nowUtc.AddDays(-2).ToUnixTimeMilliseconds();
        var staleCandidate = tracks
            .Where(t => t.LastPlayedAtMs <= twoDaysAgoMs)
            .OrderBy(t => t.LastPlayedAtMs)
            .FirstOrDefault();

        if (staleCandidate is not null)
        {
            var lastDate = DateTimeOffset.FromUnixTimeMilliseconds(staleCandidate.LastPlayedAtMs)
                .ToLocalTime()
                .ToString("dd/MM/yyyy", CultureInfo.InvariantCulture);
            var canPlay = availableById.TryGetValue(staleCandidate.RecordingId, out var localTrack);
            return new ReplaySuggestion(
                canPlay ? localTrack!.RecordingId : staleCandidate.RecordingId,
                staleCandidate.Title,
                staleCandidate.Artist,
                "rediscovery",
                $"Porque esta faixa soma {TextLogic.MillisText(staleCandidate.ListenedMs)} de escuta real nos {pLabel}, mas não é tocada desde {lastDate}.",
                CanPlayNow: canPlay);
        }

        // 3. Favorita do período
        var top = tracks[0];
        var topPlayable = availableById.TryGetValue(top.RecordingId, out var matchedTop);
        return new ReplaySuggestion(
            topPlayable ? matchedTop!.RecordingId : top.RecordingId,
            top.Title,
            top.Artist,
            "top_repeat",
            $"Porque é sua faixa mais ouvida nos {pLabel}, com {TextLogic.MillisText(top.ListenedMs)} de escuta real em {top.PlayCount} reprodução(ões).",
            CanPlayNow: topPlayable);
    }

    private static bool IsPlayableLocal(LocalTrack t) =>
        t.Available && !string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase);
}

/// <summary>
/// Medidor de tempo real de reprodução que ignora saltos por seek, tempo em pausa,
/// quedas de relógio e lacunas grandes (ex.: suspensão do Windows).
/// </summary>
public sealed class ListeningTracker
{
    public const long SeekToleranceMs = 1_500;
    public const long MaxSampleGapMs = 10_000;
    public const long PlayCountThresholdMs = 15_000;
    public const long MinCompletedListenMs = 5_000;

    private readonly ReplayEngine _engine;
    private string _activeScopeKey = ReplayScope.GuestScopeKey;
    private string? _recordingId;
    private string _title = "Faixa sem título";
    private string _artist = "Artista desconhecido";
    private string _album = "Álbum desconhecido";
    private long _durationMs;
    private bool _isPlaying;
    private long _lastPositionMs;
    private long _lastWallMs;
    private long _runListenedMs;
    private bool _runPlayCounted;

    public ListeningTracker(ReplayEngine engine, string initialScopeKey = ReplayScope.GuestScopeKey)
    {
        _engine = engine ?? throw new ArgumentNullException(nameof(engine));
        _activeScopeKey = ReplaySanitizer.SanitizeScopeKey(initialScopeKey);
    }

    public string ActiveScopeKey => _activeScopeKey;
    public long CurrentRunListenedMs => _runListenedMs;

    public void SetScope(string scopeKey)
    {
        var sanitized = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (string.Equals(_activeScopeKey, sanitized, StringComparison.Ordinal)) return;
        _activeScopeKey = sanitized;
        ResetAnchors();
    }

    public void OnScopeOrOptInChanged()
    {
        ResetAnchors();
    }

    public void BeginTrack(QueueOccurrence? track, long positionMs, bool isPlaying, long nowWallMs, long durationMs = 0)
    {
        if (track is null)
        {
            ClearTrack();
            return;
        }

        _recordingId = ReplaySanitizer.SanitizeRecordingId(track.RecordingId);
        _title = ReplaySanitizer.SanitizeLabel(track.Title, "Faixa sem título");
        _artist = ReplaySanitizer.SanitizeLabel(track.Artist, "Artista desconhecido");
        _album = ReplaySanitizer.SanitizeLabel(track.Album, "Álbum desconhecido");
        _durationMs = durationMs > 0 ? durationMs : Math.Max(0L, track.DurationMs);
        _isPlaying = isPlaying;
        _lastPositionMs = Math.Max(0L, positionMs);
        _lastWallMs = nowWallMs;
        _runListenedMs = 0;
        _runPlayCounted = false;
    }

    public long OnPlay(QueueOccurrence? track, long positionMs, long nowWallMs, long durationMs = 0)
    {
        if (track is null) return 0;
        var incomingId = ReplaySanitizer.SanitizeRecordingId(track.RecordingId);
        if (_recordingId != incomingId)
        {
            BeginTrack(track, positionMs, isPlaying: true, nowWallMs, durationMs);
            return 0;
        }

        if (durationMs > 0) _durationMs = durationMs;
        _isPlaying = true;
        _lastPositionMs = Math.Max(0L, positionMs);
        _lastWallMs = nowWallMs;
        return 0;
    }

    public long OnPause(long positionMs, long nowWallMs)
    {
        var credited = Sample(positionMs, isPlaying: _isPlaying, nowWallMs);
        _isPlaying = false;
        _lastPositionMs = Math.Max(0L, positionMs);
        _lastWallMs = nowWallMs;
        return credited;
    }

    public void OnSeek(long newPositionMs, long nowWallMs)
    {
        // Seek nunca soma tempo ouvido; apenas reposiciona as âncoras.
        _lastPositionMs = Math.Max(0L, newPositionMs);
        _lastWallMs = nowWallMs;
    }

    public long Sample(long positionMs, bool isPlaying, long nowWallMs)
    {
        var clampedPos = Math.Max(0L, positionMs);
        if (_recordingId is null)
        {
            _isPlaying = false;
            _lastPositionMs = clampedPos;
            _lastWallMs = nowWallMs;
            return 0;
        }

        if (!isPlaying)
        {
            _isPlaying = false;
            _lastPositionMs = clampedPos;
            _lastWallMs = nowWallMs;
            return 0;
        }

        if (!_isPlaying)
        {
            _isPlaying = true;
            _lastPositionMs = clampedPos;
            _lastWallMs = nowWallMs;
            return 0;
        }

        var posDelta = clampedPos - _lastPositionMs;
        var wallDelta = nowWallMs - _lastWallMs;

        _lastPositionMs = clampedPos;
        _lastWallMs = nowWallMs;

        // Ignora pausa/travamento, seek para trás e rollback de relógio.
        if (posDelta <= 0 || wallDelta <= 0) return 0;

        // Ignora suspensão prolongada do sistema / depuração.
        if (wallDelta > MaxSampleGapMs) return 0;

        // Detecta seek para frente mesmo sem evento explícito de OnSeek.
        if (posDelta > wallDelta + SeekToleranceMs) return 0;

        var credited = Math.Min(posDelta, wallDelta);
        if (_durationMs > 0 && credited > _durationMs) credited = _durationMs;

        return CommitCredit(credited, nowWallMs, forcePlayCheck: false);
    }

    public long OnTrackEnded(long finalPositionMs, long nowWallMs)
    {
        var credited = Sample(finalPositionMs, isPlaying: _isPlaying, nowWallMs);
        if (_recordingId is not null && !_runPlayCounted && _runListenedMs >= MinCompletedListenMs)
        {
            var recorded = _engine.RecordListening(
                _activeScopeKey,
                _recordingId,
                _title,
                _artist,
                _album,
                listenedMs: 0,
                incrementPlayCount: true,
                atUtc: DateTimeOffset.FromUnixTimeMilliseconds(nowWallMs));
            if (recorded) _runPlayCounted = true;
        }
        _isPlaying = false;
        return credited;
    }

    public void ClearTrack()
    {
        _recordingId = null;
        _durationMs = 0;
        _isPlaying = false;
        _lastPositionMs = 0;
        _lastWallMs = 0;
        _runListenedMs = 0;
        _runPlayCounted = false;
    }

    private long CommitCredit(long creditedMs, long nowWallMs, bool forcePlayCheck)
    {
        if (creditedMs <= 0 || _recordingId is null) return 0;
        if (!_engine.IsOptIn(_activeScopeKey))
        {
            return 0;
        }

        _runListenedMs += creditedMs;
        var shouldCountPlay = !_runPlayCounted && (
            _runListenedMs >= PlayCountThresholdMs ||
            (forcePlayCheck && _runListenedMs >= MinCompletedListenMs));

        var recorded = _engine.RecordListening(
            _activeScopeKey,
            _recordingId,
            _title,
            _artist,
            _album,
            creditedMs,
            incrementPlayCount: shouldCountPlay,
            atUtc: DateTimeOffset.FromUnixTimeMilliseconds(nowWallMs));

        if (recorded && shouldCountPlay)
        {
            _runPlayCounted = true;
        }
        return recorded ? creditedMs : 0;
    }

    private void ResetAnchors()
    {
        _lastPositionMs = 0;
        _lastWallMs = 0;
        _runListenedMs = 0;
        _runPlayCounted = false;
        _isPlaying = false;
    }
}
