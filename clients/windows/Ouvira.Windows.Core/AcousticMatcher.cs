using System.Buffers.Binary;

namespace Ouvira.Windows.Core;

public enum AcousticRecognitionStatus
{
    Matched,
    Ambiguous,
    NoMatch,
    InsufficientAudio,
    ProtectedScope,
}

public sealed record AcousticMatch(string Id, long OffsetMs, int Score, int AlignedVotes, int SamplePairs);

public sealed record AcousticRecognitionResult(
    AcousticRecognitionStatus Status,
    IReadOnlyList<AcousticMatch> Matches,
    string Message);

/// <summary>
/// Motor local de impressão acústica e comparação por marcos espectrais (constelação de picos).
/// Formato binário compacto e versionado ("OVAF" v1). Não armazena PCM nem acessa rede.
/// </summary>
public static class AcousticMatcher
{
    public const int TargetSampleRate = 11025;
    public const int MaxReferenceSeconds = 120;
    public const int MicSampleSeconds = 10;
    public const int MaxFileSampleSeconds = 30;

    public const int MaxReferenceSamples = TargetSampleRate * MaxReferenceSeconds;
    public const int MaxMicSamples = TargetSampleRate * MicSampleSeconds;
    public const int MaxFileSampleSamples = TargetSampleRate * MaxFileSampleSeconds;

    private static ReadOnlySpan<byte> Magic => "OVAF"u8;
    private const byte FormatVersion = 1;
    private const int HeaderSize = 12;
    private const int EntrySize = 6; // uint32 hash + uint16 anchorFrame

    private const int FftSize = 1024;
    private const int HopSize = 256;
    private const int HalfFft = FftSize / 2;
    private const int MinAudioSamples = TargetSampleRate * 3 / 2; // ~1.5 s
    private const int MaxPairs = 16_384;
    private const int MaxAnchorSpanFrames = 64; // ~1.5 s
    private const int MinAnchorSpanFrames = 2;
    private const int FanOut = 3;
    private const int MaxBucketOccurrences = 24;

    private const int MinAlignedVotes = 10;
    private const int MinAlignedAnchors = 5;
    private const int MinMatchScore = 25;
    private const int AmbiguityScoreMargin = 12;
    private const double AmbiguityVoteRatio = 0.80;

    // Bandas logarítmicas cobrindo ~129 Hz a ~4522 Hz em FFT de 1024 @ 11025 Hz.
    private static readonly (int Start, int End)[] Bands =
    [
        (12, 28),
        (28, 52),
        (52, 92),
        (92, 156),
        (156, 260),
        (260, 420),
    ];

    private static readonly float[] HannWindow = BuildHannWindow(FftSize);
    private static readonly int[] BitReverse = BuildBitReverse(FftSize);

    public static byte[] Fingerprint(ReadOnlySpan<float> pcm)
    {
        if (pcm.Length < MinAudioSamples) return [];
        var capped = pcm.Length > MaxReferenceSamples ? pcm[..MaxReferenceSamples] : pcm;

        var frameCount = (capped.Length - FftSize) / HopSize + 1;
        if (frameCount < 4) return [];

        var peaks = ExtractPeaks(capped, frameCount, out var energyOk);
        if (!energyOk || peaks.Count < 4) return [];

        var pairs = BuildPairs(peaks);
        if (pairs.Count < 4) return [];

        if (pairs.Count > MaxPairs)
        {
            // Amostragem uniforme para preservar cobertura temporal dentro do limite compacto.
            var reduced = new List<(uint Hash, ushort Anchor)>(MaxPairs);
            var step = (double)pairs.Count / MaxPairs;
            for (var i = 0; i < MaxPairs; i++)
            {
                reduced.Add(pairs[(int)(i * step)]);
            }
            pairs = reduced;
        }

        var output = new byte[HeaderSize + pairs.Count * EntrySize];
        Magic.CopyTo(output.AsSpan(0, 4));
        output[4] = FormatVersion;
        output[5] = 0; // flags reservadas
        BinaryPrimitives.WriteUInt16LittleEndian(output.AsSpan(6, 2), (ushort)Math.Min(frameCount, ushort.MaxValue));
        BinaryPrimitives.WriteUInt32LittleEndian(output.AsSpan(8, 4), (uint)pairs.Count);

        var offset = HeaderSize;
        foreach (var (hash, anchor) in pairs)
        {
            BinaryPrimitives.WriteUInt32LittleEndian(output.AsSpan(offset, 4), hash);
            BinaryPrimitives.WriteUInt16LittleEndian(output.AsSpan(offset + 4, 2), anchor);
            offset += EntrySize;
        }

        return output;
    }

    public static bool TryValidateFingerprint(ReadOnlySpan<byte> fingerprint, out int frameCount, out int pairCount)
    {
        frameCount = 0;
        pairCount = 0;
        if (fingerprint.Length < HeaderSize) return false;
        if (!fingerprint[..4].SequenceEqual(Magic)) return false;
        if (fingerprint[4] != FormatVersion) return false;
        if (fingerprint[5] != 0) return false;

        frameCount = BinaryPrimitives.ReadUInt16LittleEndian(fingerprint.Slice(6, 2));
        var rawPairs = BinaryPrimitives.ReadUInt32LittleEndian(fingerprint.Slice(8, 4));
        if (rawPairs == 0 || rawPairs > MaxPairs) return false;

        var expectedLength = (long)HeaderSize + rawPairs * EntrySize;
        if (fingerprint.Length != expectedLength) return false;

        pairCount = (int)rawPairs;
        return true;
    }

    public static List<AcousticMatch> Identify(
        ReadOnlySpan<float> sample,
        IReadOnlyDictionary<string, byte[]> references)
    {
        var result = Recognize(sample, references);
        return result.Status == AcousticRecognitionStatus.Matched
            ? result.Matches.ToList()
            : [];
    }

    public static AcousticRecognitionResult Recognize(
        ReadOnlySpan<float> sample,
        IReadOnlyDictionary<string, byte[]> references)
    {
        if (references is null || references.Count == 0)
        {
            return new AcousticRecognitionResult(
                AcousticRecognitionStatus.NoMatch,
                [],
                "Nenhuma música de referência foi selecionada neste perfil.");
        }

        var sampleFp = Fingerprint(sample);
        if (sampleFp.Length == 0 || !TryReadPairs(sampleFp, out var samplePairs))
        {
            return new AcousticRecognitionResult(
                AcousticRecognitionStatus.InsufficientAudio,
                [],
                "Amostra insuficiente ou silenciosa para reconhecimento local.");
        }

        // Indexa hashes da amostra (limitado para evitar explosão em tons constantes).
        var sampleIndex = new Dictionary<uint, List<ushort>>(samplePairs.Count);
        foreach (var (hash, anchor) in samplePairs)
        {
            if (!sampleIndex.TryGetValue(hash, out var list))
            {
                list = new List<ushort>(2);
                sampleIndex[hash] = list;
            }
            if (list.Count < MaxBucketOccurrences) list.Add(anchor);
        }

        var distinctSampleAnchors = samplePairs.Select(p => p.Anchor).Distinct().Count();
        var candidates = new List<AcousticMatch>();

        foreach (var (id, refBytes) in references)
        {
            if (string.IsNullOrWhiteSpace(id) || refBytes is null || !TryReadPairs(refBytes, out var refPairs))
                continue;

            var match = ScoreReference(id, sampleIndex, samplePairs.Count, distinctSampleAnchors, refPairs);
            if (match is not null) candidates.Add(match);
        }

        if (candidates.Count == 0)
        {
            return new AcousticRecognitionResult(
                AcousticRecognitionStatus.NoMatch,
                [],
                "Nenhuma correspondência confiável encontrada nas referências escolhidas.");
        }

        candidates.Sort((a, b) =>
        {
            var byScore = b.Score.CompareTo(a.Score);
            if (byScore != 0) return byScore;
            var byVotes = b.AlignedVotes.CompareTo(a.AlignedVotes);
            if (byVotes != 0) return byVotes;
            return StringComparer.Ordinal.Compare(a.Id, b.Id);
        });

        var top = candidates[0];
        if (top.Score < MinMatchScore)
        {
            return new AcousticRecognitionResult(
                AcousticRecognitionStatus.NoMatch,
                [],
                "Nenhuma correspondência atingiu confiança mínima.");
        }

        if (candidates.Count >= 2)
        {
            var runnerUp = candidates[1];
            var closeScore = top.Score - runnerUp.Score < AmbiguityScoreMargin;
            var closeVotes = runnerUp.AlignedVotes >= top.AlignedVotes * AmbiguityVoteRatio;
            if (runnerUp.Score >= MinMatchScore && (closeScore || closeVotes))
            {
                return new AcousticRecognitionResult(
                    AcousticRecognitionStatus.Ambiguous,
                    candidates.Take(3).ToList(),
                    "Resultado ambíguo: mais de uma referência obteve pontuação semelhante. Nenhuma faixa foi aplicada automaticamente.");
            }
        }

        return new AcousticRecognitionResult(
            AcousticRecognitionStatus.Matched,
            candidates.Take(3).ToList(),
            $"Correspondência local encontrada com pontuação {top.Score}/100 (posição {TextLogic.MillisText(top.OffsetMs)}).");
    }

    private static AcousticMatch? ScoreReference(
        string id,
        Dictionary<uint, List<ushort>> sampleIndex,
        int totalSamplePairs,
        int distinctSampleAnchors,
        List<(uint Hash, ushort Anchor)> refPairs)
    {
        var deltaVotes = new Dictionary<int, int>();
        var refHashSeen = new Dictionary<uint, int>();

        foreach (var (hash, refAnchor) in refPairs)
        {
            if (!sampleIndex.TryGetValue(hash, out var sampleAnchors)) continue;

            var seen = refHashSeen.GetValueOrDefault(hash);
            if (seen >= MaxBucketOccurrences) continue;
            refHashSeen[hash] = seen + 1;

            foreach (var sampleAnchor in sampleAnchors)
            {
                var delta = refAnchor - sampleAnchor;
                if (deltaVotes.TryGetValue(delta, out var count))
                    deltaVotes[delta] = count + 1;
                else
                    deltaVotes[delta] = 1;
            }
        }

        if (deltaVotes.Count == 0) return null;

        // Janela deslizante de ±1 frame para tolerar pequeno jitter de amostragem/corte.
        var bestDelta = 0;
        var bestWindowVotes = 0;
        foreach (var (delta, count) in deltaVotes)
        {
            var windowVotes = count
                + deltaVotes.GetValueOrDefault(delta - 1)
                + deltaVotes.GetValueOrDefault(delta + 1);
            if (windowVotes > bestWindowVotes ||
                (windowVotes == bestWindowVotes && Math.Abs(delta) < Math.Abs(bestDelta)))
            {
                bestWindowVotes = windowVotes;
                bestDelta = delta;
            }
        }

        if (bestWindowVotes < MinAlignedVotes) return null;

        // Conta âncoras distintas da amostra alinhadas ao melhor deslocamento.
        var alignedAnchors = new HashSet<ushort>();
        var refHashLimit = new Dictionary<uint, int>();
        foreach (var (hash, refAnchor) in refPairs)
        {
            if (!sampleIndex.TryGetValue(hash, out var sampleAnchors)) continue;
            var seen = refHashLimit.GetValueOrDefault(hash);
            if (seen >= MaxBucketOccurrences) continue;
            refHashLimit[hash] = seen + 1;

            foreach (var sampleAnchor in sampleAnchors)
            {
                var delta = refAnchor - sampleAnchor;
                if (Math.Abs(delta - bestDelta) <= 1) alignedAnchors.Add(sampleAnchor);
            }
        }

        if (alignedAnchors.Count < MinAlignedAnchors) return null;

        var pairRatio = Math.Min(1.0, (double)bestWindowVotes / Math.Max(1, totalSamplePairs));
        var anchorRatio = Math.Min(1.0, (double)alignedAnchors.Count / Math.Max(1, distinctSampleAnchors));
        var rawScore = (0.45 * pairRatio + 0.55 * anchorRatio) * 100.0;
        var score = (int)Math.Clamp(Math.Round(rawScore), 0, 100);
        if (score < MinMatchScore) return null;

        var offsetMs = Math.Max(0L, (long)Math.Round(bestDelta * (HopSize * 1000.0 / TargetSampleRate)));
        return new AcousticMatch(id, offsetMs, score, bestWindowVotes, totalSamplePairs);
    }

    private static bool TryReadPairs(ReadOnlySpan<byte> bytes, out List<(uint Hash, ushort Anchor)> pairs)
    {
        pairs = [];
        if (!TryValidateFingerprint(bytes, out _, out var pairCount)) return false;
        pairs = new List<(uint, ushort)>(pairCount);
        var offset = HeaderSize;
        for (var i = 0; i < pairCount; i++)
        {
            var hash = BinaryPrimitives.ReadUInt32LittleEndian(bytes.Slice(offset, 4));
            var anchor = BinaryPrimitives.ReadUInt16LittleEndian(bytes.Slice(offset + 4, 2));
            pairs.Add((hash, anchor));
            offset += EntrySize;
        }
        return true;
    }

    private static List<(ushort Frame, byte Freq)> ExtractPeaks(
        ReadOnlySpan<float> pcm,
        int frameCount,
        out bool energyOk)
    {
        var real = new float[FftSize];
        var imag = new float[FftSize];
        var mag = new float[HalfFft];

        var lastEmitFrame = new int[Bands.Length];
        var lastEmitBin = new int[Bands.Length];
        Array.Fill(lastEmitFrame, -10);
        Array.Fill(lastEmitBin, -1);

        // Estima nível médio de RMS para filtrar silêncio/ruído muito baixo.
        var totalEnergy = 0.0;
        var activeSamples = 0;
        var peaks = new List<(ushort Frame, byte Freq)>(frameCount * 2);

        for (var f = 0; f < frameCount; f++)
        {
            var start = f * HopSize;
            var frameEnergy = 0.0;
            for (var i = 0; i < FftSize; i++)
            {
                var v = pcm[start + i];
                if (!float.IsFinite(v)) v = 0f;
                v = Math.Clamp(v, -1f, 1f);
                frameEnergy += v * v;
                real[i] = v * HannWindow[i];
                imag[i] = 0f;
            }

            var rms = Math.Sqrt(frameEnergy / FftSize);
            totalEnergy += rms;
            activeSamples++;
            if (rms < 0.005) continue;

            ComputeFft(real, imag);

            var frameMean = 0f;
            for (var k = 12; k < 420; k++)
            {
                var m = MathF.Sqrt(real[k] * real[k] + imag[k] * imag[k]);
                mag[k] = m;
                frameMean += m;
            }
            frameMean /= 408f;
            var threshold = MathF.Max(0.45f, frameMean * 1.65f);

            var frameCandidates = new List<(float Mag, int Band, int Bin)>(Bands.Length);
            for (var b = 0; b < Bands.Length; b++)
            {
                var (bStart, bEnd) = Bands[b];
                var bestBin = -1;
                var bestMag = threshold;
                for (var k = bStart; k < bEnd; k++)
                {
                    var m = mag[k];
                    if (m > bestMag && m >= mag[k - 1] && m >= mag[k + 1])
                    {
                        bestMag = m;
                        bestBin = k;
                    }
                }
                if (bestBin < 0) continue;

                // Período refratário evita excesso de pontos idênticos em tons sustentados,
                // mas mantém densidade suficiente para deslocamentos arbitrários.
                var sameBin = Math.Abs(bestBin - lastEmitBin[b]) <= 1;
                var elapsed = f - lastEmitFrame[b];
                if (sameBin && elapsed < 5) continue;
                if (!sameBin && elapsed < 2) continue;

                frameCandidates.Add((bestMag, b, bestBin));
            }

            if (frameCandidates.Count > 4)
            {
                frameCandidates.Sort((x, y) => y.Mag.CompareTo(x.Mag));
                frameCandidates.RemoveRange(4, frameCandidates.Count - 4);
            }

            foreach (var (_, band, bin) in frameCandidates)
            {
                lastEmitFrame[band] = f;
                lastEmitBin[band] = bin;
                peaks.Add(((ushort)Math.Min(f, ushort.MaxValue), (byte)Math.Clamp(bin / 2, 0, 255)));
            }
        }

        var avgRms = activeSamples > 0 ? totalEnergy / activeSamples : 0.0;
        energyOk = avgRms >= 0.008;
        return peaks;
    }

    private static List<(uint Hash, ushort Anchor)> BuildPairs(List<(ushort Frame, byte Freq)> peaks)
    {
        var pairs = new List<(uint Hash, ushort Anchor)>(peaks.Count * FanOut);
        for (var i = 0; i < peaks.Count; i++)
        {
            var anchor = peaks[i];
            var emitted = 0;
            for (var j = i + 1; j < peaks.Count && emitted < FanOut; j++)
            {
                var target = peaks[j];
                var dt = target.Frame - anchor.Frame;
                if (dt < MinAnchorSpanFrames) continue;
                if (dt > MaxAnchorSpanFrames) break;

                // Empacota (f1: 8 bits, f2: 8 bits, dt: 8 bits) + mistura determinística de 8 bits.
                var packed = ((uint)anchor.Freq << 16) | ((uint)target.Freq << 8) | (uint)(dt & 0xFF);
                var hash = MixHash(packed);
                pairs.Add((hash, anchor.Frame));
                emitted++;
            }
        }
        return pairs;
    }

    private static uint MixHash(uint x)
    {
        x ^= x >> 16;
        x *= 0x7feb352dU;
        x ^= x >> 15;
        x *= 0x846ca68bU;
        x ^= x >> 16;
        return x;
    }

    private static void ComputeFft(float[] real, float[] imag)
    {
        var n = real.Length;
        for (var i = 0; i < n; i++)
        {
            var j = BitReverse[i];
            if (j > i)
            {
                (real[i], real[j]) = (real[j], real[i]);
                (imag[i], imag[j]) = (imag[j], imag[i]);
            }
        }

        for (var size = 2; size <= n; size <<= 1)
        {
            var half = size >> 1;
            var angle = -2.0 * Math.PI / size;
            var wStepR = (float)Math.Cos(angle);
            var wStepI = (float)Math.Sin(angle);

            for (var start = 0; start < n; start += size)
            {
                var wr = 1f;
                var wi = 0f;
                for (var k = 0; k < half; k++)
                {
                    var i1 = start + k;
                    var i2 = i1 + half;
                    var tr = wr * real[i2] - wi * imag[i2];
                    var ti = wr * imag[i2] + wi * real[i2];
                    real[i2] = real[i1] - tr;
                    imag[i2] = imag[i1] - ti;
                    real[i1] += tr;
                    imag[i1] += ti;

                    var nextWr = wr * wStepR - wi * wStepI;
                    wi = wr * wStepI + wi * wStepR;
                    wr = nextWr;
                }
            }
        }
    }

    private static float[] BuildHannWindow(int size)
    {
        var w = new float[size];
        for (var i = 0; i < size; i++)
            w[i] = (float)(0.5 * (1.0 - Math.Cos(2.0 * Math.PI * i / (size - 1))));
        return w;
    }

    private static int[] BuildBitReverse(int size)
    {
        var bits = (int)Math.Log2(size);
        var rev = new int[size];
        for (var i = 0; i < size; i++)
        {
            var x = i;
            var r = 0;
            for (var b = 0; b < bits; b++)
            {
                r = (r << 1) | (x & 1);
                x >>= 1;
            }
            rev[i] = r;
        }
        return rev;
    }
}
