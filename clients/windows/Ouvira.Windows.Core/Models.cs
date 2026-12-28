using System.Text.Json;
using System.Text.Json.Serialization;

namespace Ouvira.Windows.Core;

public static class ConnectJson
{
    public static readonly JsonSerializerOptions Options = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        WriteIndented = false,
    };

    public static readonly JsonSerializerOptions IndentedOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        WriteIndented = true,
    };
}

public sealed record LyricLine(long TimeMs, string Text);

public sealed class LocalTrack
{
    private string _title = "Faixa sem título";
    private string _artist = "Artista desconhecido";
    private string _album = "Álbum desconhecido";

    public string RecordingId { get; set; } = string.Empty;
    public string SourceRefId { get; set; } = string.Empty;
    public string Title { get => MetadataEdit?.Title ?? _title; set => _title = value; }
    public string Artist { get => MetadataEdit?.Artist ?? _artist; set => _artist = value; }
    public string Album { get => MetadataEdit?.Album ?? _album; set => _album = value; }

    [JsonIgnore]
    public LibraryMetadata OriginalMetadata => new(_title, _artist, _album);

    [JsonIgnore]
    public LibraryMetadata? MetadataEdit { get; set; }
    public string Folder { get; set; } = "Pastas locais";
    public long DurationMs { get; set; }
    public bool HasLyrics { get; set; }
    public bool Available { get; set; } = true;

    [JsonIgnore]
    public string SourceKind { get; set; } = StorageSourceKind.Local;

    [JsonIgnore]
    public string AvailabilityStatus { get; set; } = "available";

    // Nunca trafega pelo Connect (privacidade de caminhos locais).
    [JsonIgnore]
    public string? FilePath { get; set; }

    [JsonIgnore]
    public bool HasOfflineCopy { get; set; }

    // Nunca trafega pelo Connect (privacidade de caminhos locais).
    [JsonIgnore]
    public string? OfflineCopyPath { get; set; }

    [JsonIgnore]
    public bool IsOfflineOnlyEntry { get; set; }

    [JsonIgnore]
    public List<LyricLine> Lyrics { get; set; } = [];
}

public sealed class QueueOccurrence
{
    public string OccurrenceId { get; set; } = string.Empty;
    public string RecordingId { get; set; } = string.Empty;
    public string SourceRefId { get; set; } = string.Empty;
    public string Title { get; set; } = "Faixa sem título";
    public string Artist { get; set; } = "Artista desconhecido";
    public string Album { get; set; } = "Álbum desconhecido";
    public long DurationMs { get; set; }
    public bool Available { get; set; } = true;
    public bool HasLyrics { get; set; }

    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? ManagedCopyScopeKey { get; set; }

    public QueueOccurrence Clone(bool includeLocalPlayback = true) => new()
    {
        OccurrenceId = OccurrenceId,
        RecordingId = RecordingId,
        SourceRefId = SourceRefId,
        Title = Title,
        Artist = Artist,
        Album = Album,
        DurationMs = DurationMs,
        Available = Available,
        HasLyrics = HasLyrics,
        ManagedCopyScopeKey = includeLocalPlayback ? ManagedCopyScopeKey : null,
    };
}

public sealed class SessionSnapshot
{
    public string SnapshotId { get; set; } = string.Empty;
    public string Label { get; set; } = "Sessão anterior";
    public long SavedAt { get; set; }
    public List<QueueOccurrence> Queue { get; set; } = [];
    public int CurrentIndex { get; set; }
    public long PositionMs { get; set; }
    public bool Shuffle { get; set; }
    public List<string> ShuffleOrder { get; set; } = [];
    public string Repeat { get; set; } = "off";
}

public sealed class PlayerCheckpoint
{
    public int QueueVersion { get; set; } = 1;
    public List<QueueOccurrence> Queue { get; set; } = [];
    public int CurrentIndex { get; set; } = -1;
    public long PositionMs { get; set; }
    public double Volume { get; set; } = 0.85;
    public bool Shuffle { get; set; }
    public List<string> ShuffleOrder { get; set; } = [];
    public string Repeat { get; set; } = "off";
    public string Theme { get; set; } = "escuro";
    public string DeviceName { get; set; } = "Ouvira Windows";
    public List<string> FavoriteIds { get; set; } = [];
    public List<string> KnownPaths { get; set; } = [];
    public List<SessionSnapshot> SavedSessions { get; set; } = [];
    public long SavedAt { get; set; }
}

public sealed class PublicSessionState
{
    public int QueueVersion { get; set; } = 1;
    public List<QueueOccurrence> Queue { get; set; } = [];
    public int CurrentIndex { get; set; } = -1;
    public string? CurrentOccurrenceId { get; set; }
    public string? CurrentRecordingId { get; set; }
    public bool Playing { get; set; }
    public string PlaybackStatus { get; set; } = "paused";
    public long PositionMs { get; set; }
    public long DurationMs { get; set; }
    public double Volume { get; set; } = 0.85;
    public bool Shuffle { get; set; }
    public List<string> ShuffleOrder { get; set; } = [];
    public string Repeat { get; set; } = "off";
    public List<string> AvailableRecordingIds { get; set; } = [];
    public int SavedSessionCount { get; set; }
    public long UpdatedAt { get; set; }
}

public sealed class PublicSessionInfo
{
    public string SessionId { get; set; } = string.Empty;
    public string DeviceName { get; set; } = "Ouvira Windows";
    public string Platform { get; set; } = "windows";
    public string ProfileId { get; set; } = "visitante";
    public string ProfileName { get; set; } = "Visitante local";
    public bool Connected { get; set; } = true;
    public long CreatedAt { get; set; }
    public long LastSeenAt { get; set; }
    public PublicSessionState State { get; set; } = new();
}

public sealed class PairingCodeInfo
{
    public string Code { get; set; } = string.Empty;
    public string TargetSessionId { get; set; } = string.Empty;
    public string DeviceName { get; set; } = string.Empty;
    public string Platform { get; set; } = "windows";
    public long CreatedAt { get; set; }
    public long ExpiresAt { get; set; }
    public long SessionTtlMs { get; set; }
    public string RemoteUrl { get; set; } = string.Empty;
}

public sealed class PublicPairingInfo
{
    public string PairingId { get; set; } = string.Empty;
    public string Code { get; set; } = string.Empty;
    public string TargetSessionId { get; set; } = string.Empty;
    public string ControllerName { get; set; } = string.Empty;
    public string ControllerPlatform { get; set; } = string.Empty;
    public long CreatedAt { get; set; }
    public long ExpiresAt { get; set; }
    public long? RevokedAt { get; set; }
    public long? LastCommandAt { get; set; }
    public bool Active { get; set; }
}

public sealed class ConnectCommandEnvelope
{
    public string CommandId { get; set; } = string.Empty;
    public string TargetSessionId { get; set; } = string.Empty;
    public string Type { get; set; } = string.Empty;
    public Dictionary<string, JsonElement>? Payload { get; set; }
    public long IssuedAt { get; set; }
    public long? ExpiresAt { get; set; }
    public long? TtlMs { get; set; }
}

public sealed class CommandReceipt
{
    public string CommandId { get; set; } = string.Empty;
    public string Type { get; set; } = string.Empty;
    public string TargetSessionId { get; set; } = string.Empty;
    public string PairingId { get; set; } = string.Empty;
    public string ControllerName { get; set; } = string.Empty;
    public long IssuedAt { get; set; }
    public long ExpiresAt { get; set; }
    public long AcceptedAt { get; set; }
    public long? AcknowledgedAt { get; set; }
    public string Status { get; set; } = "dispatched";
    public string Message { get; set; } = string.Empty;
    public bool Deduplicated { get; set; }
}
