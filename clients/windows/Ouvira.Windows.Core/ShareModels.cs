using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public sealed record SyncGroup(
    Guid Id,
    string Name,
    Guid? ParentId,
    string? Role,
    int MemberCount);

public sealed record SharedSelectionSummary(
    Guid Id,
    string Name,
    int Count,
    bool Mine,
    bool CanRemove);

public sealed record SharedSelectionItem(
    string Title,
    string Artist,
    string Album,
    long DurationMs);

public sealed record SharedSelectionBody(
    IReadOnlyList<SharedSelectionItem> Items);

public sealed record SharedSelectionDetail(
    Guid Id,
    string Name,
    SharedSelectionBody Body,
    bool Mine,
    bool CanRemove);

public sealed record PendingSharePublish(
    Guid UserId,
    Guid ProfileId,
    Guid DeviceId,
    Guid GroupId,
    Guid ShareId,
    string Name,
    string BodyJson,
    SharedSelectionBody Body,
    DateTimeOffset CreatedAtUtc);

public sealed record SharedSelectionMatchItem(
    SharedSelectionItem Item,
    LocalTrack? LocalTrack,
    string Status,
    string Detail);

public sealed record SharedSelectionPreview(
    SharedSelectionDetail Selection,
    IReadOnlyList<SharedSelectionMatchItem> Items,
    int MatchedCount,
    int UnavailableCount,
    int AmbiguousCount,
    int UnauthorizedCount)
{
    public bool CanApplyCleanly =>
        Selection.Body.Items.Count > 0 &&
        MatchedCount == Selection.Body.Items.Count &&
        UnavailableCount == 0 &&
        AmbiguousCount == 0 &&
        UnauthorizedCount == 0;
}

public sealed record SharedSelectionApplyResult(
    bool Applied,
    string Message,
    SharedSelectionPreview Preview);

/// <summary>
/// Codificação, decodificação e validação estrita de seleções compartilhadas (docs/contrato-0.2.4.md).
/// Espelha ouvira.collection_text e ouvira.collection_ref de backend/ouvira/004_collection.sql.
/// </summary>
public static partial class ShareBodyCodec
{
    public const int MinItems = 1;
    public const int MaxItems = 500;
    public const int MaxBodyBytes = 256 * 1024;
    public const int MinNameLength = 1;
    public const int MaxNameLength = 64;
    public const int MaxMetadataLength = 200;
    public const long MaxDurationMs = 604_800_000L;

    private static readonly HashSet<string> RootKeys = new(StringComparer.Ordinal)
    {
        "items",
    };

    private static readonly HashSet<string> ItemKeys = new(StringComparer.Ordinal)
    {
        "title", "artist", "album", "durationMs",
    };

    // Regras de ouvira.sync_text (002_sync.sql) + ouvira.collection_text (004_collection.sql).
    [GeneratedRegex(@"[\u0000-\u001F\u007F\\]")]
    private static partial Regex ControlOrBackslashRegex();

    [GeneratedRegex(@"(?:^|\s)/\S")]
    private static partial Regex LeadingSlashTokenRegex();

    [GeneratedRegex(@"[^\s@]+@[^\s@]+")]
    private static partial Regex EmailRegex();

    [GeneratedRegex(@"[a-z][a-z0-9+.-]*://", RegexOptions.IgnoreCase)]
    private static partial Regex SchemeUriRegex();

    [GeneratedRegex(@"\b(?:content|file|mailto|magnet|blob|urn|spotify):\S", RegexOptions.IgnoreCase)]
    private static partial Regex SpecialUriRegex();

    [GeneratedRegex(@"\bdata:[a-z]+/", RegexOptions.IgnoreCase)]
    private static partial Regex DataUriRegex();

    [GeneratedRegex(@"\bwww\.\S", RegexOptions.IgnoreCase)]
    private static partial Regex WwwRegex();

    [GeneratedRegex(@"\b(?:[a-z0-9-]+\.)+[a-z]{2,63}(?:[/?#]|$)", RegexOptions.IgnoreCase)]
    private static partial Regex DomainRegex();

    [GeneratedRegex(@"\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?:[/:]|$)")]
    private static partial Regex IpRegex();

    [GeneratedRegex(@"(?:^|\s)[^/\s]+/[^/\s]+/\S")]
    private static partial Regex MultiSlashPathRegex();

    [GeneratedRegex(@"\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b", RegexOptions.IgnoreCase)]
    private static partial Regex UuidRegex();

    [GeneratedRegex(@"\b(?:bearer\s|sb_(?:secret|publishable)_|eyj[a-z0-9_-]+\.[a-z0-9_-]+\.)", RegexOptions.IgnoreCase)]
    private static partial Regex TokenPrefixRegex();

    [GeneratedRegex(@"\b(?:access_token|refresh_token|id_token|api_key)[=:]", RegexOptions.IgnoreCase)]
    private static partial Regex TokenKeyRegex();

    [GeneratedRegex(@"\b[a-z]:[\\/]", RegexOptions.IgnoreCase)]
    private static partial Regex WindowsDrivePathRegex();

    [GeneratedRegex(@"\\\\\S")]
    private static partial Regex UncPathRegex();

    [GeneratedRegex(@"(?:^|[\s""'(])~?/(?:storage|sdcard|emulated|data|mnt|media|home|users|volumes|private|system|root|var|tmp|etc)(?:/|$)", RegexOptions.IgnoreCase)]
    private static partial Regex UnixPathRegex();

    [GeneratedRegex(@"[\\/][^\\/]*\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc|m3u8?)\s*$", RegexOptions.IgnoreCase)]
    private static partial Regex AudioFileExtRegex();

    public static bool ContainsForbiddenCollectionText(string? value)
    {
        if (string.IsNullOrEmpty(value)) return false;
        return ControlOrBackslashRegex().IsMatch(value)
            || LeadingSlashTokenRegex().IsMatch(value)
            || EmailRegex().IsMatch(value)
            || SchemeUriRegex().IsMatch(value)
            || SpecialUriRegex().IsMatch(value)
            || DataUriRegex().IsMatch(value)
            || WwwRegex().IsMatch(value)
            || DomainRegex().IsMatch(value)
            || IpRegex().IsMatch(value)
            || MultiSlashPathRegex().IsMatch(value)
            || UuidRegex().IsMatch(value)
            || TokenPrefixRegex().IsMatch(value)
            || TokenKeyRegex().IsMatch(value)
            || WindowsDrivePathRegex().IsMatch(value)
            || UncPathRegex().IsMatch(value)
            || UnixPathRegex().IsMatch(value)
            || AudioFileExtRegex().IsMatch(value)
            || SyncQueueCodec.ContainsForbiddenText(value);
    }

    public static void ValidateShareName(string? name)
    {
        if (name is null || string.IsNullOrWhiteSpace(name))
        {
            throw new SyncValidationException("Informe um nome para a seleção compartilhada.");
        }
        var trimmed = name.Trim();
        if (trimmed.Length < MinNameLength || trimmed.Length > MaxNameLength)
        {
            throw new SyncValidationException($"O nome da seleção deve ter entre {MinNameLength} e {MaxNameLength} caracteres.");
        }
        if (ContainsForbiddenCollectionText(trimmed))
        {
            throw new SyncValidationException("O nome da seleção não pode conter links, caminhos, e-mails, UUIDs ou tokens.");
        }
    }

    public static SharedSelectionBody BuildFromQueue(IReadOnlyList<QueueOccurrence> queue)
    {
        if (queue is null || queue.Count < MinItems)
        {
            throw new SyncValidationException("A fila precisa ter pelo menos 1 faixa para compartilhar.");
        }
        if (queue.Count > MaxItems)
        {
            throw new SyncValidationException($"A seleção excede o limite de {MaxItems} faixas.");
        }

        var items = new List<SharedSelectionItem>(queue.Count);
        foreach (var occ in queue)
        {
            var title = (occ.Title ?? string.Empty).Trim();
            var artist = (occ.Artist ?? string.Empty).Trim();
            var album = (occ.Album ?? string.Empty).Trim();
            var durationMs = Math.Clamp(occ.DurationMs, 0L, MaxDurationMs);
            items.Add(new SharedSelectionItem(title, artist, album, durationMs));
        }

        var body = new SharedSelectionBody(items);
        ValidateBody(body);
        _ = SerializeBody(body); // Garante limite de 256 KiB já na construção.
        return body;
    }

    public static void ValidateBody(SharedSelectionBody body)
    {
        if (body is null || body.Items is null || body.Items.Count < MinItems || body.Items.Count > MaxItems)
        {
            throw new SyncValidationException($"A seleção deve conter entre {MinItems} e {MaxItems} faixas.");
        }

        for (var i = 0; i < body.Items.Count; i++)
        {
            var item = body.Items[i];
            if (item is null) throw new SyncValidationException($"Item {i} nulo na seleção.");
            ValidateCollectionText(item.Title, $"items[{i}].title", required: true);
            ValidateCollectionText(item.Artist, $"items[{i}].artist", required: false);
            ValidateCollectionText(item.Album, $"items[{i}].album", required: false);
            if (item.DurationMs < 0 || item.DurationMs > MaxDurationMs)
            {
                throw new SyncValidationException($"Duração fora do limite permitido em items[{i}].durationMs.");
            }
        }
    }

    private static void ValidateCollectionText(string? value, string field, bool required)
    {
        if (value is null)
        {
            throw new SyncValidationException($"Campo {field} não pode ser nulo.");
        }
        if (required && string.IsNullOrWhiteSpace(value))
        {
            throw new SyncValidationException($"Campo {field} é obrigatório.");
        }
        if (value.Length > MaxMetadataLength)
        {
            throw new SyncValidationException($"Campo {field} excede {MaxMetadataLength} caracteres.");
        }
        if (ContainsForbiddenCollectionText(value))
        {
            throw new SyncValidationException($"Campo {field} não pode conter links, caminhos, e-mails, UUIDs ou tokens.");
        }
    }

    public static string SerializeBody(SharedSelectionBody body)
    {
        ValidateBody(body);
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            WriteBody(writer, body);
        }
        var bytes = ms.ToArray();
        if (bytes.Length > MaxBodyBytes)
        {
            throw new SyncValidationException($"A seleção excede o limite de {MaxBodyBytes / 1024} KiB.");
        }
        return Encoding.UTF8.GetString(bytes);
    }

    public static void WriteBody(Utf8JsonWriter writer, SharedSelectionBody body)
    {
        ValidateBody(body);
        writer.WriteStartObject();
        writer.WritePropertyName("items");
        writer.WriteStartArray();
        foreach (var item in body.Items)
        {
            writer.WriteStartObject();
            writer.WriteString("title", item.Title);
            writer.WriteString("artist", item.Artist);
            writer.WriteString("album", item.Album);
            writer.WriteNumber("durationMs", item.DurationMs);
            writer.WriteEndObject();
        }
        writer.WriteEndArray();
        writer.WriteEndObject();
    }

    public static SharedSelectionBody ParseAndValidateBody(string json)
    {
        if (Encoding.UTF8.GetByteCount(json) > MaxBodyBytes)
        {
            throw new SyncValidationException($"Corpo da seleção excede o limite de {MaxBodyBytes / 1024} KiB.");
        }
        using var doc = JsonDocument.Parse(json);
        return ParseAndValidateBody(doc.RootElement);
    }

    public static SharedSelectionBody ParseAndValidateBody(JsonElement root)
    {
        if (root.ValueKind != JsonValueKind.Object)
        {
            throw new SyncValidationException("O corpo da seleção deve ser um objeto JSON.");
        }

        if (Encoding.UTF8.GetByteCount(root.GetRawText()) > MaxBodyBytes)
        {
            throw new SyncValidationException($"Corpo da seleção excede o limite de {MaxBodyBytes / 1024} KiB.");
        }

        var seenRoot = new HashSet<string>(StringComparer.Ordinal);
        foreach (var prop in root.EnumerateObject())
        {
            if (!seenRoot.Add(prop.Name))
            {
                throw new SyncValidationException($"Campo duplicado na seleção: {prop.Name}.");
            }
            if (!RootKeys.Contains(prop.Name))
            {
                throw new SyncValidationException($"Campo extra não permitido na seleção: {prop.Name}.");
            }
        }

        if (!seenRoot.Contains("items"))
        {
            throw new SyncValidationException("Campo obrigatório ausente na seleção: items.");
        }

        var itemsEl = root.GetProperty("items");
        if (itemsEl.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("O campo items da seleção deve ser uma lista JSON.");
        }

        var items = new List<SharedSelectionItem>();
        var idx = 0;
        foreach (var itemEl in itemsEl.EnumerateArray())
        {
            if (itemEl.ValueKind != JsonValueKind.Object)
            {
                throw new SyncValidationException($"items[{idx}] da seleção deve ser um objeto JSON.");
            }

            var seenItem = new HashSet<string>(StringComparer.Ordinal);
            foreach (var prop in itemEl.EnumerateObject())
            {
                if (!seenItem.Add(prop.Name))
                {
                    throw new SyncValidationException($"Campo duplicado em items[{idx}]: {prop.Name}.");
                }
                if (!ItemKeys.Contains(prop.Name))
                {
                    throw new SyncValidationException($"Campo extra não permitido em items[{idx}]: {prop.Name}.");
                }
            }

            foreach (var req in ItemKeys)
            {
                if (!seenItem.Contains(req))
                {
                    throw new SyncValidationException($"Campo obrigatório ausente em items[{idx}]: {req}.");
                }
            }

            items.Add(new SharedSelectionItem(
                ReadStrictString(itemEl, "title"),
                ReadStrictString(itemEl, "artist"),
                ReadStrictString(itemEl, "album"),
                ReadStrictLong(itemEl, "durationMs")));
            idx++;
        }

        var body = new SharedSelectionBody(items);
        ValidateBody(body);
        return body;
    }

    public static SharedSelectionPreview MatchAgainstLibrary(
        SharedSelectionDetail selection,
        IReadOnlyList<LocalTrack> library,
        Func<LocalTrack, bool>? isAuthorizedLocal = null)
    {
        if (selection is null) throw new SyncValidationException("Seleção ausente.");
        ValidateBody(selection.Body);

        var authCheck = isAuthorizedLocal ?? (t => t.Available);
        var available = library.Where(t => t.Available && !string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase)).ToList();
        var results = new List<SharedSelectionMatchItem>(selection.Body.Items.Count);
        var matched = 0;
        var unavailable = 0;
        var ambiguous = 0;
        var unauthorized = 0;

        foreach (var item in selection.Body.Items)
        {
            var titleF = TextLogic.Folded(item.Title);
            var artistF = TextLogic.Folded(item.Artist);
            var albumF = TextLogic.Folded(item.Album);

            var exactMatches = available.Where(t =>
                TextLogic.Folded(t.OriginalMetadata.Title) == titleF &&
                TextLogic.Folded(t.OriginalMetadata.Artist) == artistF &&
                TextLogic.Folded(t.OriginalMetadata.Album) == albumF).ToList();

            if (exactMatches.Count == 1)
            {
                if (!authCheck(exactMatches[0]))
                {
                    unauthorized++;
                    results.Add(new SharedSelectionMatchItem(item, exactMatches[0], "unauthorized", "Reprodução local não autorizada ou arquivo inacessível."));
                    continue;
                }
                matched++;
                results.Add(new SharedSelectionMatchItem(item, exactMatches[0], "matched", "Correspondência exata."));
                continue;
            }
            if (exactMatches.Count > 1)
            {
                var byDur = exactMatches.Where(t => item.DurationMs > 0 && Math.Abs(t.DurationMs - item.DurationMs) <= 2000).ToList();
                if (byDur.Count == 1)
                {
                    if (!authCheck(byDur[0]))
                    {
                        unauthorized++;
                        results.Add(new SharedSelectionMatchItem(item, byDur[0], "unauthorized", "Reprodução local não autorizada ou arquivo inacessível."));
                        continue;
                    }
                    matched++;
                    results.Add(new SharedSelectionMatchItem(item, byDur[0], "matched", "Correspondência por metadados e duração."));
                }
                else
                {
                    ambiguous++;
                    results.Add(new SharedSelectionMatchItem(item, null, "ambiguous", $"{exactMatches.Count} faixas locais idênticas."));
                }
                continue;
            }

            var artistMatches = string.IsNullOrEmpty(artistF)
                ? []
                : available.Where(t =>
                    TextLogic.Folded(t.OriginalMetadata.Title) == titleF &&
                    TextLogic.Folded(t.OriginalMetadata.Artist) == artistF).ToList();

            if (artistMatches.Count == 1)
            {
                var candidate = artistMatches[0];
                if (item.DurationMs == 0 || candidate.DurationMs == 0 || Math.Abs(candidate.DurationMs - item.DurationMs) <= 2000)
                {
                    if (!authCheck(candidate))
                    {
                        unauthorized++;
                        results.Add(new SharedSelectionMatchItem(item, candidate, "unauthorized", "Reprodução local não autorizada ou arquivo inacessível."));
                        continue;
                    }
                    matched++;
                    results.Add(new SharedSelectionMatchItem(item, candidate, "matched", "Correspondência por título e artista."));
                    continue;
                }
            }
            else if (artistMatches.Count > 1)
            {
                ambiguous++;
                results.Add(new SharedSelectionMatchItem(item, null, "ambiguous", $"{artistMatches.Count} cópias possíveis na biblioteca."));
                continue;
            }

            var cloudOnly = library.Any(t =>
                string.Equals(t.AvailabilityStatus, "cloud_only", StringComparison.OrdinalIgnoreCase) &&
                TextLogic.Folded(t.OriginalMetadata.Title) == titleF &&
                TextLogic.Folded(t.OriginalMetadata.Artist) == artistF);
            unavailable++;
            results.Add(new SharedSelectionMatchItem(
                item,
                null,
                "unavailable",
                cloudOnly ? "Somente na nuvem (baixe localmente para tocar)." : "Não encontrada localmente."));
        }

        return new SharedSelectionPreview(selection, results, matched, unavailable, ambiguous, unauthorized);
    }

    private static string ReadStrictString(JsonElement obj, string name)
    {
        var el = obj.GetProperty(name);
        if (el.ValueKind != JsonValueKind.String)
        {
            throw new SyncValidationException($"Campo {name} deve ser texto.");
        }
        return el.GetString() ?? string.Empty;
    }

    private static long ReadStrictLong(JsonElement obj, string name)
    {
        var el = obj.GetProperty(name);
        if (el.ValueKind != JsonValueKind.Number || !el.TryGetInt64(out var value))
        {
            throw new SyncValidationException($"Campo {name} deve ser um número inteiro.");
        }
        return value;
    }
}
