using System.Net;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using Ouvira.Windows.Core;

internal static class ConnectivityTests
{
    public static async Task RunAsync(Func<string, Func<Task>, Task> run, Action<bool, string> assert)
    {
        await run("Biblioteca do PC 0.7.0: validação estrita de IPv4 privado RFC1918", () =>
        {
            assert(PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("10.0.0.1")), "10.0.0.1 deve ser aceito.");
            assert(PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("172.16.0.1")), "172.16.0.1 deve ser aceito.");
            assert(PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("172.31.255.254")), "172.31.255.254 deve ser aceito.");
            assert(PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("192.168.1.10")), "192.168.1.10 deve ser aceito.");

            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Loopback), "127.0.0.1 deve ser recusado para LAN.");
            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Any), "0.0.0.0 deve ser recusado.");
            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("169.254.1.2")), "Link-local deve ser recusado.");
            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("172.15.255.255")), "172.15.x deve ser recusado.");
            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("172.32.0.1")), "172.32.x deve ser recusado.");
            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.Parse("8.8.8.8")), "IP público deve ser recusado.");
            assert(!PcLibraryNetwork.IsRfc1918PrivateIpv4(IPAddress.IPv6Loopback), "IPv6 deve ser recusado.");
            return Task.CompletedTask;
        });

        await run("Biblioteca do PC 0.7.0: HTTPS loopback, pin SHA-256, SAN, /v1/pair, /v1/tracks, HEAD/GET/Range/416, substituição e leave", async () =>
        {
            var tempDir = Path.Combine(Path.GetTempPath(), $"ouvira_pc_lib_{Guid.NewGuid():N}");
            Directory.CreateDirectory(tempDir);
            try
            {
                var wavBytes = TextLogic.SynthesizeDemoWav([261.63, 329.63, 392.0], durationSec: 0.5);
                var trackPath = Path.Combine(tempDir, "Lia - Brisa.wav");
                await File.WriteAllBytesAsync(trackPath, wavBytes);

                var replacePath = Path.Combine(tempDir, "Substituida.wav");
                await File.WriteAllBytesAsync(replacePath, wavBytes);

                var now = new DateTimeOffset(2026, 12, 28, 17, 0, 0, TimeSpan.Zero);
                await using var server = new PcLibraryServer(() => now);

                // Recusa loopback sem flag explícita de teste.
                var refusedLoopback = false;
                try
                {
                    await server.StartAsync(IPAddress.Loopback, [new PcLibraryTrackInput(trackPath, "Brisa", "Lia", "", 123000)], port: 0);
                }
                catch (InvalidOperationException)
                {
                    refusedLoopback = true;
                }
                assert(refusedLoopback, "StartAsync deve recusar 127.0.0.1 fora de teste explícito.");

                var snap = await server.StartAsync(
                    IPAddress.Loopback,
                    [
                        new PcLibraryTrackInput(trackPath, "Brisa", "Lia", "", 123000),
                        new PcLibraryTrackInput(replacePath, "Troca", "Teste", "Album", 5000),
                    ],
                    port: 0,
                    allowLoopbackForTests: true);

                assert(snap.IsRunning && snap.TrackCount == 2, "Servidor deveria iniciar com 2 faixas.");
                assert(snap.FingerprintSha256.Length == 64, "Fingerprint SHA-256 deve ter 64 chars hex.");
                assert(snap.ShareUrl == $"https://127.0.0.1:{snap.Port}/#sha256={snap.FingerprintSha256}", "ShareUrl fora do contrato.");
                assert(snap.PairCode is { Length: 8 } && snap.PairCode.All(char.IsAsciiDigit), "Código deve ter 8 dígitos.");

                var pinnedCertVerified = false;
                var sanHasIp = false;
                using var http = CreatePinnedClient(snap.FingerprintSha256, IPAddress.Loopback, cert =>
                {
                    pinnedCertVerified = true;
                    var sanExt = cert.Extensions["2.5.29.17"];
                    if (sanExt is X509SubjectAlternativeNameExtension san)
                    {
                        sanHasIp = san.EnumerateIPAddresses().Any(ip => ip.Equals(IPAddress.Loopback));
                    }
                });
                http.BaseAddress = new Uri($"https://127.0.0.1:{snap.Port}");

                // Sem Bearer -> 401
                using (var unauth = await http.GetAsync("/v1/tracks"))
                {
                    assert(unauth.StatusCode == HttpStatusCode.Unauthorized, "GET /v1/tracks sem Bearer deve retornar 401.");
                    assert(!unauth.Headers.Contains("Set-Cookie"), "Não deve enviar cookies.");
                    assert(!unauth.Headers.Contains("Access-Control-Allow-Origin"), "Não deve enviar CORS.");
                }

                // Corpo inválido / campo extra -> 400
                using (var badPair = await http.PostAsync("/v1/pair",
                    new StringContent("{\"code\":\"12345678\",\"extra\":true}", Encoding.UTF8, "application/json")))
                {
                    assert(badPair.StatusCode == HttpStatusCode.BadRequest, "POST /v1/pair com campo extra deve retornar 400.");
                }

                // Código errado -> 403
                using (var wrongPair = await http.PostAsync("/v1/pair",
                    new StringContent("{\"code\":\"00000000\"}", Encoding.UTF8, "application/json")))
                {
                    assert(wrongPair.StatusCode == HttpStatusCode.Forbidden, "Código incorreto deve retornar 403.");
                }

                // Pareamento válido -> 200 com token 64 hex e expiresIn <= 3600
                string token;
                using (var okPair = await http.PostAsync("/v1/pair",
                    new StringContent($"{{\"code\":\"{snap.PairCode}\"}}", Encoding.UTF8, "application/json")))
                {
                    assert(okPair.StatusCode == HttpStatusCode.OK, "POST /v1/pair válido deve retornar 200.");
                    var raw = await okPair.Content.ReadAsStringAsync();
                    using var doc = JsonDocument.Parse(raw);
                    token = doc.RootElement.GetProperty("token").GetString()!;
                    var expiresIn = doc.RootElement.GetProperty("expiresIn").GetInt32();
                    assert(token.Length == 64, "Token deve ter 64 chars hex (32 bytes).");
                    assert(expiresIn == 3600, $"expiresIn esperado 3600, obtido {expiresIn}.");
                }
                assert(pinnedCertVerified && sanHasIp, "Certificado TLS deve conter SAN IP e bater SHA-256 DER.");

                // Reuso de código -> 403
                using (var reusePair = await http.PostAsync("/v1/pair",
                    new StringContent($"{{\"code\":\"{snap.PairCode}\"}}", Encoding.UTF8, "application/json")))
                {
                    assert(reusePair.StatusCode == HttpStatusCode.Forbidden, "Código de uso único não pode ser reutilizado.");
                }

                // GET /v1/tracks
                string brisaId;
                string trocaId;
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/tracks"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.OK, "GET /v1/tracks deve retornar 200.");
                    var json = await resp.Content.ReadAsStringAsync();
                    assert(!json.Contains(tempDir, StringComparison.OrdinalIgnoreCase) && !json.Contains("trackPath", StringComparison.OrdinalIgnoreCase),
                        "GET /v1/tracks não pode vazar caminhos locais.");
                    using var doc = JsonDocument.Parse(json);
                    var arr = doc.RootElement.GetProperty("tracks");
                    assert(arr.GetArrayLength() == 2, "Deve listar 2 faixas.");
                    var t0 = arr[0];
                    brisaId = t0.GetProperty("id").GetString()!;
                    assert(Guid.TryParseExact(brisaId, "D", out _), "ID deve ser UUID.");
                    assert(t0.GetProperty("title").GetString() == "Brisa", "Título incorreto.");
                    assert(t0.GetProperty("artist").GetString() == "Lia", "Artista incorreto.");
                    assert(t0.GetProperty("album").GetString() == "", "Álbum vazio deve ser serializado.");
                    assert(t0.GetProperty("durationMs").GetInt64() == 123000, "Duração incorreta.");
                    assert(t0.GetProperty("mime").GetString() == "audio/wav", "MIME incorreto.");
                    assert(t0.GetProperty("size").GetInt64() == wavBytes.Length, "Size incorreto.");
                    trocaId = arr[1].GetProperty("id").GetString()!;
                }

                // HEAD /v1/audio/<id>
                using (var req = new HttpRequestMessage(HttpMethod.Head, $"/v1/audio/{brisaId}"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.OK, "HEAD /v1/audio/<id> deve retornar 200.");
                    assert(resp.Content.Headers.ContentLength == wavBytes.Length, "HEAD deve informar Content-Length.");
                    assert(resp.Headers.AcceptRanges.Contains("bytes"), "HEAD deve informar Accept-Ranges: bytes.");
                    var body = await resp.Content.ReadAsByteArrayAsync();
                    assert(body.Length == 0, "HEAD não deve retornar corpo.");
                }

                // GET completo
                using (var req = new HttpRequestMessage(HttpMethod.Get, $"/v1/audio/{brisaId}"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.OK, "GET completo deve retornar 200.");
                    var body = await resp.Content.ReadAsByteArrayAsync();
                    assert(body.SequenceEqual(wavBytes), "Conteúdo completo deve bater byte a byte.");
                }

                // Range 0-99 -> 206
                using (var req = new HttpRequestMessage(HttpMethod.Get, $"/v1/audio/{brisaId}"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    req.Headers.Range = new RangeHeaderValue(0, 99);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.PartialContent, "Range válido deve retornar 206.");
                    assert(resp.Content.Headers.ContentRange?.From == 0 && resp.Content.Headers.ContentRange?.To == 99
                        && resp.Content.Headers.ContentRange?.Length == wavBytes.Length, "Content-Range inválido.");
                    var body = await resp.Content.ReadAsByteArrayAsync();
                    assert(body.Length == 100 && body.SequenceEqual(wavBytes.Take(100)), "Bytes do Range 0-99 incorretos.");
                }

                // Range sufixo -16 -> 206
                using (var req = new HttpRequestMessage(HttpMethod.Get, $"/v1/audio/{brisaId}"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    req.Headers.TryAddWithoutValidation("Range", "bytes=-16");
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.PartialContent, "Range sufixo deve retornar 206.");
                    var body = await resp.Content.ReadAsByteArrayAsync();
                    assert(body.Length == 16 && body.SequenceEqual(wavBytes.TakeLast(16)), "Bytes do Range -16 incorretos.");
                }

                // Range inválido / múltiplas faixas -> 416
                foreach (var badRange in new[] { $"bytes={wavBytes.Length}-", "bytes=50-10", "bytes=0-1, 2-3", "bytes=-0" })
                {
                    using var req = new HttpRequestMessage(HttpMethod.Get, $"/v1/audio/{brisaId}");
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    req.Headers.TryAddWithoutValidation("Range", badRange);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.RequestedRangeNotSatisfiable, $"Range inválido '{badRange}' deve retornar 416.");
                }

                // Traversal / não-UUID
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/audio/not-a-uuid"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.NotFound, "ID não-UUID deve retornar 404.");
                }
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/audio/../secret"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode is HttpStatusCode.BadRequest or HttpStatusCode.NotFound, "Tentativa de traversal deve ser recusada.");
                }

                // Arquivo substituído deve ser recusado (404)
                var replacementTemp = Path.Combine(tempDir, "temp_swap.wav");
                var otherBytes = wavBytes.ToArray();
                otherBytes[^1] ^= 0xFF;
                await File.WriteAllBytesAsync(replacementTemp, otherBytes);
                File.Move(replacementTemp, replacePath, overwrite: true);
                using (var req = new HttpRequestMessage(HttpMethod.Get, $"/v1/audio/{trocaId}"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.NotFound, "Arquivo substituído deve ser recusado com 404.");
                }

                // POST /v1/leave encerra vínculo
                using (var req = new HttpRequestMessage(HttpMethod.Post, "/v1/leave"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    req.Content = new StringContent("{}", Encoding.UTF8, "application/json");
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.OK, "POST /v1/leave deve retornar 200.");
                    var body = await resp.Content.ReadAsStringAsync();
                    assert(body.Contains("\"ok\":true", StringComparison.Ordinal), "POST /v1/leave deve retornar {\"ok\":true}.");
                }
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/tracks"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var resp = await http.SendAsync(req);
                    assert(resp.StatusCode == HttpStatusCode.Unauthorized, "Token após leave deve retornar 401.");
                }
            }
            finally
            {
                if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true);
            }
        });

        await run("Biblioteca do PC 0.7.0: expiração de código (120 s), token (3600 s), revogação e limite 429", async () =>
        {
            var tempDir = Path.Combine(Path.GetTempPath(), $"ouvira_pc_exp_{Guid.NewGuid():N}");
            Directory.CreateDirectory(tempDir);
            try
            {
                var trackPath = Path.Combine(tempDir, "Faixa.wav");
                await File.WriteAllBytesAsync(trackPath, TextLogic.SynthesizeDemoWav([440.0], durationSec: 0.25));

                var now = new DateTimeOffset(2026, 12, 28, 18, 0, 0, TimeSpan.Zero);
                await using var server = new PcLibraryServer(() => now);
                var snap = await server.StartAsync(
                    IPAddress.Loopback,
                    [new PcLibraryTrackInput(trackPath, "Faixa", "Art", "", 250)],
                    port: 0,
                    allowLoopbackForTests: true);

                using var http = CreatePinnedClient(snap.FingerprintSha256, IPAddress.Loopback, null);
                http.BaseAddress = new Uri($"https://127.0.0.1:{snap.Port}");

                // Código vence em 120 s
                var expiredCode = snap.PairCode!;
                now = now.AddSeconds(121);
                using (var r = await http.PostAsync("/v1/pair",
                    new StringContent($"{{\"code\":\"{expiredCode}\"}}", Encoding.UTF8, "application/json")))
                {
                    assert(r.StatusCode == HttpStatusCode.Forbidden, "Código expirado após 120 s deve retornar 403.");
                }

                // Regenera e pareia
                var freshCode = server.RegeneratePairCode();
                string token;
                using (var r = await http.PostAsync("/v1/pair",
                    new StringContent($"{{\"code\":\"{freshCode.Code}\"}}", Encoding.UTF8, "application/json")))
                {
                    assert(r.StatusCode == HttpStatusCode.OK, "Novo código válido deve parear.");
                    using var doc = JsonDocument.Parse(await r.Content.ReadAsStringAsync());
                    token = doc.RootElement.GetProperty("token").GetString()!;
                }

                // Revogação imediata
                var revokedCount = server.RevokeAllTokens();
                assert(revokedCount == 1, "Deveria revogar 1 token ativo.");
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/tracks"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var r = await http.SendAsync(req);
                    assert(r.StatusCode == HttpStatusCode.Unauthorized, "Token revogado deve retornar 401.");
                }

                // Rate limit 429 (avança janela > 60 s, depois dispara 6 tentativas)
                now = now.AddSeconds(61);
                HttpStatusCode lastStatus = HttpStatusCode.OK;
                for (var i = 0; i < 6; i++)
                {
                    using var r = await http.PostAsync("/v1/pair",
                        new StringContent("{\"code\":\"11111111\"}", Encoding.UTF8, "application/json"));
                    lastStatus = r.StatusCode;
                }
                assert(lastStatus == HttpStatusCode.TooManyRequests, "6ª tentativa em 60 s deve retornar 429.");

                // Expiração da sessão (2 h)
                now = now.AddSeconds(61);
                var code2 = server.RegeneratePairCode();
                string token2;
                using (var r = await http.PostAsync("/v1/pair",
                    new StringContent($"{{\"code\":\"{code2.Code}\"}}", Encoding.UTF8, "application/json")))
                {
                    assert(r.StatusCode == HttpStatusCode.OK, "Deveria parear após janela de rate limit.");
                    using var doc = JsonDocument.Parse(await r.Content.ReadAsStringAsync());
                    token2 = doc.RootElement.GetProperty("token").GetString()!;
                }

                now = now.AddSeconds(3601);
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/tracks"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token2);
                    using var r = await http.SendAsync(req);
                    assert(r.StatusCode == HttpStatusCode.Unauthorized, "Token expirado após 3600 s deve retornar 401.");
                }

                now = now.AddHours(2);
                assert(!server.IsRunning, "Sessão deve estar encerrada após 2 horas.");
            }
            finally
            {
                if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true);
            }
        });

        await run("Biblioteca do PC 0.7.0: revogação encerra stream de áudio ativo imediatamente", async () =>
        {
            var tempDir = Path.Combine(Path.GetTempPath(), $"ouvira_pc_stream_{Guid.NewGuid():N}");
            Directory.CreateDirectory(tempDir);
            try
            {
                // Arquivo ~4 MB para garantir streaming em vários chunks
                var bigPath = Path.Combine(tempDir, "Longa.wav");
                var bigBytes = new byte[4 * 1024 * 1024];
                RandomNumberGenerator.Fill(bigBytes);
                await File.WriteAllBytesAsync(bigPath, bigBytes);

                await using var server = new PcLibraryServer();
                var snap = await server.StartAsync(
                    IPAddress.Loopback,
                    [new PcLibraryTrackInput(bigPath, "Longa", "Art", "", 60000)],
                    port: 0,
                    allowLoopbackForTests: true);

                using var http = CreatePinnedClient(snap.FingerprintSha256, IPAddress.Loopback, null);
                http.BaseAddress = new Uri($"https://127.0.0.1:{snap.Port}");

                string token;
                using (var r = await http.PostAsync("/v1/pair",
                    new StringContent($"{{\"code\":\"{snap.PairCode}\"}}", Encoding.UTF8, "application/json")))
                {
                    using var doc = JsonDocument.Parse(await r.Content.ReadAsStringAsync());
                    token = doc.RootElement.GetProperty("token").GetString()!;
                }

                string id;
                using (var req = new HttpRequestMessage(HttpMethod.Get, "/v1/tracks"))
                {
                    req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                    using var r = await http.SendAsync(req);
                    using var doc = JsonDocument.Parse(await r.Content.ReadAsStringAsync());
                    id = doc.RootElement.GetProperty("tracks")[0].GetProperty("id").GetString()!;
                }

                using var streamReq = new HttpRequestMessage(HttpMethod.Get, $"/v1/audio/{id}");
                streamReq.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                using var streamResp = await http.SendAsync(streamReq, HttpCompletionOption.ResponseHeadersRead);
                assert(streamResp.StatusCode == HttpStatusCode.OK, "Stream deve iniciar com 200.");

                await using var bodyStream = await streamResp.Content.ReadAsStreamAsync();
                var buf = new byte[1024];
                var firstRead = await bodyStream.ReadAsync(buf);
                assert(firstRead > 0, "Deve ler primeiros bytes do stream.");

                // Revoga enquanto o stream ainda está aberto!
                server.RevokeAllTokens();

                var aborted = false;
                try
                {
                    var total = firstRead;
                    while (true)
                    {
                        var n = await bodyStream.ReadAsync(buf);
                        if (n == 0) break;
                        total += n;
                    }
                    aborted = total < bigBytes.Length;
                }
                catch
                {
                    aborted = true;
                }
                assert(aborted, "Revogação deve interromper o stream ativo antes do fim do arquivo.");
                await server.StopAsync();
            }
            finally
            {
                if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true);
            }
        });

        await run("Seleção para amigos v1 (.ouvira.json): formato exato, limites, privacidade e proteção da fila A–B–A", () =>
        {
            const string example = "{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Encontro\",\"items\":[{\"title\":\"Brisa\",\"artist\":\"Lia\",\"album\":\"\",\"durationMs\":123000}]}";
            var parsed = FriendSelectionCodec.Parse(example);
            assert(parsed.Format == "ouvira-selection" && parsed.Version == 1 && parsed.Name == "Encontro" && parsed.Body.Items.Count == 1,
                "Exemplo oficial do contrato 0.7.0 deve ser aceito.");
            assert(FriendSelectionCodec.Serialize(parsed) == example, "Round-trip deve produzir JSON exato.");

            var trackA = new LocalTrack { RecordingId = "rec_a", Title = "Brisa", Artist = "Lia", Album = "", DurationMs = 123_000, Available = true, FilePath = @"C:\privado\a.mp3" };
            var trackB = new LocalTrack { RecordingId = "rec_b", Title = "Mar", Artist = "Duo", Album = "Sol", DurationMs = 180_000, Available = true, FilePath = @"C:\privado\b.mp3" };
            var trackC = new LocalTrack { RecordingId = "rec_c", Title = "Original", Artist = "Zé", Album = "", DurationMs = 90_000, Available = true, FilePath = @"C:\privado\c.mp3" };

            var q = new PlayerQueueEngine();
            q.SetQueue([trackA, trackB, trackA], startIndex: 0);
            var exportPreview = FriendSelectionCodec.BuildExportPreview("Encontro", q.Queue);
            assert(exportPreview.Selection.Body.Items.Count == 3, "Exportação deve preservar A–B–A.");
            assert(!exportPreview.Json.Contains(@"C:\privado", StringComparison.OrdinalIgnoreCase) && !exportPreview.Json.Contains("rec_a", StringComparison.Ordinal),
                "Exportação nunca pode incluir caminho ou ID interno.");

            // Rejeições estritas
            void ExpectInvalid(Action action, string msg)
            {
                var threw = false;
                try { action(); } catch (SyncValidationException) { threw = true; }
                assert(threw, msg);
            }

            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"other\",\"version\":1,\"name\":\"Ok\",\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1}]}"), "Formato errado deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":2,\"name\":\"Ok\",\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1}]}"), "Versão 2 deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Ok\",\"extra\":1,\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1}]}"), "Campo extra na raiz deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Ok\",\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1,\"id\":\"x\"}]}"), "Campo extra no item deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"contato@a.com\",\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1}]}"), "E-mail no nome deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Ok\",\"items\":[{\"title\":\"https://evil.test/a.mp3\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1}]}"), "URL no título deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Ok\",\"items\":[{\"title\":\"C:\\\\musicas\\\\a.mp3\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1}]}"), "Caminho no título deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Ok\",\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":604800001}]}"), "Duração acima do limite deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Ok\",\"items\":[{\"title\":\"A\",\"artist\":\"\",\"album\":\"\",\"durationMs\":1.5}]}"), "Duração fracionária deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.ParseUtf8Bytes([0xFF, 0xFE, 0x00]), "UTF-8 inválido deve falhar.");
            ExpectInvalid(() => FriendSelectionCodec.Parse(new string(' ', FriendSelectionCodec.MaxFileBytes + 1)), "Arquivo acima de 256 KiB deve falhar.");

            // Prévia + proteção da fila: ausência bloqueia e preserva fila anterior
            var queueToProtect = new PlayerQueueEngine();
            queueToProtect.SetQueue([trackC], startIndex: 0);
            var missingSel = FriendSelectionCodec.Parse("{\"format\":\"ouvira-selection\",\"version\":1,\"name\":\"Faltando\",\"items\":[{\"title\":\"Brisa\",\"artist\":\"Lia\",\"album\":\"\",\"durationMs\":123000},{\"title\":\"Inexistente\",\"artist\":\"X\",\"album\":\"\",\"durationMs\":1000}]}");
            var missingPreview = FriendSelectionCodec.MatchAgainstLibrary(missingSel, [trackA, trackB, trackC]);
            assert(!missingPreview.CanApplyCleanly && missingPreview.MatchedCount == 1 && missingPreview.UnavailableCount == 1,
                "Prévia deve acusar ausência.");
            var blocked = queueToProtect.ApplySharedSelection(missingSel.ToSelectionDetail(), [trackA, trackB, trackC], confirmed: true);
            assert(!blocked.Applied && queueToProtect.Queue.Count == 1 && queueToProtect.Queue[0].RecordingId == "rec_c",
                "Ausência deve bloquear troca e preservar fila atual.");

            // Ambiguidade bloqueia
            var trackADup = new LocalTrack { RecordingId = "rec_a2", Title = "Brisa", Artist = "Lia", Album = "", DurationMs = 123_000, Available = true };
            var ambigPreview = FriendSelectionCodec.MatchAgainstLibrary(parsed, [trackA, trackADup]);
            assert(!ambigPreview.CanApplyCleanly && ambigPreview.AmbiguousCount == 1, "Prévia deve acusar ambiguidade.");

            // Todas OK + confirmação -> substitui fila preservando anterior e A–B–A
            var importedAba = FriendSelectionCodec.Parse(exportPreview.Json);
            var applied = queueToProtect.ApplySharedSelection(
                importedAba.ToSelectionDetail(),
                [trackA, trackB, trackC],
                confirmed: true,
                saveCurrentLabel: "Antes de amigos");
            assert(applied.Applied && queueToProtect.Queue.Select(x => x.RecordingId).SequenceEqual(["rec_a", "rec_b", "rec_a"]),
                "Importação confirmada deve preservar ordem A–B–A.");
            assert(queueToProtect.SavedSessions.Count == 1, "Fila anterior deve ser preservada em Sessões.");
            queueToProtect.RestoreSnapshot();
            assert(queueToProtect.Queue.Single().RecordingId == "rec_c", "Fila anterior restaurada deve ser a original.");

            return Task.CompletedTask;
        });
    }

    private static HttpClient CreatePinnedClient(string expectedSha256Hex, IPAddress expectedIp, Action<X509Certificate2>? inspectCert)
    {
        var handler = new SocketsHttpHandler
        {
            AllowAutoRedirect = false,
            UseCookies = false,
            SslOptions = new SslClientAuthenticationOptions
            {
                RemoteCertificateValidationCallback = (_, certObj, _, _) =>
                {
                    if (certObj is null) return false;
                    using var cert = new X509Certificate2(certObj);
                    inspectCert?.Invoke(cert);
                    var actualHex = Convert.ToHexStringLower(SHA256.HashData(cert.RawData));
                    if (!string.Equals(actualHex, expectedSha256Hex, StringComparison.Ordinal)) return false;

                    var sanExt = cert.Extensions["2.5.29.17"] as X509SubjectAlternativeNameExtension;
                    return sanExt is not null && sanExt.EnumerateIPAddresses().Any(ip => ip.Equals(expectedIp));
                },
            },
        };
        return new HttpClient(handler);
    }
}
