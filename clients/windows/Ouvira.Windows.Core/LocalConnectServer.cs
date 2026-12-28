using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace Ouvira.Windows.Core;

/// <summary>
/// Servidor HTTP + SSE embutido no cliente Windows (escuta ESTRITAMENTE em 127.0.0.1).
/// Compatível com o contrato Ouvira Connect v1 (`clients/connect/CONTRACT.md`), permitindo controle
/// via navegador ou Android (ex.: `adb reverse tcp:<porta> tcp:<porta>`) sem expor na rede.
/// </summary>
public sealed class LocalConnectServer : IAsyncDisposable
{
    private sealed class SseClient
    {
        public required string PairingId { get; init; }
        public required HttpListenerResponse Response { get; init; }
        public required CancellationTokenSource Cts { get; init; }
        public SemaphoreSlim WriteLock { get; } = new(1, 1);
    }

    private readonly ConnectEngine _engine;
    private readonly Func<ConnectCommandEnvelope, PublicPairingInfo, Task<CommandExecutionResult>> _commandExecutor;
    private readonly string? _webDir;
    private readonly ConcurrentDictionary<Guid, SseClient> _sseClients = new();
    private HttpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptLoop;
    private long _startedAt;

    public int Port { get; private set; }
    public string BaseUrl => $"http://127.0.0.1:{Port}";
    private sealed record LoginReturn(string State, DateTimeOffset Until, Action<string> Accept);
    private LoginReturn? _loginReturn;

    public void ExpectLogin(string state, Action<string> accept)
    {
        if (string.IsNullOrWhiteSpace(state) || !IsRunning) throw new InvalidOperationException("Retorno local indisponível.");
        Interlocked.Exchange(ref _loginReturn, new LoginReturn(state, DateTimeOffset.UtcNow.AddMinutes(5), accept));
    }

    public void CancelLogin() => Interlocked.Exchange(ref _loginReturn, null);

    public bool IsRunning => _listener?.IsListening == true;

    public LocalConnectServer(
        ConnectEngine engine,
        Func<ConnectCommandEnvelope, PublicPairingInfo, Task<CommandExecutionResult>> commandExecutor,
        string? webDir = null)
    {
        _engine = engine;
        _commandExecutor = commandExecutor;
        _webDir = webDir;
        _engine.OnEvent += HandleEngineEvent;
    }

    public void Start(int preferredPort = 47822)
    {
        if (IsRunning) return;

        var port = preferredPort > 0 ? preferredPort : FindFreeLoopbackPort();
        HttpListener? listener = null;

        for (var attempt = 0; attempt < 5; attempt++)
        {
            var candidate = attempt == 0 ? port : FindFreeLoopbackPort();
            var l = new HttpListener();
            l.Prefixes.Add($"http://127.0.0.1:{candidate}/");
            try
            {
                l.Start();
                listener = l;
                Port = candidate;
                break;
            }
            catch
            {
                l.Close();
            }
        }

        if (listener is null)
        {
            throw new InvalidOperationException("Não foi possível iniciar o servidor local Ouvira Connect em 127.0.0.1.");
        }

        _listener = listener;
        _startedAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        _cts = new CancellationTokenSource();
        _acceptLoop = Task.Run(() => AcceptLoopAsync(_cts.Token));
    }

    private static int FindFreeLoopbackPort()
    {
        using var sock = new TcpListener(IPAddress.Loopback, 0);
        sock.Start();
        var p = ((IPEndPoint)sock.LocalEndpoint).Port;
        sock.Stop();
        return p;
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _listener?.IsListening == true)
        {
            HttpListenerContext? ctx;
            try
            {
                ctx = await _listener.GetContextAsync().WaitAsync(ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (HttpListenerException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }

            _ = Task.Run(() => HandleRequestAsync(ctx, ct), ct);
        }
    }

    private async Task HandleRequestAsync(HttpListenerContext ctx, CancellationToken ct)
    {
        var req = ctx.Request;
        var res = ctx.Response;
        var origin = req.Headers["Origin"];
        if (origin != null && !string.Equals(origin, req.Url?.GetLeftPart(UriPartial.Authority), StringComparison.OrdinalIgnoreCase))
        {
            res.StatusCode = 403;
            res.Close();
            return;
        }
        ApplySecurityHeaders(req, res);

        var method = req.HttpMethod.ToUpperInvariant();
        var path = req.Url?.AbsolutePath ?? "/";

        if (method == "OPTIONS")
        {
            res.StatusCode = 204;
            res.Close();
            return;
        }

        try
        {
            if (path == "/auth/callback" && method == "GET")
            {
                var pending = Volatile.Read(ref _loginReturn);
                var code = req.QueryString["code"];
                var valid = pending is not null && pending.Until > DateTimeOffset.UtcNow &&
                    pending.State == req.QueryString["attempt"] && code is { Length: > 0 and <= 2048 } &&
                    ReferenceEquals(Interlocked.CompareExchange(ref _loginReturn, null, pending), pending);
                res.Headers["Cache-Control"] = "no-store";
                res.ContentType = "text/plain; charset=utf-8";
                res.StatusCode = valid ? 200 : 400;
                if (valid) pending!.Accept(code!);
                var text = Encoding.UTF8.GetBytes(valid
                    ? "Volte ao Ouvira para conferir a entrada. Pode fechar esta aba."
                    : "Esta tentativa não está ativa. Inicie a entrada novamente pelo Ouvira.");
                res.Close(text, false);
                return;
            }
            if (path == "/api/v1/health" && method == "GET")
            {
                await WriteJsonAsync(res, 200, new
                {
                    ok = true,
                    service = "ouvira-windows-connect",
                    protocolVersion = ConnectEngine.ProtocolVersion,
                    host = "127.0.0.1",
                    port = Port,
                    loopbackOnly = true,
                    sessionId = _engine.SessionId,
                    uptimeMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - _startedAt,
                });
                return;
            }

            if (path == "/api/v1/sessions" && method == "GET")
            {
                await WriteJsonAsync(res, 200, new
                {
                    ok = true,
                    sessions = new[] { _engine.GetSessionSnapshot() },
                });
                return;
            }

            if (path == "/api/v1/pairings/claim" && method == "POST")
            {
                var body = await ReadJsonAsync<ClaimBody>(req);
                var outcome = _engine.ClaimPairCode(body?.Code, body?.ControllerName, body?.ControllerPlatform);
                if (!outcome.Ok)
                {
                    await WriteJsonAsync(res, outcome.HttpStatus, new { ok = false, code = outcome.ErrorCode, message = outcome.Message });
                    return;
                }
                await WriteJsonAsync(res, 201, new
                {
                    ok = true,
                    pairing = outcome.Pairing,
                    controlToken = outcome.ControlToken,
                    targetSession = outcome.TargetSession,
                });
                return;
            }

            if (path == "/api/v1/pairings/current" && method == "DELETE")
            {
                var token = ExtractToken(req);
                var ok = _engine.RevokeByToken(token);
                await WriteJsonAsync(res, ok ? 200 : 401, new
                {
                    ok,
                    message = ok ? "Pareamento revogado." : "Token de controle inválido.",
                });
                return;
            }

            if (path == "/api/v1/remote/session" && method == "GET")
            {
                var token = ExtractToken(req);
                var auth = _engine.ValidateController(token);
                if (!auth.Ok)
                {
                    await WriteJsonAsync(res, auth.HttpStatus, new { ok = false, code = auth.ErrorCode, message = auth.Message });
                    return;
                }
                await WriteJsonAsync(res, 200, new
                {
                    ok = true,
                    pairing = auth.Pairing,
                    session = _engine.GetSessionSnapshot(),
                });
                return;
            }

            if (path == "/api/v1/commands" && method == "POST")
            {
                var token = ExtractToken(req);
                var cmd = await ReadJsonAsync<ConnectCommandEnvelope>(req);
                var outcome = await _engine.DispatchCommandAsync(token, cmd, _commandExecutor);
                if (!outcome.Ok)
                {
                    await WriteJsonAsync(res, outcome.HttpStatus, new
                    {
                        ok = false,
                        code = outcome.ErrorCode,
                        message = outcome.Message,
                    });
                    return;
                }
                await WriteJsonAsync(res, 200, new
                {
                    ok = true,
                    deduplicated = outcome.Deduplicated,
                    receipt = outcome.Receipt,
                    session = outcome.Session,
                });
                return;
            }

            if (path.StartsWith("/api/v1/sessions/", StringComparison.Ordinal) && path.Contains("/commands/", StringComparison.Ordinal) && method == "GET")
            {
                var token = ExtractToken(req);
                var auth = _engine.ValidateController(token);
                if (!auth.Ok)
                {
                    await WriteJsonAsync(res, auth.HttpStatus, new { ok = false, code = auth.ErrorCode, message = auth.Message });
                    return;
                }
                var commandId = Uri.UnescapeDataString(path[(path.LastIndexOf('/') + 1)..]);
                var receipt = _engine.GetReceipt(commandId);
                if (receipt is null)
                {
                    await WriteJsonAsync(res, 404, new { ok = false, code = "NOT_FOUND", message = "Recibo não encontrado." });
                    return;
                }
                await WriteJsonAsync(res, 200, new { ok = true, receipt });
                return;
            }

            if (path == "/api/v1/events/remote" && method == "GET")
            {
                await HandleRemoteSseAsync(ctx, ct);
                return;
            }

            // Interface Web de controle remoto (/remote) e assets estáticos se disponíveis
            if (method == "GET")
            {
                if (path is "/" or "/remote" or "/remote/" or "/remote.html")
                {
                    if (await TryServeStaticFileAsync(res, "remote.html")) return;
                    await WriteHtmlAsync(res, FallbackRemoteHtml);
                    return;
                }

                var rel = path.TrimStart('/');
                if (await TryServeStaticFileAsync(res, rel)) return;
            }

            await WriteJsonAsync(res, 404, new { ok = false, code = "NOT_FOUND", message = "Recurso não encontrado." });
        }
        catch (Exception ex)
        {
            try
            {
                await WriteJsonAsync(res, 500, new { ok = false, code = "INTERNAL_ERROR", message = ex.Message });
            }
            catch
            {
                // Conexão encerrada pelo cliente
            }
        }
    }

    private async Task HandleRemoteSseAsync(HttpListenerContext ctx, CancellationToken ct)
    {
        var token = ExtractToken(ctx.Request);
        var auth = _engine.ValidateController(token);
        if (!auth.Ok || auth.Pairing is null)
        {
            await WriteJsonAsync(ctx.Response, auth.HttpStatus, new { ok = false, code = auth.ErrorCode, message = auth.Message });
            return;
        }

        var res = ctx.Response;
        res.StatusCode = 200;
        res.ContentType = "text/event-stream; charset=utf-8";
        res.Headers["Cache-Control"] = "no-cache, no-store";

        var clientId = Guid.NewGuid();
        var clientCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var client = new SseClient
        {
            PairingId = auth.Pairing.PairingId,
            Response = res,
            Cts = clientCts,
        };
        _sseClients[clientId] = client;

        try
        {
            await WriteSseEventAsync(client, "connected", new
            {
                protocolVersion = ConnectEngine.ProtocolVersion,
                role = "remote",
                pairing = auth.Pairing,
                session = _engine.GetSessionSnapshot(),
            });

            while (!clientCts.Token.IsCancellationRequested)
            {
                await Task.Delay(15_000, clientCts.Token);
                await WriteSseRawAsync(client, ": ping\n\n");
            }
        }
        catch
        {
            // Cliente desconectou ou foi revogado
        }
        finally
        {
            _sseClients.TryRemove(clientId, out _);
            clientCts.Dispose();
            try { res.Close(); } catch { }
        }
    }

    private void HandleEngineEvent(string eventName, object payload)
    {
        foreach (var (id, client) in _sseClients)
        {
            if (eventName == "pairing_revoked" && payload is PublicPairingInfo p && p.PairingId == client.PairingId)
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await WriteSseEventAsync(client, "revoked", new
                        {
                            pairingId = p.PairingId,
                            message = "Pareamento revogado pelo Ouvira Windows.",
                        });
                    }
                    catch { }
                    finally
                    {
                        client.Cts.Cancel();
                    }
                });
                continue;
            }

            if (eventName is "session_updated" or "command_ack")
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        await WriteSseEventAsync(client, eventName, payload);
                    }
                    catch
                    {
                        _sseClients.TryRemove(id, out _);
                        client.Cts.Cancel();
                    }
                });
            }
        }
    }

    private static async Task WriteSseEventAsync(SseClient client, string eventName, object payload)
    {
        var json = JsonSerializer.Serialize(payload, ConnectJson.Options);
        await WriteSseRawAsync(client, $"event: {eventName}\ndata: {json}\n\n");
    }

    private static async Task WriteSseRawAsync(SseClient client, string text)
    {
        var bytes = Encoding.UTF8.GetBytes(text);
        await client.WriteLock.WaitAsync(client.Cts.Token);
        try
        {
            await client.Response.OutputStream.WriteAsync(bytes, client.Cts.Token);
            await client.Response.OutputStream.FlushAsync(client.Cts.Token);
        }
        finally
        {
            client.WriteLock.Release();
        }
    }

    private async Task<bool> TryServeStaticFileAsync(HttpListenerResponse res, string relPath)
    {
        if (string.IsNullOrWhiteSpace(_webDir) || !Directory.Exists(_webDir)) return false;
        var root = Path.GetFullPath(_webDir);
        var full = Path.GetFullPath(Path.Combine(root, relPath.Replace('/', Path.DirectorySeparatorChar)));
        if (!full.StartsWith(root, StringComparison.OrdinalIgnoreCase) || !File.Exists(full)) return false;

        var ext = Path.GetExtension(full).ToLowerInvariant();
        res.StatusCode = 200;
        res.ContentType = ext switch
        {
            ".html" => "text/html; charset=utf-8",
            ".css" => "text/css; charset=utf-8",
            ".mjs" or ".js" => "text/javascript; charset=utf-8",
            ".svg" => "image/svg+xml",
            ".ttf" => "font/ttf",
            ".json" => "application/json; charset=utf-8",
            _ => "application/octet-stream",
        };
        res.Headers["Cache-Control"] = ext is ".ttf" or ".svg" ? "public, max-age=3600" : "no-store";
        var bytes = await File.ReadAllBytesAsync(full);
        res.ContentLength64 = bytes.Length;
        await res.OutputStream.WriteAsync(bytes);
        res.Close();
        return true;
    }

    private static void ApplySecurityHeaders(HttpListenerRequest req, HttpListenerResponse res)
    {
        res.Headers["X-Content-Type-Options"] = "nosniff";
        res.Headers["X-Frame-Options"] = "DENY";
        res.Headers["Referrer-Policy"] = "no-referrer";

        var origin = req.Headers["Origin"];
        if (!string.IsNullOrEmpty(origin) &&
            (origin.StartsWith("http://127.0.0.1", StringComparison.OrdinalIgnoreCase) ||
             origin.StartsWith("http://localhost", StringComparison.OrdinalIgnoreCase)))
        {
            res.Headers["Access-Control-Allow-Origin"] = origin;
            res.Headers["Access-Control-Allow-Headers"] = "Authorization, Content-Type, X-Ouvira-Token";
            res.Headers["Access-Control-Allow-Methods"] = "GET, POST, PUT, DELETE, OPTIONS";
        }
    }

    private static string ExtractToken(HttpListenerRequest req)
    {
        var auth = req.Headers["Authorization"] ?? string.Empty;
        if (auth.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase))
        {
            return auth[7..].Trim();
        }
        var header = req.Headers["X-Ouvira-Token"];
        if (!string.IsNullOrWhiteSpace(header)) return header.Trim();
        return string.Empty;
    }

    private static async Task<T?> ReadJsonAsync<T>(HttpListenerRequest req)
    {
        using var reader = new StreamReader(req.InputStream, Encoding.UTF8);
        var raw = await reader.ReadToEndAsync();
        if (string.IsNullOrWhiteSpace(raw)) return default;
        return JsonSerializer.Deserialize<T>(raw, ConnectJson.Options);
    }

    private static async Task WriteJsonAsync(HttpListenerResponse res, int status, object data)
    {
        var bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(data, ConnectJson.Options));
        res.StatusCode = status;
        res.ContentType = "application/json; charset=utf-8";
        res.Headers["Cache-Control"] = "no-store";
        res.ContentLength64 = bytes.Length;
        await res.OutputStream.WriteAsync(bytes);
        res.Close();
    }

    private static async Task WriteHtmlAsync(HttpListenerResponse res, string html)
    {
        var bytes = Encoding.UTF8.GetBytes(html);
        res.StatusCode = 200;
        res.ContentType = "text/html; charset=utf-8";
        res.Headers["Cache-Control"] = "no-store";
        res.ContentLength64 = bytes.Length;
        await res.OutputStream.WriteAsync(bytes);
        res.Close();
    }

    public async ValueTask DisposeAsync()
    {
        _engine.OnEvent -= HandleEngineEvent;
        foreach (var client in _sseClients.Values)
        {
            try { client.Cts.Cancel(); } catch { }
        }
        _sseClients.Clear();
        _cts?.Cancel();
        try { _listener?.Stop(); } catch { }
        try { _listener?.Close(); } catch { }
        if (_acceptLoop is not null)
        {
            try { await _acceptLoop; } catch { }
        }
        _cts?.Dispose();
    }

    private sealed class ClaimBody
    {
        public string? Code { get; set; }
        public string? ControllerName { get; set; }
        public string? ControllerPlatform { get; set; }
    }

    // Fallback embutido para quando Ouvira.Windows.exe é executado de forma 100% isolada sem a pasta clients/web
    private const string FallbackRemoteHtml = """
<!doctype html>
<html lang="pt-BR">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Ouvira Connect · Controle do Windows</title>
<style>
body{margin:0;background:#101016;color:#f7f6ff;font:15px/1.45 "Segoe UI",system-ui,sans-serif;padding:20px}
.box{max-width:460px;margin:0 auto;background:#171622;border:1px solid #ffffff1a;border-radius:22px;padding:20px;display:flex;flex-direction:column;gap:14px}
h1{margin:0;font-size:22px;color:#bca8ff}input,button{font:inherit;border-radius:12px;padding:10px 14px;border:1px solid #ffffff22;background:#101016;color:#f7f6ff}
button.pri{background:#bca8ff;color:#21163e;border:0;font-weight:700;cursor:pointer}.row{display:flex;gap:8px;flex-wrap:wrap}
.dim{color:#b2b0c1;font-size:13px}
</style>
</head>
<body>
<div class="box">
  <h1>Ouvira Connect · Windows</h1>
  <div id="pair-ui">
    <p class="dim">Digite o código temporário do Ouvira Windows para controlar a reprodução.</p>
    <div class="row"><input id="code" placeholder="ABC-234" style="flex:1;text-transform:uppercase;font-weight:700"><button class="pri" id="go">Parear</button></div>
    <p id="err" class="dim" style="color:#ff8e9e"></p>
  </div>
  <div id="ctrl-ui" hidden>
    <strong id="title">Sem faixa</strong><div id="artist" class="dim"></div>
    <div class="row" style="margin-top:12px">
      <button id="prev">⏮</button><button class="pri" id="toggle">▶ / ⏸</button><button id="next">⏭</button>
      <button id="rev" style="margin-left:auto;color:#ff8e9e">Revogar</button>
    </div>
  </div>
</div>
<script>
let token=null,target=null;
const h=new URLSearchParams(location.hash.slice(1));
const codeIn=document.getElementById('code');
if(h.get('pair')){codeIn.value=h.get('pair');history.replaceState(null,'',location.pathname);}
async function pair(){
  const r=await fetch('/api/v1/pairings/claim',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({code:codeIn.value,controllerName:'Navegador Android',controllerPlatform:'android-browser'})});
  const d=await r.json();if(!r.ok||!d.ok){document.getElementById('err').textContent=d.message||'Erro';return;}
  token=d.controlToken;target=d.targetSession.sessionId;
  document.getElementById('pair-ui').hidden=true;document.getElementById('ctrl-ui').hidden=false;
  render(d.targetSession);
}
function render(s){const q=s.state.queue||[],c=q[s.state.currentIndex];document.getElementById('title').textContent=c?c.title:'Fila vazia';document.getElementById('artist').textContent=c?(c.artist+' · '+(s.state.playing?'Tocando':'Pausado')):'';}
async function send(type){
  const r=await fetch('/api/v1/commands',{method:'POST',headers:{'Content-Type':'application/json','Authorization':'Bearer '+token},body:JSON.stringify({commandId:'cmd_'+Date.now()+'_'+Math.random().toString(36).slice(2,7),targetSessionId:target,type,ttlMs:30000})});
  const d=await r.json();if(d.session)render(d.session);
}
document.getElementById('go').onclick=pair;
document.getElementById('prev').onclick=()=>send('previous');
document.getElementById('toggle').onclick=()=>send('toggle');
document.getElementById('next').onclick=()=>send('next');
document.getElementById('rev').onclick=async()=>{await fetch('/api/v1/pairings/current',{method:'DELETE',headers:{'Authorization':'Bearer '+token}});location.reload();};
if(codeIn.value)pair();
</script>
</body>
</html>
""";
}
