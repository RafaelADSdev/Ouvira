using System.Buffers.Binary;

namespace Ouvira.Windows.Core;

/// <summary>
/// Leitor WAV puro (PCM 8/16/24/32 bits e IEEE float 32 bits) e reamostrador mono 11025 Hz.
/// Não acessa rede nem altera arquivos originais.
/// </summary>
public static class WavPcmReader
{
    public const int MaxWavFileBytes = 64 * 1024 * 1024; // 64 MiB

    public static float[] DecodeToMono11025(ReadOnlySpan<byte> wavBytes, int maxSeconds = AcousticMatcher.MaxReferenceSeconds)
    {
        if (maxSeconds <= 0) throw new ArgumentOutOfRangeException(nameof(maxSeconds));
        if (wavBytes.Length < 44 || wavBytes.Length > MaxWavFileBytes)
            throw new InvalidDataException("Arquivo WAV vazio, truncado ou acima do limite permitido.");

        if (!wavBytes[..4].SequenceEqual("RIFF"u8) || !wavBytes.Slice(8, 4).SequenceEqual("WAVE"u8))
            throw new InvalidDataException("Cabeçalho RIFF/WAVE inválido.");

        ushort audioFormat = 0;
        ushort channels = 0;
        int sampleRate = 0;
        ushort bitsPerSample = 0;
        var hasFmt = false;
        var dataOffset = -1;
        var dataLength = 0;

        var offset = 12;
        while (offset + 8 <= wavBytes.Length)
        {
            var chunkId = wavBytes.Slice(offset, 4);
            var chunkSize = BinaryPrimitives.ReadUInt32LittleEndian(wavBytes.Slice(offset + 4, 4));
            var payloadStart = offset + 8;
            if (payloadStart + (long)chunkSize > wavBytes.Length)
                throw new InvalidDataException("Bloco WAV truncado.");

            if (chunkId.SequenceEqual("fmt "u8))
            {
                if (chunkSize < 16) throw new InvalidDataException("Bloco fmt WAV inválido.");
                audioFormat = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(payloadStart, 2));
                channels = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(payloadStart + 2, 2));
                sampleRate = (int)BinaryPrimitives.ReadUInt32LittleEndian(wavBytes.Slice(payloadStart + 4, 4));
                bitsPerSample = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(payloadStart + 14, 2));
                if (audioFormat == 0xFFFE && chunkSize >= 40)
                {
                    // WAVE_FORMAT_EXTENSIBLE: primeiros 2 bytes do SubFormat GUID.
                    audioFormat = BinaryPrimitives.ReadUInt16LittleEndian(wavBytes.Slice(payloadStart + 24, 2));
                }
                hasFmt = true;
            }
            else if (chunkId.SequenceEqual("data"u8))
            {
                dataOffset = payloadStart;
                dataLength = (int)Math.Min(chunkSize, wavBytes.Length - payloadStart);
            }

            var padded = chunkSize + (chunkSize & 1);
            if (payloadStart + (long)padded > wavBytes.Length) break;
            offset = payloadStart + (int)padded;
        }

        if (!hasFmt || dataOffset < 0)
            throw new InvalidDataException("Blocos fmt ou data ausentes no arquivo WAV.");
        if (audioFormat is not (1 or 3))
            throw new NotSupportedException("Apenas WAV PCM (1) e IEEE float (3) são suportados.");
        if (channels is < 1 or > 32 || sampleRate is < 8000 or > 192000)
            throw new NotSupportedException("Taxa de amostragem ou canais WAV não suportados.");
        if ((audioFormat == 1 && bitsPerSample is not (8 or 16 or 24 or 32)) ||
            (audioFormat == 3 && bitsPerSample != 32))
            throw new NotSupportedException("Profundidade de bits WAV não suportada.");

        var bytesPerSample = bitsPerSample / 8;
        var frameSize = channels * bytesPerSample;
        if (frameSize <= 0) throw new InvalidDataException("Alinhamento WAV inválido.");

        var totalFrames = dataLength / frameSize;
        var maxSourceFrames = (int)Math.Min(totalFrames, (long)sampleRate * maxSeconds);
        if (maxSourceFrames <= 0) return [];

        var mono = new float[maxSourceFrames];
        var data = wavBytes.Slice(dataOffset, maxSourceFrames * frameSize);

        for (var i = 0; i < maxSourceFrames; i++)
        {
            var sum = 0.0;
            var framePos = i * frameSize;
            for (var c = 0; c < channels; c++)
            {
                var p = framePos + c * bytesPerSample;
                sum += ReadNormalizedSample(data, p, audioFormat, bitsPerSample);
            }
            mono[i] = Math.Clamp((float)(sum / channels), -1f, 1f);
        }

        return ResampleLinear(mono, sampleRate, AcousticMatcher.TargetSampleRate, maxSeconds);
    }

    public static float[] DecodeFileToMono11025(string path, int maxSeconds = AcousticMatcher.MaxReferenceSeconds)
    {
        var info = new FileInfo(path);
        if (!info.Exists) throw new FileNotFoundException("Arquivo WAV não encontrado.");
        if (info.Length > MaxWavFileBytes) throw new InvalidDataException("Arquivo WAV excede 64 MiB.");
        return DecodeToMono11025(File.ReadAllBytes(path), maxSeconds);
    }

    public static float[] InterleavedInt16ToMono11025(
        ReadOnlySpan<short> interleaved,
        int channels,
        int sampleRate,
        int maxSeconds = AcousticMatcher.MaxReferenceSeconds)
    {
        if (channels is < 1 or > 32) throw new NotSupportedException("Canais PCM inválidos.");
        if (sampleRate is < 8000 or > 384000) throw new NotSupportedException("Taxa de amostragem PCM inválida.");
        if (maxSeconds <= 0) throw new ArgumentOutOfRangeException(nameof(maxSeconds));

        var totalFrames = interleaved.Length / channels;
        var cappedFrames = (int)Math.Min(totalFrames, (long)sampleRate * maxSeconds);
        if (cappedFrames <= 0) return [];

        var mono = new float[cappedFrames];
        for (var i = 0; i < cappedFrames; i++)
        {
            var sum = 0.0;
            var baseIdx = i * channels;
            for (var c = 0; c < channels; c++) sum += interleaved[baseIdx + c] / 32768.0;
            mono[i] = Math.Clamp((float)(sum / channels), -1f, 1f);
        }

        return ResampleLinear(mono, sampleRate, AcousticMatcher.TargetSampleRate, maxSeconds);
    }

    public static float[] ResampleLinear(
        ReadOnlySpan<float> input,
        int sourceRate,
        int targetRate,
        int maxSeconds = AcousticMatcher.MaxReferenceSeconds)
    {
        if (input.Length == 0 || sourceRate <= 0 || targetRate <= 0) return [];
        var maxTarget = targetRate * Math.Max(1, maxSeconds);

        if (sourceRate == targetRate)
        {
            var len = Math.Min(input.Length, maxTarget);
            return input[..len].ToArray();
        }

        var ratio = (double)sourceRate / targetRate;
        var targetLen = (int)Math.Min(maxTarget, Math.Floor(input.Length / ratio));
        if (targetLen <= 0) return [];

        var output = new float[targetLen];
        for (var i = 0; i < targetLen; i++)
        {
            var srcPos = i * ratio;
            var idx = (int)srcPos;
            var frac = (float)(srcPos - idx);
            var s0 = input[Math.Min(idx, input.Length - 1)];
            var s1 = input[Math.Min(idx + 1, input.Length - 1)];
            output[i] = Math.Clamp(s0 + (s1 - s0) * frac, -1f, 1f);
        }
        return output;
    }

    private static double ReadNormalizedSample(ReadOnlySpan<byte> data, int offset, ushort format, ushort bits)
    {
        if (format == 3 && bits == 32)
        {
            var v = BinaryPrimitives.ReadSingleLittleEndian(data.Slice(offset, 4));
            return float.IsFinite(v) ? Math.Clamp(v, -1f, 1f) : 0.0;
        }
        return bits switch
        {
            8 => (data[offset] - 128) / 128.0,
            16 => BinaryPrimitives.ReadInt16LittleEndian(data.Slice(offset, 2)) / 32768.0,
            24 => ReadInt24(data.Slice(offset, 3)) / 8388608.0,
            32 => BinaryPrimitives.ReadInt32LittleEndian(data.Slice(offset, 4)) / 2147483648.0,
            _ => 0.0,
        };
    }

    private static int ReadInt24(ReadOnlySpan<byte> b)
    {
        var raw = b[0] | (b[1] << 8) | (b[2] << 16);
        if ((raw & 0x800000) != 0) raw |= unchecked((int)0xFF000000);
        return raw;
    }
}
