using System.IO;
using System.Text.Json;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

/// <summary>
/// Persistência local atômica dos downloads gerenciados e do Modo Viagem 2.0 em offline-state.json.
/// As cópias de áudio ficam isoladas por escopo em %LOCALAPPDATA%\Ouvira\offline-copies\&lt;escopo&gt;.
/// Nenhum segredo, token ou URL de rede é gravado aqui.
/// </summary>
public static class OfflinePersistence
{
    public static string OfflineBaseDirectory => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "Ouvira",
        "offline-copies");

    public static string OfflineStateFilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "Ouvira",
        "offline-state.json");

    public static OfflineManifestDocument Load(string? path = null)
    {
        var target = string.IsNullOrWhiteSpace(path) ? OfflineStateFilePath : path;
        try
        {
            if (!File.Exists(target)) return new OfflineManifestDocument();
            var json = File.ReadAllText(target);
            return JsonSerializer.Deserialize<OfflineManifestDocument>(json, ConnectJson.Options)
                ?? new OfflineManifestDocument();
        }
        catch
        {
            return new OfflineManifestDocument();
        }
    }

    public static void Save(OfflineManifestDocument document, string? path = null)
    {
        var target = string.IsNullOrWhiteSpace(path) ? OfflineStateFilePath : path;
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
            // Evita falha fatal se disco estiver temporariamente indisponível.
        }
    }
}
