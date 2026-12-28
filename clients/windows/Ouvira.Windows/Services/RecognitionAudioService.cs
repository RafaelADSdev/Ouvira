using System.IO;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

internal static class RecognitionAudioService
{
    public static float[] DecodeLocalToMono11025(
        string filePath,
        int maxSeconds,
        CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();

        if (string.IsNullOrWhiteSpace(filePath) || !LibraryFiles.IsLocalFile(filePath))
            throw new InvalidOperationException("Selecione um arquivo de áudio local disponível (sem atalhos ou somente na nuvem).");

        var ext = Path.GetExtension(filePath);
        if (ext.Equals(".wav", StringComparison.OrdinalIgnoreCase))
        {
            return WavPcmReader.DecodeFileToMono11025(filePath, maxSeconds);
        }

        // Media Foundation decodifica MP3, M4A, AAC, FLAC, WMA e demais formatos suportados pelo Windows.
        using var pcm = new MediaFoundationPcm(filePath);
        var channels = pcm.Channels;
        var sourceRate = pcm.SampleRate;
        var maxSourceFrames = (long)sourceRate * Math.Max(1, maxSeconds);
        var collected = new List<short>((int)Math.Min(maxSourceFrames * channels, sourceRate * channels * 12));

        long framesRead = 0;
        while (framesRead < maxSourceFrames)
        {
            cancellationToken.ThrowIfCancellationRequested();
            var block = pcm.Read(cancellationToken, out _);
            if (block is null || block.Length == 0) break;

            var blockFrames = block.Length / channels;
            var remainingFrames = maxSourceFrames - framesRead;
            var takeFrames = (int)Math.Min(blockFrames, remainingFrames);
            var takeSamples = takeFrames * channels;

            for (var i = 0; i < takeSamples; i++) collected.Add(block[i]);
            framesRead += takeFrames;
        }

        if (collected.Count == 0) return [];
        return WavPcmReader.InterleavedInt16ToMono11025(
            collected.ToArray(),
            channels,
            sourceRate,
            maxSeconds);
    }
}
