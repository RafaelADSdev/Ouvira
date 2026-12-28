namespace Ouvira.Windows.Core;

public static class StorageSourceKind
{
    public const string Local = "local";
    public const string OneDrive = "onedrive";
    public const string Dropbox = "dropbox";
    public const string GoogleDrive = "gdrive";
    public const string Nas = "nas";

    public static string DisplayName(string? kind) => (kind ?? Local).Trim().ToLowerInvariant() switch
    {
        OneDrive => "OneDrive (pasta sincronizada)",
        Dropbox => "Dropbox (pasta sincronizada)",
        GoogleDrive => "Google Drive (pasta sincronizada)",
        Nas => "NAS / Rede local",
        _ => "Pasta local",
    };

    public static string ShortLabel(string? kind) => (kind ?? Local).Trim().ToLowerInvariant() switch
    {
        OneDrive => "OneDrive",
        Dropbox => "Dropbox",
        GoogleDrive => "Drive (pasta)",
        Nas => "NAS / Rede",
        _ => "Local",
    };
}

public sealed record NetworkDriveSnapshot(string RootPath, string VolumeLabel, bool IsReady, bool IsNetwork);

public sealed record SyncedFolderCandidate(
    string Kind,
    string Label,
    string? SuggestedPath,
    bool Available,
    string StatusText,
    string AccessNote);

/// <summary>
/// Detecta pastas locais sincronizadas pelo Windows (OneDrive, Dropbox, Google Drive e NAS)
/// sem varrer músicas automaticamente, sem excluir originais, sem uploads e sem usar OAuth direto.
/// </summary>
public sealed class SyncedFolderDetector
{
    private readonly Func<string, string?> _getEnv;
    private readonly Func<string, bool> _dirExists;
    private readonly Func<string, IEnumerable<string>> _listSubDirs;
    private readonly Func<IEnumerable<NetworkDriveSnapshot>> _listDrives;

    public SyncedFolderDetector(
        Func<string, string?>? getEnv = null,
        Func<string, bool>? dirExists = null,
        Func<string, IEnumerable<string>>? listSubDirs = null,
        Func<IEnumerable<NetworkDriveSnapshot>>? listDrives = null)
    {
        _getEnv = getEnv ?? Environment.GetEnvironmentVariable;
        _dirExists = dirExists ?? Directory.Exists;
        _listSubDirs = listSubDirs ?? (path =>
        {
            try { return Directory.Exists(path) ? Directory.EnumerateDirectories(path) : []; }
            catch { return []; }
        });
        _listDrives = listDrives ?? ReadSystemDrives;
    }

    public IReadOnlyList<SyncedFolderCandidate> DetectCandidates()
    {
        var results = new List<SyncedFolderCandidate>();
        var userProfile = (_getEnv("USERPROFILE") ?? string.Empty).Trim();

        // 1. OneDrive
        var oneDrivePaths = new List<string>();
        foreach (var varName in new[] { "OneDrive", "OneDriveConsumer", "OneDriveCommercial" })
        {
            var val = (_getEnv(varName) ?? string.Empty).Trim();
            if (!string.IsNullOrEmpty(val) && _dirExists(val) && !oneDrivePaths.Contains(val, StringComparer.OrdinalIgnoreCase))
            {
                oneDrivePaths.Add(val);
            }
        }
        if (!string.IsNullOrEmpty(userProfile))
        {
            var defaultOd = Path.Combine(userProfile, "OneDrive");
            if (_dirExists(defaultOd) && !oneDrivePaths.Contains(defaultOd, StringComparer.OrdinalIgnoreCase))
            {
                oneDrivePaths.Add(defaultOd);
            }
            foreach (var sub in _listSubDirs(userProfile))
            {
                var name = Path.GetFileName(sub);
                if (name.StartsWith("OneDrive - ", StringComparison.OrdinalIgnoreCase) &&
                    !oneDrivePaths.Contains(sub, StringComparer.OrdinalIgnoreCase))
                {
                    oneDrivePaths.Add(sub);
                }
            }
        }
        if (oneDrivePaths.Count > 0)
        {
            foreach (var path in oneDrivePaths)
            {
                results.Add(new SyncedFolderCandidate(
                    StorageSourceKind.OneDrive,
                    "OneDrive",
                    path,
                    Available: true,
                    StatusText: "Disponível · seleção manual necessária",
                    AccessNote: "Pasta sincronizada do Windows (não usa OAuth direto)."));
            }
        }
        else
        {
            results.Add(new SyncedFolderCandidate(
                StorageSourceKind.OneDrive,
                "OneDrive",
                null,
                Available: false,
                StatusText: "Não encontrado automaticamente · você pode escolher a pasta manualmente",
                AccessNote: "Pasta sincronizada do Windows (não usa OAuth direto)."));
        }

        // 2. Dropbox
        var dropboxPaths = new List<string>();
        if (!string.IsNullOrEmpty(userProfile))
        {
            var defaultDb = Path.Combine(userProfile, "Dropbox");
            if (_dirExists(defaultDb)) dropboxPaths.Add(defaultDb);
            foreach (var sub in _listSubDirs(userProfile))
            {
                var name = Path.GetFileName(sub);
                if (name.StartsWith("Dropbox (", StringComparison.OrdinalIgnoreCase) &&
                    !dropboxPaths.Contains(sub, StringComparer.OrdinalIgnoreCase))
                {
                    dropboxPaths.Add(sub);
                }
            }
        }
        if (dropboxPaths.Count > 0)
        {
            foreach (var path in dropboxPaths)
            {
                results.Add(new SyncedFolderCandidate(
                    StorageSourceKind.Dropbox,
                    "Dropbox",
                    path,
                    Available: true,
                    StatusText: "Disponível · seleção manual necessária",
                    AccessNote: "Pasta sincronizada do Windows (não usa OAuth direto)."));
            }
        }
        else
        {
            results.Add(new SyncedFolderCandidate(
                StorageSourceKind.Dropbox,
                "Dropbox",
                null,
                Available: false,
                StatusText: "Não encontrado automaticamente · você pode escolher a pasta manualmente",
                AccessNote: "Pasta sincronizada do Windows (não usa OAuth direto)."));
        }

        // 3. Google Drive (pasta sincronizada ≠ OAuth direto)
        var drivePaths = new List<string>();
        if (!string.IsNullOrEmpty(userProfile))
        {
            foreach (var folderName in new[] { "Google Drive", "Meu Drive", "My Drive" })
            {
                var candidate = Path.Combine(userProfile, folderName);
                if (_dirExists(candidate) && !drivePaths.Contains(candidate, StringComparer.OrdinalIgnoreCase))
                {
                    drivePaths.Add(candidate);
                }
            }
        }

        IReadOnlyList<NetworkDriveSnapshot> drives;
        try { drives = _listDrives().ToList(); }
        catch { drives = []; }

        foreach (var drv in drives)
        {
            if (!drv.IsReady) continue;
            var labelMatches = drv.VolumeLabel.Contains("Google Drive", StringComparison.OrdinalIgnoreCase);
            if (labelMatches)
            {
                foreach (var subName in new[] { "Meu Drive", "My Drive" })
                {
                    var sub = Path.Combine(drv.RootPath, subName);
                    if (_dirExists(sub) && !drivePaths.Contains(sub, StringComparer.OrdinalIgnoreCase))
                    {
                        drivePaths.Add(sub);
                    }
                }
                if (!drivePaths.Contains(drv.RootPath, StringComparer.OrdinalIgnoreCase))
                {
                    drivePaths.Add(drv.RootPath);
                }
            }
        }

        if (drivePaths.Count > 0)
        {
            foreach (var path in drivePaths)
            {
                results.Add(new SyncedFolderCandidate(
                    StorageSourceKind.GoogleDrive,
                    "Google Drive (pasta sincronizada)",
                    path,
                    Available: true,
                    StatusText: "Disponível · seleção manual necessária",
                    AccessNote: "Acesso pela pasta do sistema (diferente do OAuth direto do Google Drive)."));
            }
        }
        else
        {
            results.Add(new SyncedFolderCandidate(
                StorageSourceKind.GoogleDrive,
                "Google Drive (pasta sincronizada)",
                null,
                Available: false,
                StatusText: "Não encontrado automaticamente · você pode escolher a pasta manualmente",
                AccessNote: "Acesso pela pasta do sistema (diferente do OAuth direto do Google Drive)."));
        }

        // 4. NAS / Rede local
        var netDrives = drives.Where(d => d.IsNetwork).ToList();
        if (netDrives.Count > 0)
        {
            foreach (var drv in netDrives)
            {
                var label = string.IsNullOrWhiteSpace(drv.VolumeLabel)
                    ? $"NAS / Rede ({drv.RootPath.TrimEnd('\\')})"
                    : $"NAS / Rede ({drv.RootPath.TrimEnd('\\')} · {drv.VolumeLabel})";
                results.Add(new SyncedFolderCandidate(
                    StorageSourceKind.Nas,
                    label,
                    drv.RootPath,
                    Available: drv.IsReady,
                    StatusText: drv.IsReady
                        ? "Unidade acessível · seleção manual necessária"
                        : "Unidade mapeada desconectada ou indisponível",
                    AccessNote: "Acesso pela rede local do Windows (não usa OAuth direto)."));
            }
        }
        else
        {
            results.Add(new SyncedFolderCandidate(
                StorageSourceKind.Nas,
                "NAS / Rede local",
                null,
                Available: false,
                StatusText: "Nenhuma unidade de rede mapeada · selecione uma pasta \\\\servidor\\pasta manualmente",
                AccessNote: "Acesso pela rede local do Windows (não usa OAuth direto)."));
        }

        return results;
    }

    private static IEnumerable<NetworkDriveSnapshot> ReadSystemDrives()
    {
        var list = new List<NetworkDriveSnapshot>();
        try
        {
            foreach (var d in DriveInfo.GetDrives())
            {
                var isNet = d.DriveType == DriveType.Network;
                var ready = false;
                var label = string.Empty;
                try
                {
                    ready = d.IsReady;
                    if (ready) label = d.VolumeLabel ?? string.Empty;
                }
                catch
                {
                    ready = false;
                }
                list.Add(new NetworkDriveSnapshot(d.Name, label, ready, isNet));
            }
        }
        catch
        {
            // Mantém UI resiliente caso enumeração de unidades falhe.
        }
        return list;
    }
}

public static class TrackSourceClassifier
{
    private const FileAttributes RecallOnOpen = (FileAttributes)0x00040000;
    private const FileAttributes RecallOnDataAccess = (FileAttributes)0x00400000;

    public static bool IsCloudOnly(FileAttributes attributes) =>
        (attributes & (FileAttributes.Offline | RecallOnOpen | RecallOnDataAccess)) != 0;

    public static string InferSourceKind(string? path, Func<string, string?>? getEnv = null)
    {
        if (string.IsNullOrWhiteSpace(path)) return StorageSourceKind.Local;
        var p = path.Trim();

        if (p.StartsWith(@"\\", StringComparison.Ordinal))
        {
            return StorageSourceKind.Nas;
        }

        var reader = getEnv ?? Environment.GetEnvironmentVariable;
        foreach (var varName in new[] { "OneDrive", "OneDriveConsumer", "OneDriveCommercial" })
        {
            var root = (reader(varName) ?? string.Empty).Trim();
            if (!string.IsNullOrEmpty(root) && IsUnderRoot(p, root))
            {
                return StorageSourceKind.OneDrive;
            }
        }

        if (p.Contains(@"\OneDrive", StringComparison.OrdinalIgnoreCase)) return StorageSourceKind.OneDrive;
        if (p.Contains(@"\Dropbox", StringComparison.OrdinalIgnoreCase)) return StorageSourceKind.Dropbox;
        if (p.Contains(@"\Google Drive", StringComparison.OrdinalIgnoreCase)
            || p.Contains(@"\Meu Drive", StringComparison.OrdinalIgnoreCase)
            || p.Contains(@"\My Drive", StringComparison.OrdinalIgnoreCase))
        {
            return StorageSourceKind.GoogleDrive;
        }

        return StorageSourceKind.Local;
    }

    private static bool IsUnderRoot(string path, string root)
    {
        var normRoot = root.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
        var normPath = path.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
        return normPath.StartsWith(normRoot, StringComparison.OrdinalIgnoreCase);
    }
}
