using System.Text;
using System.Text.Json;

namespace Ouvira.Windows.Core;

public sealed record FriendSelection(
    string Format,
    int Version,
    string Name,
    SharedSelectionBody Body)
{
    public SharedSelectionDetail ToSelectionDetail() =>
        new(Guid.Empty, Name, Body, Mine: false, CanRemove: false);
}

public sealed record FriendSelectionExportPreview(
    FriendSelection Selection,
    string Json,
    int ByteCount);

/// <summary>
/// Codificação, decodificação e validação estrita de arquivos "Seleção para amigos v1" (.ouvira.json),
/// conforme docs/contrato-0.7.0.md. Reusa todas as regras de privacidade e limites de ShareBodyCodec (0.2.4).
/// </summary>
public static class FriendSelectionCodec
{
    public const string FormatId = "ouvira-selection";
    public const int FormatVersion = 1;
    public const string FileExtension = ".ouvira.json";
    public const int MaxFileBytes = ShareBodyCodec.MaxBodyBytes; // 256 KiB

    private static readonly UTF8Encoding StrictUtf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: true);

    private static readonly HashSet<string> RootKeys = new(StringComparer.Ordinal)
    {
        "format", "version", "name", "items",
    };

    private static readonly HashSet<string> ItemKeys = new(StringComparer.Ordinal)
    {
        "title", "artist", "album", "durationMs",
    };

    public static FriendSelectionExportPreview BuildExportPreview(string? name, IReadOnlyList<QueueOccurrence> queue)
    {
        ShareBodyCodec.ValidateShareName(name);
        var trimmedName = name!.Trim();
        var body = ShareBodyCodec.BuildFromQueue(queue);
        var selection = new FriendSelection(FormatId, FormatVersion, trimmedName, body);
        var json = Serialize(selection);
        var byteCount = StrictUtf8.GetByteCount(json);
        return new FriendSelectionExportPreview(selection, json, byteCount);
    }

    public static string Serialize(FriendSelection selection)
    {
        if (selection is null) throw new SyncValidationException("Seleção ausente.");
        if (!string.Equals(selection.Format, FormatId, StringComparison.Ordinal))
        {
            throw new SyncValidationException($"Formato inválido: esperado \"{FormatId}\".");
        }
        if (selection.Version != FormatVersion)
        {
            throw new SyncValidationException($"Versão inválida: esperado {FormatVersion}.");
        }
        ShareBodyCodec.ValidateShareName(selection.Name);
        var trimmedName = selection.Name.Trim();
        ShareBodyCodec.ValidateBody(selection.Body);

        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            writer.WriteStartObject();
            writer.WriteString("format", FormatId);
            writer.WriteNumber("version", FormatVersion);
            writer.WriteString("name", trimmedName);
            writer.WritePropertyName("items");
            writer.WriteStartArray();
            foreach (var item in selection.Body.Items)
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

        var bytes = ms.ToArray();
        if (bytes.Length > MaxFileBytes)
        {
            throw new SyncValidationException($"A seleção excede o limite de {MaxFileBytes / 1024} KiB.");
        }
        return StrictUtf8.GetString(bytes);
    }

    public static FriendSelection ParseFile(string path)
    {
        if (string.IsNullOrWhiteSpace(path))
        {
            throw new SyncValidationException("Selecione um arquivo .ouvira.json.");
        }

        FileInfo info;
        try
        {
            info = new FileInfo(path);
        }
        catch
        {
            throw new SyncValidationException("Caminho de arquivo inválido.");
        }

        if (!info.Exists)
        {
            throw new SyncValidationException("O arquivo selecionado não existe.");
        }
        if (info.Length > MaxFileBytes)
        {
            throw new SyncValidationException($"O arquivo excede o limite de {MaxFileBytes / 1024} KiB.");
        }

        byte[] bytes;
        using (var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read))
        {
            if (fs.Length > MaxFileBytes)
            {
                throw new SyncValidationException($"O arquivo excede o limite de {MaxFileBytes / 1024} KiB.");
            }
            bytes = new byte[(int)fs.Length];
            var read = 0;
            while (read < bytes.Length)
            {
                var n = fs.Read(bytes, read, bytes.Length - read);
                if (n == 0) break;
                read += n;
            }
            if (read != bytes.Length)
            {
                throw new SyncValidationException("Não foi possível ler o arquivo completo.");
            }
        }

        return ParseUtf8Bytes(bytes);
    }

    public static FriendSelection ParseUtf8Bytes(ReadOnlySpan<byte> utf8Bytes)
    {
        if (utf8Bytes.Length == 0)
        {
            throw new SyncValidationException("O arquivo de seleção está vazio.");
        }
        if (utf8Bytes.Length > MaxFileBytes)
        {
            throw new SyncValidationException($"O arquivo excede o limite de {MaxFileBytes / 1024} KiB.");
        }

        string text;
        try
        {
            text = StrictUtf8.GetString(utf8Bytes);
        }
        catch (DecoderFallbackException)
        {
            throw new SyncValidationException("O arquivo não está em UTF-8 válido.");
        }

        return Parse(text);
    }

    public static FriendSelection Parse(string json)
    {
        if (string.IsNullOrWhiteSpace(json))
        {
            throw new SyncValidationException("O arquivo de seleção está vazio.");
        }
        if (StrictUtf8.GetByteCount(json) > MaxFileBytes)
        {
            throw new SyncValidationException($"O arquivo excede o limite de {MaxFileBytes / 1024} KiB.");
        }

        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(json, new JsonDocumentOptions
            {
                AllowTrailingCommas = false,
                CommentHandling = JsonCommentHandling.Disallow,
            });
        }
        catch (JsonException)
        {
            throw new SyncValidationException("O arquivo não contém um JSON válido.");
        }

        using (doc)
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                throw new SyncValidationException("O arquivo de seleção deve ser um objeto JSON.");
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

            foreach (var required in RootKeys)
            {
                if (!seenRoot.Contains(required))
                {
                    throw new SyncValidationException($"Campo obrigatório ausente na seleção: {required}.");
                }
            }

            var formatEl = root.GetProperty("format");
            if (formatEl.ValueKind != JsonValueKind.String || !string.Equals(formatEl.GetString(), FormatId, StringComparison.Ordinal))
            {
                throw new SyncValidationException($"Formato inválido: esperado \"{FormatId}\".");
            }

            var versionEl = root.GetProperty("version");
            if (versionEl.ValueKind != JsonValueKind.Number || !versionEl.TryGetInt32(out var version) || version != FormatVersion)
            {
                throw new SyncValidationException($"Versão inválida: esperado {FormatVersion}.");
            }

            var nameEl = root.GetProperty("name");
            if (nameEl.ValueKind != JsonValueKind.String)
            {
                throw new SyncValidationException("O campo name deve ser texto.");
            }
            var rawName = nameEl.GetString();
            ShareBodyCodec.ValidateShareName(rawName);
            var trimmedName = rawName!.Trim();

            var itemsEl = root.GetProperty("items");
            if (itemsEl.ValueKind != JsonValueKind.Array)
            {
                throw new SyncValidationException("O campo items da seleção deve ser uma lista JSON.");
            }

            // Reusa a validação estrita de corpo de 0.2.4 (montando objeto {"items":[...]}).
            var body = ParseItemsViaShareCodec(itemsEl);
            return new FriendSelection(FormatId, FormatVersion, trimmedName, body);
        }
    }

    private static SharedSelectionBody ParseItemsViaShareCodec(JsonElement itemsEl)
    {
        // Constrói o corpo estrito preservando exatamente chaves, duplicatas e tipos para delegar a ShareBodyCodec.
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            writer.WriteStartObject();
            writer.WritePropertyName("items");
            itemsEl.WriteTo(writer);
            writer.WriteEndObject();
        }
        var bodyJson = StrictUtf8.GetString(ms.ToArray());
        // Garante também detecção de chaves extras/duplicadas nos itens mesmo se Utf8JsonWriter reserializar.
        var idx = 0;
        foreach (var itemEl in itemsEl.EnumerateArray())
        {
            if (itemEl.ValueKind != JsonValueKind.Object)
            {
                throw new SyncValidationException($"items[{idx}] da seleção deve ser um objeto JSON.");
            }
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var prop in itemEl.EnumerateObject())
            {
                if (!seen.Add(prop.Name))
                {
                    throw new SyncValidationException($"Campo duplicado em items[{idx}]: {prop.Name}.");
                }
                if (!ItemKeys.Contains(prop.Name))
                {
                    throw new SyncValidationException($"Campo extra não permitido em items[{idx}]: {prop.Name}.");
                }
            }
            idx++;
        }
        return ShareBodyCodec.ParseAndValidateBody(bodyJson);
    }

    public static SharedSelectionPreview MatchAgainstLibrary(
        FriendSelection selection,
        IReadOnlyList<LocalTrack> library,
        Func<LocalTrack, bool>? isAuthorizedLocal = null)
    {
        if (selection is null) throw new SyncValidationException("Seleção ausente.");
        return ShareBodyCodec.MatchAgainstLibrary(selection.ToSelectionDetail(), library, isAuthorizedLocal);
    }
}
