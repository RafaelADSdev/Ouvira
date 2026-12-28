using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public static class OfflineLimits
{
    public const int SchemaVersion = 1;
    public const long DefaultSafetyMarginBytes = 512L * 1024 * 1024; // 512 MiB
    public const long MinSafetyMarginBytes = 16L * 1024 * 1024;     // 16 MiB
    public const long MaxSafetyMarginBytes = 64L * 1024 * 1024 * 1024; // 64 GiB
    public const int DefaultCopyChunkBytes = 64 * 1024;             // 64 KiB
    public const int MaxLyricsBytes = 1024 * 1024;                  // 1 MiB
    public const long MaxManagedAudioBytes = 4L * 1024 * 1024 * 1024; // 4 GiB por faixa
}

public static class OfflineStatus
{
    public const string Pending = "pending";
    public const string Copying = "copying";
    public const string Paused = "paused";
    public const string Completed = "completed";
    public const string Failed = "failed";
    public const string Cancelled = "cancelled";
    public const string CloudUnavailable = "cloud_unavailable";

    public static string LabelPtBr(string? status) => status switch
    {
        Pending => "Na fila",
        Copying => "Copiando",
        Paused => "Pausado",
        Completed => "Pronto offline",
        Failed => "Falha",
        Cancelled => "Cancelado",
        CloudUnavailable => "Somente na nuvem",
        _ => "Desconhecido",
    };

    public static bool IsActiveOrPending(string? status) =>
        status is Pending or Copying or Paused;

    public static bool IsRetryable(string? status) =>
        status is Failed or Cancelled or CloudUnavailable;
}

public interface IDiskSpaceProvider
{
    long GetFreeBytes(string directoryPath);
}

public sealed class SystemDiskSpaceProvider : IDiskSpaceProvider
{
    public long GetFreeBytes(string directoryPath)
    {
        try
        {
            var full = Path.GetFullPath(directoryPath);
            var root = Path.GetPathRoot(full);
            if (string.IsNullOrWhiteSpace(root)) return 0;
            var drive = new DriveInfo(root);
            return drive.IsReady ? Math.Max(0L, drive.AvailableFreeSpace) : 0L;
        }
        catch
        {
            return 0L;
        }
    }
}

public sealed class OfflineCopyRecord
{
    public string RecordingId { get; set; } = string.Empty;
    public string Title { get; set; } = "Faixa sem título";
    public string Artist { get; set; } = "Artista desconhecido";
    public string Album { get; set; } = "Álbum desconhecido";
    public string Folder { get; set; } = "Pastas locais";
    public long DurationMs { get; set; }
    public string SourceKind { get; set; } = StorageSourceKind.Local;
    public string SourceRefId { get; set; } = string.Empty;
    public bool HasLyrics { get; set; }
    public string RelativeCopyPath { get; set; } = string.Empty;
    public string? RelativeLyricsPath { get; set; }
    public long SizeBytes { get; set; }
    public string Sha256 { get; set; } = string.Empty;
    public long OriginalSizeBytes { get; set; }
    public long OriginalLastWriteTicks { get; set; }
    public long CreatedAtMs { get; set; }
    public long LastVerifiedAtMs { get; set; }
    public bool IntegrityOk { get; set; } = true;
    public string? LastError { get; set; }
}

public sealed class OfflineQueueItem
{
    public string ItemId { get; set; } = string.Empty;
    public string RecordingId { get; set; } = string.Empty;
    public string Title { get; set; } = "Faixa sem título";
    public string Artist { get; set; } = "Artista desconhecido";
    public string Album { get; set; } = "Álbum desconhecido";
    public string Folder { get; set; } = "Pastas locais";
    public long DurationMs { get; set; }
    public string SourceKind { get; set; } = StorageSourceKind.Local;
    public string SourceRefId { get; set; } = string.Empty;
    public string SourcePath { get; set; } = string.Empty;
    public string? SourceLyricsPath { get; set; }
    public bool HasLyrics { get; set; }
    public long SourceSizeBytes { get; set; }
    public long SourceLastWriteTicks { get; set; }
    public long BytesCopied { get; set; }
    public string Status { get; set; } = OfflineStatus.Pending;
    public string? ErrorMessage { get; set; }
    public int AttemptCount { get; set; }
    public long CreatedAtMs { get; set; }
    public long UpdatedAtMs { get; set; }
    public string? OriginPlaylistId { get; set; }
    public string TempFileName { get; set; } = string.Empty;

    public OfflineQueueItem Clone() => new()
    {
        ItemId = ItemId,
        RecordingId = RecordingId,
        Title = Title,
        Artist = Artist,
        Album = Album,
        Folder = Folder,
        DurationMs = DurationMs,
        SourceKind = SourceKind,
        SourceRefId = SourceRefId,
        SourcePath = SourcePath,
        SourceLyricsPath = SourceLyricsPath,
        HasLyrics = HasLyrics,
        SourceSizeBytes = SourceSizeBytes,
        SourceLastWriteTicks = SourceLastWriteTicks,
        BytesCopied = BytesCopied,
        Status = Status,
        ErrorMessage = ErrorMessage,
        AttemptCount = AttemptCount,
        CreatedAtMs = CreatedAtMs,
        UpdatedAtMs = UpdatedAtMs,
        OriginPlaylistId = OriginPlaylistId,
        TempFileName = TempFileName,
    };
}

public sealed class OfflineScopeStore
{
    public bool ConsentGranted { get; set; }
    public long? ConsentGrantedAtMs { get; set; }
    public long SafetyMarginBytes { get; set; } = OfflineLimits.DefaultSafetyMarginBytes;
    public bool QueuePaused { get; set; }
    public List<string> AlwaysOfflinePlaylistIds { get; set; } = [];
    public List<string> SuppressedRecordingIds { get; set; } = [];
    public Dictionary<string, OfflineCopyRecord> Copies { get; set; } = new(StringComparer.Ordinal);
    public List<OfflineQueueItem> Queue { get; set; } = [];
    public long UpdatedAtMs { get; set; }
}

public sealed class OfflineManifestDocument
{
    public int SchemaVersion { get; set; } = OfflineLimits.SchemaVersion;
    public Dictionary<string, OfflineScopeStore> Scopes { get; set; } = new(StringComparer.Ordinal);
}

public sealed record OfflineDiskSpaceInfo(
    long TotalFreeBytes,
    long SafetyMarginBytes,
    long UsableBytes,
    long PendingRequiredBytes,
    bool HasSufficientSpace);

public sealed record OfflineAvailabilitySummary(
    string ScopeKey,
    bool ConsentGranted,
    bool QueuePaused,
    bool IsCopying,
    int OfflineReadyCount,
    long ManagedBytes,
    int SourceMissingButPlayableCount,
    int CorruptOrMissingCopiesCount,
    int PendingCount,
    int CopyingCount,
    int PausedCount,
    int FailedCount,
    int CancelledCount,
    int CloudUnavailableCount,
    int AlwaysOfflinePlaylistCount,
    OfflineDiskSpaceInfo Disk);

public sealed record OfflinePlaylistStatus(
    string PlaylistId,
    string PlaylistName,
    bool AlwaysOffline,
    int TotalOccurrences,
    int UniqueMatchedTracks,
    int ReadyOffline,
    int PendingOrActive,
    int FailedOrCancelled,
    int CloudUnavailable,
    int UnmatchedOrDoubt);

public sealed record OfflineEnqueueResult(
    int EnqueuedCount,
    int AlreadyReadyCount,
    int AlreadyQueuedCount,
    int CloudUnavailableCount,
    int RejectedCount,
    string Message);

public sealed record OfflineReconcileResult(
    int EnqueuedCount,
    int CloudUnavailableCount,
    int SkippedSuppressedCount,
    int SkippedNoConsentCount,
    bool Changed,
    string Message);

public sealed record OfflineVerifyResult(
    int CheckedCount,
    int ValidCount,
    int MissingCount,
    int CorruptCount,
    int CloudBlockedCount);

public sealed record OfflineRemoveResult(
    bool Removed,
    int RemovedCount,
    long FreedBytes,
    string Message);

public sealed record OfflineProgressSnapshot(
    string ScopeKey,
    bool IsRunning,
    bool IsPaused,
    string? CurrentItemId,
    string? CurrentTitle,
    long CurrentBytesCopied,
    long CurrentTotalBytes,
    int PendingCount,
    int FailedCount,
    int CompletedCount,
    string StatusMessage);

public sealed record OfflineCopyView(
    OfflineCopyRecord Record,
    string FullPath,
    bool FileExists,
    bool OriginalAccessible,
    bool Playable);

public static partial class OfflinePathGuard
{
    [GeneratedRegex(@"^[a-z0-9_]{1,64}$")]
    private static partial Regex SafeScopeRegex();

    [GeneratedRegex(@"^[a-z]+://", RegexOptions.IgnoreCase)]
    private static partial Regex UriSchemeRegex();

    private static readonly HashSet<string> AllowedAudioExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".mp3", ".wav", ".m4a", ".wma", ".aac", ".flac",
    };

    public static string SanitizeScopeKey(string? scopeKey)
    {
        var candidate = (scopeKey ?? string.Empty).Trim().ToLowerInvariant();
        if (string.IsNullOrEmpty(candidate) || candidate == ReplayScope.GuestScopeKey)
        {
            return ReplayScope.GuestScopeKey;
        }
        if (SafeScopeRegex().IsMatch(candidate))
        {
            return candidate;
        }
        return $"sc_{ReplayScope.HashShort(candidate)}";
    }

    public static bool IsAllowedAudioExtension(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return false;
        return AllowedAudioExtensions.Contains(Path.GetExtension(path));
    }

    public static bool IsLocalPathAllowed(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return false;
        var trimmed = path.Trim();
        if (UriSchemeRegex().IsMatch(trimmed)) return false;
        if (trimmed.Contains('\0')) return false;
        try
        {
            return Path.IsPathRooted(trimmed);
        }
        catch
        {
            return false;
        }
    }

    public static bool IsStrictlyInsideRoot(string? candidatePath, string? rootDir)
    {
        if (string.IsNullOrWhiteSpace(candidatePath) || string.IsNullOrWhiteSpace(rootDir)) return false;
        try
        {
            var normRoot = Path.GetFullPath(rootDir)
                .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar)
                + Path.DirectorySeparatorChar;
            var normCandidate = Path.GetFullPath(candidatePath);
            if (!normCandidate.StartsWith(normRoot, StringComparison.OrdinalIgnoreCase)) return false;
            return normCandidate.Length > normRoot.Length;
        }
        catch
        {
            return false;
        }
    }

    public static bool IsReparsePoint(string path)
    {
        try
        {
            var attrs = File.GetAttributes(path);
            return (attrs & FileAttributes.ReparsePoint) != 0;
        }
        catch
        {
            return false;
        }
    }

    public static bool SafeDeleteManagedFile(string? candidatePath, string scopeDir)
    {
        if (!IsStrictlyInsideRoot(candidatePath, scopeDir)) return false;
        try
        {
            if (!File.Exists(candidatePath!)) return false;
            if (IsReparsePoint(candidatePath!)) return false;
            File.Delete(candidatePath!);
            return true;
        }
        catch
        {
            return false;
        }
    }

    public static string MakeSafeManagedFileName(string recordingId, string? originalPath)
    {
        var ext = Path.GetExtension(originalPath ?? string.Empty).ToLowerInvariant();
        if (!AllowedAudioExtensions.Contains(ext)) ext = ".audio";
        var idHash = ReplayScope.HashShort(recordingId);
        var cleanRec = Regex.Replace(recordingId ?? string.Empty, @"[^a-zA-Z0-9_]", string.Empty);
        if (cleanRec.Length > 24) cleanRec = cleanRec[..24];
        if (string.IsNullOrEmpty(cleanRec)) cleanRec = "track";
        return $"{cleanRec}_{idHash}{ext}";
    }

    public static string FormatBytesPtBr(long bytes)
    {
        var value = Math.Max(0L, bytes);
        if (value < 1024) return $"{value} B";
        var kb = value / 1024.0;
        if (kb < 1024) return $"{kb:0.#} KB";
        var mb = kb / 1024.0;
        if (mb < 1024) return $"{mb:0.#} MB";
        var gb = mb / 1024.0;
        return $"{gb:0.00} GB";
    }
}

/// <summary>
/// Motor local de Downloads e Modo Viagem 2.0 do Ouvira Windows.
/// - Copia apenas arquivos próprios já selecionados localmente, com consentimento explícito.
/// - Nunca acessa a internet nem baixa URLs; nunca exclui arquivos originais.
/// - Verifica espaço livre com margem de segurança, copia atomicamente com SHA-256 e trata placeholders cloud-only.
/// - Isola cópias gerenciadas e estado por escopo (visitante / conta / perfil).
/// </summary>
public sealed class OfflineDownloadsEngine
{
    private readonly object _lock = new();
    private readonly string _baseDir;
    private readonly IDiskSpaceProvider _diskSpace;
    private readonly Func<string, FileAttributes> _getAttributes;
    private readonly Func<long> _clockMs;
    private readonly Action<OfflineManifestDocument>? _onSave;
    private readonly int _copyChunkBytes;

    private OfflineManifestDocument _doc = new();
    private readonly Dictionary<string, string> _lastReconcileSignatures = new(StringComparer.Ordinal);
    private readonly HashSet<string> _cancelledItemIds = new(StringComparer.Ordinal);
    private readonly HashSet<string> _reconcilingScopes = new(StringComparer.Ordinal);
    private string? _runningScopeKey;
    private string? _activeItemId;
    private CancellationTokenSource? _activeItemCts;

    public event Action<OfflineProgressSnapshot>? ProgressChanged;

    public OfflineDownloadsEngine(
        string baseDir,
        IDiskSpaceProvider? diskSpace = null,
        Func<string, FileAttributes>? getAttributes = null,
        Func<long>? clockMs = null,
        Action<OfflineManifestDocument>? onSave = null,
        int copyChunkBytes = OfflineLimits.DefaultCopyChunkBytes)
    {
        if (string.IsNullOrWhiteSpace(baseDir))
        {
            throw new ArgumentException("Diretório base de cópias offline é obrigatório.", nameof(baseDir));
        }
        _baseDir = Path.GetFullPath(baseDir);
        _diskSpace = diskSpace ?? new SystemDiskSpaceProvider();
        _getAttributes = getAttributes ?? File.GetAttributes;
        _clockMs = clockMs ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        _onSave = onSave;
        _copyChunkBytes = Math.Clamp(copyChunkBytes, 1024, 4 * 1024 * 1024);
    }

    public string BaseDirectory => _baseDir;

    public string GetScopeDirectory(string scopeKey)
    {
        var safe = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        return Path.Combine(_baseDir, safe);
    }

    public bool IsRunning
    {
        get { lock (_lock) return _runningScopeKey is not null; }
    }

    public string? RunningScopeKey
    {
        get { lock (_lock) return _runningScopeKey; }
    }

    // ===== Persistência =====
    public void LoadDocument(OfflineManifestDocument? document)
    {
        lock (_lock)
        {
            _doc = document ?? new OfflineManifestDocument();
            _doc.Scopes ??= new Dictionary<string, OfflineScopeStore>(StringComparer.Ordinal);
            _lastReconcileSignatures.Clear();

            foreach (var (_, store) in _doc.Scopes)
            {
                store.AlwaysOfflinePlaylistIds ??= [];
                store.SuppressedRecordingIds ??= [];
                store.Copies ??= new Dictionary<string, OfflineCopyRecord>(StringComparer.Ordinal);
                store.Queue ??= [];
                if (store.SafetyMarginBytes < OfflineLimits.MinSafetyMarginBytes)
                {
                    store.SafetyMarginBytes = OfflineLimits.DefaultSafetyMarginBytes;
                }

                // Normaliza itens que estavam copiando durante encerramento abrupto.
                foreach (var item in store.Queue)
                {
                    if (item.Status == OfflineStatus.Copying)
                    {
                        item.Status = store.QueuePaused ? OfflineStatus.Paused : OfflineStatus.Pending;
                        item.ErrorMessage = store.QueuePaused
                            ? "Pausado antes do fechamento anterior."
                            : "Interrompido no fechamento anterior · pronto para continuar.";
                    }
                }
            }
        }
    }

    public OfflineManifestDocument ExportDocument()
    {
        lock (_lock)
        {
            return CloneDocumentUnlocked();
        }
    }

    private OfflineManifestDocument CloneDocumentUnlocked()
    {
        var clone = new OfflineManifestDocument { SchemaVersion = OfflineLimits.SchemaVersion };
        foreach (var (key, store) in _doc.Scopes)
        {
            var sc = new OfflineScopeStore
            {
                ConsentGranted = store.ConsentGranted,
                ConsentGrantedAtMs = store.ConsentGrantedAtMs,
                SafetyMarginBytes = store.SafetyMarginBytes,
                QueuePaused = store.QueuePaused,
                AlwaysOfflinePlaylistIds = [.. store.AlwaysOfflinePlaylistIds],
                SuppressedRecordingIds = [.. store.SuppressedRecordingIds],
                Queue = store.Queue.Select(q => q.Clone()).ToList(),
                UpdatedAtMs = store.UpdatedAtMs,
            };
            foreach (var (recId, rec) in store.Copies)
            {
                sc.Copies[recId] = new OfflineCopyRecord
                {
                    RecordingId = rec.RecordingId,
                    Title = rec.Title,
                    Artist = rec.Artist,
                    Album = rec.Album,
                    Folder = rec.Folder,
                    DurationMs = rec.DurationMs,
                    SourceKind = rec.SourceKind,
                    SourceRefId = rec.SourceRefId,
                    HasLyrics = rec.HasLyrics,
                    RelativeCopyPath = rec.RelativeCopyPath,
                    RelativeLyricsPath = rec.RelativeLyricsPath,
                    SizeBytes = rec.SizeBytes,
                    Sha256 = rec.Sha256,
                    OriginalSizeBytes = rec.OriginalSizeBytes,
                    OriginalLastWriteTicks = rec.OriginalLastWriteTicks,
                    CreatedAtMs = rec.CreatedAtMs,
                    LastVerifiedAtMs = rec.LastVerifiedAtMs,
                    IntegrityOk = rec.IntegrityOk,
                    LastError = rec.LastError,
                };
            }
            clone.Scopes[key] = sc;
        }
        return clone;
    }

    private void SaveSnapshot()
    {
        if (_onSave is null) return;
        OfflineManifestDocument snapshot;
        lock (_lock)
        {
            snapshot = CloneDocumentUnlocked();
        }
        _onSave(snapshot);
    }

    private OfflineScopeStore GetOrCreateScopeUnlocked(string scopeKey)
    {
        var safe = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        if (!_doc.Scopes.TryGetValue(safe, out var store))
        {
            store = new OfflineScopeStore();
            _doc.Scopes[safe] = store;
        }
        return store;
    }

    // ===== Consentimento e espaço =====
    public bool HasConsent(string scopeKey)
    {
        lock (_lock) return GetOrCreateScopeUnlocked(scopeKey).ConsentGranted;
    }

    public void GrantConsent(string scopeKey)
    {
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(scopeKey);
            store.ConsentGranted = true;
            store.ConsentGrantedAtMs = _clockMs();
            store.UpdatedAtMs = _clockMs();
            _lastReconcileSignatures.Remove(OfflinePathGuard.SanitizeScopeKey(scopeKey));
        }
        SaveSnapshot();
    }

    public void RevokeConsentKeepCopies(string scopeKey)
    {
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(scopeKey);
            store.ConsentGranted = false;
            store.QueuePaused = true;
            store.UpdatedAtMs = _clockMs();
        }
        SaveSnapshot();
    }

    public long GetSafetyMarginBytes(string scopeKey)
    {
        lock (_lock) return GetOrCreateScopeUnlocked(scopeKey).SafetyMarginBytes;
    }

    public void SetSafetyMarginBytes(string scopeKey, long marginBytes)
    {
        var clamped = Math.Clamp(marginBytes, OfflineLimits.MinSafetyMarginBytes, OfflineLimits.MaxSafetyMarginBytes);
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(scopeKey);
            store.SafetyMarginBytes = clamped;
            store.UpdatedAtMs = _clockMs();
        }
        SaveSnapshot();
    }

    public bool IsQueuePaused(string scopeKey)
    {
        lock (_lock) return GetOrCreateScopeUnlocked(scopeKey).QueuePaused;
    }

    public OfflineDiskSpaceInfo GetDiskSpace(string scopeKey)
    {
        var scopeDir = GetScopeDirectory(scopeKey);
        long margin;
        long pendingBytes;
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(scopeKey);
            margin = store.SafetyMarginBytes;
            pendingBytes = store.Queue
                .Where(q => OfflineStatus.IsActiveOrPending(q.Status))
                .Sum(q => Math.Max(0L, q.SourceSizeBytes - q.BytesCopied));
        }

        var probeDir = Directory.Exists(scopeDir)
            ? scopeDir
            : (Directory.Exists(_baseDir) ? _baseDir : Path.GetPathRoot(_baseDir) ?? _baseDir);
        var free = Math.Max(0L, _diskSpace.GetFreeBytes(probeDir));
        var usable = Math.Max(0L, free - margin);
        return new OfflineDiskSpaceInfo(
            TotalFreeBytes: free,
            SafetyMarginBytes: margin,
            UsableBytes: usable,
            PendingRequiredBytes: pendingBytes,
            HasSufficientSpace: usable >= pendingBytes);
    }

    // ===== Cloud-only check =====
    public bool IsCloudOnlyPath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return false;
        try
        {
            var attrs = _getAttributes(path);
            return TrackSourceClassifier.IsCloudOnly(attrs);
        }
        catch
        {
            return false;
        }
    }

    // ===== Enfileiramento =====
    public OfflineEnqueueResult EnqueueTrack(
        string scopeKey,
        LocalTrack track,
        string? originPlaylistId = null,
        bool ignoreSuppressed = false) =>
        EnqueueTracks(scopeKey, [track], originPlaylistId, ignoreSuppressed);

    public OfflineEnqueueResult EnqueueTracks(
        string scopeKey,
        IEnumerable<LocalTrack> tracks,
        string? originPlaylistId = null,
        bool ignoreSuppressed = false)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var enqueued = 0;
        var alreadyReady = 0;
        var alreadyQueued = 0;
        var cloudUnavailable = 0;
        var rejected = 0;
        var now = _clockMs();
        var seenInBatch = new HashSet<string>(StringComparer.Ordinal);

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            if (!store.ConsentGranted)
            {
                return new OfflineEnqueueResult(
                    0, 0, 0, 0, tracks.Count(),
                    "Consentimento necessário antes de copiar músicas para a pasta privada do Ouvira.");
            }

            foreach (var track in tracks)
            {
                if (track is null || string.IsNullOrWhiteSpace(track.RecordingId))
                {
                    rejected++;
                    continue;
                }
                if (!seenInBatch.Add(track.RecordingId))
                {
                    // Deduplica apenas a cópia física; a ordem/repetições da playlist são preservadas intactas.
                    continue;
                }

                if (ignoreSuppressed)
                {
                    store.SuppressedRecordingIds.Remove(track.RecordingId);
                }

                if (store.Copies.TryGetValue(track.RecordingId, out var existingCopy) &&
                    IsCopyFileValidUnlocked(scopeDir, existingCopy, out _))
                {
                    alreadyReady++;
                    continue;
                }

                var existingItem = store.Queue.FirstOrDefault(q =>
                    string.Equals(q.RecordingId, track.RecordingId, StringComparison.Ordinal));
                if (existingItem is not null && OfflineStatus.IsActiveOrPending(existingItem.Status))
                {
                    alreadyQueued++;
                    continue;
                }

                var sourcePath = !string.IsNullOrWhiteSpace(track.FilePath) && !track.IsOfflineOnlyEntry
                    ? track.FilePath!
                    : string.Empty;

                if (!OfflinePathGuard.IsLocalPathAllowed(sourcePath) || !OfflinePathGuard.IsAllowedAudioExtension(sourcePath))
                {
                    rejected++;
                    continue;
                }

                // Trata placeholder cloud-only explicitamente sem abrir o arquivo.
                var cloudByStatus = string.Equals(track.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase);
                var cloudByAttr = false;
                if (!cloudByStatus)
                {
                    try
                    {
                        if (File.Exists(sourcePath))
                        {
                            cloudByAttr = TrackSourceClassifier.IsCloudOnly(_getAttributes(sourcePath));
                        }
                    }
                    catch
                    {
                        cloudByAttr = false;
                    }
                }

                if (cloudByStatus || cloudByAttr)
                {
                    UpsertQueueItemUnlocked(store, new OfflineQueueItem
                    {
                        ItemId = $"dl_{Guid.NewGuid().ToString("N")[..12]}",
                        RecordingId = track.RecordingId,
                        Title = track.OriginalMetadata.Title,
                        Artist = track.OriginalMetadata.Artist,
                        Album = track.OriginalMetadata.Album,
                        Folder = track.Folder,
                        DurationMs = track.DurationMs,
                        SourceKind = track.SourceKind,
                        SourceRefId = track.SourceRefId,
                        SourcePath = sourcePath,
                        HasLyrics = track.HasLyrics,
                        Status = OfflineStatus.CloudUnavailable,
                        ErrorMessage = "Arquivo somente na nuvem. Disponibilize-o primeiro no provedor antes de copiar.",
                        CreatedAtMs = now,
                        UpdatedAtMs = now,
                        OriginPlaylistId = originPlaylistId,
                        TempFileName = $"{OfflinePathGuard.MakeSafeManagedFileName(track.RecordingId, sourcePath)}.part",
                    }, existingItem);
                    cloudUnavailable++;
                    continue;
                }

                if (!File.Exists(sourcePath))
                {
                    rejected++;
                    continue;
                }

                FileInfo fi;
                try
                {
                    fi = new FileInfo(sourcePath);
                }
                catch
                {
                    rejected++;
                    continue;
                }

                if (fi.Length <= 0 || fi.Length > OfflineLimits.MaxManagedAudioBytes)
                {
                    rejected++;
                    continue;
                }

                string? lrcSource = null;
                try
                {
                    var candidateLrc = Path.ChangeExtension(sourcePath, ".lrc");
                    if (File.Exists(candidateLrc) && !TrackSourceClassifier.IsCloudOnly(_getAttributes(candidateLrc)))
                    {
                        var lrcInfo = new FileInfo(candidateLrc);
                        if (lrcInfo.Length > 0 && lrcInfo.Length <= OfflineLimits.MaxLyricsBytes)
                        {
                            lrcSource = candidateLrc;
                        }
                    }
                }
                catch
                {
                    lrcSource = null;
                }

                var item = new OfflineQueueItem
                {
                    ItemId = existingItem?.ItemId ?? $"dl_{Guid.NewGuid().ToString("N")[..12]}",
                    RecordingId = track.RecordingId,
                    Title = track.OriginalMetadata.Title,
                    Artist = track.OriginalMetadata.Artist,
                    Album = track.OriginalMetadata.Album,
                    Folder = track.Folder,
                    DurationMs = track.DurationMs,
                    SourceKind = track.SourceKind,
                    SourceRefId = track.SourceRefId,
                    SourcePath = sourcePath,
                    SourceLyricsPath = lrcSource,
                    HasLyrics = lrcSource is not null || track.HasLyrics,
                    SourceSizeBytes = fi.Length,
                    SourceLastWriteTicks = fi.LastWriteTimeUtc.Ticks,
                    BytesCopied = 0,
                    Status = store.QueuePaused ? OfflineStatus.Paused : OfflineStatus.Pending,
                    ErrorMessage = null,
                    AttemptCount = existingItem?.AttemptCount ?? 0,
                    CreatedAtMs = existingItem?.CreatedAtMs ?? now,
                    UpdatedAtMs = now,
                    OriginPlaylistId = originPlaylistId ?? existingItem?.OriginPlaylistId,
                    TempFileName = $"{OfflinePathGuard.MakeSafeManagedFileName(track.RecordingId, sourcePath)}.part",
                };

                UpsertQueueItemUnlocked(store, item, existingItem);
                enqueued++;
            }

            store.UpdatedAtMs = now;
        }

        // Verifica espaço livre com margem após enfileirar para reportar aviso claro.
        var disk = GetDiskSpace(safeScope);
        SaveSnapshot();
        EmitProgress(safeScope, null, 0, 0, BuildEnqueueMessage(enqueued, alreadyReady, alreadyQueued, cloudUnavailable, rejected, disk));

        return new OfflineEnqueueResult(
            enqueued,
            alreadyReady,
            alreadyQueued,
            cloudUnavailable,
            rejected,
            BuildEnqueueMessage(enqueued, alreadyReady, alreadyQueued, cloudUnavailable, rejected, disk));
    }

    private static string BuildEnqueueMessage(
        int enqueued,
        int alreadyReady,
        int alreadyQueued,
        int cloudUnavailable,
        int rejected,
        OfflineDiskSpaceInfo disk)
    {
        var parts = new List<string>();
        if (enqueued > 0) parts.Add($"{enqueued} na fila");
        if (alreadyReady > 0) parts.Add($"{alreadyReady} já pronta(s) offline");
        if (alreadyQueued > 0) parts.Add($"{alreadyQueued} já na fila");
        if (cloudUnavailable > 0) parts.Add($"{cloudUnavailable} somente na nuvem (aguardando provedor)");
        if (rejected > 0) parts.Add($"{rejected} ignorada(s)/indisponível(is)");
        if (!disk.HasSufficientSpace && enqueued > 0)
        {
            parts.Add($"espaço insuficiente com margem (utilizável {OfflinePathGuard.FormatBytesPtBr(disk.UsableBytes)} vs {OfflinePathGuard.FormatBytesPtBr(disk.PendingRequiredBytes)})");
        }
        return parts.Count == 0 ? "Nenhuma faixa elegível para copiar." : string.Join(" · ", parts) + ".";
    }

    private static void UpsertQueueItemUnlocked(OfflineScopeStore store, OfflineQueueItem next, OfflineQueueItem? existing)
    {
        if (existing is not null)
        {
            var idx = store.Queue.IndexOf(existing);
            if (idx >= 0)
            {
                store.Queue[idx] = next;
                return;
            }
        }
        store.Queue.Add(next);
    }

    // ===== Controles da fila =====
    public void PauseQueue(string scopeKey)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            store.QueuePaused = true;
            foreach (var item in store.Queue)
            {
                if (item.Status is OfflineStatus.Pending or OfflineStatus.Copying)
                {
                    item.Status = OfflineStatus.Paused;
                    item.UpdatedAtMs = _clockMs();
                }
            }
            store.UpdatedAtMs = _clockMs();
        }
        SaveSnapshot();
        EmitProgress(safeScope, null, 0, 0, "Fila de downloads pausada.");
    }

    public void ResumeQueue(string scopeKey)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            store.QueuePaused = false;
            foreach (var item in store.Queue)
            {
                if (item.Status == OfflineStatus.Paused)
                {
                    item.Status = OfflineStatus.Pending;
                    item.ErrorMessage = null;
                    item.UpdatedAtMs = _clockMs();
                }
            }
            store.UpdatedAtMs = _clockMs();
        }
        SaveSnapshot();
        EmitProgress(safeScope, null, 0, 0, "Fila de downloads retomada.");
    }

    public bool CancelItem(string scopeKey, string itemId)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        string? tempToDelete = null;
        CancellationTokenSource? ctsToCancel = null;
        var changed = false;

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            var item = store.Queue.FirstOrDefault(q => q.ItemId == itemId);
            if (item is null) return false;
            if (item.Status == OfflineStatus.Completed) return false;

            _cancelledItemIds.Add(item.ItemId);
            if (_activeItemId == item.ItemId)
            {
                ctsToCancel = _activeItemCts;
            }
            tempToDelete = string.IsNullOrWhiteSpace(item.TempFileName) ? null : Path.Combine(scopeDir, item.TempFileName);
            item.Status = OfflineStatus.Cancelled;
            item.BytesCopied = 0;
            item.ErrorMessage = "Cancelado pelo usuário.";
            item.UpdatedAtMs = _clockMs();
            store.UpdatedAtMs = _clockMs();
            changed = true;
        }

        try { ctsToCancel?.Cancel(); } catch { }
        if (tempToDelete is not null && !IsRunning)
        {
            OfflinePathGuard.SafeDeleteManagedFile(tempToDelete, scopeDir);
        }

        if (changed)
        {
            SaveSnapshot();
            EmitProgress(safeScope, null, 0, 0, "Item cancelado e arquivo temporário removido.");
        }
        return changed;
    }

    public int CancelAllPending(string scopeKey)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var temps = new List<string>();
        CancellationTokenSource? ctsToCancel = null;
        var count = 0;

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            foreach (var item in store.Queue)
            {
                if (!OfflineStatus.IsActiveOrPending(item.Status)) continue;
                _cancelledItemIds.Add(item.ItemId);
                if (_activeItemId == item.ItemId) ctsToCancel = _activeItemCts;
                if (!string.IsNullOrWhiteSpace(item.TempFileName))
                {
                    temps.Add(Path.Combine(scopeDir, item.TempFileName));
                }
                item.Status = OfflineStatus.Cancelled;
                item.BytesCopied = 0;
                item.ErrorMessage = "Cancelado pelo usuário.";
                item.UpdatedAtMs = _clockMs();
                count++;
            }
            store.UpdatedAtMs = _clockMs();
        }

        try { ctsToCancel?.Cancel(); } catch { }
        if (!IsRunning)
        {
            foreach (var t in temps) OfflinePathGuard.SafeDeleteManagedFile(t, scopeDir);
        }
        if (count > 0)
        {
            SaveSnapshot();
            EmitProgress(safeScope, null, 0, 0, $"{count} item(ns) cancelado(s).");
        }
        return count;
    }

    public bool RetryItem(string scopeKey, string itemId)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            var item = store.Queue.FirstOrDefault(q => q.ItemId == itemId);
            if (item is null || !OfflineStatus.IsRetryable(item.Status)) return false;

            _cancelledItemIds.Remove(item.ItemId);
            store.SuppressedRecordingIds.Remove(item.RecordingId);
            item.Status = store.QueuePaused ? OfflineStatus.Paused : OfflineStatus.Pending;
            item.ErrorMessage = null;
            item.UpdatedAtMs = _clockMs();
            store.UpdatedAtMs = _clockMs();
        }
        SaveSnapshot();
        EmitProgress(safeScope, null, 0, 0, "Item recolocado na fila para nova tentativa.");
        return true;
    }

    public int RetryAllFailed(string scopeKey)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var count = 0;
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            foreach (var item in store.Queue)
            {
                if (!OfflineStatus.IsRetryable(item.Status)) continue;
                _cancelledItemIds.Remove(item.ItemId);
                store.SuppressedRecordingIds.Remove(item.RecordingId);
                item.Status = store.QueuePaused ? OfflineStatus.Paused : OfflineStatus.Pending;
                item.ErrorMessage = null;
                item.UpdatedAtMs = _clockMs();
                count++;
            }
            if (count > 0) store.UpdatedAtMs = _clockMs();
        }
        if (count > 0)
        {
            SaveSnapshot();
            EmitProgress(safeScope, null, 0, 0, $"{count} falha(s) recolocada(s) na fila.");
        }
        return count;
    }

    public int ClearFinishedQueueItems(string scopeKey)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        int removed;
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            removed = store.Queue.RemoveAll(q => q.Status is OfflineStatus.Completed or OfflineStatus.Cancelled);
            if (removed > 0) store.UpdatedAtMs = _clockMs();
        }
        if (removed > 0) SaveSnapshot();
        return removed;
    }

    // ===== Processamento atômico com SHA-256 e retomada =====
    public async Task ProcessQueueAsync(string scopeKey, CancellationToken cancellationToken = default)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            if (_runningScopeKey is not null) return;
            var store = GetOrCreateScopeUnlocked(safeScope);
            if (!store.ConsentGranted || store.QueuePaused) return;
            _runningScopeKey = safeScope;
        }

        var scopeDir = GetScopeDirectory(safeScope);
        try
        {
            while (!cancellationToken.IsCancellationRequested)
            {
                OfflineQueueItem? workItem;
                long marginBytes;
                CancellationTokenSource itemCts;
                lock (_lock)
                {
                    var store = GetOrCreateScopeUnlocked(safeScope);
                    if (!store.ConsentGranted || store.QueuePaused) break;
                    workItem = store.Queue.FirstOrDefault(q => q.Status == OfflineStatus.Pending);
                    if (workItem is null) break;

                    _cancelledItemIds.Remove(workItem.ItemId);
                    workItem.Status = OfflineStatus.Copying;
                    workItem.AttemptCount++;
                    workItem.ErrorMessage = null;
                    workItem.UpdatedAtMs = _clockMs();
                    marginBytes = store.SafetyMarginBytes;
                    itemCts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
                    _activeItemId = workItem.ItemId;
                    _activeItemCts = itemCts;
                    workItem = workItem.Clone();
                }

                SaveSnapshot();
                try
                {
                    await ProcessSingleItemAsync(safeScope, scopeDir, workItem, marginBytes, itemCts.Token)
                        .ConfigureAwait(false);
                }
                finally
                {
                    lock (_lock)
                    {
                        if (_activeItemId == workItem.ItemId)
                        {
                            _activeItemId = null;
                            _activeItemCts = null;
                        }
                    }
                    itemCts.Dispose();
                }
            }
        }
        finally
        {
            lock (_lock)
            {
                _runningScopeKey = null;
                _activeItemId = null;
                _activeItemCts = null;
            }
            SaveSnapshot();
            EmitProgress(safeScope, null, 0, 0, "Fila de downloads atualizada.");
        }
    }

    private async Task ProcessSingleItemAsync(
        string safeScope,
        string scopeDir,
        OfflineQueueItem item,
        long marginBytes,
        CancellationToken ct)
    {
        if (!OfflinePathGuard.IsLocalPathAllowed(item.SourcePath) ||
            !OfflinePathGuard.IsAllowedAudioExtension(item.SourcePath))
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed, "Caminho inválido ou formato não suportado.");
            return;
        }

        // 1. Checar cloud-only antes de qualquer abertura de stream.
        if (IsCloudOnlyPath(item.SourcePath))
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.CloudUnavailable,
                "Arquivo somente na nuvem. Disponibilize-o no provedor antes de copiar.");
            return;
        }

        if (!File.Exists(item.SourcePath))
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                "Arquivo original não encontrado ou unidade desconectada.");
            return;
        }

        FileInfo srcInfo;
        try
        {
            srcInfo = new FileInfo(item.SourcePath);
        }
        catch (Exception ex)
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                $"Não foi possível ler metadados do original: {ex.Message}");
            return;
        }

        if (srcInfo.Length <= 0 || srcInfo.Length > OfflineLimits.MaxManagedAudioBytes)
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                "Tamanho de arquivo fora do limite suportado para cópia local.");
            return;
        }

        // 2. Medir espaço livre com margem de segurança antes da cópia.
        Directory.CreateDirectory(scopeDir);
        var tempFileName = string.IsNullOrWhiteSpace(item.TempFileName)
            ? $"{OfflinePathGuard.MakeSafeManagedFileName(item.RecordingId, item.SourcePath)}.part"
            : item.TempFileName;
        var tempPath = Path.Combine(scopeDir, tempFileName);
        var finalFileName = OfflinePathGuard.MakeSafeManagedFileName(item.RecordingId, item.SourcePath);
        var finalPath = Path.Combine(scopeDir, finalFileName);

        if (!OfflinePathGuard.IsStrictlyInsideRoot(tempPath, scopeDir) ||
            !OfflinePathGuard.IsStrictlyInsideRoot(finalPath, scopeDir))
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                "Destino da cópia gerenciada inválido.");
            return;
        }

        long existingPartialBytes = 0;
        var sourceChanged = item.SourceSizeBytes > 0 &&
                            (item.SourceSizeBytes != srcInfo.Length ||
                             (item.SourceLastWriteTicks > 0 && item.SourceLastWriteTicks != srcInfo.LastWriteTimeUtc.Ticks));

        if (!sourceChanged && File.Exists(tempPath) && !OfflinePathGuard.IsReparsePoint(tempPath))
        {
            try
            {
                var pLen = new FileInfo(tempPath).Length;
                if (pLen > 0 && pLen < srcInfo.Length)
                {
                    existingPartialBytes = pLen;
                }
            }
            catch
            {
                existingPartialBytes = 0;
            }
        }

        var remainingBytes = Math.Max(0L, srcInfo.Length - existingPartialBytes);
        var freeBytes = Math.Max(0L, _diskSpace.GetFreeBytes(scopeDir));
        var usableBytes = Math.Max(0L, freeBytes - marginBytes);
        if (usableBytes < remainingBytes)
        {
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                $"Espaço insuficiente mantendo margem de {OfflinePathGuard.FormatBytesPtBr(marginBytes)}. " +
                $"Livre utilizável: {OfflinePathGuard.FormatBytesPtBr(usableBytes)}; necessário: {OfflinePathGuard.FormatBytesPtBr(remainingBytes)}.");
            return;
        }

        // Atualiza tamanho/mtime reais no item antes de copiar.
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            var live = store.Queue.FirstOrDefault(q => q.ItemId == item.ItemId);
            if (live is not null)
            {
                live.SourceSizeBytes = srcInfo.Length;
                live.SourceLastWriteTicks = srcInfo.LastWriteTimeUtc.Ticks;
                live.TempFileName = tempFileName;
                live.BytesCopied = existingPartialBytes;
            }
        }

        // 3. Cópia em blocos com SHA-256 incremental e suporte a pausa/cancelamento/retomada.
        var buffer = new byte[_copyChunkBytes];
        long totalCopied = existingPartialBytes;
        string computedSha256;

        try
        {
            using var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);

            if (existingPartialBytes > 0)
            {
                // Reaproveita prefixo existente no .part, validando o hash do prefixo contra o início do arquivo original.
                using var checkPart = new FileStream(tempPath, FileMode.Open, FileAccess.Read, FileShare.Read);
                using var checkSrc = new FileStream(item.SourcePath, FileMode.Open, FileAccess.Read, FileShare.Read);
                var srcBuf = new byte[_copyChunkBytes];
                long remainingCheck = existingPartialBytes;
                while (remainingCheck > 0)
                {
                    if (ShouldPauseOrCancel(safeScope, item.ItemId, out var pauseRequested))
                    {
                        HandlePauseOrCancel(safeScope, scopeDir, item.ItemId, tempPath, totalCopied, pauseRequested);
                        return;
                    }
                    ct.ThrowIfCancellationRequested();

                    var toRead = (int)Math.Min(buffer.Length, remainingCheck);
                    var readPart = await checkPart.ReadAsync(buffer.AsMemory(0, toRead), ct).ConfigureAwait(false);
                    var readSrc = await checkSrc.ReadAsync(srcBuf.AsMemory(0, toRead), ct).ConfigureAwait(false);
                    if (readPart != readSrc || readPart == 0 || !buffer.AsSpan(0, readPart).SequenceEqual(srcBuf.AsSpan(0, readSrc)))
                    {
                        existingPartialBytes = 0;
                        totalCopied = 0;
                        break;
                    }
                    hasher.AppendData(buffer, 0, readPart);
                    remainingCheck -= readPart;
                }
            }

            if (existingPartialBytes == 0)
            {
                hasher.GetHashAndReset(); // limpa qualquer hash parcial anterior caso prefixo tenha divergido
            }

            var fileMode = existingPartialBytes > 0 ? FileMode.Open : FileMode.Create;
            using (var srcStream = new FileStream(item.SourcePath, FileMode.Open, FileAccess.Read, FileShare.Read))
            using (var dstStream = new FileStream(tempPath, fileMode, FileAccess.Write, FileShare.None))
            {
                if (existingPartialBytes > 0)
                {
                    srcStream.Position = existingPartialBytes;
                    dstStream.Position = existingPartialBytes;
                }

                EmitProgress(safeScope, item, totalCopied, srcInfo.Length,
                    existingPartialBytes > 0 ? $"Continuando \"{item.Title}\"..." : $"Copiando \"{item.Title}\"...");

                int bytesRead;
                var lastEmit = _clockMs();
                while ((bytesRead = await srcStream.ReadAsync(buffer.AsMemory(0, buffer.Length), ct).ConfigureAwait(false)) > 0)
                {
                    if (ShouldPauseOrCancel(safeScope, item.ItemId, out var pauseRequested))
                    {
                        await dstStream.FlushAsync(CancellationToken.None).ConfigureAwait(false);
                        dstStream.Close();
                        HandlePauseOrCancel(safeScope, scopeDir, item.ItemId, tempPath, totalCopied, pauseRequested);
                        return;
                    }

                    await dstStream.WriteAsync(buffer.AsMemory(0, bytesRead), ct).ConfigureAwait(false);
                    hasher.AppendData(buffer, 0, bytesRead);
                    totalCopied += bytesRead;

                    var now = _clockMs();
                    if (now - lastEmit >= 120 || totalCopied == srcInfo.Length)
                    {
                        lastEmit = now;
                        UpdateItemProgress(safeScope, item.ItemId, totalCopied);
                        EmitProgress(safeScope, item, totalCopied, srcInfo.Length,
                            $"Copiando \"{item.Title}\" ({OfflinePathGuard.FormatBytesPtBr(totalCopied)} / {OfflinePathGuard.FormatBytesPtBr(srcInfo.Length)})...");
                    }
                }

                await dstStream.FlushAsync(ct).ConfigureAwait(false);
                dstStream.Flush(flushToDisk: true);
            }

            computedSha256 = Convert.ToHexString(hasher.GetHashAndReset()).ToLowerInvariant();

            // 4. Verificação de integridade pós-cópia (tamanho + SHA-256 do arquivo temporário).
            var writtenLen = new FileInfo(tempPath).Length;
            if (writtenLen != srcInfo.Length)
            {
                OfflinePathGuard.SafeDeleteManagedFile(tempPath, scopeDir);
                MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                    $"Falha de integridade: tamanho copiado ({writtenLen}) difere do original ({srcInfo.Length}).");
                return;
            }

            var verifiedHash = ComputeFileSha256(tempPath);
            if (!string.Equals(verifiedHash, computedSha256, StringComparison.OrdinalIgnoreCase))
            {
                OfflinePathGuard.SafeDeleteManagedFile(tempPath, scopeDir);
                MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                    "Falha de integridade: soma SHA-256 da cópia temporária não confere.");
                return;
            }

            // Checar novamente cancelamento imediatamente antes do commit atômico.
            if (ShouldPauseOrCancel(safeScope, item.ItemId, out var finalPause))
            {
                HandlePauseOrCancel(safeScope, scopeDir, item.ItemId, tempPath, totalCopied, finalPause);
                return;
            }

            // 5. Commit atômico.
            File.Move(tempPath, finalPath, overwrite: true);

            // 6. Cópia atômica opcional de letra sincronizada .lrc local.
            string? relativeLrc = null;
            if (!string.IsNullOrWhiteSpace(item.SourceLyricsPath) &&
                OfflinePathGuard.IsLocalPathAllowed(item.SourceLyricsPath) &&
                File.Exists(item.SourceLyricsPath) &&
                !IsCloudOnlyPath(item.SourceLyricsPath))
            {
                try
                {
                    var lrcInfo = new FileInfo(item.SourceLyricsPath);
                    if (lrcInfo.Length > 0 && lrcInfo.Length <= OfflineLimits.MaxLyricsBytes)
                    {
                        var lrcFinalName = Path.ChangeExtension(finalFileName, ".lrc");
                        var lrcTempPath = Path.Combine(scopeDir, lrcFinalName + ".part");
                        var lrcFinalPath = Path.Combine(scopeDir, lrcFinalName);
                        if (OfflinePathGuard.IsStrictlyInsideRoot(lrcTempPath, scopeDir) &&
                            OfflinePathGuard.IsStrictlyInsideRoot(lrcFinalPath, scopeDir))
                        {
                            File.Copy(item.SourceLyricsPath, lrcTempPath, overwrite: true);
                            File.Move(lrcTempPath, lrcFinalPath, overwrite: true);
                            relativeLrc = lrcFinalName;
                        }
                    }
                }
                catch
                {
                    // Letra é opcional; nunca invalida a cópia de áudio já verificada.
                }
            }

            // 7. Registra cópia concluída.
            var finishedAt = _clockMs();
            lock (_lock)
            {
                var store = GetOrCreateScopeUnlocked(safeScope);
                store.Copies[item.RecordingId] = new OfflineCopyRecord
                {
                    RecordingId = item.RecordingId,
                    Title = item.Title,
                    Artist = item.Artist,
                    Album = item.Album,
                    Folder = item.Folder,
                    DurationMs = item.DurationMs,
                    SourceKind = item.SourceKind,
                    SourceRefId = item.SourceRefId,
                    HasLyrics = relativeLrc is not null || item.HasLyrics,
                    RelativeCopyPath = finalFileName,
                    RelativeLyricsPath = relativeLrc,
                    SizeBytes = writtenLen,
                    Sha256 = verifiedHash,
                    OriginalSizeBytes = srcInfo.Length,
                    OriginalLastWriteTicks = srcInfo.LastWriteTimeUtc.Ticks,
                    CreatedAtMs = finishedAt,
                    LastVerifiedAtMs = finishedAt,
                    IntegrityOk = true,
                    LastError = null,
                };
                store.SuppressedRecordingIds.Remove(item.RecordingId);

                var live = store.Queue.FirstOrDefault(q => q.ItemId == item.ItemId);
                if (live is not null)
                {
                    live.BytesCopied = writtenLen;
                    live.Status = OfflineStatus.Completed;
                    live.ErrorMessage = null;
                    live.UpdatedAtMs = finishedAt;
                }
                store.UpdatedAtMs = finishedAt;
            }
            SaveSnapshot();
            EmitProgress(safeScope, item, writtenLen, writtenLen, $"Pronto offline: \"{item.Title}\".");
        }
        catch (OperationCanceledException)
        {
            var isCancelled = false;
            lock (_lock) isCancelled = _cancelledItemIds.Contains(item.ItemId);
            if (isCancelled)
            {
                OfflinePathGuard.SafeDeleteManagedFile(tempPath, scopeDir);
                MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Cancelled, "Cancelado pelo usuário.");
            }
            else
            {
                // Pausa ou encerramento do app: preserva .part para retomar com integridade.
                UpdateItemProgress(safeScope, item.ItemId, totalCopied);
                MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Paused, "Pausado — pronto para continuar.");
            }
        }
        catch (Exception ex)
        {
            OfflinePathGuard.SafeDeleteManagedFile(tempPath, scopeDir);
            MarkItemOutcome(safeScope, item.ItemId, OfflineStatus.Failed,
                $"Erro ao copiar arquivo local: {ex.Message}");
        }
    }

    private bool ShouldPauseOrCancel(string safeScope, string itemId, out bool pauseRequested)
    {
        lock (_lock)
        {
            if (_cancelledItemIds.Contains(itemId))
            {
                pauseRequested = false;
                return true;
            }
            var store = GetOrCreateScopeUnlocked(safeScope);
            if (store.QueuePaused || !store.ConsentGranted)
            {
                pauseRequested = true;
                return true;
            }
        }
        pauseRequested = false;
        return false;
    }

    private void HandlePauseOrCancel(
        string safeScope,
        string scopeDir,
        string itemId,
        string tempPath,
        long bytesCopied,
        bool pauseRequested)
    {
        if (pauseRequested)
        {
            UpdateItemProgress(safeScope, itemId, bytesCopied);
            MarkItemOutcome(safeScope, itemId, OfflineStatus.Paused, "Pausado pelo usuário.");
        }
        else
        {
            OfflinePathGuard.SafeDeleteManagedFile(tempPath, scopeDir);
            MarkItemOutcome(safeScope, itemId, OfflineStatus.Cancelled, "Cancelado pelo usuário.");
        }
    }

    private void UpdateItemProgress(string safeScope, string itemId, long bytesCopied)
    {
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            var live = store.Queue.FirstOrDefault(q => q.ItemId == itemId);
            if (live is not null)
            {
                live.BytesCopied = bytesCopied;
                live.UpdatedAtMs = _clockMs();
            }
        }
    }

    private void MarkItemOutcome(string safeScope, string itemId, string status, string? errorMessage)
    {
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            var live = store.Queue.FirstOrDefault(q => q.ItemId == itemId);
            if (live is not null)
            {
                live.Status = status;
                live.ErrorMessage = errorMessage;
                if (status is OfflineStatus.Cancelled or OfflineStatus.Failed or OfflineStatus.CloudUnavailable)
                {
                    if (status == OfflineStatus.Cancelled) live.BytesCopied = 0;
                }
                live.UpdatedAtMs = _clockMs();
            }
            store.UpdatedAtMs = _clockMs();
        }
        SaveSnapshot();
    }

    public static string ComputeFileSha256(string filePath)
    {
        using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read);
        var hash = SHA256.HashData(fs);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    // ===== Playlists importadas "Sempre offline" + auto-atualização sem loops =====
    public bool IsPlaylistAlwaysOffline(string scopeKey, string playlistId)
    {
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(scopeKey);
            return store.AlwaysOfflinePlaylistIds.Contains(playlistId, StringComparer.Ordinal);
        }
    }

    public IReadOnlyList<string> GetAlwaysOfflinePlaylistIds(string scopeKey)
    {
        lock (_lock)
        {
            return [.. GetOrCreateScopeUnlocked(scopeKey).AlwaysOfflinePlaylistIds];
        }
    }

    public void SetPlaylistAlwaysOffline(string scopeKey, string playlistId, bool enabled, bool clearSuppressedOnEnable = false, IEnumerable<string>? recordingIdsInPlaylist = null)
    {
        if (string.IsNullOrWhiteSpace(playlistId)) return;
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            store.AlwaysOfflinePlaylistIds.RemoveAll(id => string.Equals(id, playlistId, StringComparison.Ordinal));
            if (enabled)
            {
                store.AlwaysOfflinePlaylistIds.Add(playlistId);
                if (clearSuppressedOnEnable && recordingIdsInPlaylist is not null)
                {
                    foreach (var recId in recordingIdsInPlaylist)
                    {
                        store.SuppressedRecordingIds.Remove(recId);
                    }
                }
            }
            store.UpdatedAtMs = _clockMs();
            _lastReconcileSignatures.Remove(safeScope);
        }
        SaveSnapshot();
    }

    public void InvalidateReconcileCache(string? scopeKey = null)
    {
        lock (_lock)
        {
            if (scopeKey is null) _lastReconcileSignatures.Clear();
            else _lastReconcileSignatures.Remove(OfflinePathGuard.SanitizeScopeKey(scopeKey));
        }
    }

    /// <summary>
    /// Reconcilia playlists marcadas como "Sempre offline" contra a biblioteca atual sem loops:
    /// - Usa assinatura determinística do plano e guarda de reentrância.
    /// - Nunca re-enfileira itens já prontos, em fila, falhos (aguarda "Repetir falhas") ou removidos explicitamente pelo usuário.
    /// - Nunca abre arquivos cloud-only.
    /// </summary>
    public OfflineReconcileResult ReconcileAlwaysOffline(
        string scopeKey,
        IReadOnlyList<ImportedPlaylist> playlists,
        IReadOnlyList<LocalTrack> library)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            if (!_reconcilingScopes.Add(safeScope))
            {
                return new OfflineReconcileResult(0, 0, 0, 0, false, "Atualização já em andamento.");
            }
        }

        try
        {
            List<string> alwaysIds;
            bool consent;
            HashSet<string> suppressed;
            HashSet<string> readyIds;
            Dictionary<string, string> queueStatuses;

            var scopeDir = GetScopeDirectory(safeScope);
            lock (_lock)
            {
                var store = GetOrCreateScopeUnlocked(safeScope);
                alwaysIds = [.. store.AlwaysOfflinePlaylistIds];
                consent = store.ConsentGranted;
                suppressed = new HashSet<string>(store.SuppressedRecordingIds, StringComparer.Ordinal);
                readyIds = new HashSet<string>(
                    store.Copies.Where(kv => IsCopyFileValidUnlocked(scopeDir, kv.Value, out _)).Select(kv => kv.Key),
                    StringComparer.Ordinal);
                queueStatuses = new Dictionary<string, string>(StringComparer.Ordinal);
                foreach (var q in store.Queue)
                {
                    if (!string.IsNullOrWhiteSpace(q.RecordingId))
                    {
                        queueStatuses[q.RecordingId] = q.Status;
                    }
                }
            }

            if (alwaysIds.Count == 0)
            {
                return new OfflineReconcileResult(0, 0, 0, 0, false, "Nenhuma playlist marcada como Sempre offline.");
            }

            // Remove referências a playlists excluídas para manter o manifesto limpo.
            var existingIds = new HashSet<string>(playlists.Select(p => p.Id), StringComparer.Ordinal);
            var activeAlwaysPlaylists = playlists.Where(p => alwaysIds.Contains(p.Id, StringComparer.Ordinal)).ToList();

            var matcher = new ImportMatcher(library);
            var sigBuilder = new StringBuilder();
            sigBuilder.Append(consent ? "1|" : "0|");
            foreach (var plId in alwaysIds.OrderBy(x => x, StringComparer.Ordinal))
            {
                if (!existingIds.Contains(plId)) continue;
                sigBuilder.Append(plId).Append(':');
            }

            var eligibleByRec = new Dictionary<string, (LocalTrack Track, string PlaylistId)>(StringComparer.Ordinal);
            var cloudByRec = new Dictionary<string, (LocalTrack Track, string PlaylistId)>(StringComparer.Ordinal);
            var skippedSuppressed = 0;

            foreach (var pl in activeAlwaysPlaylists)
            {
                var matches = matcher.MatchAll(pl);
                sigBuilder.Append('[').Append(pl.Id);
                for (var i = 0; i < matches.Count; i++)
                {
                    var m = matches[i];
                    var t = m.Track ?? FindCloudPlaceholderForEntry(pl.Entries[i], library);
                    if (t is null)
                    {
                        sigBuilder.Append("|x");
                        continue;
                    }
                    var isCloud = string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase)
                        || (!t.IsOfflineOnlyEntry && !string.IsNullOrWhiteSpace(t.FilePath) && File.Exists(t.FilePath) && IsCloudOnlyPath(t.FilePath));
                    sigBuilder.Append('|').Append(t.RecordingId).Append(':').Append(isCloud ? 'c' : (t.Available ? 'a' : 'u'));

                    if (readyIds.Contains(t.RecordingId)) continue;
                    if (suppressed.Contains(t.RecordingId))
                    {
                        skippedSuppressed++;
                        continue;
                    }

                    if (queueStatuses.TryGetValue(t.RecordingId, out var qStatus))
                    {
                        // Não entra em loop em falhas, itens ativos ou já marcados cloud_unavailable sem mudança.
                        if (OfflineStatus.IsActiveOrPending(qStatus) || qStatus == OfflineStatus.Failed) continue;
                        if (isCloud && qStatus == OfflineStatus.CloudUnavailable) continue;
                        if (qStatus == OfflineStatus.Cancelled) continue;
                    }

                    if (isCloud)
                    {
                        cloudByRec.TryAdd(t.RecordingId, (t, pl.Id));
                    }
                    else if (t.Available && !t.IsOfflineOnlyEntry && OfflinePathGuard.IsLocalPathAllowed(t.FilePath))
                    {
                        eligibleByRec.TryAdd(t.RecordingId, (t, pl.Id));
                    }
                }
                sigBuilder.Append(']');
            }

            var signature = ReplayScope.HashShort(sigBuilder.ToString());
            lock (_lock)
            {
                if (_lastReconcileSignatures.TryGetValue(safeScope, out var prev) &&
                    string.Equals(prev, signature, StringComparison.Ordinal) &&
                    eligibleByRec.Count == 0 &&
                    cloudByRec.Count == 0)
                {
                    return new OfflineReconcileResult(0, 0, skippedSuppressed, 0, false, "Playlists Sempre offline já sincronizadas.");
                }
                if (_lastReconcileSignatures.TryGetValue(safeScope, out var prevSame) &&
                    string.Equals(prevSame, signature, StringComparison.Ordinal))
                {
                    return new OfflineReconcileResult(0, cloudByRec.Count, skippedSuppressed, consent ? 0 : eligibleByRec.Count, false, "Sem mudanças na biblioteca.");
                }
                _lastReconcileSignatures[safeScope] = signature;
            }

            if (!consent)
            {
                return new OfflineReconcileResult(
                    0,
                    cloudByRec.Count,
                    skippedSuppressed,
                    eligibleByRec.Count,
                    false,
                    eligibleByRec.Count > 0
                        ? $"Consentimento necessário para copiar {eligibleByRec.Count} faixa(s) de playlists Sempre offline."
                        : "Playlists Sempre offline aguardando consentimento.");
            }

            var totalEnqueued = 0;
            var totalCloud = 0;

            foreach (var grp in eligibleByRec.Values.GroupBy(x => x.PlaylistId, StringComparer.Ordinal))
            {
                var res = EnqueueTracks(safeScope, grp.Select(x => x.Track), grp.Key, ignoreSuppressed: false);
                totalEnqueued += res.EnqueuedCount;
                totalCloud += res.CloudUnavailableCount;
            }
            foreach (var grp in cloudByRec.Values.GroupBy(x => x.PlaylistId, StringComparer.Ordinal))
            {
                var res = EnqueueTracks(safeScope, grp.Select(x => x.Track), grp.Key, ignoreSuppressed: false);
                totalCloud += res.CloudUnavailableCount;
            }

            var changed = totalEnqueued > 0 || totalCloud > 0;
            return new OfflineReconcileResult(
                totalEnqueued,
                totalCloud,
                skippedSuppressed,
                0,
                changed,
                changed
                    ? $"Atualização automática: {totalEnqueued} adicionada(s) à fila, {totalCloud} somente na nuvem."
                    : "Playlists Sempre offline já estão atualizadas.");
        }
        finally
        {
            lock (_lock) _reconcilingScopes.Remove(safeScope);
        }
    }

    // ===== Resolução de reprodução, verificação e resumo real =====
    public bool HasValidCopy(string scopeKey, string recordingId) =>
        TryResolvePlayableCopyPath(scopeKey, recordingId) is not null;

    public string? TryResolvePlayableCopyPath(string scopeKey, string recordingId)
    {
        if (string.IsNullOrWhiteSpace(recordingId)) return null;
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            if (!store.Copies.TryGetValue(recordingId, out var rec)) return null;
            return IsCopyFileValidUnlocked(scopeDir, rec, out var fullPath) ? fullPath : null;
        }
    }

    private bool IsCopyFileValidUnlocked(string scopeDir, OfflineCopyRecord rec, out string fullPath)
    {
        fullPath = string.Empty;
        if (!rec.IntegrityOk || string.IsNullOrWhiteSpace(rec.RelativeCopyPath)) return false;
        var candidate = Path.Combine(scopeDir, rec.RelativeCopyPath);
        if (!OfflinePathGuard.IsStrictlyInsideRoot(candidate, scopeDir)) return false;
        try
        {
            if (!File.Exists(candidate)) return false;
            if (OfflinePathGuard.IsReparsePoint(candidate)) return false;
            if (TrackSourceClassifier.IsCloudOnly(_getAttributes(candidate))) return false;
            var fi = new FileInfo(candidate);
            if (rec.SizeBytes > 0 && fi.Length != rec.SizeBytes) return false;
            fullPath = candidate;
            return true;
        }
        catch
        {
            return false;
        }
    }

    public List<LocalTrack> BuildOfflineFallbackTracks(string scopeKey, IReadOnlySet<string> existingRecordingIds)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var result = new List<LocalTrack>();
        var items = new List<(OfflineCopyRecord Rec, string AudioPath, string? LrcPath)>();

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            foreach (var rec in store.Copies.Values)
            {
                if (existingRecordingIds.Contains(rec.RecordingId)) continue;
                if (!IsCopyFileValidUnlocked(scopeDir, rec, out var audioPath)) continue;
                string? lrcPath = null;
                if (!string.IsNullOrWhiteSpace(rec.RelativeLyricsPath))
                {
                    var cand = Path.Combine(scopeDir, rec.RelativeLyricsPath);
                    if (OfflinePathGuard.IsStrictlyInsideRoot(cand, scopeDir) && File.Exists(cand) && !OfflinePathGuard.IsReparsePoint(cand))
                    {
                        lrcPath = cand;
                    }
                }
                items.Add((rec, audioPath, lrcPath));
            }
        }

        foreach (var (rec, audioPath, lrcPath) in items)
        {
            var lyrics = new List<LyricLine>();
            if (lrcPath is not null)
            {
                try
                {
                    if (!IsCloudOnlyPath(lrcPath))
                    {
                        lyrics = TextLogic.ParseLyrics(File.ReadAllText(lrcPath, Encoding.UTF8));
                    }
                }
                catch
                {
                    lyrics = [];
                }
            }

            result.Add(new LocalTrack
            {
                RecordingId = rec.RecordingId,
                SourceRefId = string.IsNullOrWhiteSpace(rec.SourceRefId) ? $"win-offline:{rec.RecordingId}" : rec.SourceRefId,
                Title = rec.Title,
                Artist = rec.Artist,
                Album = rec.Album,
                Folder = rec.Folder,
                DurationMs = rec.DurationMs,
                HasLyrics = lyrics.Count > 0 || rec.HasLyrics,
                Available = true,
                SourceKind = rec.SourceKind,
                AvailabilityStatus = "offline_copy",
                FilePath = audioPath,
                OfflineCopyPath = audioPath,
                HasOfflineCopy = true,
                IsOfflineOnlyEntry = true,
                Lyrics = lyrics,
            });
        }

        return result;
    }

    public OfflineVerifyResult VerifyCopies(string scopeKey, bool verifyHashes = false)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var snapshot = new List<OfflineCopyRecord>();
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            snapshot.AddRange(store.Copies.Values);
        }

        int valid = 0, missing = 0, corrupt = 0, cloudBlocked = 0;
        var now = _clockMs();
        var updates = new List<(string RecId, bool Ok, string? Error)>();

        foreach (var rec in snapshot)
        {
            var candidate = string.IsNullOrWhiteSpace(rec.RelativeCopyPath)
                ? string.Empty
                : Path.Combine(scopeDir, rec.RelativeCopyPath);

            if (!OfflinePathGuard.IsStrictlyInsideRoot(candidate, scopeDir) || !File.Exists(candidate))
            {
                missing++;
                updates.Add((rec.RecordingId, false, "Arquivo da cópia offline não encontrado no diretório gerenciado."));
                continue;
            }
            if (IsCloudOnlyPath(candidate))
            {
                cloudBlocked++;
                updates.Add((rec.RecordingId, false, "Cópia gerenciada marcada como somente na nuvem pelo sistema."));
                continue;
            }

            try
            {
                var fi = new FileInfo(candidate);
                if (rec.SizeBytes > 0 && fi.Length != rec.SizeBytes)
                {
                    corrupt++;
                    updates.Add((rec.RecordingId, false, $"Tamanho divergente ({fi.Length} vs {rec.SizeBytes} bytes)."));
                    continue;
                }
                if (verifyHashes && !string.IsNullOrWhiteSpace(rec.Sha256))
                {
                    var actualHash = ComputeFileSha256(candidate);
                    if (!string.Equals(actualHash, rec.Sha256, StringComparison.OrdinalIgnoreCase))
                    {
                        corrupt++;
                        updates.Add((rec.RecordingId, false, "Soma SHA-256 divergente — cópia possivelmente corrompida."));
                        continue;
                    }
                }
                valid++;
                updates.Add((rec.RecordingId, true, null));
            }
            catch (Exception ex)
            {
                corrupt++;
                updates.Add((rec.RecordingId, false, $"Erro ao verificar cópia: {ex.Message}"));
            }
        }

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            foreach (var (recId, ok, err) in updates)
            {
                if (store.Copies.TryGetValue(recId, out var live))
                {
                    live.IntegrityOk = ok;
                    live.LastError = err;
                    live.LastVerifiedAtMs = now;
                }
            }
            store.UpdatedAtMs = now;
        }
        SaveSnapshot();

        return new OfflineVerifyResult(snapshot.Count, valid, missing, corrupt, cloudBlocked);
    }

    public List<OfflineQueueItem> ListQueueItems(string scopeKey)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        lock (_lock)
        {
            return GetOrCreateScopeUnlocked(safeScope).Queue.Select(q => q.Clone()).ToList();
        }
    }

    public List<OfflineCopyView> ListCopies(string scopeKey, IReadOnlyDictionary<string, LocalTrack> libraryById)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var views = new List<OfflineCopyView>();
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            foreach (var rec in store.Copies.Values.OrderBy(r => r.Title, StringComparer.OrdinalIgnoreCase))
            {
                var candidate = string.IsNullOrWhiteSpace(rec.RelativeCopyPath)
                    ? string.Empty
                    : Path.Combine(scopeDir, rec.RelativeCopyPath);
                var exists = OfflinePathGuard.IsStrictlyInsideRoot(candidate, scopeDir) && File.Exists(candidate);
                var playable = IsCopyFileValidUnlocked(scopeDir, rec, out var validPath);
                var origAccessible = false;
                if (libraryById.TryGetValue(rec.RecordingId, out var t) && !t.IsOfflineOnlyEntry && !string.IsNullOrWhiteSpace(t.FilePath))
                {
                    try
                    {
                        origAccessible = File.Exists(t.FilePath) && !IsCloudOnlyPath(t.FilePath);
                    }
                    catch
                    {
                        origAccessible = false;
                    }
                }
                views.Add(new OfflineCopyView(rec, playable ? validPath : candidate, exists, origAccessible, playable));
            }
        }
        return views;
    }

    public OfflineAvailabilitySummary BuildSummary(
        string scopeKey,
        IReadOnlyList<LocalTrack> library)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var byId = new Dictionary<string, LocalTrack>(StringComparer.Ordinal);
        foreach (var t in library)
        {
            if (!string.IsNullOrWhiteSpace(t.RecordingId)) byId[t.RecordingId] = t;
        }
        var copies = ListCopies(safeScope, byId);
        var disk = GetDiskSpace(safeScope);

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            var ready = copies.Count(c => c.Playable);
            var managedBytes = copies.Where(c => c.FileExists).Sum(c => Math.Max(0L, c.Record.SizeBytes));
            var sourceMissingPlayable = copies.Count(c => c.Playable && !c.OriginalAccessible);
            var corruptOrMissing = copies.Count(c => !c.Playable);

            return new OfflineAvailabilitySummary(
                ScopeKey: safeScope,
                ConsentGranted: store.ConsentGranted,
                QueuePaused: store.QueuePaused,
                IsCopying: _runningScopeKey == safeScope,
                OfflineReadyCount: ready,
                ManagedBytes: managedBytes,
                SourceMissingButPlayableCount: sourceMissingPlayable,
                CorruptOrMissingCopiesCount: corruptOrMissing,
                PendingCount: store.Queue.Count(q => q.Status == OfflineStatus.Pending),
                CopyingCount: store.Queue.Count(q => q.Status == OfflineStatus.Copying),
                PausedCount: store.Queue.Count(q => q.Status == OfflineStatus.Paused),
                FailedCount: store.Queue.Count(q => q.Status == OfflineStatus.Failed),
                CancelledCount: store.Queue.Count(q => q.Status == OfflineStatus.Cancelled),
                CloudUnavailableCount: store.Queue.Count(q => q.Status == OfflineStatus.CloudUnavailable),
                AlwaysOfflinePlaylistCount: store.AlwaysOfflinePlaylistIds.Count,
                Disk: disk);
        }
    }

    public List<OfflinePlaylistStatus> BuildPlaylistStatuses(
        string scopeKey,
        IReadOnlyList<LocalTrack> library,
        IReadOnlyList<ImportedPlaylist> importedPlaylists)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var matcher = new ImportMatcher(library);
        var statuses = new List<OfflinePlaylistStatus>();

        HashSet<string> alwaysIds;
        HashSet<string> readyIds;
        Dictionary<string, string> queueStatuses;
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            alwaysIds = new HashSet<string>(store.AlwaysOfflinePlaylistIds, StringComparer.Ordinal);
            readyIds = new HashSet<string>(
                store.Copies.Where(kv => IsCopyFileValidUnlocked(scopeDir, kv.Value, out _)).Select(kv => kv.Key),
                StringComparer.Ordinal);
            queueStatuses = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (var q in store.Queue)
            {
                if (!string.IsNullOrWhiteSpace(q.RecordingId))
                {
                    queueStatuses[q.RecordingId] = q.Status;
                }
            }
        }

        foreach (var pl in importedPlaylists)
        {
            var matches = matcher.MatchAll(pl);
            var uniqueMatched = new HashSet<string>(StringComparer.Ordinal);
            var cloudOnlyMatched = new HashSet<string>(StringComparer.Ordinal);
            var unmatched = 0;

            for (var i = 0; i < matches.Count; i++)
            {
                var m = matches[i];
                if (m.Track is not null)
                {
                    uniqueMatched.Add(m.Track.RecordingId);
                }
                else
                {
                    var cloudMatch = FindCloudPlaceholderForEntry(pl.Entries[i], library);
                    if (cloudMatch is not null)
                    {
                        cloudOnlyMatched.Add(cloudMatch.RecordingId);
                    }
                    else
                    {
                        unmatched++;
                    }
                }
            }

            var ready = 0;
            var pending = 0;
            var failed = 0;
            var cloud = cloudOnlyMatched.Count;
            foreach (var recId in uniqueMatched)
            {
                if (readyIds.Contains(recId))
                {
                    ready++;
                    continue;
                }
                if (queueStatuses.TryGetValue(recId, out var qSt))
                {
                    if (OfflineStatus.IsActiveOrPending(qSt)) pending++;
                    else if (qSt == OfflineStatus.CloudUnavailable) cloud++;
                    else if (qSt is OfflineStatus.Failed or OfflineStatus.Cancelled) failed++;
                }
            }

            statuses.Add(new OfflinePlaylistStatus(
                PlaylistId: pl.Id,
                PlaylistName: pl.Name,
                AlwaysOffline: alwaysIds.Contains(pl.Id),
                TotalOccurrences: pl.Entries.Count,
                UniqueMatchedTracks: uniqueMatched.Count,
                ReadyOffline: ready,
                PendingOrActive: pending,
                FailedOrCancelled: failed,
                CloudUnavailable: cloud,
                UnmatchedOrDoubt: unmatched));
        }

        return statuses;
    }

    private static LocalTrack? FindCloudPlaceholderForEntry(ImportEntry entry, IReadOnlyList<LocalTrack> library)
    {
        var cloudTracks = library.Where(t =>
            string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase)).ToList();
        if (cloudTracks.Count == 0) return null;

        if (entry.Choice is not null && !string.IsNullOrWhiteSpace(entry.Choice.SongId))
        {
            var byChoice = cloudTracks.FirstOrDefault(t =>
                string.Equals(t.RecordingId, entry.Choice.SongId, StringComparison.Ordinal));
            if (byChoice is not null) return byChoice;
        }

        var foldedTitle = TextLogic.Folded(entry.Track.Title);
        var foldedArtist = TextLogic.Folded(entry.Track.Artist);
        if (string.IsNullOrEmpty(foldedTitle)) return null;

        var candidates = cloudTracks.Where(t =>
            TextLogic.Folded(t.Title) == foldedTitle &&
            (string.IsNullOrEmpty(foldedArtist) || TextLogic.Folded(t.Artist) == foldedArtist)).ToList();
        return candidates.Count == 1 ? candidates[0] : null;
    }

    // ===== Remoção explícita (somente cópias gerenciadas) =====
    public OfflineRemoveResult RemoveManagedCopy(string scopeKey, string recordingId, bool suppressForAutoUpdate = true)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        string? audioToDelete = null;
        string? lrcToDelete = null;
        string? tempToDelete = null;
        long freed = 0;

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            if (!store.Copies.TryGetValue(recordingId, out var rec))
            {
                return new OfflineRemoveResult(false, 0, 0, "Cópia gerenciada não encontrada neste escopo.");
            }

            if (!string.IsNullOrWhiteSpace(rec.RelativeCopyPath))
            {
                audioToDelete = Path.Combine(scopeDir, rec.RelativeCopyPath);
            }
            if (!string.IsNullOrWhiteSpace(rec.RelativeLyricsPath))
            {
                lrcToDelete = Path.Combine(scopeDir, rec.RelativeLyricsPath);
            }
            var qItem = store.Queue.FirstOrDefault(q => q.RecordingId == recordingId);
            if (qItem is not null && !string.IsNullOrWhiteSpace(qItem.TempFileName))
            {
                tempToDelete = Path.Combine(scopeDir, qItem.TempFileName);
            }

            // Bloqueio defensivo: nunca remove registro se o caminho tentar escapar do diretório gerenciado.
            if (audioToDelete is not null && !OfflinePathGuard.IsStrictlyInsideRoot(audioToDelete, scopeDir))
            {
                return new OfflineRemoveResult(false, 0, 0, "Recusado por segurança: caminho fora da pasta gerenciada.");
            }

            freed = rec.SizeBytes;
            store.Copies.Remove(recordingId);
            store.Queue.RemoveAll(q => q.RecordingId == recordingId && q.Status == OfflineStatus.Completed);
            if (suppressForAutoUpdate && !store.SuppressedRecordingIds.Contains(recordingId, StringComparer.Ordinal))
            {
                store.SuppressedRecordingIds.Add(recordingId);
            }
            store.UpdatedAtMs = _clockMs();
            _lastReconcileSignatures.Remove(safeScope);
        }

        if (audioToDelete is not null) OfflinePathGuard.SafeDeleteManagedFile(audioToDelete, scopeDir);
        if (lrcToDelete is not null) OfflinePathGuard.SafeDeleteManagedFile(lrcToDelete, scopeDir);
        if (tempToDelete is not null) OfflinePathGuard.SafeDeleteManagedFile(tempToDelete, scopeDir);

        SaveSnapshot();
        return new OfflineRemoveResult(true, 1, freed,
            "Cópia gerenciada removida. O arquivo original não foi alterado.");
    }

    public OfflineRemoveResult RemoveAllManagedCopies(string scopeKey, bool suppressForAutoUpdate = false)
    {
        var safeScope = OfflinePathGuard.SanitizeScopeKey(scopeKey);
        var scopeDir = GetScopeDirectory(safeScope);
        var toDelete = new List<string>();
        var count = 0;
        long freed = 0;

        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            foreach (var rec in store.Copies.Values)
            {
                if (!string.IsNullOrWhiteSpace(rec.RelativeCopyPath))
                {
                    toDelete.Add(Path.Combine(scopeDir, rec.RelativeCopyPath));
                }
                if (!string.IsNullOrWhiteSpace(rec.RelativeLyricsPath))
                {
                    toDelete.Add(Path.Combine(scopeDir, rec.RelativeLyricsPath));
                }
                freed += Math.Max(0L, rec.SizeBytes);
                count++;
                if (suppressForAutoUpdate && !store.SuppressedRecordingIds.Contains(rec.RecordingId, StringComparer.Ordinal))
                {
                    store.SuppressedRecordingIds.Add(rec.RecordingId);
                }
            }
            store.Copies.Clear();
            store.Queue.RemoveAll(q => q.Status == OfflineStatus.Completed);
            store.UpdatedAtMs = _clockMs();
            _lastReconcileSignatures.Remove(safeScope);
        }

        foreach (var p in toDelete)
        {
            OfflinePathGuard.SafeDeleteManagedFile(p, scopeDir);
        }

        SaveSnapshot();
        return new OfflineRemoveResult(count > 0, count, freed,
            count > 0
                ? $"{count} cópia(s) gerenciada(s) removida(s). Nenhum arquivo original foi apagado."
                : "Nenhuma cópia gerenciada para remover neste escopo.");
    }

    private void EmitProgress(string safeScope, OfflineQueueItem? current, long bytesCopied, long totalBytes, string message)
    {
        var handler = ProgressChanged;
        if (handler is null) return;
        OfflineProgressSnapshot snap;
        lock (_lock)
        {
            var store = GetOrCreateScopeUnlocked(safeScope);
            snap = new OfflineProgressSnapshot(
                ScopeKey: safeScope,
                IsRunning: _runningScopeKey == safeScope,
                IsPaused: store.QueuePaused,
                CurrentItemId: current?.ItemId,
                CurrentTitle: current?.Title,
                CurrentBytesCopied: bytesCopied,
                CurrentTotalBytes: totalBytes,
                PendingCount: store.Queue.Count(q => OfflineStatus.IsActiveOrPending(q.Status)),
                FailedCount: store.Queue.Count(q => q.Status is OfflineStatus.Failed or OfflineStatus.CloudUnavailable),
                CompletedCount: store.Copies.Count(c => c.Value.IntegrityOk),
                StatusMessage: message);
        }
        handler(snap);
    }
}
