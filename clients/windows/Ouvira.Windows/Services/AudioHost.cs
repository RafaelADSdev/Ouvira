using System.IO;
using System.Windows.Media;

namespace Ouvira.Windows.Services;

/// <summary>
/// Motor de reprodução nativo Windows via WPF MediaPlayer (Windows Media Foundation).
/// Reproduz arquivos locais (MP3, WAV, M4A, WMA, AAC, FLAC) sem depender de navegador.
/// </summary>
public sealed class AudioHost : IDisposable
{
    private readonly MediaPlayer _player = new();
    private string? _loadedPath;

    public bool IsPlaying { get; private set; }
    public string? LoadedPath => _loadedPath;

    public long PositionMs => (long)Math.Max(0, _player.Position.TotalMilliseconds);

    public long DurationMs => _player.NaturalDuration.HasTimeSpan
        ? (long)Math.Max(0, _player.NaturalDuration.TimeSpan.TotalMilliseconds)
        : 0;

    public double Volume
    {
        get => _player.Volume;
        set => _player.Volume = Math.Clamp(value, 0.0, 1.0);
    }

    public event Action? MediaEnded;
    public event Action<long>? MediaOpened;
    public event Action<string>? MediaFailed;

    public AudioHost()
    {
        _player.Volume = 0.85;
        _player.MediaEnded += (_, _) =>
        {
            IsPlaying = false;
            MediaEnded?.Invoke();
        };
        _player.MediaOpened += (_, _) =>
        {
            MediaOpened?.Invoke(DurationMs);
        };
        _player.MediaFailed += (_, e) =>
        {
            IsPlaying = false;
            MediaFailed?.Invoke(e.ErrorException?.Message ?? "Erro ao abrir mídia local.");
        };
    }

    public bool Load(string filePath, long startPositionMs = 0, bool autoPlay = false)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath))
        {
            return false;
        }
        _player.Open(new Uri(filePath, UriKind.Absolute));
        _loadedPath = filePath;
        if (startPositionMs > 0)
        {
            _player.Position = TimeSpan.FromMilliseconds(startPositionMs);
        }
        if (autoPlay)
        {
            _player.Play();
            IsPlaying = true;
        }
        else
        {
            _player.Pause();
            IsPlaying = false;
        }
        return true;
    }

    public void Play()
    {
        if (string.IsNullOrEmpty(_loadedPath)) return;
        _player.Play();
        IsPlaying = true;
    }

    public void Pause()
    {
        _player.Pause();
        IsPlaying = false;
    }

    public void Seek(long positionMs)
    {
        if (string.IsNullOrEmpty(_loadedPath)) return;
        var clamped = Math.Max(0, positionMs);
        if (DurationMs > 0) clamped = Math.Min(clamped, DurationMs);
        _player.Position = TimeSpan.FromMilliseconds(clamped);
    }

    public void Stop()
    {
        _player.Stop();
        IsPlaying = false;
    }

    public void Unload()
    {
        _player.Close();
        _loadedPath = null;
        IsPlaying = false;
    }

    public void Dispose() => Unload();
}
