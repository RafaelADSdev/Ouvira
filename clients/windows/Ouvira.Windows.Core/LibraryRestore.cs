using System.Globalization;

namespace Ouvira.Windows.Core;

// Coleções estáticas locais preservam cada ocorrência. Só o backup usa índices portáteis.
public sealed record LibraryCollection(string Id, string Name, string[] RecordingIds, int? Current = null, long PositionMs = 0);

public sealed class LibraryScopeState
{
    public HashSet<string> Favorites { get; set; } = new(StringComparer.Ordinal);
    public Dictionary<string, LibraryMetadata> Edits { get; set; } = new(StringComparer.Ordinal);
    public List<LibraryCollection> Collections { get; set; } = [];
    public List<SessionSnapshot> SavedSessions { get; set; } = [];

    public LibraryScopeState Copy() => new()
    {
        Favorites = new(Favorites, StringComparer.Ordinal),
        Edits = new(Edits, StringComparer.Ordinal),
        Collections = [.. Collections],
        SavedSessions = [.. SavedSessions],
    };
}

public enum LibraryMatchKind { Matched, Missing, Ambiguous }
public enum LibraryCollectionAction { Create, AlreadyExists, Incomplete }

public sealed record LibraryTrackReview(LibraryMatchKind Match, string? RecordingId = null,
    bool AddFavorite = false, LibraryMetadata? AddEdit = null, bool EditConflict = false);
public sealed record LibraryCollectionReview(string Name, string ResultName, bool IsSession, LibraryCollectionAction Action);

public sealed record LibraryRestorePlan(LibraryTrackReview[] Tracks, LibraryCollectionReview[] Collections, LibraryScopeState Result)
{
    public bool HasChanges => Tracks.Any(t => t.AddFavorite || t.AddEdit is not null) ||
        Collections.Any(c => c.Action == LibraryCollectionAction.Create);

    public bool AgreesWith(LibraryRestorePlan other) =>
        Tracks.SequenceEqual(other.Tracks) && Collections.SequenceEqual(other.Collections);
}

public static class LibraryRestore
{
    public const long DurationToleranceMs = 3_000;
    private static readonly HashSet<string> UnknownArtists = ["", "artista desconhecido", "google drive"];
    private static readonly HashSet<string> UnknownAlbums = ["", "album desconhecido", "sem album", "pastas locais", "arquivos locais", "downloads offline"];

    public static LibraryRestorePlan Preview(LibraryBackup backup, IReadOnlyList<LocalTrack> authorizedTracks,
        LibraryScopeState current, IEnumerable<LibraryCollection> existing)
    {
        var result = current.Copy();
        // Grupos ordenados evitam cruzar todos os itens se muitas faixas tiverem os mesmos textos.
        var index = authorizedTracks.Where(t => LibraryBackupCodec.IsPortableMetadata(t.OriginalMetadata))
            .GroupBy(t => Key(t.OriginalMetadata)).ToDictionary(g => g.Key, g => g.OrderBy(t => t.DurationMs).ToArray());
        var matches = backup.Tracks.Select(track => Find(track, index)).ToArray();
        var reused = matches.Where(match => match.RecordingId is not null).GroupBy(match => match.RecordingId)
            .Where(group => group.Count() > 1).Select(group => group.Key).ToHashSet(StringComparer.Ordinal);

        for (var i = 0; i < matches.Length; i++)
        {
            var match = matches[i];
            if (match.RecordingId is not { } id) continue;
            if (reused.Contains(id))
            {
                matches[i] = new(LibraryMatchKind.Ambiguous);
                continue;
            }

            var entry = backup.Tracks[i];
            var addFavorite = entry.Favorite && result.Favorites.Add(id);
            var addEdit = entry.Edit is not null && result.Edits.TryAdd(id, entry.Edit) ? entry.Edit : null;
            matches[i] = match with
            {
                AddFavorite = addFavorite,
                AddEdit = addEdit,
                EditConflict = entry.Edit is not null && result.Edits[id] != entry.Edit,
            };
        }

        var reviews = new List<LibraryCollectionReview>();
        var known = existing.Concat(current.Collections).GroupBy(c => c.Current.HasValue)
            .ToDictionary(g => g.Key, g => g.ToList());
        foreach (var list in backup.Playlists) AddCollection(list.Name, list.Items, null, 0);
        foreach (var session in backup.Sessions) AddCollection(session.Name, session.Items, session.Current, session.PositionMs);
        return new(matches, [.. reviews], result);

        void AddCollection(string name, int[] items, int? playing, long position)
        {
            var isSession = playing.HasValue;
            var ids = items.Select(i => matches[i].RecordingId).ToArray();
            if (ids.Any(id => id is null))
            {
                reviews.Add(new(name, name, isSession, LibraryCollectionAction.Incomplete));
                return;
            }

            if (!known.TryGetValue(isSession, out var collections)) known[isSession] = collections = [];
            var used = collections.Select(c => LibraryBackupCodec.Normalize(c.Name)).ToHashSet(StringComparer.Ordinal);
            var equivalent = collections.FirstOrDefault(c => c.Current == playing && c.PositionMs == position &&
                c.RecordingIds.SequenceEqual(ids) && IsSameNameFamily(c.Name, name));
            if (equivalent is not null)
            {
                reviews.Add(new(name, equivalent.Name, isSession, LibraryCollectionAction.AlreadyExists));
                return;
            }

            var finalName = name;
            for (var suffix = 2; used.Contains(LibraryBackupCodec.Normalize(finalName)); suffix++)
                finalName = WithSuffix(name, suffix);
            var collection = new LibraryCollection(Guid.NewGuid().ToString("N"), finalName, ids.Select(id => id!).ToArray(), playing, position);
            collections.Add(collection);
            result.Collections.Add(collection);
            reviews.Add(new(name, finalName, isSession, LibraryCollectionAction.Create));
        }
    }

    private static (string Title, string Artist, string Album) Key(LibraryMetadata metadata) => (
        LibraryBackupCodec.Normalize(metadata.Title), LibraryBackupCodec.Normalize(metadata.Artist), LibraryBackupCodec.Normalize(metadata.Album));

    private static LibraryTrackReview Find(LibraryBackupTrack track,
        Dictionary<(string Title, string Artist, string Album), LocalTrack[]> index)
    {
        var key = Key(track.Metadata);
        if ((UnknownArtists.Contains(key.Artist) && UnknownAlbums.Contains(key.Album)) || !index.TryGetValue(key, out var candidates))
            return new(LibraryMatchKind.Missing);

        if (track.DurationMs == 0)
            return candidates.Length == 1 ? new(LibraryMatchKind.Matched, candidates[0].RecordingId) : new(LibraryMatchKind.Ambiguous);

        var knownStart = LowerBound(candidates, 1);
        var start = LowerBound(candidates, Math.Max(1, track.DurationMs - DurationToleranceMs));
        var end = LowerBound(candidates, track.DurationMs + DurationToleranceMs + 1);
        return (knownStart + end - start) switch
        {
            0 => new(LibraryMatchKind.Missing),
            1 => new(LibraryMatchKind.Matched, candidates[knownStart == 1 ? 0 : start].RecordingId),
            _ => new(LibraryMatchKind.Ambiguous),
        };
    }

    private static int LowerBound(LocalTrack[] items, long duration)
    {
        var low = 0;
        var high = items.Length;
        while (low < high)
        {
            var middle = low + (high - low) / 2;
            if (items[middle].DurationMs < duration) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    private static string WithSuffix(string name, int suffix)
    {
        var ending = $" ({suffix.ToString(CultureInfo.InvariantCulture)})";
        var length = Math.Min(name.Length, LibraryBackupCodec.MaxName - ending.Length);
        if (length > 0 && char.IsHighSurrogate(name[length - 1])) length--;
        return name[..length].TrimEnd() + ending;
    }

    private static bool IsSameNameFamily(string existing, string name)
    {
        var key = LibraryBackupCodec.Normalize(existing);
        if (key == LibraryBackupCodec.Normalize(name)) return true;
        var start = existing.LastIndexOf(" (", StringComparison.Ordinal);
        return start >= 0 && existing.EndsWith(')') &&
            int.TryParse(existing.AsSpan(start + 2, existing.Length - start - 3), NumberStyles.None, CultureInfo.InvariantCulture, out var suffix) &&
            suffix >= 2 && key == LibraryBackupCodec.Normalize(WithSuffix(name, suffix));
    }
}
