using System.Runtime.InteropServices;
using Ouvira.Windows.Core;

namespace Ouvira.Windows.Services;

/// <summary>
/// Captura temporária de microfone (mono 11025 Hz, 16 bits, máx. 10 s) via Windows Multimedia (winmm.dll).
/// Mantém o áudio exclusivamente em memória durante a identificação e libera o dispositivo imediatamente
/// ao concluir, cancelar, sair da tela ou trocar de perfil.
/// </summary>
internal static class MicrophoneCapture
{
    private const int WaveMapper = -1;
    private const int CallbackNull = 0;
    private const int WhdrDone = 0x00000001;
    private const int SampleRate = AcousticMatcher.TargetSampleRate;
    private const int Channels = 1;
    private const int BitsPerSample = 16;
    private const int BlockAlign = Channels * (BitsPerSample / 8);
    private const int BufferCount = 4;
    private const int BufferDurationMs = 200; // Exactly 2,205 samples at 11,025 Hz.
    private const int SamplesPerBuffer = SampleRate * BufferDurationMs / 1000;
    private const int BytesPerBuffer = SamplesPerBuffer * BlockAlign;

    public static Task<float[]> CaptureAsync(
        int durationSeconds,
        Action<int>? onSecondsProgress,
        CancellationToken cancellationToken)
    {
        var clampedSeconds = Math.Clamp(durationSeconds, 1, AcousticMatcher.MicSampleSeconds);
        return Task.Run(() => CaptureInternal(clampedSeconds, onSecondsProgress, cancellationToken), cancellationToken);
    }

    private static float[] CaptureInternal(
        int durationSeconds,
        Action<int>? onSecondsProgress,
        CancellationToken cancellationToken)
    {
        var totalTargetSamples = durationSeconds * SampleRate;
        var collected = new short[totalTargetSamples];
        var written = 0;

        var format = new WaveFormatEx
        {
            FormatTag = 1, // WAVE_FORMAT_PCM
            Channels = Channels,
            SamplesPerSec = SampleRate,
            AvgBytesPerSec = SampleRate * BlockAlign,
            BlockAlign = BlockAlign,
            BitsPerSample = BitsPerSample,
            ExtraSize = 0,
        };

        var waveIn = IntPtr.Zero;
        var buffers = new byte[BufferCount][];
        var pins = new GCHandle[BufferCount];
        var headers = new WaveHdr[BufferCount];
        var headerPins = new GCHandle[BufferCount];
        var prepared = new bool[BufferCount];

        try
        {
            var openRes = waveInOpen(out waveIn, WaveMapper, ref format, IntPtr.Zero, IntPtr.Zero, CallbackNull);
            if (openRes != 0 || waveIn == IntPtr.Zero)
                throw new InvalidOperationException("Não foi possível abrir o microfone. Verifique se há dispositivo conectado e permissão de microfone ativada no Windows.");

            var headerSize = (uint)Marshal.SizeOf<WaveHdr>();
            for (var i = 0; i < BufferCount; i++)
            {
                buffers[i] = new byte[BytesPerBuffer];
                pins[i] = GCHandle.Alloc(buffers[i], GCHandleType.Pinned);
                headers[i] = new WaveHdr
                {
                    Data = pins[i].AddrOfPinnedObject(),
                    BufferLength = BytesPerBuffer,
                    Flags = 0,
                };
                headerPins[i] = GCHandle.Alloc(headers[i], GCHandleType.Pinned);

                var prep = waveInPrepareHeader(waveIn, headerPins[i].AddrOfPinnedObject(), headerSize);
                if (prep != 0) throw new InvalidOperationException("Falha ao preparar buffer do microfone.");
                prepared[i] = true;

                var add = waveInAddBuffer(waveIn, headerPins[i].AddrOfPinnedObject(), headerSize);
                if (add != 0) throw new InvalidOperationException("Falha ao enfileirar buffer do microfone.");
            }

            if (waveInStart(waveIn) != 0)
                throw new InvalidOperationException("Não foi possível iniciar a gravação pelo microfone.");

            var deadline = Environment.TickCount64 + durationSeconds * 1000L + 2000;
            var next = 0;
            var lastReportedSecond = -1;
            onSecondsProgress?.Invoke(0);
            lastReportedSecond = 0;

            while (written < totalTargetSamples)
            {
                if (cancellationToken.IsCancellationRequested)
                {
                    Array.Clear(collected, 0, collected.Length);
                    cancellationToken.ThrowIfCancellationRequested();
                }

                if (Environment.TickCount64 >= deadline)
                    throw new TimeoutException("O microfone não entregou o trecho a tempo.");
                var anyDone = false;
                // Read in submission order, even if a scheduler stall filled the whole ring.
                for (var count = 0; count < BufferCount && written < totalTargetSamples; count++)
                {
                    var i = next;
                    var hdrPtr = headerPins[i].AddrOfPinnedObject();
                    var hdr = Marshal.PtrToStructure<WaveHdr>(hdrPtr);
                    if ((hdr.Flags & WhdrDone) == 0) break;
                    next = (next + 1) % BufferCount;

                    anyDone = true;
                    var bytesRecorded = (int)Math.Min(hdr.BytesRecorded, (uint)BytesPerBuffer);
                    var samplesRecorded = bytesRecorded / sizeof(short);
                    var toCopy = Math.Min(samplesRecorded, totalTargetSamples - written);
                    if (toCopy > 0)
                    {
                        Buffer.BlockCopy(buffers[i], 0, collected, written * sizeof(short), toCopy * sizeof(short));
                        written += toCopy;
                    }

                    var seconds = Math.Min(durationSeconds, written / SampleRate);
                    if (seconds != lastReportedSecond)
                    {
                        lastReportedSecond = seconds;
                        onSecondsProgress?.Invoke(seconds);
                    }

                    if (written < totalTargetSamples)
                    {
                        hdr.BytesRecorded = 0;
                        hdr.Flags &= ~WhdrDone;
                        Marshal.StructureToPtr(hdr, hdrPtr, fDeleteOld: false);
                        if (waveInAddBuffer(waveIn, hdrPtr, headerSize) != 0)
                            throw new InvalidOperationException("O microfone parou de responder.");
                    }
                }

                if (!anyDone) Thread.Sleep(25);
            }

            onSecondsProgress?.Invoke(durationSeconds);
            var normalized = new float[written];
            for (var i = 0; i < written; i++)
                normalized[i] = Math.Clamp(collected[i] / 32768f, -1f, 1f);
            return normalized;
        }
        finally
        {
            Array.Clear(collected, 0, collected.Length);

            if (waveIn != IntPtr.Zero)
            {
                try { _ = waveInStop(waveIn); } catch { }
                try { _ = waveInReset(waveIn); } catch { }

                var headerSize = (uint)Marshal.SizeOf<WaveHdr>();
                for (var i = 0; i < BufferCount; i++)
                {
                    if (prepared[i] && headerPins[i].IsAllocated)
                    {
                        try { _ = waveInUnprepareHeader(waveIn, headerPins[i].AddrOfPinnedObject(), headerSize); } catch { }
                    }
                }
                try { _ = waveInClose(waveIn); } catch { }
            }

            for (var i = 0; i < BufferCount; i++)
            {
                if (headerPins[i].IsAllocated) headerPins[i].Free();
                if (pins[i].IsAllocated) pins[i].Free();
                if (buffers[i] is not null) Array.Clear(buffers[i], 0, buffers[i].Length);
            }
        }
    }

    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    private struct WaveFormatEx
    {
        public ushort FormatTag;
        public ushort Channels;
        public int SamplesPerSec;
        public int AvgBytesPerSec;
        public ushort BlockAlign;
        public ushort BitsPerSample;
        public ushort ExtraSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct WaveHdr
    {
        public IntPtr Data;
        public uint BufferLength;
        public uint BytesRecorded;
        public IntPtr User;
        public int Flags;
        public uint Loops;
        public IntPtr Next;
        public IntPtr Reserved;
    }

    [DllImport("winmm.dll")]
    private static extern int waveInOpen(out IntPtr phwi, int uDeviceID, ref WaveFormatEx pwfx, IntPtr dwCallback, IntPtr dwInstance, int fdwOpen);

    [DllImport("winmm.dll")]
    private static extern int waveInPrepareHeader(IntPtr hwi, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    private static extern int waveInUnprepareHeader(IntPtr hwi, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    private static extern int waveInAddBuffer(IntPtr hwi, IntPtr pwh, uint cbwh);

    [DllImport("winmm.dll")]
    private static extern int waveInStart(IntPtr hwi);

    [DllImport("winmm.dll")]
    private static extern int waveInStop(IntPtr hwi);

    [DllImport("winmm.dll")]
    private static extern int waveInReset(IntPtr hwi);

    [DllImport("winmm.dll")]
    private static extern int waveInClose(IntPtr hwi);
}
