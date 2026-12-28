using System.IO;
using System.Text.Json;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

/// <summary>
/// Persistência local isolada das playlists importadas por escopo de Replay em imported-playlists.json.
/// Nunca grava segredos, tokens, áudio ou caminhos privados de arquivos.
/// </summary>
public static class ImportPersistence
{
    public static string ImportsFilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "Ouvira",
        "imported-playlists.json");

    public static ImportLibraryDocument Load(string? path = null)
    {
        var target = string.IsNullOrWhiteSpace(path) ? ImportsFilePath : path;
        try
        {
            if (!File.Exists(target)) return new ImportLibraryDocument();
            var json = File.ReadAllText(target);
            return JsonSerializer.Deserialize<ImportLibraryDocument>(json, ConnectJson.Options)
                ?? new ImportLibraryDocument();
        }
        catch
        {
            return new ImportLibraryDocument();
        }
    }

    public static void Save(ImportLibraryDocument document, string? path = null)
    {
        var target = string.IsNullOrWhiteSpace(path) ? ImportsFilePath : path;
        try
        {
            var dir = Path.GetDirectoryName(target);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            var json = JsonSerializer.Serialize(document, ConnectJson.IndentedOptions);
            if (ReplaySanitizer.ContainsSensitiveLeak(json))
            {
                return;
            }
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
