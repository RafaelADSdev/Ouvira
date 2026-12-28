using System.IO;
using System.Runtime.InteropServices;

namespace Ouvira.Windows.Services;

internal sealed class MediaFoundationPcm : IDisposable
{
    private const int AllStreams = unchecked((int)0xfffffffe);
    private const int FirstAudioStream = unchecked((int)0xfffffffd);
    private const int MediaSource = unchecked((int)0xffffffff);
    private const int EndOfStream = 0x2;
    private const int CurrentTypeChanged = 0x20;

    private static readonly Guid MajorType = new("48eba18e-f8c9-4687-bf11-0a74c9f96a8f");
    private static readonly Guid Subtype = new("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
    private static readonly Guid AudioType = new("73647561-0000-0010-8000-00aa00389b71");
    private static readonly Guid PcmType = new("00000001-0000-0010-8000-00aa00389b71");
    private static readonly Guid BitsKey = new("f2deb57f-40fa-4764-aa33-ed4f2d1ff669");
    private static readonly Guid RateKey = new("5faeeae7-0290-4c31-9e8a-c534f68d9dba");
    private static readonly Guid ChannelsKey = new("37e48bf5-645e-4c5b-89de-ada9e29b696a");
    private static readonly Guid DurationKey = new("6c990d33-bb8e-477a-8598-0d5d96fcd88a");
    private ISourceReader? _reader;
    private bool _started;
    private bool _eof;

    public int SampleRate { get; }
    public int Channels { get; }
    public long DurationMs { get; }

    public MediaFoundationPcm(string path)
    {
        try
        {
            Marshal.ThrowExceptionForHR(MFStartup(0x00020070, 0));
            _started = true;
            MFCreateSourceReaderFromURL(path, IntPtr.Zero, out _reader);
            _reader.SetStreamSelection(AllStreams, false);
            _reader.SetStreamSelection(FirstAudioStream, true);
            MFCreateMediaType(out var type);
            try
            {
                var attributes = (IAttributes)type;
                attributes.SetGuid(MajorType, AudioType);
                attributes.SetGuid(Subtype, PcmType);
                attributes.SetUInt32(BitsKey, 16);
                _reader.SetCurrentMediaType(FirstAudioStream, IntPtr.Zero, type);
            }
            finally { Marshal.ReleaseComObject(type); }

            _reader.GetCurrentMediaType(FirstAudioStream, out var actualType);
            try
            {
                var attributes = (IAttributes)actualType;
                attributes.GetUInt32(RateKey, out var rate);
                attributes.GetUInt32(ChannelsKey, out var channels);
                attributes.GetUInt32(BitsKey, out var bits);
                if (bits != 16 || channels is < 1 or > 32 || rate is < 8000 or > 384000)
                    throw new NotSupportedException("Formato PCM indisponível.");
                SampleRate = rate;
                Channels = channels;
            }
            finally { Marshal.ReleaseComObject(actualType); }

            if (_reader.GetPresentationAttribute(MediaSource, DurationKey, out var duration) >= 0)
            {
                try { DurationMs = duration.Type == 21 ? Math.Max(0, duration.Value / 10_000) : 0; }
                finally { PropVariantClear(ref duration); }
            }
        }
        catch
        {
            Dispose();
            throw;
        }
    }

    public void Seek(long positionMs)
    {
        var position = new NativeAudioVariant { Type = 20, Value = positionMs * 10_000 };
        _reader!.SetCurrentPosition(Guid.Empty, in position);
        _eof = false;
    }

    public short[]? Read(CancellationToken cancellation, out long time100Ns)
    {
        time100Ns = 0;
        while (!_eof)
        {
            cancellation.ThrowIfCancellationRequested();
            _reader!.ReadSample(FirstAudioStream, 0, out _, out var flags, out time100Ns, out var sample);
            _eof = (flags & EndOfStream) != 0;
            try
            {
                if ((flags & CurrentTypeChanged) != 0)
                    throw new NotSupportedException("O formato de áudio mudou durante a leitura.");
                if (sample == IntPtr.Zero) continue;
                // IMFSample inherits the three IUnknown and thirty IMFAttributes slots.
                // ConvertToContiguousBuffer is the ninth IMFSample method.
                var table = Marshal.ReadIntPtr(sample);
                var method = Marshal.GetDelegateForFunctionPointer<SampleToBuffer>(
                    Marshal.ReadIntPtr(table, 41 * IntPtr.Size));
                Marshal.ThrowExceptionForHR(method(sample, out var buffer));
                try
                {
                    buffer.Lock(out var data, out _, out var length);
                    try
                    {
                        if (length < 0 || length > 32 * 1024 * 1024 || length % (Channels * sizeof(short)) != 0)
                            throw new InvalidDataException("Bloco PCM inválido.");
                        if (length == 0) continue;
                        var pcm = new short[length / sizeof(short)];
                        Marshal.Copy(data, pcm, 0, pcm.Length);
                        return pcm;
                    }
                    finally { buffer.Unlock(); }
                }
                finally { Marshal.ReleaseComObject(buffer); }
            }
            finally
            {
                if (sample != IntPtr.Zero) Marshal.Release(sample);
            }
        }
        return null;
    }

    public static double Analyze(string path, CancellationToken cancellation)
    {
        using var pcm = new MediaFoundationPcm(path);
        var analysis = new Core.LoudnessAnalysis();
        var remaining = pcm.SampleRate * pcm.Channels * 45L;
        while (remaining > 0 && pcm.Read(cancellation, out _) is { } samples)
        {
            var count = (int)Math.Min(samples.Length, remaining);
            analysis.AddBlock(samples.AsSpan(0, count));
            remaining -= count;
        }
        return analysis.Attenuation;
    }

    public void Dispose()
    {
        if (_reader is not null)
        {
            Marshal.ReleaseComObject(_reader);
            _reader = null;
        }
        if (_started)
        {
            MFShutdown();
            _started = false;
        }
    }

    [DllImport("mfplat.dll")]
    private static extern int MFStartup(int version, int flags);

    [DllImport("mfplat.dll")]
    private static extern int MFShutdown();

    [DllImport("mfplat.dll", PreserveSig = false)]
    private static extern void MFCreateMediaType(out IMediaType type);

    [DllImport("mfreadwrite.dll", CharSet = CharSet.Unicode, ExactSpelling = true, PreserveSig = false)]
    private static extern void MFCreateSourceReaderFromURL(string url, IntPtr attributes, out ISourceReader reader);

    [DllImport("ole32.dll")]
    private static extern int PropVariantClear(ref NativeAudioVariant variant);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate int SampleToBuffer(IntPtr sample, [MarshalAs(UnmanagedType.Interface)] out IMediaBuffer buffer);

    [ComImport, Guid("70ae66f2-c809-4e4f-8915-bdcb406b7993"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ISourceReader
    {
        void GetStreamSelection();
        void SetStreamSelection(int index, [MarshalAs(UnmanagedType.Bool)] bool enabled);
        void GetNativeMediaType();
        void GetCurrentMediaType(int index, out IMediaType type);
        void SetCurrentMediaType(int index, IntPtr reserved, IMediaType type);
        void SetCurrentPosition(in Guid timeFormat, in NativeAudioVariant position);
        void ReadSample(int index, int flags, out int streamIndex, out int resultFlags, out long time, out IntPtr sample);
        void Flush();
        void GetServiceForStream();
        [PreserveSig] int GetPresentationAttribute(int index, in Guid key, out NativeAudioVariant value);
    }

    [ComImport, Guid("44ae0fa8-ea31-4109-8d2e-4cae4997c555"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMediaType { }

    [ComImport, Guid("2cd2d921-c447-44a7-a13c-4adabfc247e3"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAttributes
    {
        void GetItem();
        void GetItemType();
        void CompareItem();
        void Compare();
        void GetUInt32(in Guid key, out int value);
        void GetUInt64();
        void GetDouble();
        void GetGuid();
        void GetStringLength();
        void GetString();
        void GetAllocatedString();
        void GetBlobSize();
        void GetBlob();
        void GetAllocatedBlob();
        void GetUnknown();
        void SetItem();
        void DeleteItem();
        void DeleteAllItems();
        void SetUInt32(in Guid key, int value);
        void SetUInt64();
        void SetDouble();
        void SetGuid(in Guid key, in Guid value);
    }

    [ComImport, Guid("045fa593-8799-42b8-bc8d-8968c6453507"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMediaBuffer
    {
        void Lock(out IntPtr data, out int capacity, out int length);
        void Unlock();
    }
}

// PROPVARIANT has an eight-byte header followed by its architecture-dependent union.
[StructLayout(LayoutKind.Explicit, Size = 24)]
internal struct NativeAudioVariant
{
    [FieldOffset(0)] public ushort Type;
    [FieldOffset(8)] public long Value;
    [FieldOffset(8)] public IntPtr Pointer;
}
