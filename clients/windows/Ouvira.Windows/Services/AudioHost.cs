using System.IO;
using System.Windows.Media;
using System.Windows.Threading;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

public sealed class AudioHost : IDisposable
{
    private readonly Dispatcher _dispatcher = Dispatcher.CurrentDispatcher;
    private readonly Dictionary<(string Path, long Size, long Updated), double> _analysisCache = [];
    private MediaPlayer? _player;
    private FilteredPlayback? _filtered;
    private CancellationTokenSource? _analysis;
    private string? _outputId;
    private EqualizerSettings _equalizer = new();
    private bool _uniformVolume;
    private bool _disposed;
    private bool _openingWpf;
    private bool _filteredEnded;
    private long _pendingWpfPosition;
    private double _volume = 0.85;
    private double _attenuation = 1;
    private string _normalizationStatus = "Volume uniforme desligado.";
    private string _equalizerStatus = "Equalizador desligado.";

    public bool IsPlaying { get; private set; }
    public string? LoadedPath { get; private set; }
    public string ProcessingStatus => $"{_equalizerStatus} {_normalizationStatus}";
    public long PositionMs => _filtered?.PositionMs ?? (_openingWpf
        ? _pendingWpfPosition
        : (long)Math.Max(0, _player?.Position.TotalMilliseconds ?? 0));

    public long DurationMs => _filtered?.DurationMs ?? (_player?.NaturalDuration.HasTimeSpan == true
        ? (long)Math.Max(0, _player.NaturalDuration.TimeSpan.TotalMilliseconds)
        : 0);

    public double Volume
    {
        get => _volume;
        set
        {
            _volume = double.IsFinite(value) ? Math.Clamp(value, 0, 1) : 0.85;
            ApplyVolume();
        }
    }

    public event Action? MediaEnded;
    public event Action<long>? MediaOpened;
    public event Action<string>? MediaFailed;
    public event Action? ProcessingChanged;

    internal void SetProcessing(bool uniformVolume, EqualizerSettings equalizer, string? outputId)
    {
        equalizer = equalizer.Clamp();
        var restart = _equalizer != equalizer || (!equalizer.IsFlat && _outputId != outputId);
        var analyze = _uniformVolume != uniformVolume;
        _uniformVolume = uniformVolume;
        _equalizer = equalizer;
        _outputId = outputId;
        if (analyze) StartAnalysis();
        if (restart && LoadedPath is { } path)
            OpenRenderer(path, PositionMs);
        else if (LoadedPath is null)
            _equalizerStatus = equalizer.IsFlat ? "Equalizador desligado." : "Equalizador pronto para a próxima faixa.";
        if (analyze) ApplyPlaybackIntent();
        ProcessingChanged?.Invoke();
    }

    public bool Load(string filePath, long startPositionMs = 0, bool autoPlay = false)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath)) return false;
        CloseRenderer();
        LoadedPath = filePath;
        IsPlaying = autoPlay;
        StartAnalysis();
        OpenRenderer(filePath, startPositionMs);
        return true;
    }

    public void Play()
    {
        if (LoadedPath is not { } path) return;
        IsPlaying = true;
        if (_filteredEnded) OpenRenderer(path, 0);
        else ApplyPlaybackIntent();
    }

    public void Pause()
    {
        _player?.Pause();
        _filtered?.SetPlaying(false);
        IsPlaying = false;
    }

    public void Seek(long positionMs)
    {
        if (LoadedPath is not { } path) return;
        var clamped = Math.Max(0, positionMs);
        if (DurationMs > 0) clamped = Math.Min(clamped, DurationMs);
        if (_filteredEnded)
        {
            OpenRenderer(path, clamped);
            return;
        }
        if (_openingWpf) _pendingWpfPosition = clamped;
        else if (_player is not null) _player.Position = TimeSpan.FromMilliseconds(clamped);
        _filtered?.Seek(clamped);
    }

    public void Stop()
    {
        Pause();
        Seek(0);
    }

    public void Unload()
    {
        CloseRenderer();
        StopAnalysis();
        LoadedPath = null;
        IsPlaying = false;
        _equalizerStatus = _equalizer.IsFlat ? "Equalizador desligado." : "Equalizador pronto para a próxima faixa.";
        _normalizationStatus = _uniformVolume ? "Volume uniforme pronto para a próxima faixa." : "Volume uniforme desligado.";
        ProcessingChanged?.Invoke();
    }

    public void Dispose()
    {
        _disposed = true;
        Unload();
    }

    private void OpenRenderer(string path, long position)
    {
        CloseRenderer();
        if (_equalizer.IsFlat)
        {
            _equalizerStatus = "Equalizador desligado.";
            OpenWpf(path, position);
            return;
        }

        _equalizerStatus = "Preparando equalizador para a saída atual.";
        FilteredPlayback? player = null;
        player = new FilteredPlayback(path, _outputId, _equalizer, position, ShouldPlay, _volume * _attenuation,
            duration => Post(() =>
            {
                if (_filtered != player) return;
                _equalizerStatus = "Equalizador ativo na saída atual.";
                ProcessingChanged?.Invoke();
                MediaOpened?.Invoke(duration);
            }),
            () => Post(() =>
            {
                if (_filtered != player) return;
                _filteredEnded = true;
                IsPlaying = false;
                MediaEnded?.Invoke();
            }),
            () => Post(() =>
            {
                if (_filtered != player) return;
                var resume = player!.PositionMs;
                CloseRenderer();
                _equalizerStatus = "Equalizador indisponível para esta faixa ou saída. Reprodução pelo player padrão.";
                OpenWpf(path, resume);
                ProcessingChanged?.Invoke();
            }));
        _filtered = player;
    }

    private void OpenWpf(string path, long position)
    {
        var player = new MediaPlayer { Volume = _volume * _attenuation };
        _player = player;
        _openingWpf = true;
        _pendingWpfPosition = Math.Max(0, position);
        player.MediaOpened += (_, _) =>
        {
            if (_player != player) return;
            _openingWpf = false;
            if (_pendingWpfPosition > 0) Seek(_pendingWpfPosition);
            ApplyPlaybackIntent();
            MediaOpened?.Invoke(DurationMs);
        };
        player.MediaEnded += (_, _) =>
        {
            if (_player != player) return;
            IsPlaying = false;
            MediaEnded?.Invoke();
        };
        player.MediaFailed += (_, _) =>
        {
            if (_player != player) return;
            IsPlaying = false;
            MediaFailed?.Invoke("O Windows não conseguiu abrir o arquivo local.");
        };
        player.Open(new Uri(path, UriKind.Absolute));
        if (ShouldPlay && position == 0) player.Play();
        else player.Pause();
    }

    private void CloseRenderer()
    {
        var wpf = _player;
        _player = null;
        wpf?.Close();
        _openingWpf = false;
        var filtered = _filtered;
        _filtered = null;
        _filteredEnded = false;
        filtered?.Cancel();
    }

    private void StartAnalysis()
    {
        StopAnalysis();
        _normalizationStatus = "Volume uniforme desligado.";
        if (!_uniformVolume) return;
        if (LoadedPath is not { } path)
        {
            _normalizationStatus = "Volume uniforme pronto para a próxima faixa.";
            return;
        }
        (string Path, long Size, long Updated) key;
        try
        {
            var info = new FileInfo(path);
            key = (path, info.Length, info.LastWriteTimeUtc.Ticks);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            _normalizationStatus = "A análise de volume desta faixa está indisponível.";
            return;
        }
        if (_analysisCache.TryGetValue(key, out var cached))
        {
            CompleteAnalysis(cached);
            return;
        }

        _normalizationStatus = "Analisando o volume da faixa.";
        var source = new CancellationTokenSource();
        _analysis = source;
        _ = AnalyzeAsync(key, source);
    }

    private async Task AnalyzeAsync((string Path, long Size, long Updated) key, CancellationTokenSource source)
    {
        double? gain = null;
        var cancellation = source.Token;
        try
        {
            gain = await Task.Run(() => MediaFoundationPcm.Analyze(key.Path, cancellation), cancellation)
                .WaitAsync(TimeSpan.FromSeconds(6), cancellation).ConfigureAwait(false);
        }
        catch (Exception) { }
        Post(() =>
        {
            if (_analysis != source) return;
            _analysis = null;
            source.Cancel();
            source.Dispose();
            if (gain is { } measured)
            {
                if (_analysisCache.Count >= 256) _analysisCache.Clear();
                _analysisCache[key] = measured;
                CompleteAnalysis(measured);
            }
            else
            {
                _normalizationStatus = "A análise de volume desta faixa está indisponível.";
            }
            ApplyPlaybackIntent();
            ProcessingChanged?.Invoke();
        });
    }

    private void CompleteAnalysis(double gain)
    {
        _attenuation = gain;
        ApplyVolume();
        _normalizationStatus = gain < 0.999
            ? $"Volume uniforme ativo · {20 * Math.Log10(gain):0.0} dB nesta faixa."
            : "Volume uniforme ativo · esta faixa tocando no volume escolhido.";
    }

    private void StopAnalysis()
    {
        _analysis?.Cancel();
        _analysis?.Dispose();
        _analysis = null;
        _attenuation = 1;
        ApplyVolume();
    }

    private void ApplyVolume()
    {
        var effective = _volume * _attenuation;
        if (_player is not null) _player.Volume = effective;
        _filtered?.SetVolume(effective);
    }

    private bool ShouldPlay => IsPlaying && _analysis is null;

    private void ApplyPlaybackIntent()
    {
        _filtered?.SetPlaying(ShouldPlay);
        if (ShouldPlay && !_openingWpf) _player?.Play();
        else _player?.Pause();
    }

    private void Post(Action callback) => _dispatcher.BeginInvoke(() =>
    {
        if (!_disposed) callback();
    });
}
