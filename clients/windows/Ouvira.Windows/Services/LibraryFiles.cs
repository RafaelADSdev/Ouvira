using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

internal static class LibraryFiles
{
    public const int MaxCoverBytes = 5 * 1024 * 1024;
    private const int MaxCoverSide = 4096;
    private const int StoredCoverSide = 768;

    private static string AppDirectory => Path.GetDirectoryName(StatePersistence.StateFilePath)!;

    public static string StateName(string scope) => $"library-{ReplaySanitizer.SanitizeScopeKey(scope)}.json";

    private static string CoverPath(string scope, string recordingId) => Path.Combine(AppDirectory, "library-covers",
        ReplaySanitizer.SanitizeScopeKey(scope), $"{ReplaySanitizer.SanitizeRecordingId(recordingId)}.png");

    public static bool IsOnLocalDrive(string path)
    {
        if (!Path.IsPathFullyQualified(path) || path.StartsWith(@"\\", StringComparison.Ordinal)) return false;
        var root = Path.GetPathRoot(path);
        return root is { Length: 3 } && new DriveInfo(root).DriveType is DriveType.Fixed or DriveType.Removable or DriveType.Ram;
    }

    public static bool IsLocalFile(string? path, string? expectedRecordingId = null)
    {
        if (path is null) return false;
        try
        {
            CheckLocalPath(path);
            var file = new FileInfo(path);
            var attributes = file.Attributes;
            return file.Exists && !attributes.HasFlag(FileAttributes.Hidden) && !TrackSourceClassifier.IsCloudOnly(attributes) &&
                (expectedRecordingId is null || TextLogic.MakeRecordingId(file.Name, file.Length, file.LastWriteTimeUtc.Ticks) == expectedRecordingId);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or ArgumentException)
        {
            return false;
        }
    }

    public static bool IsHiddenLocalFile(string path)
    {
        try
        {
            CheckLocalPath(path);
            return File.GetAttributes(path).HasFlag(FileAttributes.Hidden);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or ArgumentException) { return false; }
    }

    private static void CheckLocalPath(string path)
    {
        if (!IsOnLocalDrive(path)) throw new LibraryBackupException("Selecione um arquivo salvo em uma unidade local.");

        // Links e junções podem redirecionar para uma unidade diferente da exibida pelo seletor.
        var file = new FileInfo(path);
        if (file.LinkTarget is not null) throw new LibraryBackupException("Selecione o arquivo local diretamente.");
        for (var directory = file.Directory; directory is not null; directory = directory.Parent)
        {
            if (directory.LinkTarget is not null ||
                (directory.Exists && TrackSourceClassifier.IsCloudOnly(directory.Attributes)))
                throw new LibraryBackupException("Selecione um arquivo em uma pasta local disponível.");
        }
    }

    public static byte[] ReadBackup(string path) => ReadFile(path, LibraryBackupCodec.MaxBytes, "O backup deve ter até 8 MiB.");

    public static void WriteBackup(string path, byte[] bytes)
    {
        CheckLocalPath(path);
        var relative = Path.GetRelativePath(AppDirectory, path);
        if (!Path.GetExtension(path).Equals(".json", StringComparison.OrdinalIgnoreCase) ||
            (!Path.IsPathRooted(relative) && !relative.StartsWith(".." + Path.DirectorySeparatorChar, StringComparison.Ordinal)))
            throw new LibraryBackupException("Salve o JSON fora da pasta de dados do Ouvira.");
        if (File.Exists(path) && TrackSourceClassifier.IsCloudOnly(File.GetAttributes(path)))
            throw new LibraryBackupException("Escolha um destino já disponível neste computador.");
        WriteAtomically(path, bytes);
    }

    public static BitmapSource ReadCoverSelection(string path)
    {
        var bytes = ReadFile(path, MaxCoverBytes, "A capa deve ter até 5 MiB.");
        return ReadCoverBytes(bytes);
    }

    public static BitmapSource ReadCoverBytes(byte[] bytes)
    {
        if (bytes.Length == 0 || bytes.Length > MaxCoverBytes)
            throw new LibraryBackupException("A capa deve ter até 5 MiB.");
        using var input = new MemoryStream(bytes);
        var decoder = BitmapDecoder.Create(input, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.None);
        if (decoder is not (JpegBitmapDecoder or PngBitmapDecoder) || decoder.Frames.Count != 1)
            throw new LibraryBackupException("Selecione uma imagem PNG ou JPEG válida.");
        var frame = decoder.Frames[0];
        if (frame.PixelWidth is < 1 or > MaxCoverSide || frame.PixelHeight is < 1 or > MaxCoverSide)
            throw new LibraryBackupException("A capa deve ter até 4096 × 4096 pixels.");

        var scale = Math.Min(1d, (double)StoredCoverSide / Math.Max(frame.PixelWidth, frame.PixelHeight));
        BitmapSource source = scale < 1 ? new TransformedBitmap(frame, new ScaleTransform(scale, scale)) : frame;
        var converted = new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
        var stride = converted.PixelWidth * 4;
        var pixels = new byte[stride * converted.PixelHeight];
        converted.CopyPixels(pixels, stride, 0);
        var cover = BitmapSource.Create(converted.PixelWidth, converted.PixelHeight, 96, 96, PixelFormats.Bgra32, null, pixels, stride);
        cover.Freeze();
        return cover;
    }

    public static void SaveCover(string scope, string recordingId, BitmapSource source)
    {
        var path = CoverPath(scope, recordingId);
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        using var output = new MemoryStream();
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(source));
        encoder.Save(output);
        WriteAtomically(path, output.ToArray());
    }

    public static BitmapSource? LoadCover(string scope, string recordingId)
    {
        try { return ReadCoverSelection(CoverPath(scope, recordingId)); }
        catch (Exception error) when (IsFileError(error)) { return null; }
    }

    public static void RemoveCover(string scope, string recordingId) => File.Delete(CoverPath(scope, recordingId));

    public static bool IsFileError(Exception error) => error is IOException or UnauthorizedAccessException or ArgumentException or
        NotSupportedException or FormatException or InvalidOperationException or System.Runtime.InteropServices.COMException;

    private static byte[] ReadFile(string path, int maxBytes, string limitMessage)
    {
        CheckLocalPath(path);
        if (TrackSourceClassifier.IsCloudOnly(File.GetAttributes(path)))
            throw new LibraryBackupException("Disponibilize o arquivo neste computador antes de selecioná-lo.");
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        var length = stream.Length;
        if (length > maxBytes) throw new LibraryBackupException(limitMessage);
        var bytes = new byte[(int)length];
        stream.ReadExactly(bytes);
        return bytes;
    }

    private static void WriteAtomically(string path, byte[] bytes)
    {
        var temporary = $"{path}.{Guid.NewGuid():N}.tmp";
        try
        {
            using (var stream = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                stream.Write(bytes);
                stream.Flush(flushToDisk: true);
            }
            File.Move(temporary, path, overwrite: true);
        }
        finally
        {
            try { File.Delete(temporary); }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException) { }
        }
    }
}
