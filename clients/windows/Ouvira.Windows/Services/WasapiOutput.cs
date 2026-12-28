using System.Runtime.InteropServices;

namespace Ouvira.Windows.Services;

internal sealed record AudioEndpoint(string Id, string Name);

internal sealed class WasapiOutput : IDisposable
{
    private const uint SharedPcmConversion = 0x88000000;
    private static readonly Guid ClientId = new("1cb9ad4c-dbfa-4c32-b178-c2f568a703b2");
    private static readonly Guid RendererId = new("f294acfc-3146-4483-a7bf-addca7c260e2");
    private static readonly PropertyKey FriendlyName = new()
    {
        Format = new Guid("a45c254e-df1c-4efd-8020-67d146a850e0"),
        Id = 14,
    };

    private IAudioClient? _client;
    private IAudioRenderClient? _renderer;
    private readonly int _channels;
    private bool _running;

    public int Capacity { get; }

    public WasapiOutput(string? endpointId, int sampleRate, int channels)
    {
        _channels = channels;
        if (channels > 2) throw new NotSupportedException("O equalizador suporta saídas mono e estéreo.");
        try
        {
            var enumerator = (IDeviceEnumerator)new DeviceEnumerator();
            try
            {
                IDevice device;
                if (endpointId is null) enumerator.GetDefaultAudioEndpoint(0, 1, out device);
                else enumerator.GetDevice(endpointId, out device);
                try
                {
                    device.Activate(ClientId, 23, IntPtr.Zero, out var client);
                    _client = (IAudioClient)client;
                }
                finally { Marshal.ReleaseComObject(device); }
            }
            finally { Marshal.ReleaseComObject(enumerator); }

            var format = new WaveFormat
            {
                Tag = 1,
                Channels = (ushort)channels,
                SampleRate = sampleRate,
                BytesPerSecond = sampleRate * channels * sizeof(short),
                BlockAlign = (ushort)(channels * sizeof(short)),
                BitsPerSample = 16,
            };
            _client.Initialize(0, SharedPcmConversion, 1_000_000, 0, in format, IntPtr.Zero);
            _client.GetBufferSize(out var capacity);
            Capacity = capacity;
            _client.GetService(RendererId, out var renderer);
            _renderer = (IAudioRenderClient)renderer;
        }
        catch
        {
            Dispose();
            throw;
        }
    }

    public static AudioEndpoint? FindDefault()
    {
        try
        {
            var enumerator = (IDeviceEnumerator)new DeviceEnumerator();
            try
            {
                enumerator.GetDefaultAudioEndpoint(0, 1, out var device);
                try
                {
                    device.GetId(out var id);
                    var name = "Saída padrão do Windows";
                    try
                    {
                        device.OpenPropertyStore(0, out var properties);
                        try
                        {
                            properties.GetValue(FriendlyName, out var value);
                            try
                            {
                                if (value.Type == 31) name = Marshal.PtrToStringUni(value.Pointer) ?? name;
                            }
                            finally { PropVariantClear(ref value); }
                        }
                        finally { Marshal.ReleaseComObject(properties); }
                    }
                    catch (COMException) { }
                    return new AudioEndpoint(id, name);
                }
                finally { Marshal.ReleaseComObject(device); }
            }
            finally { Marshal.ReleaseComObject(enumerator); }
        }
        catch (COMException) { return null; }
    }

    public int PendingFrames
    {
        get
        {
            _client!.GetCurrentPadding(out var padding);
            return padding;
        }
    }

    public void SetRunning(bool running)
    {
        if (_running == running) return;
        if (running) _client!.Start();
        else _client!.Stop();
        _running = running;
    }

    public void Reset()
    {
        SetRunning(false);
        _client!.Reset();
    }

    public void Write(short[] data, int sampleOffset, int frames)
    {
        _renderer!.GetBuffer(frames, out var destination);
        try { Marshal.Copy(data, sampleOffset, destination, frames * _channels); }
        catch
        {
            _renderer.ReleaseBuffer(0, 0);
            throw;
        }
        _renderer.ReleaseBuffer(frames, 0);
    }

    public void Dispose()
    {
        if (_running)
        {
            try { SetRunning(false); }
            catch (COMException) { }
        }
        if (_renderer is not null) Marshal.ReleaseComObject(_renderer);
        if (_client is not null) Marshal.ReleaseComObject(_client);
    }

    [DllImport("ole32.dll")]
    private static extern int PropVariantClear(ref NativeAudioVariant variant);

    [StructLayout(LayoutKind.Sequential, Pack = 2)]
    private struct WaveFormat
    {
        public ushort Tag;
        public ushort Channels;
        public int SampleRate;
        public int BytesPerSecond;
        public ushort BlockAlign;
        public ushort BitsPerSample;
        public ushort ExtraSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PropertyKey
    {
        public Guid Format;
        public int Id;
    }

    [ComImport, Guid("bcde0395-e52f-467c-8e3d-c4579291692e")]
    private class DeviceEnumerator { }

    [ComImport, Guid("a95664d2-9614-4f35-a746-de8db63617e6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IDeviceEnumerator
    {
        void EnumAudioEndpoints();
        void GetDefaultAudioEndpoint(int direction, int role, out IDevice device);
        void GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IDevice device);
    }

    [ComImport, Guid("d666063f-1587-4e43-81f1-b948e807363f"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IDevice
    {
        void Activate(in Guid id, int context, IntPtr parameters, [MarshalAs(UnmanagedType.IUnknown)] out object result);
        void OpenPropertyStore(int access, out IPropertyStore properties);
        void GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
    }

    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPropertyStore
    {
        void GetCount();
        void GetAt();
        void GetValue(in PropertyKey key, out NativeAudioVariant value);
    }

    [ComImport, Guid("1cb9ad4c-dbfa-4c32-b178-c2f568a703b2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioClient
    {
        void Initialize(int shareMode, uint flags, long duration, long periodicity, in WaveFormat format, IntPtr session);
        void GetBufferSize(out int frames);
        void GetStreamLatency();
        void GetCurrentPadding(out int frames);
        void IsFormatSupported();
        void GetMixFormat();
        void GetDevicePeriod();
        void Start();
        void Stop();
        void Reset();
        void SetEventHandle();
        void GetService(in Guid id, [MarshalAs(UnmanagedType.IUnknown)] out object service);
    }

    [ComImport, Guid("f294acfc-3146-4483-a7bf-addca7c260e2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioRenderClient
    {
        void GetBuffer(int frames, out IntPtr data);
        void ReleaseBuffer(int frames, uint flags);
    }
}
