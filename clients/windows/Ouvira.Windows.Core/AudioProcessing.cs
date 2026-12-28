using System.Text.Json.Serialization;

namespace Ouvira.Windows.Core;

public sealed record EqualizerSettings(double Bass = 0, double Mid = 0, double Treble = 0)
{
    public const double MaxGainDb = 9;
    [JsonIgnore]
    public bool IsFlat => Bass == 0 && Mid == 0 && Treble == 0;

    public EqualizerSettings Clamp() => new(ClampGain(Bass), ClampGain(Mid), ClampGain(Treble));

    private static double ClampGain(double gain) =>
        double.IsFinite(gain) ? Math.Clamp(gain, -MaxGainDb, MaxGainDb) : 0;
}

public sealed record SoundProfile(Guid Id, string Name, EqualizerSettings Equalizer);

public sealed record AudioPreferences(string ScopeKey)
{
    public bool UniformVolume { get; init; }
    public Guid? ManualProfileId { get; init; }
    public IReadOnlyList<SoundProfile> Profiles { get; init; } = [];
    public IReadOnlyDictionary<string, Guid> OutputProfiles { get; init; } = new Dictionary<string, Guid>();

    public SoundProfile? ResolveProfile(string? outputId)
    {
        var id = ManualProfileId;
        if (id is null && outputId is not null && OutputProfiles.TryGetValue(outputId, out var assigned))
            id = assigned;
        return Profiles.FirstOrDefault(profile => profile.Id == id);
    }
}

public sealed class LoudnessAnalysis
{
    public const double TargetDbFs = -18;
    private const double SilenceMeanSquare = 0.00001;
    private double _energy;
    private long _samples;

    public void AddBlock(ReadOnlySpan<short> samples)
    {
        if (samples.IsEmpty) return;
        double energy = 0;
        foreach (var sample in samples)
        {
            var value = sample / 32768d;
            energy += value * value;
        }
        if (energy / samples.Length < SilenceMeanSquare) return;
        _energy += energy;
        _samples += samples.Length;
    }

    public double Attenuation => _samples == 0
        ? 1
        : Math.Min(1, Math.Pow(10, TargetDbFs / 20) / Math.Sqrt(_energy / _samples));
}

public sealed class PcmEqualizer
{
    private readonly Biquad[,] _filters;
    private readonly int _channels;
    private readonly double _headroom;

    public PcmEqualizer(EqualizerSettings settings, int sampleRate, int channels)
    {
        settings = settings.Clamp();
        _channels = channels;
        _headroom = Math.Pow(10, -(Math.Max(0, settings.Bass) + Math.Max(0, settings.Mid) +
                                  Math.Max(0, settings.Treble)) / 20);
        _filters = new Biquad[channels, 3];
        for (var channel = 0; channel < channels; channel++)
        {
            _filters[channel, 0] = new Biquad(sampleRate, 120, settings.Bass);
            _filters[channel, 1] = new Biquad(sampleRate, 1000, settings.Mid);
            _filters[channel, 2] = new Biquad(sampleRate, 6500, settings.Treble);
        }
    }

    public void Process(Span<short> samples, double volume)
    {
        var gain = Math.Clamp(volume, 0, 1) * _headroom;
        for (var i = 0; i < samples.Length; i++)
        {
            var channel = i % _channels;
            var value = samples[i] * gain;
            for (var band = 0; band < 3; band++)
                value = _filters[channel, band].Apply(value);
            samples[i] = (short)Math.Clamp(Math.Round(value), short.MinValue, short.MaxValue);
        }
    }

    private sealed class Biquad
    {
        private readonly double _b0 = 1;
        private readonly double _b1;
        private readonly double _b2;
        private readonly double _a1;
        private readonly double _a2;
        private double _state1;
        private double _state2;

        public Biquad(int sampleRate, double frequency, double gainDb)
        {
            if (gainDb == 0) return;
            var angle = 2 * Math.PI * Math.Min(frequency, sampleRate * 0.45) / sampleRate;
            var alpha = Math.Sin(angle) / (2 * 0.8);
            var amplitude = Math.Pow(10, gainDb / 40);
            var a0 = 1 + alpha / amplitude;
            _b0 = (1 + alpha * amplitude) / a0;
            _b1 = _a1 = -2 * Math.Cos(angle) / a0;
            _b2 = (1 - alpha * amplitude) / a0;
            _a2 = (1 - alpha / amplitude) / a0;
        }

        public double Apply(double sample)
        {
            var output = sample * _b0 + _state1;
            _state1 = sample * _b1 - output * _a1 + _state2;
            _state2 = sample * _b2 - output * _a2;
            return output;
        }
    }
}
