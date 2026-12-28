using System.IO;
using System.Text.Json;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

internal static class SelectionPersistence
{
    private static string PathFor(string fileName) => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Ouvira", fileName);

    public static T? Load<T>(string fileName) where T : class
    {
        try
        {
            using var file = File.OpenRead(PathFor(fileName));
            return JsonSerializer.Deserialize<T>(file, ConnectJson.Options);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException)
        {
            return null;
        }
    }

    public static bool TrySave<T>(string fileName, T document)
    {
        var path = PathFor(fileName);
        var temporary = $"{path}.{Guid.NewGuid():N}.tmp";
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            using (var file = File.Create(temporary))
            {
                JsonSerializer.Serialize(file, document, ConnectJson.IndentedOptions);
                file.Flush(flushToDisk: true);
            }
            File.Move(temporary, path, overwrite: true);
            return true;
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            try { File.Delete(temporary); }
            catch (Exception cleanupError) when (cleanupError is IOException or UnauthorizedAccessException) { }
            return false;
        }
    }
}
