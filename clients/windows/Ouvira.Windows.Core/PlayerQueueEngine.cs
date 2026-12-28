namespace Ouvira.Windows.Core;

/// <summary>
/// Motor de fila independente do Ouvira Windows.
/// Preserva repetições intencionais (A, B, A), ordem sorteada do aleatório, repetição e histórico de sessões.
/// </summary>
public sealed class PlayerQueueEngine
{
    private readonly List<QueueOccurrence> _queue = [];
    private readonly List<string> _shuffleOrder = [];
    private readonly List<SessionSnapshot> _savedSessions = [];
    private readonly Random _rng;
    private int _occCounter;

    public PlayerQueueEngine(Random? rng = null)
    {
        _rng = rng ?? Random.Shared;
    }

    public int QueueVersion { get; private set; } = 1;
    public IReadOnlyList<QueueOccurrence> Queue => _queue;
    public int CurrentIndex { get; private set; } = -1;
    public long PositionMs { get; set; }
    public bool Shuffle { get; private set; }
    public IReadOnlyList<string> ShuffleOrder => _shuffleOrder;
    public string Repeat { get; private set; } = "off";
    public IReadOnlyList<SessionSnapshot> SavedSessions => _savedSessions;

    public QueueOccurrence? Current =>
        CurrentIndex >= 0 && CurrentIndex < _queue.Count ? _queue[CurrentIndex] : null;

    public static QueueOccurrence FromTrack(LocalTrack track, int counter) => new()
    {
        OccurrenceId = $"occ_{counter}_{track.RecordingId}_{Guid.NewGuid().ToString("N")[..6]}",
        RecordingId = track.RecordingId,
        SourceRefId = string.IsNullOrWhiteSpace(track.SourceRefId) ? $"win-local:{track.RecordingId}" : track.SourceRefId,
        Title = track.OriginalMetadata.Title,
        Artist = track.OriginalMetadata.Artist,
        Album = track.OriginalMetadata.Album,
        DurationMs = track.DurationMs,
        Available = track.Available,
        HasLyrics = track.HasLyrics,
    };

    public QueueOccurrence? SetQueue(IEnumerable<LocalTrack> tracks, int startIndex = 0,
        string? saveCurrentLabel = null, string? managedCopyScopeKey = null)
    {
        if (!string.IsNullOrWhiteSpace(saveCurrentLabel) && _queue.Count > 0)
        {
            SaveSnapshot(saveCurrentLabel);
        }

        _queue.Clear();
        foreach (var t in tracks)
        {
            _occCounter++;
            var occurrence = FromTrack(t, _occCounter);
            occurrence.ManagedCopyScopeKey = managedCopyScopeKey;
            _queue.Add(occurrence);
        }

        CurrentIndex = _queue.Count == 0 ? -1 : Math.Clamp(startIndex, 0, _queue.Count - 1);
        PositionMs = 0;
        QueueVersion++;
        if (Shuffle) RebuildShuffleOrder(Current?.OccurrenceId);
        else _shuffleOrder.Clear();
        return Current;
    }

    public QueueOccurrence Append(LocalTrack track)
    {
        _occCounter++;
        var occ = FromTrack(track, _occCounter);
        _queue.Add(occ);
        if (CurrentIndex < 0) CurrentIndex = 0;
        if (Shuffle) _shuffleOrder.Add(occ.OccurrenceId);
        QueueVersion++;
        return occ;
    }

    public QueueOccurrence PlayNext(LocalTrack track)
    {
        _occCounter++;
        var occ = FromTrack(track, _occCounter);
        var insertAt = CurrentIndex >= 0 ? CurrentIndex + 1 : 0;
        _queue.Insert(insertAt, occ);
        if (CurrentIndex < 0) CurrentIndex = 0;
        if (Shuffle)
        {
            var curPos = Current is not null ? _shuffleOrder.IndexOf(Current.OccurrenceId) : -1;
            if (curPos >= 0) _shuffleOrder.Insert(curPos + 1, occ.OccurrenceId);
            else _shuffleOrder.Add(occ.OccurrenceId);
        }
        QueueVersion++;
        return occ;
    }

    public bool RemoveOccurrence(string occurrenceId)
    {
        var idx = _queue.FindIndex(x => x.OccurrenceId == occurrenceId);
        if (idx < 0) return false;
        _queue.RemoveAt(idx);
        _shuffleOrder.Remove(occurrenceId);
        if (_queue.Count == 0)
        {
            CurrentIndex = -1;
            PositionMs = 0;
        }
        else if (idx < CurrentIndex)
        {
            CurrentIndex--;
        }
        else if (idx == CurrentIndex)
        {
            CurrentIndex = Math.Min(CurrentIndex, _queue.Count - 1);
            PositionMs = 0;
        }
        QueueVersion++;
        return true;
    }

    public bool MoveOccurrence(string occurrenceId, int delta)
    {
        var idx = _queue.FindIndex(x => x.OccurrenceId == occurrenceId);
        var target = idx + delta;
        if (idx < 0 || target < 0 || target >= _queue.Count) return false;
        var currentId = Current?.OccurrenceId;
        var item = _queue[idx];
        _queue.RemoveAt(idx);
        _queue.Insert(target, item);
        if (currentId is not null)
        {
            CurrentIndex = _queue.FindIndex(x => x.OccurrenceId == currentId);
        }
        QueueVersion++;
        return true;
    }

    public QueueOccurrence? SelectOccurrence(string occurrenceId)
    {
        var idx = _queue.FindIndex(x => x.OccurrenceId == occurrenceId);
        if (idx < 0) return null;
        CurrentIndex = idx;
        PositionMs = 0;
        return Current;
    }

    public void SetShuffle(bool enabled)
    {
        Shuffle = enabled;
        if (enabled) RebuildShuffleOrder(Current?.OccurrenceId);
        else _shuffleOrder.Clear();
        QueueVersion++;
    }

    public void SetRepeat(string mode)
    {
        if (mode is "off" or "all" or "one")
        {
            Repeat = mode;
            QueueVersion++;
        }
    }

    public string CycleRepeat()
    {
        var next = Repeat switch
        {
            "off" => "all",
            "all" => "one",
            _ => "off",
        };
        SetRepeat(next);
        return Repeat;
    }

    public QueueOccurrence? Next(bool automatic = false)
    {
        if (_queue.Count == 0) return null;
        if (automatic && Repeat == "one")
        {
            PositionMs = 0;
            return Current;
        }

        if (Shuffle && _shuffleOrder.Count == _queue.Count && Current is not null)
        {
            var pos = _shuffleOrder.IndexOf(Current.OccurrenceId);
            if (pos + 1 < _shuffleOrder.Count) return SelectOccurrence(_shuffleOrder[pos + 1]);
            if (Repeat == "all") return SelectOccurrence(_shuffleOrder[0]);
            return null;
        }

        if (CurrentIndex + 1 < _queue.Count)
        {
            CurrentIndex++;
            PositionMs = 0;
            return Current;
        }
        if (Repeat == "all")
        {
            CurrentIndex = 0;
            PositionMs = 0;
            return Current;
        }
        return null;
    }

    public QueueOccurrence? Previous(long restartThresholdMs = 3500)
    {
        if (_queue.Count == 0) return null;
        if (PositionMs > restartThresholdMs)
        {
            PositionMs = 0;
            return Current;
        }

        if (Shuffle && _shuffleOrder.Count == _queue.Count && Current is not null)
        {
            var pos = _shuffleOrder.IndexOf(Current.OccurrenceId);
            if (pos - 1 >= 0) return SelectOccurrence(_shuffleOrder[pos - 1]);
            if (Repeat == "all") return SelectOccurrence(_shuffleOrder[^1]);
            PositionMs = 0;
            return Current;
        }

        if (CurrentIndex > 0)
        {
            CurrentIndex--;
            PositionMs = 0;
            return Current;
        }
        if (Repeat == "all")
        {
            CurrentIndex = _queue.Count - 1;
            PositionMs = 0;
            return Current;
        }
        PositionMs = 0;
        return Current;
    }

    public SessionSnapshot? SaveSnapshot(string label)
    {
        if (_queue.Count == 0) return null;
        var snap = new SessionSnapshot
        {
            SnapshotId = $"snap_{Guid.NewGuid().ToString("N")[..10]}",
            Label = string.IsNullOrWhiteSpace(label) ? "Sessão salva" : label.Trim(),
            SavedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            Queue = _queue.Select(x => x.Clone()).ToList(),
            CurrentIndex = CurrentIndex,
            PositionMs = PositionMs,
            Shuffle = Shuffle,
            ShuffleOrder = [.. _shuffleOrder],
            Repeat = Repeat,
        };
        _savedSessions.Insert(0, snap);
        if (_savedSessions.Count > 10) _savedSessions.RemoveRange(10, _savedSessions.Count - 10);
        return snap;
    }

    public void SetSavedSessions(IEnumerable<SessionSnapshot> sessions)
    {
        _savedSessions.Clear();
        _savedSessions.AddRange(sessions);
    }

    public SessionSnapshot? RestoreSnapshot(string? snapshotId = null)
    {
        if (_savedSessions.Count == 0) return null;
        var idx = string.IsNullOrWhiteSpace(snapshotId)
            ? 0
            : _savedSessions.FindIndex(s => s.SnapshotId == snapshotId);
        if (idx < 0) return null;

        var snap = _savedSessions[idx];
        _queue.Clear();
        _queue.AddRange(snap.Queue.Select(x => x.Clone()));
        CurrentIndex = _queue.Count == 0 ? -1 : Math.Clamp(snap.CurrentIndex, 0, _queue.Count - 1);
        PositionMs = Math.Max(0, snap.PositionMs);
        Shuffle = snap.Shuffle;
        _shuffleOrder.Clear();
        _shuffleOrder.AddRange(snap.ShuffleOrder);
        Repeat = snap.Repeat is "off" or "all" or "one" ? snap.Repeat : "off";
        QueueVersion++;
        return snap;
    }

    public void RestoreCheckpoint(PlayerCheckpoint cp)
    {
        _queue.Clear();
        _queue.AddRange(cp.Queue.Select(x => x.Clone()));
        _occCounter = Math.Max(_occCounter, _queue.Count);
        CurrentIndex = _queue.Count == 0 ? -1 : Math.Clamp(cp.CurrentIndex, 0, _queue.Count - 1);
        PositionMs = Math.Max(0, cp.PositionMs);
        Shuffle = cp.Shuffle;
        _shuffleOrder.Clear();
        _shuffleOrder.AddRange(cp.ShuffleOrder);
        Repeat = cp.Repeat is "off" or "all" or "one" ? cp.Repeat : "off";
        QueueVersion = Math.Max(1, cp.QueueVersion);
        SetSavedSessions(cp.SavedSessions);
    }

    public QueueContents CaptureContents() => new(
        _queue.Select(item => item.Clone()).ToArray(), CurrentIndex, PositionMs, Shuffle, _shuffleOrder.ToArray(), Repeat);

    public void RestoreContents(QueueContents contents)
    {
        _queue.Clear();
        _queue.AddRange(contents.Items.Select(item => item.Clone()));
        _occCounter = Math.Max(_occCounter, _queue.Count);
        CurrentIndex = _queue.Count == 0 ? -1 : Math.Clamp(contents.CurrentIndex, 0, _queue.Count - 1);
        PositionMs = CurrentIndex < 0 ? 0 : Math.Max(0, contents.PositionMs);
        Repeat = contents.Repeat is "off" or "all" or "one" ? contents.Repeat : "off";
        Shuffle = contents.Shuffle;
        _shuffleOrder.Clear();
        if (Shuffle)
        {
            var ids = _queue.Select(item => item.OccurrenceId).ToHashSet(StringComparer.Ordinal);
            if (contents.ShuffleOrder.Count == ids.Count && ids.SetEquals(contents.ShuffleOrder))
                _shuffleOrder.AddRange(contents.ShuffleOrder);
            else
                RebuildShuffleOrder(Current?.OccurrenceId);
        }
        QueueVersion++;
    }

    /// <summary>
    /// Restaura uma fila sincronizada somente com confirmação explícita e correspondência local completa.
    /// Dúvidas, ambiguidades ou itens indisponíveis nunca sobrescrevem nem apagam a fila atual.
    /// </summary>
    public QueueRestoreResult ApplySyncedQueue(
        SyncQueueDocument doc,
        IReadOnlyList<LocalTrack> library,
        bool confirmed,
        string? saveCurrentLabel = null)
    {
        var preview = SyncQueueCodec.MatchAgainstLibrary(doc, library);
        if (!confirmed)
        {
            return new QueueRestoreResult(
                false,
                "Confirmação explícita necessária antes de substituir a fila atual.",
                preview);
        }

        if (!preview.CanRestoreCleanly)
        {
            var reason = preview.AmbiguousCount > 0 && preview.UnavailableCount > 0
                ? $"{preview.UnavailableCount} faixa(s) indisponível(is) e {preview.AmbiguousCount} ambígua(s)"
                : preview.UnavailableCount > 0
                    ? $"{preview.UnavailableCount} faixa(s) indisponível(is)"
                    : $"{preview.AmbiguousCount} faixa(s) ambígua(s)";
            return new QueueRestoreResult(
                false,
                $"Restauração bloqueada para preservar sua fila atual e itens indisponíveis: {reason}.",
                preview);
        }

        if (!string.IsNullOrWhiteSpace(saveCurrentLabel) && _queue.Count > 0)
        {
            SaveSnapshot(saveCurrentLabel);
        }

        _queue.Clear();
        foreach (var match in preview.Items)
        {
            var track = match.LocalTrack!;
            _occCounter++;
            _queue.Add(new QueueOccurrence
            {
                OccurrenceId = match.Item.Id.ToString("D"),
                RecordingId = track.RecordingId,
                SourceRefId = string.IsNullOrWhiteSpace(track.SourceRefId) ? $"win-local:{track.RecordingId}" : track.SourceRefId,
                Title = track.OriginalMetadata.Title,
                Artist = track.OriginalMetadata.Artist,
                Album = track.OriginalMetadata.Album,
                DurationMs = track.DurationMs > 0 ? track.DurationMs : match.Item.DurationMs,
                Available = track.Available,
                HasLyrics = track.HasLyrics,
            });
        }

        CurrentIndex = _queue.Count == 0 ? -1 : Math.Clamp(doc.Current, 0, _queue.Count - 1);
        PositionMs = Math.Clamp(doc.PositionMs, 0L, SyncQueueCodec.MaxDurationMs);
        Shuffle = doc.Shuffle;
        Repeat = SyncQueueCodec.CodeToRepeat(doc.Repeat);
        QueueVersion++;
        if (Shuffle) RebuildShuffleOrder(Current?.OccurrenceId);
        else _shuffleOrder.Clear();

        return new QueueRestoreResult(
            true,
            $"Fila \"{doc.Name}\" restaurada com {preview.MatchedCount} ocorrência(s).",
            preview);
    }

    /// <summary>
    /// Substitui a fila por uma seleção compartilhada somente após confirmação explícita,
    /// correspondência local completa e autorização local de cada faixa.
    /// </summary>
    public SharedSelectionApplyResult ApplySharedSelection(
        SharedSelectionDetail selection,
        IReadOnlyList<LocalTrack> library,
        bool confirmed,
        Func<LocalTrack, bool>? isAuthorizedLocal = null,
        string? saveCurrentLabel = null)
    {
        var preview = ShareBodyCodec.MatchAgainstLibrary(selection, library, isAuthorizedLocal);
        if (!confirmed)
        {
            return new SharedSelectionApplyResult(
                false,
                "Confirmação explícita necessária antes de substituir a fila atual.",
                preview);
        }

        if (!preview.CanApplyCleanly)
        {
            var parts = new List<string>();
            if (preview.UnavailableCount > 0) parts.Add($"{preview.UnavailableCount} indisponível(is)");
            if (preview.AmbiguousCount > 0) parts.Add($"{preview.AmbiguousCount} ambígua(s)");
            if (preview.UnauthorizedCount > 0) parts.Add($"{preview.UnauthorizedCount} não autorizada(s) localmente");
            return new SharedSelectionApplyResult(
                false,
                $"Reprodução bloqueada para preservar sua fila atual: {string.Join(", ", parts)}.",
                preview);
        }

        if (!string.IsNullOrWhiteSpace(saveCurrentLabel) && _queue.Count > 0)
        {
            // Usa rótulo genérico para não gravar metadados de grupos no disco.
            SaveSnapshot(saveCurrentLabel);
        }

        _queue.Clear();
        foreach (var match in preview.Items)
        {
            var track = match.LocalTrack!;
            _occCounter++;
            _queue.Add(FromTrack(track, _occCounter));
        }

        CurrentIndex = _queue.Count == 0 ? -1 : 0;
        PositionMs = 0;
        Shuffle = false;
        _shuffleOrder.Clear();
        Repeat = "off";
        QueueVersion++;

        return new SharedSelectionApplyResult(
            true,
            $"Seleção compartilhada pronta para reprodução ({preview.MatchedCount} faixa(s)).",
            preview);
    }

    public PlayerCheckpoint ExportCheckpoint(
        double volume,
        string theme,
        string deviceName,
        IEnumerable<string> favoriteIds,
        IEnumerable<string> knownPaths) => new()
    {
        QueueVersion = QueueVersion,
        Queue = _queue.Select(x => x.Clone()).ToList(),
        CurrentIndex = CurrentIndex,
        PositionMs = PositionMs,
        Volume = Math.Clamp(volume, 0.0, 1.0),
        Shuffle = Shuffle,
        ShuffleOrder = [.. _shuffleOrder],
        Repeat = Repeat,
        Theme = theme,
        DeviceName = deviceName,
        FavoriteIds = favoriteIds.Distinct().ToList(),
        KnownPaths = knownPaths.Distinct().ToList(),
        SavedSessions = _savedSessions.Take(8).ToList(),
        SavedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
    };

    private void RebuildShuffleOrder(string? anchorId)
    {
        _shuffleOrder.Clear();
        var rest = _queue.Select(x => x.OccurrenceId).Where(id => id != anchorId).ToList();
        for (var i = rest.Count - 1; i > 0; i--)
        {
            var j = _rng.Next(i + 1);
            (rest[i], rest[j]) = (rest[j], rest[i]);
        }
        if (anchorId is not null && _queue.Any(x => x.OccurrenceId == anchorId))
        {
            _shuffleOrder.Add(anchorId);
        }
        _shuffleOrder.AddRange(rest);
    }
}
