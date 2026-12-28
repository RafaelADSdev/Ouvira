using System.IO;
using System.Text.Json;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

public static class StatePersistence
{
    public static string StateFilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "Ouvira",
        "windows-state.json");

    public static PlayerCheckpoint? Load()
    {
        try
        {
            if (!File.Exists(StateFilePath)) return null;
            var json = File.ReadAllText(StateFilePath);
            return JsonSerializer.Deserialize<PlayerCheckpoint>(json, ConnectJson.Options);
        }
        catch
        {
            return null;
        }
    }

    public static void Save(PlayerCheckpoint checkpoint)
    {
        try
        {
            var dir = Path.GetDirectoryName(StateFilePath);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            var json = JsonSerializer.Serialize(checkpoint, ConnectJson.IndentedOptions);
            File.WriteAllText(StateFilePath, json);
        }
        catch
        {
            // Evita falha fatal se disco estiver temporariamente indisponível
        }
    }
}
