using System.Buffers.Binary;
using System.Net;
using System.Net.Http.Headers;
using System.Text;
using Ouvira.Windows.Core;

internal static class RecognitionTests
{
    public static async Task RunAsync(Func<string, Func<Task>, Task> run, Action<bool, string> assert)
    {
        await run("Reconhecimento 0.8.0: impressão binária versionada, compacta, vazia em silêncio e sem PCM", () =>
        {
            var shortPcm = new float[AcousticMatcher.TargetSampleRate / 2];
            assert(AcousticMatcher.Fingerprint(shortPcm).Length == 0, "Áudio curto (<1.5s) deve gerar impressão vazia.");

            var silent = new float[AcousticMatcher.TargetSampleRate * 4];
            assert(AcousticMatcher.Fingerprint(silent).Length == 0, "Silêncio deve gerar impressão vazia.");

            var sig = SynthesizeComplexSignal(seed: 101, durationSec: 8.0);
            var fp1 = AcousticMatcher.Fingerprint(sig);
            var fp2 = AcousticMatcher.Fingerprint(sig);
            assert(fp1.Length > 12 && fp1.SequenceEqual(fp2), "Impressão deve ser determinística e não vazia.");
            assert(Encoding.ASCII.GetString(fp1, 0, 4) == "OVAF" && fp1[4] == 1, "Cabeçalho versionado OVAF v1 ausente.");
            assert(fp1.Length < sig.Length * sizeof(float) / 2, "Impressão deve ser bem mais compacta que o PCM bruto.");
            assert(AcousticMatcher.TryValidateFingerprint(fp1, out var frames, out var pairs) && frames > 0 && pairs > 0,
                "Validação da impressão gerada falhou.");

            // Tolerância a truncamento e corrupção sem exceção.
            assert(!AcousticMatcher.TryValidateFingerprint(fp1[..5], out _, out _), "Impressão truncada deve ser recusada.");
            assert(!AcousticMatcher.TryValidateFingerprint(fp1[..(fp1.Length - 3)], out _, out _), "Tamanho desalinhado deve ser recusado.");
            var badVersion = (byte[])fp1.Clone();
            badVersion[4] = 99;
            assert(!AcousticMatcher.TryValidateFingerprint(badVersion, out _, out _), "Versão desconhecida deve ser recusada.");

            var corruptedRes = AcousticMatcher.Recognize(sig, new Dictionary<string, byte[]>
            {
                ["truncada"] = fp1[..7],
                ["versao_ruim"] = badVersion,
                ["vazia"] = [],
            });
            assert(corruptedRes.Status == AcousticRecognitionStatus.NoMatch, "Impressões corrompidas não devem gerar crash nem falso positivo.");
            return Task.CompletedTask;
        });

        await run("Reconhecimento 0.8.0: identifica trecho deslocado, ruído leve e escala de amplitude", () =>
        {
            var refA = SynthesizeComplexSignal(seed: 1, durationSec: 12.0);
            var refB = SynthesizeComplexSignal(seed: 2, durationSec: 12.0);
            var refC = SynthesizeComplexSignal(seed: 3, durationSec: 12.0);

            var refs = new Dictionary<string, byte[]>
            {
                ["rec_ref_a"] = AcousticMatcher.Fingerprint(refA),
                ["rec_ref_b"] = AcousticMatcher.Fingerprint(refB),
                ["rec_ref_c"] = AcousticMatcher.Fingerprint(refC),
            };

            // Trecho deslocado em 3.5 s com duração de 5.0 s, volume reduzido e pequeno ruído determinístico.
            var offsetSec = 3.5;
            var snippetSec = 5.0;
            var offsetSamples = (int)(offsetSec * AcousticMatcher.TargetSampleRate);
            var snippetSamples = (int)(snippetSec * AcousticMatcher.TargetSampleRate);
            var snippet = new float[snippetSamples];
            var rng = new Random(999);
            for (var i = 0; i < snippetSamples; i++)
            {
                var noise = (float)((rng.NextDouble() * 2.0 - 1.0) * 0.015);
                snippet[i] = Math.Clamp(refB[offsetSamples + i] * 0.55f + noise, -1f, 1f);
            }

            var result = AcousticMatcher.Recognize(snippet, refs);
            assert(result.Status == AcousticRecognitionStatus.Matched, $"Esperava Matched, recebeu {result.Status}: {result.Message}");
            assert(result.Matches.Count >= 1 && result.Matches[0].Id == "rec_ref_b", $"Esperava rec_ref_b, obteve {result.Matches.FirstOrDefault()?.Id}.");
            var expectedOffsetMs = (long)(offsetSec * 1000);
            assert(Math.Abs(result.Matches[0].OffsetMs - expectedOffsetMs) <= 250,
                $"Deslocamento esperado ~{expectedOffsetMs} ms, obtido {result.Matches[0].OffsetMs} ms.");
            return Task.CompletedTask;
        });

        await run("Reconhecimento 0.8.0: recusa referências ambíguas e sinal não relacionado", () =>
        {
            var refA = SynthesizeComplexSignal(seed: 10, durationSec: 10.0);
            var refClone = (float[])refA.Clone();
            var unrelated = SynthesizeComplexSignal(seed: 77, durationSec: 6.0);

            var ambiguousRefs = new Dictionary<string, byte[]>
            {
                ["rec_dup_1"] = AcousticMatcher.Fingerprint(refA),
                ["rec_dup_2"] = AcousticMatcher.Fingerprint(refClone),
            };
            var snippet = refA.AsSpan(AcousticMatcher.TargetSampleRate * 2, AcousticMatcher.TargetSampleRate * 5).ToArray();
            var ambRes = AcousticMatcher.Recognize(snippet, ambiguousRefs);
            assert(ambRes.Status == AcousticRecognitionStatus.Ambiguous, $"Referências idênticas devem resultar em Ambiguous, obteve {ambRes.Status}.");
            assert(AcousticMatcher.Identify(snippet, ambiguousRefs).Count == 0, "Identify() deve abster-se quando houver ambiguidade.");

            var onlyA = new Dictionary<string, byte[]> { ["rec_only_a"] = AcousticMatcher.Fingerprint(refA) };
            var missRes = AcousticMatcher.Recognize(unrelated, onlyA);
            assert(missRes.Status == AcousticRecognitionStatus.NoMatch, $"Sinal distinto não deve gerar falso positivo, obteve {missRes.Status}.");
            return Task.CompletedTask;
        });

        await run("WavPcmReader 0.8.0: PCM 16/24 bits, float 32 bits, estéreo, chunk extra e reamostragem", () =>
        {
            var wav16 = TextLogic.SynthesizeDemoWav([261.63, 392.0, 523.25], durationSec: 2.0, sampleRate: 22050);
            var mono11k = WavPcmReader.DecodeToMono11025(wav16, maxSeconds: 10);
            assert(Math.Abs(mono11k.Length - AcousticMatcher.TargetSampleRate * 2) <= 20, "Reamostragem 22050 -> 11025 Hz incorreta.");

            var wavStereo24 = BuildSyntheticWav(channels: 2, sampleRate: 44100, bitsPerSample: 24, ieeeFloat: false, seconds: 1.5, includeJunkChunk: true);
            var dec24 = WavPcmReader.DecodeToMono11025(wavStereo24, maxSeconds: 10);
            assert(Math.Abs(dec24.Length - (int)(AcousticMatcher.TargetSampleRate * 1.5)) <= 20, "WAV estéreo 24 bits com chunk JUNK falhou.");

            var wavFloat = BuildSyntheticWav(channels: 1, sampleRate: 16000, bitsPerSample: 32, ieeeFloat: true, seconds: 1.0, includeJunkChunk: false);
            var decF = WavPcmReader.DecodeToMono11025(wavFloat, maxSeconds: 10);
            assert(Math.Abs(decF.Length - AcousticMatcher.TargetSampleRate) <= 20, "WAV IEEE float 32 bits falhou.");

            var badRejected = false;
            try { _ = WavPcmReader.DecodeToMono11025("NAO_E_WAV_0123456789012345678901234567890123456"u8); }
            catch (InvalidDataException) { badRejected = true; }
            assert(badRejected, "WAV inválido deve lançar InvalidDataException.");
            return Task.CompletedTask;
        });

        await run("Privacidade, sugestões e links oficiais 0.8.0: sanitização estrita e allowlist HTTPS", () =>
        {
            var dirty = @"C:\Users\segredo\faixa.mp3 https://evil.test/x pessoa@exemplo.com rec_deadbeef 123e4567-e89b-12d3-a456-426614174000 token=abc123 Brisa de Verão - Lia Prado.mp3";
            var clean = RecognitionPrivacySanitizer.SanitizeQuery(dirty);
            assert(clean.HadRemovedData, "Deveria sinalizar remoção de dados privados.");
            assert(!clean.Query.Contains(@"C:\", StringComparison.OrdinalIgnoreCase), "Caminho Windows vazou.");
            assert(!clean.Query.Contains("evil.test", StringComparison.OrdinalIgnoreCase), "URL vazou.");
            assert(!clean.Query.Contains("@", StringComparison.Ordinal), "E-mail vazou.");
            assert(!clean.Query.Contains("rec_deadbeef", StringComparison.OrdinalIgnoreCase), "ID interno vazou.");
            assert(!clean.Query.Contains("123e4567", StringComparison.OrdinalIgnoreCase), "UUID vazou.");
            assert(!clean.Query.Contains("abc123", StringComparison.OrdinalIgnoreCase), "Token vazou.");
            assert(!clean.Query.EndsWith(".mp3", StringComparison.OrdinalIgnoreCase), "Extensão privada vazou.");
            assert(clean.Query.Contains("Brisa de Verão", StringComparison.Ordinal), "Termo público deveria ser preservado.");

            var suggestion = FilenameMetadataSuggester.Suggest(@"C:\pasta\07 - Ana Costa - Noite Clara.flac", "Acústico");
            assert(suggestion.Title == "Noite Clara" && suggestion.Artist == "Ana Costa" && suggestion.Album == "Acústico",
                "Sugestão local pelo nome do arquivo incorreta.");

            var mb = OfficialServiceLinks.BuildPreview(OfficialMusicService.MusicBrainz, "Brisa de Verão Lia");
            var sp = OfficialServiceLinks.BuildPreview(OfficialMusicService.Spotify, "Brisa de Verão Lia");
            var yt = OfficialServiceLinks.BuildPreview(OfficialMusicService.YouTubeMusic, "Brisa de Verão Lia");
            assert(mb.Url.StartsWith("https://musicbrainz.org/search?", StringComparison.Ordinal), "Link MusicBrainz inválido.");
            assert(sp.Url.StartsWith("https://open.spotify.com/search/", StringComparison.Ordinal), "Link Spotify inválido.");
            assert(yt.Url.StartsWith("https://music.youtube.com/search?q=", StringComparison.Ordinal), "Link YouTube Music inválido.");
            assert(mb.DisclosureText.Contains("musicbrainz.org", StringComparison.Ordinal), "Prévia deve identificar o destino.");

            assert(!OfficialServiceLinks.IsAllowedOfficialHttpsUrl("http://open.spotify.com/search/test"), "HTTP inseguro deve ser recusado.");
            assert(!OfficialServiceLinks.IsAllowedOfficialHttpsUrl("https://evil.example/search?q=test"), "Domínio arbitrário deve ser recusado.");
            assert(!OfficialServiceLinks.IsAllowedOfficialHttpsUrl("https://user:pass@open.spotify.com/search/test"), "Credenciais na URL devem ser recusadas.");
            return Task.CompletedTask;
        });

        await run("MusicBrainzClient 0.8.0: HTTPS, User-Agent oficial, 1 req/s, sem retry automático e bloqueio de redirect", async () =>
        {
            var now = new DateTimeOffset(2026, 12, 28, 18, 0, 0, TimeSpan.Zero);
            var delays = new List<TimeSpan>();
            var callCount = 0;
            var mode = "ok";
            string? seenUserAgent = null;
            var mbidRec = "11111111-2222-3333-4444-555555555555";
            var mbidRel = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

            var handler = new FakeMbHandler(req =>
            {
                callCount++;
                seenUserAgent = req.Headers.UserAgent.ToString();
                assert(req.RequestUri!.Scheme == "https" && req.RequestUri.Host == "musicbrainz.org", "Consulta deve ir apenas para HTTPS musicbrainz.org.");

                if (mode == "503")
                    return new HttpResponseMessage(HttpStatusCode.ServiceUnavailable) { Content = new StringContent("{}", Encoding.UTF8, "application/json") };
                if (mode == "redirect")
                    return new HttpResponseMessage(HttpStatusCode.Found) { Headers = { Location = new Uri("https://evil.test/x") } };

                var json = $$"""
                {
                  "recordings": [
                    {
                      "id": "{{mbidRec}}",
                      "title": "Brisa",
                      "length": 185000,
                      "artist-credit": [{ "name": "Lia Prado" }],
                      "releases": [{ "id": "{{mbidRel}}", "title": "Mar Aberto", "date": "2024-05-01" }]
                    }
                  ]
                }
                """;
                return new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StringContent(json, Encoding.UTF8, "application/json"),
                };
            });

            using var http = new HttpClient(handler);
            var client = new MusicBrainzClient(http, () => now, (span, _) => { delays.Add(span); now += span; return Task.CompletedTask; });

            var first = await client.SearchRecordingsAsync("Brisa Lia", limit: 5);
            assert(seenUserAgent == OuviraVersionInfo.MusicBrainzUserAgent, $"User-Agent incorreto: {seenUserAgent}");
            assert(first.Count == 1 && first[0].Title == "Brisa" && first[0].Artist == "Lia Prado" && first[0].Album == "Mar Aberto",
                "Parse JSON do MusicBrainz falhou.");
            assert(first[0].ReleaseMbid == mbidRel && first[0].ReleaseYear == "2024", "Metadados do release MBID incorretos.");

            // Segunda chamada imediata deve aguardar 1 segundo.
            _ = await client.SearchRecordingsAsync("Outra", limit: 5);
            assert(delays.Count == 1 && delays[0] >= TimeSpan.FromSeconds(1), "Rate limit de 1 req/s não foi aplicado.");

            // Erro 503 nunca deve repetir automaticamente.
            mode = "503";
            var before503 = callCount;
            var threw503 = false;
            try { _ = await client.SearchRecordingsAsync("Teste503"); }
            catch (MusicBrainzException ex) when (ex.StatusCode == 503) { threw503 = true; }
            assert(threw503 && callCount == before503 + 1, "Erro 503 não pode disparar retry automático.");

            // Redirect deve ser bloqueado.
            mode = "redirect";
            var threwRedir = false;
            try { _ = await client.SearchRecordingsAsync("TesteRedir"); }
            catch (MusicBrainzException ex) when (ex.StatusCode == 302) { threwRedir = true; }
            assert(threwRedir, "Redirecionamento no MusicBrainz deve ser bloqueado.");
        });

        await run("CoverArtArchive 0.8.0: MBID válido, redirect restrito HTTPS, magic bytes e limites", async () =>
        {
            var mbid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
            var png = BuildTinyPng(width: 64, height: 64);
            var mode = "ok_redirect";

            var handler = new FakeMbHandler(req =>
            {
                if (req.RequestUri!.Host == "coverartarchive.org")
                {
                    if (mode == "evil_redirect")
                        return new HttpResponseMessage(HttpStatusCode.Redirect) { Headers = { Location = new Uri("https://evil.example/cover.png") } };
                    if (mode == "http_redirect")
                        return new HttpResponseMessage(HttpStatusCode.Redirect) { Headers = { Location = new Uri("http://ia800000.us.archive.org/cover.png") } };
                    return new HttpResponseMessage(HttpStatusCode.TemporaryRedirect)
                    {
                        Headers = { Location = new Uri("https://ia800000.us.archive.org/20/items/mbid/front.png") },
                    };
                }

                if (mode == "bad_mime")
                    return new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(png) { Headers = { ContentType = new MediaTypeHeaderValue("text/html") } } };
                if (mode == "fake_png")
                    return new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(new byte[64]) { Headers = { ContentType = new MediaTypeHeaderValue("image/png") } } };

                return new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new ByteArrayContent(png) { Headers = { ContentType = new MediaTypeHeaderValue("image/png") } },
                };
            });

            using var http = new HttpClient(handler);
            var client = new CoverArtClient(http);

            var badMbid = false;
            try { _ = await client.FetchFrontCoverAsync("../etc/passwd"); } catch (MusicBrainzException) { badMbid = true; }
            assert(badMbid, "MBID inválido deve ser recusado.");

            var art = await client.FetchFrontCoverAsync(mbid);
            assert(art.Width == 64 && art.Height == 64 && art.ContentType == "image/png", "Capa válida via redirect archive.org falhou.");

            mode = "evil_redirect";
            var blockedEvil = false;
            try { _ = await client.FetchFrontCoverAsync(mbid); } catch (MusicBrainzException) { blockedEvil = true; }
            assert(blockedEvil, "Redirect para host externo deve ser bloqueado.");

            mode = "http_redirect";
            var blockedHttp = false;
            try { _ = await client.FetchFrontCoverAsync(mbid); } catch (MusicBrainzException) { blockedHttp = true; }
            assert(blockedHttp, "Redirect HTTP sem TLS deve ser bloqueado.");

            mode = "bad_mime";
            var blockedMime = false;
            try { _ = await client.FetchFrontCoverAsync(mbid); } catch (MusicBrainzException) { blockedMime = true; }
            assert(blockedMime, "MIME inválido deve ser recusado.");

            mode = "fake_png";
            var blockedFake = false;
            try { _ = await client.FetchFrontCoverAsync(mbid); } catch (MusicBrainzException) { blockedFake = true; }
            assert(blockedFake, "Bytes falsos com MIME image/png devem ser recusados.");

            var hugePng = BuildTinyPng(width: 5000, height: 5000);
            assert(!CoverArtValidator.TryValidateImage(hugePng, "image/png", out _, out _, out _, out _),
                "Dimensões acima de 4096×4096 devem ser recusadas.");
        });

        await run("RecognitionScopePolicy 0.8.0: perfil protegido bloqueia reconhecimento e consultas externas", () =>
        {
            var policy = new RecognitionScopePolicy();
            assert(policy.CanUseRecognition("guest") && policy.CanUseExternalServices("guest"), "Visitante padrão deve permitir acesso com consentimento.");

            policy.SetProtected("acct_kids", true);
            assert(!policy.CanUseRecognition("acct_kids") && !policy.CanUseExternalServices("acct_kids"),
                "Perfil protegido deve bloquear reconhecimento e consultas externas.");
            assert(policy.CanUseRecognition("guest"), "Bloqueio de um perfil não deve afetar outros.");

            policy.SetProtected("acct_kids", false);
            assert(policy.CanUseRecognition("acct_kids") && policy.CanUseExternalServices("acct_kids"),
                "Desbloqueio explícito deve restaurar acesso.");
            return Task.CompletedTask;
        });
    }

    private static float[] SynthesizeComplexSignal(int seed, double durationSec)
    {
        var rng = new Random(seed);
        var sr = AcousticMatcher.TargetSampleRate;
        var count = (int)(durationSec * sr);
        var data = new float[count];
        var segmentLen = sr / 2; // muda acorde a cada 0.5 s
        var segments = (count + segmentLen - 1) / segmentLen;
        var freqs = new double[segments, 3];
        for (var s = 0; s < segments; s++)
        {
            freqs[s, 0] = 180 + rng.NextDouble() * 420;
            freqs[s, 1] = 650 + rng.NextDouble() * 950;
            freqs[s, 2] = 1700 + rng.NextDouble() * 1900;
        }

        for (var i = 0; i < count; i++)
        {
            var seg = i / segmentLen;
            var t = i / (double)sr;
            var v = 0.45 * Math.Sin(2 * Math.PI * freqs[seg, 0] * t)
                  + 0.32 * Math.Sin(2 * Math.PI * freqs[seg, 1] * t)
                  + 0.23 * Math.Sin(2 * Math.PI * freqs[seg, 2] * t);
            data[i] = (float)(v * 0.55);
        }
        return data;
    }

    private static byte[] BuildSyntheticWav(int channels, int sampleRate, int bitsPerSample, bool ieeeFloat, double seconds, bool includeJunkChunk)
    {
        var frames = (int)(sampleRate * seconds);
        var bytesPerSample = bitsPerSample / 8;
        var dataBytes = frames * channels * bytesPerSample;
        var junkBytes = includeJunkChunk ? 10 : 0;
        var totalSize = 12 + (includeJunkChunk ? 8 + junkBytes : 0) + 24 + 8 + dataBytes;
        var buf = new byte[totalSize];
        var span = buf.AsSpan();

        "RIFF"u8.CopyTo(span[..4]);
        BinaryPrimitives.WriteUInt32LittleEndian(span.Slice(4, 4), (uint)(totalSize - 8));
        "WAVE"u8.CopyTo(span.Slice(8, 4));
        var pos = 12;

        if (includeJunkChunk)
        {
            "JUNK"u8.CopyTo(span.Slice(pos, 4));
            BinaryPrimitives.WriteUInt32LittleEndian(span.Slice(pos + 4, 4), (uint)junkBytes);
            pos += 8 + junkBytes;
        }

        "fmt "u8.CopyTo(span.Slice(pos, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(span.Slice(pos + 4, 4), 16);
        BinaryPrimitives.WriteUInt16LittleEndian(span.Slice(pos + 8, 2), (ushort)(ieeeFloat ? 3 : 1));
        BinaryPrimitives.WriteUInt16LittleEndian(span.Slice(pos + 10, 2), (ushort)channels);
        BinaryPrimitives.WriteUInt32LittleEndian(span.Slice(pos + 12, 4), (uint)sampleRate);
        BinaryPrimitives.WriteUInt32LittleEndian(span.Slice(pos + 16, 4), (uint)(sampleRate * channels * bytesPerSample));
        BinaryPrimitives.WriteUInt16LittleEndian(span.Slice(pos + 20, 2), (ushort)(channels * bytesPerSample));
        BinaryPrimitives.WriteUInt16LittleEndian(span.Slice(pos + 22, 2), (ushort)bitsPerSample);
        pos += 24;

        "data"u8.CopyTo(span.Slice(pos, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(span.Slice(pos + 4, 4), (uint)dataBytes);
        pos += 8;

        for (var i = 0; i < frames; i++)
        {
            var sample = 0.4 * Math.Sin(2 * Math.PI * 440.0 * i / sampleRate);
            for (var c = 0; c < channels; c++)
            {
                if (ieeeFloat && bitsPerSample == 32)
                {
                    BinaryPrimitives.WriteSingleLittleEndian(span.Slice(pos, 4), (float)sample);
                }
                else if (bitsPerSample == 24)
                {
                    var v = (int)Math.Clamp(sample * 8388607, -8388608, 8388607);
                    span[pos] = (byte)(v & 0xFF);
                    span[pos + 1] = (byte)((v >> 8) & 0xFF);
                    span[pos + 2] = (byte)((v >> 16) & 0xFF);
                }
                pos += bytesPerSample;
            }
        }
        return buf;
    }

    private static byte[] BuildTinyPng(int width, int height)
    {
        var bytes = new byte[33];
        var s = bytes.AsSpan();
        byte[] sig = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
        sig.CopyTo(s[..8]);
        BinaryPrimitives.WriteUInt32BigEndian(s.Slice(8, 4), 13);
        "IHDR"u8.CopyTo(s.Slice(12, 4));
        BinaryPrimitives.WriteInt32BigEndian(s.Slice(16, 4), width);
        BinaryPrimitives.WriteInt32BigEndian(s.Slice(20, 4), height);
        s[24] = 8; // bit depth
        s[25] = 2; // RGB
        return bytes;
    }

    private sealed class FakeMbHandler(Func<HttpRequestMessage, HttpResponseMessage> responder) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            Task.FromResult(responder(request));
    }
}
