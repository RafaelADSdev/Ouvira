namespace Ouvira.Windows.Core;

/// <summary>
/// Coordena sessão em memória, isolamento por conta/perfil, cursor monotônico,
/// vínculo revogável de dispositivo, reenvio idempotente (mesmo p_op) e conflitos.
/// </summary>
public sealed class SyncStateCoordinator
{
    public const int MaxPullPages = 100;

    private readonly SupabaseSyncClient _client;
    private readonly Dictionary<Guid, SyncRemoteDocument> _remoteDocs = [];
    private readonly List<SyncProfile> _profiles = [];
    private readonly List<SyncDevice> _devices = [];
    private readonly List<SyncGroup> _groups = [];
    private readonly List<SharedSelectionSummary> _shares = [];
    private readonly Func<DateTimeOffset> _nowUtc;
    private readonly Func<Guid> _newGuid;

    public SyncStateCoordinator(
        SupabaseSyncClient client,
        Func<DateTimeOffset>? nowUtc = null,
        Func<Guid>? newGuid = null)
    {
        _client = client ?? throw new ArgumentNullException(nameof(client));
        _nowUtc = nowUtc ?? (() => DateTimeOffset.UtcNow);
        _newGuid = newGuid ?? Guid.NewGuid;
    }

    public SupabaseSyncConfig Config => _client.Config;
    public SyncSession? Session { get; private set; }
    public bool IsSignedIn => Session is not null;
    public IReadOnlyList<SyncProfile> Profiles => _profiles;
    public SyncProfile? SelectedProfile { get; private set; }
    public Guid? DeviceId { get; private set; }
    public string DeviceLabel { get; private set; } = "Windows";
    public IReadOnlyList<SyncDevice> Devices => _devices;
    public long Cursor { get; private set; }
    public IReadOnlyCollection<SyncRemoteDocument> RemoteDocuments => _remoteDocs.Values;
    public PendingSyncPush? PendingPush { get; private set; }
    public SyncConflict? ActiveConflict { get; private set; }
    public IReadOnlyList<SyncGroup> Groups => _groups;
    public SyncGroup? SelectedGroup { get; private set; }
    public IReadOnlyList<SharedSelectionSummary> Shares => _shares;
    public SharedSelectionDetail? ActiveShare { get; private set; }
    public PendingSharePublish? PendingSharePublish { get; private set; }
    public PkceAuthRequest? ActivePkceRequest { get; private set; }
    public SupabaseAuthSettings? AuthSettings { get; private set; }
    public bool IsGoogleConfirmed => AuthSettings?.GoogleEnabled == true;
    public bool IsAzureConfirmed => AuthSettings?.AzureEnabled == true;

    public bool IsProviderConfirmed(string provider) => (provider ?? string.Empty).Trim().ToLowerInvariant() switch
    {
        "google" => IsGoogleConfirmed,
        "azure" => IsAzureConfirmed,
        _ => false,
    };

    public async Task<SupabaseAuthSettings> CheckAuthSettingsAsync(CancellationToken ct = default, TimeSpan? timeout = null)
    {
        try
        {
            var settings = await _client.GetAuthSettingsAsync(ct, timeout).ConfigureAwait(false);
            AuthSettings = settings;
            return settings;
        }
        catch
        {
            AuthSettings = null;
            throw;
        }
    }

    public Task<string> ControlAsync(Guid target, string action, CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        return ExecuteWithSessionAsync(
            session => _client.ControlAsync(session, profile.Id, deviceId, target, action, ct),
            ct);
    }

    public async Task<SyncSession> SignInWithPasswordAsync(string email, string password, CancellationToken ct = default)
    {
        var session = await _client.SignInWithPasswordAsync(email, password, ct).ConfigureAwait(false);
        ResetAllAccountState();
        Session = session;
        return session;
    }

    public async Task<SyncSession> RefreshSessionAsync(CancellationToken ct = default)
    {
        var current = RequireSession();
        if (string.IsNullOrWhiteSpace(current.RefreshToken))
        {
            ResetAllAccountState();
            throw new SyncValidationException("Sua sessão expirou. Entre novamente.");
        }

        SyncSession refreshed;
        try
        {
            refreshed = await _client.RefreshSessionAsync(current, ct).ConfigureAwait(false);
        }
        catch (SyncTransportException ex) when (ex.StatusCode is 400 or 401 or 403)
        {
            ResetAllAccountState();
            throw new SyncValidationException("Sua sessão expirou. Entre novamente.");
        }

        if (refreshed.UserId != current.UserId)
        {
            ResetAllAccountState();
            throw new SyncValidationException("A renovação de sessão retornou outra conta. Entre novamente.");
        }

        Session = refreshed;
        return refreshed;
    }

    public PkceAuthRequest BeginPkceSignIn(string provider, string redirectUri, bool requireServerConfirmation = false)
    {
        if (requireServerConfirmation && !IsProviderConfirmed(provider))
        {
            throw new SyncValidationException("Este provedor só pode ser usado após confirmação do servidor em /auth/v1/settings.");
        }
        var req = _client.CreatePkceAuthorization(provider, redirectUri);
        ActivePkceRequest = req;
        return req;
    }

    public async Task<SyncSession> CompletePkceSignInAsync(string authCode, string? returnedState = null, CancellationToken ct = default)
    {
        if (ActivePkceRequest is null)
        {
            throw new SyncValidationException("Inicie o login com Google ou Microsoft antes de informar o código.");
        }
        var session = await _client.ExchangePkceCodeAsync(ActivePkceRequest, authCode, returnedState, ct).ConfigureAwait(false);
        ResetAllAccountState();
        Session = session;
        return session;
    }

    public async Task SignOutAsync(CancellationToken ct = default)
    {
        var session = Session;
        ResetAllAccountState();
        if (session is not null)
        {
            await _client.SignOutAsync(session, ct).ConfigureAwait(false);
        }
    }

    public async Task<IReadOnlyList<SyncProfile>> LoadProfilesAsync(CancellationToken ct = default)
    {
        var list = await ExecuteWithSessionAsync(
            session => _client.ListProfilesAsync(session, ct),
            ct).ConfigureAwait(false);
        _profiles.Clear();
        _profiles.AddRange(list);
        if (SelectedProfile is not null && _profiles.All(p => p.Id != SelectedProfile.Id))
        {
            ResetProfileScope();
        }
        return _profiles;
    }

    /// <summary>
    /// Troca o perfil selecionado limpando cursor, documentos, dispositivos, pendências e conflitos
    /// para garantir isolamento estrito entre perfis.
    /// </summary>
    public void SelectProfile(SyncProfile? profile)
    {
        if (profile is not null && SelectedProfile is not null && SelectedProfile.Id == profile.Id)
        {
            return;
        }
        ResetProfileScope();
        SelectedProfile = profile;
    }

    /// <summary>
    /// Vincula este cliente criando um novo perfil (quando existingProfileId é null)
    /// ou usando um perfil pessoal existente. Gera um UUID novo por vínculo.
    /// </summary>
    public async Task<SyncRegisterResult> RegisterNewDeviceLinkAsync(
        string profileName,
        Guid? existingProfileId,
        string deviceLabel = "Windows",
        CancellationToken ct = default)
    {
        var newDeviceId = _newGuid();
        var res = await ExecuteWithSessionAsync(
            session => _client.RegisterDeviceAsync(session, profileName, existingProfileId, newDeviceId, deviceLabel, ct),
            ct).ConfigureAwait(false);

        if (SelectedProfile is null || SelectedProfile.Id != res.Profile.Id)
        {
            ResetProfileScope();
        }
        SelectedProfile = res.Profile;
        DeviceId = res.DeviceId;
        DeviceLabel = deviceLabel.Trim();

        if (_profiles.All(p => p.Id != res.Profile.Id))
        {
            _profiles.Add(res.Profile);
        }
        return res;
    }

    public async Task<IReadOnlyList<SyncDevice>> LoadDevicesAsync(CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var list = await ExecuteWithSessionAsync(
            session => _client.ListDevicesAsync(session, profile.Id, ct),
            ct).ConfigureAwait(false);
        _devices.Clear();
        _devices.AddRange(list);

        if (DeviceId.HasValue && _devices.Any(d => d.Id == DeviceId.Value && d.Revoked))
        {
            // Dispositivo revogado nunca é reativado; exige novo UUID em novo vínculo.
            DeviceId = null;
        }
        return _devices;
    }

    public async Task<bool> RevokeDeviceAsync(Guid deviceId, CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var revoked = await ExecuteWithSessionAsync(
            session => _client.RevokeDeviceAsync(session, profile.Id, deviceId, ct),
            ct).ConfigureAwait(false);
        if (revoked)
        {
            var idx = _devices.FindIndex(d => d.Id == deviceId);
            if (idx >= 0) _devices[idx] = _devices[idx] with { Revoked = true };
            if (DeviceId == deviceId) DeviceId = null;
        }
        return revoked;
    }

    public async Task<IReadOnlyList<SyncRemoteDocument>> PullAllAsync(CancellationToken ct = default)
    {
        RequireSession();
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();

        var received = new List<SyncRemoteDocument>();
        var currentCursor = Cursor;

        for (var page = 0; page < MaxPullPages; page++)
        {
            var result = await ExecuteWithSessionAsync(
                session => _client.PullAsync(session, profile.Id, deviceId, currentCursor, ct),
                ct).ConfigureAwait(false);
            if (result.More && result.Cursor <= currentCursor)
            {
                throw new SyncValidationException("Paginação de pull interrompida: o cursor não avançou.");
            }

            foreach (var doc in result.Documents)
            {
                received.Add(doc);
                if (doc.Deleted) _remoteDocs.Remove(doc.Id);
                else _remoteDocs[doc.Id] = doc;
            }

            currentCursor = result.Cursor;
            Cursor = currentCursor;
            if (!result.More) return received;
        }

        throw new SyncValidationException("Limite máximo de páginas de pull atingido.");
    }

    public async Task<SyncPushResult> PushQueueAsync(
        SyncQueueDocument body,
        Guid? docId = null,
        long? baseVersion = null,
        Guid? explicitOpId = null,
        CancellationToken ct = default)
    {
        SyncQueueCodec.ValidateDocument(body);
        var bodyJson = SyncQueueCodec.SerializeBody(body);
        var targetDocId = docId ?? _newGuid();
        var targetBase = baseVersion ?? (_remoteDocs.TryGetValue(targetDocId, out var existing) ? existing.Version : 0L);
        var opId = explicitOpId ?? _newGuid();

        return await SendPushCoreAsync(opId, targetDocId, targetBase, body, bodyJson, deleted: false, ct).ConfigureAwait(false);
    }

    public async Task<SyncPushResult> PushTombstoneAsync(
        Guid docId,
        long baseVersion,
        Guid? explicitOpId = null,
        CancellationToken ct = default)
    {
        var opId = explicitOpId ?? _newGuid();
        return await SendPushCoreAsync(opId, docId, baseVersion, body: null, bodyJson: null, deleted: true, ct).ConfigureAwait(false);
    }

    public async Task<SyncPushResult> RetryPendingPushAsync(CancellationToken ct = default)
    {
        var pending = PendingPush ?? throw new SyncValidationException("Não há envio pendente para reenviar.");
        var session = RequireSession();
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();

        if (pending.UserId != session.UserId || pending.ProfileId != profile.Id || pending.DeviceId != deviceId)
        {
            throw new SyncValidationException("O envio pendente pertence a outro perfil ou vínculo e não pode ser reenviado aqui.");
        }

        return await SendPushCoreAsync(
            pending.OpId,
            pending.DocId,
            pending.BaseVersion,
            pending.Body,
            pending.BodyJson,
            pending.Deleted,
            ct).ConfigureAwait(false);
    }

    public void DiscardPendingPush() => PendingPush = null;
    public void ClearConflict() => ActiveConflict = null;

    private async Task<SyncPushResult> SendPushCoreAsync(
        Guid opId,
        Guid docId,
        long baseVersion,
        SyncQueueDocument? body,
        string? bodyJson,
        bool deleted,
        CancellationToken ct)
    {
        var session = RequireSession();
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();

        if (PendingPush is not null && PendingPush.OpId == opId)
        {
            var sameContent =
                PendingPush.UserId == session.UserId &&
                PendingPush.ProfileId == profile.Id &&
                PendingPush.DeviceId == deviceId &&
                PendingPush.DocId == docId &&
                PendingPush.BaseVersion == baseVersion &&
                PendingPush.Deleted == deleted &&
                string.Equals(PendingPush.BodyJson, bodyJson, StringComparison.Ordinal);

            if (!sameContent)
            {
                throw new SyncValidationException("Não é permitido reutilizar o mesmo p_op com conteúdo diferente.");
            }
        }

        var pending = new PendingSyncPush(
            session.UserId,
            profile.Id,
            deviceId,
            opId,
            docId,
            baseVersion,
            bodyJson,
            body,
            deleted,
            _nowUtc());
        PendingPush = pending;

        SyncPushResult result;
        try
        {
            result = await ExecuteWithSessionAsync(
                activeSession => _client.PushAsync(activeSession, profile.Id, deviceId, opId, docId, baseVersion, body, deleted, ct),
                ct).ConfigureAwait(false);
        }
        catch (SyncTransportException ex) when (ex.IsTransient)
        {
            // Mantém PendingPush intacto para permitir reenvio com o mesmo p_op.
            throw;
        }
        catch
        {
            // Erros definitivos não deixam payload rejeitado preso como pendente.
            PendingPush = null;
            throw;
        }

        PendingPush = null;

        if (result.Status == "applied")
        {
            // Regra do contrato: push NUNCA adianta o cursor de pull.
            if (result.Document is not null)
            {
                if (result.Document.Deleted) _remoteDocs.Remove(result.Document.Id);
                else _remoteDocs[result.Document.Id] = result.Document;
            }
            if (ActiveConflict is not null && ActiveConflict.DocId == docId)
            {
                ActiveConflict = null;
            }
        }
        else if (result.Status == "conflict")
        {
            // Conflito não substitui a cópia local automaticamente.
            ActiveConflict = new SyncConflict(
                docId,
                baseVersion,
                result.Document,
                "Conflito detectado: o documento remoto foi alterado. Sua fila local foi preservada.",
                _nowUtc());
        }

        return result;
    }

    public SyncRemoteDocument? GetRemoteDocument(Guid docId) =>
        _remoteDocs.TryGetValue(docId, out var doc) ? doc : null;

    // ===== Grupos e seleções compartilhadas (somente em memória; docs/contrato-0.2.4.md) =====

    public async Task<IReadOnlyList<SyncGroup>> LoadGroupsAsync(CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        try
        {
            var list = await ExecuteWithSessionAsync(
                session => _client.ListGroupsAsync(session, profile.Id, deviceId, ct),
                ct).ConfigureAwait(false);
            _groups.Clear();
            _groups.AddRange(list);
            if (SelectedGroup is not null && _groups.All(g => g.Id != SelectedGroup.Id))
            {
                ResetGroupScope();
            }
            return _groups;
        }
        catch (SyncTransportException ex) when (ex.StatusCode is 401 or 403)
        {
            ResetGroupScope();
            _groups.Clear();
            throw;
        }
    }

    public void SelectGroup(SyncGroup? group)
    {
        if (group is not null && SelectedGroup is not null && SelectedGroup.Id == group.Id)
        {
            return;
        }
        ResetGroupScope();
        SelectedGroup = group;
    }

    public async Task<IReadOnlyList<SharedSelectionSummary>> LoadSharesAsync(CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        var group = RequireGroup();
        try
        {
            var list = await ExecuteWithSessionAsync(
                session => _client.ListSharesAsync(session, profile.Id, deviceId, group.Id, ct),
                ct).ConfigureAwait(false);
            _shares.Clear();
            _shares.AddRange(list);
            if (ActiveShare is not null && _shares.All(s => s.Id != ActiveShare.Id))
            {
                ActiveShare = null;
            }
            return _shares;
        }
        catch (SyncTransportException ex) when (ex.StatusCode is 401 or 403)
        {
            _shares.Clear();
            ActiveShare = null;
            throw;
        }
    }

    public async Task<Guid> PublishQueueShareAsync(
        string name,
        SharedSelectionBody body,
        Guid? explicitShareId = null,
        CancellationToken ct = default)
    {
        ShareBodyCodec.ValidateShareName(name);
        var trimmedName = name.Trim();
        var bodyJson = ShareBodyCodec.SerializeBody(body);
        var shareId = explicitShareId ?? _newGuid();
        return await SendSharePublishCoreAsync(shareId, trimmedName, body, bodyJson, ct).ConfigureAwait(false);
    }

    public async Task<Guid> RetryPendingSharePublishAsync(CancellationToken ct = default)
    {
        var pending = PendingSharePublish ?? throw new SyncValidationException("Não há publicação pendente para reenviar.");
        var session = RequireSession();
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        var group = RequireGroup();

        if (pending.UserId != session.UserId ||
            pending.ProfileId != profile.Id ||
            pending.DeviceId != deviceId ||
            pending.GroupId != group.Id)
        {
            throw new SyncValidationException("A publicação pendente pertence a outro perfil, dispositivo ou grupo.");
        }

        return await SendSharePublishCoreAsync(pending.ShareId, pending.Name, pending.Body, pending.BodyJson, ct).ConfigureAwait(false);
    }

    public void DiscardPendingSharePublish() => PendingSharePublish = null;

    public async Task<SharedSelectionDetail> GetShareAsync(Guid shareId, CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        var group = RequireGroup();
        try
        {
            var detail = await ExecuteWithSessionAsync(
                session => _client.GetShareAsync(session, profile.Id, deviceId, group.Id, shareId, ct),
                ct).ConfigureAwait(false);
            ActiveShare = detail;
            return detail;
        }
        catch (SyncTransportException ex) when (ex.StatusCode is 401 or 403)
        {
            if (ActiveShare?.Id == shareId) ActiveShare = null;
            throw;
        }
    }

    public async Task<bool> RemoveShareAsync(Guid shareId, CancellationToken ct = default)
    {
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        var group = RequireGroup();
        var removed = await ExecuteWithSessionAsync(
            session => _client.RemoveShareAsync(session, profile.Id, deviceId, group.Id, shareId, ct),
            ct).ConfigureAwait(false);
        if (removed)
        {
            _shares.RemoveAll(s => s.Id == shareId);
            if (ActiveShare?.Id == shareId) ActiveShare = null;
        }
        return removed;
    }

    private async Task<Guid> SendSharePublishCoreAsync(
        Guid shareId,
        string name,
        SharedSelectionBody body,
        string bodyJson,
        CancellationToken ct)
    {
        var session = RequireSession();
        var profile = RequireProfile();
        var deviceId = RequireDeviceId();
        var group = RequireGroup();

        if (PendingSharePublish is not null && PendingSharePublish.ShareId == shareId)
        {
            var sameContent =
                PendingSharePublish.UserId == session.UserId &&
                PendingSharePublish.ProfileId == profile.Id &&
                PendingSharePublish.DeviceId == deviceId &&
                PendingSharePublish.GroupId == group.Id &&
                string.Equals(PendingSharePublish.Name, name, StringComparison.Ordinal) &&
                string.Equals(PendingSharePublish.BodyJson, bodyJson, StringComparison.Ordinal);

            if (!sameContent)
            {
                throw new SyncValidationException("Não é permitido reutilizar o mesmo p_id com conteúdo ou nome diferente.");
            }
        }

        PendingSharePublish = new PendingSharePublish(
            session.UserId,
            profile.Id,
            deviceId,
            group.Id,
            shareId,
            name,
            bodyJson,
            body,
            _nowUtc());

        Guid returnedId;
        try
        {
            returnedId = await ExecuteWithSessionAsync(
                activeSession => _client.PublishShareAsync(activeSession, profile.Id, deviceId, group.Id, shareId, name, body, ct),
                ct).ConfigureAwait(false);
        }
        catch (SyncTransportException ex) when (ex.IsTransient)
        {
            // Mantém PendingSharePublish intacto para reenvio idempotente com o mesmo p_id.
            throw;
        }
        catch
        {
            PendingSharePublish = null;
            throw;
        }

        PendingSharePublish = null;
        return returnedId;
    }

    private void ResetAllAccountState()
    {
        Session = null;
        ActivePkceRequest = null;
        _profiles.Clear();
        ResetProfileScope();
    }

    private void ResetProfileScope()
    {
        SelectedProfile = null;
        DeviceId = null;
        _devices.Clear();
        _remoteDocs.Clear();
        Cursor = 0;
        PendingPush = null;
        ActiveConflict = null;
        _groups.Clear();
        ResetGroupScope();
    }

    private void ResetGroupScope()
    {
        SelectedGroup = null;
        _shares.Clear();
        ActiveShare = null;
        PendingSharePublish = null;
    }

    private async Task<T> ExecuteWithSessionAsync<T>(Func<SyncSession, Task<T>> operation, CancellationToken ct)
    {
        var session = RequireSession();
        if (session.IsExpired(_nowUtc()))
        {
            session = await RefreshSessionAsync(ct).ConfigureAwait(false);
        }

        try
        {
            return await operation(session).ConfigureAwait(false);
        }
        catch (SyncTransportException ex) when (ex.StatusCode == 401 && !string.IsNullOrWhiteSpace(session.RefreshToken))
        {
            var refreshed = await RefreshSessionAsync(ct).ConfigureAwait(false);
            return await operation(refreshed).ConfigureAwait(false);
        }
    }

    private SyncSession RequireSession() =>
        Session ?? throw new SyncValidationException("Entre na sua conta Ouvira antes de executar esta ação.");

    private SyncProfile RequireProfile() =>
        SelectedProfile ?? throw new SyncValidationException("Selecione um perfil pessoal primeiro.");

    private Guid RequireDeviceId() =>
        DeviceId ?? throw new SyncValidationException("Vincule este Windows ao perfil antes de sincronizar.");

    private SyncGroup RequireGroup() =>
        SelectedGroup ?? throw new SyncValidationException("Selecione um grupo antes de acessar seleções compartilhadas.");
}
