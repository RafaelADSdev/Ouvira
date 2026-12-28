using System.IO;
using System.Text;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

public static class LibraryScanner
{
    private static readonly HashSet<string> SupportedExtensions = new(StringComparer.OrdinalIgnoreCase)
    {
        ".mp3", ".wav", ".m4a", ".wma", ".aac", ".flac",
    };

    public static List<LocalTrack> ScanFiles(IEnumerable<string> paths, string? sourceKind = null)
    {
        var result = new List<LocalTrack>();
        foreach (var path in paths)
        {
            if (Directory.Exists(path))
            {
                result.AddRange(ScanFolder(path, sourceKind));
            }
            else if (File.Exists(path))
            {
                var track = TryCreateTrack(path, sourceKind);
                if (track is not null) result.Add(track);
            }
        }
        return result;
    }

    public static List<LocalTrack> ScanFolder(string folderPath, string? sourceKind = null)
    {
        var list = new List<LocalTrack>();
        if (!Directory.Exists(folderPath)) return list;

        IEnumerable<string> files;
        try
        {
            files = Directory.EnumerateFiles(folderPath, "*.*", SearchOption.AllDirectories);
        }
        catch
        {
            files = Directory.EnumerateFiles(folderPath, "*.*", SearchOption.TopDirectoryOnly);
        }

        foreach (var file in files)
        {
            var track = TryCreateTrack(file, sourceKind);
            if (track is not null) list.Add(track);
        }
        return list;
    }

    public static LocalTrack? TryCreateTrack(string filePath, string? sourceKind = null)
    {
        var ext = Path.GetExtension(filePath);
        if (!SupportedExtensions.Contains(ext)) return null;

        FileInfo info;
        try
        {
            info = new FileInfo(filePath);
            if (!info.Exists) return null;
        }
        catch
        {
            return null;
        }

        var resolvedKind = string.IsNullOrWhiteSpace(sourceKind)
            ? TrackSourceClassifier.InferSourceKind(filePath)
            : sourceKind.Trim().ToLowerInvariant();
        var cloudOnly = false;
        try
        {
            cloudOnly = TrackSourceClassifier.IsCloudOnly(info.Attributes);
        }
        catch
        {
            cloudOnly = false;
        }

        var folderName = info.Directory?.Name ?? "Pastas locais";
        var (title, artist, album) = TextLogic.ParseTrackFilename(info.Name, folderName);
        var recId = TextLogic.MakeRecordingId(info.Name, info.Length, info.LastWriteTimeUtc.Ticks);

        // Não abrir arquivos "somente na nuvem" para evitar downloads silenciosos no Windows.
        var lyrics = new List<LyricLine>();
        long durationMs = 0;
        if (!cloudOnly)
        {
            try
            {
                var lrcPath = Path.ChangeExtension(filePath, ".lrc");
                if (File.Exists(lrcPath))
                {
                    var lrcInfo = new FileInfo(lrcPath);
                    if (!TrackSourceClassifier.IsCloudOnly(lrcInfo.Attributes))
                    {
                        lyrics = TextLogic.ParseLyrics(File.ReadAllText(lrcPath, Encoding.UTF8));
                    }
                }
            }
            catch
            {
                lyrics = [];
            }

            if (ext.Equals(".wav", StringComparison.OrdinalIgnoreCase))
            {
                durationMs = TryReadWavDurationMs(filePath);
            }
        }

        return new LocalTrack
        {
            RecordingId = recId,
            SourceRefId = $"win-{resolvedKind}:{recId}",
            Title = title,
            Artist = artist,
            Album = album,
            Folder = folderName,
            DurationMs = durationMs,
            HasLyrics = lyrics.Count > 0,
            Available = !cloudOnly,
            SourceKind = resolvedKind,
            AvailabilityStatus = cloudOnly ? "cloud_only" : "available",
            FilePath = filePath,
            Lyrics = lyrics,
        };
    }

    /// <summary>
    /// Gera 3 faixas WAV locais sintetizadas matematicamente (zero áudio de terceiros) + arquivos .lrc.
    /// </summary>
    public static List<LocalTrack> CreateLocalDemoTracks()
    {
        var dir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Ouvira",
            "demo-0.2.0");
        Directory.CreateDirectory(dir);

        var specs = new[]
        {
            (
                File: "Sintetizador Ouvira - Aurora em Lilás (Teste Local).wav",
                Freqs: new[] { 261.63, 329.63, 392.0, 493.88 },
                Duration: 14.0,
                Lrc: "[00:00.00]Ouvira Windows 0.2.0 · Faixa local sintetizada\n[00:04.00]Tocando diretamente pelo aplicativo nativo\n[00:08.00]Sem depender de aba aberta no navegador\n[00:11.00]Controle remoto disponível pelo Ouvira Connect"
            ),
            (
                File: "Sintetizador Ouvira - Modo Viagem Offline (Teste Local).wav",
                Freqs: new[] { 293.66, 369.99, 440.0, 587.33 },
                Duration: 14.0,
                Lrc: "[00:00.00]Retomada automática salva em AppData\\Local\\Ouvira\n[00:04.00]Fila independente com suporte a repetições A, B, A\n[00:08.00]Busca sem acentos e temas Escuro, AMOLED e Claro\n[00:11.00]Pronto para controlar pelo celular via URL segura"
            ),
            (
                File: "Laboratório Ouvira - Ondas do Connect (Teste Local).wav",
                Freqs: new[] { 220.0, 277.18, 329.63, 440.0 },
                Duration: 14.0,
                Lrc: "[00:00.00]Pareamento com código temporário revogável\n[00:04.00]Cada comando usa commandId e prazo de validade\n[00:08.00]Reenvios não duplicam avanço de faixa\n[00:11.00]Escuta restrita a 127.0.0.1 por segurança"
            ),
        };

        var tracks = new List<LocalTrack>();
        foreach (var spec in specs)
        {
            var wavPath = Path.Combine(dir, spec.File);
            var lrcPath = Path.ChangeExtension(wavPath, ".lrc");
            if (!File.Exists(wavPath))
            {
                File.WriteAllBytes(wavPath, TextLogic.SynthesizeDemoWav(spec.Freqs, spec.Duration));
            }
            if (!File.Exists(lrcPath))
            {
                File.WriteAllText(lrcPath, spec.Lrc, Encoding.UTF8);
            }
            var track = TryCreateTrack(wavPath);
            if (track is not null) tracks.Add(track);
        }
        return tracks;
    }

    private static long TryReadWavDurationMs(string path)
    {
        try
        {
            using var fs = File.OpenRead(path);
            using var br = new BinaryReader(fs);
            if (fs.Length < 44) return 0;
            fs.Position = 28;
            var byteRate = br.ReadInt32();
            if (byteRate <= 0) return 0;
            var dataBytes = Math.Max(0, fs.Length - 44);
            return (long)(dataBytes * 1000.0 / byteRate);
        }
        catch
        {
            return 0;
        }
    }
}
