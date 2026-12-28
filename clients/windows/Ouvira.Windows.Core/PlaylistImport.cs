using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public static class ImportLimits
{
    public const int MaxBytes = 8 * 1024 * 1024;
    public const int MaxEntries = 20_000;
    public const int MaxLists = 200;
    public const int MaxTextLength = 512;
    public const int MaxJsonDepth = 48;
    public const int MaxCsvColumns = 128;
    public const int MaxSearchResults = 50;
    public const string BackupFormat = "ouvira-imported-playlists";
    public const int BackupVersion = 1;
}

public sealed class ImportFileException : ArgumentException
{
    public ImportFileException(string message) : base(message) { }
}

public sealed record ImportTrack(
    string Title = "",
    string Artist = "",
    string Album = "",
    long Duration = 0,
    string Reference = "",
    string FileName = "")
{
    public string Label
    {
        get
        {
            if (!string.IsNullOrWhiteSpace(Title)) return Title;
            if (!string.IsNullOrWhiteSpace(FileName))
            {
                var dot = FileName.LastIndexOf('.');
                var baseName = dot > 0 ? FileName[..dot] : FileName;
                if (!string.IsNullOrWhiteSpace(baseName)) return baseName;
            }
            if (!string.IsNullOrWhiteSpace(Reference)) return Reference;
            return "Faixa sem título";
        }
    }
}

public sealed record ImportChoice(string SongId, ImportTrack Recording);

public sealed record ImportEntry(ImportTrack Track, ImportChoice? Choice = null);

public sealed record ImportedPlaylist(string Id, string Name, IReadOnlyList<ImportEntry> Entries);

public sealed record ImportList(string Name, IReadOnlyList<ImportTrack> Tracks)
{
    public ImportedPlaylist ToDraft()
    {
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms, new JsonWriterOptions
        {
            Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
            Indented = false,
        }))
        {
            writer.WriteStartObject();
            writer.WriteString("name", Name);
            writer.WritePropertyName("tracks");
            writer.WriteStartArray();
            foreach (var track in Tracks)
            {
                ImportBackupCodec.WriteTrack(writer, track);
            }
            writer.WriteEndArray();
            writer.WriteEndObject();
        }

        var hash = SHA256.HashData(ms.ToArray());
        var id = Convert.ToHexString(hash).ToLowerInvariant();
        var entries = Tracks.Select(t => new ImportEntry(t)).ToList();
        return new ImportedPlaylist(id, Name, entries);
    }
}

public enum CsvField
{
    Title,
    Artist,
    Album,
    VideoId,
}

public static class CsvFieldMeta
{
    public static readonly IReadOnlyList<CsvField> All =
    [
        CsvField.Title,
        CsvField.Artist,
        CsvField.Album,
        CsvField.VideoId,
    ];

    public static string Label(CsvField field) => field switch
    {
        CsvField.Title => "Título",
        CsvField.Artist => "Artista",
        CsvField.Album => "Álbum",
        CsvField.VideoId => "ID do vídeo",
        _ => field.ToString(),
    };

    public static IReadOnlySet<string> Aliases(CsvField field) => field switch
    {
        CsvField.Title => TitleAliases,
        CsvField.Artist => ArtistAliases,
        CsvField.Album => AlbumAliases,
        CsvField.VideoId => VideoIdAliases,
        _ => EmptyAliases,
    };

    private static readonly HashSet<string> EmptyAliases = new(StringComparer.Ordinal);
    private static readonly HashSet<string> TitleAliases = new(StringComparer.Ordinal)
    {
        "track name", "title", "name", "video title", "song", "track", "titulo", "musica", "nome",
    };
    private static readonly HashSet<string> ArtistAliases = new(StringComparer.Ordinal)
    {
        "artist", "artist name", "artists", "channel title", "channel", "artista", "autor",
    };
    private static readonly HashSet<string> AlbumAliases = new(StringComparer.Ordinal)
    {
        "album", "album name",
    };
    private static readonly HashSet<string> VideoIdAliases = new(StringComparer.Ordinal)
    {
        "video id", "videoid", "youtube id", "id do video",
    };
}

public sealed class ImportCsv
{
    private readonly IReadOnlyList<IReadOnlyList<string>> _rows;

    public string Name { get; }
    public IReadOnlyList<string> Columns { get; }
    public IReadOnlyDictionary<CsvField, int> Defaults { get; }

    public ImportCsv(string name, IReadOnlyList<string> columns, IReadOnlyList<IReadOnlyList<string>> rows)
    {
        Name = name;
        Columns = columns;
        _rows = rows;

        var defaults = new Dictionary<CsvField, int>();
        foreach (var field in CsvFieldMeta.All)
        {
            var aliases = CsvFieldMeta.Aliases(field);
            var idx = -1;
            for (var i = 0; i < columns.Count; i++)
            {
                if (aliases.Contains(TextLogic.Folded(columns[i])))
                {
                    idx = i;
                    break;
                }
            }
            defaults[field] = idx;
        }
        Defaults = defaults;
    }

    public int RowCount => _rows.Count;

    public ImportList BuildPlaylist(IReadOnlyDictionary<CsvField, int> mapping)
    {
        var tracks = new List<ImportTrack>(_rows.Count);
        foreach (var row in _rows)
        {
            string GetValue(CsvField field)
            {
                if (!mapping.TryGetValue(field, out var col) || col < 0 || col >= row.Count) return string.Empty;
                return PlaylistImportParser.SanitizeText(row[col]);
            }

            var videoRaw = GetValue(CsvField.VideoId);
            var reference = PlaylistImportParser.IsYouTubeVideoId(videoRaw) ? $"YouTube {videoRaw}" : string.Empty;
            tracks.Add(new ImportTrack(
                Title: GetValue(CsvField.Title),
                Artist: GetValue(CsvField.Artist),
                Album: GetValue(CsvField.Album),
                Duration: 0,
                Reference: reference,
                FileName: string.Empty));
        }

        if (!tracks.Any(t => t.Title.Length > 0 || t.Reference.Length > 0))
        {
            throw new ImportFileException("Mapeie uma coluna com o título ou o ID do vídeo.");
        }

        return new ImportList(Name, tracks);
    }
}

public sealed record ImportDocument(
    IReadOnlyList<ImportList> Lists,
    ImportCsv? Csv = null);

public static partial class PlaylistImportParser
{
    [GeneratedRegex(@"[\u0000-\u001F\u007F]")]
    private static partial Regex ControlCharsRegex();

    [GeneratedRegex(@"^spotify:(?:track|episode):[A-Za-z0-9]{22}$")]
    private static partial Regex SpotifyIdRegex();

    [GeneratedRegex(@"^[A-Za-z0-9_-]{11}$")]
    private static partial Regex YouTubeVideoIdRegex();

    [GeneratedRegex(@"^(?:spotify:(?:track|episode):[A-Za-z0-9]{22}|YouTube [A-Za-z0-9_-]{11}|[0-9]{1,20})$")]
    private static partial Regex ValidReferenceRegex();

    [GeneratedRegex(@"^(?:[0-9a-f]{64}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$")]
    private static partial Regex ValidBackupIdRegex();

    [GeneratedRegex(@"^[A-Za-z0-9_-]{1,64}$")]
    private static partial Regex SafeSongIdRegex();

    [GeneratedRegex(@"(?:^|\.)(?:m3u8|mpd)(?:[?#].*)?$", RegexOptions.IgnoreCase)]
    private static partial Regex StreamManifestUrlTailRegex();

    // Tabela oficial Windows-1252 para bytes 0x80..0x9F (evita dependência externa de Encoding.CodePages).
    private static readonly char[] Win1252Mid =
    [
        '\u20AC', '\u0081', '\u201A', '\u0192', '\u201E', '\u2026', '\u2020', '\u2021',
        '\u02C6', '\u2030', '\u0160', '\u2039', '\u0152', '\u008D', '\u017D', '\u008F',
        '\u0090', '\u2018', '\u2019', '\u201C', '\u201D', '\u2022', '\u2013', '\u2014',
        '\u02DC', '\u2122', '\u0161', '\u203A', '\u0153', '\u009D', '\u017E', '\u0178',
    ];

    private static readonly UTF8Encoding StrictUtf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: true);
    private static readonly UnicodeEncoding StrictUtf16Le = new(bigEndian: false, byteOrderMark: true, throwOnInvalidBytes: true);
    private static readonly UnicodeEncoding StrictUtf16Be = new(bigEndian: true, byteOrderMark: true, throwOnInvalidBytes: true);

    public static bool IsYouTubeVideoId(string? value) =>
        !string.IsNullOrEmpty(value) && YouTubeVideoIdRegex().IsMatch(value);

    public static bool IsValidReference(string? value) =>
        !string.IsNullOrEmpty(value) && ValidReferenceRegex().IsMatch(value);

    public static bool IsValidBackupId(string? value) =>
        !string.IsNullOrEmpty(value) && ValidBackupIdRegex().IsMatch(value);

    public static string SanitizeText(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return string.Empty;
        var trimmed = raw.Trim();
        if (trimmed.Length > ImportLimits.MaxTextLength) trimmed = trimmed[..ImportLimits.MaxTextLength];
        trimmed = ControlCharsRegex().Replace(trimmed, " ").Trim();
        if (trimmed.Length == 0) return string.Empty;
        if (ReplaySanitizer.IsForbiddenText(trimmed)) return string.Empty;
        return trimmed;
    }

    public static string SanitizeReference(string? raw)
    {
        var trimmed = (raw ?? string.Empty).Trim();
        if (trimmed.Length > ImportLimits.MaxTextLength) trimmed = trimmed[..ImportLimits.MaxTextLength];
        return ValidReferenceRegex().IsMatch(trimmed) ? trimmed : string.Empty;
    }

    public static string SanitizeFileName(string? raw)
    {
        var trimmed = (raw ?? string.Empty).Trim();
        if (trimmed.Length > ImportLimits.MaxTextLength) trimmed = trimmed[..ImportLimits.MaxTextLength];
        trimmed = ControlCharsRegex().Replace(trimmed, string.Empty).Trim();
        if (trimmed.Length == 0) return string.Empty;
        if (trimmed.Contains('/') || trimmed.Contains('\\') || trimmed.Contains(':')) return string.Empty;
        if (ReplaySanitizer.IsForbiddenText(trimmed)) return string.Empty;
        return trimmed;
    }

    public static string SanitizeSongId(string? raw)
    {
        var trimmed = (raw ?? string.Empty).Trim();
        if (trimmed.Length == 0) return string.Empty;
        if (!SafeSongIdRegex().IsMatch(trimmed)) return string.Empty;
        if (ReplaySanitizer.IsForbiddenText(trimmed)) return string.Empty;
        return trimmed;
    }

    public static byte[] ReadImportStream(Stream stream)
    {
        ArgumentNullException.ThrowIfNull(stream);
        using var ms = new MemoryStream();
        var buffer = new byte[16 * 1024];
        while (true)
        {
            var count = stream.Read(buffer, 0, buffer.Length);
            if (count <= 0) return ms.ToArray();
            if (ms.Length + count > ImportLimits.MaxBytes)
            {
                throw new ImportFileException("O arquivo ultrapassa o limite de 8 MB.");
            }
            ms.Write(buffer, 0, count);
        }
    }

    public static byte[] ReadImportFile(string path)
    {
        if (string.IsNullOrWhiteSpace(path) || !File.Exists(path))
        {
            throw new ImportFileException("O arquivo selecionado não foi encontrado.");
        }
        var info = new FileInfo(path);
        if (info.Length > ImportLimits.MaxBytes)
        {
            throw new ImportFileException("O arquivo ultrapassa o limite de 8 MB.");
        }
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        return ReadImportStream(fs);
    }

    public static string DecodeImportBytes(byte[] bytes, bool legacy = false)
    {
        ArgumentNullException.ThrowIfNull(bytes);
        if (bytes.Length > ImportLimits.MaxBytes)
        {
            throw new ImportFileException("O arquivo ultrapassa o limite de 8 MB.");
        }

        var isUtf16Le = bytes.Length >= 2 && bytes[0] == 0xFF && bytes[1] == 0xFE;
        var isUtf16Be = bytes.Length >= 2 && bytes[0] == 0xFE && bytes[1] == 0xFF;

        try
        {
            string decoded;
            if (isUtf16Le)
            {
                decoded = StrictUtf16Le.GetString(bytes, 2, bytes.Length - 2);
            }
            else if (isUtf16Be)
            {
                decoded = StrictUtf16Be.GetString(bytes, 2, bytes.Length - 2);
            }
            else
            {
                decoded = StrictUtf8.GetString(bytes);
            }
            return decoded.TrimStart('\uFEFF');
        }
        catch (DecoderFallbackException)
        {
            if (legacy && !isUtf16Le && !isUtf16Be)
            {
                return DecodeWindows1252(bytes).TrimStart('\uFEFF');
            }
            throw new ImportFileException("A codificação do arquivo não é compatível. Exporte em UTF-8.");
        }
    }

    private static string DecodeWindows1252(byte[] bytes)
    {
        var chars = new char[bytes.Length];
        for (var i = 0; i < bytes.Length; i++)
        {
            var b = bytes[i];
            chars[i] = b is >= 0x80 and <= 0x9F ? Win1252Mid[b - 0x80] : (char)b;
        }
        return new string(chars);
    }

    public static void ValidateImportSize(int lists, int tracks)
    {
        if (lists <= 0 || tracks <= 0)
        {
            throw new ImportFileException("Nenhuma playlist com faixas foi encontrada.");
        }
        if (lists > ImportLimits.MaxLists || tracks > ImportLimits.MaxEntries)
        {
            throw new ImportFileException("Use até 200 playlists e 20 mil faixas por arquivo.");
        }
    }

    public static void LimitJsonDepth(string body)
    {
        var depth = 0;
        char? quote = null;
        var escaped = false;
        foreach (var ch in body)
        {
            if (escaped)
            {
                escaped = false;
                continue;
            }
            if (quote.HasValue && ch == '\\')
            {
                escaped = true;
                continue;
            }
            if (quote.HasValue && ch == quote.Value)
            {
                quote = null;
                continue;
            }
            if (quote.HasValue) continue;
            if (ch is '"' or '\'')
            {
                quote = ch;
            }
            else if (ch is '{' or '[')
            {
                if (++depth > ImportLimits.MaxJsonDepth)
                {
                    throw new ImportFileException("O JSON contém níveis demais.");
                }
            }
            else if (ch is '}' or ']')
            {
                if (--depth < 0)
                {
                    throw new ImportFileException("A estrutura JSON é inválida.");
                }
            }
        }

        if (depth != 0 || quote.HasValue)
        {
            throw new ImportFileException("A estrutura JSON está incompleta.");
        }
    }

    public static ImportDocument ParseImport(string fileName, byte[] bytes)
    {
        var safeName = Path.GetFileName(fileName ?? string.Empty);
        var dot = safeName.LastIndexOf('.');
        var extension = dot >= 0 ? safeName[(dot + 1)..].ToLowerInvariant() : string.Empty;
        var rawFallback = dot > 0 ? safeName[..dot] : safeName;
        var fallback = SanitizeText(rawFallback);
        if (fallback.Length == 0) fallback = "Playlist importada";

        var body = DecodeImportBytes(bytes, legacy: extension is "csv" or "m3u").TrimStart();
        if (string.IsNullOrWhiteSpace(body))
        {
            throw new ImportFileException("O arquivo está vazio.");
        }

        if (LooksLikeStreamingManifest(body, extension))
        {
            throw new ImportFileException("Manifestos de streaming (HLS/DASH/Smooth) não são suportados. Escolha uma playlist de arquivos locais.");
        }

        if (extension == "csv")
        {
            return new ImportDocument([], Csv: ParseCsv(fallback, body));
        }

        List<ImportList> lists;
        if (body.StartsWith('{') || body.StartsWith('['))
        {
            lists = ParseSpotifyJson(body, fallback);
        }
        else if (extension is "m3u" or "m3u8" || body.StartsWith("#EXTM3U", StringComparison.OrdinalIgnoreCase))
        {
            lists = [new ImportList(fallback, ParseM3uTracks(body))];
        }
        else
        {
            throw new ImportFileException("Escolha um arquivo Spotify JSON, YouTube Takeout CSV, M3U/M3U8 local ou backup JSON Ouvira v1.");
        }

        lists = lists.Where(l => l.Tracks.Count > 0).ToList();
        ValidateImportSize(lists.Count, lists.Sum(l => l.Tracks.Count));
        return new ImportDocument(lists);
    }

    private static bool LooksLikeStreamingManifest(string body, string extension)
    {
        if (extension is "mpd" or "ism" or "isml") return true;
        if (body.StartsWith('<'))
        {
            if (body.Contains("<MPD", StringComparison.OrdinalIgnoreCase) ||
                body.Contains("urn:mpeg:dash:schema:mpd", StringComparison.OrdinalIgnoreCase) ||
                body.Contains("<SmoothStreamingMedia", StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }

    private static List<ImportList> ParseSpotifyJson(string body, string fallback)
    {
        LimitJsonDepth(body);
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            throw new ImportFileException("O arquivo JSON está malformado.");
        }

        using (doc)
        {
            var root = doc.RootElement;
            var groups = new List<JsonElement>();
            if (root.ValueKind == JsonValueKind.Array)
            {
                foreach (var el in root.EnumerateArray()) groups.Add(el);
            }
            else if (root.ValueKind == JsonValueKind.Object)
            {
                if (root.TryGetProperty("format", out _))
                {
                    throw new ImportFileException("Para um backup do Ouvira, use \"Restaurar backup Ouvira (JSON v1)\".");
                }
                if (root.TryGetProperty("playlists", out var playlistsEl) && playlistsEl.ValueKind == JsonValueKind.Array)
                {
                    foreach (var el in playlistsEl.EnumerateArray()) groups.Add(el);
                }
                else
                {
                    groups.Add(root);
                }
            }
            else
            {
                throw new ImportFileException("Estrutura JSON de playlist incompatível.");
            }

            if (groups.Count > ImportLimits.MaxLists)
            {
                throw new ImportFileException("O arquivo contém mais de 200 playlists.");
            }

            long total = 0;
            var result = new List<ImportList>(groups.Count);
            foreach (var group in groups)
            {
                if (group.ValueKind != JsonValueKind.Object)
                {
                    throw new ImportFileException("Estrutura JSON de playlist incompatível.");
                }

                JsonElement itemsEl;
                if (group.TryGetProperty("items", out var directItems) && directItems.ValueKind == JsonValueKind.Array)
                {
                    itemsEl = directItems;
                }
                else if (group.TryGetProperty("tracks", out var tracksProp))
                {
                    if (tracksProp.ValueKind == JsonValueKind.Array)
                    {
                        itemsEl = tracksProp;
                    }
                    else if (tracksProp.ValueKind == JsonValueKind.Object &&
                             tracksProp.TryGetProperty("items", out var nestedItems) &&
                             nestedItems.ValueKind == JsonValueKind.Array)
                    {
                        itemsEl = nestedItems;
                    }
                    else
                    {
                        throw new ImportFileException("O JSON não contém itens de uma playlist Spotify.");
                    }
                }
                else
                {
                    throw new ImportFileException("O JSON não contém itens de uma playlist Spotify.");
                }

                var itemsCount = itemsEl.GetArrayLength();
                total += itemsCount;
                if (total > ImportLimits.MaxEntries)
                {
                    throw new ImportFileException("O arquivo contém mais de 20 mil faixas.");
                }

                var name = ReadSanitizedString(group, "name");
                if (name.Length == 0) name = fallback;

                var tracks = new List<ImportTrack>(itemsCount);
                foreach (var item in itemsEl.EnumerateArray())
                {
                    tracks.Add(ParseSpotifyTrack(item));
                }
                result.Add(new ImportList(name, tracks));
            }
            return result;
        }
    }

    private static ImportTrack ParseSpotifyTrack(JsonElement item)
    {
        if (item.ValueKind != JsonValueKind.Object) return new ImportTrack();

        JsonElement track = item;
        if (item.TryGetProperty("track", out var t1) && t1.ValueKind == JsonValueKind.Object) track = t1;
        else if (item.TryGetProperty("localTrack", out var t2) && t2.ValueKind == JsonValueKind.Object) track = t2;
        else if (item.TryGetProperty("episode", out var t3) && t3.ValueKind == JsonValueKind.Object) track = t3;

        var artist = ReadSanitizedString(track, "artistName");
        if (artist.Length == 0 && track.TryGetProperty("artists", out var artistsEl) &&
            artistsEl.ValueKind == JsonValueKind.Array && artistsEl.GetArrayLength() > 0)
        {
            var first = artistsEl[0];
            if (first.ValueKind == JsonValueKind.Object)
            {
                artist = ReadSanitizedString(first, "name");
            }
        }

        var album = ReadSanitizedString(track, "albumName");
        if (album.Length == 0 && track.TryGetProperty("album", out var albumObj) && albumObj.ValueKind == JsonValueKind.Object)
        {
            album = ReadSanitizedString(albumObj, "name");
        }

        var title = ReadSanitizedString(track, "trackName");
        if (title.Length == 0) title = ReadSanitizedString(track, "name");
        if (title.Length == 0) title = ReadSanitizedString(track, "episodeName");

        var duration = ReadNonNegativeLong(track, "duration_ms");

        var rawUri = ReadRawString(track, "uri");
        if (string.IsNullOrWhiteSpace(rawUri)) rawUri = ReadRawString(track, "trackUri");
        var uriTrimmed = rawUri.Trim();
        var reference = SpotifyIdRegex().IsMatch(uriTrimmed) ? uriTrimmed : string.Empty;

        return new ImportTrack(title, artist, album, duration, reference, FileName: string.Empty);
    }

    private static List<ImportTrack> ParseM3uTracks(string body)
    {
        var tracks = new List<ImportTrack>();
        var metadata = new ImportTrack();
        var totalEntries = 0;
        var remoteEntries = 0;
        var localEntries = 0;

        using var reader = new StringReader(body);
        string? raw;
        while ((raw = reader.ReadLine()) is not null)
        {
            var line = raw.Trim();
            if (line.Length == 0) continue;

            if (line.StartsWith("#EXT-X-", StringComparison.OrdinalIgnoreCase))
            {
                throw new ImportFileException("Este M3U8 é um manifesto HLS de streaming. Escolha uma playlist de arquivos locais.");
            }

            if (line.StartsWith("#EXTINF:", StringComparison.OrdinalIgnoreCase))
            {
                var header = line["#EXTINF:".Length..];
                var commaIdx = header.IndexOf(',');
                var durationText = commaIdx >= 0 ? header[..commaIdx] : header;
                var labelRaw = commaIdx >= 0 ? header[(commaIdx + 1)..] : string.Empty;

                long durationMs = 0;
                if (double.TryParse(durationText.Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var seconds) &&
                    seconds >= 0.0 && seconds <= 86400.0)
                {
                    durationMs = (long)(seconds * 1000.0);
                }

                var label = SanitizeText(labelRaw);
                var sepIdx = label.IndexOf(" - ", StringComparison.Ordinal);
                if (sepIdx >= 0)
                {
                    var artist = SanitizeText(label[..sepIdx]);
                    var title = SanitizeText(label[(sepIdx + 3)..]);
                    metadata = new ImportTrack(title, artist, Duration: durationMs);
                }
                else
                {
                    metadata = new ImportTrack(Title: label, Duration: durationMs);
                }
                continue;
            }

            if (line.StartsWith('#')) continue;

            totalEntries++;
            var hasScheme = line.Contains("://", StringComparison.Ordinal);
            var isFileUrl = line.StartsWith("file://", StringComparison.OrdinalIgnoreCase);

            string fileName;
            if (hasScheme && !isFileUrl)
            {
                if (StreamManifestUrlTailRegex().IsMatch(line))
                {
                    throw new ImportFileException("Este arquivo referencia um manifesto de streaming remoto (M3U8/MPD) e foi recusado.");
                }
                remoteEntries++;
                fileName = string.Empty;
            }
            else
            {
                localEntries++;
                var working = line;
                if (isFileUrl)
                {
                    var qIdx = working.IndexOfAny(['?', '#']);
                    if (qIdx >= 0) working = working[..qIdx];
                }
                var lastSlash = working.LastIndexOfAny(['/', '\\']);
                var tail = lastSlash >= 0 ? working[(lastSlash + 1)..] : working;
                if (isFileUrl)
                {
                    try { tail = Uri.UnescapeDataString(tail); } catch { }
                }
                fileName = SanitizeFileName(tail);
            }

            tracks.Add(metadata with { FileName = fileName });
            metadata = new ImportTrack();

            if (tracks.Count > ImportLimits.MaxEntries)
            {
                throw new ImportFileException("O arquivo contém mais de 20 mil faixas.");
            }
        }

        if (totalEntries > 0 && localEntries == 0 && remoteEntries > 0)
        {
            throw new ImportFileException("Esta playlist contém apenas endereços de streaming remotos. Escolha uma playlist de arquivos locais.");
        }

        return tracks;
    }

    public static ImportCsv ParseCsv(string fallback, string body)
    {
        var delimiter = DetectCsvDelimiter(body);
        var records = ParseCsvRecords(body, delimiter);
        if (records.Count == 0)
        {
            throw new ImportFileException("Nenhum cabeçalho CSV foi encontrado.");
        }

        var header = records[0];
        var videoAliases = CsvFieldMeta.Aliases(CsvField.VideoId);
        var titleAliases = CsvFieldMeta.Aliases(CsvField.Title);

        // Alguns arquivos do YouTube Takeout incluem metadados da playlist acima da tabela de vídeos.
        var hasMetadata = header.Any(h => TextLogic.Folded(h) == "playlist id");
        var secondHeader = -1;
        if (hasMetadata && header.All(h => !videoAliases.Contains(TextLogic.Folded(h))))
        {
            for (var r = 0; r < records.Count; r++)
            {
                if (records[r].Any(cell => videoAliases.Contains(TextLogic.Folded(cell))))
                {
                    secondHeader = r;
                    break;
                }
            }
        }

        var start = Math.Max(secondHeader, 0);
        var nameIndex = -1;
        for (var i = 0; i < header.Count; i++)
        {
            if (titleAliases.Contains(TextLogic.Folded(header[i])))
            {
                nameIndex = i;
                break;
            }
        }

        var playlistName = string.Empty;
        if (secondHeader > 1 && nameIndex >= 0 && nameIndex < records[1].Count)
        {
            playlistName = SanitizeText(records[1][nameIndex]);
        }

        var rows = records.Skip(start + 1).ToList();
        ValidateImportSize(1, rows.Count);

        var rawCols = records[start];
        var width = Math.Max(rawCols.Count, rows.Max(r => r.Count));
        var columns = new List<string>(width);
        for (var i = 0; i < width; i++)
        {
            columns.Add(i < rawCols.Count ? SanitizeText(rawCols[i]) : string.Empty);
        }

        return new ImportCsv(playlistName.Length > 0 ? playlistName : fallback, columns, rows);
    }

    private static char DetectCsvDelimiter(string body)
    {
        var quoted = false;
        var commas = 0;
        var semis = 0;
        var tabs = 0;

        foreach (var ch in body)
        {
            if (ch == '"') quoted = !quoted;
            if (!quoted && ch is '\n' or '\r') break;
            if (!quoted)
            {
                if (ch == ',') commas++;
                else if (ch == ';') semis++;
                else if (ch == '\t') tabs++;
            }
        }

        if (semis > commas && semis >= tabs) return ';';
        if (tabs > commas && tabs > semis) return '\t';
        return ',';
    }

    private static List<List<string>> ParseCsvRecords(string body, char delimiter)
    {
        var rows = new List<List<string>>();
        var fields = new List<string>();
        var field = new StringBuilder();
        var quoted = false;
        var closed = false;

        void EndField()
        {
            if (fields.Count >= ImportLimits.MaxCsvColumns)
            {
                throw new ImportFileException("Use um CSV com até 128 colunas.");
            }
            fields.Add(field.ToString());
            field.Clear();
            closed = false;
        }

        void EndRow()
        {
            EndField();
            if (fields.Any(f => !string.IsNullOrWhiteSpace(f)))
            {
                rows.Add([.. fields]);
            }
            fields.Clear();
            if (rows.Count > ImportLimits.MaxEntries + 4)
            {
                throw new ImportFileException("O CSV contém mais de 20 mil faixas.");
            }
        }

        var index = 0;
        while (index < body.Length)
        {
            var ch = body[index++];
            if (quoted && ch == '"' && index < body.Length && body[index] == '"')
            {
                field.Append('"');
                index++;
            }
            else if (quoted && ch == '"')
            {
                quoted = false;
                closed = true;
            }
            else if (quoted)
            {
                field.Append(ch);
            }
            else if (ch == delimiter)
            {
                EndField();
            }
            else if (ch is '\n' or '\r')
            {
                if (ch == '\r' && index < body.Length && body[index] == '\n') index++;
                EndRow();
            }
            else if (ch == '"' && field.Length == 0 && !closed)
            {
                quoted = true;
            }
            else if (closed && char.IsWhiteSpace(ch))
            {
                // Ignora espaços após aspas de fechamento.
            }
            else if (closed || ch == '"')
            {
                throw new ImportFileException("Confira as aspas e o separador do CSV.");
            }
            else
            {
                field.Append(ch);
            }
        }

        if (quoted)
        {
            throw new ImportFileException("Há um campo CSV com aspas abertas.");
        }
        if (field.Length > 0 || fields.Count > 0 || closed)
        {
            EndRow();
        }
        return rows;
    }

    internal static string ReadRawString(JsonElement obj, string key) =>
        obj.TryGetProperty(key, out var el) && el.ValueKind == JsonValueKind.String
            ? el.GetString() ?? string.Empty
            : string.Empty;

    internal static string ReadSanitizedString(JsonElement obj, string key) =>
        SanitizeText(ReadRawString(obj, key));

    internal static long ReadNonNegativeLong(JsonElement obj, string key)
    {
        if (!obj.TryGetProperty(key, out var el)) return 0;
        if (el.ValueKind == JsonValueKind.Number && el.TryGetInt64(out var val))
        {
            return Math.Max(0, val);
        }
        if (el.ValueKind == JsonValueKind.Number && el.TryGetDouble(out var dbl) && double.IsFinite(dbl))
        {
            return Math.Max(0, (long)dbl);
        }
        return 0;
    }
}

public static class ImportBackupCodec
{
    public static string WritePortable(IReadOnlyList<ImportedPlaylist> lists) =>
        Encode(lists, includeLocalIds: false);

    public static List<ImportedPlaylist> ReadPortable(byte[] bytes)
    {
        var body = PlaylistImportParser.DecodeImportBytes(bytes, legacy: false);
        PlaylistImportParser.LimitJsonDepth(body);
        var lists = Decode(body, includeLocalIds: false);
        PlaylistImportParser.ValidateImportSize(lists.Count, lists.Sum(l => l.Entries.Count));
        return lists;
    }

    public static string Encode(IReadOnlyList<ImportedPlaylist> lists, bool includeLocalIds)
    {
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms, new JsonWriterOptions
        {
            Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
            Indented = false,
        }))
        {
            writer.WriteStartObject();
            writer.WriteString("format", ImportLimits.BackupFormat);
            writer.WriteNumber("version", ImportLimits.BackupVersion);
            writer.WritePropertyName("playlists");
            writer.WriteStartArray();
            foreach (var list in lists)
            {
                var safeName = PlaylistImportParser.SanitizeText(list.Name);
                if (safeName.Length == 0) safeName = "Playlist importada";
                var safeId = PlaylistImportParser.IsValidBackupId(list.Id)
                    ? list.Id
                    : Guid.NewGuid().ToString("D");

                writer.WriteStartObject();
                writer.WriteString("id", safeId);
                writer.WriteString("name", safeName);
                writer.WritePropertyName("entries");
                writer.WriteStartArray();
                foreach (var entry in list.Entries)
                {
                    writer.WriteStartObject();
                    writer.WritePropertyName("track");
                    WriteTrack(writer, entry.Track);
                    if (entry.Choice is not null)
                    {
                        writer.WritePropertyName("recording");
                        WriteTrack(writer, entry.Choice.Recording);
                        if (includeLocalIds)
                        {
                            var safeSongId = PlaylistImportParser.SanitizeSongId(entry.Choice.SongId);
                            writer.WriteString("songId", safeSongId);
                        }
                    }
                    writer.WriteEndObject();
                }
                writer.WriteEndArray();
                writer.WriteEndObject();
            }
            writer.WriteEndArray();
            writer.WriteEndObject();
        }

        var json = Encoding.UTF8.GetString(ms.ToArray());
        if (ReplaySanitizer.ContainsSensitiveLeak(json))
        {
            throw new ImportFileException("O conteúdo contém dados sensíveis ou caminhos privados e foi bloqueado.");
        }
        return json;
    }

    public static List<ImportedPlaylist> Decode(string body, bool includeLocalIds)
    {
        if (string.IsNullOrWhiteSpace(body))
        {
            throw new ImportFileException("Este arquivo não é um backup compatível do Ouvira.");
        }

        PlaylistImportParser.LimitJsonDepth(body);
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            throw new ImportFileException("Este arquivo não é um backup compatível do Ouvira.");
        }

        using (doc)
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                throw new ImportFileException("Este arquivo não é um backup compatível do Ouvira.");
            }

            var format = PlaylistImportParser.ReadRawString(root, "format").Trim();
            var version = root.TryGetProperty("version", out var vEl) && vEl.ValueKind == JsonValueKind.Number && vEl.TryGetInt32(out var v)
                ? v
                : 0;
            if (format != ImportLimits.BackupFormat || version != ImportLimits.BackupVersion)
            {
                throw new ImportFileException("Este arquivo não é um backup compatível do Ouvira.");
            }

            if (!root.TryGetProperty("playlists", out var playlistsEl) || playlistsEl.ValueKind != JsonValueKind.Array)
            {
                throw new ImportFileException("Este arquivo não é um backup compatível do Ouvira.");
            }

            var playlistCount = playlistsEl.GetArrayLength();
            if (playlistCount == 0) return [];
            if (playlistCount > ImportLimits.MaxLists)
            {
                throw new ImportFileException("O backup contém mais de 200 playlists.");
            }

            long total = 0;
            var result = new List<ImportedPlaylist>(playlistCount);
            var seenIds = new HashSet<string>(StringComparer.Ordinal);

            foreach (var plEl in playlistsEl.EnumerateArray())
            {
                if (plEl.ValueKind != JsonValueKind.Object)
                {
                    throw new ImportFileException("Uma playlist do backup contém dados inválidos.");
                }
                var id = PlaylistImportParser.ReadRawString(plEl, "id").Trim();
                if (!plEl.TryGetProperty("entries", out var entriesEl) || entriesEl.ValueKind != JsonValueKind.Array)
                {
                    throw new ImportFileException("Uma playlist do backup contém dados inválidos.");
                }

                var rowsCount = entriesEl.GetArrayLength();
                total += rowsCount;
                if (total > ImportLimits.MaxEntries || rowsCount == 0 || !PlaylistImportParser.IsValidBackupId(id))
                {
                    throw new ImportFileException("Uma playlist do backup contém dados inválidos.");
                }
                if (!seenIds.Add(id))
                {
                    throw new ImportFileException("O backup repete uma playlist.");
                }

                var name = PlaylistImportParser.ReadSanitizedString(plEl, "name");
                if (name.Length == 0) name = "Playlist importada";

                var entries = new List<ImportEntry>(rowsCount);
                foreach (var rowEl in entriesEl.EnumerateArray())
                {
                    if (rowEl.ValueKind != JsonValueKind.Object ||
                        !rowEl.TryGetProperty("track", out var trackEl) ||
                        trackEl.ValueKind != JsonValueKind.Object)
                    {
                        throw new ImportFileException("Uma playlist do backup contém dados inválidos.");
                    }

                    ImportChoice? choice = null;
                    if (rowEl.TryGetProperty("recording", out var recEl) && recEl.ValueKind == JsonValueKind.Object)
                    {
                        var songId = includeLocalIds
                            ? PlaylistImportParser.SanitizeSongId(PlaylistImportParser.ReadRawString(rowEl, "songId"))
                            : string.Empty;
                        choice = new ImportChoice(songId, ReadTrack(recEl));
                    }

                    entries.Add(new ImportEntry(ReadTrack(trackEl), choice));
                }

                result.Add(new ImportedPlaylist(id, name, entries));
            }

            return result;
        }
    }

    internal static void WriteTrack(Utf8JsonWriter writer, ImportTrack track)
    {
        writer.WriteStartObject();
        writer.WriteString("title", PlaylistImportParser.SanitizeText(track.Title));
        writer.WriteString("artist", PlaylistImportParser.SanitizeText(track.Artist));
        writer.WriteString("album", PlaylistImportParser.SanitizeText(track.Album));
        writer.WriteNumber("duration", Math.Max(0, track.Duration));
        writer.WriteString("reference", PlaylistImportParser.SanitizeReference(track.Reference));
        writer.WriteString("fileName", PlaylistImportParser.SanitizeFileName(track.FileName));
        writer.WriteEndObject();
    }

    internal static ImportTrack ReadTrack(JsonElement obj) => new(
        Title: PlaylistImportParser.ReadSanitizedString(obj, "title"),
        Artist: PlaylistImportParser.ReadSanitizedString(obj, "artist"),
        Album: PlaylistImportParser.ReadSanitizedString(obj, "album"),
        Duration: PlaylistImportParser.ReadNonNegativeLong(obj, "duration"),
        Reference: PlaylistImportParser.SanitizeReference(PlaylistImportParser.ReadRawString(obj, "reference")),
        FileName: PlaylistImportParser.SanitizeFileName(PlaylistImportParser.ReadRawString(obj, "fileName")));
}

public sealed class ImportLibraryDocument
{
    public int SchemaVersion { get; set; } = 1;
    public Dictionary<string, string> Scopes { get; set; } = new(StringComparer.Ordinal);
}

public sealed class ImportLibraryEngine
{
    private readonly Dictionary<string, List<ImportedPlaylist>> _scopes = new(StringComparer.Ordinal);

    public IReadOnlyList<ImportedPlaylist> Load(string scopeKey)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        return _scopes.TryGetValue(key, out var lists) ? [.. lists] : [];
    }

    public IReadOnlyList<ImportedPlaylist> Add(string scopeKey, ImportedPlaylist playlist)
    {
        ArgumentNullException.ThrowIfNull(playlist);
        return Update(scopeKey, current =>
            current.Any(p => p.Id == playlist.Id) ? current : [.. current, playlist]);
    }

    public IReadOnlyList<ImportedPlaylist> Choose(string scopeKey, string playlistId, int position, ImportChoice? choice)
    {
        return Update(scopeKey, current =>
            current.Select(list =>
            {
                if (list.Id != playlistId) return list;
                if (position < 0 || position >= list.Entries.Count) return list;
                var entries = list.Entries.ToList();
                var safeChoice = choice is null
                    ? null
                    : new ImportChoice(PlaylistImportParser.SanitizeSongId(choice.SongId), SanitizeTrack(choice.Recording));
                entries[position] = entries[position] with { Choice = safeChoice };
                return list with { Entries = entries };
            }).ToList());
    }

    public IReadOnlyList<ImportedPlaylist> Remove(string scopeKey, string playlistId)
    {
        return Update(scopeKey, current => current.Where(p => p.Id != playlistId).ToList());
    }

    public IReadOnlyList<ImportedPlaylist> Restore(string scopeKey, IReadOnlyList<ImportedPlaylist> backup)
    {
        ArgumentNullException.ThrowIfNull(backup);
        return Update(scopeKey, current =>
        {
            var merged = current.ToList();
            var contents = new HashSet<string>(current.Select(ContentSignature), StringComparer.Ordinal);
            var ids = new HashSet<string>(current.Select(p => p.Id), StringComparer.Ordinal);

            foreach (var list in backup)
            {
                var sig = ContentSignature(list);
                if (!contents.Add(sig)) continue;
                var id = ids.Contains(list.Id) || !PlaylistImportParser.IsValidBackupId(list.Id)
                    ? Guid.NewGuid().ToString("D")
                    : list.Id;
                ids.Add(id);
                merged.Add(list with { Id = id });
            }
            return merged;
        });
    }

    public ImportLibraryDocument ExportDocument()
    {
        var doc = new ImportLibraryDocument { SchemaVersion = 1 };
        foreach (var (rawKey, lists) in _scopes)
        {
            if (lists.Count == 0) continue;
            var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
            var encoded = ImportBackupCodec.Encode(lists, includeLocalIds: true);
            if (Encoding.UTF8.GetByteCount(encoded) > ImportLimits.MaxBytes)
            {
                throw new ImportFileException("O catálogo importado ultrapassa 8 MB.");
            }
            doc.Scopes[key] = encoded;
        }
        return doc;
    }

    public void LoadDocument(ImportLibraryDocument? doc)
    {
        _scopes.Clear();
        if (doc?.Scopes is null) return;
        foreach (var (rawKey, encoded) in doc.Scopes)
        {
            if (string.IsNullOrWhiteSpace(encoded)) continue;
            try
            {
                var key = ReplaySanitizer.SanitizeScopeKey(rawKey);
                var decoded = ImportBackupCodec.Decode(encoded, includeLocalIds: true);
                if (decoded.Count > 0) _scopes[key] = decoded;
            }
            catch
            {
                // Ignora entrada corrompida sem comprometer outros escopos.
            }
        }
    }

    private IReadOnlyList<ImportedPlaylist> Update(
        string scopeKey,
        Func<List<ImportedPlaylist>, List<ImportedPlaylist>> transform)
    {
        var key = ReplaySanitizer.SanitizeScopeKey(scopeKey);
        var current = _scopes.TryGetValue(key, out var existing) ? [.. existing] : new List<ImportedPlaylist>();
        var next = transform(current);

        if (next.Count > 0)
        {
            var totalEntries = next.Sum(l => l.Entries.Count);
            PlaylistImportParser.ValidateImportSize(next.Count, totalEntries);
            var encoded = ImportBackupCodec.Encode(next, includeLocalIds: true);
            if (Encoding.UTF8.GetByteCount(encoded) > ImportLimits.MaxBytes)
            {
                throw new ImportFileException("O catálogo importado ultrapassa 8 MB.");
            }
            _scopes[key] = next;
        }
        else
        {
            _scopes.Remove(key);
        }

        return [.. next];
    }

    private static ImportTrack SanitizeTrack(ImportTrack track) => new(
        Title: PlaylistImportParser.SanitizeText(track.Title),
        Artist: PlaylistImportParser.SanitizeText(track.Artist),
        Album: PlaylistImportParser.SanitizeText(track.Album),
        Duration: Math.Max(0, track.Duration),
        Reference: PlaylistImportParser.SanitizeReference(track.Reference),
        FileName: PlaylistImportParser.SanitizeFileName(track.FileName));

    private static string ContentSignature(ImportedPlaylist list)
    {
        // Espelha ImportedPlaylist.withoutLocalIds() do Android (ignora id da playlist e songId local).
        var normalized = new ImportedPlaylist(
            Id: "00000000-0000-0000-0000-000000000000",
            Name: PlaylistImportParser.SanitizeText(list.Name),
            Entries: list.Entries.Select(e => e with
            {
                Choice = e.Choice is null ? null : e.Choice with { SongId = string.Empty },
            }).ToList());
        return ImportBackupCodec.Encode([normalized], includeLocalIds: false);
    }
}

public enum ImportMatchKind
{
    Found,
    Review,
    Missing,
    Unavailable,
}

public sealed record ImportMatch(
    ImportMatchKind Kind,
    LocalTrack? Track = null,
    IReadOnlyList<LocalTrack>? Suggestions = null);

public sealed record ImportQueuePlan(
    IReadOnlyList<LocalTrack> PlayableTracks,
    int TotalEntries,
    int FoundCount,
    int ReviewCount,
    int MissingCount,
    int UnavailableCount)
{
    public int SkippedCount => TotalEntries - PlayableTracks.Count;
}

public sealed partial class ImportMatcher
{
    [GeneratedRegex(@"\s+")]
    private static partial Regex WhitespaceRegex();

    [GeneratedRegex(@"\b(?:live|ao vivo|acoustic|acustico|remix|remaster(?:ed)?|radio edit|explicit)\b")]
    private static partial Regex AlternateVersionRegex();

    private readonly List<LocalTrack> _available;
    private readonly Dictionary<string, LocalTrack> _byId;
    private readonly Dictionary<LocalTrack, ImportTrack> _recordings;
    private readonly Dictionary<string, List<LocalTrack>> _byTitle;
    private readonly Dictionary<string, List<LocalTrack>> _byFile;
    private readonly Dictionary<string, List<LocalTrack>> _byBaseTitle;
    private readonly Dictionary<LocalTrack, string> _fileNames;
    private readonly Dictionary<LocalTrack, (string Title, string Artist, string Album, string Key)> _searchKeys;

    public ImportMatcher(IReadOnlyList<LocalTrack> library, Func<LocalTrack, bool>? isAvailable = null)
    {
        isAvailable ??= t => t.Available && !string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase);
        _available = library
            .Where(isAvailable)
            .ToList();

        _byId = new Dictionary<string, LocalTrack>(StringComparer.Ordinal);
        _recordings = new Dictionary<LocalTrack, ImportTrack>(_available.Count);
        _byTitle = new Dictionary<string, List<LocalTrack>>(StringComparer.Ordinal);
        _byFile = new Dictionary<string, List<LocalTrack>>(StringComparer.Ordinal);
        _byBaseTitle = new Dictionary<string, List<LocalTrack>>(StringComparer.Ordinal);
        _fileNames = new Dictionary<LocalTrack, string>(_available.Count);
        _searchKeys = new Dictionary<LocalTrack, (string, string, string, string)>(_available.Count);

        foreach (var track in _available)
        {
            if (!_byId.ContainsKey(track.RecordingId)) _byId[track.RecordingId] = track;
            _recordings[track] = ToRecording(track);

            var titleKey = MatchKey(track.OriginalMetadata.Title);
            AddToGroup(_byTitle, titleKey, track);
            AddToGroup(_byBaseTitle, BaseTitle(titleKey), track);

            var fileName = ExtractSafeFileName(track.FilePath);
            _fileNames[track] = fileName;
            if (fileName.Length > 0) AddToGroup(_byFile, MatchKey(fileName), track);

            var title = track.Title;
            var artist = track.Artist;
            var album = track.Album;
            _searchKeys[track] = (title, artist, album, MatchKey($"{title} {artist} {album} {fileName}"));
        }
    }

    public static ImportChoice AsChoice(LocalTrack track) => new(
        PlaylistImportParser.SanitizeSongId(track.RecordingId),
        ToRecording(track));

    public ImportMatch Match(ImportEntry entry)
    {
        if (entry.Choice is not null)
        {
            if (!string.IsNullOrEmpty(entry.Choice.SongId) && _byId.TryGetValue(entry.Choice.SongId, out var selected))
            {
                return new ImportMatch(ImportMatchKind.Found, selected);
            }
            var recSuggestions = Candidates(entry.Choice.Recording);
            var confirmedRec = recSuggestions.Where(t => Confirms(entry.Choice.Recording, _recordings[t])).ToList();
            if (confirmedRec.Count == 1)
            {
                return new ImportMatch(ImportMatchKind.Found, confirmedRec[0]);
            }
            return new ImportMatch(ImportMatchKind.Unavailable, Suggestions: recSuggestions.Take(ImportLimits.MaxSearchResults).ToList());
        }

        var suggestions = Candidates(entry.Track);
        var exact = suggestions.Where(t => Confirms(entry.Track, _recordings[t])).ToList();
        if (exact.Count == 1)
        {
            return new ImportMatch(ImportMatchKind.Found, exact[0]);
        }
        if (suggestions.Count > 0)
        {
            return new ImportMatch(ImportMatchKind.Review, Suggestions: suggestions.Take(ImportLimits.MaxSearchResults).ToList());
        }
        return new ImportMatch(ImportMatchKind.Missing);
    }

    public List<ImportMatch> MatchAll(ImportedPlaylist playlist) =>
        playlist.Entries.Select(Match).ToList();

    public ImportQueuePlan BuildQueuePlan(ImportedPlaylist playlist, Func<LocalTrack, bool>? isAuthorizedLocal = null)
    {
        var matches = MatchAll(playlist);
        var auth = isAuthorizedLocal ?? (t => t.Available && !string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase));
        var playable = new List<LocalTrack>();
        var found = 0;
        var review = 0;
        var missing = 0;
        var unavailable = 0;

        foreach (var match in matches)
        {
            switch (match.Kind)
            {
                case ImportMatchKind.Found:
                    found++;
                    if (match.Track is not null && auth(match.Track))
                    {
                        playable.Add(match.Track);
                    }
                    break;
                case ImportMatchKind.Review:
                    review++;
                    break;
                case ImportMatchKind.Missing:
                    missing++;
                    break;
                case ImportMatchKind.Unavailable:
                    unavailable++;
                    break;
            }
        }

        return new ImportQueuePlan(playable, playlist.Entries.Count, found, review, missing, unavailable);
    }

    public List<LocalTrack> Search(string? query)
    {
        var words = MatchKey(query).Split(' ', StringSplitOptions.RemoveEmptyEntries);
        var results = new List<LocalTrack>(Math.Min(_available.Count, ImportLimits.MaxSearchResults));
        foreach (var track in _available)
        {
            if (words.Length > 0)
            {
                var title = track.Title;
                var artist = track.Artist;
                var album = track.Album;
                var cached = _searchKeys[track];
                string hay;
                if (string.Equals(cached.Title, title, StringComparison.Ordinal) &&
                    string.Equals(cached.Artist, artist, StringComparison.Ordinal) &&
                    string.Equals(cached.Album, album, StringComparison.Ordinal))
                {
                    hay = cached.Key;
                }
                else
                {
                    hay = MatchKey($"{title} {artist} {album} {_fileNames[track]}");
                    _searchKeys[track] = (title, artist, album, hay);
                }

                var allPresent = true;
                foreach (var w in words)
                {
                    if (!hay.Contains(w, StringComparison.Ordinal))
                    {
                        allPresent = false;
                        break;
                    }
                }
                if (!allPresent) continue;
            }
            results.Add(track);
            if (results.Count >= ImportLimits.MaxSearchResults) break;
        }
        return results;
    }

    private List<LocalTrack> Candidates(ImportTrack track)
    {
        var result = new List<LocalTrack>();
        var seen = new HashSet<string>(StringComparer.Ordinal);

        void AddRange(Dictionary<string, List<LocalTrack>> map, string key)
        {
            if (key.Length == 0 || !map.TryGetValue(key, out var group)) return;
            foreach (var t in group)
            {
                if (seen.Add(t.RecordingId)) result.Add(t);
            }
        }

        var dot = track.FileName.LastIndexOf('.');
        var fileBase = dot > 0 ? track.FileName[..dot] : track.FileName;
        var titleKey = MatchKey(track.Title);

        AddRange(_byTitle, titleKey);
        AddRange(_byTitle, MatchKey(fileBase));
        AddRange(_byFile, MatchKey(track.FileName));
        if (titleKey.Length > 0) AddRange(_byBaseTitle, BaseTitle(titleKey));
        return result;
    }

    private static bool Confirms(ImportTrack wanted, ImportTrack offered)
    {
        var wantedTitle = MatchKey(wanted.Title);
        var wantedArtist = MatchKey(wanted.Artist);
        if (wantedTitle.Length == 0 || wantedTitle != MatchKey(offered.Title)) return false;
        if (wantedArtist.Length == 0 || wantedArtist != MatchKey(offered.Artist)) return false;

        var wantedAlbum = MatchKey(wanted.Album);
        var offeredAlbum = MatchKey(offered.Album);
        if (wantedAlbum.Length > 0 && offeredAlbum.Length > 0 && wantedAlbum != offeredAlbum) return false;

        if (wantedAlbum.Length == 0)
        {
            foreach (Match m in AlternateVersionRegex().Matches(offeredAlbum))
            {
                if (!wantedTitle.Contains(m.Value, StringComparison.Ordinal)) return false;
            }
        }

        if (wanted.Duration > 0 && offered.Duration > 0 && Math.Abs(wanted.Duration - offered.Duration) > 3_000)
        {
            return false;
        }
        return true;
    }

    private static ImportTrack ToRecording(LocalTrack track)
    {
        var metadata = track.OriginalMetadata;
        var artist = metadata.Artist is "Artista desconhecido" or "Google Drive"
            ? string.Empty
            : PlaylistImportParser.SanitizeText(metadata.Artist);
        var album = metadata.Album is "Sem álbum" or "Álbum desconhecido"
            ? string.Empty
            : PlaylistImportParser.SanitizeText(metadata.Album);
        return new ImportTrack(
            Title: PlaylistImportParser.SanitizeText(metadata.Title),
            Artist: artist,
            Album: album,
            Duration: Math.Max(0, track.DurationMs));
    }

    private static string MatchKey(string? value)
    {
        var folded = TextLogic.Folded(value);
        if (folded.Length == 0) return string.Empty;
        return WhitespaceRegex().Replace(folded, " ").Trim();
    }

    private static string BaseTitle(string title)
    {
        var idxParen = title.IndexOf(" (", StringComparison.Ordinal);
        if (idxParen >= 0) title = title[..idxParen];
        var idxBracket = title.IndexOf(" [", StringComparison.Ordinal);
        if (idxBracket >= 0) title = title[..idxBracket];
        var idxDash = title.IndexOf(" - ", StringComparison.Ordinal);
        if (idxDash >= 0) title = title[..idxDash];
        return title;
    }

    private static string ExtractSafeFileName(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return string.Empty;
        var lastSep = path.LastIndexOfAny(['/', '\\']);
        var name = lastSep >= 0 ? path[(lastSep + 1)..] : path;
        return PlaylistImportParser.SanitizeFileName(name);
    }

    private static void AddToGroup(Dictionary<string, List<LocalTrack>> map, string key, LocalTrack track)
    {
        if (key.Length == 0) return;
        if (!map.TryGetValue(key, out var list))
        {
            list = [];
            map[key] = list;
        }
        list.Add(track);
    }
}
