using System.Text.Json;
using Ouvira.Windows.Core;

internal static class SelectionTests
{
    public static async Task RunAsync(Func<string, Func<Task>, Task> run, Action<bool, string> assert)
    {
        const string guest = ReplayScope.GuestScopeKey;
        var user = Guid.NewGuid();
        var account = ReplayScope.ForAccount(user, null).ScopeKey;
        var profile = ReplayScope.ForAccount(user, Guid.NewGuid()).ScopeKey;
        var now = new DateTimeOffset(2026, 12, 28, 12, 0, 0, TimeSpan.Zero);
        var seed = Track("rec_00000001", "Coração ao sol", "Lina", "Acústico");
        var related = Track("rec_00000002", "Aurora", "Lina", "Acústico");
        var other = Track("rec_00000003", "Brisa", "Duo", "Mar");
        var cloud = Track("rec_00000004", "Tempo", "Outro", "Mar");
        var library = new[] { seed, related, other, cloud };
        var favorites = new HashSet<string>(StringComparer.Ordinal) { related.RecordingId };
        bool Available(LocalTrack track) => track != cloud;
        bool Offline(LocalTrack track) => track == related;

        await run("DJ: rádio por faixa, busca sem acentos, motivos, diversidade e só cópias offline", () =>
        {
            var dj = new DjEngine(() => now);
            var search = DjEngine.SearchSeedTracks(library, "coracao", isPlayableLocal: Available);
            assert(search.SequenceEqual([seed]), "A busca deve achar a faixa mesmo sem o acento.");
            var noSeed = dj.BuildPlan(guest, DjMode.Radio, library, favorites, null, Offline, Available);
            assert(noSeed.Tracks.Count == 0, "Rádio deve solicitar uma faixa de partida.");
            var radio = dj.BuildPlan(guest, DjMode.Radio, library, favorites, null, Offline, Available,
                search[0].RecordingId, offlineOnlyOverride: true);
            assert(radio.Tracks.Count == 1 && radio.Tracks[0].RecordingId == related.RecordingId &&
                radio.Tracks[0].HasOfflineCopy && radio.Tracks[0].ReasonCode == "same_artist" &&
                radio.ExcludedCloudOrUnavailableCount == 1 && radio.ExcludedNotOfflineCount == 1,
                "O rádio deve excluir a faixa de partida, manter a cópia válida e explicar a afinidade.");

            var artistTracks = Enumerable.Range(10, 6)
                .Select(i => Track($"rec_{i:x8}", $"Faixa {i}", seed.Artist, seed.Album));
            var variedTracks = Enumerable.Range(20, 5)
                .Select(i => Track($"rec_{i:x8}", $"Faixa {i}", $"Artista {i}", "Outro álbum"));
            var diverseLibrary = artistTracks.Concat(variedTracks).Prepend(seed).ToArray();
            var focused = dj.BuildPlan(guest, DjMode.Radio, diverseLibrary, favorites, null, Offline, Available,
                seed.RecordingId, DjDiversity.Focused, maxItemsOverride: 5);
            var high = dj.BuildPlan(guest, DjMode.Radio, diverseLibrary, favorites, null, Offline, Available,
                seed.RecordingId, DjDiversity.High, maxItemsOverride: 5);
            assert(focused.Tracks.Count(item => item.Artist == seed.Artist) == 4 &&
                high.Tracks.Select(item => item.Artist).Distinct().Count() == 5,
                "A diversidade alta deve espalhar a seleção entre artistas disponíveis.");
            return Task.CompletedTask;
        });

        await run("DJ: feedback, desfazer e preferências persistem por escopo", () =>
        {
            var dj = new DjEngine(() => now);
            dj.SetOfflineOnly(profile, true);
            dj.SetDiversity(account, DjDiversity.High);
            dj.SetFeedback(account, related.RecordingId, related.Title, DjFeedbackKind.More);
            dj.SetFeedback(account, related.RecordingId, related.Title, DjFeedbackKind.Hide);
            assert(!dj.CanUndo(profile) && !dj.CanUndo(guest), "Desfazer deve respeitar o escopo.");
            var hidden = dj.BuildPlan(account, DjMode.CurrentMix, library, favorites, null, Offline, Available);
            assert(hidden.ExcludedHiddenCount == 1 && hidden.Tracks.All(item => item.RecordingId != related.RecordingId),
                "Não sugerir deve retirar a faixa da lista seguinte.");
            dj.UndoLastFeedback(account);
            var boosted = dj.BuildPlan(account, DjMode.CurrentMix, library, favorites, null, Offline, Available);
            assert(boosted.Tracks[0].ReasonCode == "feedback_more", "Desfazer deve recuperar o feedback anterior.");
            var json = JsonSerializer.Serialize(dj.ExportDocument(), ConnectJson.Options);
            var reloaded = new DjEngine();
            reloaded.LoadDocument(JsonSerializer.Deserialize<DjDocument>(json, ConnectJson.Options));
            assert(reloaded.GetFeedback(account, related.RecordingId) == DjFeedbackKind.More &&
                reloaded.GetFeedback(profile, related.RecordingId) == DjFeedbackKind.None &&
                reloaded.GetFeedback(guest, related.RecordingId) == DjFeedbackKind.None &&
                reloaded.GetDiversity(account) == DjDiversity.High && reloaded.GetDiversity(guest) == DjDiversity.Balanced &&
                reloaded.GetOfflineOnly(profile) && !reloaded.GetOfflineOnly(account),
                "A recarga deve preservar somente dados de cada escopo.");
            assert(reloaded.UndoLastFeedback(guest) is null && reloaded.UndoLastFeedback(account) is not null &&
                reloaded.GetFeedback(account, related.RecordingId) == DjFeedbackKind.None,
                "O histórico de desfazer deve continuar isolado após a recarga.");
            return Task.CompletedTask;
        });

        await run("DJ e Playlists por regras: Replay usa apenas escuta com opt-in do escopo", () =>
        {
            var replay = new ReplayEngine(() => now);
            replay.SetOptIn(account, true);
            replay.RecordListening(account, seed.RecordingId, seed.Title, seed.Artist, seed.Album,
                90_000, incrementPlayCount: true, now.AddDays(-45));
            replay.RecordListening(account, other.RecordingId, other.Title, other.Artist, other.Album,
                90_000, incrementPlayCount: true, now.AddDays(-2));
            var dj = new DjEngine(() => now);
            var mix = dj.BuildPlan(account, DjMode.CurrentMix, library, favorites, replay, Offline, Available);
            var rediscoveries = dj.BuildPlan(account, DjMode.Rediscoveries, library, favorites, replay, Offline, Available);
            assert(mix.ReplayUsed && mix.Tracks.Single(t => t.RecordingId == other.RecordingId).ReplayUsed &&
                !mix.Tracks.Single(t => t.RecordingId == seed.RecordingId).ReplayUsed,
                "O Mix deve usar os 30 dias recentes.");
            assert(rediscoveries.Tracks[0].RecordingId == seed.RecordingId && rediscoveries.Tracks[0].ReasonCode == "replay_stale",
                "Redescobertas deve mostrar a escuta antiga registrada.");

            replay.SetOptIn(account, false);
            var sameScope = dj.BuildPlan(account, DjMode.Rediscoveries, library, favorites, replay, Offline, Available);
            var profilePlan = dj.BuildPlan(profile, DjMode.Rediscoveries, library, favorites, replay, Offline, Available);
            assert(replay.GetEntryCount(account) == 2 && !sameScope.ReplayUsed && !profilePlan.ReplayUsed &&
                sameScope.Tracks.All(t => t.ReasonCode == "metadata_rediscovery"),
                "Histórico retido após desativar o Replay deve ficar fora das sugestões.");

            var smart = new SmartPlaylistEngine(() => now);
            var rule = new SmartPlaylistRule { Name = "Ordem Replay", SortBy = SmartPlaylistCodec.SortReplayLeastRecent };
            var disabled = smart.EvaluatePreview(account, rule, library, favorites, replay, Offline, Available);
            assert(disabled.ReplayRequested && !disabled.ReplayUsed && disabled.Items[0].Track == related &&
                disabled.Items.All(t => t.PlayCount == 0), "Replay desligado deve usar títulos e não revelar contagens.");
            replay.SetOptIn(account, true);
            var enabled = smart.EvaluatePreview(account, rule, library, favorites, replay, Offline, Available);
            assert(enabled.ReplayUsed && enabled.Items[0].Track == seed && enabled.Items[0].PlayCount == 1,
                "Replay ativo deve ordenar pelas escutas registradas.");
            return Task.CompletedTask;
        });

        await run("Playlists por regras: CRUD, combinação, ordem, limite e prévia dinâmica", () =>
        {
            var smart = new SmartPlaylistEngine(() => now);
            var draft = new SmartPlaylistRule { Name = "Acústicas", AlbumContains = "acustico", ArtistContains = "lina",
                FavoritesOnly = true, OfflineOnly = true, WithLyricsOnly = true, Limit = 1 };
            var created = smart.Create(profile, draft).Playlist!;
            draft.ArtistContains = "Outro";
            var libraryNow = library.Concat([Track("rec_00000005", "Água", "Duo", "Acústico")]).ToArray();
            var alternate = libraryNow[^1];
            assert(smart.Get(account, created.Id) is null && smart.List(guest).Count == 0 &&
                smart.Get(profile, created.Id)?.ArtistContains == "lina", "A regra salva deve ser isolada e independente do rascunho.");
            var preview = smart.EvaluatePreview(profile, created, libraryNow, favorites, null, Offline, Available);
            assert(preview.Items.Count == 1 && preview.Items[0].Track == related, "Todos os filtros selecionados devem ser aplicados.");
            var afterRemoval = smart.EvaluatePreview(profile, created, libraryNow, favorites, null, _ => false, Available);
            assert(afterRemoval.Items.Count == 0 && afterRemoval.SkippedNotOfflineCount == 1,
                "Uma regra salva deve acompanhar a remoção da cópia.");

            created.MatchMode = SmartPlaylistCodec.MatchAny;
            created.OfflineOnly = false;
            created.FavoritesOnly = false;
            created.SortBy = SmartPlaylistCodec.SortDurationDesc;
            alternate.DurationMs = 100_000;
            var updated = smart.Update(profile, created.Id, created).Playlist!;
            var afterEdit = smart.EvaluatePreview(profile, updated, libraryNow, favorites, null, Offline, Available);
            assert(afterEdit.TotalMatchedBeforeLimit == 3 && afterEdit.Items.Single().Track == alternate,
                "Qualquer campo textual, ordem e limite devem funcionar juntos.");
            assert(!smart.Create(profile, new SmartPlaylistRule { Name = "Privado", FolderContains = @"C:\privado" }).Ok,
                "Uma regra não deve salvar um caminho de pasta privado.");

            var json = JsonSerializer.Serialize(smart.ExportDocument(), ConnectJson.Options);
            var reloaded = new SmartPlaylistEngine();
            reloaded.LoadDocument(JsonSerializer.Deserialize<SmartPlaylistDocument>(json, ConnectJson.Options));
            assert(reloaded.Get(profile, updated.Id)?.UpdatedAtMs == updated.UpdatedAtMs &&
                !reloaded.Delete(account, updated.Id).Ok && reloaded.Delete(profile, updated.Id).Ok &&
                reloaded.List(profile).Count == 0, "A recarga deve preservar a regra e isolar operações de exclusão.");
            return Task.CompletedTask;
        });

        await run("Seleção local: revalidação após mudança, fila anterior e retomada só offline", () =>
        {
            var dj = new DjEngine();
            var ids = new[] { related.RecordingId, other.RecordingId, cloud.RecordingId, seed.RecordingId };
            var queue = new PlayerQueueEngine();
            queue.SetQueue([seed, other, seed], startIndex: 2);
            queue.PositionMs = 12_000;
            dj.SetFeedback(guest, seed.RecordingId, seed.Title, DjFeedbackKind.Hide);
            var wrongScope = dj.RevalidateForPlayback(guest, profile, ids, library, Offline, Available, offlineOnly: true);
            assert(!wrongScope.CanPlay && queue.Queue.Count == 3, "Mudança de escopo deve bloquear a reprodução.");
            var valid = dj.RevalidateForPlayback(guest, guest, ids, library, Offline, Available, offlineOnly: true);
            assert(valid.ValidTracks.SequenceEqual([related]) && valid.DroppedCount == 3 &&
                valid.DroppedNotOfflineCount == 1 && valid.DroppedUnavailableCount == 1,
                "A revalidação deve retirar cópia perdida, nuvem e faixa ocultada.");
            queue.SetQueue(valid.ValidTracks, saveCurrentLabel: "Antes da seleção", managedCopyScopeKey: guest);
            var checkpoint = queue.ExportCheckpoint(0.8, "escuro", "Teste", [], []);
            var json = JsonSerializer.Serialize(checkpoint, ConnectJson.Options);
            var restored = new PlayerQueueEngine();
            restored.RestoreCheckpoint(JsonSerializer.Deserialize<PlayerCheckpoint>(json, ConnectJson.Options)!);
            var connect = new ConnectEngine("Windows Teste");
            connect.UpdateState(new PublicSessionState { Queue = restored.Queue.ToList() });
            var publicJson = JsonSerializer.Serialize(connect.GetSessionSnapshot(), ConnectJson.Options);
            assert(restored.Current?.ManagedCopyScopeKey == guest &&
                !publicJson.Contains("managedCopyScopeKey", StringComparison.Ordinal),
                "O vínculo offline deve sobreviver ao checkpoint e ficar fora da projeção pública.");
            restored.RestoreSnapshot();
            assert(restored.Queue.Select(q => q.RecordingId).SequenceEqual([seed.RecordingId, other.RecordingId, seed.RecordingId]) &&
                restored.CurrentIndex == 2 && restored.PositionMs == 12_000,
                "A fila anterior deve restaurar a ocorrência repetida e sua posição.");
            return Task.CompletedTask;
        });
    }

    private static LocalTrack Track(string id, string title, string artist, string album) => new()
    {
        RecordingId = id, Title = title, Artist = artist, Album = album, DurationMs = 60_000, HasLyrics = true,
    };
}
