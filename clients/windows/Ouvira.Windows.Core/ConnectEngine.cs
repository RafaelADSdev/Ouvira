using System.Security.Cryptography;

namespace Ouvira.Windows.Core;

public sealed record CommandExecutionResult(string Status, string Message, PublicSessionState? UpdatedState = null);

public sealed record DispatchOutcome(
    bool Ok,
    int HttpStatus,
    string? ErrorCode,
    string Message,
    bool Deduplicated,
    CommandReceipt? Receipt,
    PublicSessionInfo? Session);

public sealed record ClaimOutcome(
    bool Ok,
    int HttpStatus,
    string? ErrorCode,
    string Message,
    PublicPairingInfo? Pairing,
    string? ControlToken,
    PublicSessionInfo? TargetSession);

public sealed record ValidateOutcome(
    bool Ok,
    int HttpStatus,
    string? ErrorCode,
    string Message,
    PublicPairingInfo? Pairing);

/// <summary>
/// Motor Ouvira Connect v1 em C# para o cliente Windows independente.
/// Garante:
/// - Pareamento revogável por código de uso único com validade (TTL).
/// - Sessão de controle com token opaco e expiração.
/// - Idempotência por commandId (reenvio nunca executa duas vezes).
/// - Descarte de comandos expirados (expiresAt).
/// </summary>
public sealed class ConnectEngine
{
    public const string ProtocolVersion = "ouvira-connect/1";
    private const string CodeAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static readonly HashSet<string> SupportedCommands =
    [
        "play", "pause", "toggle", "next", "previous", "seek",
        "set_volume", "set_shuffle", "set_repeat", "play_occurrence",
        "queue_remove", "queue_move", "restore_previous_session",
    ];

    private sealed class PairCodeEntry
    {
        public required string Code { get; init; }
        public required long CreatedAt { get; init; }
        public required long ExpiresAt { get; init; }
        public required long SessionTtlMs { get; init; }
        public long? UsedAt { get; set; }
        public long? RevokedAt { get; set; }
    }

    private sealed class PairingEntry
    {
        public required string PairingId { get; init; }
        public required string ControlToken { get; init; }
        public required string Code { get; init; }
        public required string ControllerName { get; init; }
        public required string ControllerPlatform { get; init; }
        public required long CreatedAt { get; init; }
        public required long ExpiresAt { get; init; }
        public long? RevokedAt { get; set; }
        public long? LastCommandAt { get; set; }
    }

    private readonly object _gate = new();
    private readonly Func<long> _clock;
    private readonly Dictionary<string, PairCodeEntry> _codes = new(StringComparer.Ordinal);
    private readonly Dictionary<string, PairingEntry> _pairings = new(StringComparer.Ordinal);
    private readonly Dictionary<string, string> _tokenToPairingId = new(StringComparer.Ordinal);
    private readonly Dictionary<string, CommandReceipt> _receipts = new(StringComparer.Ordinal);
    private readonly Queue<string> _receiptOrder = new();

    private PublicSessionInfo _session;

    public event Action<string, object>? OnEvent;

    public ConnectEngine(string deviceName = "Ouvira Windows", string? sessionId = null, Func<long>? clock = null)
    {
        _clock = clock ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        var now = _clock();
        _session = new PublicSessionInfo
        {
            SessionId = string.IsNullOrWhiteSpace(sessionId) ? $"win_{RandomHex(6)}" : sessionId,
            DeviceName = deviceName,
            Platform = "windows",
            ProfileId = "visitante",
            ProfileName = "Visitante local",
            Connected = true,
            CreatedAt = now,
            LastSeenAt = now,
            State = new PublicSessionState { UpdatedAt = now },
        };
    }

    public string SessionId => _session.SessionId;

    public PublicSessionInfo GetSessionSnapshot()
    {
        lock (_gate)
        {
            return new PublicSessionInfo
            {
                SessionId = _session.SessionId,
                DeviceName = _session.DeviceName,
                Platform = _session.Platform,
                ProfileId = _session.ProfileId,
                ProfileName = _session.ProfileName,
                Connected = _session.Connected,
                CreatedAt = _session.CreatedAt,
                LastSeenAt = _session.LastSeenAt,
                State = CloneState(_session.State),
            };
        }
    }

    public void UpdateDeviceName(string deviceName)
    {
        PublicSessionInfo snap;
        lock (_gate)
        {
            _session.DeviceName = string.IsNullOrWhiteSpace(deviceName) ? "Ouvira Windows" : deviceName.Trim();
            _session.LastSeenAt = _clock();
            snap = GetSessionSnapshot();
        }
        OnEvent?.Invoke("session_updated", snap);
    }

    public void UpdateState(PublicSessionState state)
    {
        PublicSessionInfo snap;
        lock (_gate)
        {
            state.UpdatedAt = _clock();
            _session.LastSeenAt = state.UpdatedAt;
            _session.State = CloneState(state);
            snap = GetSessionSnapshot();
        }
        OnEvent?.Invoke("session_updated", snap);
    }

    public PairingCodeInfo CreatePairCode(string baseUrl, long ttlMs = 300_000, long sessionTtlMs = 3_600_000)
    {
        var boundedTtl = Math.Clamp(ttlMs, 5_000, 1_800_000);
        var boundedSessionTtl = Math.Clamp(sessionTtlMs, 15_000, 86_400_000);

        lock (_gate)
        {
            var now = _clock();
            var code = GenerateCode();
            while (_codes.ContainsKey(code)) code = GenerateCode();

            var entry = new PairCodeEntry
            {
                Code = code,
                CreatedAt = now,
                ExpiresAt = now + boundedTtl,
                SessionTtlMs = boundedSessionTtl,
            };
            _codes[code] = entry;

            var cleanBase = baseUrl.TrimEnd('/');
            var remoteUrl = $"{cleanBase}/remote#pair={Uri.EscapeDataString(code)}&target={Uri.EscapeDataString(_session.SessionId)}";
            return new PairingCodeInfo
            {
                Code = code,
                TargetSessionId = _session.SessionId,
                DeviceName = _session.DeviceName,
                Platform = _session.Platform,
                CreatedAt = entry.CreatedAt,
                ExpiresAt = entry.ExpiresAt,
                SessionTtlMs = entry.SessionTtlMs,
                RemoteUrl = remoteUrl,
            };
        }
    }

    public ClaimOutcome ClaimPairCode(string? rawCode, string? controllerName = null, string? controllerPlatform = null)
    {
        var normalized = NormalizeCode(rawCode);
        PublicPairingInfo? publicPairing;
        string controlToken;
        PublicSessionInfo sessionSnap;

        lock (_gate)
        {
            var now = _clock();
            if (!_codes.TryGetValue(normalized, out var entry))
            {
                return new ClaimOutcome(false, 404, "PAIR_CODE_INVALID", "Código de pareamento não encontrado.", null, null, null);
            }
            if (entry.RevokedAt.HasValue)
            {
                return new ClaimOutcome(false, 410, "PAIR_REVOKED", "Este código de pareamento foi revogado.", null, null, null);
            }
            if (entry.UsedAt.HasValue)
            {
                return new ClaimOutcome(false, 409, "PAIR_CODE_USED", "Este código já foi utilizado. Gere um novo no Ouvira Windows.", null, null, null);
            }
            if (now >= entry.ExpiresAt)
            {
                return new ClaimOutcome(false, 410, "PAIR_CODE_EXPIRED", "Código de pareamento expirado.", null, null, null);
            }

            entry.UsedAt = now;
            var pairingId = $"pair_{RandomHex(6)}";
            controlToken = $"ctrl_{RandomBase64Url(24)}";
            var pairing = new PairingEntry
            {
                PairingId = pairingId,
                ControlToken = controlToken,
                Code = entry.Code,
                ControllerName = string.IsNullOrWhiteSpace(controllerName) ? "Navegador" : controllerName.Trim(),
                ControllerPlatform = string.IsNullOrWhiteSpace(controllerPlatform) ? "web-remote" : controllerPlatform.Trim(),
                CreatedAt = now,
                ExpiresAt = now + entry.SessionTtlMs,
            };

            _pairings[pairingId] = pairing;
            _tokenToPairingId[controlToken] = pairingId;
            publicPairing = ToPublicPairing(pairing, now);
            sessionSnap = GetSessionSnapshot();
        }

        OnEvent?.Invoke("pairing_created", publicPairing);
        return new ClaimOutcome(true, 201, null, "Pareamento confirmado.", publicPairing, controlToken, sessionSnap);
    }

    public List<PublicPairingInfo> ListPairings()
    {
        lock (_gate)
        {
            var now = _clock();
            return _pairings.Values
                .OrderByDescending(p => p.CreatedAt)
                .Select(p => ToPublicPairing(p, now))
                .ToList();
        }
    }

    public bool RevokePairing(string pairingId)
    {
        PublicPairingInfo? revoked = null;
        lock (_gate)
        {
            if (!_pairings.TryGetValue(pairingId, out var pairing)) return false;
            pairing.RevokedAt ??= _clock();
            revoked = ToPublicPairing(pairing, _clock());
        }
        OnEvent?.Invoke("pairing_revoked", revoked);
        return true;
    }

    public bool RevokeByToken(string controlToken)
    {
        string? pairingId;
        lock (_gate)
        {
            if (!_tokenToPairingId.TryGetValue(controlToken, out pairingId)) return false;
        }
        return RevokePairing(pairingId);
    }

    public int RevokeAllPairings()
    {
        var revokedList = new List<PublicPairingInfo>();
        lock (_gate)
        {
            var now = _clock();
            foreach (var p in _pairings.Values)
            {
                if (!p.RevokedAt.HasValue)
                {
                    p.RevokedAt = now;
                    revokedList.Add(ToPublicPairing(p, now));
                }
            }
            foreach (var c in _codes.Values)
            {
                c.RevokedAt ??= now;
            }
        }
        foreach (var item in revokedList)
        {
            OnEvent?.Invoke("pairing_revoked", item);
        }
        return revokedList.Count;
    }

    public ValidateOutcome ValidateController(string? controlToken, string? expectedSessionId = null)
    {
        lock (_gate)
        {
            var now = _clock();
            if (string.IsNullOrWhiteSpace(controlToken) || !_tokenToPairingId.TryGetValue(controlToken, out var pairingId))
            {
                return new ValidateOutcome(false, 401, "UNAUTHORIZED", "Token de controle inválido ou ausente.", null);
            }
            if (!_pairings.TryGetValue(pairingId, out var pairing))
            {
                return new ValidateOutcome(false, 401, "UNAUTHORIZED", "Pareamento não encontrado.", null);
            }
            if (pairing.RevokedAt.HasValue)
            {
                return new ValidateOutcome(false, 403, "PAIR_REVOKED", "Pareamento revogado pelo Ouvira Windows.", null);
            }
            if (now >= pairing.ExpiresAt)
            {
                return new ValidateOutcome(false, 401, "PAIR_EXPIRED", "Sessão de pareamento expirada.", null);
            }
            if (!string.IsNullOrWhiteSpace(expectedSessionId) && !string.Equals(expectedSessionId, _session.SessionId, StringComparison.Ordinal))
            {
                return new ValidateOutcome(false, 403, "TARGET_MISMATCH", "Este pareamento pertence a outra sessão.", null);
            }
            return new ValidateOutcome(true, 200, null, "OK", ToPublicPairing(pairing, now));
        }
    }

    public async Task<DispatchOutcome> DispatchCommandAsync(
        string? controlToken,
        ConnectCommandEnvelope? cmd,
        Func<ConnectCommandEnvelope, PublicPairingInfo, Task<CommandExecutionResult>> executor)
    {
        if (cmd is null || string.IsNullOrWhiteSpace(cmd.CommandId) || cmd.CommandId.Length > 128)
        {
            return new DispatchOutcome(false, 400, "COMMAND_INVALID", "commandId obrigatório (até 128 caracteres).", false, null, null);
        }
        if (string.IsNullOrWhiteSpace(cmd.Type) || !SupportedCommands.Contains(cmd.Type))
        {
            return new DispatchOutcome(false, 400, "COMMAND_INVALID", $"Comando não suportado: {cmd.Type}.", false, null, null);
        }
        if (string.IsNullOrWhiteSpace(cmd.TargetSessionId))
        {
            return new DispatchOutcome(false, 400, "COMMAND_INVALID", "targetSessionId obrigatório.", false, null, null);
        }

        var now = _clock();
        var issued = cmd.IssuedAt == 0 ? now : Math.Min(cmd.IssuedAt, now);
        var expiresAt = Math.Min(cmd.ExpiresAt ?? long.MaxValue, issued + Math.Clamp(cmd.TtlMs ?? 30_000, 0, 300_000));
        if (expiresAt <= now)
        {
            return new DispatchOutcome(false, 410, "COMMAND_EXPIRED", "Comando expirado antes da entrega; nenhuma ação foi executada.", false, null, null);
        }

        var auth = ValidateController(controlToken, cmd.TargetSessionId);
        if (!auth.Ok || auth.Pairing is null)
        {
            return new DispatchOutcome(false, auth.HttpStatus, auth.ErrorCode, auth.Message, false, null, null);
        }

        CommandReceipt receipt;
        lock (_gate)
        {
            if (_receipts.TryGetValue(cmd.CommandId, out var existing))
            {
                var dup = CloneReceipt(existing, deduplicated: true);
                return new DispatchOutcome(true, 200, null, "Comando já processado anteriormente (idempotente).", true, dup, GetSessionSnapshot());
            }

            if (_pairings.TryGetValue(auth.Pairing.PairingId, out var pEntry))
            {
                pEntry.LastCommandAt = now;
            }

            receipt = new CommandReceipt
            {
                CommandId = cmd.CommandId,
                Type = cmd.Type,
                TargetSessionId = cmd.TargetSessionId,
                PairingId = auth.Pairing.PairingId,
                ControllerName = auth.Pairing.ControllerName,
                IssuedAt = cmd.IssuedAt > 0 ? cmd.IssuedAt : now,
                ExpiresAt = expiresAt,
                AcceptedAt = now,
                Status = "dispatched",
                Message = "Executando no Ouvira Windows.",
                Deduplicated = false,
            };
            StoreReceiptLocked(receipt);
        }

        CommandExecutionResult execResult;
        try
        {
            execResult = await executor(cmd, auth.Pairing);
        }
        catch (Exception ex)
        {
            execResult = new CommandExecutionResult("error", ex.Message);
        }

        PublicSessionInfo sessionSnap;
        CommandReceipt finalReceipt;
        lock (_gate)
        {
            var doneAt = _clock();
            receipt.Status = execResult.Status;
            receipt.Message = execResult.Message;
            receipt.AcknowledgedAt = doneAt;
            if (execResult.UpdatedState is not null)
            {
                execResult.UpdatedState.UpdatedAt = doneAt;
                _session.State = CloneState(execResult.UpdatedState);
                _session.LastSeenAt = doneAt;
            }
            finalReceipt = CloneReceipt(receipt, deduplicated: false);
            sessionSnap = GetSessionSnapshot();
        }

        OnEvent?.Invoke("command_ack", new { receipt = finalReceipt, session = sessionSnap });
        return new DispatchOutcome(true, 200, null, finalReceipt.Message, false, finalReceipt, sessionSnap);
    }

    public CommandReceipt? GetReceipt(string commandId)
    {
        lock (_gate)
        {
            return _receipts.TryGetValue(commandId, out var r) ? CloneReceipt(r, r.Deduplicated) : null;
        }
    }

    public static string NormalizeCode(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return string.Empty;
        var clean = new string(raw.ToUpperInvariant().Where(char.IsLetterOrDigit).ToArray());
        return clean.Length == 6 ? $"{clean[..3]}-{clean[3..]}" : clean;
    }

    private void StoreReceiptLocked(CommandReceipt receipt)
    {
        _receipts[receipt.CommandId] = receipt;
        _receiptOrder.Enqueue(receipt.CommandId);
        while (_receiptOrder.Count > 500)
        {
            var oldest = _receiptOrder.Dequeue();
            _receipts.Remove(oldest);
        }
    }

    private PublicPairingInfo ToPublicPairing(PairingEntry p, long now) => new()
    {
        PairingId = p.PairingId,
        Code = p.Code,
        TargetSessionId = _session.SessionId,
        ControllerName = p.ControllerName,
        ControllerPlatform = p.ControllerPlatform,
        CreatedAt = p.CreatedAt,
        ExpiresAt = p.ExpiresAt,
        RevokedAt = p.RevokedAt,
        LastCommandAt = p.LastCommandAt,
        Active = !p.RevokedAt.HasValue && now < p.ExpiresAt,
    };

    private static CommandReceipt CloneReceipt(CommandReceipt r, bool deduplicated) => new()
    {
        CommandId = r.CommandId,
        Type = r.Type,
        TargetSessionId = r.TargetSessionId,
        PairingId = r.PairingId,
        ControllerName = r.ControllerName,
        IssuedAt = r.IssuedAt,
        ExpiresAt = r.ExpiresAt,
        AcceptedAt = r.AcceptedAt,
        AcknowledgedAt = r.AcknowledgedAt,
        Status = r.Status,
        Message = r.Message,
        Deduplicated = deduplicated,
    };

    private static PublicSessionState CloneState(PublicSessionState s) => new()
    {
        QueueVersion = s.QueueVersion,
        Queue = s.Queue.Select(x => x.Clone(includeLocalPlayback: false)).ToList(),
        CurrentIndex = s.CurrentIndex,
        CurrentOccurrenceId = s.CurrentOccurrenceId,
        CurrentRecordingId = s.CurrentRecordingId,
        Playing = s.Playing,
        PlaybackStatus = s.PlaybackStatus,
        PositionMs = s.PositionMs,
        DurationMs = s.DurationMs,
        Volume = s.Volume,
        Shuffle = s.Shuffle,
        ShuffleOrder = [.. s.ShuffleOrder],
        Repeat = s.Repeat,
        AvailableRecordingIds = [.. s.AvailableRecordingIds],
        SavedSessionCount = s.SavedSessionCount,
        UpdatedAt = s.UpdatedAt,
    };

    private static string GenerateCode()
    {
        Span<byte> bytes = stackalloc byte[6];
        RandomNumberGenerator.Fill(bytes);
        Span<char> chars = stackalloc char[7];
        for (var i = 0; i < 3; i++) chars[i] = CodeAlphabet[bytes[i] % CodeAlphabet.Length];
        chars[3] = '-';
        for (var i = 3; i < 6; i++) chars[i + 1] = CodeAlphabet[bytes[i] % CodeAlphabet.Length];
        return new string(chars);
    }

    private static string RandomHex(int byteCount) => Convert.ToHexStringLower(RandomNumberGenerator.GetBytes(byteCount));

    private static string RandomBase64Url(int byteCount) =>
        Convert.ToBase64String(RandomNumberGenerator.GetBytes(byteCount)).TrimEnd('=').Replace('+', '-').Replace('/', '_');
}
