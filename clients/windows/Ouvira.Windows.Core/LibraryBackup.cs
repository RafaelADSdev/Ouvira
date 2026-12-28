using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public sealed record LibraryMetadata(string Title, string Artist, string Album);
public sealed record LibraryBackupTrack(string Title, string Artist, string Album, long DurationMs, bool Favorite, LibraryMetadata? Edit = null)
{
    public LibraryMetadata Metadata => new(Title, Artist, Album);
}

public sealed record LibraryBackupPlaylist(string Name, int[] Items);
public sealed record LibraryBackupSession(string Name, int[] Items, int Current, long PositionMs);
public sealed record LibraryBackup(LibraryBackupTrack[] Tracks, LibraryBackupPlaylist[] Playlists, LibraryBackupSession[] Sessions);

public sealed class LibraryBackupException(string message) : ArgumentException(message);

public static partial class LibraryBackupCodec
{
    public const int MaxBytes = 8 * 1024 * 1024;
    public const int MaxTracks = 20_000;
    public const int MaxPlaylists = 200;
    public const int MaxSessions = 100;
    public const int MaxItems = 5_000;
    public const int MaxTotalItems = 50_000;
    public const int MaxText = 200;
    public const int MaxName = 80;
    public const long MaxMillis = 604_800_000;
    public const string Format = "ouvira-library";
    public const int Version = 1;

    [GeneratedRegex(@"\\|\bwww\.\S+|(?:^|[\s(])(?:~?/|\.{1,2}/)\S|(?:^|\s)(?:\S+/\S+\.[a-z0-9]{1,8}\b|[^/\s]+/[^/\s]+/\S)|\b(?:rec_|occ_|acct_|snap_|sp_|web-local:|web-offline:)[\w-]+|\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex PrivateText();

    [GeneratedRegex(@"\b(?:basic\s+[a-z0-9+/_=-]{12,}|eyj[\w-]+\.[\w-]+\.[\w-]+|ghp_\w+|github_pat_\w+|sk-[\w-]{16,}|AIza[\w-]{31,})|\b(?:token|secret|password|senha|api[_ -]?key)\s*[:=]\s*\S+", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex CredentialText();

    public static string Normalize(string value) => string.Join(' ', TextLogic.Folded(value)
        .Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries));

    public static LibraryMetadata ValidateMetadata(LibraryMetadata metadata) => new(
        CleanText(metadata.Title, MaxText, required: true),
        CleanText(metadata.Artist, MaxText, required: false),
        CleanText(metadata.Album, MaxText, required: false));

    public static bool IsPortableMetadata(LibraryMetadata metadata)
    {
        try { ValidateMetadata(metadata); return true; }
        catch (LibraryBackupException) { return false; }
    }

    public static string ValidateName(string name) => CleanText(name, MaxName, required: true);

    private static string CleanText(string? value, int max, bool required)
    {
        if (value is null || value.Length > max || value.Any(c => char.IsControl(c) ||
                c is '\u061c' or '\u200e' or '\u200f' or >= '\u202a' and <= '\u202e' or >= '\u2066' and <= '\u2069') ||
            ReplaySanitizer.IsForbiddenText(value) || PrivateText().IsMatch(value) || CredentialText().IsMatch(value))
            throw new LibraryBackupException($"Use textos de até {max} caracteres, sem caminhos, links ou dados privados.");

        try { _ = new UTF8Encoding(false, true).GetByteCount(value); }
        catch (EncoderFallbackException) { throw new LibraryBackupException("O texto contém caracteres inválidos."); }

        var trimmed = value.Trim();
        if (required && Normalize(trimmed).Length == 0)
            throw new LibraryBackupException("O título e os nomes das coleções são obrigatórios.");
        return trimmed;
    }

    public static LibraryBackup Decode(ReadOnlyMemory<byte> bytes)
    {
        if (bytes.Length > MaxBytes) throw new LibraryBackupException("O backup deve ter até 8 MiB.");
        if (bytes.Span.StartsWith(Encoding.UTF8.Preamble)) bytes = bytes[Encoding.UTF8.Preamble.Length..];
        try
        {
            using var json = JsonDocument.Parse(bytes, new JsonDocumentOptions { MaxDepth = 8 });
            var root = Fields(json.RootElement, "format", "version", "tracks", "playlists", "sessions");
            if (String(root, "format") != Format || Number(root, "version", Version, Version) != Version)
                throw new LibraryBackupException("O arquivo precisa ser um backup de biblioteca Ouvira v1.");

            var tracks = Array(root["tracks"], MaxTracks).Select(element =>
            {
                var fields = Fields(element, ["title", "artist", "album", "durationMs", "favorite"], "edit");
                var metadata = Metadata(fields);
                var edit = fields.TryGetValue("edit", out var value) ? Metadata(Fields(value, "title", "artist", "album")) : null;
                return new LibraryBackupTrack(metadata.Title, metadata.Artist, metadata.Album,
                    Number(fields, "durationMs", 0, MaxMillis), fields["favorite"].GetBoolean(), edit);
            }).ToArray();

            var totalItems = 0;
            int[] ReadItems(JsonElement value)
            {
                var items = Array(value, MaxItems, minimum: 1).Select(item => (int)Number(item, 0, tracks.Length - 1)).ToArray();
                totalItems += items.Length;
                if (totalItems > MaxTotalItems) throw new LibraryBackupException("O backup excede 50.000 ocorrências.");
                return items;
            }

            var playlists = Array(root["playlists"], MaxPlaylists).Select(element =>
            {
                var fields = Fields(element, "name", "items");
                return new LibraryBackupPlaylist(ValidateName(String(fields, "name")), ReadItems(fields["items"]));
            }).ToArray();
            var sessions = Array(root["sessions"], MaxSessions).Select(element =>
            {
                var fields = Fields(element, "name", "items", "current", "positionMs");
                var items = ReadItems(fields["items"]);
                return new LibraryBackupSession(ValidateName(String(fields, "name")), items,
                    (int)Number(fields, "current", 0, items.Length - 1), Number(fields, "positionMs", 0, MaxMillis));
            }).ToArray();
            return new LibraryBackup(tracks, playlists, sessions);
        }
        catch (Exception error) when (error is JsonException or InvalidOperationException or DecoderFallbackException)
        {
            throw new LibraryBackupException("JSON de biblioteca inválido. Confira o formato e os tipos dos campos.");
        }
    }

    public static byte[] Encode(LibraryBackup backup)
    {
        if (backup.Tracks.Length > MaxTracks || backup.Playlists.Length > MaxPlaylists || backup.Sessions.Length > MaxSessions)
            throw new LibraryBackupException("O backup aceita até 20.000 faixas, 200 playlists e 100 sessões.");
        var counts = backup.Playlists.Select(list => list.Items.Length).Concat(backup.Sessions.Select(session => session.Items.Length)).ToArray();
        if (counts.Any(count => count is < 1 or > MaxItems) || counts.Sum(count => (long)count) > MaxTotalItems)
            throw new LibraryBackupException("O backup aceita até 5.000 ocorrências por coleção e 50.000 ao todo.");

        var bytes = JsonSerializer.SerializeToUtf8Bytes(new
        {
            format = Format,
            version = Version,
            tracks = backup.Tracks.Select(track => new { track.Title, track.Artist, track.Album, track.DurationMs, track.Favorite, track.Edit }),
            backup.Playlists,
            backup.Sessions,
        }, ConnectJson.Options);
        _ = Decode(bytes);
        return bytes;
    }

    private static LibraryMetadata Metadata(Dictionary<string, JsonElement> fields) => ValidateMetadata(new(
        String(fields, "title"), String(fields, "artist"), String(fields, "album")));

    private static Dictionary<string, JsonElement> Fields(JsonElement item, params string[] required) => Fields(item, required, null);

    private static Dictionary<string, JsonElement> Fields(JsonElement item, string[] required, string? optional)
    {
        var fields = new Dictionary<string, JsonElement>(StringComparer.Ordinal);
        foreach (var property in item.EnumerateObject())
        {
            if ((property.Name != optional && !required.Contains(property.Name)) || !fields.TryAdd(property.Name, property.Value))
                throw new LibraryBackupException("O backup contém um campo desconhecido ou repetido.");
        }
        if (!required.All(fields.ContainsKey)) throw new LibraryBackupException("Faltam campos obrigatórios no backup.");
        return fields;
    }

    private static string String(Dictionary<string, JsonElement> fields, string key) =>
        fields[key].GetString() ?? throw new LibraryBackupException("Um texto obrigatório está ausente.");

    private static long Number(Dictionary<string, JsonElement> fields, string key, long min, long max) => Number(fields[key], min, max);

    private static long Number(JsonElement value, long min, long max)
    {
        if (!value.TryGetInt64(out var number) || number < min || number > max)
            throw new LibraryBackupException("O backup contém um número fora do limite ou um índice inválido.");
        return number;
    }

    private static JsonElement.ArrayEnumerator Array(JsonElement value, int maximum, int minimum = 0)
    {
        var count = value.GetArrayLength();
        if (count < minimum || count > maximum)
            throw new LibraryBackupException($"Uma lista do backup deve conter de {minimum} a {maximum} itens.");
        return value.EnumerateArray();
    }
}
