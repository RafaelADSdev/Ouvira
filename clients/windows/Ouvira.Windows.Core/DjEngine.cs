namespace Ouvira.Windows.Core;

public enum DjMode
{
    Radio,
    CurrentMix,
    Rediscoveries,
}

public enum DjDiversity
{
    Focused,
    Balanced,
    High,
}

public enum DjFeedbackKind
{
    None,
    More,
    Hide,
}

public sealed class DjScopeStore
{
    public Dictionary<string, string> FeedbackByRecordingId { get; set; } = new(StringComparer.Ordinal);
    public List<DjFeedbackUndoEntry> FeedbackUndo { get; set; } = [];
    public string Diversity { get; set; } = DjCodec.DiversityToCode(DjDiversity.Balanced);
    public bool OfflineOnly { get; set; }
    public int MaxItems { get; set; } = DjEngine.DefaultMaxItems;
    public long UpdatedAtMs { get; set; }
}

public sealed class DjDocument
{
    public int SchemaVersion { get; set; } = 1;
    public Dictionary<string, DjScopeStore> Scopes { get; set; } = new(StringComparer.Ordinal);
}

public sealed record DjFeedbackUndoEntry(
    string RecordingId,
    string Title,
    DjFeedbackKind Previous,
    DjFeedbackKind Applied);

public sealed record DjTrackSuggestion(
    string RecordingId,
    string Title,
    string Artist,
    string Album,
    long DurationMs,
    bool HasOfflineCopy,
    bool IsFavorite,
    bool ReplayUsed,
    DjFeedbackKind Feedback,
    string ReasonCode,
    string Reason,
    double Score);

public sealed record DjPlanResult(
    string ScopeKey,
    DjMode Mode,
    DjDiversity Diversity,
    bool OfflineOnly,
    bool ReplayOptIn,
    bool ReplayUsed,
    string? SeedRecordingId,
    string? SeedTitle,
    string SummaryNote,
    IReadOnlyList<DjTrackSuggestion> Tracks,
    int ExcludedHiddenCount,
    int ExcludedCloudOrUnavailableCount,
    int ExcludedNotOfflineCount);

public sealed record DjPlayRevalidationResult(
    bool CanPlay,
    string Message,
    IReadOnlyList<LocalTrack> ValidTracks,
    int DroppedCount,
    int DroppedNotOfflineCount,
    int DroppedUnavailableCount);

public static class DjCodec
{
    public static string ModeToLabel(DjMode mode) => mode switch
    {
        DjMode.Radio => "Rádio",
        DjMode.CurrentMix => "Mix do momento",
        DjMode.Rediscoveries => "Redescobertas",
        _ => "Rádio",
    };

    public static string DiversityToCode(DjDiversity diversity) => diversity switch
    {
        DjDiversity.Focused => "focused",
        DjDiversity.High => "high",
        _ => "balanced",
    };

    public static DjDiversity CodeToDiversity(string? code) => (code ?? string.Empty).Trim().ToLowerInvariant() switch
    {
        "focused" => DjDiversity.Focused,
        "high" => DjDiversity.High,
        _ => DjDiversity.Balanced,
    };

    public static string DiversityToLabel(DjDiversity diversity) => diversity switch
    {
        DjDiversity.Focused => "Focada",
        DjDiversity.High => "Alta",
        _ => "Equilibrada",
    };

    public static string FeedbackToCode(DjFeedbackKind kind) => kind switch
    {
        DjFeedbackKind.More => "more",
        DjFeedbackKind.Hide => "hide",
        _ => "none",
    };

    public static DjFeedbackKind CodeToFeedback(string? code) => (code ?? string.Empty).Trim().ToLowerInvariant() switch
    {
        "more" => DjFeedbackKind.More,
        "hide" => DjFeedbackKind.Hide,
        _ => DjFeedbackKind.None,
    };
}

/// <summary>
/// Motor local do Ouvira DJ:
/// - Rádio a partir da faixa atual ou escolha por busca sem acentos.
/// - Mix do momento e Redescobertas com explicação em PT-BR por faixa.
/// - Controle de diversidade, filtro só cópias offline e feedback Quero mais / Não sugerir com desfazer.
/// - Respeita estritamente o opt-in do Replay: quando desligado, nunca lê nem inventa histórico.
/// - Armazenamento isolado por escopo (visitante / conta / perfil) sem caminhos privados ou dados de rede.
/// </summary>
public sealed class DjEngine
{
    public const int DefaultMaxItems = 15;
    public const int MinItems = 5;
    public const int MaxAllowedItems = 50;
    public const int MaxUndoDepth = 20;

    private readonly Func<DateTimeOffset> _nowUtc;
    private DjDocument _doc = new();

    public DjEngine(Func<DateTimeOffset>? nowUtc = null)
    {
        _nowUtc = nowUtc ?? (() => DateTimeOffset.UtcNow);
    }

    public DjDiversity GetDiversity(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _doc.Scopes.TryGetValue(key, out var store)
            ? DjCodec.CodeToDiversity(store.Diversity)
            : DjDiversity.Balanced;
    }

    public void SetDiversity(string scopeKey, DjDiversity diversity)
    {
        var store = GetOrCreateScope(scopeKey);
        store.Diversity = DjCodec.DiversityToCode(diversity);
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
    }

    public bool GetOfflineOnly(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _doc.Scopes.TryGetValue(key, out var store) && store.OfflineOnly;
    }

    public void SetOfflineOnly(string scopeKey, bool offlineOnly)
    {
        var store = GetOrCreateScope(scopeKey);
        store.OfflineOnly = offlineOnly;
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
    }

    public int GetMaxItems(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _doc.Scopes.TryGetValue(key, out var store)
            ? Math.Clamp(store.MaxItems, MinItems, MaxAllowedItems)
            : DefaultMaxItems;
    }

    public void SetMaxItems(string scopeKey, int maxItems)
    {
        var store = GetOrCreateScope(scopeKey);
        store.MaxItems = Math.Clamp(maxItems, MinItems, MaxAllowedItems);
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
    }

    public DjFeedbackKind GetFeedback(string scopeKey, string recordingId)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store)) return DjFeedbackKind.None;
        var safeId = ReplaySanitizer.SanitizeRecordingId(recordingId);
        return store.FeedbackByRecordingId.TryGetValue(safeId, out var code)
            ? DjCodec.CodeToFeedback(code)
            : DjFeedbackKind.None;
    }

    public (int MoreCount, int HiddenCount) GetFeedbackCounts(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store)) return (0, 0);
        var more = 0;
        var hidden = 0;
        foreach (var v in store.FeedbackByRecordingId.Values)
        {
            var kind = DjCodec.CodeToFeedback(v);
            if (kind == DjFeedbackKind.More) more++;
            else if (kind == DjFeedbackKind.Hide) hidden++;
        }
        return (more, hidden);
    }

    public bool CanUndo(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _doc.Scopes.TryGetValue(key, out var store) && store.FeedbackUndo.Count > 0;
    }

    public string? GetUndoDescription(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store) || store.FeedbackUndo.Count == 0) return null;
        var top = store.FeedbackUndo[^1];
        var actionLabel = top.Applied switch
        {
            DjFeedbackKind.More => "Quero mais",
            DjFeedbackKind.Hide => "Não sugerir",
            _ => "Remoção de feedback",
        };
        return $"Desfazer {actionLabel} em \"{top.Title}\"";
    }

    public DjFeedbackKind SetFeedback(string scopeKey, string recordingId, string title, DjFeedbackKind kind)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var store = GetOrCreateScope(key);
        var safeId = ReplaySanitizer.SanitizeRecordingId(recordingId);
        var safeTitle = ReplaySanitizer.SanitizeLabel(title, "Faixa sem título", maxLen: 80);

        var previous = store.FeedbackByRecordingId.TryGetValue(safeId, out var existing)
            ? DjCodec.CodeToFeedback(existing)
            : DjFeedbackKind.None;

        if (previous == kind) return previous;

        if (kind == DjFeedbackKind.None)
        {
            store.FeedbackByRecordingId.Remove(safeId);
        }
        else
        {
            store.FeedbackByRecordingId[safeId] = DjCodec.FeedbackToCode(kind);
        }
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();

        store.FeedbackUndo.Add(new DjFeedbackUndoEntry(safeId, safeTitle, previous, kind));
        if (store.FeedbackUndo.Count > MaxUndoDepth) store.FeedbackUndo.RemoveAt(0);

        return previous;
    }

    public DjFeedbackUndoEntry? UndoLastFeedback(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store) || store.FeedbackUndo.Count == 0) return null;
        var entry = store.FeedbackUndo[^1];
        store.FeedbackUndo.RemoveAt(store.FeedbackUndo.Count - 1);
        if (entry.Previous == DjFeedbackKind.None)
        {
            store.FeedbackByRecordingId.Remove(entry.RecordingId);
        }
        else
        {
            store.FeedbackByRecordingId[entry.RecordingId] = DjCodec.FeedbackToCode(entry.Previous);
        }
        store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
        return entry;
    }

    public int ClearFeedback(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var removed = 0;
        if (_doc.Scopes.TryGetValue(key, out var store))
        {
            removed = store.FeedbackByRecordingId.Count;
            store.FeedbackByRecordingId.Clear();
            store.FeedbackUndo.Clear();
            store.UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds();
        }
        return removed;
    }

    public static IReadOnlyList<LocalTrack> SearchSeedTracks(
        IReadOnlyList<LocalTrack> library,
        string? query,
        bool offlineOnly = false,
        Func<LocalTrack, bool>? isOfflineCopy = null,
        Func<LocalTrack, bool>? isPlayableLocal = null,
        int limit = 25,
        LibrarySearchIndex? searchIndex = null)
    {
        var tokens = LibrarySearchIndex.TokenizeQuery(query);
        var max = Math.Clamp(limit, 1, 100);
        var result = new List<LocalTrack>(Math.Min(library.Count, max));
        foreach (var track in library)
        {
            if (tokens.Length > 0)
            {
                var hay = searchIndex is not null
                    ? searchIndex.GetOrBuildKey(track, includeOriginalTitle: false)
                    : TextLogic.Folded($"{track.Title} {track.Artist} {track.Album} {track.Folder}");
                if (!LibrarySearchIndex.MatchesAllTokens(hay, tokens)) continue;
            }

            if (isPlayableLocal is not null && !isPlayableLocal(track)) continue;
            if (offlineOnly && (isOfflineCopy is null || !isOfflineCopy(track))) continue;
            result.Add(track);
            if (result.Count >= max) break;
        }
        return result;
    }

    public DjPlanResult BuildPlan(
        string scopeKey,
        DjMode mode,
        IReadOnlyList<LocalTrack> library,
        IReadOnlySet<string> favorites,
        ReplayEngine? replay,
        Func<LocalTrack, bool> isOfflineCopy,
        Func<LocalTrack, bool> isPlayableLocal,
        string? seedRecordingId = null,
        DjDiversity? diversityOverride = null,
        bool? offlineOnlyOverride = null,
        int? maxItemsOverride = null)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var diversity = diversityOverride ?? GetDiversity(key);
        var offlineOnly = offlineOnlyOverride ?? GetOfflineOnly(key);
        var maxItems = Math.Clamp(maxItemsOverride ?? GetMaxItems(key), MinItems, MaxAllowedItems);

        var seed = mode == DjMode.Radio
            ? library.FirstOrDefault(t => string.Equals(t.RecordingId, seedRecordingId, StringComparison.Ordinal))
            : null;
        var replayOptIn = replay is not null && replay.IsOptIn(key);
        if (mode == DjMode.Radio && seed is null)
        {
            return new DjPlanResult(key, mode, diversity, offlineOnly, replayOptIn, false, null, null,
                "Escolha a faixa atual ou busque uma faixa para iniciar o rádio.", [], 0, 0, 0);
        }

        Dictionary<string, ReplayTrackItem> replayByTrack = new(StringComparer.Ordinal);
        Dictionary<string, ReplayArtistItem> replayByArtist = new(StringComparer.Ordinal);
        if (replayOptIn)
        {
            var period = mode == DjMode.CurrentMix ? ReplayPeriod.Last30Days : ReplayPeriod.Annual;
            var summary = replay!.BuildSummary(key, period, topLimit: int.MaxValue);
            foreach (var item in summary.TopTracks)
            {
                replayByTrack[item.RecordingId] = item;
            }
            foreach (var artist in summary.TopArtists)
            {
                var folded = TextLogic.Folded(artist.Artist);
                if (folded.Length > 0) replayByArtist[folded] = artist;
            }
        }
        var replayHasData = replayOptIn && replayByTrack.Count > 0;

        // Sinais de feedback do próprio escopo.
        var boostedArtists = new HashSet<string>(StringComparer.Ordinal);
        var boostedAlbums = new HashSet<string>(StringComparer.Ordinal);
        var loweredArtists = new HashSet<string>(StringComparer.Ordinal);
        foreach (var track in library)
        {
            var fb = GetFeedback(key, track.RecordingId);
            var artistKey = NormalizeKnown(track.Artist, "artista desconhecido");
            var albumKey = NormalizeKnown(track.Album, "album desconhecido");
            if (fb == DjFeedbackKind.More)
            {
                if (artistKey.Length > 0) boostedArtists.Add(artistKey);
                if (albumKey.Length > 0) boostedAlbums.Add(albumKey);
            }
            else if (fb == DjFeedbackKind.Hide)
            {
                if (artistKey.Length > 0) loweredArtists.Add(artistKey);
            }
        }

        var seedArtistKey = seed is null ? string.Empty : NormalizeKnown(seed.Artist, "artista desconhecido");
        var seedAlbumKey = seed is null ? string.Empty : NormalizeKnown(seed.Album, "album desconhecido");
        var seedFolderKey = seed is null ? string.Empty : NormalizeKnown(seed.Folder, "pastas locais");
        var seedTokens = seed is null ? [] : ExtractTokens(seed.Title);

        var excludedHidden = 0;
        var excludedUnavailable = 0;
        var excludedNotOffline = 0;
        var nowMs = _nowUtc().ToUnixTimeMilliseconds();
        var candidates = new List<DjTrackSuggestion>();

        foreach (var track in library)
        {
            if (mode == DjMode.Radio && seed is not null &&
                string.Equals(track.RecordingId, seed.RecordingId, StringComparison.Ordinal))
            {
                continue;
            }

            var hasOffline = isOfflineCopy(track);
            if (!hasOffline && !isPlayableLocal(track))
            {
                excludedUnavailable++;
                continue;
            }

            if (offlineOnly && !hasOffline)
            {
                excludedNotOffline++;
                continue;
            }

            var feedback = GetFeedback(key, track.RecordingId);
            if (feedback == DjFeedbackKind.Hide)
            {
                excludedHidden++;
                continue;
            }

            var isFav = favorites.Contains(track.RecordingId);
            var safeId = ReplaySanitizer.SanitizeRecordingId(track.RecordingId);
            var artistKey = NormalizeKnown(track.Artist, "artista desconhecido");
            var albumKey = NormalizeKnown(track.Album, "album desconhecido");
            var folderKey = NormalizeKnown(track.Folder, "pastas locais");

            var score = 0.0;
            var reasonCode = "metadata";
            var reason = string.Empty;
            var usedReplayForTrack = false;

            replayByTrack.TryGetValue(safeId, out var rTrack);
            ReplayArtistItem? rArtist = null;
            if (artistKey.Length > 0) replayByArtist.TryGetValue(artistKey, out rArtist);

            switch (mode)
            {
                case DjMode.Radio:
                    score = ScoreRadio(
                        track, seed, artistKey, seedArtistKey, albumKey, seedAlbumKey, folderKey, seedFolderKey,
                        seedTokens, isFav, hasOffline, replayHasData, rTrack, rArtist,
                        out reasonCode, out reason, out usedReplayForTrack);
                    break;

                case DjMode.CurrentMix:
                    score = ScoreCurrentMix(
                        track, isFav, hasOffline, replayHasData, rTrack, rArtist,
                        out reasonCode, out reason, out usedReplayForTrack);
                    break;

                case DjMode.Rediscoveries:
                    score = ScoreRediscovery(
                        track, isFav, hasOffline, replayHasData, rTrack, nowMs,
                        out reasonCode, out reason, out usedReplayForTrack);
                    break;
            }

            // Ajustes de feedback explícito do usuário no escopo atual.
            if (feedback == DjFeedbackKind.More)
            {
                score += 35.0;
                reasonCode = "feedback_more";
                reason = "Você marcou \"Quero mais\" nesta faixa.";
            }
            else if (artistKey.Length > 0 && boostedArtists.Contains(artistKey))
            {
                score += 12.0;
                if (reasonCode is "catalog_fallback" or "metadata")
                {
                    reason = $"Do mesmo artista ({track.Artist}) que recebeu \"Quero mais\".";
                }
            }
            else if (albumKey.Length > 0 && boostedAlbums.Contains(albumKey))
            {
                score += 6.0;
            }

            if (artistKey.Length > 0 && loweredArtists.Contains(artistKey) && feedback != DjFeedbackKind.More)
            {
                score -= 8.0;
            }

            if (hasOffline && !offlineOnly) score += 2.0;

            candidates.Add(new DjTrackSuggestion(
                RecordingId: track.RecordingId,
                Title: ReplaySanitizer.SanitizeLabel(track.Title, "Faixa sem título"),
                Artist: ReplaySanitizer.SanitizeLabel(track.Artist, "Artista desconhecido"),
                Album: ReplaySanitizer.SanitizeLabel(track.Album, "Álbum desconhecido"),
                DurationMs: Math.Max(0, track.DurationMs),
                HasOfflineCopy: hasOffline,
                IsFavorite: isFav,
                ReplayUsed: usedReplayForTrack,
                Feedback: feedback,
                ReasonCode: reasonCode,
                Reason: reason,
                Score: Math.Round(score, 2)));
        }

        var ordered = ApplyDiversityOrdering(candidates, diversity, maxItems);
        var replayUsed = ordered.Any(t => t.ReplayUsed);
        var summaryNote = BuildSummaryNote(
            mode, diversity, offlineOnly, replayOptIn, replayHasData, replayUsed, seed, ordered.Count,
            excludedHidden, excludedUnavailable, excludedNotOffline);

        return new DjPlanResult(
            ScopeKey: key,
            Mode: mode,
            Diversity: diversity,
            OfflineOnly: offlineOnly,
            ReplayOptIn: replayOptIn,
            ReplayUsed: replayUsed,
            SeedRecordingId: seed?.RecordingId,
            SeedTitle: seed is null ? null : ReplaySanitizer.SanitizeLabel(seed.Title, "Faixa sem título"),
            SummaryNote: summaryNote,
            Tracks: ordered,
            ExcludedHiddenCount: excludedHidden,
            ExcludedCloudOrUnavailableCount: excludedUnavailable,
            ExcludedNotOfflineCount: excludedNotOffline);
    }

    public DjPlayRevalidationResult RevalidateForPlayback(
        string expectedScopeKey,
        string activeScopeKey,
        IReadOnlyList<string> plannedRecordingIds,
        IReadOnlyList<LocalTrack> library,
        Func<LocalTrack, bool> isOfflineCopy,
        Func<LocalTrack, bool> isPlayableLocal,
        bool offlineOnly)
    {
        var safeExpected = ReplaySanitizer.SanitizeScopeKey(expectedScopeKey);
        var safeActive = ReplaySanitizer.SanitizeScopeKey(activeScopeKey);
        if (!string.Equals(safeExpected, safeActive, StringComparison.Ordinal))
        {
            return new DjPlayRevalidationResult(
                false,
                "O escopo ativo mudou após gerar esta lista. Atualize o Ouvira DJ antes de tocar.",
                [],
                plannedRecordingIds.Count,
                0,
                0);
        }

        if (plannedRecordingIds.Count == 0)
        {
            return new DjPlayRevalidationResult(
                false,
                "Nenhuma faixa disponível nesta sugestão.",
                [],
                0,
                0,
                0);
        }

        var byId = library
            .GroupBy(t => t.RecordingId, StringComparer.Ordinal)
            .ToDictionary(g => g.Key, g => g.First(), StringComparer.Ordinal);

        var valid = new List<LocalTrack>(plannedRecordingIds.Count);
        var droppedNotOffline = 0;
        var droppedUnavailable = 0;
        var droppedHidden = 0;

        foreach (var recId in plannedRecordingIds)
        {
            if (GetFeedback(safeActive, recId) == DjFeedbackKind.Hide)
            {
                droppedHidden++;
                continue;
            }
            if (!byId.TryGetValue(recId, out var track))
            {
                droppedUnavailable++;
                continue;
            }
            var hasOffline = isOfflineCopy(track);
            if (!hasOffline && !isPlayableLocal(track))
            {
                droppedUnavailable++;
                continue;
            }
            if (offlineOnly && !hasOffline)
            {
                droppedNotOffline++;
                continue;
            }
            valid.Add(track);
        }

        var totalDropped = droppedNotOffline + droppedUnavailable + droppedHidden;
        if (valid.Count == 0)
        {
            return new DjPlayRevalidationResult(
                false,
                "Nenhuma faixa permaneceu disponível após revalidar escopo e arquivos locais.",
                [],
                totalDropped,
                droppedNotOffline,
                droppedUnavailable);
        }

        var msg = totalDropped == 0
            ? $"{valid.Count} faixa(s) revalidada(s) e pronta(s) para tocar."
            : $"{valid.Count} faixa(s) revalidada(s); {totalDropped} ignorada(s) na revalidação.";

        return new DjPlayRevalidationResult(
            true,
            msg,
            valid,
            totalDropped,
            droppedNotOffline,
            droppedUnavailable);
    }

    public DjDocument ExportDocument()
    {
        var copy = new DjDocument { SchemaVersion = 1 };
        foreach (var (rawKey, store) in _doc.Scopes)
        {
            var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
            var cleanStore = new DjScopeStore
            {
                Diversity = DjCodec.DiversityToCode(DjCodec.CodeToDiversity(store.Diversity)),
                OfflineOnly = store.OfflineOnly,
                MaxItems = Math.Clamp(store.MaxItems, MinItems, MaxAllowedItems),
                UpdatedAtMs = Math.Max(0L, store.UpdatedAtMs),
                FeedbackUndo = [.. store.FeedbackUndo],
            };
            foreach (var (rawRec, rawKind) in store.FeedbackByRecordingId)
            {
                var kind = DjCodec.CodeToFeedback(rawKind);
                if (kind == DjFeedbackKind.None) continue;
                cleanStore.FeedbackByRecordingId[ReplaySanitizer.SanitizeRecordingId(rawRec)] = DjCodec.FeedbackToCode(kind);
            }
            copy.Scopes[key] = cleanStore;
        }
        return copy;
    }

    public void LoadDocument(DjDocument? doc)
    {
        _doc = new DjDocument { SchemaVersion = 1 };
        if (doc?.Scopes is null) return;

        foreach (var (rawKey, rawStore) in doc.Scopes)
        {
            if (rawStore is null) continue;
            var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
            var clean = new DjScopeStore
            {
                Diversity = DjCodec.DiversityToCode(DjCodec.CodeToDiversity(rawStore.Diversity)),
                OfflineOnly = rawStore.OfflineOnly,
                MaxItems = Math.Clamp(rawStore.MaxItems <= 0 ? DefaultMaxItems : rawStore.MaxItems, MinItems, MaxAllowedItems),
                UpdatedAtMs = Math.Max(0L, rawStore.UpdatedAtMs),
            };
            if (rawStore.FeedbackByRecordingId is not null)
            {
                foreach (var (rawRec, rawKind) in rawStore.FeedbackByRecordingId)
                {
                    var kind = DjCodec.CodeToFeedback(rawKind);
                    if (kind == DjFeedbackKind.None) continue;
                    clean.FeedbackByRecordingId[ReplaySanitizer.SanitizeRecordingId(rawRec)] = DjCodec.FeedbackToCode(kind);
                }
            }
            foreach (var entry in (rawStore.FeedbackUndo ?? []).TakeLast(MaxUndoDepth))
            {
                if (entry is null || string.IsNullOrWhiteSpace(entry.RecordingId) ||
                    !Enum.IsDefined(entry.Previous) || !Enum.IsDefined(entry.Applied)) continue;
                clean.FeedbackUndo.Add(entry with
                {
                    RecordingId = ReplaySanitizer.SanitizeRecordingId(entry.RecordingId),
                    Title = ReplaySanitizer.SanitizeLabel(entry.Title, "Faixa sem título", maxLen: 80),
                });
            }
            _doc.Scopes[key] = clean;
        }
    }

    private DjScopeStore GetOrCreateScope(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(key, out var store))
        {
            store = new DjScopeStore { UpdatedAtMs = _nowUtc().ToUnixTimeMilliseconds() };
            _doc.Scopes[key] = store;
        }
        return store;
    }

    private static double ScoreRadio(
        LocalTrack track,
        LocalTrack? seed,
        string artistKey,
        string seedArtistKey,
        string albumKey,
        string seedAlbumKey,
        string folderKey,
        string seedFolderKey,
        IReadOnlySet<string> seedTokens,
        bool isFav,
        bool hasOffline,
        bool replayHasData,
        ReplayTrackItem? rTrack,
        ReplayArtistItem? rArtist,
        out string reasonCode,
        out string reason,
        out bool usedReplay)
    {
        var score = 10.0;
        var reasons = new List<string>();
        reasonCode = "metadata";
        usedReplay = false;

        if (seed is not null)
        {
            if (artistKey.Length > 0 && artistKey == seedArtistKey)
            {
                score += 45.0;
                reasonCode = "same_artist";
                reasons.Add($"Mesmo artista de {seed.Title} ({seed.Artist})");
            }
            if (albumKey.Length > 0 && albumKey == seedAlbumKey)
            {
                score += 28.0;
                if (reasonCode == "metadata") reasonCode = "same_album";
                reasons.Add($"Mesmo álbum ({seed.Album})");
            }
            if (folderKey.Length > 0 && folderKey == seedFolderKey)
            {
                score += 18.0;
                if (reasonCode == "metadata") reasonCode = "same_folder";
                reasons.Add($"Mesma pasta ({seed.Folder})");
            }
            if (seedTokens.Count > 0)
            {
                var overlap = ExtractTokens(track.Title).Count(t => seedTokens.Contains(t));
                if (overlap > 0)
                {
                    score += overlap * 8.0;
                    if (reasonCode == "metadata") reasonCode = "title_affinity";
                reasons.Add("Palavras em comum no título da faixa de partida");
                }
            }
        }

        if (isFav)
        {
            score += 14.0;
            if (reasons.Count == 0)
            {
                reasonCode = "favorite";
                reasons.Add("Marcada como favorita");
            }
        }

        if (replayHasData && rArtist is not null)
        {
            score += Math.Min(18.0, 6.0 + rArtist.PlayCount * 1.5);
            usedReplay = true;
            if (reasons.Count == 0)
            {
                reasonCode = "replay_artist";
                reasons.Add($"Artista ouvido no Replay ({rArtist.PlayCount} repr.)");
            }
        }
        else if (replayHasData && rTrack is not null)
        {
            score += Math.Min(14.0, 4.0 + rTrack.PlayCount);
            usedReplay = true;
            if (reasons.Count == 0)
            {
                reasonCode = "replay_track";
                reasons.Add($"Faixa ouvida no Replay ({rTrack.PlayCount} repr.)");
            }
        }

        if (track.HasLyrics) score += 4.0;
        if (hasOffline) score += 3.0;

        if (reasons.Count == 0)
        {
            reasonCode = "catalog_fallback";
            reason = seed is null
                ? "Sugestão local pelos metadados da biblioteca."
                : "Completa o rádio mantendo variedade na sua biblioteca local.";
        }
        else
        {
            reason = string.Join(" · ", reasons) + ".";
        }

        return score;
    }

    private static double ScoreCurrentMix(
        LocalTrack track,
        bool isFav,
        bool hasOffline,
        bool replayHasData,
        ReplayTrackItem? rTrack,
        ReplayArtistItem? rArtist,
        out string reasonCode,
        out string reason,
        out bool usedReplay)
    {
        var score = 12.0;
        reasonCode = "catalog_mix";
        usedReplay = false;
        var reasons = new List<string>();

        if (replayHasData && rTrack is not null && rTrack.ListenedMs > 0)
        {
            var minutesBonus = Math.Min(30.0, rTrack.ListenedMs / 60_000.0 * 4.0);
            score += 20.0 + minutesBonus;
            usedReplay = true;
            reasonCode = "replay_mix";
                reasons.Add($"No seu Replay dos últimos 30 dias ({TextLogic.MillisText(rTrack.ListenedMs)} · {rTrack.PlayCount} repr.)");
        }
        else if (replayHasData && rArtist is not null)
        {
            score += 18.0 + Math.Min(15.0, rArtist.PlayCount * 2.0);
            usedReplay = true;
            reasonCode = "replay_artist_mix";
            reasons.Add($"Do artista {rArtist.Artist} ouvido no Replay");
        }

        if (isFav)
        {
            score += 24.0;
            if (reasonCode == "catalog_mix") reasonCode = "favorite";
            reasons.Add("Favorita");
        }
        if (track.HasLyrics)
        {
            score += 8.0;
            if (reasons.Count == 0) reasons.Add("Com letra sincronizada (.lrc)");
        }
        if (hasOffline)
        {
            score += 6.0;
            if (reasons.Count == 0) reasons.Add("Cópia offline pronta");
        }

        reason = reasons.Count > 0
            ? string.Join(" · ", reasons) + "."
            : "Equilibra o mix usando os metadados da biblioteca.";
        return score;
    }

    private static double ScoreRediscovery(
        LocalTrack track,
        bool isFav,
        bool hasOffline,
        bool replayHasData,
        ReplayTrackItem? rTrack,
        long nowMs,
        out string reasonCode,
        out string reason,
        out bool usedReplay)
    {
        usedReplay = false;
        if (replayHasData)
        {
            if (rTrack is not null && rTrack.LastPlayedAtMs > 0)
            {
                var daysAgo = Math.Max(0, (int)Math.Floor((nowMs - rTrack.LastPlayedAtMs) / 86_400_000.0));
                usedReplay = true;
                if (daysAgo >= 2)
                {
                    reasonCode = "replay_stale";
                    reason = $"Redescoberta: não toca há {daysAgo} dia(s) ({TextLogic.MillisText(rTrack.ListenedMs)} de escuta real).";
                    return 60.0 + Math.Min(40.0, daysAgo * 1.5);
                }

                reasonCode = "replay_low_recent";
                reason = $"Ouvida recentemente ({rTrack.PlayCount} repr.); opção de retorno no fim da lista.";
                return 12.0 + Math.Max(0.0, 10.0 - rTrack.PlayCount);
            }

            usedReplay = true;
            reasonCode = "replay_unplayed";
            reason = "Sem escuta registrada no Replay dos últimos 365 dias.";
            return 48.0 + (isFav ? 12.0 : 0.0) + (track.HasLyrics ? 4.0 : 0.0);
        }

        // Sem opt-in do Replay ou sem histórico real: usa APENAS metadados, nunca inventa datas/contagens.
        var metaScore = 20.0;
        var parts = new List<string>();
        reasonCode = "metadata_rediscovery";
        if (!isFav)
        {
            metaScore += 18.0;
            parts.Add("Ainda não está nas favoritas");
        }
        else
        {
            parts.Add("Favorita para revisitar");
        }
        if (track.HasLyrics)
        {
            metaScore += 6.0;
            parts.Add("letra .lrc disponível");
        }
        if (hasOffline)
        {
            metaScore += 4.0;
            parts.Add("cópia offline pronta");
        }
        reason = $"Por metadados (Replay desligado/sem histórico): {string.Join(" · ", parts)}.";
        return metaScore;
    }

    private static List<DjTrackSuggestion> ApplyDiversityOrdering(
        List<DjTrackSuggestion> candidates,
        DjDiversity diversity,
        int maxItems)
    {
        var maxPerArtist = diversity switch
        {
            DjDiversity.Focused => 4,
            DjDiversity.High => 1,
            _ => 2,
        };
        var avoidConsecutiveArtist = diversity != DjDiversity.Focused;

        var remaining = candidates
            .OrderByDescending(c => c.Score)
            .ThenBy(c => c.Title, StringComparer.OrdinalIgnoreCase)
            .ToList();

        var selected = new List<DjTrackSuggestion>(Math.Min(maxItems, remaining.Count));
        var artistCounts = new Dictionary<string, int>(StringComparer.Ordinal);
        string? lastArtist = null;

        // Passagem 1: respeita teto por artista e evita repetição seguida conforme diversidade.
        while (selected.Count < maxItems && remaining.Count > 0)
        {
            var idx = remaining.FindIndex(c =>
            {
                var ak = TextLogic.Folded(c.Artist);
                var count = artistCounts.GetValueOrDefault(ak, 0);
                if (count >= maxPerArtist) return false;
                if (avoidConsecutiveArtist && lastArtist is not null && ak == lastArtist && ak.Length > 0)
                {
                    return false;
                }
                return true;
            });

            if (idx < 0) break;
            var picked = remaining[idx];
            remaining.RemoveAt(idx);
            selected.Add(picked);
            var key = TextLogic.Folded(picked.Artist);
            artistCounts[key] = artistCounts.GetValueOrDefault(key, 0) + 1;
            lastArtist = key;
        }

        // Passagem 2: se ainda faltam vagas em bibliotecas pequenas, relaxa o teto evitando artistas seguidos quando possível.
        while (selected.Count < maxItems && remaining.Count > 0)
        {
            var idx = remaining.FindIndex(c =>
            {
                var ak = TextLogic.Folded(c.Artist);
                return lastArtist is null || ak != lastArtist;
            });
            if (idx < 0) idx = 0;

            var picked = remaining[idx];
            remaining.RemoveAt(idx);
            selected.Add(picked);
            lastArtist = TextLogic.Folded(picked.Artist);
        }

        return selected;
    }

    private static string BuildSummaryNote(
        DjMode mode,
        DjDiversity diversity,
        bool offlineOnly,
        bool replayOptIn,
        bool replayHasData,
        bool replayUsed,
        LocalTrack? seed,
        int resultCount,
        int excludedHidden,
        int excludedUnavailable,
        int excludedNotOffline)
    {
        var parts = new List<string>
        {
            $"{DjCodec.ModeToLabel(mode)} · {resultCount} faixa(s) · Diversidade: {DjCodec.DiversityToLabel(diversity)}",
        };
        if (mode == DjMode.Radio && seed is not null)
        {
            parts.Add($"A partir de \"{seed.Title}\"");
        }
        parts.Add(!replayOptIn
            ? "Replay desligado. Sugestões pela biblioteca e pelas preferências"
            : replayUsed
                ? "Combina escuta registrada no Replay e metadados"
                : replayHasData
                    ? "Sugestões por metadados"
                    : "Nenhuma escuta registrada neste período do Replay. Usando metadados");

        if (offlineOnly) parts.Add("Filtro: só cópias offline");
        if (excludedHidden > 0) parts.Add($"{excludedHidden} oculta(s) por \"Não sugerir\"");
        if (excludedNotOffline > 0) parts.Add($"{excludedNotOffline} sem cópia offline");
        if (excludedUnavailable > 0) parts.Add($"{excludedUnavailable} indisponível(is)/nuvem");
        return string.Join(" · ", parts);
    }

    private static string NormalizeKnown(string? raw, string unknownFolded)
    {
        var folded = TextLogic.Folded(raw);
        if (folded.Length == 0 || folded == unknownFolded) return string.Empty;
        return folded;
    }

    private static HashSet<string> ExtractTokens(string? raw)
    {
        var folded = TextLogic.Folded(raw);
        var tokens = new HashSet<string>(StringComparer.Ordinal);
        if (folded.Length == 0) return tokens;

        foreach (var part in folded.Split([' ', '-', '_', '(', ')', '[', ']', ',', '.', '·', '/'], StringSplitOptions.RemoveEmptyEntries))
        {
            if (part.Length >= 3) tokens.Add(part);
        }
        return tokens;
    }
}
