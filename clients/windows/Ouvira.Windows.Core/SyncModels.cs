using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

/// <summary>
/// Configuração local confiável do piloto Supabase (sem segredos embutidos ou persistidos).
/// </summary>
public sealed class SupabaseSyncConfig
{
    public const string UrlEnvVar = "OUVIRA_SUPABASE_URL";
    public const string KeyEnvVar = "OUVIRA_SUPABASE_KEY";

    public string Url { get; }
    public string PublishableKey { get; }
    public bool IsConfigured { get; }
    public string? DisabledReason { get; }

    private SupabaseSyncConfig(string url, string publishableKey, bool isConfigured, string? disabledReason)
    {
        Url = url;
        PublishableKey = publishableKey;
        IsConfigured = isConfigured;
        DisabledReason = disabledReason;
    }

    public static SupabaseSyncConfig Disabled(string reason) =>
        new(string.Empty, string.Empty, false, reason);

    public static SupabaseSyncConfig FromEnvironment(Func<string, string?>? getEnv = null)
    {
        var reader = getEnv ?? Environment.GetEnvironmentVariable;
        var rawUrl = reader(UrlEnvVar);
        var rawKey = reader(KeyEnvVar);
        return TryCreate(rawUrl, rawKey, out var config, out var error)
            ? config
            : Disabled(error);
    }

    public static bool TryCreate(string? rawUrl, string? rawKey, out SupabaseSyncConfig config, out string error)
    {
        var url = (rawUrl ?? string.Empty).Trim();
        var key = (rawKey ?? string.Empty).Trim();

        if (string.IsNullOrEmpty(url) && string.IsNullOrEmpty(key))
        {
            error = $"Integração desativada: defina {UrlEnvVar} e {KeyEnvVar} para ativar o piloto de sincronização.";
            config = Disabled(error);
            return false;
        }

        if (string.IsNullOrEmpty(url) || string.IsNullOrEmpty(key))
        {
            error = $"Configuração incompleta: informe ambas as variáveis {UrlEnvVar} e {KeyEnvVar}.";
            config = Disabled(error);
            return false;
        }

        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri))
        {
            error = "Endereço Supabase inválido.";
            config = Disabled(error);
            return false;
        }

        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
        {
            error = "O endereço Supabase deve usar HTTPS.";
            config = Disabled(error);
            return false;
        }

        if (!string.IsNullOrEmpty(uri.UserInfo) || !string.IsNullOrEmpty(uri.Query) || !string.IsNullOrEmpty(uri.Fragment))
        {
            error = "O endereço Supabase não pode conter credenciais, query string ou fragmento.";
            config = Disabled(error);
            return false;
        }

        if (string.IsNullOrWhiteSpace(uri.Host))
        {
            error = "Host Supabase inválido.";
            config = Disabled(error);
            return false;
        }

        if (key.Any(c => char.IsWhiteSpace(c) || char.IsControl(c)))
        {
            error = "A chave pública Supabase não pode conter espaços ou caracteres de controle.";
            config = Disabled(error);
            return false;
        }

        if (IsPrivateOrSecretKey(key))
        {
            error = "Chave privada ou não pública recusada. Use apenas a chave pública (anon/publishable).";
            config = Disabled(error);
            return false;
        }

        var normalizedBase = uri.GetLeftPart(UriPartial.Path).TrimEnd('/');
        config = new SupabaseSyncConfig(normalizedBase, key, true, null);
        error = string.Empty;
        return true;
    }

    public static bool IsPrivateOrSecretKey(string key)
    {
        if (string.IsNullOrWhiteSpace(key)) return false;
        if (key.StartsWith("sb_secret_", StringComparison.OrdinalIgnoreCase)) return true;

        // Rejeita JWT cujo payload declare role diferente de "anon" (ex.: service_role, authenticated, supabase_admin).
        var parts = key.Split('.');
        if (parts.Length == 3)
        {
            try
            {
                var payload = parts[1].Replace('-', '+').Replace('_', '/');
                switch (payload.Length % 4)
                {
                    case 2: payload += "=="; break;
                    case 3: payload += "="; break;
                }
                var json = Encoding.UTF8.GetString(Convert.FromBase64String(payload));
                using var doc = JsonDocument.Parse(json);
                if (doc.RootElement.ValueKind == JsonValueKind.Object &&
                    doc.RootElement.TryGetProperty("role", out var roleEl) &&
                    roleEl.ValueKind == JsonValueKind.String &&
                    !string.Equals(roleEl.GetString(), "anon", StringComparison.OrdinalIgnoreCase))
                {
                    return true;
                }
            }
            catch
            {
                // Se não for JWT válido, segue sem bloquear formatos públicos opacos (ex.: sb_publishable_*).
            }
        }
        return false;
    }
}

public sealed class SyncValidationException : Exception
{
    public SyncValidationException(string message) : base(message) { }
}

public sealed class SyncTransportException : Exception
{
    public int? StatusCode { get; }
    public bool IsTransient { get; }

    public SyncTransportException(string message, int? statusCode = null, bool isTransient = false, Exception? inner = null)
        : base(message, inner)
    {
        StatusCode = statusCode;
        IsTransient = isTransient;
    }
}

/// <summary>
/// Sessão de autenticação mantida exclusivamente em memória.
/// </summary>
public sealed class SyncSession
{
    public string AccessToken { get; }
    public string? RefreshToken { get; }
    public Guid UserId { get; }
    public string AccountLabel { get; }
    public string Provider { get; }
    public DateTimeOffset? ExpiresAtUtc { get; }

    public SyncSession(
        string accessToken,
        Guid userId,
        string accountLabel,
        string provider,
        string? refreshToken = null,
        DateTimeOffset? expiresAtUtc = null)
    {
        AccessToken = accessToken;
        UserId = userId;
        AccountLabel = accountLabel;
        Provider = provider;
        RefreshToken = refreshToken;
        ExpiresAtUtc = expiresAtUtc;
    }

    public bool IsExpired(DateTimeOffset nowUtc) =>
        ExpiresAtUtc.HasValue && nowUtc >= ExpiresAtUtc.Value;

    public override string ToString() => $"SyncSession(user={UserId}, provider={Provider})";
}

/// <summary>
/// Resultado sanitizado do diagnóstico manual GET /auth/v1/settings (GoTrue v2).
/// </summary>
public sealed record SupabaseAuthSettings(
    bool EmailEnabled,
    bool GoogleEnabled,
    bool AzureEnabled,
    bool? DisableSignup,
    bool? MailerAutoConfirm,
    int StatusCode,
    DateTimeOffset CheckedAtUtc)
{
    public string FormatSummary()
    {
        var providers = new List<string>();
        if (EmailEnabled) providers.Add("e-mail");
        if (GoogleEnabled) providers.Add("Google");
        if (AzureEnabled) providers.Add("Microsoft");
        var provText = providers.Count > 0 ? string.Join(", ", providers) : "nenhum confirmado";

        var signupText = DisableSignup switch
        {
            true => "Cadastro público desativado (modo privado por convite).",
            false => "Atenção: cadastro público aparece ativo no servidor.",
            null => "Estado de cadastro público não informado pelo servidor.",
        };

        return $"Servidor acessível (HTTP {StatusCode}) às {CheckedAtUtc.ToLocalTime():HH:mm:ss}. " +
               $"Provedores confirmados: {provText}. {signupText}";
    }
}

public sealed record SyncProfile(Guid Id, string Name);
public sealed record SyncDevice(Guid Id, string Label, bool Revoked);
public sealed record SyncRegisterResult(SyncProfile Profile, Guid DeviceId);

public sealed record SyncQueueItem(
    Guid Id,
    string Title,
    string Artist,
    string Album,
    long DurationMs);

public sealed record SyncQueueDocument(
    string Kind,
    string Name,
    IReadOnlyList<SyncQueueItem> Items,
    int Current,
    long PositionMs,
    bool Shuffle,
    int Repeat);

public sealed record SyncRemoteDocument(
    Guid Id,
    long Version,
    long Seq,
    bool Deleted,
    SyncQueueDocument? Body);

public sealed record SyncPullResult(
    long Cursor,
    bool More,
    IReadOnlyList<SyncRemoteDocument> Documents);

public sealed record SyncPushResult(
    string Status,
    SyncRemoteDocument? Document);

public sealed record PkceAuthRequest(
    string Provider,
    string AuthorizationUrl,
    string CodeVerifier,
    string State,
    string RedirectUri)
{
    public override string ToString() => "PkceAuthRequest(redacted)";
}

public sealed record QueueRestoreItemMatch(
    SyncQueueItem Item,
    LocalTrack? LocalTrack,
    string Status,
    string Detail);

public sealed record QueueRestorePreview(
    SyncQueueDocument Document,
    IReadOnlyList<QueueRestoreItemMatch> Items,
    int MatchedCount,
    int UnavailableCount,
    int AmbiguousCount)
{
    public bool CanRestoreCleanly =>
        Document.Items.Count > 0 && MatchedCount == Document.Items.Count && UnavailableCount == 0 && AmbiguousCount == 0;
}

public sealed record QueueRestoreResult(
    bool Applied,
    string Message,
    QueueRestorePreview Preview);

public sealed record PendingSyncPush(
    Guid UserId,
    Guid ProfileId,
    Guid DeviceId,
    Guid OpId,
    Guid DocId,
    long BaseVersion,
    string? BodyJson,
    SyncQueueDocument? Body,
    bool Deleted,
    DateTimeOffset CreatedAtUtc);

public sealed record SyncConflict(
    Guid DocId,
    long AttemptedBaseVersion,
    SyncRemoteDocument? RemoteDocument,
    string Message,
    DateTimeOffset DetectedAtUtc);

/// <summary>
/// Codificação, decodificação e validação estrita do contrato de fila em docs/sync-v1.md.
/// </summary>
public static partial class SyncQueueCodec
{
    public const int MinItems = 1;
    public const int MaxItems = 500;
    public const int MinNameLength = 1;
    public const int MaxNameLength = 80;
    public const int MaxMetadataLength = 200;
    public const long MaxDurationMs = 604_800_000L;

    private static readonly HashSet<string> RootKeys = new(StringComparer.Ordinal)
    {
        "kind", "name", "items", "current", "positionMs", "shuffle", "repeat",
    };

    private static readonly HashSet<string> ItemKeys = new(StringComparer.Ordinal)
    {
        "id", "title", "artist", "album", "durationMs",
    };

    [GeneratedRegex(@"\b[A-Z0-9._%+\-]+@[A-Z0-9.\-]+\.[A-Z]{2,}\b", RegexOptions.IgnoreCase)]
    private static partial Regex EmailRegex();

    [GeneratedRegex(@"\b(?:https?|ftp|file|content|mailto|data|smb|ws|wss|ouvira)://|\bmailto:|\bdata:", RegexOptions.IgnoreCase)]
    private static partial Regex UriRegex();

    [GeneratedRegex(@"(?:^|[\s""'(\[])[A-Za-z]:[\\/]")]
    private static partial Regex WindowsDrivePathRegex();

    [GeneratedRegex(@"\\\\[^\\\s]+\\[^\\\s]+")]
    private static partial Regex UncPathRegex();

    [GeneratedRegex(@"(?:^|[\s""'(\[])/(?:home|Users|storage|sdcard|mnt|var|etc|tmp|data|Android|Volumes)/")]
    private static partial Regex UnixLocalPathRegex();

    [GeneratedRegex(@"(?:^|[\\/])\.\.(?:[\\/]|$)")]
    private static partial Regex TraversalPathRegex();

    public static int RepeatToCode(string? repeat) => repeat switch
    {
        "one" => 1,
        "all" => 2,
        _ => 0,
    };

    public static string CodeToRepeat(int code) => code switch
    {
        0 => "off",
        1 => "one",
        2 => "all",
        _ => throw new SyncValidationException("Valor de repeat inválido. Use 0, 1 ou 2."),
    };

    public static bool ContainsForbiddenText(string? value)
    {
        if (string.IsNullOrEmpty(value)) return false;
        return EmailRegex().IsMatch(value)
            || UriRegex().IsMatch(value)
            || WindowsDrivePathRegex().IsMatch(value)
            || UncPathRegex().IsMatch(value)
            || UnixLocalPathRegex().IsMatch(value)
            || TraversalPathRegex().IsMatch(value);
    }

    public static SyncQueueDocument BuildFromQueue(
        IReadOnlyList<QueueOccurrence> queue,
        string name,
        int currentIndex,
        long positionMs,
        bool shuffle,
        string repeat,
        Func<QueueOccurrence, Guid>? idFactory = null)
    {
        if (queue is null || queue.Count < MinItems)
        {
            throw new SyncValidationException("A fila precisa ter pelo menos 1 item para sincronizar.");
        }
        if (queue.Count > MaxItems)
        {
            throw new SyncValidationException($"A fila excede o limite de {MaxItems} ocorrências para sincronização.");
        }

        var usedIds = new HashSet<Guid>();
        var items = new List<SyncQueueItem>(queue.Count);

        foreach (var occ in queue)
        {
            Guid occGuid;
            if (idFactory is not null)
            {
                occGuid = idFactory(occ);
            }
            else if (Guid.TryParse(occ.OccurrenceId, out var parsed) && parsed != Guid.Empty && !usedIds.Contains(parsed))
            {
                occGuid = parsed;
            }
            else
            {
                occGuid = Guid.NewGuid();
            }

            if (occGuid == Guid.Empty || !usedIds.Add(occGuid))
            {
                throw new SyncValidationException("Cada ocorrência da fila precisa ter um UUID distinto e válido.");
            }

            items.Add(new SyncQueueItem(
                occGuid,
                (occ.Title ?? string.Empty).Trim(),
                (occ.Artist ?? string.Empty).Trim(),
                (occ.Album ?? string.Empty).Trim(),
                Math.Clamp(occ.DurationMs, 0L, MaxDurationMs)));
        }

        var doc = new SyncQueueDocument(
            "queue",
            (name ?? string.Empty).Trim(),
            items,
            currentIndex < 0 ? 0 : currentIndex,
            positionMs,
            shuffle,
            RepeatToCode(repeat));

        ValidateDocument(doc);
        return doc;
    }

    public static void ValidateDocument(SyncQueueDocument doc)
    {
        if (doc is null) throw new SyncValidationException("Documento de fila ausente.");
        if (!string.Equals(doc.Kind, "queue", StringComparison.Ordinal))
        {
            throw new SyncValidationException("O campo kind do documento deve ser \"queue\".");
        }

        ValidateSafeText(doc.Name, "name", MinNameLength, MaxNameLength, required: true);

        if (doc.Items is null || doc.Items.Count < MinItems || doc.Items.Count > MaxItems)
        {
            throw new SyncValidationException($"A fila deve conter entre {MinItems} e {MaxItems} ocorrências.");
        }

        var seenIds = new HashSet<Guid>();
        for (var i = 0; i < doc.Items.Count; i++)
        {
            var item = doc.Items[i];
            if (item is null) throw new SyncValidationException($"Item {i} nulo na fila.");
            if (item.Id == Guid.Empty) throw new SyncValidationException($"Item {i} possui UUID vazio.");
            if (!seenIds.Add(item.Id)) throw new SyncValidationException($"UUID duplicado na fila: {item.Id}.");

            ValidateSafeText(item.Title, $"items[{i}].title", 1, MaxMetadataLength, required: true);
            ValidateSafeText(item.Artist, $"items[{i}].artist", 0, MaxMetadataLength, required: false);
            ValidateSafeText(item.Album, $"items[{i}].album", 0, MaxMetadataLength, required: false);

            if (item.DurationMs < 0 || item.DurationMs > MaxDurationMs)
            {
                throw new SyncValidationException($"Duração fora do limite permitido em items[{i}].durationMs.");
            }
        }

        if (doc.Current < 0 || doc.Current >= doc.Items.Count)
        {
            throw new SyncValidationException("Índice current fora dos limites da fila.");
        }
        if (doc.PositionMs < 0 || doc.PositionMs > MaxDurationMs)
        {
            throw new SyncValidationException("Posição positionMs fora do limite permitido.");
        }
        if (doc.Repeat is not (0 or 1 or 2))
        {
            throw new SyncValidationException("Valor repeat inválido. Use 0, 1 ou 2.");
        }
    }

    private static void ValidateSafeText(string? value, string field, int minLen, int maxLen, bool required)
    {
        if (value is null)
        {
            throw new SyncValidationException($"Campo {field} obrigatório não pode ser nulo.");
        }
        if (required && string.IsNullOrWhiteSpace(value))
        {
            throw new SyncValidationException($"Campo {field} é obrigatório.");
        }
        if (value.Length < minLen || value.Length > maxLen)
        {
            throw new SyncValidationException($"Campo {field} deve ter entre {minLen} e {maxLen} caracteres.");
        }
        if (ContainsForbiddenText(value))
        {
            throw new SyncValidationException($"Campo {field} não pode conter e-mails, URIs ou caminhos locais.");
        }
    }

    public static string SerializeBody(SyncQueueDocument doc)
    {
        ValidateDocument(doc);
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            WriteBody(writer, doc);
        }
        return Encoding.UTF8.GetString(ms.ToArray());
    }

    public static void WriteBody(Utf8JsonWriter writer, SyncQueueDocument doc)
    {
        ValidateDocument(doc);
        writer.WriteStartObject();
        writer.WriteString("kind", "queue");
        writer.WriteString("name", doc.Name);
        writer.WritePropertyName("items");
        writer.WriteStartArray();
        foreach (var item in doc.Items)
        {
            writer.WriteStartObject();
            writer.WriteString("id", item.Id.ToString("D"));
            writer.WriteString("title", item.Title);
            writer.WriteString("artist", item.Artist);
            writer.WriteString("album", item.Album);
            writer.WriteNumber("durationMs", item.DurationMs);
            writer.WriteEndObject();
        }
        writer.WriteEndArray();
        writer.WriteNumber("current", doc.Current);
        writer.WriteNumber("positionMs", doc.PositionMs);
        writer.WriteBoolean("shuffle", doc.Shuffle);
        writer.WriteNumber("repeat", doc.Repeat);
        writer.WriteEndObject();
    }

    public static SyncQueueDocument ParseAndValidateBody(string json)
    {
        using var doc = JsonDocument.Parse(json);
        return ParseAndValidateBody(doc.RootElement);
    }

    public static SyncQueueDocument ParseAndValidateBody(JsonElement root)
    {
        if (root.ValueKind != JsonValueKind.Object)
        {
            throw new SyncValidationException("O corpo do documento de fila deve ser um objeto JSON.");
        }

        var seenRoot = new HashSet<string>(StringComparer.Ordinal);
        foreach (var prop in root.EnumerateObject())
        {
            if (!seenRoot.Add(prop.Name))
            {
                throw new SyncValidationException($"Campo duplicado no documento de fila: {prop.Name}.");
            }
            if (!RootKeys.Contains(prop.Name))
            {
                throw new SyncValidationException($"Campo extra não permitido no documento de fila: {prop.Name}.");
            }
        }

        foreach (var req in RootKeys)
        {
            if (!seenRoot.Contains(req))
            {
                throw new SyncValidationException($"Campo obrigatório ausente no documento de fila: {req}.");
            }
        }

        var kind = ReadStrictString(root, "kind");
        var name = ReadStrictString(root, "name");
        var current = ReadStrictInt(root, "current");
        var positionMs = ReadStrictLong(root, "positionMs");
        var shuffle = ReadStrictBool(root, "shuffle");
        var repeat = ReadStrictInt(root, "repeat");

        var itemsEl = root.GetProperty("items");
        if (itemsEl.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("O campo items deve ser uma lista JSON.");
        }

        var items = new List<SyncQueueItem>();
        var idx = 0;
        foreach (var itemEl in itemsEl.EnumerateArray())
        {
            if (itemEl.ValueKind != JsonValueKind.Object)
            {
                throw new SyncValidationException($"items[{idx}] deve ser um objeto JSON.");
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

            var idStr = ReadStrictString(itemEl, "id");
            if (!Guid.TryParseExact(idStr, "D", out var itemId) && !Guid.TryParse(idStr, out itemId))
            {
                throw new SyncValidationException($"UUID inválido em items[{idx}].id.");
            }

            items.Add(new SyncQueueItem(
                itemId,
                ReadStrictString(itemEl, "title"),
                ReadStrictString(itemEl, "artist"),
                ReadStrictString(itemEl, "album"),
                ReadStrictLong(itemEl, "durationMs")));
            idx++;
        }

        var parsed = new SyncQueueDocument(kind, name, items, current, positionMs, shuffle, repeat);
        ValidateDocument(parsed);
        return parsed;
    }

    public static QueueRestorePreview MatchAgainstLibrary(SyncQueueDocument doc, IReadOnlyList<LocalTrack> library)
    {
        ValidateDocument(doc);
        var available = library.Where(t => t.Available).ToList();
        var results = new List<QueueRestoreItemMatch>(doc.Items.Count);
        var matched = 0;
        var unavailable = 0;
        var ambiguous = 0;

        foreach (var item in doc.Items)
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
                matched++;
                results.Add(new QueueRestoreItemMatch(item, exactMatches[0], "matched", "Correspondência exata."));
                continue;
            }
            if (exactMatches.Count > 1)
            {
                var byDur = exactMatches.Where(t => item.DurationMs > 0 && Math.Abs(t.DurationMs - item.DurationMs) <= 2000).ToList();
                if (byDur.Count == 1)
                {
                    matched++;
                    results.Add(new QueueRestoreItemMatch(item, byDur[0], "matched", "Correspondência por metadados e duração."));
                }
                else
                {
                    ambiguous++;
                    results.Add(new QueueRestoreItemMatch(item, null, "ambiguous", $"{exactMatches.Count} faixas locais idênticas."));
                }
                continue;
            }

            // Fallback seguro apenas quando título e artista correspondem de forma inequívoca.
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
                    matched++;
                    results.Add(new QueueRestoreItemMatch(item, candidate, "matched", "Correspondência por título e artista."));
                    continue;
                }
            }
            else if (artistMatches.Count > 1)
            {
                ambiguous++;
                results.Add(new QueueRestoreItemMatch(item, null, "ambiguous", $"{artistMatches.Count} cópias possíveis na biblioteca."));
                continue;
            }

            unavailable++;
            results.Add(new QueueRestoreItemMatch(item, null, "unavailable", "Não encontrada localmente."));
        }

        return new QueueRestorePreview(doc, results, matched, unavailable, ambiguous);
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

    private static int ReadStrictInt(JsonElement obj, string name)
    {
        var el = obj.GetProperty(name);
        if (el.ValueKind != JsonValueKind.Number || !el.TryGetInt32(out var value))
        {
            throw new SyncValidationException($"Campo {name} deve ser um número inteiro.");
        }
        return value;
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

    private static bool ReadStrictBool(JsonElement obj, string name)
    {
        var el = obj.GetProperty(name);
        if (el.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
        {
            throw new SyncValidationException($"Campo {name} deve ser booleano.");
        }
        return el.GetBoolean();
    }
}
