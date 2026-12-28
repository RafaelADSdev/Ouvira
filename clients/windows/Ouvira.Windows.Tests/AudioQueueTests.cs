using System.Text.Json;
using Ouvira.Windows.Core;

internal static class AudioQueueTests
{
    public static async Task RunAsync(Func<string, Func<Task>, Task> test, Action<bool, string> assert)
    {
        await test("Áudio 0.6.0: volume uniforme atenua sinais fortes e preserva sinais fracos", () =>
        {
            var loud = new LoudnessAnalysis();
            loud.AddBlock(Sine(1000, 20_000));
            var quiet = new LoudnessAnalysis();
            quiet.AddBlock(new short[1024]);
            quiet.AddBlock(Sine(1000, 1000));
            assert(loud.Attenuation is > 0.28 and < 0.30, "A faixa forte deve ser atenuada até a referência RMS.");
            assert(quiet.Attenuation == 1, "Uma faixa fraca nunca deve ser amplificada.");
            assert(!new AudioPreferences("guest").UniformVolume, "O volume uniforme deve começar desligado.");
            return Task.CompletedTask;
        });

        await test("Áudio 0.6.0: filtro reduz graves e preserva agudos e independência dos canais", () =>
        {
            var low = Sine(120, 12_000);
            var high = Sine(6500, 12_000);
            var expectedRms = Rms(low);
            new PcmEqualizer(new EqualizerSettings(Bass: -9), 48000, 1).Process(low, 1);
            new PcmEqualizer(new EqualizerSettings(Bass: -9), 48000, 1).Process(high, 1);
            assert(Rms(low) / expectedRms is > 0.33 and < 0.38, "O filtro deve atuar no PCM próximo ao centro da banda.");
            assert(Rms(high) / expectedRms is > 0.98 and < 1.02, "Um corte de graves deve preservar agudos distantes.");
            var stereo = Sine(1000, short.MaxValue).SelectMany(sample => new short[] { sample, 0 }).ToArray();
            new PcmEqualizer(new EqualizerSettings(Mid: 9), 48000, 2).Process(stereo, 0.5);
            assert(stereo.Where((_, index) => index % 2 == 1).All(sample => sample == 0), "A filtragem não deve misturar canais.");
            assert(stereo.Max(sample => Math.Abs((int)sample)) < 18_000, "O reforço precisa preservar a margem de sinal e o volume do app.");
            return Task.CompletedTask;
        });

        await test("Áudio 0.6.0: perfil automático segue saída e perfil manual independe da identificação", () =>
        {
            var headset = new SoundProfile(Guid.NewGuid(), "Fone", new EqualizerSettings(Bass: 4));
            var speakers = new SoundProfile(Guid.NewGuid(), "Caixas", new EqualizerSettings(Mid: -2));
            var account = new AudioPreferences("account")
            {
                Profiles = [headset, speakers],
                OutputProfiles = new Dictionary<string, Guid> { ["a"] = headset.Id, ["b"] = speakers.Id },
            };
            var serialized = JsonSerializer.Serialize(account, ConnectJson.Options);
            var restored = JsonSerializer.Deserialize<AudioPreferences>(serialized, ConnectJson.Options)!;
            assert(restored.ResolveProfile("a") == headset && restored.ResolveProfile("b") == speakers,
                "A escolha automática precisa persistir por identificador de saída.");
            assert(restored.ResolveProfile(null) is null && new AudioPreferences("guest").ResolveProfile("a") is null,
                "Vínculos devem depender de uma saída identificada e pertencer ao escopo.");
            assert((restored with { ManualProfileId = speakers.Id }).ResolveProfile(null) == speakers,
                "A escolha manual precisa funcionar quando a saída não é identificada.");
            return Task.CompletedTask;
        });

        await test("Filas 0.6.0: troca captura A, B, A, posição, modos offline e aleatório no mesmo escopo", () =>
        {
            const string scope = "profile";
            var engine = new PlayerQueueEngine(new Random(42));
            var a = new LocalTrack { RecordingId = "a" };
            var b = new LocalTrack { RecordingId = "b" };
            engine.SetQueue([a, b, a], startIndex: 2, managedCopyScopeKey: scope);
            engine.SetShuffle(true);
            engine.SetRepeat("one");
            engine.PositionMs = 2500;
            var first = engine.CaptureContents();
            var workspace = new QueueWorkspace(scope).Create("Viagem", first);
            var firstId = workspace.ActiveId;
            workspace = workspace.Create("Dia a dia", QueueContents.Empty);
            var secondId = workspace.ActiveId;

            engine.SetQueue([b]);
            engine.PositionMs = 4000;
            var second = engine.CaptureContents();
            var switched = workspace.TrySwitch(firstId, scope, second, _ => true, out var unavailable)!;
            assert(unavailable == 0 && switched.ActiveId == firstId, "A fila de destino deveria poder ser retomada.");
            var data = JsonSerializer.Serialize(switched, ConnectJson.Options);
            var restored = JsonSerializer.Deserialize<QueueWorkspace>(data, ConnectJson.Options)!;
            engine.RestoreContents(restored.Current);
            assert(engine.Queue.Select(item => item.RecordingId).SequenceEqual(["a", "b", "a"]) &&
                engine.Queue.Select(item => item.OccurrenceId).Distinct().Count() == 3,
                "A ordem e a identidade de cada ocorrência precisam sobreviver à troca.");
            assert(engine.CurrentIndex == 2 && engine.PositionMs == 2500 && engine.Repeat == "one" &&
                engine.Shuffle && engine.ShuffleOrder.SequenceEqual(first.ShuffleOrder) &&
                engine.Queue.All(item => item.ManagedCopyScopeKey == scope),
                "A retomada precisa preservar posição, ocorrência atual e modos de reprodução.");
            var back = restored.TrySwitch(secondId, scope, engine.CaptureContents(), _ => true, out _)!;
            assert(back.Current.PositionMs == 4000, "A troca deve capturar automaticamente a posição da fila anterior.");
            assert(back.Rename(secondId!.Value, "  Casa  ").Queues.Single(queue => queue.Id == secondId).Name == "Casa",
                "Renomear deve preservar a identidade da fila.");
            assert(back.Remove(secondId.Value, back.Current).Draft.PositionMs == 4000,
                "Excluir a fila ativa deve manter a reprodução na fila sem nome.");
            return Task.CompletedTask;
        });

        await test("Filas 0.6.0: bloqueia destino indisponível, escopo incorreto e cópia offline de outro perfil", () =>
        {
            var engine = new PlayerQueueEngine();
            var a = new LocalTrack { RecordingId = "a" };
            engine.SetQueue([a], managedCopyScopeKey: "outro-perfil");
            var workspace = new QueueWorkspace("perfil").Create("Protegida", engine.CaptureContents());
            var target = workspace.ActiveId;
            workspace = workspace.Create("Atual", QueueContents.Empty);
            assert(workspace.TrySwitch(target, "perfil", workspace.Current, _ => true, out var other) is null && other == 1,
                "Um caminho acessível não autoriza uma ocorrência vinculada a outro escopo.");
            assert(workspace.TrySwitch(target, "visitante", workspace.Current, _ => true, out _) is null,
                "Uma troca aberta em outro perfil deve ser bloqueada.");
            engine.SetQueue([a, a], managedCopyScopeKey: "perfil");
            var available = workspace.Create("Offline", engine.CaptureContents());
            target = available.ActiveId;
            available = available.Create("Vazia", QueueContents.Empty);
            var before = available.ActiveId;
            assert(available.TrySwitch(target, "perfil", available.Current, _ => false, out var missing) is null &&
                missing == 2 && available.ActiveId == before && available.Current.Items.Count == 0,
                "O bloqueio de um destino indisponível deve preservar a fila atual e todas as ocorrências salvas.");
            return Task.CompletedTask;
        });
    }

    private static short[] Sine(double frequency, int amplitude) => Enumerable.Range(0, 4800)
        .Select(index => (short)Math.Round(amplitude * Math.Sin(2 * Math.PI * frequency * index / 48000))).ToArray();

    private static double Rms(short[] samples) => Math.Sqrt(samples.Skip(1000).Average(sample => (double)sample * sample));
}
