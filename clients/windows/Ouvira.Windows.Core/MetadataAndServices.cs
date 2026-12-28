using System.Buffers.Binary;
using System.Net;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public static class OuviraVersionInfo
{
    public const string Current = "1.0.0";
    public const string ProductName = "Ouvira Windows";
    public const string MusicBrainzUserAgent = "Ouvira/1.0.0 (https://github.com/RafaelADSdev/Ouvira)";
    public const string WindowTitle = $"Ouvira · Windows {Current}";
    public const string BrandSubtitle = $"Windows {Current} · Local";
    public const string ReadyFooter = $"Pronto · Ouvira Windows {Current}";
    public const string DefaultDataLocationLabel = @"%LOCALAPPDATA%\Ouvira";
    public const string DefaultInstallLocationLabel = @"%LOCALAPPDATA%\Programs\Ouvira";

    public static string FormatModeBadge(
        bool syncConfigured,
        bool signedIn,
        string? accountLabel,
        string? profileName)
    {
        if (!syncConfigured) return "Modo: visitante offline";
        if (!signedIn) return "Modo: visitante (conta desconectada)";
        if (!string.IsNullOrWhiteSpace(profileName)) return $"Perfil: {profileName.Trim()}";
        if (!string.IsNullOrWhiteSpace(accountLabel)) return $"Conta: {accountLabel.Trim()}";
        return "Modo: conta conectada";
    }

    public static string FormatAboutAndPrivacy(
        bool syncConfigured,
        bool signedIn,
        string? accountLabel,
        string? profileName,
        bool protectedScope)
    {
        var mode = FormatModeBadge(syncConfigured, signedIn, accountLabel, profileName);
        var scopeProtection = protectedScope
            ? "Ativado (reconhecimento, microfone e consultas externas bloqueados neste escopo)"
            : "Desativado (consultas externas só ocorrem após ação e consentimento explícito)";

        return string.Join(Environment.NewLine,
        [
            $"{ProductName} {Current}",
            string.Empty,
            mode,
            $"Perfil protegido: {scopeProtection}",
            string.Empty,
            "Privacidade e dados locais:",
            $"• Dados locais: {DefaultDataLocationLabel} (preservados ao atualizar ou desinstalar).",
            $"• Instalação por usuário (sem elevação): {DefaultInstallLocationLabel}.",
            "• Sessão de conta fica somente em memória e nunca é salva em disco.",
            "• Nenhuma chamada de rede automática ao abrir o aplicativo.",
            "• Estatísticas / Replay são opt-in e isoladas por visitante, conta e perfil.",
            "• Opção portátil disponível (Windows x64, .NET Desktop 10).",
            string.Empty,
            "Atalhos de teclado: pressione F1 ou Ctrl+/ para abrir o guia."
        ]);
    }
}

/// <summary>
/// Política de acesso por escopo (perfil protegido bloqueia reconhecimento e consultas externas).
/// </summary>
public sealed class RecognitionScopePolicy
{
    private readonly HashSet<string> _protectedScopes = new(StringComparer.Ordinal);

    public bool IsProtected(string scopeKey) =>
        !string.IsNullOrEmpty(scopeKey) && _protectedScopes.Contains(scopeKey);

    public void SetProtected(string scopeKey, bool isProtected)
    {
        if (string.IsNullOrWhiteSpace(scopeKey)) return;
        if (isProtected) _protectedScopes.Add(scopeKey);
        else _protectedScopes.Remove(scopeKey);
    }

    public bool CanUseRecognition(string scopeKey) => !IsProtected(scopeKey);

    public bool CanUseExternalServices(string scopeKey) => !IsProtected(scopeKey);
}

public sealed record SanitizedQueryResult(string Query, bool HadRemovedData, string Warning);

/// <summary>
/// Sanitiza termos antes de enviar a serviços externos ou montar links oficiais.
/// Bloqueia caminhos privados, URLs, e-mails, IDs internos, tokens e caracteres de controle.
/// </summary>
public static partial class RecognitionPrivacySanitizer
{
    public const int MaxQueryLength = 160;

    [GeneratedRegex(@"[A-Z0-9._%+\-]+@[A-Z0-9.\-]+\.[A-Z]{2,}", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex EmailPattern();

    [GeneratedRegex(@"(?:https?|ftp|file|content|mailto|data|smb|ws|wss|ouvira)://\S+|\bwww\.\S+", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex UrlPattern();

    [GeneratedRegex(@"[A-Za-z]:[\\/][^\s""']*|\\\\[^\\\s]+\\[^\s""']+|/(?:home|Users|storage|sdcard|mnt|var|etc|tmp|data|Android|Volumes)/[^\s""']*", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex PathPattern();

    [GeneratedRegex(@"\b(?:rec_|occ_|acct_|snap_|sp_|win-[a-z]+:|web-local:|web-offline:)[\w-]+|\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex InternalIdPattern();

    [GeneratedRegex(@"\b(?:basic\s+[a-z0-9+/_=-]{12,}|bearer\s+\S+|eyj[\w-]+\.[\w-]+\.[\w-]+|ghp_\w+|github_pat_\w+|sk-[\w-]{16,}|AIza[\w-]{31,}|sb_secret_\S+)\b|\b(?:token|secret|password|senha|api[_ -]?key)\s*[:=]\s*\S+", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex SecretPattern();

    [GeneratedRegex(@"\s+", RegexOptions.CultureInvariant)]
    private static partial Regex WhitespacePattern();

    [GeneratedRegex(@"\.(?:mp3|wav|flac|m4a|aac|wma|ogg|opus|lrc|json|csv|m3u8?)$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex FileExtensionSuffix();

    [GeneratedRegex(@"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex UuidPattern();

    public static bool IsValidMbid(string? value) =>
        !string.IsNullOrWhiteSpace(value) && UuidPattern().IsMatch(value.Trim());

    public static SanitizedQueryResult SanitizeQuery(string? rawInput)
    {
        if (string.IsNullOrWhiteSpace(rawInput))
            return new SanitizedQueryResult(string.Empty, false, "Informe título ou artista para buscar.");

        var text = rawInput;
        var removed = false;

        // Remove caracteres de controle e bidirecionais invisíveis.
        var sb = new StringBuilder(text.Length);
        foreach (var ch in text)
        {
            if (char.IsControl(ch) ||
                ch is '\u061c' or '\u200e' or '\u200f' or (>= '\u202a' and <= '\u202e') or (>= '\u2066' and <= '\u2069'))
            {
                removed = true;
                sb.Append(' ');
            }
            else
            {
                sb.Append(ch);
            }
        }
        text = sb.ToString();

        string Strip(Regex regex, string input)
        {
            var next = regex.Replace(input, " ");
            if (!string.Equals(next, input, StringComparison.Ordinal)) removed = true;
            return next;
        }

        text = Strip(SecretPattern(), text);
        text = Strip(UrlPattern(), text);
        text = Strip(EmailPattern(), text);
        text = Strip(PathPattern(), text);
        text = Strip(InternalIdPattern(), text);
        text = Strip(FileExtensionSuffix(), text);

        text = WhitespacePattern().Replace(text, " ").Trim();
        if (text.Length > MaxQueryLength)
        {
            text = text[..MaxQueryLength].Trim();
            removed = true;
        }

        var warning = removed
            ? "Dados privados, caminhos, URLs, e-mails, IDs internos ou extensões foram removidos antes da prévia."
            : string.Empty;

        return new SanitizedQueryResult(text, removed, warning);
    }

    public static string BuildTrackQuery(string? title, string? artist)
    {
        var t = (title ?? string.Empty).Trim();
        var a = (artist ?? string.Empty).Trim();
        if (string.Equals(a, "Artista desconhecido", StringComparison.OrdinalIgnoreCase)) a = string.Empty;
        if (string.Equals(t, "Faixa sem título", StringComparison.OrdinalIgnoreCase)) t = string.Empty;

        var combined = string.IsNullOrEmpty(a) ? t : $"{t} {a}".Trim();
        return SanitizeQuery(combined).Query;
    }
}

public static class FilenameMetadataSuggester
{
    public static LibraryMetadata Suggest(string fileNameOrPath, string? fallbackAlbum = null)
    {
        var safeFileName = Path.GetFileName(fileNameOrPath ?? string.Empty);
        var (title, artist, album) = TextLogic.ParseTrackFilename(safeFileName, fallbackAlbum);
        return new LibraryMetadata(
            SanitizeField(title, "Faixa sem título"),
            SanitizeField(artist, "Artista desconhecido"),
            SanitizeField(album, "Pastas locais"));
    }

    private static string SanitizeField(string value, string fallback)
    {
        var cleaned = value.Trim();
        if (cleaned.Length > LibraryBackupCodec.MaxText) cleaned = cleaned[..LibraryBackupCodec.MaxText].Trim();
        return string.IsNullOrWhiteSpace(cleaned) ? fallback : cleaned;
    }
}

public enum OfficialMusicService
{
    MusicBrainz,
    Spotify,
    YouTubeMusic,
    Deezer,
    AppleMusic,
    Bandcamp,
}

public sealed record OfficialServiceLinkPreview(
    OfficialMusicService Service,
    string ServiceName,
    string DestinationHost,
    string SanitizedQuery,
    string Url,
    string DisclosureText,
    bool HadRemovedData,
    string Warning);

/// <summary>
/// Constrói exclusivamente links HTTPS oficiais de pesquisa, com revisão prévia dos termos.
/// Sem OAuth novo, sem raspagem e sem URLs arbitrárias.
/// </summary>
public static class OfficialServiceLinks
{
    private static readonly Dictionary<OfficialMusicService, (string Name, string Host)> Services = new()
    {
        [OfficialMusicService.MusicBrainz] = ("MusicBrainz", "musicbrainz.org"),
        [OfficialMusicService.Spotify] = ("Spotify", "open.spotify.com"),
        [OfficialMusicService.YouTubeMusic] = ("YouTube Music", "music.youtube.com"),
        [OfficialMusicService.Deezer] = ("Deezer", "www.deezer.com"),
        [OfficialMusicService.AppleMusic] = ("Apple Music", "music.apple.com"),
        [OfficialMusicService.Bandcamp] = ("Bandcamp", "bandcamp.com"),
    };

    private static readonly HashSet<string> AllowedHosts = Services.Values
        .Select(v => v.Host)
        .ToHashSet(StringComparer.OrdinalIgnoreCase);

    public static IReadOnlyList<(OfficialMusicService Service, string Name, string Host)> ListServices() =>
        Services.Select(kv => (kv.Key, kv.Value.Name, kv.Value.Host)).ToList();

    public static OfficialServiceLinkPreview BuildPreview(OfficialMusicService service, string? rawQuery)
    {
        if (!Services.TryGetValue(service, out var info))
            throw new ArgumentOutOfRangeException(nameof(service), "Serviço não permitido.");

        var sanitized = RecognitionPrivacySanitizer.SanitizeQuery(rawQuery);
        if (string.IsNullOrEmpty(sanitized.Query))
            throw new ArgumentException("Digite ao menos um termo público (título ou artista) para gerar o link oficial.");

        var encodedQuery = Uri.EscapeDataString(sanitized.Query);
        var url = service switch
        {
            OfficialMusicService.MusicBrainz => $"https://musicbrainz.org/search?query={encodedQuery}&type=recording&method=indexed",
            OfficialMusicService.Spotify => $"https://open.spotify.com/search/{encodedQuery}",
            OfficialMusicService.YouTubeMusic => $"https://music.youtube.com/search?q={encodedQuery}",
            OfficialMusicService.Deezer => $"https://www.deezer.com/search/{encodedQuery}",
            OfficialMusicService.AppleMusic => $"https://music.apple.com/search?term={encodedQuery}",
            OfficialMusicService.Bandcamp => $"https://bandcamp.com/search?q={encodedQuery}",
            _ => throw new ArgumentOutOfRangeException(nameof(service)),
        };

        if (!IsAllowedOfficialHttpsUrl(url))
            throw new InvalidOperationException("URL oficial recusada pela validação de segurança.");

        var disclosure = $"Será enviado apenas o termo \"{sanitized.Query}\" para {info.Name} ({info.Host}) ao abrir no navegador.";
        return new OfficialServiceLinkPreview(
            service,
            info.Name,
            info.Host,
            sanitized.Query,
            url,
            disclosure,
            sanitized.HadRemovedData,
            sanitized.Warning);
    }

    public static bool IsAllowedOfficialHttpsUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return false;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri)) return false;
        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase)) return false;
        if (!string.IsNullOrEmpty(uri.UserInfo)) return false;
        return AllowedHosts.Contains(uri.Host);
    }
}

public sealed record MusicBrainzSuggestion(
    string RecordingMbid,
    string Title,
    string Artist,
    string Album,
    string? ReleaseMbid,
    string? ReleaseYear,
    long DurationMs,
    string OfficialUrl);

public sealed class MusicBrainzException(string message, int? statusCode = null) : Exception(message)
{
    public int? StatusCode { get; } = statusCode;
}

/// <summary>
/// Cliente MusicBrainz somente HTTPS, 1 requisição por segundo, sem repetição automática de erros.
/// Identificação obrigatória: Ouvira/1.0.0 (https://github.com/RafaelADSdev/Ouvira).
/// </summary>
public sealed class MusicBrainzClient
{
    public const string Host = "musicbrainz.org";
    public const int MaxResponseBytes = 1024 * 1024; // 1 MiB
    public static readonly TimeSpan MinInterval = TimeSpan.FromSeconds(1);

    private readonly HttpClient _http;
    private readonly Func<DateTimeOffset> _utcNow;
    private readonly Func<TimeSpan, CancellationToken, Task> _delay;
    private readonly SemaphoreSlim _rateGate = new(1, 1);
    private DateTimeOffset? _lastRequestAt;

    public MusicBrainzClient(
        HttpClient http,
        Func<DateTimeOffset>? utcNow = null,
        Func<TimeSpan, CancellationToken, Task>? delay = null)
    {
        _http = http ?? throw new ArgumentNullException(nameof(http));
        _utcNow = utcNow ?? (() => DateTimeOffset.UtcNow);
        _delay = delay ?? Task.Delay;
    }

    public static HttpClient CreateHttpClient()
    {
        var handler = new HttpClientHandler { AllowAutoRedirect = false };
        var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(12) };
        return client;
    }

    public async Task<IReadOnlyList<MusicBrainzSuggestion>> SearchRecordingsAsync(
        string? rawQuery,
        int limit = 5,
        CancellationToken cancellationToken = default)
    {
        var sanitized = RecognitionPrivacySanitizer.SanitizeQuery(rawQuery);
        if (string.IsNullOrEmpty(sanitized.Query))
            throw new MusicBrainzException("Informe título ou artista público antes de consultar o MusicBrainz.");

        var clampedLimit = Math.Clamp(limit, 1, 10);
        var url = $"https://{Host}/ws/2/recording/?query={Uri.EscapeDataString(sanitized.Query)}&fmt=json&limit={clampedLimit}";
        var uri = new Uri(url);

        await WaitRateLimitAsync(cancellationToken);

        using var request = new HttpRequestMessage(HttpMethod.Get, uri);
        request.Headers.TryAddWithoutValidation("User-Agent", OuviraVersionInfo.MusicBrainzUserAgent);
        request.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));

        HttpResponseMessage response;
        try
        {
            // Sem repetição automática em caso de erro de rede ou HTTP.
            response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken);
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            throw new MusicBrainzException($"Falha ao consultar o MusicBrainz: {ex.Message}");
        }

        using (response)
        {
            var code = (int)response.StatusCode;
            if (code is >= 300 and < 400)
                throw new MusicBrainzException("Redirecionamento inesperado do MusicBrainz foi bloqueado.", code);
            if (code == 429 || code == 503)
                throw new MusicBrainzException("O MusicBrainz pediu calma (limite de taxa). Aguarde antes de tentar novamente.", code);
            if (!response.IsSuccessStatusCode)
                throw new MusicBrainzException($"O MusicBrainz retornou erro HTTP {code}.", code);

            var mediaType = response.Content.Headers.ContentType?.MediaType;
            if (!string.Equals(mediaType, "application/json", StringComparison.OrdinalIgnoreCase))
                throw new MusicBrainzException("Resposta do MusicBrainz não está em JSON.");

            var bytes = await ReadBoundedAsync(response.Content, MaxResponseBytes, cancellationToken);
            return ParseRecordingsJson(bytes);
        }
    }

    private async Task WaitRateLimitAsync(CancellationToken cancellationToken)
    {
        await _rateGate.WaitAsync(cancellationToken);
        try
        {
            if (_lastRequestAt.HasValue)
            {
                var elapsed = _utcNow() - _lastRequestAt.Value;
                if (elapsed < MinInterval)
                {
                    await _delay(MinInterval - elapsed, cancellationToken);
                }
            }
            _lastRequestAt = _utcNow();
        }
        finally
        {
            _rateGate.Release();
        }
    }

    public static IReadOnlyList<MusicBrainzSuggestion> ParseRecordingsJson(byte[] jsonBytes)
    {
        try
        {
            using var doc = JsonDocument.Parse(jsonBytes, new JsonDocumentOptions { MaxDepth = 16 });
            if (doc.RootElement.ValueKind != JsonValueKind.Object ||
                !doc.RootElement.TryGetProperty("recordings", out var recsEl) ||
                recsEl.ValueKind != JsonValueKind.Array)
            {
                return [];
            }

            var list = new List<MusicBrainzSuggestion>();
            foreach (var rec in recsEl.EnumerateArray())
            {
                if (rec.ValueKind != JsonValueKind.Object) continue;
                var recId = ReadStr(rec, "id");
                if (!RecognitionPrivacySanitizer.IsValidMbid(recId)) continue;

                var title = ReadStr(rec, "title");
                if (string.IsNullOrWhiteSpace(title)) continue;

                var artist = ReadArtistCredit(rec);
                var (album, releaseMbid, releaseYear) = ReadFirstRelease(rec);
                var durationMs = rec.TryGetProperty("length", out var lenEl) && lenEl.ValueKind == JsonValueKind.Number && lenEl.TryGetInt64(out var len) && len >= 0
                    ? len
                    : 0L;

                var officialUrl = releaseMbid is not null
                    ? $"https://{Host}/release/{releaseMbid}"
                    : $"https://{Host}/recording/{recId}";

                list.Add(new MusicBrainzSuggestion(
                    recId.ToLowerInvariant(),
                    title.Trim(),
                    artist,
                    album,
                    releaseMbid?.ToLowerInvariant(),
                    releaseYear,
                    durationMs,
                    officialUrl));
            }
            return list;
        }
        catch (JsonException)
        {
            throw new MusicBrainzException("Resposta JSON inválida recebida do MusicBrainz.");
        }
    }

    private static string ReadArtistCredit(JsonElement rec)
    {
        if (!rec.TryGetProperty("artist-credit", out var credits) || credits.ValueKind != JsonValueKind.Array)
            return "Artista desconhecido";
        var sb = new StringBuilder();
        foreach (var item in credits.EnumerateArray())
        {
            if (item.ValueKind != JsonValueKind.Object) continue;
            var name = ReadStr(item, "name");
            if (string.IsNullOrEmpty(name) && item.TryGetProperty("artist", out var artistEl) && artistEl.ValueKind == JsonValueKind.Object)
                name = ReadStr(artistEl, "name");
            if (!string.IsNullOrEmpty(name)) sb.Append(name);
            var join = ReadStr(item, "joinphrase");
            if (!string.IsNullOrEmpty(join)) sb.Append(join);
        }
        var result = sb.ToString().Trim();
        return string.IsNullOrEmpty(result) ? "Artista desconhecido" : result;
    }

    private static (string Album, string? ReleaseMbid, string? Year) ReadFirstRelease(JsonElement rec)
    {
        if (!rec.TryGetProperty("releases", out var rels) || rels.ValueKind != JsonValueKind.Array)
            return (string.Empty, null, null);

        foreach (var rel in rels.EnumerateArray())
        {
            if (rel.ValueKind != JsonValueKind.Object) continue;
            var id = ReadStr(rel, "id");
            var title = ReadStr(rel, "title");
            var date = ReadStr(rel, "date");
            var year = date.Length >= 4 && date[..4].All(char.IsAsciiDigit) ? date[..4] : null;
            return (title.Trim(), RecognitionPrivacySanitizer.IsValidMbid(id) ? id : null, year);
        }
        return (string.Empty, null, null);
    }

    private static string ReadStr(JsonElement obj, string name) =>
        obj.TryGetProperty(name, out var el) && el.ValueKind == JsonValueKind.String
            ? el.GetString() ?? string.Empty
            : string.Empty;

    internal static async Task<byte[]> ReadBoundedAsync(HttpContent content, int maxBytes, CancellationToken ct)
    {
        if (content.Headers.ContentLength is long cl && cl > maxBytes)
            throw new MusicBrainzException("Resposta externa excede o limite de tamanho permitido.");

        using var stream = await content.ReadAsStreamAsync(ct);
        using var ms = new MemoryStream();
        var buffer = new byte[8192];
        int read;
        while ((read = await stream.ReadAsync(buffer, ct)) > 0)
        {
            if (ms.Length + read > maxBytes)
                throw new MusicBrainzException("Resposta externa excede o limite de tamanho permitido.");
            ms.Write(buffer, 0, read);
        }
        return ms.ToArray();
    }
}

public sealed record ValidatedCoverArt(byte[] Bytes, string ContentType, int Width, int Height, string ReleaseMbid);

/// <summary>
/// Validador leve e seguro de cabeçalhos PNG/JPEG (sem decodificar pixels não confiáveis).
/// </summary>
public static class CoverArtValidator
{
    public const int MaxCoverBytes = 5 * 1024 * 1024; // 5 MiB (alinhado com LibraryFiles.MaxCoverBytes)
    public const int MaxCoverDimension = 4096;

    public static bool TryValidateImage(
        ReadOnlySpan<byte> bytes,
        string? contentType,
        out string normalizedContentType,
        out int width,
        out int height,
        out string error)
    {
        normalizedContentType = string.Empty;
        width = 0;
        height = 0;
        error = string.Empty;

        if (bytes.Length < 24)
        {
            error = "Arquivo de capa vazio ou truncado.";
            return false;
        }
        if (bytes.Length > MaxCoverBytes)
        {
            error = "A capa excede o limite de 5 MiB.";
            return false;
        }

        var ct = (contentType ?? string.Empty).Trim().ToLowerInvariant();
        if (ct is not ("image/png" or "image/jpeg" or "image/jpg"))
        {
            error = "Tipo de conteúdo de capa não permitido. Use PNG ou JPEG.";
            return false;
        }

        if (IsPngSignature(bytes))
        {
            if (!ct.Equals("image/png", StringComparison.Ordinal))
            {
                error = "Assinatura PNG não corresponde ao cabeçalho Content-Type.";
                return false;
            }
            if (!TryReadPngDimensions(bytes, out width, out height))
            {
                error = "Dimensões PNG inválidas.";
                return false;
            }
            normalizedContentType = "image/png";
        }
        else if (IsJpegSignature(bytes))
        {
            if (ct is not ("image/jpeg" or "image/jpg"))
            {
                error = "Assinatura JPEG não corresponde ao cabeçalho Content-Type.";
                return false;
            }
            if (!TryReadJpegDimensions(bytes, out width, out height))
            {
                error = "Dimensões JPEG inválidas.";
                return false;
            }
            normalizedContentType = "image/jpeg";
        }
        else
        {
            error = "O arquivo recebido não é uma imagem PNG ou JPEG válida.";
            return false;
        }

        if (width is < 1 or > MaxCoverDimension || height is < 1 or > MaxCoverDimension)
        {
            error = $"Dimensões da capa ({width}×{height}) excedem o limite de {MaxCoverDimension}×{MaxCoverDimension} px.";
            return false;
        }

        return true;
    }

    private static bool IsPngSignature(ReadOnlySpan<byte> b) =>
        b.Length >= 24 &&
        b[0] == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47 &&
        b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A;

    private static bool IsJpegSignature(ReadOnlySpan<byte> b) =>
        b.Length >= 4 && b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF;

    private static bool TryReadPngDimensions(ReadOnlySpan<byte> b, out int width, out int height)
    {
        width = 0;
        height = 0;
        if (!b.Slice(12, 4).SequenceEqual("IHDR"u8)) return false;
        width = BinaryPrimitives.ReadInt32BigEndian(b.Slice(16, 4));
        height = BinaryPrimitives.ReadInt32BigEndian(b.Slice(20, 4));
        return width > 0 && height > 0;
    }

    private static bool TryReadJpegDimensions(ReadOnlySpan<byte> b, out int width, out int height)
    {
        width = 0;
        height = 0;
        var i = 2;
        while (i + 4 < b.Length)
        {
            if (b[i] != 0xFF) return false;
            while (i < b.Length && b[i] == 0xFF) i++;
            if (i >= b.Length) return false;

            var marker = b[i++];
            if (marker is 0xD9 or 0xDA) return false; // EOI ou SOS antes do SOF
            if (marker is 0x01 or (>= 0xD0 and <= 0xD7)) continue; // sem tamanho

            if (i + 2 > b.Length) return false;
            var segLen = BinaryPrimitives.ReadUInt16BigEndian(b.Slice(i, 2));
            if (segLen < 2 || i + segLen > b.Length) return false;

            // Marcadores SOF0..SOF3, SOF5..SOF7, SOF9..SOF11, SOF13..SOF15.
            if (marker is (>= 0xC0 and <= 0xC3) or (>= 0xC5 and <= 0xC7) or (>= 0xC9 and <= 0xCB) or (>= 0xCD and <= 0xCF))
            {
                if (segLen < 7) return false;
                height = BinaryPrimitives.ReadUInt16BigEndian(b.Slice(i + 3, 2));
                width = BinaryPrimitives.ReadUInt16BigEndian(b.Slice(i + 5, 2));
                return width > 0 && height > 0;
            }
            i += segLen;
        }
        return false;
    }
}

/// <summary>
/// Busca capas sob demanda no Cover Art Archive por release MBID válido.
/// Redirects HTTPS restritos exclusivamente ao acervo oficial (coverartarchive.org / archive.org).
/// </summary>
public sealed class CoverArtClient
{
    public const int MaxRedirects = 3;
    private readonly HttpClient _http;

    public CoverArtClient(HttpClient http)
    {
        _http = http ?? throw new ArgumentNullException(nameof(http));
    }

    public static bool IsAllowedArchiveHost(string host)
    {
        if (string.IsNullOrWhiteSpace(host)) return false;
        var h = host.Trim().TrimEnd('.').ToLowerInvariant();
        return h == "coverartarchive.org"
            || h.EndsWith(".coverartarchive.org", StringComparison.Ordinal)
            || h == "archive.org"
            || h.EndsWith(".archive.org", StringComparison.Ordinal);
    }

    public async Task<ValidatedCoverArt> FetchFrontCoverAsync(
        string releaseMbid,
        CancellationToken cancellationToken = default)
    {
        if (!RecognitionPrivacySanitizer.IsValidMbid(releaseMbid))
            throw new MusicBrainzException("Release MBID inválido para busca de capa.");

        var normalizedMbid = releaseMbid.Trim().ToLowerInvariant();
        var current = new Uri($"https://coverartarchive.org/release/{normalizedMbid}/front-500");

        for (var hop = 0; hop <= MaxRedirects; hop++)
        {
            if (!string.Equals(current.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase) ||
                !string.IsNullOrEmpty(current.UserInfo) ||
                !IsAllowedArchiveHost(current.Host))
            {
                throw new MusicBrainzException("Redirecionamento fora do acervo oficial HTTPS foi bloqueado.");
            }

            using var request = new HttpRequestMessage(HttpMethod.Get, current);
            request.Headers.TryAddWithoutValidation("User-Agent", OuviraVersionInfo.MusicBrainzUserAgent);

            HttpResponseMessage response;
            try
            {
                response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken);
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                throw new MusicBrainzException($"Falha ao baixar capa do Cover Art Archive: {ex.Message}");
            }

            using (response)
            {
                var status = (int)response.StatusCode;
                if (status is 301 or 302 or 303 or 307 or 308)
                {
                    if (hop == MaxRedirects)
                        throw new MusicBrainzException("Excesso de redirecionamentos ao buscar capa.");

                    var location = response.Headers.Location;
                    if (location is null)
                        throw new MusicBrainzException("Redirecionamento sem destino recebido do acervo.");

                    current = location.IsAbsoluteUri ? location : new Uri(current, location);
                    continue;
                }

                if (status == 404)
                    throw new MusicBrainzException("Nenhuma capa frontal encontrada para este lançamento.", status);
                if (!response.IsSuccessStatusCode)
                    throw new MusicBrainzException($"Cover Art Archive retornou erro HTTP {status}.", status);

                var bytes = await MusicBrainzClient.ReadBoundedAsync(response.Content, CoverArtValidator.MaxCoverBytes, cancellationToken);
                var contentType = response.Content.Headers.ContentType?.MediaType;
                if (!CoverArtValidator.TryValidateImage(bytes, contentType, out var normalizedType, out var width, out var height, out var error))
                    throw new MusicBrainzException(error);

                return new ValidatedCoverArt(bytes, normalizedType, width, height, normalizedMbid);
            }
        }

        throw new MusicBrainzException("Não foi possível obter a capa no limite de redirecionamentos.");
    }
}
