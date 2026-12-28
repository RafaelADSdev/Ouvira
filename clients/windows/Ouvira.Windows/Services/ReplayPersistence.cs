using System.IO;
using System.Text.Json;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

/// <summary>
/// Persistência local isolada das estatísticas de escuta (Replay) em replay-stats.json.
/// Nunca grava caminhos de arquivo, áudio, tokens ou metadados de grupos.
/// </summary>
public static class ReplayPersistence
{
    public static string StatsFilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "Ouvira",
        "replay-stats.json");

    public static ReplayDocument Load(string? path = null)
    {
        var target = string.IsNullOrWhiteSpace(path) ? StatsFilePath : path;
        try
        {
            if (!File.Exists(target)) return new ReplayDocument();
            var json = File.ReadAllText(target);
            return JsonSerializer.Deserialize<ReplayDocument>(json, ConnectJson.Options) ?? new ReplayDocument();
        }
        catch
        {
            return new ReplayDocument();
        }
    }

    public static void Save(ReplayDocument document, string? path = null)
    {
        var target = string.IsNullOrWhiteSpace(path) ? StatsFilePath : path;
        try
        {
            var dir = Path.GetDirectoryName(target);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            var json = JsonSerializer.Serialize(document, ConnectJson.IndentedOptions);
            var tmp = target + ".tmp";
            File.WriteAllText(tmp, json);
            File.Move(tmp, target, overwrite: true);
        }
        catch
        {
            // Evita falha fatal se disco estiver temporariamente indisponível
        }
    }
}
