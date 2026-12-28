namespace Ouvira.Windows.Core;

public sealed class SmartPlaylistRule
{
    public string Id { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public string ArtistContains { get; set; } = string.Empty;
    public string AlbumContains { get; set; } = string.Empty;
    public string TextContains { get; set; } = string.Empty;
    public string FolderContains { get; set; } = string.Empty;
    public bool FavoritesOnly { get; set; }
    public bool OfflineOnly { get; set; }
    public bool WithLyricsOnly { get; set; }
    public string MatchMode { get; set; } = SmartPlaylistCodec.MatchAll;
    public string SortBy { get; set; } = SmartPlaylistCodec.SortTitleAsc;
    public int Limit { get; set; } = SmartPlaylistEngine.DefaultLimit;
    public long CreatedAtMs { get; set; }
    public long UpdatedAtMs { get; set; }

    public SmartPlaylistRule Clone() => new()
    {
        Id = Id,
        Name = Name,
        ArtistContains = ArtistContains,
        AlbumContains = AlbumContains,
        TextContains = TextContains,
        FolderContains = FolderContains,
        FavoritesOnly = FavoritesOnly,
        OfflineOnly = OfflineOnly,
        WithLyricsOnly = WithLyricsOnly,
        MatchMode = MatchMode,
        SortBy = SortBy,
        Limit = Limit,
        CreatedAtMs = CreatedAtMs,
        UpdatedAtMs = UpdatedAtMs,
    };
}

public sealed class SmartPlaylistScopeStore
{
    public List<SmartPlaylistRule> Playlists { get; set; } = [];
    public long UpdatedAtMs { get; set; }
}

public sealed class SmartPlaylistDocument
{
    public int SchemaVersion { get; set; } = 1;
    public Dictionary<string, SmartPlaylistScopeStore> Scopes { get; set; } = new(StringComparer.Ordinal);
}

public sealed record SmartPlaylistPreviewItem(
    LocalTrack Track,
    bool IsFavorite,
    bool HasOfflineCopy,
    bool IsPlayable,
    int PlayCount,
    long ListenedMs,
    string MatchSummary);

public sealed record SmartPlaylistPreview(
    string ScopeKey,
    string RuleName,
    int TotalMatchedBeforeLimit,
    int ReturnedCount,
    int SkippedUnavailableCount,
    int SkippedNotOfflineCount,
    bool ReplayRequested,
    bool ReplayOptIn,
    bool ReplayUsed,
    string SummaryNote,
    IReadOnlyList<SmartPlaylistPreviewItem> Items);

public sealed record SmartPlaylistCrudResult(
    bool Ok,
    string Message,
    SmartPlaylistRule? Playlist);

public static class SmartPlaylistCodec
{
    public const string MatchAll = "all";
    public const string MatchAny = "any";

    public const string SortTitleAsc = "title_asc";
    public const string SortArtistAsc = "artist_asc";
    public const string SortAlbumAsc = "album_asc";
    public const string SortDurationDesc = "duration_desc";
    public const string SortDurationAsc = "duration_asc";
    public const string SortReplayMostPlayed = "replay_most_played";
    public const string SortReplayLeastRecent = "replay_least_recent";

    public static string NormalizeMatchMode(string? raw) =>
        string.Equals(raw?.Trim(), MatchAny, StringComparison.OrdinalIgnoreCase) ? MatchAny : MatchAll;

    public static string NormalizeSort(string? raw) => (raw ?? string.Empty).Trim().ToLowerInvariant() switch
    {
        SortArtistAsc => SortArtistAsc,
        SortAlbumAsc => SortAlbumAsc,
        SortDurationDesc => SortDurationDesc,
        SortDurationAsc => SortDurationAsc,
        SortReplayMostPlayed => SortReplayMostPlayed,
        SortReplayLeastRecent => SortReplayLeastRecent,
        _ => SortTitleAsc,
    };

    public static bool UsesReplay(string? sortBy) =>
        NormalizeSort(sortBy) is SortReplayMostPlayed or SortReplayLeastRecent;

    public static string SortLabel(string? sortBy) => NormalizeSort(sortBy) switch
    {
        SortArtistAsc => "Artista (A–Z)",
        SortAlbumAsc => "Álbum (A–Z)",
        SortDurationDesc => "Duração (maior primeiro)",
        SortDurationAsc => "Duração (menor primeiro)",
        SortReplayMostPlayed => "Mais ouvidas (Replay)",
        SortReplayLeastRecent => "Menos recentes (Replay)",
        _ => "Título (A–Z)",
    };

    public static string DescribeRule(SmartPlaylistRule rule)
    {
        var filters = new List<string>();
        if (!string.IsNullOrWhiteSpace(rule.ArtistContains)) filters.Add($"artista: {rule.ArtistContains}");
        if (!string.IsNullOrWhiteSpace(rule.AlbumContains)) filters.Add($"álbum: {rule.AlbumContains}");
        if (!string.IsNullOrWhiteSpace(rule.TextContains)) filters.Add($"texto: {rule.TextContains}");
        if (!string.IsNullOrWhiteSpace(rule.FolderContains)) filters.Add($"pasta: {rule.FolderContains}");
        if (rule.FavoritesOnly) filters.Add("favoritas");
        if (rule.OfflineOnly) filters.Add("só offline");
        if (rule.WithLyricsOnly) filters.Add("com letra .lrc");
        var filterText = filters.Count == 0 ? "toda a biblioteca" : string.Join(rule.MatchMode == MatchAny ? " OU " : " + ", filters);
        return $"{filterText} · {SortLabel(rule.SortBy)} · limite {rule.Limit}";
    }
}

/// <summary>
/// Playlists por regras dinâmicas locais (CRUD + prévia determinística):
/// - Isoladas por escopo (visitante / conta / perfil).
/// - Nunca armazenam caminhos, URLs, tokens ou áudio.
/// - Ordenação por Replay respeita opt-in; se desligado, recai para Título (A–Z) com aviso explícito.
/// </summary>
public sealed class SmartPlaylistEngine
{
    public const int DefaultLimit = 50;
    public const int MinLimit = 1;
    public const int MaxLimit = 500;
    public const int MaxPlaylistsPerScope = 100;

    private readonly Func<DateTimeOffset> _nowUtc;
    private SmartPlaylistDocument _doc = new();

    public SmartPlaylistEngine(Func<DateTimeOffset>? nowUtc = null)
    {
        _nowUtc = nowUtc ?? (() => DateTimeOffset.UtcNow);
    }

    public IReadOnlyList<SmartPlaylistRule> List(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store)) return [];
        return store.Playlists
            .OrderBy(p => p.Name, StringComparer.OrdinalIgnoreCase)
            .Select(p => p.Clone())
            .ToList();
    }

    public SmartPlaylistRule? Get(string scopeKey, string id)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store)) return null;
        return store.Playlists.FirstOrDefault(p => string.Equals(p.Id, id, StringComparison.Ordinal))?.Clone();
    }

    public SmartPlaylistCrudResult Create(string scopeKey, SmartPlaylistRule draft)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var store = GetOrCreateScope(key);
        if (store.Playlists.Count >= MaxPlaylistsPerScope)
        {
            return new SmartPlaylistCrudResult(false, $"Limite de {MaxPlaylistsPerScope} playlists dinâmicas por escopo atingido.", null);
        }

        var clean = SanitizeRule(draft, newId: $"sp_{Guid.NewGuid().ToString("N")[..12]}", existingCreatedAt: null);
        if (clean is null)
        {
            return new SmartPlaylistCrudResult(false, "Informe um nome válido e use termos de busca sem caminhos, links ou dados privados.", null);
        }

        store.Playlists.Add(clean);
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
        return new SmartPlaylistCrudResult(true, $"Playlist dinâmica \"{clean.Name}\" criada.", clean.Clone());
    }

    public SmartPlaylistCrudResult Update(string scopeKey, string id, SmartPlaylistRule draft)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store))
        {
            return new SmartPlaylistCrudResult(false, "Playlist dinâmica não encontrada neste escopo.", null);
        }

        var idx = store.Playlists.FindIndex(p => string.Equals(p.Id, id, StringComparison.Ordinal));
        if (idx < 0)
        {
            return new SmartPlaylistCrudResult(false, "Playlist dinâmica não encontrada neste escopo.", null);
        }

        var clean = SanitizeRule(draft, newId: store.Playlists[idx].Id, existingCreatedAt: store.Playlists[idx].CreatedAtMs);
        if (clean is null)
        {
            return new SmartPlaylistCrudResult(false, "Informe um nome válido e use termos de busca sem caminhos, links ou dados privados.", null);
        }

        store.Playlists[idx] = clean;
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
        return new SmartPlaylistCrudResult(true, $"Playlist dinâmica \"{clean.Name}\" atualizada.", clean.Clone());
    }

    public SmartPlaylistCrudResult Delete(string scopeKey, string id)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store))
        {
            return new SmartPlaylistCrudResult(false, "Playlist dinâmica não encontrada neste escopo.", null);
        }

        var idx = store.Playlists.FindIndex(p => string.Equals(p.Id, id, StringComparison.Ordinal));
        if (idx < 0)
        {
            return new SmartPlaylistCrudResult(false, "Playlist dinâmica não encontrada neste escopo.", null);
        }

        var removed = store.Playlists[idx];
        store.Playlists.RemoveAt(idx);
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
        return new SmartPlaylistCrudResult(true, $"Playlist dinâmica \"{removed.Name}\" removida.", removed.Clone());
    }

    public SmartPlaylistPreview EvaluatePreview(
        string scopeKey,
        SmartPlaylistRule rule,
        IReadOnlyList<LocalTrack> library,
        IReadOnlySet<string> favorites,
        ReplayEngine? replay,
        Func<LocalTrack, bool> isOfflineCopy,
        Func<LocalTrack, bool> isPlayableLocal)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var matchMode = SmartPlaylistCodec.NormalizeMatchMode(rule.MatchMode);
        var sortBy = SmartPlaylistCodec.NormalizeSort(rule.SortBy);
        var limit = Math.Clamp(rule.Limit <= 0 ? DefaultLimit : rule.Limit, MinLimit, MaxLimit);
        var ruleName = ReplaySanitizer.SanitizeLabel(rule.Name, "Prévia dinâmica", maxLen: 80);

        var replayRequested = SmartPlaylistCodec.UsesReplay(sortBy);
        var replayOptIn = replay is not null && replay.IsOptIn(key);
        var replayStats = new Dictionary<string, ReplayTrackItem>(StringComparer.Ordinal);
        if (replayRequested && replayOptIn)
        {
            var summary = replay!.BuildSummary(key, ReplayPeriod.Annual, topLimit: int.MaxValue);
            foreach (var item in summary.TopTracks) replayStats[item.RecordingId] = item;
        }
        var replayUsed = replayRequested && replayOptIn && replayStats.Count > 0;
        var effectiveSort = replayRequested && !replayUsed ? SmartPlaylistCodec.SortTitleAsc : sortBy;

        var artistFilter = TextLogic.Folded(rule.ArtistContains);
        var albumFilter = TextLogic.Folded(rule.AlbumContains);
        var textFilter = TextLogic.Folded(rule.TextContains);
        var folderFilter = TextLogic.Folded(rule.FolderContains);

        var skippedUnavailable = 0;
        var skippedNotOffline = 0;
        var matched = new List<(LocalTrack Track, bool IsFav, bool HasOffline, ReplayTrackItem? Replay, string Summary)>();

        foreach (var track in library)
        {
            var textChecks = new List<bool>(4);
            if (artistFilter.Length > 0)
            {
                textChecks.Add(MatchesTerms(track.Artist, artistFilter));
            }
            if (albumFilter.Length > 0)
            {
                textChecks.Add(MatchesTerms(track.Album, albumFilter));
            }
            if (textFilter.Length > 0)
            {
                var hay = $"{track.Title} {track.Artist} {track.Album} {track.Folder}";
                textChecks.Add(MatchesTerms(hay, textFilter));
            }
            if (folderFilter.Length > 0)
            {
                textChecks.Add(MatchesTerms(track.Folder, folderFilter));
            }

            if (textChecks.Count > 0)
            {
                var textOk = matchMode == SmartPlaylistCodec.MatchAny
                    ? textChecks.Contains(true)
                    : !textChecks.Contains(false);
                if (!textOk) continue;
            }

            // Regras estruturais/estado (sempre aplicadas como requisitos explícitos)
            var isFav = favorites.Contains(track.RecordingId);
            if (rule.FavoritesOnly && !isFav) continue;
            if (rule.WithLyricsOnly && !track.HasLyrics) continue;
            var hasOffline = isOfflineCopy(track);
            if (rule.OfflineOnly && !hasOffline)
            {
                skippedNotOffline++;
                continue;
            }
            if (!hasOffline && !isPlayableLocal(track))
            {
                skippedUnavailable++;
                continue;
            }

            replayStats.TryGetValue(ReplaySanitizer.SanitizeRecordingId(track.RecordingId), out var rItem);
            var tags = new List<string>();
            if (isFav) tags.Add("★");
            if (hasOffline) tags.Add("offline");
            if (track.HasLyrics) tags.Add(".lrc");
            if (replayUsed && rItem is not null) tags.Add($"{rItem.PlayCount} repr.");
            var matchSummary = tags.Count == 0 ? "atende às regras" : string.Join(" · ", tags);

            matched.Add((track, isFav, hasOffline, rItem, matchSummary));
        }

        IEnumerable<(LocalTrack Track, bool IsFav, bool HasOffline, ReplayTrackItem? Replay, string Summary)> sorted = effectiveSort switch
        {
            SmartPlaylistCodec.SortArtistAsc => matched
                .OrderBy(x => TextLogic.Folded(x.Track.Artist), StringComparer.Ordinal)
                .ThenBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal),
            SmartPlaylistCodec.SortAlbumAsc => matched
                .OrderBy(x => TextLogic.Folded(x.Track.Album), StringComparer.Ordinal)
                .ThenBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal),
            SmartPlaylistCodec.SortDurationDesc => matched
                .OrderByDescending(x => x.Track.DurationMs)
                .ThenBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal),
            SmartPlaylistCodec.SortDurationAsc => matched
                .OrderBy(x => x.Track.DurationMs)
                .ThenBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal),
            SmartPlaylistCodec.SortReplayMostPlayed => matched
                .OrderByDescending(x => x.Replay?.PlayCount ?? 0)
                .ThenByDescending(x => x.Replay?.ListenedMs ?? 0)
                .ThenBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal),
            SmartPlaylistCodec.SortReplayLeastRecent => matched
                .OrderBy(x => x.Replay?.LastPlayedAtMs ?? long.MaxValue)
                .ThenBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal),
            _ => matched
                .OrderBy(x => TextLogic.Folded(x.Track.Title), StringComparer.Ordinal)
                .ThenBy(x => TextLogic.Folded(x.Track.Artist), StringComparer.Ordinal),
        };

        var items = sorted
            .Take(limit)
            .Select(x => new SmartPlaylistPreviewItem(
                x.Track,
                x.IsFav,
                x.HasOffline,
                IsPlayable: true,
                PlayCount: x.Replay?.PlayCount ?? 0,
                ListenedMs: x.Replay?.ListenedMs ?? 0L,
                MatchSummary: x.Summary))
            .ToList();

        var noteParts = new List<string>
        {
            $"{items.Count} de {matched.Count} faixa(s) exibida(s) (limite {limit})",
        };
        if (replayRequested && !replayOptIn)
        {
            noteParts.Add("Replay desligado: ordenação voltou para Título (A–Z) sem usar histórico");
        }
        else if (replayRequested && !replayUsed)
        {
            noteParts.Add("Sem escuta registrada no período do Replay. Ordenação por título (A–Z)");
        }
        if (skippedNotOffline > 0) noteParts.Add($"{skippedNotOffline} fora do filtro offline");
        if (skippedUnavailable > 0) noteParts.Add($"{skippedUnavailable} indisponível(is)/nuvem ignorada(s)");

        return new SmartPlaylistPreview(
            ScopeKey: key,
            RuleName: ruleName,
            TotalMatchedBeforeLimit: matched.Count,
            ReturnedCount: items.Count,
            SkippedUnavailableCount: skippedUnavailable,
            SkippedNotOfflineCount: skippedNotOffline,
            ReplayRequested: replayRequested,
            ReplayOptIn: replayOptIn,
            ReplayUsed: replayUsed,
            SummaryNote: string.Join(" · ", noteParts),
            Items: items);
    }

    public SmartPlaylistDocument ExportDocument()
    {
        return new SmartPlaylistDocument
        {
            Scopes = _doc.Scopes.ToDictionary(pair => pair.Key, pair => new SmartPlaylistScopeStore
            {
                UpdatedAtMs = pair.Value.UpdatedAtMs,
                Playlists = pair.Value.Playlists.Select(rule => rule.Clone()).ToList(),
            }, StringComparer.Ordinal),
        };
    }

    public void LoadDocument(SmartPlaylistDocument? doc)
    {
        _doc = new SmartPlaylistDocument { SchemaVersion = 1 };
        if (doc?.Scopes is null) return;

        foreach (var (rawKey, rawStore) in doc.Scopes)
        {
            if (rawStore is null) continue;
            var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
            var cleanStore = new SmartPlaylistScopeStore { UpdatedAtMs = Math.Max(0L, rawStore.UpdatedAtMs) };
            var ids = new HashSet<string>(StringComparer.Ordinal);
            foreach (var p in rawStore.Playlists ?? [])
            {
                if (cleanStore.Playlists.Count >= MaxPlaylistsPerScope) break;
                if (p is null) continue;
                var id = string.IsNullOrWhiteSpace(p.Id) ? $"sp_{Guid.NewGuid().ToString("N")[..12]}" : p.Id.Trim();
                var clean = SanitizeRule(p, id, p.CreatedAtMs > 0 ? p.CreatedAtMs : null);
                if (clean is null || !ids.Add(clean.Id)) continue;
                clean.UpdatedAtMs = Math.Max(clean.CreatedAtMs, p.UpdatedAtMs);
                cleanStore.Playlists.Add(clean);
            }
            _doc.Scopes[key] = cleanStore;
        }
    }

    private SmartPlaylistRule? SanitizeRule(SmartPlaylistRule draft, string newId, long? existingCreatedAt)
    {
        var name = ReplaySanitizer.SanitizeLabel(draft.Name, string.Empty, maxLen: 80);
        if (name.Length == 0 || new[] { draft.ArtistContains, draft.AlbumContains, draft.TextContains, draft.FolderContains }
            .Any(value => !string.IsNullOrWhiteSpace(value) &&
                ReplaySanitizer.SanitizeLabel(value, string.Empty, maxLen: 120).Length == 0)) return null;

        var now = _nowUtc().ToUnixTimeMilliseconds();
        return new SmartPlaylistRule
        {
            Id = ReplaySanitizer.SanitizeLabel(newId, $"sp_{Guid.NewGuid().ToString("N")[..12]}", maxLen: 48),
            Name = name,
            ArtistContains = ReplaySanitizer.SanitizeLabel(draft.ArtistContains, string.Empty, maxLen: 120),
            AlbumContains = ReplaySanitizer.SanitizeLabel(draft.AlbumContains, string.Empty, maxLen: 120),
            TextContains = ReplaySanitizer.SanitizeLabel(draft.TextContains, string.Empty, maxLen: 120),
            FolderContains = ReplaySanitizer.SanitizeLabel(draft.FolderContains, string.Empty, maxLen: 120),
            FavoritesOnly = draft.FavoritesOnly,
            OfflineOnly = draft.OfflineOnly,
            WithLyricsOnly = draft.WithLyricsOnly,
            MatchMode = SmartPlaylistCodec.NormalizeMatchMode(draft.MatchMode),
            SortBy = SmartPlaylistCodec.NormalizeSort(draft.SortBy),
            Limit = Math.Clamp(draft.Limit <= 0 ? DefaultLimit : draft.Limit, MinLimit, MaxLimit),
            CreatedAtMs = existingCreatedAt ?? now,
            UpdatedAtMs = now,
        };
    }

    private SmartPlaylistScopeStore GetOrCreateScope(string key)
    {
        if (!_doc.Scopes.TryGetValue(key, out var store))
        {
            store = new SmartPlaylistScopeStore { UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds() };
            _doc.Scopes[key] = store;
        }
        return store;
    }

    private static bool MatchesTerms(string? fieldValue, string foldedFilter)
    {
        var foldedField = TextLogic.Folded(fieldValue);
        if (foldedField.Length == 0) return false;

        var terms = foldedFilter
            .Split([',', ';'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        if (terms.Length == 0) return foldedField.Contains(foldedFilter, StringComparison.Ordinal);
        return terms.Any(t => foldedField.Contains(t, StringComparison.Ordinal));
    }
}
