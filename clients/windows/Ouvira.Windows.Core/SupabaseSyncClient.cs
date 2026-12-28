using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Ouvira.Windows.Core;

/// <summary>
/// Cliente HTTP para autenticação Supabase e funções RPC do contrato docs/sync-v1.md.
/// </summary>
public sealed class SupabaseSyncClient
{
    public static readonly TimeSpan DefaultTimeout = TimeSpan.FromSeconds(20);
    public static readonly TimeSpan DefaultSettingsTimeout = TimeSpan.FromSeconds(10);

    private static readonly HashSet<string> AllowedPkceProviders = new(StringComparer.OrdinalIgnoreCase)
    {
        "google",
        "azure",
    };

    private readonly SupabaseSyncConfig _config;
    private readonly HttpClient _http;
    private readonly Func<DateTimeOffset> _nowUtc;

    public static HttpClient CreateHttpClient(TimeSpan? timeout = null) =>
        new(new HttpClientHandler { AllowAutoRedirect = false }, disposeHandler: true)
        {
            Timeout = timeout ?? DefaultTimeout,
        };

    public SupabaseSyncClient(SupabaseSyncConfig config, HttpClient http, Func<DateTimeOffset>? nowUtc = null)
    {
        _config = config ?? throw new ArgumentNullException(nameof(config));
        _http = http ?? throw new ArgumentNullException(nameof(http));
        _nowUtc = nowUtc ?? (() => DateTimeOffset.UtcNow);
    }

    public SupabaseSyncConfig Config => _config;

    private void EnsureConfigured()
    {
        if (!_config.IsConfigured)
        {
            throw new SyncValidationException(_config.DisabledReason ?? "Integração Supabase desativada.");
        }
    }

    private Uri BuildEndpoint(string relativePathAndQuery)
    {
        EnsureConfigured();
        var full = $"{_config.Url}{relativePathAndQuery}";
        if (!Uri.TryCreate(full, UriKind.Absolute, out var uri) ||
            !string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
        {
            throw new SyncValidationException("Apenas transporte HTTPS é permitido para sincronização.");
        }
        return uri;
    }

    /// <summary>
    /// Diagnóstico manual de GET /auth/v1/settings usando apenas apikey sobre HTTPS,
    /// sem redirecionamentos, com timeout explícito e mensagens sanitizadas.
    /// </summary>
    public async Task<SupabaseAuthSettings> GetAuthSettingsAsync(CancellationToken ct = default, TimeSpan? timeout = null)
    {
        EnsureConfigured();
        using var req = new HttpRequestMessage(HttpMethod.Get, BuildEndpoint("/auth/v1/settings"));
        req.Headers.Add("apikey", _config.PublishableKey);
        req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));

        var (doc, statusCode) = await SendJsonWithStatusAsync(req, ct, timeout ?? DefaultSettingsTimeout).ConfigureAwait(false);
        using (doc)
        {
            return ParseAuthSettings(doc.RootElement, statusCode);
        }
    }

    public async Task<SyncSession> SignInWithPasswordAsync(string email, string password, CancellationToken ct = default)
    {
        EnsureConfigured();
        var trimmedEmail = (email ?? string.Empty).Trim();
        if (string.IsNullOrWhiteSpace(trimmedEmail) || !trimmedEmail.Contains('@'))
        {
            throw new SyncValidationException("Informe um e-mail válido.");
        }
        if (string.IsNullOrEmpty(password))
        {
            throw new SyncValidationException("Informe a senha.");
        }

        var body = JsonSerializer.Serialize(new { email = trimmedEmail, password });
        using var req = new HttpRequestMessage(HttpMethod.Post, BuildEndpoint("/auth/v1/token?grant_type=password"))
        {
            Content = new StringContent(body, Encoding.UTF8, "application/json"),
        };
        req.Headers.Add("apikey", _config.PublishableKey);
        req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));

        using var doc = await SendJsonAsync(req, ct).ConfigureAwait(false);
        return ParseAuthSession(doc.RootElement, "email", MaskEmail(trimmedEmail));
    }

    public async Task<SyncSession> RefreshSessionAsync(SyncSession session, CancellationToken ct = default)
    {
        EnsureConfigured();
        if (session is null || string.IsNullOrWhiteSpace(session.RefreshToken))
        {
            throw new SyncValidationException("Sua sessão expirou. Entre novamente.");
        }

        var body = JsonSerializer.Serialize(new { refresh_token = session.RefreshToken });
        using var req = new HttpRequestMessage(HttpMethod.Post, BuildEndpoint("/auth/v1/token?grant_type=refresh_token"))
        {
            Content = new StringContent(body, Encoding.UTF8, "application/json"),
        };
        req.Headers.Add("apikey", _config.PublishableKey);
        req.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));

        using var doc = await SendJsonAsync(req, ct).ConfigureAwait(false);
        return ParseAuthSession(doc.RootElement, session.Provider, session.AccountLabel);
    }

    /// <summary>
    /// Gera URL de autorização PKCE (S256) para Google ou Microsoft (azure). Apple permanece oculta.
    /// </summary>
    public PkceAuthRequest CreatePkceAuthorization(string provider, string redirectUri)
    {
        EnsureConfigured();
        var normalized = (provider ?? string.Empty).Trim().ToLowerInvariant();
        if (!AllowedPkceProviders.Contains(normalized))
        {
            throw new SyncValidationException("Provedor não suportado. Use Google ou Microsoft (azure).");
        }
        ValidateRedirectUri(redirectUri);

        var verifier = Base64Url(RandomNumberGenerator.GetBytes(32));
        var challenge = Base64Url(SHA256.HashData(Encoding.ASCII.GetBytes(verifier)));
        var state = Base64Url(RandomNumberGenerator.GetBytes(16));

        var callback = redirectUri + (redirectUri.Contains('?') ? "&" : "?") + "attempt=" + state;
        var authUri = BuildEndpoint(
            $"/auth/v1/authorize?provider={Uri.EscapeDataString(normalized)}" +
            $"&redirect_to={Uri.EscapeDataString(callback)}" +
            (normalized == "azure" ? "&scopes=email" : "") +
            $"&code_challenge={Uri.EscapeDataString(challenge)}" +
            "&code_challenge_method=s256");

        return new PkceAuthRequest(normalized, authUri.AbsoluteUri, verifier, state, callback);
    }

    public async Task<SyncSession> ExchangePkceCodeAsync(PkceAuthRequest pkce, string authCode, string? returnedState = null, CancellationToken ct = default)
    {
        EnsureConfigured();
        if (pkce is null) throw new SyncValidationException("Fluxo PKCE não iniciado.");
        var code = (authCode ?? string.Empty).Trim();
        if (string.IsNullOrEmpty(code))
        {
            throw new SyncValidationException("Informe o código de autorização retornado pelo provedor.");
        }
        if (returnedState is null || !CryptographicOperations.FixedTimeEquals(
            Encoding.UTF8.GetBytes(pkce.State),
            Encoding.UTF8.GetBytes(returnedState.Trim())))
        {
            throw new SyncValidationException("Estado PKCE inválido. Reinicie o login.");
        }

        var body = JsonSerializer.Serialize(new
        {
            auth_code = code,
            code_verifier = pkce.CodeVerifier,
        });
        using var req = new HttpRequestMessage(HttpMethod.Post, BuildEndpoint("/auth/v1/token?grant_type=pkce"))
        {
            Content = new StringContent(body, Encoding.UTF8, "application/json"),
        };
        req.Headers.Add("apikey", _config.PublishableKey);

        using var doc = await SendJsonAsync(req, ct).ConfigureAwait(false);
        return ParseAuthSession(doc.RootElement, pkce.Provider, pkce.Provider == "azure" ? "Conta Microsoft" : "Conta Google");
    }

    public async Task SignOutAsync(SyncSession session, CancellationToken ct = default)
    {
        if (!_config.IsConfigured || string.IsNullOrWhiteSpace(session.AccessToken)) return;

        using var req = new HttpRequestMessage(HttpMethod.Post, BuildEndpoint("/auth/v1/logout?scope=local"))
        {
            Content = new StringContent("{}", Encoding.UTF8, "application/json"),
        };
        req.Headers.Add("apikey", _config.PublishableKey);
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", session.AccessToken);

        try
        {
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            _ = resp.StatusCode;
        }
        catch
        {
            // Logout local sempre conclui mesmo se a rede estiver indisponível.
        }
    }

    public async Task<IReadOnlyList<SyncProfile>> ListProfilesAsync(SyncSession session, CancellationToken ct = default)
    {
        using var doc = await CallRpcAsync(session, "ouvira_profiles", "{}", ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_profiles");
        if (!root.TryGetProperty("profiles", out var arr) || arr.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("Resposta inválida de ouvira_profiles.");
        }

        var profiles = new List<SyncProfile>();
        foreach (var el in arr.EnumerateArray())
        {
            var id = ReadGuid(el, "id", "perfil");
            var name = ReadString(el, "name", "perfil");
            profiles.Add(new SyncProfile(id, name));
        }
        return profiles;
    }

    public async Task<SyncRegisterResult> RegisterDeviceAsync(
        SyncSession session,
        string name,
        Guid? profileId,
        Guid deviceId,
        string label,
        CancellationToken ct = default)
    {
        var trimmedName = (name ?? string.Empty).Trim();
        var trimmedLabel = (label ?? string.Empty).Trim();
        if (string.IsNullOrWhiteSpace(trimmedName) || trimmedName.Length > SyncQueueCodec.MaxNameLength)
        {
            throw new SyncValidationException($"Nome do perfil deve ter entre 1 e {SyncQueueCodec.MaxNameLength} caracteres.");
        }
        if (string.IsNullOrWhiteSpace(trimmedLabel) || trimmedLabel.Length > 80)
        {
            throw new SyncValidationException("Rótulo do dispositivo deve ter entre 1 e 80 caracteres.");
        }
        if (deviceId == Guid.Empty)
        {
            throw new SyncValidationException("O identificador do dispositivo precisa ser um UUID válido.");
        }
        if (profileId.HasValue && profileId.Value == Guid.Empty)
        {
            throw new SyncValidationException("O identificador do perfil precisa ser um UUID válido.");
        }

        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            writer.WriteStartObject();
            writer.WriteString("p_name", trimmedName);
            if (profileId.HasValue) writer.WriteString("p_profile", profileId.Value.ToString("D"));
            else writer.WriteNull("p_profile");
            writer.WriteString("p_device", deviceId.ToString("D"));
            writer.WriteString("p_label", trimmedLabel);
            writer.WriteEndObject();
        }

        var payload = Encoding.UTF8.GetString(ms.ToArray());
        using var doc = await CallRpcAsync(session, "ouvira_register", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_register");

        if (!root.TryGetProperty("profile", out var profileEl) || profileEl.ValueKind != JsonValueKind.Object)
        {
            throw new SyncValidationException("Resposta inválida de ouvira_register.");
        }

        var profile = new SyncProfile(
            ReadGuid(profileEl, "id", "ouvira_register.profile"),
            ReadString(profileEl, "name", "ouvira_register.profile"));
        var returnedDevice = ReadGuid(root, "device", "ouvira_register");
        return new SyncRegisterResult(profile, returnedDevice);
    }

    public async Task<IReadOnlyList<SyncDevice>> ListDevicesAsync(SyncSession session, Guid profileId, CancellationToken ct = default)
    {
        if (profileId == Guid.Empty) throw new SyncValidationException("Selecione um perfil válido.");
        var payload = JsonSerializer.Serialize(new { p_profile = profileId.ToString("D") });
        using var doc = await CallRpcAsync(session, "ouvira_devices", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_devices");

        if (!root.TryGetProperty("devices", out var arr) || arr.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("Resposta inválida de ouvira_devices.");
        }

        var devices = new List<SyncDevice>();
        foreach (var el in arr.EnumerateArray())
        {
            devices.Add(new SyncDevice(
                ReadGuid(el, "id", "ouvira_devices"),
                ReadString(el, "label", "ouvira_devices"),
                ReadBool(el, "revoked", "ouvira_devices")));
        }
        return devices;
    }

    public async Task<bool> RevokeDeviceAsync(SyncSession session, Guid profileId, Guid deviceId, CancellationToken ct = default)
    {
        if (profileId == Guid.Empty || deviceId == Guid.Empty)
        {
            throw new SyncValidationException("Perfil e dispositivo válidos são obrigatórios para revogação.");
        }
        var payload = JsonSerializer.Serialize(new
        {
            p_profile = profileId.ToString("D"),
            p_device = deviceId.ToString("D"),
        });
        using var doc = await CallRpcAsync(session, "ouvira_revoke", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_revoke");
        return ReadBool(root, "revoked", "ouvira_revoke");
    }

    public async Task<SyncPullResult> PullAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        long afterSeq,
        CancellationToken ct = default)
    {
        if (profileId == Guid.Empty || deviceId == Guid.Empty)
        {
            throw new SyncValidationException("Vincule este dispositivo a um perfil antes de sincronizar.");
        }
        if (afterSeq < 0)
        {
            throw new SyncValidationException("Cursor de pull inválido.");
        }

        var payload = JsonSerializer.Serialize(new
        {
            p_profile = profileId.ToString("D"),
            p_device = deviceId.ToString("D"),
            p_after = afterSeq,
        });
        using var doc = await CallRpcAsync(session, "ouvira_pull", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_pull");

        var cursor = ReadLong(root, "cursor", "ouvira_pull");
        var more = ReadBool(root, "more", "ouvira_pull");
        if (cursor < afterSeq)
        {
            throw new SyncValidationException("O servidor retornou um cursor não monotônico.");
        }

        if (!root.TryGetProperty("documents", out var arr) || arr.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("Resposta inválida de ouvira_pull.");
        }

        var docs = new List<SyncRemoteDocument>();
        foreach (var el in arr.EnumerateArray())
        {
            docs.Add(ParseRemoteDocument(el, "ouvira_pull"));
        }

        return new SyncPullResult(cursor, more, docs);
    }

    public async Task<SyncPushResult> PushAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        Guid opId,
        Guid docId,
        long baseVersion,
        SyncQueueDocument? body,
        bool deleted,
        CancellationToken ct = default)
    {
        if (profileId == Guid.Empty || deviceId == Guid.Empty)
        {
            throw new SyncValidationException("Vincule este dispositivo a um perfil antes de enviar a fila.");
        }
        if (opId == Guid.Empty || docId == Guid.Empty)
        {
            throw new SyncValidationException("Identificadores p_op e p_id devem ser UUIDs válidos.");
        }
        if (baseVersion < 0)
        {
            throw new SyncValidationException("Versão base p_base não pode ser negativa.");
        }
        if (deleted && body is not null)
        {
            throw new SyncValidationException("Tombstone deve ter body nulo.");
        }
        if (!deleted && body is null)
        {
            throw new SyncValidationException("Documento de fila obrigatório quando p_deleted é false.");
        }

        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            writer.WriteStartObject();
            writer.WriteString("p_profile", profileId.ToString("D"));
            writer.WriteString("p_device", deviceId.ToString("D"));
            writer.WriteString("p_op", opId.ToString("D"));
            writer.WriteString("p_id", docId.ToString("D"));
            writer.WriteNumber("p_base", baseVersion);
            writer.WritePropertyName("p_body");
            if (deleted) writer.WriteNullValue();
            else SyncQueueCodec.WriteBody(writer, body!);
            writer.WriteBoolean("p_deleted", deleted);
            writer.WriteEndObject();
        }

        var payload = Encoding.UTF8.GetString(ms.ToArray());
        using var doc = await CallRpcAsync(session, "ouvira_push", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_push");

        var status = ReadString(root, "status", "ouvira_push");
        if (status is not ("applied" or "conflict"))
        {
            throw new SyncValidationException($"Status de ouvira_push desconhecido: {status}.");
        }

        SyncRemoteDocument? remoteDoc = null;
        if (root.TryGetProperty("document", out var docEl) && docEl.ValueKind != JsonValueKind.Null)
        {
            remoteDoc = ParseRemoteDocument(docEl, "ouvira_push.document");
        }

        if (status == "applied" && remoteDoc is null)
        {
            throw new SyncValidationException("Resposta aplicada de ouvira_push sem documento retornado.");
        }

        return new SyncPushResult(status, remoteDoc);
    }

    // ===== Grupos e seleções compartilhadas (docs/contrato-0.2.4.md) =====

    public async Task<IReadOnlyList<SyncGroup>> ListGroupsAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        CancellationToken ct = default)
    {
        RequireProfileAndDevice(profileId, deviceId);
        var payload = JsonSerializer.Serialize(new
        {
            p_profile = profileId.ToString("D"),
            p_device = deviceId.ToString("D"),
        });
        using var doc = await CallRpcAsync(session, "ouvira_org_list", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_org_list");
        if (!root.TryGetProperty("groups", out var arr) || arr.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("Resposta inválida de ouvira_org_list.");
        }

        var groups = new List<SyncGroup>();
        foreach (var el in arr.EnumerateArray())
        {
            var obj = ExpectObject(el, "ouvira_org_list.groups");
            var id = ReadGuid(obj, "id", "ouvira_org_list.groups");
            var name = ReadString(obj, "name", "ouvira_org_list.groups");
            Guid? parentId = null;
            if (obj.TryGetProperty("parent", out var parentEl) && parentEl.ValueKind == JsonValueKind.String)
            {
                if (Guid.TryParse(parentEl.GetString(), out var parsedParent) && parsedParent != Guid.Empty)
                {
                    parentId = parsedParent;
                }
            }
            string? role = null;
            if (obj.TryGetProperty("role", out var roleEl) && roleEl.ValueKind == JsonValueKind.String)
            {
                role = roleEl.GetString();
            }
            var memberCount = obj.TryGetProperty("members", out var membersEl) && membersEl.ValueKind == JsonValueKind.Number && membersEl.TryGetInt32(out var mc)
                ? Math.Max(0, mc)
                : 0;
            groups.Add(new SyncGroup(id, name, parentId, role, memberCount));
        }
        return groups;
    }

    public async Task<IReadOnlyList<SharedSelectionSummary>> ListSharesAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        Guid groupId,
        CancellationToken ct = default)
    {
        RequireProfileAndDevice(profileId, deviceId);
        if (groupId == Guid.Empty) throw new SyncValidationException("Selecione um grupo válido.");

        var payload = JsonSerializer.Serialize(new
        {
            p_profile = profileId.ToString("D"),
            p_device = deviceId.ToString("D"),
            p_group = groupId.ToString("D"),
        });
        using var doc = await CallRpcAsync(session, "ouvira_share_list", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_share_list");
        if (!root.TryGetProperty("items", out var arr) || arr.ValueKind != JsonValueKind.Array)
        {
            throw new SyncValidationException("Resposta inválida de ouvira_share_list.");
        }

        var items = new List<SharedSelectionSummary>();
        foreach (var el in arr.EnumerateArray())
        {
            var obj = ExpectObject(el, "ouvira_share_list.items");
            var id = ReadGuid(obj, "id", "ouvira_share_list.items");
            var name = ReadString(obj, "name", "ouvira_share_list.items");
            var countLong = ReadLong(obj, "count", "ouvira_share_list.items");
            if (countLong < 0 || countLong > int.MaxValue)
            {
                throw new SyncValidationException("Contagem inválida em ouvira_share_list.");
            }
            var mine = ReadBool(obj, "mine", "ouvira_share_list.items");
            var canRemove = ReadBool(obj, "canRemove", "ouvira_share_list.items");
            items.Add(new SharedSelectionSummary(id, name, (int)countLong, mine, canRemove));
        }
        return items;
    }

    public async Task<Guid> PublishShareAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        Guid groupId,
        Guid shareId,
        string name,
        SharedSelectionBody body,
        CancellationToken ct = default)
    {
        RequireProfileAndDevice(profileId, deviceId);
        if (groupId == Guid.Empty) throw new SyncValidationException("Selecione um grupo válido.");
        if (shareId == Guid.Empty) throw new SyncValidationException("O identificador p_id da seleção deve ser um UUID válido.");
        ShareBodyCodec.ValidateShareName(name);
        _ = ShareBodyCodec.SerializeBody(body); // Valida metadados e limite de 256 KiB.

        var trimmedName = name.Trim();
        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms))
        {
            writer.WriteStartObject();
            writer.WriteString("p_profile", profileId.ToString("D"));
            writer.WriteString("p_device", deviceId.ToString("D"));
            writer.WriteString("p_group", groupId.ToString("D"));
            writer.WriteString("p_id", shareId.ToString("D"));
            writer.WriteString("p_name", trimmedName);
            writer.WritePropertyName("p_body");
            ShareBodyCodec.WriteBody(writer, body);
            writer.WriteEndObject();
        }

        var payload = Encoding.UTF8.GetString(ms.ToArray());
        using var doc = await CallRpcAsync(session, "ouvira_share_publish", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_share_publish");
        var returnedId = ReadGuid(root, "id", "ouvira_share_publish");
        if (returnedId != shareId)
        {
            throw new SyncValidationException("O servidor retornou um identificador diferente do enviado em ouvira_share_publish.");
        }
        return returnedId;
    }

    public async Task<SharedSelectionDetail> GetShareAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        Guid groupId,
        Guid shareId,
        CancellationToken ct = default)
    {
        RequireProfileAndDevice(profileId, deviceId);
        if (groupId == Guid.Empty) throw new SyncValidationException("Selecione um grupo válido.");
        if (shareId == Guid.Empty) throw new SyncValidationException("Selecione uma seleção válida.");

        var payload = JsonSerializer.Serialize(new
        {
            p_profile = profileId.ToString("D"),
            p_device = deviceId.ToString("D"),
            p_group = groupId.ToString("D"),
            p_id = shareId.ToString("D"),
        });
        using var doc = await CallRpcAsync(session, "ouvira_share_get", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_share_get");
        var returnedId = ReadGuid(root, "id", "ouvira_share_get");
        if (returnedId != shareId)
        {
            throw new SyncValidationException("A seleção retornada não corresponde ao identificador solicitado.");
        }
        var name = ReadString(root, "name", "ouvira_share_get");
        if (!root.TryGetProperty("body", out var bodyEl))
        {
            throw new SyncValidationException("Campo body ausente em ouvira_share_get.");
        }
        var body = ShareBodyCodec.ParseAndValidateBody(bodyEl);
        var mine = ReadBool(root, "mine", "ouvira_share_get");
        var canRemove = ReadBool(root, "canRemove", "ouvira_share_get");
        return new SharedSelectionDetail(returnedId, name, body, mine, canRemove);
    }

    public async Task<bool> RemoveShareAsync(
        SyncSession session,
        Guid profileId,
        Guid deviceId,
        Guid groupId,
        Guid shareId,
        CancellationToken ct = default)
    {
        RequireProfileAndDevice(profileId, deviceId);
        if (groupId == Guid.Empty) throw new SyncValidationException("Selecione um grupo válido.");
        if (shareId == Guid.Empty) throw new SyncValidationException("Selecione uma seleção válida.");

        var payload = JsonSerializer.Serialize(new
        {
            p_profile = profileId.ToString("D"),
            p_device = deviceId.ToString("D"),
            p_group = groupId.ToString("D"),
            p_id = shareId.ToString("D"),
        });
        using var doc = await CallRpcAsync(session, "ouvira_share_remove", payload, ct).ConfigureAwait(false);
        var root = ExpectObject(doc.RootElement, "ouvira_share_remove");
        return ReadBool(root, "removed", "ouvira_share_remove");
    }

    private static void RequireProfileAndDevice(Guid profileId, Guid deviceId)
    {
        if (profileId == Guid.Empty || deviceId == Guid.Empty)
        {
            throw new SyncValidationException("Vincule este dispositivo a um perfil antes de acessar grupos.");
        }
    }

    internal async Task<string> ControlAsync(SyncSession session, Guid profile, Guid device, Guid target,
        string action, CancellationToken ct)
    {
        if (target == device || target == Guid.Empty || action is not ("play" or "pause" or "next" or "previous"))
            throw new SyncValidationException("Escolha outro aparelho e um comando válido.");
        var query = JsonSerializer.Serialize(new { p_profile = profile, p_device = device });
        using var list = await CallRpcAsync(session, "ouvira_connect_devices", query, ct);
        if (!list.RootElement.GetProperty("devices").EnumerateArray().Any(row =>
            row.GetProperty("id").GetGuid() == target && row.GetProperty("acceptCommands").GetBoolean()
            && !row.GetProperty("revoked").GetBoolean() && row.GetProperty("online").GetBoolean()))
            throw new SyncValidationException("Ative o controle pela internet no aparelho de destino.");
        var id = Guid.NewGuid();
        var payload = JsonSerializer.Serialize(new { p_profile = profile, p_device = device, p_command = id,
            p_target = target, p_type = action, p_payload = new { }, p_ttl_sec = 15 });
        var check = JsonSerializer.Serialize(new { p_profile = profile, p_device = device, p_command = id });
        for (var attempt = 0; attempt < 4; attempt++)
        {
            if (attempt > 0) await Task.Delay(1500, ct);
            using var response = await CallRpcAsync(session, attempt == 0 ? "ouvira_connect_send" : "ouvira_connect_status",
                attempt == 0 ? payload : check, ct);
            var command = response.RootElement.GetProperty("command");
            if (command.GetProperty("id").GetGuid() != id || command.GetProperty("target").GetGuid() != target ||
                command.GetProperty("sender").GetGuid() != device || command.GetProperty("type").GetString() != action)
                throw new SyncValidationException("A confirmação não corresponde ao comando enviado.");
            var status = command.GetProperty("status").GetString();
            if (status is "executed" or "awaiting_interaction" or "expired" or "rejected") return status;
            if (status != "pending") throw new SyncValidationException("Resposta de controle inválida.");
        }
        return "pending";
    }

    private async Task<JsonDocument> CallRpcAsync(SyncSession session, string rpcName, string jsonBody, CancellationToken ct)
    {
        EnsureConfigured();
        if (session is null || string.IsNullOrWhiteSpace(session.AccessToken))
        {
            throw new SyncValidationException("Faça login na conta Ouvira antes de sincronizar.");
        }
        if (session.IsExpired(_nowUtc()))
        {
            throw new SyncValidationException("Sua sessão expirou. Entre novamente.");
        }

        using var req = new HttpRequestMessage(HttpMethod.Post, BuildEndpoint($"/rest/v1/rpc/{rpcName}"))
        {
            Content = new StringContent(jsonBody, Encoding.UTF8, "application/json"),
        };
        req.Headers.Add("apikey", _config.PublishableKey);
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", session.AccessToken);
        return await SendJsonAsync(req, ct).ConfigureAwait(false);
    }

    private async Task<JsonDocument> SendJsonAsync(HttpRequestMessage req, CancellationToken ct)
    {
        var (doc, _) = await SendJsonWithStatusAsync(req, ct).ConfigureAwait(false);
        return doc;
    }

    private async Task<(JsonDocument Document, int StatusCode)> SendJsonWithStatusAsync(
        HttpRequestMessage req,
        CancellationToken ct,
        TimeSpan? timeout = null)
    {
        CancellationTokenSource? timeoutCts = null;
        var effectiveToken = ct;
        if (timeout.HasValue)
        {
            timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeoutCts.CancelAfter(timeout.Value);
            effectiveToken = timeoutCts.Token;
        }

        using (timeoutCts)
        {
            HttpResponseMessage resp;
            try
            {
                resp = await _http.SendAsync(req, effectiveToken).ConfigureAwait(false);
            }
            catch (OperationCanceledException ex) when (!ct.IsCancellationRequested)
            {
                throw new SyncTransportException("Tempo esgotado ao comunicar com o servidor de sincronização.", null, isTransient: true, ex);
            }
            catch (HttpRequestException ex)
            {
                throw new SyncTransportException("Sem conexão com o servidor de sincronização.", null, isTransient: true, ex);
            }

            using (resp)
            {
                var status = (int)resp.StatusCode;
                if (status is >= 300 and <= 399)
                {
                    throw new SyncTransportException(
                        $"Redirecionamento HTTP ({status}) bloqueado por segurança. Verifique a URL HTTPS configurada.",
                        status,
                        isTransient: false);
                }

                string raw;
                try
                {
                    raw = await resp.Content.ReadAsStringAsync(effectiveToken).ConfigureAwait(false);
                }
                catch (OperationCanceledException ex) when (!ct.IsCancellationRequested)
                {
                    throw new SyncTransportException("Tempo esgotado ao ler a resposta do servidor.", null, isTransient: true, ex);
                }

                if (!resp.IsSuccessStatusCode)
                {
                    var transient = status == 429 || status >= 500;
                    var safeMessage = ExtractSafeErrorMessage(raw, status);
                    throw new SyncTransportException(safeMessage, status, transient);
                }

                try
                {
                    return (JsonDocument.Parse(string.IsNullOrWhiteSpace(raw) ? "{}" : raw), status);
                }
                catch (JsonException)
                {
                    throw new SyncValidationException("Resposta JSON inválida do servidor.");
                }
            }
        }
    }

    private static string ExtractSafeErrorMessage(string raw, int statusCode)
    {
        if (statusCode is >= 300 and <= 399)
        {
            return $"Redirecionamento HTTP ({statusCode}) bloqueado por segurança. Verifique a URL HTTPS configurada.";
        }

        try
        {
            if (!string.IsNullOrWhiteSpace(raw))
            {
                using var doc = JsonDocument.Parse(raw);
                if (doc.RootElement.ValueKind == JsonValueKind.Object)
                {
                    foreach (var key in new[] { "error_code", "error", "code" })
                    {
                        if (doc.RootElement.TryGetProperty(key, out var codeEl) && codeEl.ValueKind == JsonValueKind.String)
                        {
                            var mapped = MapKnownErrorCode(codeEl.GetString());
                            if (mapped is not null) return mapped;
                        }
                    }

                    foreach (var key in new[] { "msg", "error_description", "message" })
                    {
                        if (doc.RootElement.TryGetProperty(key, out var msgEl) && msgEl.ValueKind == JsonValueKind.String)
                        {
                            var mapped = MapKnownErrorText(msgEl.GetString());
                            if (mapped is not null) return mapped;
                        }
                    }
                }
            }
        }
        catch
        {
            // Evita expor corpo bruto, HTML, tokens ou detalhes internos.
        }

        return statusCode switch
        {
            400 => "Pedido recusado pelo servidor (400). Confira os dados informados.",
            401 => "Sessão inválida ou credenciais recusadas (401).",
            403 => "Acesso negado ou dispositivo revogado (403).",
            404 => "Recurso de sincronização não encontrado (404).",
            409 => "Conflito detectado pelo servidor (409).",
            422 => "Dados não aceitos pelo servidor (422).",
            429 => "Muitas requisições; tente novamente em instantes (429).",
            >= 500 => $"Servidor temporariamente indisponível ({statusCode}).",
            _ => $"Falha na sincronização (HTTP {statusCode}).",
        };
    }

    private static string? MapKnownErrorCode(string? code) => code?.Trim().ToLowerInvariant() switch
    {
        "invalid_credentials" or "invalid_grant" => "E-mail ou senha inválidos.",
        "email_not_confirmed" => "E-mail ainda não confirmado. Confirme a conta antes de entrar.",
        "signup_disabled" or "email_provider_disabled" or "provider_disabled" =>
            "Cadastro ou provedor desativado neste servidor (modo privado por convite).",
        "user_banned" => "Esta conta está bloqueada no servidor.",
        "over_request_rate_limit" or "over_email_send_rate_limit" =>
            "Muitas tentativas; aguarde alguns instantes e tente novamente.",
        "session_not_found" or "session_expired" or "refresh_token_not_found" or "refresh_token_already_used" =>
            "Sua sessão expirou ou foi encerrada. Entre novamente.",
        "bad_jwt" or "pgrst301" or "pgrst302" => "Sessão inválida ou expirada. Entre novamente.",
        "no_authorization" => "Cabeçalho de autenticação recusado pelo servidor.",
        "invalid_api_key" or "bad_apikey" => "Chave pública (apikey) recusada pelo servidor.",
        "validation_failed" => "Dados inválidos. Confira o e-mail e a senha.",
        "flow_state_expired" or "flow_state_not_found" => "O login no navegador expirou. Inicie novamente.",
        "42501" => "Acesso negado ou dispositivo revogado (42501).",
        "22023" => "Pedido inválido recusado pelo servidor (22023).",
        "pgrst202" => "Função de sincronização não encontrada no servidor.",
        _ => null,
    };

    private static string? MapKnownErrorText(string? text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        var lower = text.Trim().ToLowerInvariant();
        if (lower.Contains("invalid login credentials")) return "E-mail ou senha inválidos.";
        if (lower.Contains("email not confirmed")) return "E-mail ainda não confirmado. Confirme a conta antes de entrar.";
        if (lower.Contains("invalid api key")) return "Chave pública (apikey) recusada pelo servidor.";
        if (lower.Contains("signups not allowed") || lower.Contains("signup disabled"))
            return "Cadastro público desativado neste servidor (modo privado por convite).";
        return null;
    }

    private SupabaseAuthSettings ParseAuthSettings(JsonElement root, int statusCode)
    {
        var obj = ExpectObject(root, "auth/settings");
        if (!obj.TryGetProperty("external", out var extEl) || extEl.ValueKind != JsonValueKind.Object)
        {
            throw new SyncValidationException("Resposta de /auth/v1/settings sem objeto external válido.");
        }

        var emailEnabled = ReadStrictTrueIfPresent(extEl, "email");
        var googleEnabled = ReadStrictTrueIfPresent(extEl, "google");
        var azureEnabled = ReadStrictTrueIfPresent(extEl, "azure");
        var disableSignup = ReadOptionalBool(obj, "disable_signup");
        var mailerAutoConfirm = ReadOptionalBool(obj, "mailer_autoconfirm");

        return new SupabaseAuthSettings(
            emailEnabled,
            googleEnabled,
            azureEnabled,
            disableSignup,
            mailerAutoConfirm,
            statusCode,
            _nowUtc());
    }

    private SyncSession ParseAuthSession(JsonElement root, string provider, string fallbackLabel)
    {
        var obj = ExpectObject(root, "auth");
        if (obj.TryGetProperty("token_type", out var ttEl))
        {
            if (ttEl.ValueKind != JsonValueKind.String ||
                !string.Equals(ttEl.GetString(), "bearer", StringComparison.OrdinalIgnoreCase))
            {
                throw new SyncValidationException("Tipo de token de autenticação incompatível.");
            }
        }

        var accessToken = ReadString(obj, "access_token", "auth");
        if (string.IsNullOrWhiteSpace(accessToken) || accessToken.Any(c => char.IsWhiteSpace(c) || char.IsControl(c)))
        {
            throw new SyncValidationException("Resposta de autenticação com access_token inválido.");
        }

        string? refreshToken = null;
        if (obj.TryGetProperty("refresh_token", out var rt) && rt.ValueKind == JsonValueKind.String)
        {
            var rtVal = rt.GetString();
            if (!string.IsNullOrWhiteSpace(rtVal) && !rtVal.Any(c => char.IsWhiteSpace(c) || char.IsControl(c)))
            {
                refreshToken = rtVal;
            }
        }

        DateTimeOffset? expiresAt = null;
        if (obj.TryGetProperty("expires_in", out var exp) && exp.ValueKind == JsonValueKind.Number)
        {
            long expSec = 0;
            if (exp.TryGetInt64(out var i)) expSec = i;
            else if (exp.TryGetDouble(out var d) && double.IsFinite(d)) expSec = (long)d;
            if (expSec > 0)
            {
                expiresAt = _nowUtc().AddSeconds(expSec);
            }
        }
        if (!expiresAt.HasValue && obj.TryGetProperty("expires_at", out var expAt) && expAt.ValueKind == JsonValueKind.Number)
        {
            long expUnix = 0;
            if (expAt.TryGetInt64(out var i)) expUnix = i;
            else if (expAt.TryGetDouble(out var d) && double.IsFinite(d)) expUnix = (long)d;
            if (expUnix > 0 && expUnix <= DateTimeOffset.MaxValue.ToUnixTimeSeconds())
            {
                expiresAt = DateTimeOffset.FromUnixTimeSeconds(expUnix);
            }
        }

        if (!obj.TryGetProperty("user", out var userEl) || userEl.ValueKind != JsonValueKind.Object)
        {
            throw new SyncValidationException("Resposta de autenticação sem objeto de usuário.");
        }

        var userId = ReadGuid(userEl, "id", "auth.user");
        var label = fallbackLabel;
        if (userEl.TryGetProperty("email", out var em) && em.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(em.GetString()))
        {
            label = MaskEmail(em.GetString()!);
        }

        return new SyncSession(accessToken, userId, label, provider, refreshToken, expiresAt);
    }

    private static SyncRemoteDocument ParseRemoteDocument(JsonElement el, string ctx)
    {
        var obj = ExpectObject(el, ctx);
        var id = ReadGuid(obj, "id", ctx);
        var version = ReadLong(obj, "version", ctx);
        var seq = ReadLong(obj, "seq", ctx);
        var deleted = ReadBool(obj, "deleted", ctx);

        if (version < 0 || seq < 0)
        {
            throw new SyncValidationException($"Versão ou seq negativa em {ctx}.");
        }

        if (!obj.TryGetProperty("body", out var bodyEl))
        {
            throw new SyncValidationException($"Campo body ausente em {ctx}.");
        }

        if (deleted)
        {
            if (bodyEl.ValueKind != JsonValueKind.Null)
            {
                throw new SyncValidationException("Tombstone recebido com body não nulo.");
            }
            return new SyncRemoteDocument(id, version, seq, true, null);
        }

        var body = SyncQueueCodec.ParseAndValidateBody(bodyEl);
        return new SyncRemoteDocument(id, version, seq, false, body);
    }

    private static void ValidateRedirectUri(string redirectUri)
    {
        if (!Uri.TryCreate(redirectUri, UriKind.Absolute, out var uri))
        {
            throw new SyncValidationException("URI de retorno PKCE inválida.");
        }
        if (!string.IsNullOrEmpty(uri.UserInfo))
        {
            throw new SyncValidationException("URI de retorno PKCE não pode conter credenciais.");
        }
        var scheme = uri.Scheme.ToLowerInvariant();
        if (scheme == "https" || scheme == "ouvira") return;
        if (scheme == "http" && string.Equals(uri.Host, "127.0.0.1", StringComparison.Ordinal)) return;
        throw new SyncValidationException("URI de retorno PKCE deve usar https://, ouvira:// ou loopback.");
    }

    private static JsonElement ExpectObject(JsonElement el, string ctx)
    {
        if (el.ValueKind != JsonValueKind.Object)
        {
            throw new SyncValidationException($"Resposta de {ctx} deve ser um único objeto JSON.");
        }
        return el;
    }

    private static Guid ReadGuid(JsonElement obj, string name, string ctx)
    {
        var raw = ReadString(obj, name, ctx);
        if (!Guid.TryParse(raw, out var id) || id == Guid.Empty)
        {
            throw new SyncValidationException($"UUID inválido em {ctx}.{name}.");
        }
        return id;
    }

    private static string ReadString(JsonElement obj, string name, string ctx)
    {
        if (!obj.TryGetProperty(name, out var el) || el.ValueKind != JsonValueKind.String)
        {
            throw new SyncValidationException($"Campo {name} ausente ou inválido em {ctx}.");
        }
        return el.GetString() ?? string.Empty;
    }

    private static long ReadLong(JsonElement obj, string name, string ctx)
    {
        if (!obj.TryGetProperty(name, out var el) || el.ValueKind != JsonValueKind.Number || !el.TryGetInt64(out var val))
        {
            throw new SyncValidationException($"Campo {name} ausente ou inválido em {ctx}.");
        }
        return val;
    }

    private static bool ReadStrictTrueIfPresent(JsonElement obj, string name) =>
        obj.TryGetProperty(name, out var el) && el.ValueKind == JsonValueKind.True;

    private static bool? ReadOptionalBool(JsonElement obj, string name)
    {
        if (!obj.TryGetProperty(name, out var el)) return null;
        return el.ValueKind switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            _ => null,
        };
    }

    private static bool ReadBool(JsonElement obj, string name, string ctx)
    {
        if (!obj.TryGetProperty(name, out var el) || el.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
        {
            throw new SyncValidationException($"Campo {name} ausente ou inválido em {ctx}.");
        }
        return el.GetBoolean();
    }

    private static string Base64Url(byte[] data) =>
        Convert.ToBase64String(data).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    public static string MaskEmail(string email)
    {
        var at = email.IndexOf('@');
        if (at <= 1) return "***";
        var local = email[..at];
        var domain = email[(at + 1)..];
        var visible = Math.Min(2, local.Length);
        return $"{local[..visible]}***@{domain}";
    }
}
