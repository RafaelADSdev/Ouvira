using System.Net;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using Ouvira.Windows.Core;

// Local interop fixture for PcWindowsInteropTest. The short-lived grant travels
// solely through the test process's private pipes, never through command arguments.
if (args is ["--pc-interop"] && Console.IsInputRedirected && Console.IsOutputRedirected)
{
    var file = Path.Combine(Path.GetTempPath(), $"ouvira-interop-{Guid.NewGuid():N}.wav");
    try
    {
        await File.WriteAllBytesAsync(file, Enumerable.Range(0, 512).Select(n => (byte)n).ToArray());
        await using var server = new PcLibraryServer();
        var state = await server.StartAsync(IPAddress.Loopback,
            [new PcLibraryTrackInput(file, "Brisa", "Lia", "", 123000)], port: 0, allowLoopbackForTests: true);
        Console.WriteLine($"{state.Port} {state.FingerprintSha256} {state.PairCode}");
        var line = await Console.In.ReadLineAsync().WaitAsync(TimeSpan.FromSeconds(45));
        if (line == null) return 1;
        var selection = FriendSelectionCodec.ParseUtf8Bytes(Convert.FromBase64String(line));
        Console.WriteLine(Convert.ToBase64String(Encoding.UTF8.GetBytes(FriendSelectionCodec.Serialize(selection))));
        return 0;
    }
    finally { File.Delete(file); }
}

var passed = 0;
var failed = 0;

async Task RunTest(string name, Func<Task> body)
{
    try
    {
        await body();
        passed++;
        Console.WriteLine($"  [PASS] {name}");
    }
    catch (Exception ex)
    {
        failed++;
        Console.Error.WriteLine($"  [FAIL] {name}: {ex.Message}");
    }
}

void Assert(bool condition, string message)
{
    if (!condition) throw new InvalidOperationException(message);
}

Console.WriteLine("Executando testes do Ouvira Windows Core + Connect Local...");

await RunTest("TextLogic: folded(), LRC, nome de arquivo e WAV sintetizado", () =>
{
    Assert(TextLogic.Folded("  Coração & Café ") == "coracao & cafe", "Folded deve remover acentos.");
    Assert(TextLogic.MillisText(135_000) == "2:15", "MillisText incorreto.");
    var (title, artist, album) = TextLogic.ParseTrackFilename("03 - Lina Prado - Dias de Sol.mp3", "Viagem");
    Assert(artist == "Lina Prado" && title == "Dias de Sol" && album == "Viagem", "ParseTrackFilename incorreto.");

    var lyrics = TextLogic.ParseLyrics("[offset:500]\n[00:02.00]Linha 1\n[00:05.00]Linha 2");
    Assert(lyrics.Count == 2 && lyrics[0].TimeMs == 1500 && TextLogic.ActiveLyricIndex(lyrics, 4800) == 1, "Parser LRC incorreto.");

    var wav = TextLogic.SynthesizeDemoWav([261.63, 329.63], durationSec: 1.0);
    Assert(wav.Length > 44 && Encoding.ASCII.GetString(wav, 0, 4) == "RIFF" && Encoding.ASCII.GetString(wav, 8, 4) == "WAVE", "WAV inválido.");
    return Task.CompletedTask;
});

await RunTest("PlayerQueueEngine: preserva A, B, A, aleatório, checkpoint e restauração", () =>
{
    var q = new PlayerQueueEngine(new Random(42));
    var a = new LocalTrack { RecordingId = "rec_A", Title = "Música A", Artist = "X", DurationMs = 100_000, FilePath = @"C:\privado\a.mp3" };
    var b = new LocalTrack { RecordingId = "rec_B", Title = "Música B", Artist = "Y", DurationMs = 120_000, FilePath = @"C:\privado\b.mp3" };

    q.SetQueue([a, b, a], startIndex: 2);
    Assert(q.Queue.Count == 3, "Fila deveria manter 3 ocorrências.");
    Assert(q.Queue[0].OccurrenceId != q.Queue[2].OccurrenceId, "Ocorrências repetidas de A devem ter IDs distintos.");
    Assert(q.Current?.RecordingId == "rec_A", "Faixa atual incorreta.");

    q.PositionMs = 54_000;
    q.SaveSnapshot("Antes de trocar");
    q.SetShuffle(true);
    Assert(q.ShuffleOrder.Count == 3 && q.Current is not null && q.ShuffleOrder[0] == q.Current.OccurrenceId, "Ordem aleatória deve ancorar ocorrência atual.");

    var cp = q.ExportCheckpoint(0.7, "amoled", "Ouvira Windows", ["rec_A"], []);
    var json = JsonSerializer.Serialize(cp, ConnectJson.Options);
    Assert(!json.Contains(@"C:\privado", StringComparison.OrdinalIgnoreCase), "Checkpoint da fila não deve vazar caminhos privados em QueueOccurrence.");

    var restored = new PlayerQueueEngine();
    restored.RestoreCheckpoint(JsonSerializer.Deserialize<PlayerCheckpoint>(json, ConnectJson.Options)!);
    Assert(restored.Queue.Count == 3 && restored.CurrentIndex == 2 && restored.PositionMs == 54_000, "Retomada do checkpoint falhou.");

    restored.SetQueue([b], 0);
    restored.RestoreSnapshot();
    Assert(restored.Queue.Count == 3 && restored.PositionMs == 54_000, "Restauração da sessão salva falhou.");
    return Task.CompletedTask;
});

await RunTest("ConnectEngine: código temporário, uso único, expiração, idempotência commandId e revogação", async () =>
{
    long now = 1_700_000_000_000;
    var engine = new ConnectEngine("Windows Teste", "win_sess_1", () => now);
    var execCount = 0;

    // Código expirado
    var cExp = engine.CreatePairCode("http://127.0.0.1:47822", ttlMs: 5_000);
    now += 10_000;
    var expClaim = engine.ClaimPairCode(cExp.Code);
    Assert(!expClaim.Ok && expClaim.ErrorCode == "PAIR_CODE_EXPIRED", "Código vencido deveria falhar.");

    // Código válido + uso único
    var cOk = engine.CreatePairCode("http://127.0.0.1:47822", ttlMs: 60_000, sessionTtlMs: 30_000);
    Assert(cOk.RemoteUrl.Contains("/remote#pair=", StringComparison.Ordinal), "URL segura deve usar fragmento #pair=.");
    var claim1 = engine.ClaimPairCode(cOk.Code, "Android Teste", "android-browser");
    Assert(claim1.Ok && !string.IsNullOrEmpty(claim1.ControlToken), "Claim válido falhou.");
    var claim2 = engine.ClaimPairCode(cOk.Code);
    Assert(!claim2.Ok && claim2.ErrorCode == "PAIR_CODE_USED", "Reuso de código deveria falhar.");

    // Comando vencido é descartado
    var expiredCmd = await engine.DispatchCommandAsync(
        claim1.ControlToken,
        new ConnectCommandEnvelope { CommandId = "cmd_old", TargetSessionId = engine.SessionId, Type = "next", ExpiresAt = now - 1 },
        (_, _) => { execCount++; return Task.FromResult(new CommandExecutionResult("executed", "ok")); });
    Assert(!expiredCmd.Ok && expiredCmd.ErrorCode == "COMMAND_EXPIRED" && execCount == 0, "Comando expirado não pode executar.");

    var delayed = await engine.DispatchCommandAsync(
        claim1.ControlToken,
        new ConnectCommandEnvelope { CommandId = "cmd_delayed", TargetSessionId = engine.SessionId, Type = "next", IssuedAt = now - 31000, TtlMs = 30000 },
        (_, _) => { execCount++; return Task.FromResult(new CommandExecutionResult("executed", "ok")); });
    Assert(!delayed.Ok && delayed.ErrorCode == "COMMAND_EXPIRED" && execCount == 0, "Atraso de transporte não renova o prazo.");

    // Idempotência por commandId
    var cmd = new ConnectCommandEnvelope { CommandId = "cmd_next_once", TargetSessionId = engine.SessionId, Type = "next", TtlMs = 20_000 };
    var r1 = await engine.DispatchCommandAsync(claim1.ControlToken, cmd, (_, _) => { execCount++; return Task.FromResult(new CommandExecutionResult("executed", "ok")); });
    var r2 = await engine.DispatchCommandAsync(claim1.ControlToken, cmd, (_, _) => { execCount++; return Task.FromResult(new CommandExecutionResult("executed", "ok")); });
    Assert(r1.Ok && !r1.Deduplicated && r2.Ok && r2.Deduplicated && execCount == 1, "Idempotência por commandId falhou.");

    // Revogação bloqueia imediatamente
    engine.RevokePairing(claim1.Pairing!.PairingId);
    var r3 = await engine.DispatchCommandAsync(
        claim1.ControlToken,
        new ConnectCommandEnvelope { CommandId = "cmd_after_rev", TargetSessionId = engine.SessionId, Type = "pause", TtlMs = 20_000 },
        (_, _) => { execCount++; return Task.FromResult(new CommandExecutionResult("executed", "ok")); });
    Assert(!r3.Ok && r3.ErrorCode == "PAIR_REVOKED" && execCount == 1, "Comando após revogação deveria retornar PAIR_REVOKED.");
});

await RunTest("LocalConnectServer HTTP (127.0.0.1): saúde, /remote, pareamento, comando idempotente e revogação", async () =>
{
    var engine = new ConnectEngine("Ouvira Windows HTTP");
    var q = new PlayerQueueEngine();
    q.SetQueue([
        new LocalTrack { RecordingId = "rec_1", Title = "Faixa 1", Artist = "Teste", DurationMs = 10_000, FilePath = @"C:\secret\1.wav" },
        new LocalTrack { RecordingId = "rec_2", Title = "Faixa 2", Artist = "Teste", DurationMs = 10_000, FilePath = @"C:\secret\2.wav" },
    ], 0);
    engine.UpdateState(new PublicSessionState
    {
        Queue = q.Queue.ToList(),
        CurrentIndex = q.CurrentIndex,
        CurrentOccurrenceId = q.Current?.OccurrenceId,
        CurrentRecordingId = q.Current?.RecordingId,
        Playing = false,
        PlaybackStatus = "paused",
        AvailableRecordingIds = ["rec_1", "rec_2"],
    });

    var calls = 0;
    await using var server = new LocalConnectServer(engine, (cmd, _) =>
    {
        calls++;
        if (cmd.Type == "next") q.Next();
        var nextState = new PublicSessionState
        {
            Queue = q.Queue.ToList(),
            CurrentIndex = q.CurrentIndex,
            CurrentOccurrenceId = q.Current?.OccurrenceId,
            CurrentRecordingId = q.Current?.RecordingId,
            Playing = true,
            PlaybackStatus = "playing",
            AvailableRecordingIds = ["rec_1", "rec_2"],
        };
        return Task.FromResult(new CommandExecutionResult("executed", "Avançado", nextState));
    });
    server.Start(preferredPort: 0);

    using var http = new HttpClient { BaseAddress = new Uri(server.BaseUrl) };
    string? received = null;
    server.ExpectLogin("valid-attempt", code => received = code);
    using var wrong = await http.GetAsync("/auth/callback?attempt=wrong&code=invalid");
    Assert(!wrong.IsSuccessStatusCode && received == null, "Recusar tentativa desconhecida");
    using var callback = await http.GetAsync("/auth/callback?attempt=valid-attempt&code=fixture");
    Assert(callback.IsSuccessStatusCode && received == "fixture", "Retorno de login pelo loopback");
    using var repeated = await http.GetAsync("/auth/callback?attempt=valid-attempt&code=invalid");
    Assert(!repeated.IsSuccessStatusCode && received == "fixture", "Não aceitar retorno repetido");

    var healthJson = await http.GetStringAsync("/api/v1/health");
    Assert(healthJson.Contains("\"loopbackOnly\":true", StringComparison.Ordinal), "Health deve indicar loopbackOnly=true.");

    var remoteHtml = await http.GetStringAsync("/remote");
    Assert(remoteHtml.Contains("Ouvira Connect", StringComparison.Ordinal), "/remote deve servir página de controle.");

    var pairCode = engine.CreatePairCode(server.BaseUrl);
    using var claimResp = await http.PostAsync(
        "/api/v1/pairings/claim",
        new StringContent(JsonSerializer.Serialize(new { code = pairCode.Code, controllerName = "Android Chrome" }), Encoding.UTF8, "application/json"));
    Assert(claimResp.StatusCode == HttpStatusCode.Created, "Claim HTTP deveria retornar 201.");
    var claimRaw = await claimResp.Content.ReadAsStringAsync();
    Assert(!claimRaw.Contains(@"C:\secret", StringComparison.OrdinalIgnoreCase), "Resposta Connect nunca pode vazar caminho local.");

    using var claimDoc = JsonDocument.Parse(claimRaw);
    var token = claimDoc.RootElement.GetProperty("controlToken").GetString()!;
    var targetSessionId = claimDoc.RootElement.GetProperty("targetSession").GetProperty("sessionId").GetString()!;

    var cmdJson = JsonSerializer.Serialize(new
    {
        commandId = "cmd_win_http_1",
        targetSessionId,
        type = "next",
        ttlMs = 30_000,
    });

    async Task<HttpResponseMessage> PostCmd()
    {
        var req = new HttpRequestMessage(HttpMethod.Post, "/api/v1/commands")
        {
            Content = new StringContent(cmdJson, Encoding.UTF8, "application/json"),
        };
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        return await http.SendAsync(req);
    }

    using var r1 = await PostCmd();
    using var r2 = await PostCmd();
    Assert(r1.IsSuccessStatusCode && r2.IsSuccessStatusCode && calls == 1, "Reenvio HTTP com mesmo commandId deveria executar apenas 1 vez.");
    var r2Body = await r2.Content.ReadAsStringAsync();
    Assert(r2Body.Contains("\"deduplicated\":true", StringComparison.Ordinal), "Segunda entrega deve sinalizar deduplicated=true.");

    engine.RevokeAllPairings();
    using var r3 = await PostCmd();
    Assert(r3.StatusCode == HttpStatusCode.Forbidden, "Após revogação HTTP deve retornar 403.");
});

// ===== Testes do piloto de sincronização Supabase (docs/sync-v1.md) =====
await RunTest("SupabaseSyncConfig: padrão desativado, HTTPS obrigatório e bloqueio de chave privada", () =>
{
    var empty = SupabaseSyncConfig.FromEnvironment(_ => null);
    Assert(!empty.IsConfigured && !string.IsNullOrEmpty(empty.DisabledReason), "Sem env vars deve iniciar desativado.");

    var partial = SupabaseSyncConfig.TryCreate("https://teste.supabase.co", "", out _, out _);
    Assert(!partial, "Configuração parcial deve ser recusada.");

    var httpOnly = SupabaseSyncConfig.TryCreate("http://teste.supabase.co", "sb_publishable_fake", out _, out _);
    Assert(!httpOnly, "HTTP não criptografado deve ser recusado.");

    var userInfo = SupabaseSyncConfig.TryCreate("https://user:pass@teste.supabase.co", "sb_publishable_fake", out _, out _);
    Assert(!userInfo, "URL com credenciais embutidas deve ser recusada.");

    var secret = SupabaseSyncConfig.TryCreate("https://teste.supabase.co", "sb_secret_ficticio_123", out _, out _);
    Assert(!secret, "Chave sb_secret_ deve ser recusada.");

    static string MakeFakeJwt(string role)
    {
        static string B64Url(string s) => Convert.ToBase64String(Encoding.UTF8.GetBytes(s)).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        return $"{B64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}")}.{B64Url($"{{\"role\":\"{role}\"}}")}.assinatura_ficticia";
    }

    var serviceRole = SupabaseSyncConfig.TryCreate("https://teste.supabase.co", MakeFakeJwt("service_role"), out _, out _);
    Assert(!serviceRole, "JWT service_role deve ser recusado.");

    var authRole = SupabaseSyncConfig.TryCreate("https://teste.supabase.co", MakeFakeJwt("authenticated"), out _, out _);
    Assert(!authRole, "JWT authenticated deve ser recusado como apikey.");

    var adminRole = SupabaseSyncConfig.TryCreate("https://teste.supabase.co", MakeFakeJwt("supabase_admin"), out _, out _);
    Assert(!adminRole, "JWT supabase_admin deve ser recusado.");

    var ctrlChar = SupabaseSyncConfig.TryCreate("https://teste.supabase.co", "sb_publishable_fake\r\nX-Inject: 1", out _, out _);
    Assert(!ctrlChar, "Chave com caractere de controle deve ser recusada.");

    var anonOk = SupabaseSyncConfig.TryCreate("https://teste.supabase.co/", MakeFakeJwt("anon"), out var cfg, out _);
    Assert(anonOk && cfg.IsConfigured && cfg.Url == "https://teste.supabase.co", "JWT anon em HTTPS deve ser aceito sem barra final.");

    var pubOk = SupabaseSyncConfig.FromEnvironment(name => name switch
    {
        SupabaseSyncConfig.UrlEnvVar => "https://piloto.supabase.co",
        SupabaseSyncConfig.KeyEnvVar => "sb_publishable_ficticio_xyz",
        _ => null,
    });
    Assert(pubOk.IsConfigured, "Chave sb_publishable_ em HTTPS deve ser aceita.");
    return Task.CompletedTask;
});

await RunTest("SyncQueueCodec: formato exato, limites, privacidade e rejeição de campos extras", () =>
{
    var a = new QueueOccurrence
    {
        OccurrenceId = "occ_local_1",
        RecordingId = "rec_SECRETO_1",
        SourceRefId = "win-local:rec_SECRETO_1",
        Title = "Faixa 10/10",
        Artist = "AC/DC",
        Album = "Disco Teste",
        DurationMs = 180_000,
    };
    var b = new QueueOccurrence
    {
        OccurrenceId = "occ_local_2",
        RecordingId = "rec_SECRETO_2",
        Title = "Outra Música",
        Artist = "",
        Album = "",
        DurationMs = 200_000,
    };
    var a2 = a.Clone();
    a2.OccurrenceId = "occ_local_3";

    var built = SyncQueueCodec.BuildFromQueue([a, b, a2], "Viagem", currentIndex: 2, positionMs: 5000, shuffle: true, repeat: "all");
    Assert(built.Items.Count == 3 && built.Items[0].Id != built.Items[2].Id, "Repetições A, B, A devem manter UUIDs distintos.");
    Assert(built.Repeat == 2, "repeat 'all' deve mapear para 2 (Media3).");
    Assert(SyncQueueCodec.RepeatToCode("one") == 1 && SyncQueueCodec.RepeatToCode("off") == 0, "Mapeamento de repeat incorreto.");

    var json = SyncQueueCodec.SerializeBody(built);
    Assert(!json.Contains("rec_SECRETO", StringComparison.Ordinal) && !json.Contains("sourceRefId", StringComparison.Ordinal), "Nunca deve vazar IDs internos ou origem.");
    var reparsed = SyncQueueCodec.ParseAndValidateBody(json);
    Assert(reparsed.Name == "Viagem" && reparsed.Current == 2 && reparsed.Items[0].Title == "Faixa 10/10", "Round-trip válido falhou.");

    void ExpectInvalid(Action act, string msg)
    {
        var threw = false;
        try { act(); } catch (SyncValidationException) { threw = true; }
        Assert(threw, msg);
    }

    var id1 = Guid.NewGuid().ToString("D");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0,\"extra\":1}}"),
        "Campo extra na raiz deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000,\"uri\":\"file:///a.mp3\"}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0}}"),
        "Campo extra no item deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}},{{\"id\":\"{id1}\",\"title\":\"B\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0}}"),
        "UUID duplicado deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"contato@exemplo.com\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0}}"),
        "E-mail nos metadados deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"C:\\\\Users\\\\musica.mp3\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0}}"),
        "Caminho Windows nos metadados deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"https://evil.test/a.mp3\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0}}"),
        "URI nos metadados deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":604800001}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":0}}"),
        "durationMs acima do limite deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.ParseAndValidateBody(
        $"{{\"kind\":\"queue\",\"name\":\"Ok\",\"items\":[{{\"id\":\"{id1}\",\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}}],\"current\":0,\"positionMs\":0,\"shuffle\":false,\"repeat\":3}}"),
        "repeat inválido deveria falhar.");
    ExpectInvalid(() => SyncQueueCodec.BuildFromQueue(
        Enumerable.Range(0, 501).Select(i => new QueueOccurrence { OccurrenceId = Guid.NewGuid().ToString("D"), Title = $"T{i}", DurationMs = 1000 }).ToList(),
        "Grande", 0, 0, false, "off"),
        "Fila com 501 itens deveria falhar.");
    return Task.CompletedTask;
});

await RunTest("SyncStateCoordinator + SupabaseSyncClient: auth, PKCE, perfis, vínculo, cursor, reenvio p_op, conflito e isolamento", async () =>
{
    var controlTarget = Guid.NewGuid();
    var userA = Guid.NewGuid();
    var profile1 = Guid.NewGuid();
    var profile2 = Guid.NewGuid();
    var remoteDocId = Guid.NewGuid();
    var remoteItemId1 = Guid.NewGuid();
    var remoteItemId2 = Guid.NewGuid();
    var failNextPush503 = false;
    var forceConflictNextPush = false;
    var pullCallCount = 0;
    var pushRequests = new List<(string Body, string ApiKey, string Bearer)>();
    var lastRegisterBody = "";
    var logoutCalls = 0;
    var nonAdvancingPull = false;

    var handler = new FakeHttpHandler(async (req, ct) =>
    {
        var path = req.RequestUri!.AbsolutePath;
        var raw = req.Content is not null ? await req.Content.ReadAsStringAsync(ct) : "";
        var apiKey = req.Headers.TryGetValues("apikey", out var ak) ? ak.FirstOrDefault() ?? "" : "";
        var bearer = req.Headers.Authorization?.Parameter ?? "";

        HttpResponseMessage JsonResp(string json, HttpStatusCode status = HttpStatusCode.OK) =>
            new(status) { Content = new StringContent(json, Encoding.UTF8, "application/json") };

        Assert(req.RequestUri.Scheme == "https", "Requisição deve usar HTTPS.");
        Assert(apiKey == "sb_publishable_ficticio", "Cabeçalho apikey ausente ou incorreto.");

        if (path == "/auth/v1/token")
        {
            var query = req.RequestUri.Query;
            if (query.Contains("grant_type=password"))
            {
                return JsonResp($"{{\"access_token\":\"tok_mem_1\",\"refresh_token\":\"ref_1\",\"expires_in\":3600,\"user\":{{\"id\":\"{userA:D}\",\"email\":\"teste@ouvira.invalid\"}}}}");
            }
            if (query.Contains("grant_type=pkce"))
            {
                Assert(raw.Contains("code_verifier", StringComparison.Ordinal), "Troca PKCE deve enviar code_verifier.");
                return JsonResp($"{{\"access_token\":\"tok_pkce_1\",\"expires_in\":3600,\"user\":{{\"id\":\"{userA:D}\",\"email\":\"pkce@ouvira.invalid\"}}}}");
            }
        }
        if (path == "/auth/v1/logout")
        {
            Assert(req.RequestUri.Query == "?scope=local", "Sair deste aparelho deve preservar outras sessões.");
            logoutCalls++;
            return JsonResp("{}");
        }
        if (path == "/rest/v1/rpc/ouvira_profiles")
        {
            Assert(bearer is "tok_mem_1" or "tok_pkce_1", "Bearer obrigatório em RPC.");
            return JsonResp($"{{\"profiles\":[{{\"id\":\"{profile1:D}\",\"name\":\"Principal\"}},{{\"id\":\"{profile2:D}\",\"name\":\"Viagens\"}}]}}");
        }
        if (path == "/rest/v1/rpc/ouvira_register")
        {
            lastRegisterBody = raw;
            using var doc = JsonDocument.Parse(raw);
            var dev = doc.RootElement.GetProperty("p_device").GetString()!;
            var name = doc.RootElement.GetProperty("p_name").GetString()!;
            var prof = doc.RootElement.GetProperty("p_profile").ValueKind == JsonValueKind.Null
                ? profile1.ToString("D")
                : doc.RootElement.GetProperty("p_profile").GetString()!;
            return JsonResp($"{{\"profile\":{{\"id\":\"{prof}\",\"name\":\"{name}\"}},\"device\":\"{dev}\"}}");
        }
        if (path == "/rest/v1/rpc/ouvira_connect_devices")
            return JsonResp(JsonSerializer.Serialize(new { devices = new[] {
                new { id = controlTarget, online = true, revoked = false, acceptCommands = true } } }));
        if (path == "/rest/v1/rpc/ouvira_connect_send")
        {
            using var sent = JsonDocument.Parse(raw);
            var row = sent.RootElement;
            Assert(row.GetProperty("p_target").GetGuid() == controlTarget && row.GetProperty("p_ttl_sec").GetInt32() == 15, "Destino ou prazo inválido.");
            return JsonResp(JsonSerializer.Serialize(new { command = new { id = row.GetProperty("p_command").GetGuid(),
                sender = row.GetProperty("p_device").GetGuid(), target = controlTarget, type = "next", status = "executed" } }));
        }
        if (path == "/rest/v1/rpc/ouvira_devices")
        {
            using var doc = JsonDocument.Parse(raw);
            var prof = doc.RootElement.GetProperty("p_profile").GetString();
            return JsonResp($"{{\"devices\":[{{\"id\":\"{Guid.NewGuid():D}\",\"label\":\"Windows\",\"revoked\":false}}]}}");
        }
        if (path == "/rest/v1/rpc/ouvira_revoke")
        {
            return JsonResp("{\"revoked\":true}");
        }
        if (path == "/rest/v1/rpc/ouvira_pull")
        {
            pullCallCount++;
            if (nonAdvancingPull)
            {
                return JsonResp("{\"cursor\":0,\"more\":true,\"documents\":[]}");
            }
            using var doc = JsonDocument.Parse(raw);
            var after = doc.RootElement.GetProperty("p_after").GetInt64();
            if (after == 0)
            {
                return JsonResp($"{{\"cursor\":1,\"more\":true,\"documents\":[{{\"id\":\"{remoteDocId:D}\",\"version\":1,\"seq\":1,\"deleted\":false,\"body\":{{\"kind\":\"queue\",\"name\":\"Remota 1\",\"items\":[{{\"id\":\"{remoteItemId1:D}\",\"title\":\"Sol\",\"artist\":\"Lina\",\"album\":\"Mar\",\"durationMs\":10000}}],\"current\":0,\"positionMs\":1000,\"shuffle\":false,\"repeat\":0}}}}]}}");
            }
            return JsonResp($"{{\"cursor\":2,\"more\":false,\"documents\":[{{\"id\":\"{remoteDocId:D}\",\"version\":2,\"seq\":2,\"deleted\":false,\"body\":{{\"kind\":\"queue\",\"name\":\"Remota 2\",\"items\":[{{\"id\":\"{remoteItemId2:D}\",\"title\":\"Sol\",\"artist\":\"Lina\",\"album\":\"Mar\",\"durationMs\":10000}}],\"current\":0,\"positionMs\":2000,\"shuffle\":false,\"repeat\":1}}}}]}}");
        }
        if (path == "/rest/v1/rpc/ouvira_push")
        {
            pushRequests.Add((raw, apiKey, bearer));
            if (failNextPush503)
            {
                failNextPush503 = false;
                return JsonResp("{\"message\":\"indisponível\"}", HttpStatusCode.ServiceUnavailable);
            }
            using var reqDoc = JsonDocument.Parse(raw);
            var id = reqDoc.RootElement.GetProperty("p_id").GetString()!;
            var baseVer = reqDoc.RootElement.GetProperty("p_base").GetInt64();
            var deleted = reqDoc.RootElement.GetProperty("p_deleted").GetBoolean();
            var bodyEl = reqDoc.RootElement.GetProperty("p_body");
            if (forceConflictNextPush)
            {
                forceConflictNextPush = false;
                return JsonResp($"{{\"status\":\"conflict\",\"document\":null}}");
            }
            if (deleted)
            {
                Assert(bodyEl.ValueKind == JsonValueKind.Null, "Tombstone precisa enviar p_body: null.");
                return JsonResp($"{{\"status\":\"applied\",\"document\":{{\"id\":\"{id}\",\"version\":{baseVer + 1},\"seq\":99,\"deleted\":true,\"body\":null}}}}");
            }
            return JsonResp($"{{\"status\":\"applied\",\"document\":{{\"id\":\"{id}\",\"version\":{baseVer + 1},\"seq\":98,\"deleted\":false,\"body\":{bodyEl.GetRawText()}}}}}");
        }

        return JsonResp("{\"message\":\"rota desconhecida\"}", HttpStatusCode.NotFound);
    });

    Assert(SupabaseSyncConfig.TryCreate("https://piloto.supabase.co", "sb_publishable_ficticio", out var cfg, out _), "Config de teste inválida.");
    using var http = new HttpClient(handler);
    var client = new SupabaseSyncClient(cfg, http);
    var coord = new SyncStateCoordinator(client);

    // PKCE: Apple oculta / recusada, Google e Microsoft permitidos
    var appleRejected = false;
    try { coord.BeginPkceSignIn("apple", "ouvira://auth/callback"); } catch (SyncValidationException) { appleRejected = true; }
    Assert(appleRejected, "Provedor Apple deve ser recusado.");
    var pkceReq = coord.BeginPkceSignIn("azure", "ouvira://auth/callback");
    Assert(pkceReq.AuthorizationUrl.Contains("provider=azure") && pkceReq.AuthorizationUrl.Contains("code_challenge_method=s256"), "URL PKCE azure inválida.");
    var pkceSession = await coord.CompletePkceSignInAsync("codigo_ficticio", pkceReq.State);
    Assert(pkceSession.Provider == "azure", "Sessão PKCE deveria estar ativa.");

    // E-mail e senha + isolamento de sessão
    var emailSession = await coord.SignInWithPasswordAsync("teste@ouvira.invalid", "senha_ficticia");
    Assert(coord.IsSignedIn && emailSession.Provider == "email", "Login por e-mail falhou.");
    var checkpointJson = JsonSerializer.Serialize(new PlayerQueueEngine().ExportCheckpoint(0.8, "escuro", "Ouvira Windows", [], []), ConnectJson.Options);
    Assert(!checkpointJson.Contains("tok_mem_1") && !checkpointJson.Contains("teste@ouvira.invalid") && !checkpointJson.Contains("piloto.supabase.co"), "Checkpoint nunca deve persistir sessão/credenciais.");

    var profiles = await coord.LoadProfilesAsync();
    Assert(profiles.Count == 2, "Deveria carregar 2 perfis pessoais.");

    // Criar perfil (p_profile: null explícito) e vincular
    var reg = await coord.RegisterNewDeviceLinkAsync("Principal", existingProfileId: null, "Windows");
    Assert(lastRegisterBody.Contains("\"p_profile\":null", StringComparison.Ordinal), "ouvira_register deve enviar p_profile: null ao criar perfil.");
    Assert(coord.DeviceId == reg.DeviceId, "DeviceId deveria estar vinculado.");

    Assert(await coord.ControlAsync(controlTarget, "next") == "executed", "Faltou confirmação.");
    foreach (var target in new[] { reg.DeviceId, Guid.NewGuid() })
    {
        var refused = false;
        try { await coord.ControlAsync(target, "next"); } catch (SyncValidationException) { refused = true; }
        Assert(refused, "Não controlar este Windows ou dispositivo sem presença.");
    }
    // Pull paginado (more: true -> more: false)
    var pulled = await coord.PullAllAsync();
    Assert(pullCallCount == 2 && coord.Cursor == 2 && pulled.Count == 2, "Pull deveria paginar até more=false.");
    var docV2 = coord.GetRemoteDocument(remoteDocId);
    Assert(docV2 is not null && docV2.Version == 2 && docV2.Body!.Name == "Remota 2", "Última versão do pull incorreta.");

    // Push com falha transitória 503 -> reenvio com o MESMO p_op e payload!
    var queueToPush = SyncQueueCodec.BuildFromQueue(
        [new QueueOccurrence { OccurrenceId = Guid.NewGuid().ToString("D"), Title = "Sol", Artist = "Lina", Album = "Mar", DurationMs = 10_000 }],
        "Envio Teste", 0, 0, false, "off");

    failNextPush503 = true;
    var failed503 = false;
    try { await coord.PushQueueAsync(queueToPush, docId: null, baseVersion: 0); } catch (SyncTransportException ex) when (ex.IsTransient) { failed503 = true; }
    Assert(failed503 && coord.PendingPush is not null, "Erro 503 deve manter PendingPush para reenvio.");
    var savedOpId = coord.PendingPush!.OpId;

    // Rejeitar reuso do mesmo p_op com conteúdo diferente
    var modifiedQueue = SyncQueueCodec.BuildFromQueue(
        [new QueueOccurrence { OccurrenceId = Guid.NewGuid().ToString("D"), Title = "Outro", Artist = "Lina", Album = "Mar", DurationMs = 10_000 }],
        "Envio Diferente", 0, 0, false, "off");
    var reusedRejected = false;
    try { await coord.PushQueueAsync(modifiedQueue, coord.PendingPush.DocId, 0, explicitOpId: savedOpId); } catch (SyncValidationException) { reusedRejected = true; }
    Assert(reusedRejected, "Reuso do mesmo p_op com conteúdo diferente deveria ser recusado.");

    var retryRes = await coord.RetryPendingPushAsync();
    Assert(retryRes.Status == "applied" && coord.PendingPush is null, "Reenvio pendente deveria concluir.");
    Assert(pushRequests.Count == 2 && pushRequests[0].Body == pushRequests[1].Body, "Reenvio deve mandar exatamente o mesmo p_op e corpo JSON.");
    Assert(coord.Cursor == 2, "Regra do contrato: push NUNCA deve adiantar o cursor de pull!");

    // Conflito não substitui cópia local
    forceConflictNextPush = true;
    var conflictRes = await coord.PushQueueAsync(queueToPush, docId: remoteDocId, baseVersion: 1);
    Assert(conflictRes.Status == "conflict" && coord.ActiveConflict is not null, "Conflito deveria ser registrado em ActiveConflict.");
    Assert(coord.GetRemoteDocument(remoteDocId)!.Version == 2, "Conflito não deve sobrescrever o documento conhecido.");

    // Tombstone envia p_body: null
    var tombRes = await coord.PushTombstoneAsync(retryRes.Document!.Id, retryRes.Document.Version);
    Assert(tombRes.Status == "applied" && coord.GetRemoteDocument(retryRes.Document.Id) is null, "Tombstone deve remover documento ativo remoto.");

    // Trocar de perfil isola cursor, docs, pendências, conflitos e dispositivo
    coord.SelectProfile(profiles[1]);
    Assert(coord.Cursor == 0 && coord.RemoteDocuments.Count == 0 && coord.DeviceId is null && coord.ActiveConflict is null, "Troca de perfil deve isolar todo o estado remoto.");

    // Revogação limpa vínculo local
    var reg2 = await coord.RegisterNewDeviceLinkAsync(profiles[1].Name, profiles[1].Id, "Windows");
    var revoked = await coord.RevokeDeviceAsync(reg2.DeviceId);
    Assert(revoked && coord.DeviceId is null, "Revogação do próprio dispositivo deve limpar DeviceId local.");

    // Pull com cursor que não avança interrompe com erro em vez de loop infinito
    var reg3 = await coord.RegisterNewDeviceLinkAsync(profiles[1].Name, profiles[1].Id, "Windows");
    Assert(reg3.DeviceId != reg2.DeviceId, "Novo vínculo deve gerar um UUID novo.");
    nonAdvancingPull = true;
    var stuckThrew = false;
    try { await coord.PullAllAsync(); } catch (SyncValidationException) { stuckThrew = true; }
    Assert(stuckThrew, "Pull com more=true e cursor estagnado deve falhar.");

    // Logout limpa tudo da memória
    await coord.SignOutAsync();
    Assert(!coord.IsSignedIn && coord.Profiles.Count == 0 && coord.SelectedProfile is null && coord.DeviceId is null && logoutCalls == 1, "Logout deve limpar sessão e chamar /auth/v1/logout.");
});

await RunTest("GoTrue v2 (0.2.3): diagnóstico /auth/v1/settings, provedores confirmados, redirect, timeout, anon JWT e refresh", async () =>
{
    static string MakeAnonJwt()
    {
        static string B64Url(string s) => Convert.ToBase64String(Encoding.UTF8.GetBytes(s)).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        return $"{B64Url("{\"alg\":\"HS256\",\"typ\":\"JWT\"}")}.{B64Url("{\"iss\":\"supabase\",\"ref\":\"piloto\",\"role\":\"anon\",\"iat\":1700000000,\"exp\":2000000000}")}.assinatura_ficticia";
    }

    var anonJwt = MakeAnonJwt();
    var now = new DateTimeOffset(2026, 12, 28, 16, 0, 0, TimeSpan.Zero);
    var userId = Guid.NewGuid();
    var profileId = Guid.NewGuid();
    var settingsMode = "google_only";
    var refreshMode = "ok";
    var forceRpc401Once = false;
    var refreshCalls = 0;

    var handler = new FakeHttpHandler(async (req, ct) =>
    {
        var path = req.RequestUri!.AbsolutePath;
        var apiKey = req.Headers.TryGetValues("apikey", out var ak) ? ak.FirstOrDefault() ?? "" : "";
        Assert(req.RequestUri.Scheme == "https", "Requisição deve usar HTTPS.");
        Assert(apiKey == anonJwt, "apikey deve enviar a chave pública anon JWT.");

        HttpResponseMessage JsonResp(string json, HttpStatusCode status = HttpStatusCode.OK) =>
            new(status) { Content = new StringContent(json, Encoding.UTF8, "application/json") };

        if (path == "/auth/v1/settings")
        {
            Assert(req.Method == HttpMethod.Get, "Diagnóstico deve usar GET.");
            Assert(req.Headers.Authorization is null, "/auth/v1/settings não deve enviar Authorization.");

            return settingsMode switch
            {
                "google_only" => JsonResp("{\"external\":{\"email\":true,\"google\":true,\"azure\":false,\"apple\":true},\"disable_signup\":true,\"mailer_autoconfirm\":false}"),
                "azure_strict_false" => JsonResp("{\"external\":{\"email\":true,\"google\":\"true\",\"azure\":true},\"disable_signup\":false}"),
                "redirect" => new HttpResponseMessage(HttpStatusCode.Found)
                {
                    Headers = { Location = new Uri("https://evil.test/steal?token=segredo") },
                },
                "slow" => await Task.Delay(TimeSpan.FromSeconds(5), ct).ContinueWith(_ => JsonResp("{}"), ct),
                "html" => new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StringContent("<html><body>erro interno segredo_html</body></html>", Encoding.UTF8, "text/html"),
                },
                _ => JsonResp("{\"error_code\":\"invalid_api_key\",\"msg\":\"segredo_key_interna\"}", HttpStatusCode.Unauthorized),
            };
        }

        if (path == "/auth/v1/token")
        {
            var q = req.RequestUri.Query;
            var raw = req.Content is not null ? await req.Content.ReadAsStringAsync(ct) : "";
            if (q.Contains("grant_type=password"))
            {
                if (raw.Contains("wrong@ouvira.invalid"))
                {
                    return JsonResp("{\"code\":400,\"error_code\":\"invalid_credentials\",\"msg\":\"Invalid login credentials for wrong@ouvira.invalid\"}", HttpStatusCode.BadRequest);
                }
                if (raw.Contains("unconfirmed@ouvira.invalid"))
                {
                    return JsonResp("{\"code\":400,\"error_code\":\"email_not_confirmed\",\"msg\":\"Email not confirmed\"}", HttpStatusCode.BadRequest);
                }
                if (raw.Contains("leak@ouvira.invalid"))
                {
                    return JsonResp("{\"code\":500,\"error_code\":\"unexpected\",\"msg\":\"token=segredo123 internal-db-host\"}", HttpStatusCode.InternalServerError);
                }
                if (raw.Contains("badtype@ouvira.invalid"))
                {
                    return JsonResp($"{{\"access_token\":\"tok_1\",\"token_type\":\"mac\",\"expires_in\":3600,\"user\":{{\"id\":\"{userId:D}\"}}}}");
                }
                if (raw.Contains("expunix@ouvira.invalid"))
                {
                    var unix = now.AddSeconds(120).ToUnixTimeSeconds();
                    return JsonResp($"{{\"access_token\":\"tok_unix\",\"token_type\":\"bearer\",\"expires_at\":{unix},\"user\":{{\"id\":\"{userId:D}\",\"email\":null}}}}");
                }
                return JsonResp($"{{\"access_token\":\"tok_v2_1\",\"token_type\":\"bearer\",\"expires_in\":60,\"expires_at\":{now.AddSeconds(60).ToUnixTimeSeconds()},\"refresh_token\":\"ref_v2_1\",\"user\":{{\"id\":\"{userId:D}\",\"aud\":\"authenticated\",\"role\":\"authenticated\",\"email\":\"convidado@ouvira.invalid\",\"app_metadata\":{{\"provider\":\"email\"}}}}}}");
            }
            if (q.Contains("grant_type=refresh_token"))
            {
                refreshCalls++;
                Assert(req.Headers.Authorization is null, "refresh_token não deve enviar Authorization antigo.");
                Assert(raw.Contains("ref_v2_1", StringComparison.Ordinal) || raw.Contains("ref_v2_2", StringComparison.Ordinal), "refresh_token deve enviar token atual.");
                if (refreshMode == "expired")
                {
                    return JsonResp("{\"code\":400,\"error_code\":\"refresh_token_already_used\",\"msg\":\"Invalid Refresh Token\"}", HttpStatusCode.BadRequest);
                }
                return JsonResp($"{{\"access_token\":\"tok_v2_2\",\"token_type\":\"bearer\",\"expires_in\":3600,\"refresh_token\":\"ref_v2_2\",\"user\":{{\"id\":\"{userId:D}\",\"email\":\"convidado@ouvira.invalid\"}}}}");
            }
        }

        if (path == "/rest/v1/rpc/ouvira_profiles")
        {
            if (forceRpc401Once)
            {
                forceRpc401Once = false;
                return JsonResp("{\"code\":\"PGRST301\",\"message\":\"JWT expired\"}", HttpStatusCode.Unauthorized);
            }
            var bearer = req.Headers.Authorization?.Parameter ?? "";
            Assert(bearer is "tok_v2_1" or "tok_v2_2", "RPC deve enviar Bearer atualizado.");
            return JsonResp($"{{\"profiles\":[{{\"id\":\"{profileId:D}\",\"name\":\"Casa\"}}]}}");
        }

        return JsonResp("{\"code\":\"42501\",\"message\":\"permission denied for table ouvira.secret\"}", HttpStatusCode.Forbidden);
    });

    Assert(SupabaseSyncConfig.TryCreate("https://piloto.supabase.co", anonJwt, out var cfg, out _), "Config com anon JWT inválida.");
    using var http = SupabaseSyncClient.CreateHttpClient();
    Assert(http.Timeout == SupabaseSyncClient.DefaultTimeout, "Factory deve aplicar timeout padrão.");
    using var fakeHttp = new HttpClient(handler);
    var client = new SupabaseSyncClient(cfg, fakeHttp, () => now);
    var coord = new SyncStateCoordinator(client, () => now);

    // Sem diagnóstico, nenhum provedor externo é confirmado
    Assert(!coord.IsGoogleConfirmed && !coord.IsAzureConfirmed, "Sem diagnóstico, Google e Microsoft devem permanecer ocultos.");
    var unconfirmedBlocked = false;
    try { coord.BeginPkceSignIn("google", "http://127.0.0.1:47822/auth/callback", requireServerConfirmation: true); }
    catch (SyncValidationException) { unconfirmedBlocked = true; }
    Assert(unconfirmedBlocked, "PKCE não pode iniciar sem confirmação do servidor.");

    // Diagnóstico confirma apenas Google (Apple sempre ignorada) e modo privado por convite
    var s1 = await coord.CheckAuthSettingsAsync();
    Assert(s1.EmailEnabled && s1.GoogleEnabled && !s1.AzureEnabled && s1.DisableSignup == true, "Parse de /auth/v1/settings incorreto.");
    Assert(coord.IsGoogleConfirmed && !coord.IsAzureConfirmed && !coord.IsProviderConfirmed("apple"), "Flags de provedor incorretas.");
    Assert(s1.FormatSummary().Contains("modo privado por convite", StringComparison.OrdinalIgnoreCase), "Resumo deve informar modo por convite.");
    Assert(!s1.FormatSummary().Contains(anonJwt, StringComparison.Ordinal), "Resumo nunca deve expor apikey.");

    // String "true" não pode ser aceita como confirmação de Google; Microsoft true é aceito
    settingsMode = "azure_strict_false";
    var s2 = await coord.CheckAuthSettingsAsync();
    Assert(!s2.GoogleEnabled && s2.AzureEnabled && s2.DisableSignup == false, "Somente booleano true pode confirmar provedor.");

    // Redirecionamento 302 é bloqueado sem vazar Location
    settingsMode = "redirect";
    string? redirectMsg = null;
    try { await coord.CheckAuthSettingsAsync(); } catch (SyncTransportException ex) { redirectMsg = ex.Message; }
    Assert(redirectMsg is not null && redirectMsg.Contains("Redirecionamento", StringComparison.Ordinal) && !redirectMsg.Contains("evil.test", StringComparison.OrdinalIgnoreCase), "Redirect deve ser bloqueado sem vazar Location.");
    Assert(!coord.IsGoogleConfirmed && !coord.IsAzureConfirmed, "Falha no diagnóstico deve limpar confirmação anterior.");

    // Timeout explícito em /auth/v1/settings
    settingsMode = "slow";
    var timedOut = false;
    try { await coord.CheckAuthSettingsAsync(timeout: TimeSpan.FromMilliseconds(60)); }
    catch (SyncTransportException ex) when (ex.IsTransient) { timedOut = true; }
    Assert(timedOut, "Timeout em /auth/v1/settings deve gerar SyncTransportException transitória.");

    // Resposta HTML não vaza corpo bruto
    settingsMode = "html";
    string? htmlErr = null;
    try { await coord.CheckAuthSettingsAsync(); } catch (SyncValidationException ex) { htmlErr = ex.Message; }
    Assert(htmlErr is not null && !htmlErr.Contains("segredo_html", StringComparison.Ordinal), "HTML inválido não deve vazar conteúdo bruto.");

    // Mensagens seguras GoTrue v2 (sem vazar e-mail ou segredos do servidor)
    async Task<string> ExpectAuthError(string email)
    {
        try { await coord.SignInWithPasswordAsync(email, "senha_ficticia"); }
        catch (Exception ex) { return ex.Message; }
        throw new InvalidOperationException($"Era esperado erro para {email}.");
    }
    var errCred = await ExpectAuthError("wrong@ouvira.invalid");
    Assert(errCred == "E-mail ou senha inválidos." && !errCred.Contains("wrong@ouvira", StringComparison.Ordinal), "Erro invalid_credentials sanitizado.");
    var errConf = await ExpectAuthError("unconfirmed@ouvira.invalid");
    Assert(errConf.Contains("não confirmado", StringComparison.OrdinalIgnoreCase), "Erro email_not_confirmed sanitizado.");
    var errLeak = await ExpectAuthError("leak@ouvira.invalid");
    Assert(!errLeak.Contains("segredo123", StringComparison.Ordinal) && !errLeak.Contains("internal-db", StringComparison.Ordinal), "Erro desconhecido não pode vazar texto bruto.");
    var errType = await ExpectAuthError("badtype@ouvira.invalid");
    Assert(errType.Contains("incompatível", StringComparison.OrdinalIgnoreCase), "token_type inválido deve ser rejeitado.");

    // Compatibilidade expires_at (Unix) sem expires_in e e-mail nulo
    var unixSession = await coord.SignInWithPasswordAsync("expunix@ouvira.invalid", "senha_ficticia");
    Assert(unixSession.ExpiresAtUtc == now.AddSeconds(120), "Deve aceitar expires_at Unix quando expires_in ausente.");

    // Login GoTrue v2 completo + refresh proativo por expiração + retry 401
    var session = await coord.SignInWithPasswordAsync("convidado@ouvira.invalid", "senha_ficticia");
    Assert(session.AccessToken == "tok_v2_1" && session.RefreshToken == "ref_v2_1", "Sessão GoTrue v2 incorreta.");
    now = now.AddSeconds(61);
    var profiles = await coord.LoadProfilesAsync();
    Assert(refreshCalls == 1 && coord.Session!.AccessToken == "tok_v2_2" && profiles.Count == 1, "Refresh automático falhou.");

    // Retry automático em 401 (PGRST301) com refresh_token
    forceRpc401Once = true;
    await coord.LoadProfilesAsync();
    Assert(refreshCalls == 2, "401 com refresh_token deveria renovar e repetir uma vez.");

    // Refresh recusado limpa sessão da memória
    refreshMode = "expired";
    now = now.AddSeconds(4000);
    var expiredCleared = false;
    try { await coord.LoadProfilesAsync(); } catch (SyncValidationException) { expiredCleared = true; }
    Assert(expiredCleared && !coord.IsSignedIn, "Refresh expirado deve encerrar sessão local com segurança.");
});

await RunTest("PlayerQueueEngine.ApplySyncedQueue: exige confirmação e nunca sobrescreve indisponíveis ou ambíguas", () =>
{
    var q = new PlayerQueueEngine();
    var localA = new LocalTrack { RecordingId = "rec_a", Title = "Canção do Sol", Artist = "Lina Prado", Album = "Mar", DurationMs = 120_000, Available = true };
    var localB = new LocalTrack { RecordingId = "rec_b", Title = "Vento Norte", Artist = "Caio Luz", Album = "Estrada", DurationMs = 150_000, Available = true };
    var currentOriginal = new LocalTrack { RecordingId = "rec_cur", Title = "Atual Local", Artist = "Eu", Album = "Casa", DurationMs = 90_000, Available = true };
    q.SetQueue([currentOriginal], 0);
    q.PositionMs = 12_345;

    var completeDoc = new SyncQueueDocument(
        "queue",
        "Viagem",
        [
            new SyncQueueItem(Guid.NewGuid(), "Cancao do Sol", "Lina Prado", "Mar", 120_000),
            new SyncQueueItem(Guid.NewGuid(), "Vento Norte", "Caio Luz", "Estrada", 150_000),
            new SyncQueueItem(Guid.NewGuid(), "Canção do Sol", "Lina Prado", "Mar", 120_000),
        ],
        Current: 2,
        PositionMs: 40_000,
        Shuffle: true,
        Repeat: 2);

    var unconfirmed = q.ApplySyncedQueue(completeDoc, [localA, localB], confirmed: false);
    Assert(!unconfirmed.Applied && q.Queue.Count == 1 && q.Queue[0].RecordingId == "rec_cur", "Sem confirmação não pode substituir a fila atual.");

    var partialDoc = completeDoc with
    {
        Items = [.. completeDoc.Items, new SyncQueueItem(Guid.NewGuid(), "Inexistente", "Outro", "X", 100_000)],
    };
    var blocked = q.ApplySyncedQueue(partialDoc, [localA, localB], confirmed: true);
    Assert(!blocked.Applied && blocked.Preview.UnavailableCount == 1 && q.Queue[0].RecordingId == "rec_cur", "Com item indisponível não pode sobrescrever a fila atual.");

    var localDup = new LocalTrack { RecordingId = "rec_a_dup", Title = "Canção do Sol", Artist = "Lina Prado", Album = "Mar", DurationMs = 120_000, Available = true };
    var ambiguous = q.ApplySyncedQueue(completeDoc, [localA, localDup, localB], confirmed: true);
    Assert(!ambiguous.Applied && ambiguous.Preview.AmbiguousCount > 0 && q.Queue[0].RecordingId == "rec_cur", "Com ambiguidade não pode sobrescrever a fila atual.");

    var applied = q.ApplySyncedQueue(completeDoc, [localA, localB], confirmed: true, saveCurrentLabel: "Backup antes do sync");
    Assert(applied.Applied && q.Queue.Count == 3 && q.CurrentIndex == 2 && q.PositionMs == 40_000 && q.Shuffle && q.Repeat == "all", "Restauração confirmada e completa deveria aplicar todos os campos.");
    Assert(q.SavedSessions.Count == 1 && q.SavedSessions[0].Queue[0].RecordingId == "rec_cur", "Fila anterior deve ser preservada como snapshot.");
    return Task.CompletedTask;
});

// ===== Testes 0.2.4 (docs/contrato-0.2.4.md) =====
await RunTest("ShareBodyCodec (0.2.4): formato exato, repetições A-B-A, 256 KiB e privacidade 004", () =>
{
    var a = new QueueOccurrence { OccurrenceId = "occ_1", RecordingId = "rec_priv_1", SourceRefId = "win-onedrive:1", Title = "Faixa 10/10", Artist = "AC/DC", Album = "Disco", DurationMs = 150_000 };
    var b = new QueueOccurrence { OccurrenceId = "occ_2", RecordingId = "rec_priv_2", Title = "Instrumental", Artist = "", Album = "", DurationMs = 90_000 };
    var a2 = a.Clone();
    a2.OccurrenceId = "occ_3";

    var body = ShareBodyCodec.BuildFromQueue([a, b, a2]);
    Assert(body.Items.Count == 3 && body.Items[0].Title == "Faixa 10/10" && body.Items[2].Title == "Faixa 10/10", "Ordem e repetições A, B, A devem ser preservadas.");

    var json = ShareBodyCodec.SerializeBody(body);
    Assert(json == "{\"items\":[{\"title\":\"Faixa 10/10\",\"artist\":\"AC/DC\",\"album\":\"Disco\",\"durationMs\":150000},{\"title\":\"Instrumental\",\"artist\":\"\",\"album\":\"\",\"durationMs\":90000},{\"title\":\"Faixa 10/10\",\"artist\":\"AC/DC\",\"album\":\"Disco\",\"durationMs\":150000}]}",
        "JSON serializado deve corresponder exatamente ao contrato 0.2.4.");
    Assert(!json.Contains("rec_priv", StringComparison.Ordinal) && !json.Contains("sourceRefId", StringComparison.Ordinal), "Nunca deve vazar IDs internos.");

    var parsed = ShareBodyCodec.ParseAndValidateBody(json);
    Assert(parsed.Items.Count == 3 && parsed.Items[1].Artist == "" && parsed.Items[1].Album == "", "Round-trip com artista/álbum vazios falhou.");

    void ExpectInvalid(Action act, string msg)
    {
        var threw = false;
        try { act(); } catch (SyncValidationException) { threw = true; }
        Assert(threw, msg);
    }

    ExpectInvalid(() => ShareBodyCodec.ValidateShareName(""), "Nome vazio deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ValidateShareName(new string('A', 65)), "Nome acima de 64 chars deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ValidateShareName("https://evil.test/lista"), "Nome com link deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}],\"extra\":1}"), "Campo extra na raiz deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000,\"url\":\"https://x.test/a\"}]}"), "Campo extra no item deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "Título vazio deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"a@b.com\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "E-mail deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"123e4567-e89b-12d3-a456-426614174000\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "UUID nos metadados deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"sb_secret_abc\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "Token nos metadados deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"C:\\\\Music\\\\a.mp3\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "Caminho Windows deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"192.168.0.10/share\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "IP deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"a/b/c\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "Caminho multi-barra deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"pasta/faixa.mp3\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1000}]}"), "Caminho com extensão de áudio deve falhar.");
    ExpectInvalid(() => ShareBodyCodec.ParseAndValidateBody("{\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":604800001}]}"), "durationMs acima do limite deve falhar.");

    // Limite de 500 itens e 256 KiB
    var fiveHundredOne = Enumerable.Range(0, 501).Select(i => new SharedSelectionItem($"T{i}", "", "", 1000)).ToList();
    ExpectInvalid(() => ShareBodyCodec.ValidateBody(new SharedSelectionBody(fiveHundredOne)), "501 itens deve falhar.");
    var huge = Enumerable.Range(0, 480).Select(i => new SharedSelectionItem(new string('T', 200), new string('A', 200), new string('L', 200), 1000)).ToList();
    ExpectInvalid(() => ShareBodyCodec.SerializeBody(new SharedSelectionBody(huge)), "Corpo acima de 256 KiB deve falhar.");
    return Task.CompletedTask;
});

await RunTest("Grupos e seleções (0.2.4): org_list, share_*, idempotência p_id, 42501/22023, isolamento e sem persistência", async () =>
{
    var userId = Guid.NewGuid();
    var profile1 = Guid.NewGuid();
    var profile2 = Guid.NewGuid();
    var group1 = Guid.NewGuid();
    var group2 = Guid.NewGuid();
    var shareRemote = Guid.NewGuid();
    var failNextPublish503 = false;
    var forceGet42501 = false;
    var forcePublish22023 = false;
    var forceWrongShareIdOnGet = false;
    var publishBodies = new List<string>();
    var getCallCount = 0;

    var handler = new FakeHttpHandler(async (req, ct) =>
    {
        var path = req.RequestUri!.AbsolutePath;
        var raw = req.Content is not null ? await req.Content.ReadAsStringAsync(ct) : "";
        HttpResponseMessage JsonResp(string json, HttpStatusCode status = HttpStatusCode.OK) =>
            new(status) { Content = new StringContent(json, Encoding.UTF8, "application/json") };

        if (path == "/auth/v1/token")
            return JsonResp($"{{\"access_token\":\"tok_share\",\"expires_in\":3600,\"user\":{{\"id\":\"{userId:D}\",\"email\":\"membro@ouvira.invalid\"}}}}");
        if (path == "/rest/v1/rpc/ouvira_profiles")
            return JsonResp($"{{\"profiles\":[{{\"id\":\"{profile1:D}\",\"name\":\"Casa\"}},{{\"id\":\"{profile2:D}\",\"name\":\"Trabalho\"}}]}}");
        if (path == "/rest/v1/rpc/ouvira_register")
        {
            using var d = JsonDocument.Parse(raw);
            var dev = d.RootElement.GetProperty("p_device").GetString();
            var prof = d.RootElement.GetProperty("p_profile").GetString();
            var name = d.RootElement.GetProperty("p_name").GetString();
            return JsonResp($"{{\"profile\":{{\"id\":\"{prof}\",\"name\":\"{name}\"}},\"device\":\"{dev}\"}}");
        }
        if (path == "/rest/v1/rpc/ouvira_org_list")
        {
            using var d = JsonDocument.Parse(raw);
            Assert(d.RootElement.TryGetProperty("p_profile", out _) && d.RootElement.TryGetProperty("p_device", out _), "org_list exige p_profile e p_device.");
            return JsonResp($"{{\"groups\":[{{\"id\":\"{group1:D}\",\"name\":\"Família\",\"parent\":null,\"role\":\"OWNER\",\"members\":4,\"extraField\":true}},{{\"id\":\"{group2:D}\",\"name\":\"Viagem\",\"parent\":\"{group1:D}\",\"role\":null,\"members\":2}}]}}");
        }
        if (path == "/rest/v1/rpc/ouvira_share_list")
        {
            using var d = JsonDocument.Parse(raw);
            Assert(d.RootElement.TryGetProperty("p_profile", out _) && d.RootElement.TryGetProperty("p_device", out _) && d.RootElement.TryGetProperty("p_group", out _), "share_list exige p_profile, p_device e p_group.");
            return JsonResp($"{{\"items\":[{{\"id\":\"{shareRemote:D}\",\"name\":\"Estrada\",\"count\":2,\"mine\":true,\"canRemove\":true,\"ignored\":123}}]}}");
        }
        if (path == "/rest/v1/rpc/ouvira_share_publish")
        {
            publishBodies.Add(raw);
            if (failNextPublish503)
            {
                failNextPublish503 = false;
                return JsonResp("{\"message\":\"temp\"}", HttpStatusCode.ServiceUnavailable);
            }
            if (forcePublish22023)
            {
                forcePublish22023 = false;
                return JsonResp("{\"code\":\"22023\",\"message\":\"invalid input\"}", HttpStatusCode.BadRequest);
            }
            using var d = JsonDocument.Parse(raw);
            Assert(d.RootElement.TryGetProperty("p_profile", out _) && d.RootElement.TryGetProperty("p_device", out _), "share_publish exige p_profile e p_device.");
            var sid = d.RootElement.GetProperty("p_id").GetString()!;
            var bodyEl = d.RootElement.GetProperty("p_body");
            _ = ShareBodyCodec.ParseAndValidateBody(bodyEl);
            return JsonResp($"{{\"id\":\"{sid}\",\"extra\":true}}");
        }
        if (path == "/rest/v1/rpc/ouvira_share_get")
        {
            getCallCount++;
            if (forceGet42501)
            {
                forceGet42501 = false;
                return JsonResp("{\"code\":\"42501\",\"message\":\"Sem permissão\"}", HttpStatusCode.Forbidden);
            }
            using var d = JsonDocument.Parse(raw);
            var reqId = d.RootElement.GetProperty("p_id").GetString()!;
            var respId = forceWrongShareIdOnGet ? Guid.NewGuid().ToString("D") : reqId;
            forceWrongShareIdOnGet = false;
            return JsonResp($"{{\"id\":\"{respId}\",\"name\":\"Estrada\",\"body\":{{\"items\":[{{\"title\":\"Sol\",\"artist\":\"Lina\",\"album\":\"Mar\",\"durationMs\":10000}},{{\"title\":\"Sol\",\"artist\":\"Lina\",\"album\":\"Mar\",\"durationMs\":10000}}]}},\"mine\":true,\"canRemove\":true,\"extra\":\"ok\"}}");
        }
        if (path == "/rest/v1/rpc/ouvira_share_remove")
        {
            using var d = JsonDocument.Parse(raw);
            Assert(d.RootElement.TryGetProperty("p_profile", out _) && d.RootElement.TryGetProperty("p_device", out _), "share_remove exige p_profile e p_device.");
            return JsonResp("{\"removed\":true,\"extra\":0}");
        }
        return JsonResp("{}", HttpStatusCode.NotFound);
    });

    Assert(SupabaseSyncConfig.TryCreate("https://piloto.supabase.co", "sb_publishable_ficticio", out var cfg, out _), "Config inválida.");
    using var http = new HttpClient(handler);
    var coord = new SyncStateCoordinator(new SupabaseSyncClient(cfg, http));

    await coord.SignInWithPasswordAsync("membro@ouvira.invalid", "senha");
    var profiles = await coord.LoadProfilesAsync();
    await coord.RegisterNewDeviceLinkAsync(profiles[0].Name, profiles[0].Id, "Windows");

    // org_list com campos extras ignorados e role nulo aceito
    var groups = await coord.LoadGroupsAsync();
    Assert(groups.Count == 2 && groups[1].Role is null && groups[1].ParentId == group1, "org_list falhou.");

    coord.SelectGroup(groups[0]);
    var shares = await coord.LoadSharesAsync();
    Assert(shares.Count == 1 && shares[0].Id == shareRemote && shares[0].CanRemove, "share_list falhou.");

    // Publicação com falha transitória 503 -> reenvio com MESMO p_id e payload
    var body = new SharedSelectionBody([new SharedSelectionItem("Sol", "Lina", "Mar", 10_000)]);
    failNextPublish503 = true;
    var saw503 = false;
    try { await coord.PublishQueueShareAsync("Minha Seleção", body); }
    catch (SyncTransportException ex) when (ex.IsTransient) { saw503 = true; }
    Assert(saw503 && coord.PendingSharePublish is not null, "503 deve manter PendingSharePublish.");
    var savedShareId = coord.PendingSharePublish!.ShareId;

    var reuseDenied = false;
    try { await coord.PublishQueueShareAsync("Outro Nome", body, explicitShareId: savedShareId); }
    catch (SyncValidationException) { reuseDenied = true; }
    Assert(reuseDenied, "Não pode reutilizar mesmo p_id com nome diferente.");

    var confirmedId = await coord.RetryPendingSharePublishAsync();
    Assert(confirmedId == savedShareId && coord.PendingSharePublish is null, "Reenvio idempotente deve confirmar mesmo p_id.");
    Assert(publishBodies.Count == 2 && publishBodies[0] == publishBodies[1], "Reenvio deve enviar exatamente o mesmo payload.");

    // Erro 22023 não mantém pendente
    forcePublish22023 = true;
    var saw22023 = false;
    try { await coord.PublishQueueShareAsync("Inválida", body); }
    catch (SyncTransportException ex) when (ex.StatusCode == 400 && ex.Message.Contains("22023")) { saw22023 = true; }
    Assert(saw22023 && coord.PendingSharePublish is null, "Erro 22023 deve limpar pendente e sanitizar mensagem.");

    // share_get válido + rejeição se ID retornado divergir + 42501 limpa ActiveShare
    var detail = await coord.GetShareAsync(shareRemote);
    Assert(detail.Id == shareRemote && detail.Body.Items.Count == 2 && coord.ActiveShare is not null, "share_get falhou.");

    forceWrongShareIdOnGet = true;
    var wrongIdThrew = false;
    try { await coord.GetShareAsync(shareRemote); } catch (SyncValidationException) { wrongIdThrew = true; }
    Assert(wrongIdThrew, "Divergência de p_id em share_get deve falhar.");

    forceGet42501 = true;
    var denied42501 = false;
    try { await coord.GetShareAsync(shareRemote); }
    catch (SyncTransportException ex) when (ex.StatusCode == 403 && ex.Message.Contains("42501")) { denied42501 = true; }
    Assert(denied42501 && coord.ActiveShare is null, "42501 em share_get deve limpar ActiveShare.");

    // share_remove
    Assert(await coord.RemoveShareAsync(shareRemote) && coord.Shares.Count == 0, "share_remove deve remover da lista em memória.");

    // Trocar de perfil isola completamente grupos e seleções
    coord.SelectProfile(profiles[1]);
    Assert(coord.Groups.Count == 0 && coord.SelectedGroup is null && coord.Shares.Count == 0 && coord.ActiveShare is null && coord.PendingSharePublish is null,
        "Troca de perfil deve limpar todo o estado de grupos.");

    // Checkpoint em disco nunca armazena metadados de grupos
    var cpJson = JsonSerializer.Serialize(new PlayerQueueEngine().ExportCheckpoint(0.8, "escuro", "Ouvira Windows", [], []), ConnectJson.Options);
    Assert(!cpJson.Contains("Família") && !cpJson.Contains("Estrada") && !cpJson.Contains(group1.ToString("D")), "Checkpoint nunca deve persistir metadados de grupos.");
    Assert(getCallCount == 3, "Esperado exatamente 3 chamadas share_get explícitas (zero em segundo plano).");
});

await RunTest("PlayerQueueEngine.ApplySharedSelection (0.2.4): prévia, bloqueios, autorização local e A-B-A", () =>
{
    var q = new PlayerQueueEngine();
    var cur = new LocalTrack { RecordingId = "rec_cur", Title = "Local Atual", Artist = "Eu", Album = "Casa", DurationMs = 60_000, Available = true };
    var a = new LocalTrack { RecordingId = "rec_a", Title = "Canção", Artist = "Lina", Album = "Mar", DurationMs = 120_000, Available = true, FilePath = @"C:\Music\cancao.wav" };
    var b = new LocalTrack { RecordingId = "rec_b", Title = "Vento", Artist = "Caio", Album = "Rua", DurationMs = 90_000, Available = true, FilePath = @"C:\Music\vento.wav" };
    var cloudOnly = new LocalTrack { RecordingId = "rec_c", Title = "Nuvem", Artist = "Ana", Album = "Céu", DurationMs = 80_000, Available = false, AvailabilityStatus = "cloud_only" };
    q.SetQueue([cur], 0);

    var sel = new SharedSelectionDetail(
        Guid.NewGuid(),
        "Seleção Grupo Secreto",
        new SharedSelectionBody([
            new SharedSelectionItem("Cancao", "Lina", "Mar", 120_000),
            new SharedSelectionItem("Vento", "Caio", "Rua", 90_000),
            new SharedSelectionItem("Canção", "Lina", "Mar", 120_000),
        ]),
        Mine: false,
        CanRemove: false);

    // Sem confirmação
    var unconf = q.ApplySharedSelection(sel, [a, b], confirmed: false);
    Assert(!unconf.Applied && q.Queue[0].RecordingId == "rec_cur", "Sem confirmação não pode substituir fila.");

    // Falta correspondência / somente na nuvem
    var withCloud = sel with { Body = new SharedSelectionBody([.. sel.Body.Items, new SharedSelectionItem("Nuvem", "Ana", "Céu", 80_000)]) };
    var cloudBlocked = q.ApplySharedSelection(withCloud, [a, b, cloudOnly], confirmed: true);
    Assert(!cloudBlocked.Applied && cloudBlocked.Preview.UnavailableCount == 1 && cloudBlocked.Preview.Items[^1].Detail.Contains("nuvem"),
        "Faixa somente na nuvem deve bloquear reprodução.");

    // Ambiguidade
    var dup = new LocalTrack { RecordingId = "rec_a2", Title = "Canção", Artist = "Lina", Album = "Mar", DurationMs = 120_000, Available = true };
    var amb = q.ApplySharedSelection(sel, [a, dup, b], confirmed: true);
    Assert(!amb.Applied && amb.Preview.AmbiguousCount > 0, "Ambiguidade deve bloquear reprodução.");

    // Falha de autorização local
    var unauth = q.ApplySharedSelection(sel, [a, b], confirmed: true, isAuthorizedLocal: t => t.RecordingId != "rec_b");
    Assert(!unauth.Applied && unauth.Preview.UnauthorizedCount == 1, "Faixa não autorizada localmente deve bloquear reprodução.");

    // Completa + autorizada + confirmada preserva A, B, A e não grava nome do grupo no snapshot
    var ok = q.ApplySharedSelection(sel, [a, b], confirmed: true, isAuthorizedLocal: t => t.Available, saveCurrentLabel: "Antes de reproduzir seleção");
    Assert(ok.Applied && q.Queue.Count == 3 && q.Queue[0].RecordingId == "rec_a" && q.Queue[2].RecordingId == "rec_a" && q.Queue[0].OccurrenceId != q.Queue[2].OccurrenceId,
        "Seleção confirmada deve preservar ordem e repetições A, B, A.");
    Assert(q.SavedSessions.Count == 1 && !q.SavedSessions[0].Label.Contains("Grupo Secreto"), "Snapshot local não deve gravar nome da seleção compartilhada.");
    return Task.CompletedTask;
});

await RunTest("SyncedFolderDetector e TrackSourceClassifier (0.2.4): OneDrive, Dropbox, Drive, NAS e cloud-only", () =>
{
    var existing = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
    {
        @"C:\Users\Demo\OneDrive",
        @"C:\Users\Demo\OneDrive - Trabalho",
        @"C:\Users\Demo\Dropbox",
        @"G:\Meu Drive",
    };
    var detector = new SyncedFolderDetector(
        getEnv: k => k switch
        {
            "USERPROFILE" => @"C:\Users\Demo",
            "OneDrive" => @"C:\Users\Demo\OneDrive",
            _ => null,
        },
        dirExists: p => existing.Contains(p),
        listSubDirs: p => p == @"C:\Users\Demo" ? [@"C:\Users\Demo\OneDrive - Trabalho"] : [],
        listDrives: () =>
        [
            new NetworkDriveSnapshot(@"G:\", "Google Drive", IsReady: true, IsNetwork: false),
            new NetworkDriveSnapshot(@"Z:\", "MusicaNAS", IsReady: true, IsNetwork: true),
            new NetworkDriveSnapshot(@"Y:\", "", IsReady: false, IsNetwork: true),
        ]);

    var found = detector.DetectCandidates();
    Assert(found.Count(c => c.Kind == StorageSourceKind.OneDrive && c.Available) == 2, "Deve detectar OneDrive pessoal e corporativo.");
    Assert(found.Any(c => c.Kind == StorageSourceKind.Dropbox && c.Available), "Deve detectar Dropbox.");
    Assert(found.Any(c => c.Kind == StorageSourceKind.GoogleDrive && c.Available && c.AccessNote.Contains("OAuth", StringComparison.OrdinalIgnoreCase)),
        "Deve detectar Google Drive (pasta) distinguindo do OAuth direto.");
    Assert(found.Any(c => c.Kind == StorageSourceKind.Nas && c.SuggestedPath == @"Z:\" && c.Available), "Deve detectar NAS acessível.");
    Assert(found.Any(c => c.Kind == StorageSourceKind.Nas && c.SuggestedPath == @"Y:\" && !c.Available), "Deve sinalizar unidade de rede desconectada.");

    Assert(TrackSourceClassifier.IsCloudOnly(FileAttributes.Offline), "Offline deve ser marcado como somente na nuvem.");
    Assert(TrackSourceClassifier.IsCloudOnly((FileAttributes)0x00400000), "RecallOnDataAccess deve ser marcado como somente na nuvem.");
    Assert(TrackSourceClassifier.IsCloudOnly((FileAttributes)0x00040000), "RecallOnOpen deve ser marcado como somente na nuvem.");
    Assert(!TrackSourceClassifier.IsCloudOnly(FileAttributes.Archive), "Archive normal não é cloud-only.");

    Assert(TrackSourceClassifier.InferSourceKind(@"\\nas01\musica\album") == StorageSourceKind.Nas, "UNC deve classificar como NAS.");
    Assert(TrackSourceClassifier.InferSourceKind(@"C:\Users\Demo\Dropbox\Som") == StorageSourceKind.Dropbox, "Dropbox deve ser classificado.");
    Assert(TrackSourceClassifier.InferSourceKind(@"G:\Meu Drive\Audio") == StorageSourceKind.GoogleDrive, "Drive deve ser classificado.");
    Assert(TrackSourceClassifier.InferSourceKind(@"C:\Music\Rock") == StorageSourceKind.Local, "Local deve ser classificado.");
    return Task.CompletedTask;
});

// ===== Testes 0.2.5 (Estatísticas / Replay local e privacidade) =====
await RunTest("ReplayEngine (0.2.5): opt-in obrigatório, tempo real sem seek/pausa e contagem de reprodução", () =>
{
    var now = new DateTimeOffset(2026, 12, 28, 12, 0, 0, TimeSpan.Zero);
    var engine = new ReplayEngine(() => now);
    var tracker = new ListeningTracker(engine, ReplayScope.GuestScopeKey);
    var track = new QueueOccurrence
    {
        RecordingId = "rec_01234567",
        Title = "Noite Clara",
        Artist = "Lina Prado",
        Album = "Maré",
        DurationMs = 180_000,
    };

    var wall = now.ToUnixTimeMilliseconds();

    // Opt-in desligado: nada é registrado
    tracker.BeginTrack(track, 0, isPlaying: true, wall, 180_000);
    for (var i = 1; i <= 40; i++)
    {
        Assert(tracker.Sample(i * 500, isPlaying: true, wall + i * 500) == 0, "Sem opt-in não deve creditar tempo.");
    }
    Assert(engine.GetEntryCount(ReplayScope.GuestScopeKey) == 0, "Sem opt-in não deve criar registros.");

    // Ativa opt-in: zera âncora e começa a medir do zero
    engine.SetOptIn(ReplayScope.GuestScopeKey, true);
    tracker.OnScopeOrOptInChanged();
    wall += 25_000;
    tracker.BeginTrack(track, 0, isPlaying: true, wall, 180_000);

    // 10 segundos de escuta real (20 ticks de 500 ms)
    for (var i = 1; i <= 20; i++)
    {
        tracker.Sample(i * 500, isPlaying: true, wall + i * 500);
    }
    wall += 10_000;

    // Seek explícito para frente (0:10 -> 2:30): 0 ms creditado
    tracker.OnSeek(150_000, wall);
    wall += 1_000;

    // Seek implícito sem OnSeek (2:30 -> 2:55 em 500 ms): 0 ms creditado
    Assert(tracker.Sample(175_000, isPlaying: true, wall + 500) == 0, "Salto grande de posição sem OnSeek deve ser ignorado.");
    wall += 500;

    // Pausa por 60 segundos: 0 ms creditado
    tracker.OnPause(175_000, wall);
    Assert(tracker.Sample(175_000, isPlaying: false, wall + 60_000) == 0, "Tempo em pausa não deve ser contado.");
    wall += 60_000;

    // Seek para trás (2:55 -> 0:20) após retomar
    tracker.OnPlay(track, 175_000, wall, 180_000);
    Assert(tracker.Sample(20_000, isPlaying: true, wall + 500) == 0, "Seek para trás não deve creditar tempo.");
    wall += 500;

    // Mais 6 segundos de escuta real (total 16s >= 15s -> conta 1 reprodução)
    for (var i = 1; i <= 12; i++)
    {
        tracker.Sample(20_000 + i * 500, isPlaying: true, wall + i * 500);
    }
    wall += 6_000;

    // Gap longo (suspensão do sistema de 30s): ignorado
    Assert(tracker.Sample(56_000, isPlaying: true, wall + 30_000) == 0, "Suspensão longa não deve inflar estatísticas.");

    var summary = engine.BuildSummary(ReplayScope.GuestScopeKey, ReplayPeriod.Last7Days);
    Assert(summary.TotalListenedMs == 16_000, $"Tempo real esperado 16000 ms, obtido {summary.TotalListenedMs} ms.");
    Assert(summary.TotalPlays == 1, $"Esperada 1 reprodução real, obtida {summary.TotalPlays}.");
    Assert(summary.TopTracks.Count == 1 && summary.TopTracks[0].Title == "Noite Clara", "Top faixa incorreta.");
    return Task.CompletedTask;
});

await RunTest("ReplayEngine (0.2.5): seek até o fim não conta reprodução", () =>
{
    var now = new DateTimeOffset(2026, 12, 28, 12, 0, 0, TimeSpan.Zero);
    var engine = new ReplayEngine(() => now);
    engine.SetOptIn(ReplayScope.GuestScopeKey, true);
    var tracker = new ListeningTracker(engine, ReplayScope.GuestScopeKey);
    var track = new QueueOccurrence { RecordingId = "rec_aabbccdd", Title = "Curta", Artist = "Duo", Album = "EP", DurationMs = 120_000 };
    var wall = now.ToUnixTimeMilliseconds();

    tracker.BeginTrack(track, 0, isPlaying: true, wall, 120_000);
    tracker.Sample(1_000, isPlaying: true, wall + 1_000);
    tracker.OnSeek(119_500, wall + 1_100);
    tracker.OnTrackEnded(120_000, wall + 1_600);

    var summary = engine.BuildSummary(ReplayScope.GuestScopeKey, ReplayPeriod.Last7Days);
    Assert(summary.TotalListenedMs == 1_500, $"Tempo esperado 1500 ms, obtido {summary.TotalListenedMs} ms.");
    Assert(summary.TotalPlays == 0, "Pular direto para o fim não deve contar reprodução.");
    return Task.CompletedTask;
});

await RunTest("ReplayEngine (0.2.5): períodos 7d/30d/anual, top faixas/artistas e sugestão explicável", () =>
{
    var now = new DateTimeOffset(2026, 12, 28, 12, 0, 0, TimeSpan.Zero);
    var engine = new ReplayEngine(() => now);
    engine.SetOptIn(ReplayScope.GuestScopeKey, true);

    // 2 dias atrás (dentro de 7d, 30d e anual)
    engine.RecordListening(ReplayScope.GuestScopeKey, "rec_11111111", "Sol", "Lina", "A1", 120_000, true, now.AddDays(-2));
    // 15 dias atrás (fora de 7d, dentro de 30d e anual)
    engine.RecordListening(ReplayScope.GuestScopeKey, "rec_22222222", "Vento", "Lina", "A1", 180_000, true, now.AddDays(-15));
    // 120 dias atrás (fora de 7d e 30d, dentro de anual)
    engine.RecordListening(ReplayScope.GuestScopeKey, "rec_33333333", "Neve", "Caio", "A2", 600_000, true, now.AddDays(-120));
    // 450 dias atrás (descartado pela retenção)
    engine.RecordListening(ReplayScope.GuestScopeKey, "rec_44444444", "Antiga", "Outro", "A3", 300_000, true, now.AddDays(-450));

    var library = new List<LocalTrack>
    {
        new() { RecordingId = "rec_11111111", Title = "Sol", Artist = "Lina", Album = "A1", Available = true },
        new() { RecordingId = "rec_22222222", Title = "Vento", Artist = "Lina", Album = "A1", Available = true },
        new() { RecordingId = "rec_55555555", Title = "Brisa", Artist = "Lina", Album = "A1", Available = true },
        new() { RecordingId = "rec_33333333", Title = "Neve", Artist = "Caio", Album = "A2", Available = true },
    };

    var s7 = engine.BuildSummary(ReplayScope.GuestScopeKey, ReplayPeriod.Last7Days, library);
    var s30 = engine.BuildSummary(ReplayScope.GuestScopeKey, ReplayPeriod.Last30Days, library);
    var s365 = engine.BuildSummary(ReplayScope.GuestScopeKey, ReplayPeriod.Annual, library);

    Assert(s7.TotalListenedMs == 120_000 && s7.DistinctTracks == 1, "Recorte de 7 dias incorreto.");
    Assert(s30.TotalListenedMs == 300_000 && s30.DistinctTracks == 2, "Recorte de 30 dias incorreto.");
    Assert(s365.TotalListenedMs == 900_000 && s365.DistinctTracks == 3, "Recorte anual incorreto.");
    Assert(s365.TopArtists[0].Artist == "Caio" && s365.TopTracks[0].Title == "Neve", "Ranking anual incorreto.");

    // Nos 7d, artista líder é Lina; 'Vento' ainda não tocou nos últimos 7 dias -> descoberta de 'Vento'
    Assert(s7.Suggestion is not null && s7.Suggestion.ReasonCode == "artist_discovery" && s7.Suggestion.Title == "Vento" && s7.Suggestion.CanPlayNow,
        "Nos 7 dias, sugestão deve descobrir 'Vento' (não ouvida nesse período) da artista líder.");
    Assert(s7.Suggestion!.Explanation.Contains("Lina", StringComparison.Ordinal) && s7.Suggestion.Explanation.Contains("7 dias", StringComparison.Ordinal),
        "Explicação deve citar artista e período.");

    // Nos 30d, 'Sol' e 'Vento' já foram ouvidas -> descobre 'Brisa' da artista líder Lina
    Assert(s30.Suggestion is not null && s30.Suggestion.ReasonCode == "artist_discovery" && s30.Suggestion.Title == "Brisa" && s30.Suggestion.CanPlayNow,
        "Nos 30 dias, sugestão deve descobrir 'Brisa' (ainda não ouvida no período) da artista líder.");

    // No anual, Caio é líder sem faixa não ouvida -> sugere redescoberta de faixa antiga ('Neve')
    Assert(s365.Suggestion is not null && s365.Suggestion.ReasonCode == "rediscovery" && s365.Suggestion.Title == "Neve" && s365.Suggestion.CanPlayNow,
        "Sugestão anual deve propor redescoberta de faixa mais antiga.");
    return Task.CompletedTask;
});

await RunTest("ReplayEngine (0.2.5): isolamento visitante/conta/perfil, limpeza e zero vazamento", () =>
{
    var now = new DateTimeOffset(2026, 12, 28, 12, 0, 0, TimeSpan.Zero);
    var engine = new ReplayEngine(() => now);
    var userA = Guid.Parse("11111111-1111-1111-1111-111111111111");
    var userB = Guid.Parse("22222222-2222-2222-2222-222222222222");
    var prof1 = Guid.Parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    var prof2 = Guid.Parse("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    var guest = ReplayScope.Guest;
    var a1 = ReplayScope.ForAccount(userA, prof1, "Principal", "a@example.com");
    var a2 = ReplayScope.ForAccount(userA, prof2, "Carro", "a@example.com");
    var b1 = ReplayScope.ForAccount(userB, prof1, "Principal", "b@example.com");

    Assert(guest.ScopeKey != a1.ScopeKey && a1.ScopeKey != a2.ScopeKey && a1.ScopeKey != b1.ScopeKey,
        "Escopos de visitante, contas e perfis devem ser estritamente isolados.");
    Assert(!a1.DisplayLabel.Contains("@example.com", StringComparison.OrdinalIgnoreCase),
        "Rótulo de exibição não deve expor e-mail.");

    engine.SetOptIn(guest.ScopeKey, true);
    engine.SetOptIn(a1.ScopeKey, true);
    engine.SetOptIn(a2.ScopeKey, true);

    engine.RecordListening(guest.ScopeKey, @"C:\Users\Joao\Music\secret.mp3", @"C:\privado\audio.mp3", "Bearer eyJhbGciOiJIUzI1NiJ9.abcdefghij.klmn", "joao@example.com", 60_000, true);
    engine.RecordListening(a1.ScopeKey, "rec_aaaa1111", "Faixa A1", "Artista A", "Alb", 90_000, true);
    engine.RecordListening(a2.ScopeKey, "rec_bbbb2222", "Faixa A2", "Artista B", "Alb", 45_000, true);

    var json = JsonSerializer.Serialize(engine.ExportDocument(), ConnectJson.IndentedOptions);
    Assert(!ReplaySanitizer.ContainsSensitiveLeak(json), $"JSON de estatísticas vazou dado sensível: {json}");
    Assert(!json.Contains(@"C:\Users", StringComparison.OrdinalIgnoreCase), "JSON não deve conter caminho Windows.");
    Assert(!json.Contains("Bearer", StringComparison.OrdinalIgnoreCase), "JSON não deve conter token.");
    Assert(!json.Contains("eyJhbGci", StringComparison.OrdinalIgnoreCase), "JSON não deve conter JWT.");
    Assert(!json.Contains("joao@example.com", StringComparison.OrdinalIgnoreCase), "JSON não deve conter e-mail.");
    Assert(!json.Contains(userA.ToString("D"), StringComparison.OrdinalIgnoreCase), "JSON não deve conter UUID bruto do usuário.");
    Assert(!json.Contains(prof1.ToString("D"), StringComparison.OrdinalIgnoreCase), "JSON não deve conter UUID bruto do perfil.");

    Assert(engine.BuildSummary(a1.ScopeKey, ReplayPeriod.Last7Days).TotalListenedMs == 90_000, "A1 deve ver só seus registros.");
    Assert(engine.BuildSummary(a2.ScopeKey, ReplayPeriod.Last7Days).TotalListenedMs == 45_000, "A2 deve ver só seus registros.");
    Assert(engine.BuildSummary(b1.ScopeKey, ReplayPeriod.Last7Days).TotalListenedMs == 0, "B1 deve iniciar vazio e sem opt-in.");

    // Limpeza apaga apenas o escopo alvo
    var removed = engine.ClearScope(a1.ScopeKey, resetOptIn: true);
    Assert(removed == 1 && engine.GetEntryCount(a1.ScopeKey) == 0 && !engine.IsOptIn(a1.ScopeKey), "Limpeza de A1 falhou.");
    Assert(engine.GetEntryCount(a2.ScopeKey) == 1 && engine.IsOptIn(a2.ScopeKey), "Limpeza de A1 não pode afetar A2.");
    Assert(engine.GetEntryCount(guest.ScopeKey) == 1 && engine.IsOptIn(guest.ScopeKey), "Limpeza de A1 não pode afetar visitante.");

    // Roundtrip de documento
    var roundtrip = JsonSerializer.Deserialize<ReplayDocument>(json, ConnectJson.Options);
    var reloaded = new ReplayEngine(() => now);
    reloaded.LoadDocument(roundtrip);
    Assert(reloaded.GetEntryCount(a1.ScopeKey) == 1 && reloaded.IsOptIn(a1.ScopeKey), "Recarga de replay-stats.json falhou.");
    return Task.CompletedTask;
});

// ===== Testes 0.2.6: Integrações e busca (importação/exportação portátil) =====
await RunTest("PlaylistImport (0.2.6): Spotify JSON preserva ordem A, B, A, metadados e ID SHA-256 determinístico", () =>
{
    const string spotifyJson = """
        {
          "playlists": [
            {
              "name": "Viagem & Café",
              "items": [
                {
                  "track": {
                    "trackName": "Coração Aberto",
                    "artistName": "Lina Prado",
                    "albumName": "Sol",
                    "duration_ms": 180000,
                    "trackUri": "spotify:track:1234567890abcdefghijkl"
                  }
                },
                {
                  "localTrack": {
                    "name": "Demo Caseira",
                    "artists": [{ "name": "Banda Local" }],
                    "album": { "name": "Ensaio" },
                    "duration_ms": 95000,
                    "uri": "invalid:not-spotify"
                  }
                },
                {
                  "episode": {
                    "episodeName": "Coração Aberto",
                    "artistName": "Lina Prado",
                    "albumName": "Sol",
                    "duration_ms": 180000,
                    "uri": "spotify:episode:ABCDEFGHIJ0123456789ab"
                  }
                }
              ]
            }
          ]
        }
        """;

    var doc = PlaylistImportParser.ParseImport("spotify-export.json", Encoding.UTF8.GetBytes(spotifyJson));
    Assert(doc.Lists.Count == 1 && doc.Csv is null, "Deveria ler 1 playlist Spotify.");
    var list = doc.Lists[0];
    Assert(list.Name == "Viagem & Café" && list.Tracks.Count == 3, "Ordem e repetições A, B, A devem ser preservadas.");
    Assert(list.Tracks[0].Reference == "spotify:track:1234567890abcdefghijkl", "URI Spotify track válida deve ser preservada.");
    Assert(list.Tracks[1].Reference == string.Empty && list.Tracks[1].Artist == "Banda Local" && list.Tracks[1].Album == "Ensaio", "LocalTrack com URI inválida não deve manter referência.");
    Assert(list.Tracks[2].Title == "Coração Aberto" && list.Tracks[2].Reference == "spotify:episode:ABCDEFGHIJ0123456789ab", "Episode Spotify deve ser lido corretamente.");

    var draft1 = list.ToDraft();
    var draft2 = list.ToDraft();
    Assert(PlaylistImportParser.IsValidBackupId(draft1.Id) && draft1.Id.Length == 64 && draft1.Id == draft2.Id,
        "ID do rascunho deve ser SHA-256 hex minúsculo determinístico.");

    var backupDetected = false;
    try
    {
        PlaylistImportParser.ParseImport("backup.json", Encoding.UTF8.GetBytes("{\"format\":\"ouvira-imported-playlists\",\"version\":1,\"playlists\":[]}"));
    }
    catch (ImportFileException) { backupDetected = true; }
    Assert(backupDetected, "JSON com campo 'format' deve orientar o usuário a usar Restaurar backup.");
    return Task.CompletedTask;
});

await RunTest("PlaylistImport (0.2.6): YouTube Takeout CSV com metadados, mapeamento, aspas e Windows-1252", () =>
{
    const string takeoutCsv =
        "Playlist ID,Title,Description\r\n" +
        "PL123,\"Favoritas de Verão\",\"Notas\"\r\n" +
        "\r\n" +
        "Video ID,Video Title,Channel Title,Album\r\n" +
        "dQw4w9WgXcQ,\"Canção \"\"Ao Vivo\"\", 2026\",Lina Prado,Mar\r\n" +
        "abcDEF_12-3,Sem Título Extra,Outro Canal,Sol\r\n" +
        "curto,Inválido ID,Artista,Alb\r\n";

    var doc = PlaylistImportParser.ParseImport("takeout.csv", Encoding.UTF8.GetBytes(takeoutCsv));
    Assert(doc.Csv is not null && doc.Lists.Count == 0, "CSV deve retornar ImportCsv para mapeamento.");
    var csv = doc.Csv!;
    Assert(csv.Name == "Favoritas de Verão", $"Nome da playlist Takeout incorreto: {csv.Name}");
    Assert(csv.Defaults[CsvField.VideoId] == 0 && csv.Defaults[CsvField.Title] == 1 && csv.Defaults[CsvField.Artist] == 2 && csv.Defaults[CsvField.Album] == 3,
        "Mapeamento automático do Takeout falhou.");

    var built = csv.BuildPlaylist(csv.Defaults);
    Assert(built.Tracks.Count == 3, "CSV deve preservar todas as linhas.");
    Assert(built.Tracks[0].Title == "Canção \"Ao Vivo\", 2026" && built.Tracks[0].Reference == "YouTube dQw4w9WgXcQ",
        "Escape de aspas e referência YouTube incorretos.");
    Assert(built.Tracks[2].Reference == string.Empty, "Video ID com tamanho inválido deve ser descartado.");

    // Separador ';' e codificação legada Windows-1252 ("Coração")
    var win1252Bytes = new byte[]
    {
        (byte)'t', (byte)'i', (byte)'t', (byte)'u', (byte)'l', (byte)'o', (byte)';', (byte)'a', (byte)'r', (byte)'t', (byte)'i', (byte)'s', (byte)'t', (byte)'a', (byte)'\n',
        (byte)'C', (byte)'o', (byte)'r', (byte)'a', 0xE7, 0xE3, (byte)'o', (byte)';', (byte)'D', (byte)'u', (byte)'o',
    };
    var legacyDoc = PlaylistImportParser.ParseImport("legacy.csv", win1252Bytes);
    var legacyBuilt = legacyDoc.Csv!.BuildPlaylist(legacyDoc.Csv.Defaults);
    Assert(legacyBuilt.Tracks[0].Title == "Coração" && legacyBuilt.Tracks[0].Artist == "Duo",
        "CSV legado Windows-1252 com ';' deveria decodificar acentos corretamente.");

    // Sem título e sem Video ID mapeados -> erro
    var unmappedThrew = false;
    try
    {
        csv.BuildPlaylist(new Dictionary<CsvField, int> { [CsvField.Title] = -1, [CsvField.Artist] = 2, [CsvField.Album] = 3, [CsvField.VideoId] = -1 });
    }
    catch (ImportFileException) { unmappedThrew = true; }
    Assert(unmappedThrew, "CSV sem título nem ID do vídeo mapeados deve ser recusado.");

    // Aspas abertas -> erro
    var openQuoteThrew = false;
    try { PlaylistImportParser.ParseImport("bad.csv", Encoding.UTF8.GetBytes("title\n\"aberto")); }
    catch (ImportFileException) { openQuoteThrew = true; }
    Assert(openQuoteThrew, "CSV com aspas abertas deve ser recusado.");
    return Task.CompletedTask;
});

await RunTest("PlaylistImport (0.2.6): M3U/M3U8 local preserva A, B, A sem caminhos privados e recusa manifestos de streaming", () =>
{
    const string localM3u =
        "#EXTM3U\n" +
        "#EXTINF:185,Lina Prado - Sol\n" +
        "C:\\Users\\Privado\\Musica\\01 - Lina Prado - Sol.mp3\n" +
        "#EXTINF:210,Caio - Vento\n" +
        "file:///C:/Users/Privado/Vento%20Livre.flac\n" +
        "#EXTINF:185,Lina Prado - Sol\n" +
        "/home/privado/01 - Lina Prado - Sol.mp3\n";

    var doc = PlaylistImportParser.ParseImport("minha.m3u8", Encoding.UTF8.GetBytes(localM3u));
    var tracks = doc.Lists[0].Tracks;
    Assert(tracks.Count == 3, "M3U local deve manter ordem e repetições A, B, A.");
    Assert(tracks[0].Title == "Sol" && tracks[0].Artist == "Lina Prado" && tracks[0].Duration == 185_000, "Metadados EXTINF incorretos.");
    Assert(tracks[0].FileName == "01 - Lina Prado - Sol.mp3", "Deve manter apenas o nome do arquivo, nunca o caminho.");
    Assert(tracks[1].FileName == "Vento Livre.flac", "file:// deve extrair somente o nome decodificado do arquivo.");
    Assert(tracks[2].FileName == "01 - Lina Prado - Sol.mp3", "Caminho Unix deve manter apenas o nome do arquivo.");

    var serialized = ImportBackupCodec.WritePortable([doc.Lists[0].ToDraft()]);
    Assert(!ReplaySanitizer.ContainsSensitiveLeak(serialized) && !serialized.Contains("Privado", StringComparison.OrdinalIgnoreCase),
        "Exportação M3U nunca pode conter caminhos privados.");

    void ExpectRefused(string name, string content, string msg)
    {
        var refused = false;
        try { PlaylistImportParser.ParseImport(name, Encoding.UTF8.GetBytes(content)); }
        catch (ImportFileException) { refused = true; }
        Assert(refused, msg);
    }

    ExpectRefused("live.m3u8", "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\nseg0.ts\n", "Manifesto HLS (#EXT-X-) deve ser recusado.");
    ExpectRefused("dash.mpd", "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"></MPD>", "Manifesto DASH (MPD) deve ser recusado.");
    ExpectRefused("stream.m3u", "#EXTM3U\nhttps://radio.example.com/live.aac\n", "M3U apenas com streaming remoto deve ser recusado.");
    ExpectRefused("mixed.m3u", "#EXTM3U\nlocal.mp3\nhttps://cdn.example.com/master.m3u8\n", "M3U com referência a manifesto .m3u8 remoto deve ser recusado.");
    return Task.CompletedTask;
});

await RunTest("ImportBackupCodec + ImportLibraryEngine (0.2.6): JSON portátil v1 compatível com Android, limites e isolamento por escopo", () =>
{
    var listA = new ImportList("Manhã", [
        new ImportTrack("Sol", "Lina", "Mar", 180_000, "spotify:track:1234567890abcdefghijkl", "sol.mp3"),
        new ImportTrack("Lua", "Caio", "Noite", 200_000, "YouTube dQw4w9WgXcQ", ""),
    ]).ToDraft();

    var choiceA = new ImportChoice("rec_11111111", new ImportTrack("Sol", "Lina", "Mar", 180_000));
    var listWithChoice = listA with
    {
        Entries = [listA.Entries[0] with { Choice = choiceA }, listA.Entries[1]],
    };

    var portableJson = ImportBackupCodec.WritePortable([listWithChoice]);
    using (var parsed = JsonDocument.Parse(portableJson))
    {
        var root = parsed.RootElement;
        Assert(root.GetProperty("format").GetString() == "ouvira-imported-playlists", "Formato portátil deve ser 'ouvira-imported-playlists'.");
        Assert(root.GetProperty("version").GetInt32() == 1, "Versão portátil deve ser 1.");
        var entry0 = root.GetProperty("playlists")[0].GetProperty("entries")[0];
        Assert(entry0.TryGetProperty("recording", out _) && !entry0.TryGetProperty("songId", out _),
            "Backup portátil v1 NÃO deve exportar songId local.");
    }
    Assert(!portableJson.Contains("rec_11111111", StringComparison.Ordinal), "ID local não pode vazar no JSON portátil.");

    // Rejeita arquivo > 8 MB
    var tooBig = new byte[ImportLimits.MaxBytes + 1];
    var bigThrew = false;
    try { PlaylistImportParser.ReadImportStream(new MemoryStream(tooBig)); }
    catch (ImportFileException) { bigThrew = true; }
    Assert(bigThrew, "Arquivo acima de 8 MB deve ser recusado.");

    // Rejeita JSON com profundidade > 48
    var deep = new string('[', 50) + new string(']', 50);
    var deepThrew = false;
    try { PlaylistImportParser.LimitJsonDepth(deep); }
    catch (ImportFileException) { deepThrew = true; }
    Assert(deepThrew, "JSON com profundidade > 48 deve ser recusado.");

    // Isolamento por escopo de Replay e persistência de songId internamente
    var user = Guid.Parse("11111111-1111-1111-1111-111111111111");
    var prof = Guid.Parse("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    var guest = ReplayScope.Guest.ScopeKey;
    var acct = ReplayScope.ForAccount(user, prof, "Carro", "pessoa@example.com").ScopeKey;

    var engine = new ImportLibraryEngine();
    engine.Add(guest, listWithChoice);
    Assert(engine.Load(guest).Count == 1 && engine.Load(acct).Count == 0, "Playlists importadas devem ser isoladas por escopo de Replay.");

    // Restauração deduplica conteúdo idêntico ignorando id/songId e regenera id em colisão de conteúdo diferente
    var readBack = ImportBackupCodec.ReadPortable(Encoding.UTF8.GetBytes(portableJson));
    Assert(readBack.Count == 1 && readBack[0].Entries[0].Choice!.SongId == string.Empty, "Leitura portátil deve ignorar songId.");
    engine.Restore(guest, [readBack[0] with { Id = Guid.NewGuid().ToString("D") }]);
    Assert(engine.Load(guest).Count == 1, "Restauração não deve duplicar playlist com conteúdo idêntico.");

    var differentSameId = listWithChoice with
    {
        Name = "Manhã (Alternativa)",
        Entries = [listWithChoice.Entries[0]],
    };
    engine.Restore(guest, [differentSameId]);
    var guestLists = engine.Load(guest);
    Assert(guestLists.Count == 2 && guestLists[0].Id != guestLists[1].Id, "Colisão de ID com conteúdo diferente deve gerar novo UUID.");

    // Sanitização contra segredos/caminhos no documento salvo
    var leakyPlaylist = new ImportList("C:\\Users\\Joao\\segredo.mp3", [
        new ImportTrack("Bearer eyJhbGciOiJIUzI1NiJ9.abcdefghij.klmn", "joao@example.com", "https://evil.test/x", 1000, "invalid", "dir/sub.mp3"),
    ]).ToDraft();
    engine.Add(acct, leakyPlaylist);
    var docJson = JsonSerializer.Serialize(engine.ExportDocument(), ConnectJson.IndentedOptions);
    Assert(!ReplaySanitizer.ContainsSensitiveLeak(docJson), $"Documento de importações vazou dado sensível: {docJson}");

    // Roundtrip mantém songId dentro do escopo
    var reloaded = new ImportLibraryEngine();
    reloaded.LoadDocument(JsonSerializer.Deserialize<ImportLibraryDocument>(docJson, ConnectJson.Options));
    Assert(reloaded.Load(guest)[0].Entries[0].Choice!.SongId == "rec_11111111", "Persistência local por escopo deve preservar associação manual (songId).");
    Assert(reloaded.Load(acct).Count == 1, "Recarga do escopo de conta falhou.");
    return Task.CompletedTask;
});

await RunTest("ImportMatcher (0.2.6): busca sem acentos, dúvida/ausência, associação por ocorrência A, B, A e fila confirmada", () =>
{
    var trackA = new LocalTrack { RecordingId = "rec_a", Title = "Coração Livre", Artist = "Lina Prado", Album = "Sol", DurationMs = 180_000, Available = true, FilePath = @"C:\Music\01 - Lina Prado - Coração Livre.mp3" };
    var trackALive = new LocalTrack { RecordingId = "rec_a_live", Title = "Coração Livre (Ao Vivo)", Artist = "Lina Prado", Album = "Turnê", DurationMs = 200_000, Available = true };
    var trackCloud = new LocalTrack { RecordingId = "rec_cloud", Title = "Nuvem", Artist = "Caio", Album = "Céu", DurationMs = 150_000, Available = false, AvailabilityStatus = "cloud_only" };
    var trackDup1 = new LocalTrack { RecordingId = "rec_dup1", Title = "Mesma", Artist = "Duo", Album = "A", DurationMs = 120_000, Available = true };
    var trackDup2 = new LocalTrack { RecordingId = "rec_dup2", Title = "Mesma", Artist = "Duo", Album = "B", DurationMs = 125_000, Available = true };

    var library = new List<LocalTrack> { trackA, trackALive, trackCloud, trackDup1, trackDup2 };
    var matcher = new ImportMatcher(library);

    // Busca sem acentos
    var search = matcher.Search("coracao lina");
    Assert(search.Count == 2 && search.Any(t => t.RecordingId == "rec_a") && search.Any(t => t.RecordingId == "rec_a_live"),
        "Busca sem acentos deve encontrar ambas as versões de Coração Livre.");
    Assert(matcher.Search("nuvem").Count == 0, "Faixa somente na nuvem não deve aparecer como disponível.");

    // Playlist com A, B(dúvida), C(ausente), A
    var playlist = new ImportList("Teste", [
        new ImportTrack("coracao livre", "lina prado", "sol", 181_500),
        new ImportTrack("Mesma", "Duo", "", 0),
        new ImportTrack("Inexistente", "Ninguém", "", 0),
        new ImportTrack("coracao livre", "lina prado", "sol", 181_500),
    ]).ToDraft();

    var matches = matcher.MatchAll(playlist);
    Assert(matches[0].Kind == ImportMatchKind.Found && matches[0].Track?.RecordingId == "rec_a", "Ocorrência 0 deve dar match exato (tolerância <= 3s).");
    Assert(matches[1].Kind == ImportMatchKind.Review && matches[1].Suggestions!.Count == 2, "Ocorrência 1 com duas cópias sem álbum deve virar DÚVIDA (Review).");
    Assert(matches[2].Kind == ImportMatchKind.Missing, "Ocorrência 2 deve ser AUSENTE (Missing).");
    Assert(matches[3].Kind == ImportMatchKind.Found && matches[3].Track?.RecordingId == "rec_a", "Ocorrência 3 (repetição A) deve dar match exato.");

    // Guarda de versão alternativa: álbum "Ao Vivo" não confirma título sem "ao vivo"
    var liveGuardLib = new List<LocalTrack> { new() { RecordingId = "rec_lg", Title = "Sol", Artist = "Lina", Album = "Acústico Ao Vivo", DurationMs = 180_000, Available = true } };
    var liveGuardMatch = new ImportMatcher(liveGuardLib).Match(new ImportEntry(new ImportTrack("Sol", "Lina", "", 180_000)));
    Assert(liveGuardMatch.Kind == ImportMatchKind.Review, "Álbum alternativo (Ao Vivo) sem álbum informado deve virar DÚVIDA.");

    // Associação manual por ocorrência: altera somente a posição 0, mantendo posição 3 intacta
    var store = new ImportLibraryEngine();
    store.Add(ReplayScope.GuestScopeKey, playlist);
    var updated = store.Choose(ReplayScope.GuestScopeKey, playlist.Id, 0, ImportMatcher.AsChoice(trackALive))[0];
    var rematched = matcher.MatchAll(updated);
    Assert(rematched[0].Track?.RecordingId == "rec_a_live", "Ocorrência 0 deve usar associação manual.");
    Assert(rematched[3].Track?.RecordingId == "rec_a", "Ocorrência 3 (repetição de A) deve permanecer independente.");

    // Refazer busca após mudar biblioteca: faixa ausente entra na biblioteca e passa a Found
    var expandedLib = new List<LocalTrack>(library)
    {
        new() { RecordingId = "rec_new", Title = "Inexistente", Artist = "Ninguém", Album = "Novo", DurationMs = 100_000, Available = true },
    };
    var expandedMatcher = new ImportMatcher(expandedLib);
    var planAfter = expandedMatcher.BuildQueuePlan(updated);
    Assert(planAfter.FoundCount == 3 && planAfter.ReviewCount == 1 && planAfter.MissingCount == 0 && planAfter.PlayableTracks.Count == 3,
        "Refazer busca após adicionar faixa deve atualizar correspondências.");
    Assert(planAfter.PlayableTracks[0].RecordingId == "rec_a_live" && planAfter.PlayableTracks[1].RecordingId == "rec_new" && planAfter.PlayableTracks[2].RecordingId == "rec_a",
        "Fila jogável deve conter somente correspondências válidas na ordem exata.");

    // Substituição da fila preserva fila anterior nas sessões salvas
    var queue = new PlayerQueueEngine();
    queue.SetQueue([trackDup1], 0);
    queue.SetQueue(planAfter.PlayableTracks, 0, saveCurrentLabel: "Antes de tocar playlist importada");
    Assert(queue.Queue.Count == 3 && queue.SavedSessions.Count == 1 && queue.SavedSessions[0].Queue[0].RecordingId == "rec_dup1",
        "Substituição confirmada deve preservar a fila anterior em Sessões e retomada.");
    return Task.CompletedTask;
});

// ===== Testes 0.3.0: Downloads e Modo Viagem 2.0 =====
await RunTest("OfflineDownloads 0.3.0: consentimento, filtro local-only, cópia atômica SHA-256, LRC e original intacto", async () =>
{
    var tempRoot = Path.Combine(Path.GetTempPath(), $"ouvira_dl_t1_{Guid.NewGuid():N}");
    var srcDir = Path.Combine(tempRoot, "src");
    var managedDir = Path.Combine(tempRoot, "managed");
    Directory.CreateDirectory(srcDir);
    try
    {
        var wavPath = Path.Combine(srcDir, "Lina Prado - Aurora.wav");
        var wavBytes = TextLogic.SynthesizeDemoWav([261.63, 329.63], durationSec: 1.5);
        await File.WriteAllBytesAsync(wavPath, wavBytes);
        var lrcPath = Path.ChangeExtension(wavPath, ".lrc");
        await File.WriteAllTextAsync(lrcPath, "[00:00.00]Linha sintetizada\n[00:01.00]Fim", Encoding.UTF8);

        var track = new LocalTrack
        {
            RecordingId = "rec_aurora01",
            Title = "Aurora",
            Artist = "Lina Prado",
            Album = "Sol",
            DurationMs = 1500,
            HasLyrics = true,
            Available = true,
            FilePath = wavPath,
        };
        var remoteTrack = new LocalTrack
        {
            RecordingId = "rec_remote01",
            Title = "Remota",
            Artist = "Web",
            Available = true,
            FilePath = "https://example.com/audio.mp3",
        };

        var engine = new OfflineDownloadsEngine(managedDir, new FakeDiskSpaceProvider(1024L * 1024 * 1024));

        // Sem consentimento deve recusar enfileirar.
        var noConsent = engine.EnqueueTracks(ReplayScope.GuestScopeKey, [track]);
        Assert(noConsent.EnqueuedCount == 0 && noConsent.RejectedCount == 1, "Sem consentimento não pode enfileirar.");

        engine.GrantConsent(ReplayScope.GuestScopeKey);
        var enq = engine.EnqueueTracks(ReplayScope.GuestScopeKey, [track, remoteTrack]);
        Assert(enq.EnqueuedCount == 1 && enq.RejectedCount == 1, "Deve aceitar arquivo local e recusar URL remota.");

        await engine.ProcessQueueAsync(ReplayScope.GuestScopeKey);

        var copyPath = engine.TryResolvePlayableCopyPath(ReplayScope.GuestScopeKey, track.RecordingId);
        Assert(!string.IsNullOrEmpty(copyPath) && File.Exists(copyPath), "Cópia gerenciada deveria existir.");
        Assert(OfflinePathGuard.IsStrictlyInsideRoot(copyPath, engine.GetScopeDirectory(ReplayScope.GuestScopeKey)),
            "Cópia gerenciada deve ficar estritamente dentro da pasta privada do escopo.");
        Assert(File.Exists(wavPath), "Arquivo original nunca pode ser removido.");

        var srcHash = OfflineDownloadsEngine.ComputeFileSha256(wavPath);
        var copyHash = OfflineDownloadsEngine.ComputeFileSha256(copyPath!);
        Assert(srcHash == copyHash, "SHA-256 da cópia gerenciada deve coincidir com o original.");

        var verify = engine.VerifyCopies(ReplayScope.GuestScopeKey, verifyHashes: true);
        Assert(verify.CheckedCount == 1 && verify.ValidCount == 1 && verify.CorruptCount == 0 && verify.MissingCount == 0,
            "Verificação SHA-256 deve aprovar a cópia.");

        // Nenhum .part deve sobrar após commit atômico.
        var leftoverParts = Directory.GetFiles(engine.GetScopeDirectory(ReplayScope.GuestScopeKey), "*.part");
        Assert(leftoverParts.Length == 0, "Arquivos temporários .part não devem sobrar após commit atômico.");
        Assert(File.Exists(Path.ChangeExtension(copyPath!, ".lrc")), "Arquivo .lrc adjacente deve ser copiado atomicamente.");

        // Cópia sem privacidade vazada em QueueOccurrence / Connect.
        var q = new PlayerQueueEngine();
        q.SetQueue([track], 0);
        var occJson = JsonSerializer.Serialize(q.Queue, ConnectJson.Options);
        Assert(!occJson.Contains(managedDir, StringComparison.OrdinalIgnoreCase) && !occJson.Contains(srcDir, StringComparison.OrdinalIgnoreCase),
            "Caminhos locais e gerenciados nunca podem vazar na fila pública/Connect.");
    }
    finally
    {
        if (Directory.Exists(tempRoot)) Directory.Delete(tempRoot, recursive: true);
    }
});

await RunTest("OfflineDownloads 0.3.0: espaço livre com margem de segurança bloqueia cópia sem margem", async () =>
{
    var tempRoot = Path.Combine(Path.GetTempPath(), $"ouvira_dl_t2_{Guid.NewGuid():N}");
    var srcDir = Path.Combine(tempRoot, "src");
    var managedDir = Path.Combine(tempRoot, "managed");
    Directory.CreateDirectory(srcDir);
    try
    {
        var wavPath = Path.Combine(srcDir, "Grande.wav");
        await File.WriteAllBytesAsync(wavPath, TextLogic.SynthesizeDemoWav([220.0], durationSec: 2.0)); // ~88 KB
        var fileLen = new FileInfo(wavPath).Length;

        var fakeDisk = new FakeDiskSpaceProvider(freeBytes: OfflineLimits.MinSafetyMarginBytes + 10_000);
        var engine = new OfflineDownloadsEngine(managedDir, fakeDisk);
        engine.GrantConsent(ReplayScope.GuestScopeKey);
        engine.SetSafetyMarginBytes(ReplayScope.GuestScopeKey, OfflineLimits.MinSafetyMarginBytes);

        var track = new LocalTrack { RecordingId = "rec_space01", Title = "Grande", Available = true, FilePath = wavPath };
        var enq = engine.EnqueueTrack(ReplayScope.GuestScopeKey, track);
        Assert(enq.EnqueuedCount == 1 && !engine.GetDiskSpace(ReplayScope.GuestScopeKey).HasSufficientSpace,
            "Resumo de disco deve acusar espaço insuficiente com margem.");

        await engine.ProcessQueueAsync(ReplayScope.GuestScopeKey);
        var q = engine.ListQueueItems(ReplayScope.GuestScopeKey);
        Assert(q.Count == 1 && q[0].Status == OfflineStatus.Failed && q[0].AttemptCount == 1,
            "Cópia deve falhar mantendo margem de segurança.");
        Assert(engine.TryResolvePlayableCopyPath(ReplayScope.GuestScopeKey, track.RecordingId) is null,
            "Não deve promover arquivo parcial quando faltar espaço.");

        // Libera espaço e usa retry preservando AttemptCount.
        fakeDisk.FreeBytes = OfflineLimits.MinSafetyMarginBytes + fileLen + 1024 * 1024;
        Assert(engine.RetryAllFailed(ReplayScope.GuestScopeKey) == 1, "RetryAllFailed deve recolocar item na fila.");
        await engine.ProcessQueueAsync(ReplayScope.GuestScopeKey);

        q = engine.ListQueueItems(ReplayScope.GuestScopeKey);
        Assert(q[0].Status == OfflineStatus.Completed && q[0].AttemptCount == 2,
            "Após liberar espaço, retry deve concluir com AttemptCount = 2.");
    }
    finally
    {
        if (Directory.Exists(tempRoot)) Directory.Delete(tempRoot, recursive: true);
    }
});

await RunTest("OfflineDownloads 0.3.0: pausa/continuar com retomada parcial, cancelamento limpa .part e nuvem placeholder", async () =>
{
    var tempRoot = Path.Combine(Path.GetTempPath(), $"ouvira_dl_t3_{Guid.NewGuid():N}");
    var srcDir = Path.Combine(tempRoot, "src");
    var managedDir = Path.Combine(tempRoot, "managed");
    Directory.CreateDirectory(srcDir);
    try
    {
        var bigPath = Path.Combine(srcDir, "Longa.wav");
        await File.WriteAllBytesAsync(bigPath, TextLogic.SynthesizeDemoWav([261.63, 392.0], durationSec: 8.0)); // ~352 KB
        var cancelPath = Path.Combine(srcDir, "Cancelar.wav");
        await File.WriteAllBytesAsync(cancelPath, TextLogic.SynthesizeDemoWav([440.0], durationSec: 2.0));
        var cloudPath = Path.Combine(srcDir, "Nuvem.wav");
        await File.WriteAllBytesAsync(cloudPath, TextLogic.SynthesizeDemoWav([329.63], durationSec: 1.0));

        var cloudAttributes = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { cloudPath };
        var openedCloud = false;
        const FileAttributes recallOnDataAccess = (FileAttributes)0x00400000;
        FileAttributes GetAttrs(string path) => cloudAttributes.Contains(path)
            ? FileAttributes.Normal | recallOnDataAccess
            : File.GetAttributes(path);

        long fakeClock = 1_700_000_000_000;
        var engine = new OfflineDownloadsEngine(
            managedDir,
            new FakeDiskSpaceProvider(1024L * 1024 * 1024),
            getAttributes: GetAttrs,
            clockMs: () => Interlocked.Add(ref fakeClock, 150),
            copyChunkBytes: 4096);
        engine.GrantConsent(ReplayScope.GuestScopeKey);

        var pausedOnce = false;
        long pausedAtBytes = 0;
        engine.ProgressChanged += snap =>
        {
            if (!pausedOnce && snap.CurrentTitle == "Longa" && snap.CurrentBytesCopied >= 16_384 && snap.CurrentBytesCopied < snap.CurrentTotalBytes)
            {
                pausedOnce = true;
                pausedAtBytes = snap.CurrentBytesCopied;
                engine.PauseQueue(ReplayScope.GuestScopeKey);
            }
            if (snap.CurrentTitle == "Nuvem" && snap.CurrentBytesCopied > 0)
            {
                openedCloud = true;
            }
        };

        var tLong = new LocalTrack { RecordingId = "rec_long01", Title = "Longa", Available = true, FilePath = bigPath };
        var tCloud = new LocalTrack { RecordingId = "rec_cloud01", Title = "Nuvem", Available = true, FilePath = cloudPath };
        var enq = engine.EnqueueTracks(ReplayScope.GuestScopeKey, [tCloud, tLong]);
        Assert(enq.CloudUnavailableCount == 1 && enq.EnqueuedCount == 1,
            "Placeholder somente na nuvem deve ser marcado cloud_unavailable sem enfileirar cópia.");
        Assert(!openedCloud, "Nunca deve abrir stream de arquivo cloud-only.");

        // Inicia cópia e pausa no meio via ProgressChanged.
        await engine.ProcessQueueAsync(ReplayScope.GuestScopeKey);
        var longItem = engine.ListQueueItems(ReplayScope.GuestScopeKey).First(q => q.RecordingId == "rec_long01");
        var longPartPath = Path.Combine(engine.GetScopeDirectory(ReplayScope.GuestScopeKey), longItem.TempFileName);
        Assert(pausedOnce && longItem.Status == OfflineStatus.Paused && longItem.BytesCopied == pausedAtBytes
            && longItem.BytesCopied > 0 && longItem.BytesCopied < longItem.SourceSizeBytes,
            $"Item deveria estar pausado com progresso parcial (status={longItem.Status}, copied={longItem.BytesCopied}/{longItem.SourceSizeBytes}).");
        Assert(File.Exists(longPartPath) && new FileInfo(longPartPath).Length == longItem.BytesCopied,
            "Arquivo .part parcial deveria ser preservado durante a pausa.");

        // Retoma e conclui mantendo SHA-256 exato.
        engine.ResumeQueue(ReplayScope.GuestScopeKey);
        await engine.ProcessQueueAsync(ReplayScope.GuestScopeKey);
        var finalCopy = engine.TryResolvePlayableCopyPath(ReplayScope.GuestScopeKey, "rec_long01");
        Assert(finalCopy is not null && OfflineDownloadsEngine.ComputeFileSha256(finalCopy) == OfflineDownloadsEngine.ComputeFileSha256(bigPath),
            "Cópia retomada após pausa deve ter SHA-256 idêntico ao original.");

        // Quando o provedor disponibiliza o arquivo cloud-only, retry conclui normalmente.
        cloudAttributes.Remove(cloudPath);
        Assert(engine.RetryAllFailed(ReplayScope.GuestScopeKey) == 1, "Retry deve recolocar arquivo que saiu de cloud-only.");
        await engine.ProcessQueueAsync(ReplayScope.GuestScopeKey);
        Assert(engine.TryResolvePlayableCopyPath(ReplayScope.GuestScopeKey, "rec_cloud01") is not null,
            "Arquivo que ficou disponível no provedor deve copiar após retry.");

        // Cancelamento limpa arquivo .part.
        var tCancel = new LocalTrack { RecordingId = "rec_cancel01", Title = "Cancelar", Available = true, FilePath = cancelPath };
        engine.EnqueueTrack(ReplayScope.GuestScopeKey, tCancel);
        var cancelItem = engine.ListQueueItems(ReplayScope.GuestScopeKey).First(q => q.RecordingId == "rec_cancel01");
        var partPath = Path.Combine(engine.GetScopeDirectory(ReplayScope.GuestScopeKey), cancelItem.TempFileName);
        Directory.CreateDirectory(engine.GetScopeDirectory(ReplayScope.GuestScopeKey));
        await File.WriteAllBytesAsync(partPath, [1, 2, 3, 4]);
        Assert(engine.CancelItem(ReplayScope.GuestScopeKey, cancelItem.ItemId), "CancelItem deveria retornar true.");
        Assert(!File.Exists(partPath), "Cancelar item deve remover arquivo .part temporário.");
    }
    finally
    {
        if (Directory.Exists(tempRoot)) Directory.Delete(tempRoot, recursive: true);
    }
});

await RunTest("OfflineDownloads 0.3.0: playlist Sempre offline persistente, repetições A,B,A, auto-update sem loops e remoção segura", async () =>
{
    var tempRoot = Path.Combine(Path.GetTempPath(), $"ouvira_dl_t4_{Guid.NewGuid():N}");
    var srcDir = Path.Combine(tempRoot, "src");
    var managedDir = Path.Combine(tempRoot, "managed");
    Directory.CreateDirectory(srcDir);
    try
    {
        var pathA = Path.Combine(srcDir, "Lina - A.wav");
        var pathB = Path.Combine(srcDir, "Lina - B.wav");
        await File.WriteAllBytesAsync(pathA, TextLogic.SynthesizeDemoWav([261.63], durationSec: 1.0));
        await File.WriteAllBytesAsync(pathB, TextLogic.SynthesizeDemoWav([329.63], durationSec: 1.0));

        var trackA = new LocalTrack { RecordingId = "rec_aaa11111", Title = "A", Artist = "Lina", Album = "X", DurationMs = 1000, Available = true, FilePath = pathA };
        var trackB = new LocalTrack { RecordingId = "rec_bbb22222", Title = "B", Artist = "Lina", Album = "X", DurationMs = 1000, Available = true, FilePath = pathB };

        // Playlist com A, B, A e uma ausente C.
        var playlist = new ImportList("Viagem", [
            new ImportTrack("A", "Lina", "X", 1000),
            new ImportTrack("B", "Lina", "X", 1000),
            new ImportTrack("A", "Lina", "X", 1000),
            new ImportTrack("C", "Lina", "X", 1000),
        ]).ToDraft();

        var scope = ReplayScope.GuestScopeKey;
        var engine = new OfflineDownloadsEngine(managedDir, new FakeDiskSpaceProvider(1024L * 1024 * 1024));
        engine.GrantConsent(scope);
        engine.SetPlaylistAlwaysOffline(scope, playlist.Id, enabled: true);

        // Inicialmente só A está na biblioteca.
        var r1 = engine.ReconcileAlwaysOffline(scope, [playlist], [trackA]);
        Assert(r1.EnqueuedCount == 1 && r1.Changed, "Deveria enfileirar apenas A inicialmente.");
        await engine.ProcessQueueAsync(scope);

        // Reconciliar novamente sem mudanças não pode criar loop nem re-enfileirar.
        var r1Again = engine.ReconcileAlwaysOffline(scope, [playlist], [trackA]);
        Assert(!r1Again.Changed && r1Again.EnqueuedCount == 0, "Reconciliação repetida deve ser no-op (sem loop).");

        // Biblioteca muda: B entra. Auto-update enfileira apenas B (não duplica A).
        var r2 = engine.ReconcileAlwaysOffline(scope, [playlist], [trackA, trackB]);
        Assert(r2.EnqueuedCount == 1 && r2.Changed, "Quando B entra na biblioteca, deve enfileirar somente B.");
        await engine.ProcessQueueAsync(scope);

        // Resumo preserva 4 ocorrências (A, B, A, C) e deduplica 2 cópias físicas prontas.
        var statuses = engine.BuildPlaylistStatuses(scope, [trackA, trackB], [playlist]);
        Assert(statuses[0].AlwaysOffline && statuses[0].TotalOccurrences == 4 && statuses[0].UniqueMatchedTracks == 2
            && statuses[0].ReadyOffline == 2 && statuses[0].UnmatchedOrDoubt == 1,
            "Resumo de playlist Sempre offline deve preservar repetições e pendências.");

        // Remoção explícita apaga só cópia gerenciada, mantém original e suprime loop de auto-download.
        var rem = engine.RemoveManagedCopy(scope, trackA.RecordingId, suppressForAutoUpdate: true);
        Assert(rem.Removed && File.Exists(pathA), "Remoção gerenciada não pode apagar o arquivo original.");
        Assert(engine.TryResolvePlayableCopyPath(scope, trackA.RecordingId) is null, "Cópia removida não deve mais resolver.");

        var rAfterRemove = engine.ReconcileAlwaysOffline(scope, [playlist], [trackA, trackB]);
        Assert(!rAfterRemove.Changed && rAfterRemove.EnqueuedCount == 0 && rAfterRemove.SkippedSuppressedCount >= 1,
            "Cópia removida explicitamente não pode entrar em loop de re-download automático.");
    }
    finally
    {
        if (Directory.Exists(tempRoot)) Directory.Delete(tempRoot, recursive: true);
    }
});

await RunTest("OfflineDownloads 0.3.0: reinício preserva pendências, isola perfis e toca cópia offline mesmo sem original", async () =>
{
    var tempRoot = Path.Combine(Path.GetTempPath(), $"ouvira_dl_t5_{Guid.NewGuid():N}");
    var srcDir = Path.Combine(tempRoot, "src");
    var managedDir = Path.Combine(tempRoot, "managed");
    Directory.CreateDirectory(srcDir);
    try
    {
        var pathA = Path.Combine(srcDir, "Retorno - Off.wav");
        await File.WriteAllBytesAsync(pathA, TextLogic.SynthesizeDemoWav([293.66, 440.0], durationSec: 1.5));
        await File.WriteAllTextAsync(Path.ChangeExtension(pathA, ".lrc"), "[00:00.00]Toca offline", Encoding.UTF8);
        var pathPending = Path.Combine(srcDir, "Retorno - Pendente.wav");
        await File.WriteAllBytesAsync(pathPending, TextLogic.SynthesizeDemoWav([220.0], durationSec: 1.0));

        var guestScope = ReplayScope.GuestScopeKey;
        var profileScope = ReplayScope.ForAccount(Guid.NewGuid(), Guid.NewGuid(), "Ana", "ana@exemplo").ScopeKey;
        var trackA = new LocalTrack { RecordingId = "rec_off00001", Title = "Off", Artist = "Retorno", Available = true, FilePath = pathA };
        var trackP = new LocalTrack { RecordingId = "rec_pend0001", Title = "Pendente", Artist = "Retorno", Available = true, FilePath = pathPending };

        var engine1 = new OfflineDownloadsEngine(managedDir, new FakeDiskSpaceProvider(1024L * 1024 * 1024));
        engine1.GrantConsent(guestScope);
        engine1.EnqueueTrack(guestScope, trackA);
        await engine1.ProcessQueueAsync(guestScope);

        // Adiciona item pendente e pausa antes de "fechar" o app.
        engine1.PauseQueue(guestScope);
        engine1.EnqueueTrack(guestScope, trackP);
        engine1.SetPlaylistAlwaysOffline(guestScope, "pl_viagem_1", enabled: true);

        // Simula encerramento e persistência JSON.
        var json = JsonSerializer.Serialize(engine1.ExportDocument(), ConnectJson.Options);

        // Apaga o arquivo original de A para simular pasta desconectada/removida após reinício!
        File.Delete(pathA);

        var engine2 = new OfflineDownloadsEngine(managedDir, new FakeDiskSpaceProvider(1024L * 1024 * 1024));
        engine2.LoadDocument(JsonSerializer.Deserialize<OfflineManifestDocument>(json, ConnectJson.Options));

        // Isolamento estrito entre visitante e perfil pessoal.
        Assert(engine2.TryResolvePlayableCopyPath(guestScope, trackA.RecordingId) is not null,
            "Visitante deve resolver cópia offline mesmo após original desaparecer e reiniciar.");
        Assert(engine2.TryResolvePlayableCopyPath(profileScope, trackA.RecordingId) is null,
            "Outro perfil não pode enxergar cópias offline do visitante.");

        // Fallback tracks restauram metadados e letra LRC para reprodução offline sem original.
        var fallbacks = engine2.BuildOfflineFallbackTracks(guestScope, new HashSet<string>(StringComparer.Ordinal));
        Assert(fallbacks.Count == 1 && fallbacks[0].IsOfflineOnlyEntry && fallbacks[0].Lyrics.Count == 1 && File.Exists(fallbacks[0].FilePath),
            "BuildOfflineFallbackTracks deve reconstruir faixa e letra LRC sem original.");

        var summary = engine2.BuildSummary(guestScope, fallbacks);
        Assert(summary.OfflineReadyCount == 1 && summary.SourceMissingButPlayableCount == 1
            && summary.PausedCount == 1 && summary.QueuePaused && summary.AlwaysOfflinePlaylistCount == 1,
            "Resumo após reinício deve refletir cópia órfã tocável, item pausado e playlist Sempre offline.");

        // Corrupção simulada na cópia gerenciada é detectada por VerifyCopies.
        var corruptTarget = engine2.TryResolvePlayableCopyPath(guestScope, trackA.RecordingId)!;
        var bytes = await File.ReadAllBytesAsync(corruptTarget);
        bytes[bytes.Length / 2] ^= 0xFF;
        await File.WriteAllBytesAsync(corruptTarget, bytes);
        var verifyAfterCorrupt = engine2.VerifyCopies(guestScope, verifyHashes: true);
        Assert(verifyAfterCorrupt.CorruptCount == 1 && verifyAfterCorrupt.ValidCount == 0,
            "VerifyCopies deve detectar corrupção por SHA-256.");
    }
    finally
    {
        if (Directory.Exists(tempRoot)) Directory.Delete(tempRoot, recursive: true);
    }
});

await SelectionTests.RunAsync(RunTest, Assert);
await LibraryBackupTests.RunAsync(RunTest, Assert);
await AudioQueueTests.RunAsync(RunTest, Assert);
await ConnectivityTests.RunAsync(RunTest, Assert);
await RecognitionTests.RunAsync(RunTest, Assert);
await NavigationPerformanceTests.RunAsync(RunTest, Assert);
await DistributionTests.RunAsync(RunTest, Assert);

Console.WriteLine($"Resultado: {passed} passou, {failed} falhou.");
return failed == 0 ? 0 : 1;

sealed class FakeDiskSpaceProvider : IDiskSpaceProvider
{
    public long FreeBytes { get; set; }
    public FakeDiskSpaceProvider(long freeBytes) => FreeBytes = freeBytes;
    public long GetFreeBytes(string directoryPath) => FreeBytes;
}

sealed class FakeHttpHandler : HttpMessageHandler
{
    private readonly Func<HttpRequestMessage, CancellationToken, Task<HttpResponseMessage>> _responder;
    public FakeHttpHandler(Func<HttpRequestMessage, CancellationToken, Task<HttpResponseMessage>> responder) => _responder = responder;
    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
        _responder(request, cancellationToken);
}
