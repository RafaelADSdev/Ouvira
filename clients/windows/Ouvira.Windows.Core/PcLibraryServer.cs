using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;

namespace Ouvira.Windows.Core;

public sealed record PcLibraryTrackInput(
    string FilePath,
    string Title,
    string Artist = "",
    string Album = "",
    long DurationMs = 0);

public sealed record PcLibraryPublicTrack(
    string Id,
    string Title,
    string Artist,
    string Album,
    long DurationMs,
    string Mime,
    long Size);

public sealed record PcLibraryPairCode(
    string Code,
    DateTimeOffset ExpiresAtUtc);

public sealed record PcLibrarySessionSnapshot(
    bool IsRunning,
    string IpAddress,
    int Port,
    string FingerprintSha256,
    string ShareUrl,
    DateTimeOffset ExpiresAtUtc,
    string? PairCode,
    DateTimeOffset? PairCodeExpiresAtUtc,
    int TrackCount,
    int ActiveTokenCount);

/// <summary>
/// Descoberta e validação estrita de endereços IPv4 privados (RFC1918) para a Biblioteca do PC v1.
/// </summary>
public static class PcLibraryNetwork
{
    public static bool IsRfc1918PrivateIpv4(IPAddress? address)
    {
        if (address is null || address.AddressFamily != AddressFamily.InterNetwork) return false;
        Span<byte> bytes = stackalloc byte[4];
        if (!address.TryWriteBytes(bytes, out var written) || written != 4) return false;

        // 10.0.0.0/8
        if (bytes[0] == 10) return true;
        // 172.16.0.0/12
        if (bytes[0] == 172 && bytes[1] is >= 16 and <= 31) return true;
        // 192.168.0.0/16
        if (bytes[0] == 192 && bytes[1] == 168) return true;
        return false;
    }

    public static IReadOnlyList<IPAddress> ListPrivateIpv4Addresses()
    {
        var list = new List<IPAddress>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;

                IPInterfaceProperties props;
                try { props = ni.GetIPProperties(); }
                catch { continue; }

                foreach (var uni in props.UnicastAddresses)
                {
                    var ip = uni.Address;
                    if (IsRfc1918PrivateIpv4(ip) && !list.Contains(ip))
                    {
                        list.Add(ip);
                    }
                }
            }
        }
        catch
        {
            // Retorna lista vazia se interfaces não puderem ser enumeradas.
        }
        return list;
    }
}

/// <summary>
/// Servidor HTTPS LAN da Biblioteca do PC v1 (docs/contrato-0.7.0.md).
/// Usa apenas APIs padrão do .NET (TcpListener + SslStream + certificado efêmero em memória).
/// Não modifica firewall, não grava certificado no repositório do Windows, não usa cookies/CORS/redirects
/// e encerra imediatamente streams ativos ao revogar, expirar, mudar de escopo ou fechar.
/// </summary>
public sealed class PcLibraryServer : IAsyncDisposable
{
    public const int DefaultPort = 47824;
    public const int MaxTracks = 500;
    public const int MaxMetadataLength = 200;
    public const long MaxDurationMs = 604_800_000L;
    public const int MaxTokenTtlSeconds = 3600;
    public const int MaxActiveTokens = 16;
    public const int MaxHeaderBytes = 8 * 1024;
    public const int MaxBodyBytes = 1024;
    public const int PairRateLimitPerIpPerMinute = 5;
    public const int PairRateLimitGlobalPerMinute = 20;
    public const int StreamBufferSize = 64 * 1024;

    public static readonly TimeSpan MaxSessionDuration = TimeSpan.FromHours(2);
    public static readonly TimeSpan PairCodeDuration = TimeSpan.FromSeconds(120);

    private static readonly Dictionary<string, string> MimeByExtension = new(StringComparer.OrdinalIgnoreCase)
    {
        [".mp3"] = "audio/mpeg",
        [".wav"] = "audio/wav",
        [".m4a"] = "audio/mp4",
        [".aac"] = "audio/aac",
        [".flac"] = "audio/flac",
        [".wma"] = "audio/x-ms-wma",
        [".ogg"] = "audio/ogg",
        [".opus"] = "audio/opus",
    };

    private sealed record FileFingerprint(
        long Size,
        long CreationTimeUtcTicks,
        long LastWriteTimeUtcTicks,
        uint? VolumeSerial,
        ulong? FileIndex);

    private sealed record AuthorizedTrack(
        string Id,
        string FullPath,
        string Title,
        string Artist,
        string Album,
        long DurationMs,
        string Mime,
        FileFingerprint Snapshot);

    private sealed record TokenEntry(
        byte[] TokenHashSha256,
        DateTimeOffset ExpiresAtUtc);

    private sealed record ActivePairCode(
        string Code,
        DateTimeOffset ExpiresAtUtc);

    private sealed class ActiveConnection
    {
        public required CancellationTokenSource Cts { get; init; }
        public required TcpClient Client { get; init; }
        public byte[]? TokenHash { get; set; }
        public Task? Worker { get; set; }
    }

    private readonly Func<DateTimeOffset> _utcNow;
    private readonly SemaphoreSlim _lifecycleLock = new(1, 1);
    private readonly object _stateLock = new();
    private readonly ConcurrentDictionary<Guid, ActiveConnection> _connections = new();
    private readonly Dictionary<string, Queue<DateTimeOffset>> _pairAttemptsByIp = new(StringComparer.Ordinal);
    private readonly Queue<DateTimeOffset> _pairAttemptsGlobal = new();

    private TcpListener? _listener;
    private X509Certificate2? _certificate;
    private string _fingerprintHex = string.Empty;
    private IPAddress? _boundIp;
    private int _boundPort;
    private DateTimeOffset _sessionExpiresAtUtc;
    private CancellationTokenSource? _sessionCts;
    private Timer? _expiryTimer;
    private Task? _acceptLoop;
    private Dictionary<string, AuthorizedTrack> _tracksById = new(StringComparer.Ordinal);
    private List<AuthorizedTrack> _tracksOrdered = [];
    private ActivePairCode? _pairCode;
    private readonly List<TokenEntry> _tokens = [];

    public event Action<string>? StateChanged;

    public bool IsRunning
    {
        get
        {
            lock (_stateLock)
            {
                return _listener is not null && _utcNow() < _sessionExpiresAtUtc;
            }
        }
    }

    public PcLibraryServer(Func<DateTimeOffset>? utcNow = null)
    {
        _utcNow = utcNow ?? (() => DateTimeOffset.UtcNow);
    }

    /// <summary>
    /// Inicia o servidor HTTPS em um IPv4 privado RFC1918 (porta padrão 47824).
    /// </summary>
    public async Task<PcLibrarySessionSnapshot> StartAsync(
        IPAddress bindIp,
        IReadOnlyList<PcLibraryTrackInput> tracks,
        int port = DefaultPort,
        TimeSpan? sessionDuration = null,
        bool allowLoopbackForTests = false)
    {
        if (bindIp is null) throw new ArgumentNullException(nameof(bindIp));
        if (port is < 0 or > 65535) throw new ArgumentOutOfRangeException(nameof(port));

        var isLoopbackAllowed = allowLoopbackForTests && IPAddress.IsLoopback(bindIp) && bindIp.AddressFamily == AddressFamily.InterNetwork;
        if (!PcLibraryNetwork.IsRfc1918PrivateIpv4(bindIp) && !isLoopbackAllowed)
        {
            throw new InvalidOperationException("Escolha um endereço IPv4 privado da rede local (RFC1918).");
        }

        var duration = sessionDuration ?? MaxSessionDuration;
        if (duration <= TimeSpan.Zero || duration > MaxSessionDuration)
        {
            throw new InvalidOperationException("A sessão da Biblioteca do PC deve durar no máximo 2 horas.");
        }

        var authorized = AuthorizeTracks(tracks);
        if (authorized.Count == 0)
        {
            throw new InvalidOperationException("Selecione pelo menos um arquivo de áudio local válido.");
        }

        await _lifecycleLock.WaitAsync().ConfigureAwait(false);
        try
        {
            await StopCoreAsync().ConfigureAwait(false);

            var now = _utcNow();
            var expiresAt = now.Add(duration);
            var cert = CreateEphemeralCertificate(bindIp, now.AddMinutes(-5), expiresAt.AddMinutes(5));
            var fingerprint = Convert.ToHexStringLower(SHA256.HashData(cert.RawData));

            var listener = new TcpListener(bindIp, port);
            try
            {
                listener.Start(backlog: 32);
            }
            catch
            {
                cert.Dispose();
                throw new InvalidOperationException($"Não foi possível abrir a porta HTTPS {port} no endereço selecionado.");
            }

            var actualPort = ((IPEndPoint)listener.LocalEndpoint).Port;
            var cts = new CancellationTokenSource();
            var code = GeneratePairCode(now);

            lock (_stateLock)
            {
                _listener = listener;
                _certificate = cert;
                _fingerprintHex = fingerprint;
                _boundIp = bindIp;
                _boundPort = actualPort;
                _sessionExpiresAtUtc = expiresAt;
                _sessionCts = cts;
                _tracksOrdered = authorized;
                _tracksById = authorized.ToDictionary(t => t.Id, StringComparer.Ordinal);
                _pairCode = code;
                _tokens.Clear();
                _pairAttemptsByIp.Clear();
                _pairAttemptsGlobal.Clear();
            }

            var remaining = expiresAt - _utcNow();
            if (remaining > TimeSpan.Zero)
            {
                _expiryTimer = new Timer(_ => _ = StopAsync(), null, remaining, Timeout.InfiniteTimeSpan);
            }

            _acceptLoop = Task.Run(() => AcceptLoopAsync(listener, cts.Token));
            var snap = GetSnapshot();
            RaiseStateChanged("started");
            return snap;
        }
        finally
        {
            _lifecycleLock.Release();
        }
    }

    public PcLibraryPairCode RegeneratePairCode()
    {
        lock (_stateLock)
        {
            if (_listener is null || _utcNow() >= _sessionExpiresAtUtc)
            {
                throw new InvalidOperationException("O compartilhamento não está ativo.");
            }
            var code = GeneratePairCode(_utcNow());
            _pairCode = code;
            RaiseStateChanged("code_regenerated");
            return new PcLibraryPairCode(code.Code, code.ExpiresAtUtc);
        }
    }

    public int RevokeAllTokens()
    {
        int removed;
        var activeHashes = new HashSet<string>(StringComparer.Ordinal);
        lock (_stateLock)
        {
            removed = _tokens.Count;
            foreach (var t in _tokens) activeHashes.Add(Convert.ToHexStringLower(t.TokenHashSha256));
            _tokens.Clear();
        }
        AbortMatchingConnections(activeHashes);
        RaiseStateChanged("tokens_revoked");
        return removed;
    }

    public PcLibrarySessionSnapshot GetSnapshot()
    {
        lock (_stateLock)
        {
            var now = _utcNow();
            var running = _listener is not null && now < _sessionExpiresAtUtc;
            if (!running)
            {
                return new PcLibrarySessionSnapshot(
                    false, string.Empty, 0, string.Empty, string.Empty,
                    DateTimeOffset.MinValue, null, null, 0, 0);
            }

            PruneExpiredTokensLocked(now);
            var codeValid = _pairCode is not null && now < _pairCode.ExpiresAtUtc;
            var ipStr = _boundIp?.ToString() ?? string.Empty;
            var shareUrl = $"https://{ipStr}:{_boundPort}/#sha256={_fingerprintHex}";
            return new PcLibrarySessionSnapshot(
                true,
                ipStr,
                _boundPort,
                _fingerprintHex,
                shareUrl,
                _sessionExpiresAtUtc,
                codeValid ? _pairCode!.Code : null,
                codeValid ? _pairCode!.ExpiresAtUtc : null,
                _tracksOrdered.Count,
                _tokens.Count);
        }
    }

    public async Task StopAsync()
    {
        await _lifecycleLock.WaitAsync().ConfigureAwait(false);
        try
        {
            await StopCoreAsync().ConfigureAwait(false);
        }
        finally
        {
            _lifecycleLock.Release();
        }
        RaiseStateChanged("stopped");
    }

    private async Task StopCoreAsync()
    {
        TcpListener? listener;
        X509Certificate2? cert;
        CancellationTokenSource? cts;
        Timer? timer;
        Task? acceptLoop;

        lock (_stateLock)
        {
            listener = _listener;
            cert = _certificate;
            cts = _sessionCts;
            timer = _expiryTimer;
            acceptLoop = _acceptLoop;

            _listener = null;
            _certificate = null;
            _fingerprintHex = string.Empty;
            _boundIp = null;
            _boundPort = 0;
            _sessionExpiresAtUtc = DateTimeOffset.MinValue;
            _sessionCts = null;
            _expiryTimer = null;
            _acceptLoop = null;
            _pairCode = null;
            _tokens.Clear();
            _tracksOrdered = [];
            _tracksById = new Dictionary<string, AuthorizedTrack>(StringComparer.Ordinal);
            _pairAttemptsByIp.Clear();
            _pairAttemptsGlobal.Clear();
        }

        timer?.Dispose();
        try { cts?.Cancel(); } catch { }
        try { listener?.Stop(); } catch { }

        var activeWorkers = new List<Task>();
        foreach (var (_, conn) in _connections)
        {
            try { conn.Cts.Cancel(); } catch { }
            try { conn.Client.Close(); } catch { }
            if (conn.Worker is not null) activeWorkers.Add(conn.Worker);
        }
        _connections.Clear();

        if (acceptLoop is not null)
        {
            try { await acceptLoop.ConfigureAwait(false); } catch { }
        }
        if (activeWorkers.Count > 0)
        {
            try
            {
                await Task.WhenAll(activeWorkers).WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false);
            }
            catch { }
        }

        cts?.Dispose();
        DisposeCertificateCleanly(cert);
    }

    private static void DisposeCertificateCleanly(X509Certificate2? cert)
    {
        if (cert is null) return;
        RSACng? rsaToDelete = null;
        if (OperatingSystem.IsWindows())
        {
            try
            {
                if (cert.GetRSAPrivateKey() is RSACng cng)
                {
                    if (!cng.Key.IsEphemeral) rsaToDelete = cng;
                    else cng.Dispose();
                }
            }
            catch { }
        }
        try { cert.Dispose(); } catch { }
        if (rsaToDelete is not null)
        {
            try { rsaToDelete.Key.Delete(); } catch { }
            try { rsaToDelete.Dispose(); } catch { }
        }
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync().ConfigureAwait(false);
        _lifecycleLock.Dispose();
    }

    private void RaiseStateChanged(string reason)
    {
        try { StateChanged?.Invoke(reason); } catch { }
    }

    private void AbortMatchingConnections(HashSet<string>? targetTokenHashes)
    {
        foreach (var (_, conn) in _connections)
        {
            if (targetTokenHashes is not null)
            {
                var h = conn.TokenHash;
                if (h is null || !targetTokenHashes.Contains(Convert.ToHexStringLower(h))) continue;
            }
            try { conn.Cts.Cancel(); } catch { }
            try { conn.Client.Close(); } catch { }
        }
    }

    private static ActivePairCode GeneratePairCode(DateTimeOffset now)
    {
        var value = RandomNumberGenerator.GetInt32(0, 100_000_000);
        return new ActivePairCode(value.ToString("D8", CultureInfo.InvariantCulture), now.Add(PairCodeDuration));
    }

    private static X509Certificate2 CreateEphemeralCertificate(IPAddress ip, DateTimeOffset notBefore, DateTimeOffset notAfter)
    {
        using var rsa = RSA.Create(2048);
        var req = new CertificateRequest("CN=Ouvira PC", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        req.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        req.CertificateExtensions.Add(new X509KeyUsageExtension(
            X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment, critical: true));
        req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(
            [new Oid("1.3.6.1.5.5.7.3.1")], critical: false));

        var san = new SubjectAlternativeNameBuilder();
        san.AddIpAddress(ip);
        req.CertificateExtensions.Add(san.Build());

        using var selfSigned = req.CreateSelfSigned(notBefore, notAfter);
        if (OperatingSystem.IsWindows())
        {
            // Schannel no Windows exige chave utilizável pelo provider; exporta/recarrega apenas em memória com UserKeySet efêmero
            // sem registrar no repositório pessoal de certificados.
            var pfxBytes = selfSigned.Export(X509ContentType.Pfx);
            try
            {
                return X509CertificateLoader.LoadPkcs12(pfxBytes, password: null, X509KeyStorageFlags.Exportable);
            }
            finally
            {
                CryptographicOperations.ZeroMemory(pfxBytes);
            }
        }
        return X509CertificateLoader.LoadPkcs12(selfSigned.Export(X509ContentType.Pfx), null, X509KeyStorageFlags.EphemeralKeySet);
    }

    private static List<AuthorizedTrack> AuthorizeTracks(IReadOnlyList<PcLibraryTrackInput> inputs)
    {
        if (inputs is null || inputs.Count == 0) return [];
        if (inputs.Count > MaxTracks)
        {
            throw new InvalidOperationException($"A Biblioteca do PC aceita no máximo {MaxTracks} faixas por sessão.");
        }

        var list = new List<AuthorizedTrack>(inputs.Count);
        var seenPaths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        foreach (var item in inputs)
        {
            if (item is null || string.IsNullOrWhiteSpace(item.FilePath)) continue;

            string fullPath;
            try { fullPath = Path.GetFullPath(item.FilePath); }
            catch { continue; }

            if (!seenPaths.Add(fullPath)) continue;

            var ext = Path.GetExtension(fullPath);
            if (!MimeByExtension.TryGetValue(ext, out var mime)) continue;

            var snapshot = TryCaptureSafeFileFingerprint(fullPath);
            if (snapshot is null) continue;

            var title = SanitizeMetadata(item.Title, fallback: Path.GetFileNameWithoutExtension(fullPath));
            var artist = SanitizeMetadata(item.Artist, fallback: string.Empty);
            var album = SanitizeMetadata(item.Album, fallback: string.Empty);
            var durationMs = Math.Clamp(item.DurationMs, 0L, MaxDurationMs);
            var id = Guid.NewGuid().ToString("D");

            list.Add(new AuthorizedTrack(id, fullPath, title, artist, album, durationMs, mime, snapshot));
        }

        return list;
    }

    private static string SanitizeMetadata(string? value, string fallback)
    {
        var source = string.IsNullOrWhiteSpace(value) ? fallback : value.Trim();
        var sb = new StringBuilder(Math.Min(source.Length, MaxMetadataLength));
        foreach (var ch in source)
        {
            if (ch < 0x20 || ch == 0x7F) continue;
            sb.Append(ch);
            if (sb.Length >= MaxMetadataLength) break;
        }
        return sb.ToString().Trim();
    }

    private static bool PathHasReparsePoint(string fullPath)
    {
        try
        {
            var attrs = File.GetAttributes(fullPath);
            if ((attrs & FileAttributes.ReparsePoint) != 0) return true;
            if ((attrs & FileAttributes.Directory) != 0) return true;
            if (TrackSourceClassifier.IsCloudOnly(attrs)) return true;

            var dir = Path.GetDirectoryName(fullPath);
            while (!string.IsNullOrEmpty(dir))
            {
                var dirAttrs = File.GetAttributes(dir);
                if ((dirAttrs & FileAttributes.ReparsePoint) != 0) return true;
                var parent = Path.GetDirectoryName(dir);
                if (string.Equals(parent, dir, StringComparison.Ordinal)) break;
                dir = parent;
            }
            return false;
        }
        catch
        {
            return true;
        }
    }

    private static FileFingerprint? TryCaptureSafeFileFingerprint(string fullPath)
    {
        try
        {
            if (!File.Exists(fullPath) || PathHasReparsePoint(fullPath)) return null;
            using var fs = new FileStream(fullPath, FileMode.Open, FileAccess.Read, FileShare.Read);
            return ReadFingerprintFromStream(fs, fullPath);
        }
        catch
        {
            return null;
        }
    }

    private static FileStream? TryOpenVerifiedTrackStream(AuthorizedTrack track)
    {
        try
        {
            if (!File.Exists(track.FullPath) || PathHasReparsePoint(track.FullPath)) return null;
            var fs = new FileStream(track.FullPath, FileMode.Open, FileAccess.Read, FileShare.Read);
            var current = ReadFingerprintFromStream(fs, track.FullPath);
            if (current is null || !FingerprintsMatch(track.Snapshot, current))
            {
                fs.Dispose();
                return null;
            }
            return fs;
        }
        catch
        {
            return null;
        }
    }

    private static FileFingerprint? ReadFingerprintFromStream(FileStream fs, string fullPath)
    {
        var info = new FileInfo(fullPath);
        uint? vol = null;
        ulong? idx = null;
        if (OperatingSystem.IsWindows())
        {
            if (!TryGetWindowsFileId(fs.SafeFileHandle, out var v, out var f))
            {
                return null;
            }
            vol = v;
            idx = f;
        }
        return new FileFingerprint(fs.Length, info.CreationTimeUtc.Ticks, info.LastWriteTimeUtc.Ticks, vol, idx);
    }

    private static bool FingerprintsMatch(FileFingerprint expected, FileFingerprint actual)
    {
        if (expected.Size != actual.Size) return false;
        if (expected.CreationTimeUtcTicks != actual.CreationTimeUtcTicks) return false;
        if (expected.LastWriteTimeUtcTicks != actual.LastWriteTimeUtcTicks) return false;
        if (expected.VolumeSerial.HasValue || actual.VolumeSerial.HasValue)
        {
            if (expected.VolumeSerial != actual.VolumeSerial || expected.FileIndex != actual.FileIndex)
            {
                return false;
            }
        }
        return true;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BY_HANDLE_FILE_INFORMATION
    {
        public uint FileAttributes;
        public System.Runtime.InteropServices.ComTypes.FILETIME CreationTime;
        public System.Runtime.InteropServices.ComTypes.FILETIME LastAccessTime;
        public System.Runtime.InteropServices.ComTypes.FILETIME LastWriteTime;
        public uint VolumeSerialNumber;
        public uint FileSizeHigh;
        public uint FileSizeLow;
        public uint NumberOfLinks;
        public uint FileIndexHigh;
        public uint FileIndexLow;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetFileInformationByHandle(SafeFileHandle hFile, out BY_HANDLE_FILE_INFORMATION lpFileInformation);

    private static bool TryGetWindowsFileId(SafeFileHandle handle, out uint volumeSerial, out ulong fileIndex)
    {
        volumeSerial = 0;
        fileIndex = 0;
        if (!GetFileInformationByHandle(handle, out var info)) return false;
        if ((info.FileAttributes & (uint)FileAttributes.ReparsePoint) != 0) return false;
        volumeSerial = info.VolumeSerialNumber;
        fileIndex = ((ulong)info.FileIndexHigh << 32) | info.FileIndexLow;
        return true;
    }

    private async Task AcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch
            {
                break;
            }

            // Binding to a private address alone does not preclude a forwarded public connection.
            if (client.Client.RemoteEndPoint is not IPEndPoint peer ||
                !(PcLibraryNetwork.IsRfc1918PrivateIpv4(peer.Address) ||
                  (IPAddress.IsLoopback(peer.Address) && listener.LocalEndpoint is IPEndPoint local && IPAddress.IsLoopback(local.Address))) ||
                _connections.Count >= MaxActiveTokens * 3)
            {
                client.Dispose();
                continue;
            }
            _ = HandleClientAsync(client, ct);
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken sessionCt)
    {
        var connId = Guid.NewGuid();
        var connCts = CancellationTokenSource.CreateLinkedTokenSource(sessionCt);
        var conn = new ActiveConnection { Cts = connCts, Client = client };
        _connections[connId] = conn;
        conn.Worker = ProcessClientCoreAsync(connId, conn, connCts.Token);
        await conn.Worker.ConfigureAwait(false);
    }

    private async Task ProcessClientCoreAsync(Guid connId, ActiveConnection conn, CancellationToken ct)
    {
        var client = conn.Client;
        var connCts = conn.Cts;
        try
        {
            client.NoDelay = true;
            client.ReceiveTimeout = 10_000;
            client.SendTimeout = 15_000;
            var remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address.ToString() ?? "unknown";

            X509Certificate2? cert;
            lock (_stateLock)
            {
                if (_listener is null || _utcNow() >= _sessionExpiresAtUtc) return;
                cert = _certificate;
            }
            if (cert is null) return;

            using var ssl = new SslStream(client.GetStream(), leaveInnerStreamOpen: false);
            using (var handshakeCts = CancellationTokenSource.CreateLinkedTokenSource(ct))
            {
                handshakeCts.CancelAfter(TimeSpan.FromSeconds(10));
                await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
                {
                    ServerCertificate = cert,
                    ClientCertificateRequired = false,
                    EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
                    CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
                }, handshakeCts.Token).ConfigureAwait(false);
            }

            await ProcessHttpRequestAsync(ssl, remoteIp, conn, ct).ConfigureAwait(false);
        }
        catch
        {
            // Conexão inválida, cancelada, revogada ou encerrada pelo cliente (sem logs sensíveis).
        }
        finally
        {
            _connections.TryRemove(connId, out _);
            connCts.Dispose();
            try { client.Close(); } catch { }
            try { client.Dispose(); } catch { }
        }
    }

    private async Task ProcessHttpRequestAsync(SslStream ssl, string remoteIp, ActiveConnection conn, CancellationToken ct)
    {
        using var requestTimeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        requestTimeout.CancelAfter(TimeSpan.FromSeconds(12));
        var parsed = await ReadHttpRequestAsync(ssl, requestTimeout.Token).ConfigureAwait(false);
        if (parsed is null)
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }

        if (_utcNow() >= GetSessionExpiry())
        {
            await WriteJsonAsync(ssl, 401, "Unauthorized", "{\"error\":\"expired\"}", ct).ConfigureAwait(false);
            return;
        }

        var method = parsed.Method;
        var rawTarget = parsed.Target;

        // Nunca aceitar caminhos absolutos, fragmentos, backslashes ou traversal.
        if (!rawTarget.StartsWith('/') || rawTarget.Contains('\\') || rawTarget.Contains('#'))
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }

        var qIdx = rawTarget.IndexOf('?');
        var path = qIdx >= 0 ? rawTarget[..qIdx] : rawTarget;
        if (path.Contains("..", StringComparison.Ordinal) ||
            path.Contains("%2f", StringComparison.OrdinalIgnoreCase) ||
            path.Contains("%5c", StringComparison.OrdinalIgnoreCase))
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }

        // POST /v1/pair (única rota sem Bearer)
        if (string.Equals(path, "/v1/pair", StringComparison.Ordinal))
        {
            if (method != "POST")
            {
                await WriteJsonAsync(ssl, 405, "Method Not Allowed", "{\"error\":\"method_not_allowed\"}", ct).ConfigureAwait(false);
                return;
            }
            await HandlePairAsync(ssl, remoteIp, parsed, ct).ConfigureAwait(false);
            return;
        }

        // Todas as demais rotas exigem Bearer válido.
        var authHash = AuthenticateBearer(parsed.Headers);
        if (authHash is null)
        {
            await WriteJsonAsync(ssl, 401, "Unauthorized", "{\"error\":\"unauthorized\"}", ct).ConfigureAwait(false);
            return;
        }
        conn.TokenHash = authHash;

        if (string.Equals(path, "/v1/tracks", StringComparison.Ordinal))
        {
            if (method != "GET")
            {
                await WriteJsonAsync(ssl, 405, "Method Not Allowed", "{\"error\":\"method_not_allowed\"}", ct).ConfigureAwait(false);
                return;
            }
            await HandleTracksAsync(ssl, ct).ConfigureAwait(false);
            return;
        }

        if (string.Equals(path, "/v1/leave", StringComparison.Ordinal))
        {
            if (method != "POST")
            {
                await WriteJsonAsync(ssl, 405, "Method Not Allowed", "{\"error\":\"method_not_allowed\"}", ct).ConfigureAwait(false);
                return;
            }
            await HandleLeaveAsync(ssl, authHash, parsed, ct).ConfigureAwait(false);
            return;
        }

        const string audioPrefix = "/v1/audio/";
        if (path.StartsWith(audioPrefix, StringComparison.Ordinal))
        {
            if (method is not ("GET" or "HEAD"))
            {
                await WriteJsonAsync(ssl, 405, "Method Not Allowed", "{\"error\":\"method_not_allowed\"}", ct).ConfigureAwait(false);
                return;
            }
            var rawId = path[audioPrefix.Length..];
            if (rawId.Contains('/') || !Guid.TryParseExact(rawId, "D", out var trackGuid))
            {
                await WriteJsonAsync(ssl, 404, "Not Found", "{\"error\":\"not_found\"}", ct).ConfigureAwait(false);
                return;
            }
            await HandleAudioAsync(ssl, trackGuid.ToString("D"), method == "HEAD", parsed.Headers, authHash, ct).ConfigureAwait(false);
            return;
        }

        await WriteJsonAsync(ssl, 404, "Not Found", "{\"error\":\"not_found\"}", ct).ConfigureAwait(false);
    }

    private DateTimeOffset GetSessionExpiry()
    {
        lock (_stateLock) return _sessionExpiresAtUtc;
    }

    private async Task HandlePairAsync(SslStream ssl, string remoteIp, ParsedRequest req, CancellationToken ct)
    {
        var now = _utcNow();
        if (!CheckPairRateLimit(remoteIp, now))
        {
            await WriteJsonAsync(ssl, 429, "Too Many Requests", "{\"error\":\"rate_limited\"}", ct,
                extraHeaders: "Retry-After: 60\r\n").ConfigureAwait(false);
            return;
        }

        if (!IsJsonContentType(req.Headers))
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }

        string? code = null;
        try
        {
            using var doc = JsonDocument.Parse(req.Body, new JsonDocumentOptions
            {
                AllowTrailingCommas = false,
                CommentHandling = JsonCommentHandling.Disallow,
            });
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
                return;
            }
            var seen = 0;
            foreach (var prop in root.EnumerateObject())
            {
                seen++;
                if (prop.Name != "code" || prop.Value.ValueKind != JsonValueKind.String)
                {
                    await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
                    return;
                }
                code = prop.Value.GetString();
            }
            if (seen != 1 || code is null || code.Length != 8 || !IsAllAsciiDigits(code))
            {
                await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
                return;
            }
        }
        catch
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }

        string? issuedToken = null;
        var expiresInSec = 0;
        var matched = false;

        lock (_stateLock)
        {
            now = _utcNow();
            if (_listener is not null && now < _sessionExpiresAtUtc && _pairCode is not null && now < _pairCode.ExpiresAtUtc)
            {
                var expectedBytes = Encoding.ASCII.GetBytes(_pairCode.Code);
                var providedBytes = Encoding.ASCII.GetBytes(code);
                if (expectedBytes.Length == providedBytes.Length &&
                    CryptographicOperations.FixedTimeEquals(expectedBytes, providedBytes))
                {
                    // Uso único: consome o código imediatamente.
                    _pairCode = null;
                    matched = true;

                    PruneExpiredTokensLocked(now);
                    while (_tokens.Count >= MaxActiveTokens)
                    {
                        _tokens.RemoveAt(0);
                    }

                    var rawToken = RandomNumberGenerator.GetBytes(32);
                    issuedToken = Convert.ToHexStringLower(rawToken);
                    var tokenHash = SHA256.HashData(Encoding.ASCII.GetBytes(issuedToken));
                    CryptographicOperations.ZeroMemory(rawToken);

                    var maxExpiry = now.AddSeconds(MaxTokenTtlSeconds);
                    var tokenExpiry = maxExpiry < _sessionExpiresAtUtc ? maxExpiry : _sessionExpiresAtUtc;
                    expiresInSec = (int)Math.Clamp(Math.Ceiling((tokenExpiry - now).TotalSeconds), 1, MaxTokenTtlSeconds);
                    _tokens.Add(new TokenEntry(tokenHash, tokenExpiry));
                }
            }
        }

        if (!matched || issuedToken is null)
        {
            await WriteJsonAsync(ssl, 403, "Forbidden", "{\"error\":\"invalid_code\"}", ct).ConfigureAwait(false);
            return;
        }

        RaiseStateChanged("paired");
        var respJson = $"{{\"token\":\"{issuedToken}\",\"expiresIn\":{expiresInSec}}}";
        await WriteJsonAsync(ssl, 200, "OK", respJson, ct).ConfigureAwait(false);
    }

    private bool CheckPairRateLimit(string remoteIp, DateTimeOffset now)
    {
        var cutoff = now.AddSeconds(-60);
        lock (_stateLock)
        {
            while (_pairAttemptsGlobal.Count > 0 && _pairAttemptsGlobal.Peek() <= cutoff)
            {
                _pairAttemptsGlobal.Dequeue();
            }
            if (_pairAttemptsGlobal.Count >= PairRateLimitGlobalPerMinute)
            {
                return false;
            }

            if (!_pairAttemptsByIp.TryGetValue(remoteIp, out var queue))
            {
                queue = new Queue<DateTimeOffset>();
                _pairAttemptsByIp[remoteIp] = queue;
            }
            while (queue.Count > 0 && queue.Peek() <= cutoff)
            {
                queue.Dequeue();
            }
            if (queue.Count >= PairRateLimitPerIpPerMinute)
            {
                return false;
            }

            _pairAttemptsGlobal.Enqueue(now);
            queue.Enqueue(now);
            return true;
        }
    }

    private byte[]? AuthenticateBearer(Dictionary<string, string> headers)
    {
        if (!headers.TryGetValue("authorization", out var auth)) return null;
        if (!auth.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase)) return null;
        var token = auth[7..].Trim();
        if (token.Length != 64 || !IsAllHex(token)) return null;

        var providedHash = SHA256.HashData(Encoding.ASCII.GetBytes(token.ToLowerInvariant()));
        lock (_stateLock)
        {
            var now = _utcNow();
            if (_listener is null || now >= _sessionExpiresAtUtc) return null;
            PruneExpiredTokensLocked(now);
            foreach (var entry in _tokens)
            {
                if (CryptographicOperations.FixedTimeEquals(entry.TokenHashSha256, providedHash))
                {
                    return entry.TokenHashSha256;
                }
            }
        }
        return null;
    }

    private bool IsTokenStillValid(byte[]? tokenHash)
    {
        if (tokenHash is null) return false;
        lock (_stateLock)
        {
            var now = _utcNow();
            if (_listener is null || now >= _sessionExpiresAtUtc) return false;
            PruneExpiredTokensLocked(now);
            foreach (var entry in _tokens)
            {
                if (CryptographicOperations.FixedTimeEquals(entry.TokenHashSha256, tokenHash))
                {
                    return true;
                }
            }
        }
        return false;
    }

    private void PruneExpiredTokensLocked(DateTimeOffset now)
    {
        _tokens.RemoveAll(t => now >= t.ExpiresAtUtc);
    }

    private async Task HandleTracksAsync(SslStream ssl, CancellationToken ct)
    {
        List<PcLibraryPublicTrack> publicTracks;
        lock (_stateLock)
        {
            publicTracks = _tracksOrdered.Select(t => new PcLibraryPublicTrack(
                t.Id, t.Title, t.Artist, t.Album, t.DurationMs, t.Mime, t.Snapshot.Size)).ToList();
        }
        var json = JsonSerializer.Serialize(new { tracks = publicTracks }, ConnectJson.Options);
        await WriteJsonAsync(ssl, 200, "OK", json, ct).ConfigureAwait(false);
    }

    private async Task HandleLeaveAsync(SslStream ssl, byte[] authHash, ParsedRequest req, CancellationToken ct)
    {
        if (!IsJsonContentType(req.Headers))
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }
        try
        {
            using var doc = JsonDocument.Parse(req.Body, new JsonDocumentOptions
            {
                AllowTrailingCommas = false,
                CommentHandling = JsonCommentHandling.Disallow,
            });
            if (doc.RootElement.ValueKind != JsonValueKind.Object || doc.RootElement.EnumerateObject().Any())
            {
                await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
                return;
            }
        }
        catch
        {
            await WriteJsonAsync(ssl, 400, "Bad Request", "{\"error\":\"bad_request\"}", ct).ConfigureAwait(false);
            return;
        }

        lock (_stateLock)
        {
            _tokens.RemoveAll(t => CryptographicOperations.FixedTimeEquals(t.TokenHashSha256, authHash));
        }

        await WriteJsonAsync(ssl, 200, "OK", "{\"ok\":true}", ct).ConfigureAwait(false);
        AbortMatchingConnections([Convert.ToHexStringLower(authHash)]);
        RaiseStateChanged("left");
    }

    private async Task HandleAudioAsync(SslStream ssl, string trackId, bool headOnly, Dictionary<string, string> headers, byte[] authHash, CancellationToken ct)
    {
        AuthorizedTrack? track;
        lock (_stateLock)
        {
            _tracksById.TryGetValue(trackId, out track);
        }
        if (track is null)
        {
            await WriteJsonAsync(ssl, 404, "Not Found", "{\"error\":\"not_found\"}", ct).ConfigureAwait(false);
            return;
        }

        using var fs = TryOpenVerifiedTrackStream(track);
        if (fs is null)
        {
            await WriteJsonAsync(ssl, 404, "Not Found", "{\"error\":\"not_found\"}", ct).ConfigureAwait(false);
            return;
        }

        var total = fs.Length;
        long start = 0;
        long end = total > 0 ? total - 1 : -1;
        var isPartial = false;

        if (headers.TryGetValue("range", out var rangeHeader) && !string.IsNullOrWhiteSpace(rangeHeader))
        {
            if (!TryParseSingleByteRange(rangeHeader, total, out start, out end))
            {
                await WriteEmptyAsync(ssl, 416, "Range Not Satisfiable",
                    $"Content-Type: {track.Mime}\r\nAccept-Ranges: bytes\r\nContent-Range: bytes */{total}\r\nContent-Length: 0\r\n", ct)
                    .ConfigureAwait(false);
                return;
            }
            isPartial = true;
        }

        var contentLength = total == 0 ? 0 : (end - start + 1);
        var statusLine = isPartial ? "HTTP/1.1 206 Partial Content" : "HTTP/1.1 200 OK";
        var sb = new StringBuilder();
        sb.Append(statusLine).Append("\r\n");
        sb.Append("Content-Type: ").Append(track.Mime).Append("\r\n");
        sb.Append("Accept-Ranges: bytes\r\n");
        sb.Append("Content-Length: ").Append(contentLength.ToString(CultureInfo.InvariantCulture)).Append("\r\n");
        if (isPartial)
        {
            sb.Append("Content-Range: bytes ")
              .Append(start.ToString(CultureInfo.InvariantCulture)).Append('-')
              .Append(end.ToString(CultureInfo.InvariantCulture)).Append('/')
              .Append(total.ToString(CultureInfo.InvariantCulture)).Append("\r\n");
        }
        sb.Append("Cache-Control: no-store\r\n");
        sb.Append("X-Content-Type-Options: nosniff\r\n");
        sb.Append("Referrer-Policy: no-referrer\r\n");
        sb.Append("Connection: close\r\n\r\n");

        var headerBytes = Encoding.ASCII.GetBytes(sb.ToString());
        await ssl.WriteAsync(headerBytes, ct).ConfigureAwait(false);

        if (headOnly || contentLength == 0)
        {
            await ssl.FlushAsync(ct).ConfigureAwait(false);
            return;
        }

        fs.Position = start;
        var buffer = new byte[StreamBufferSize];
        var remaining = contentLength;
        while (remaining > 0)
        {
            ct.ThrowIfCancellationRequested();
            if (!IsTokenStillValid(authHash)) break;

            var toRead = (int)Math.Min(buffer.Length, remaining);
            var read = await fs.ReadAsync(buffer.AsMemory(0, toRead), ct).ConfigureAwait(false);
            if (read <= 0) break;

            await ssl.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
            remaining -= read;
        }
        await ssl.FlushAsync(ct).ConfigureAwait(false);
    }

    public static bool TryParseSingleByteRange(string header, long totalLength, out long start, out long end)
    {
        start = 0;
        end = -1;
        if (totalLength <= 0) return false;

        var trimmed = header.Trim();
        if (!trimmed.StartsWith("bytes=", StringComparison.OrdinalIgnoreCase)) return false;

        var spec = trimmed[6..].Trim();
        // Faixa única apenas (rejeita múltiplas faixas separadas por vírgula).
        if (spec.Length == 0 || spec.Contains(',')) return false;

        var dashIdx = spec.IndexOf('-');
        if (dashIdx < 0 || spec.IndexOf('-', dashIdx + 1) >= 0) return false;

        var startPart = spec[..dashIdx].Trim();
        var endPart = spec[(dashIdx + 1)..].Trim();

        if (startPart.Length == 0)
        {
            // Sufixo: bytes=-N
            if (!long.TryParse(endPart, NumberStyles.None, CultureInfo.InvariantCulture, out var suffix) || suffix <= 0)
            {
                return false;
            }
            if (suffix >= totalLength)
            {
                start = 0;
                end = totalLength - 1;
            }
            else
            {
                start = totalLength - suffix;
                end = totalLength - 1;
            }
            return true;
        }

        if (!long.TryParse(startPart, NumberStyles.None, CultureInfo.InvariantCulture, out start) || start < 0 || start >= totalLength)
        {
            return false;
        }

        if (endPart.Length == 0)
        {
            end = totalLength - 1;
            return true;
        }

        if (!long.TryParse(endPart, NumberStyles.None, CultureInfo.InvariantCulture, out var parsedEnd) || parsedEnd < start)
        {
            return false;
        }

        end = Math.Min(parsedEnd, totalLength - 1);
        return true;
    }

    private sealed record ParsedRequest(
        string Method,
        string Target,
        Dictionary<string, string> Headers,
        byte[] Body);

    private static async Task<ParsedRequest?> ReadHttpRequestAsync(Stream stream, CancellationToken ct)
    {
        var headerBuf = new byte[MaxHeaderBytes];
        var filled = 0;
        var headerEnd = -1;

        while (headerEnd < 0)
        {
            if (filled >= MaxHeaderBytes) return null;
            var read = await stream.ReadAsync(headerBuf.AsMemory(filled, MaxHeaderBytes - filled), ct).ConfigureAwait(false);
            if (read <= 0) return null;
            filled += read;
            headerEnd = FindHeaderTerminator(headerBuf.AsSpan(0, filled));
        }

        var headerText = Encoding.ASCII.GetString(headerBuf, 0, headerEnd);
        var lines = headerText.Split("\r\n");
        if (lines.Length == 0) return null;

        var requestLine = lines[0].Split(' ');
        if (requestLine.Length != 3) return null;
        var method = requestLine[0];
        var target = requestLine[1];
        var version = requestLine[2];
        if (version is not ("HTTP/1.1" or "HTTP/1.0")) return null;
        if (method is not ("GET" or "HEAD" or "POST")) return null;

        var headers = new Dictionary<string, string>(StringComparer.Ordinal);
        for (var i = 1; i < lines.Length; i++)
        {
            var line = lines[i];
            if (line.Length == 0) continue;
            var colon = line.IndexOf(':');
            if (colon <= 0) return null;
            var key = line[..colon].Trim().ToLowerInvariant();
            var value = line[(colon + 1)..].Trim();
            if (key == "transfer-encoding") return null; // Evita smuggling.
            if (key == "content-length" && headers.ContainsKey("content-length")) return null;
            if (!headers.ContainsKey(key))
            {
                headers[key] = value;
            }
        }

        var contentLength = 0;
        if (headers.TryGetValue("content-length", out var clRaw))
        {
            if (!int.TryParse(clRaw, NumberStyles.None, CultureInfo.InvariantCulture, out contentLength) ||
                contentLength < 0 || contentLength > MaxBodyBytes)
            {
                return null;
            }
        }

        var bodyStart = headerEnd + 4;
        var alreadyHave = Math.Max(0, filled - bodyStart);
        if (alreadyHave > contentLength) return null;

        var body = new byte[contentLength];
        if (alreadyHave > 0)
        {
            Buffer.BlockCopy(headerBuf, bodyStart, body, 0, alreadyHave);
        }
        var offset = alreadyHave;
        while (offset < contentLength)
        {
            var n = await stream.ReadAsync(body.AsMemory(offset, contentLength - offset), ct).ConfigureAwait(false);
            if (n <= 0) return null;
            offset += n;
        }

        return new ParsedRequest(method, target, headers, body);
    }

    private static int FindHeaderTerminator(ReadOnlySpan<byte> data)
    {
        for (var i = 0; i <= data.Length - 4; i++)
        {
            if (data[i] == (byte)'\r' && data[i + 1] == (byte)'\n' && data[i + 2] == (byte)'\r' && data[i + 3] == (byte)'\n')
            {
                return i;
            }
        }
        return -1;
    }

    private static bool IsJsonContentType(Dictionary<string, string> headers)
    {
        if (!headers.TryGetValue("content-type", out var ct)) return false;
        var semi = ct.IndexOf(';');
        var media = (semi >= 0 ? ct[..semi] : ct).Trim();
        return string.Equals(media, "application/json", StringComparison.OrdinalIgnoreCase);
    }

    private static bool IsAllAsciiDigits(string value)
    {
        foreach (var ch in value)
        {
            if (ch is < '0' or > '9') return false;
        }
        return true;
    }

    private static bool IsAllHex(string value)
    {
        foreach (var ch in value)
        {
            var ok = (ch is >= '0' and <= '9') || (ch is >= 'a' and <= 'f') || (ch is >= 'A' and <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    private static async Task WriteJsonAsync(
        SslStream ssl,
        int statusCode,
        string reason,
        string json,
        CancellationToken ct,
        string extraHeaders = "")
    {
        var bodyBytes = Encoding.UTF8.GetBytes(json);
        var header =
            $"HTTP/1.1 {statusCode} {reason}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            $"Content-Length: {bodyBytes.Length}\r\n" +
            extraHeaders +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Connection: close\r\n\r\n";
        var headerBytes = Encoding.ASCII.GetBytes(header);
        await ssl.WriteAsync(headerBytes, ct).ConfigureAwait(false);
        await ssl.WriteAsync(bodyBytes, ct).ConfigureAwait(false);
        await ssl.FlushAsync(ct).ConfigureAwait(false);
    }

    private static async Task WriteEmptyAsync(
        SslStream ssl,
        int statusCode,
        string reason,
        string extraHeaders,
        CancellationToken ct)
    {
        var header =
            $"HTTP/1.1 {statusCode} {reason}\r\n" +
            extraHeaders +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Connection: close\r\n\r\n";
        var headerBytes = Encoding.ASCII.GetBytes(header);
        await ssl.WriteAsync(headerBytes, ct).ConfigureAwait(false);
        await ssl.FlushAsync(ct).ConfigureAwait(false);
    }
}
