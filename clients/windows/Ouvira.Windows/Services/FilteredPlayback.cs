using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

internal sealed class FilteredPlayback
{
    private readonly CancellationTokenSource _stop = new();
    private long _requestedSeek = -1;
    private long _position;
    private long _duration;
    private volatile bool _desiredPlaying;
    private double _volume;

    public long PositionMs
    {
        get
        {
            var requested = Volatile.Read(ref _requestedSeek);
            return requested >= 0 ? requested : Volatile.Read(ref _position);
        }
    }

    public long DurationMs => Volatile.Read(ref _duration);

    public FilteredPlayback(string path, string? endpointId, EqualizerSettings settings, long position,
        bool playing, double volume, Action<long> opened, Action ended, Action failed)
    {
        _desiredPlaying = playing;
        _volume = volume;
        _position = position;
        var cancellation = _stop.Token;
        _ = Task.Factory.StartNew(() =>
        {
            try
            {
                Run(path, endpointId, settings, position, opened, cancellation);
                if (!cancellation.IsCancellationRequested) ended();
            }
            catch (Exception) when (cancellation.IsCancellationRequested) { }
            catch (Exception) { failed(); }
        }, CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
    }

    public void SetPlaying(bool playing) => _desiredPlaying = playing;
    public void SetVolume(double volume) => Volatile.Write(ref _volume, volume);
    public void Seek(long position) => Interlocked.Exchange(ref _requestedSeek, position);
    public void Cancel() => _stop.Cancel();

    private void Run(string path, string? endpointId, EqualizerSettings settings, long position,
        Action<long> opened, CancellationToken cancellation)
    {
        cancellation.ThrowIfCancellationRequested();
        using var pcm = new MediaFoundationPcm(path);
        using var output = new WasapiOutput(endpointId, pcm.SampleRate, pcm.Channels);
        var eq = new PcmEqualizer(settings, pcm.SampleRate, pcm.Channels);
        var originMs = ClampPosition(position, pcm.DurationMs);
        if (originMs > 0) pcm.Seek(originMs);
        Volatile.Write(ref _position, originMs);
        Volatile.Write(ref _duration, pcm.DurationMs);
        opened(pcm.DurationMs);

        long submittedFrames = 0;
        short[]? block = null;
        var offset = 0;
        var eof = false;
        while (!cancellation.IsCancellationRequested)
        {
            var seek = Interlocked.Exchange(ref _requestedSeek, -1);
            if (seek >= 0)
            {
                originMs = ClampPosition(seek, pcm.DurationMs);
                Volatile.Write(ref _position, originMs);
                output.Reset();
                pcm.Seek(originMs);
                eq = new PcmEqualizer(settings, pcm.SampleRate, pcm.Channels);
                submittedFrames = 0;
                offset = 0;
                block = null;
                eof = false;
            }

            var playing = _desiredPlaying;
            if (!playing) output.SetRunning(false);
            var pending = output.PendingFrames;
            var played = Math.Max(0, submittedFrames - pending);
            Volatile.Write(ref _position, ClampPosition(originMs + played * 1000 / pcm.SampleRate, pcm.DurationMs));
            if (eof && pending == 0) return;

            if (playing)
            {
                var available = output.Capacity - pending;
                while (available > 0 && _desiredPlaying && Volatile.Read(ref _requestedSeek) < 0)
                {
                    cancellation.ThrowIfCancellationRequested();
                    if (block is null || offset >= block.Length)
                    {
                        block = pcm.Read(cancellation, out var time100Ns);
                        if (block is null)
                        {
                            eof = true;
                            break;
                        }
                        offset = submittedFrames == 0
                            ? (int)Math.Clamp((originMs * 10_000 - time100Ns) * pcm.SampleRate / 10_000_000,
                                0, block.Length / pcm.Channels) * pcm.Channels
                            : 0;
                    }
                    var frames = Math.Min(available, (block.Length - offset) / pcm.Channels);
                    if (frames == 0) continue;
                    eq.Process(block.AsSpan(offset, frames * pcm.Channels), Volatile.Read(ref _volume));
                    output.Write(block, offset, frames);
                    offset += frames * pcm.Channels;
                    submittedFrames += frames;
                    available -= frames;
                }
                cancellation.ThrowIfCancellationRequested();
                if (_desiredPlaying && (submittedFrames > 0 || pending > 0)) output.SetRunning(true);
            }
            Thread.Sleep(10);
        }
    }

    private static long ClampPosition(long position, long duration) =>
        Math.Clamp(position, 0, duration > 0 ? duration : int.MaxValue);
}
