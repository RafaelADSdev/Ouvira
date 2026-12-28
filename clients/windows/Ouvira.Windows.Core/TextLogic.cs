using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace Ouvira.Windows.Core;

public static partial class TextLogic
{
    [GeneratedRegex(@"\[(\d+):(\d{2})(?:[.:](\d{1,3}))?\]")]
    private static partial Regex LrcStampRegex();

    [GeneratedRegex(@"\[offset:([+-]?\d+)\]", RegexOptions.IgnoreCase)]
    private static partial Regex LrcOffsetRegex();

    [GeneratedRegex(@"^\d{1,3}\s*[-._)]\s*")]
    private static partial Regex LeadingTrackNumberRegex();

    /// <summary>
    /// Normaliza texto removendo acentos, espelhando `String.folded()` do Android (`Logic.kt`).
    /// </summary>
    public static string Folded(string? input)
    {
        if (string.IsNullOrWhiteSpace(input)) return string.Empty;
        var formD = input.ToLowerInvariant().Normalize(NormalizationForm.FormD);
        var sb = new StringBuilder(formD.Length);
        foreach (var ch in formD)
        {
            if (CharUnicodeInfo.GetUnicodeCategory(ch) != UnicodeCategory.NonSpacingMark)
            {
                sb.Append(ch);
            }
        }
        return sb.ToString().Normalize(NormalizationForm.FormC).Trim();
    }

    public static string MillisText(long ms)
    {
        var totalSec = Math.Max(0L, ms / 1000L);
        var tail = (totalSec % 60).ToString("D2", CultureInfo.InvariantCulture);
        if (totalSec >= 3600)
        {
            return $"{totalSec / 3600}:{(totalSec / 60 % 60):D2}:{tail}";
        }
        return $"{totalSec / 60}:{tail}";
    }

    public static List<LyricLine> ParseLyrics(string? input)
    {
        var result = new List<LyricLine>();
        if (string.IsNullOrWhiteSpace(input)) return result;

        long offset = 0;
        var offMatch = LrcOffsetRegex().Match(input);
        if (offMatch.Success && long.TryParse(offMatch.Groups[1].Value, out var parsedOffset))
        {
            offset = parsedOffset;
        }

        foreach (var rawLine in input.Split('\n'))
        {
            var line = rawLine.TrimEnd('\r');
            var words = LrcStampRegex().Replace(line, string.Empty).Trim();
            if (string.IsNullOrEmpty(words)) continue;

            foreach (Match m in LrcStampRegex().Matches(line))
            {
                if (!int.TryParse(m.Groups[1].Value, out var min)) continue;
                if (!int.TryParse(m.Groups[2].Value, out var sec) || sec >= 60) continue;
                var fracRaw = m.Groups[3].Success ? m.Groups[3].Value : "0";
                var frac = fracRaw.PadRight(3, '0')[..3];
                var millis = long.Parse(frac, CultureInfo.InvariantCulture);
                var ts = Math.Max(0L, min * 60000L + sec * 1000L + millis - offset);
                result.Add(new LyricLine(ts, words));
            }
        }

        result.Sort((a, b) => a.TimeMs.CompareTo(b.TimeMs));
        return result;
    }

    public static int ActiveLyricIndex(IReadOnlyList<LyricLine> lyrics, long positionMs)
    {
        var active = -1;
        for (var i = 0; i < lyrics.Count; i++)
        {
            if (lyrics[i].TimeMs <= positionMs) active = i;
            else break;
        }
        return active;
    }

    public static (string Title, string Artist, string Album) ParseTrackFilename(string fileName, string? folderName = null)
    {
        var baseName = Path.GetFileNameWithoutExtension(fileName).Trim();
        if (string.IsNullOrEmpty(baseName)) baseName = "Música";
        var cleaned = LeadingTrackNumberRegex().Replace(baseName, string.Empty).Trim();
        if (string.IsNullOrEmpty(cleaned)) cleaned = baseName;

        var album = string.IsNullOrWhiteSpace(folderName) ? "Pastas locais" : folderName.Trim();
        var separators = new[] { " - ", " – ", " — " };
        foreach (var sep in separators)
        {
            var idx = cleaned.IndexOf(sep, StringComparison.Ordinal);
            if (idx > 0 && idx + sep.Length < cleaned.Length)
            {
                var artist = cleaned[..idx].Trim();
                var title = cleaned[(idx + sep.Length)..].Trim();
                return (
                    string.IsNullOrEmpty(title) ? cleaned : title,
                    string.IsNullOrEmpty(artist) ? "Artista desconhecido" : artist,
                    album
                );
            }
        }
        return (cleaned, "Artista desconhecido", album);
    }

    public static string MakeRecordingId(string fileName, long sizeBytes, long lastModifiedTicks)
    {
        var raw = $"{Folded(fileName)}|{sizeBytes}|{lastModifiedTicks}";
        uint hash = 2166136261;
        foreach (var ch in raw)
        {
            hash ^= ch;
            hash *= 16777619;
        }
        return $"rec_{hash:x8}";
    }

    /// <summary>
    /// Gera arquivo WAV PCM 16-bit mono matematicamente (zero áudio de terceiros) para demonstração e testes locais.
    /// </summary>
    public static byte[] SynthesizeDemoWav(double[] frequencies, double durationSec = 10.0, int sampleRate = 22050)
    {
        var numSamples = (int)(durationSec * sampleRate);
        using var ms = new MemoryStream(44 + numSamples * 2);
        using var bw = new BinaryWriter(ms, Encoding.ASCII, leaveOpen: true);

        bw.Write("RIFF"u8);
        bw.Write(36 + numSamples * 2);
        bw.Write("WAVE"u8);
        bw.Write("fmt "u8);
        bw.Write(16);
        bw.Write((short)1); // PCM
        bw.Write((short)1); // Mono
        bw.Write(sampleRate);
        bw.Write(sampleRate * 2);
        bw.Write((short)2);
        bw.Write((short)16);
        bw.Write("data"u8);
        bw.Write(numSamples * 2);

        var stepSec = durationSec / Math.Max(1, frequencies.Length);
        for (var i = 0; i < numSamples; i++)
        {
            var t = i / (double)sampleRate;
            var idx = Math.Min(frequencies.Length - 1, (int)(t / stepSec));
            var localT = t - idx * stepSec;
            var f = frequencies[idx];
            var fadeIn = Math.Min(1.0, localT / 0.08);
            var fadeOut = Math.Min(1.0, Math.Max(0.0, (stepSec - localT) / 0.14));
            var env = fadeIn * fadeOut * 0.28;
            var wave =
                Math.Sin(2 * Math.PI * f * t) * 0.62 +
                Math.Sin(2 * Math.PI * f * 1.5 * t) * 0.24 +
                Math.Sin(2 * Math.PI * f * 2.0 * t) * 0.14;
            var sample = Math.Clamp(wave * env, -1.0, 1.0);
            bw.Write((short)Math.Round(sample * 32767.0));
        }

        bw.Flush();
        return ms.ToArray();
    }
}
