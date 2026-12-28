using System.Diagnostics;
using Ouvira.Windows.Core;

internal static class NavigationPerformanceTests
{
    public static async Task RunAsync(Func<string, Func<Task>, Task> run, Action<bool, string> assert)
    {
        await run("Navegação 1.0.0: catálogo em grupos, 16 seções, atalhos únicos e versão 1.0.0", () =>
        {
            assert(OuviraVersionInfo.Current == "1.0.0", $"Versão esperada 1.0.0, obtida {OuviraVersionInfo.Current}.");
            assert(OuviraVersionInfo.MusicBrainzUserAgent.StartsWith("Ouvira/1.0.0 ", StringComparison.Ordinal),
                $"User-Agent deveria usar 1.0.0, obtido {OuviraVersionInfo.MusicBrainzUserAgent}.");

            string[] expectedSections =
            [
                "songs", "favorites", "library-center", "sources", "downloads",
                "dj", "smart", "replay", "recognition",
                "queue", "sessions", "audio-queues",
                "integrations", "connect", "connectivity", "sync",
            ];

            assert(NavigationCatalog.Groups.Count == 4, "Esperava 4 grupos principais de navegação.");
            assert(NavigationCatalog.Groups.All(g => g.Items.Count > 0), "Todos os grupos devem ter itens.");
            assert(NavigationCatalog.AllItems.Count == expectedSections.Length, "Quantidade de seções alterada.");

            var seen = new HashSet<string>(StringComparer.Ordinal);
            var seenShortcuts = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var item in NavigationCatalog.AllItems)
            {
                assert(seen.Add(item.SectionId), $"Seção duplicada: {item.SectionId}.");
                assert(!string.IsNullOrWhiteSpace(item.Label) && !string.IsNullOrWhiteSpace(item.CompactLabel),
                    $"Rótulo ausente em {item.SectionId}.");
                assert(!string.IsNullOrWhiteSpace(item.HeaderTitle) && !string.IsNullOrWhiteSpace(item.HeaderSubtitle),
                    $"Cabeçalho ausente em {item.SectionId}.");
                assert(NavigationCatalog.FindGroupId(item.SectionId) == item.GroupId,
                    $"Grupo inconsistente para {item.SectionId}.");
                if (!string.IsNullOrEmpty(item.ShortcutKey))
                {
                    assert(seenShortcuts.Add(item.ShortcutKey), $"Atalho duplicado: {item.ShortcutKey}.");
                    assert(NavigationCatalog.FindByCtrlKey(item.ShortcutKey)?.SectionId == item.SectionId,
                        $"Lookup de atalho falhou para {item.ShortcutKey}.");
                }
            }

            foreach (var expected in expectedSections)
                assert(seen.Contains(expected), $"Seção preservada ausente: {expected}.");

            var guide = NavigationCatalog.FormatShortcutGuide();
            assert(guide.Contains("Ctrl+1", StringComparison.Ordinal) &&
                   guide.Contains("Ctrl+F", StringComparison.Ordinal) &&
                   guide.Contains("F6", StringComparison.Ordinal),
                "Guia de atalhos incompleto.");
            return Task.CompletedTask;
        });

        await run("Busca 0.9.0: LibrarySearchIndex sobre biblioteca sintética (2.500 faixas), cache, edição e poda", () =>
        {
            var library = BuildSyntheticLibrary(2500);
            var favorites = new HashSet<string>(StringComparer.Ordinal) { library[10].RecordingId, library[1234].RecordingId };
            var index = new LibrarySearchIndex();

            // Primeira varredura constrói o cache exatamente uma vez por faixa.
            var first = index.Filter(library, "coracao cafe");
            assert(first.Count >= 1 && first.Any(t => t.RecordingId == library[0].RecordingId),
                "Busca sem acentos deveria encontrar Coração & Café.");
            assert(index.CachedKeyCount == library.Count, $"Cache esperado {library.Count}, obtido {index.CachedKeyCount}.");
            assert(index.RecomputedCount == library.Count, $"Recomputações esperadas {library.Count}, obtidas {index.RecomputedCount}.");

            // Consultas repetidas não podem recomputar chaves Unicode.
            var sw = Stopwatch.StartNew();
            for (var i = 0; i < 10; i++)
            {
                var multi = index.Filter(library, "prado brisa");
                assert(multi.Count >= 1 && multi.Any(t => t.RecordingId == library[1].RecordingId),
                    "Busca multi-termo fora de ordem falhou.");
            }
            sw.Stop();
            assert(index.RecomputedCount == library.Count,
                $"Consultas repetidas não devem recomputar chaves (atual: {index.RecomputedCount}).");
            assert(sw.Elapsed < TimeSpan.FromSeconds(2),
                $"10 buscas indexadas em 2.500 faixas excederam o orçamento ({sw.Elapsed.TotalMilliseconds:0} ms).");

            // Filtro de favoritas combinado com busca.
            var favHits = index.Filter(library, library[1234].Title, predicate: t => favorites.Contains(t.RecordingId));
            assert(favHits.Count == 1 && favHits[0].RecordingId == library[1234].RecordingId,
                "Filtro combinado favoritas + busca falhou.");

            // Invalidação seletiva quando apenas uma faixa recebe edição de metadados.
            var beforeEdit = index.RecomputedCount;
            library[2].MetadataEdit = new LibraryMetadata("Horizonte de Névoa", "Clara Mendes", "Noites");
            var byNewTitle = index.Filter(library, "nevoa clara");
            assert(byNewTitle.Count == 1 && byNewTitle[0].RecordingId == library[2].RecordingId,
                "Edição de metadados deve ser encontrada imediatamente.");
            assert(index.RecomputedCount == beforeEdit + 1,
                $"Apenas 1 faixa deveria recomputar após edição (delta: {index.RecomputedCount - beforeEdit}).");

            var oldTitleExcluded = index.Filter(library, library[2].OriginalMetadata.Title, includeOriginalTitle: false);
            assert(oldTitleExcluded.All(t => t.RecordingId != library[2].RecordingId),
                "Sem includeOriginalTitle, título antigo substituído não deve casar.");
            var oldTitleIncluded = index.Filter(library, library[2].OriginalMetadata.Title, includeOriginalTitle: true);
            assert(oldTitleIncluded.Any(t => t.RecordingId == library[2].RecordingId),
                "Com includeOriginalTitle, título original deve continuar localizável.");

            // Poda de faixas removidas limpa entradas órfãs.
            library.RemoveAt(library.Count - 1);
            index.Prune(library.Select(t => t.RecordingId).ToHashSet(StringComparer.Ordinal));
            assert(index.CachedKeyCount == library.Count, "Prune deve remover entradas órfãs do cache.");
            return Task.CompletedTask;
        });

        await run("Regressão 0.9.0: ImportMatcher.Search e DjEngine.SearchSeedTracks com cache em 2.500 faixas", () =>
        {
            var library = BuildSyntheticLibrary(2500);
            var matcher = new ImportMatcher(library);

            var r1 = matcher.Search("sao paulo");
            assert(r1.Count > 0 && r1.Count <= ImportLimits.MaxSearchResults,
                "ImportMatcher.Search deve respeitar MaxSearchResults e ignorar acentos.");

            // Edição in-place deve invalidar a chave em cache dentro do mesmo ImportMatcher.
            library[5].MetadataEdit = new LibraryMetadata("Vento Único Zéfiro", "Beto Luz", "Alvorada");
            var rEdited = matcher.Search("zefiro unico");
            assert(rEdited.Count == 1 && rEdited[0].RecordingId == library[5].RecordingId,
                "ImportMatcher.Search deve refletir metadados editados sem resultado obsoleto.");

            // DJ Seed Search usando LibrarySearchIndex produz o mesmo resultado e reutiliza cache.
            var index = new LibrarySearchIndex();
            var unindexed = DjEngine.SearchSeedTracks(library, "brisa prado", limit: 10);
            var indexed1 = DjEngine.SearchSeedTracks(library, "brisa prado", limit: 10, searchIndex: index);
            var recomputedAfterFirst = index.RecomputedCount;
            var indexed2 = DjEngine.SearchSeedTracks(library, "brisa prado", limit: 10, searchIndex: index);

            assert(indexed1.Select(t => t.RecordingId).SequenceEqual(unindexed.Select(t => t.RecordingId)),
                "Busca indexada do DJ deve coincidir com busca sem índice.");
            assert(indexed2.Select(t => t.RecordingId).SequenceEqual(indexed1.Select(t => t.RecordingId)),
                "Segunda busca indexada do DJ divergiu.");
            assert(index.RecomputedCount == recomputedAfterFirst,
                "Segunda busca indexada do DJ não deve recomputar chaves em cache.");
            return Task.CompletedTask;
        });

        await run("Estabilidade 0.9.0: ScopeTransitionState evita reentrância, coalesça trocas e libera erro", () =>
        {
            var state = new ScopeTransitionState(ReplayScope.GuestScopeKey);
            var initialGen = state.Generation;

            // Mesmo escopo é idempotente (no-op).
            assert(!state.TryBegin(ReplayScope.GuestScopeKey, out var sameGen) && sameGen == initialGen,
                "Transição para o mesmo escopo deve ser ignorada.");

            // Troca válida inicia e incrementa geração.
            assert(state.TryBegin("acct_a", out var gen1) && gen1 == initialGen + 1 && state.IsTransitioning,
                "Transição guest -> acct_a deveria iniciar.");
            assert(state.IsStale(ReplayScope.GuestScopeKey, initialGen),
                "Geração anterior deve ser considerada obsoleta.");

            // Chamadas reentrantes durante transição são bloqueadas e o último escopo fica pendente.
            assert(!state.TryBegin("acct_b", out _), "Reentrância para acct_b deve ser bloqueada.");
            assert(!state.TryBegin("prof_1", out _), "Reentrância para prof_1 deve atualizar escopo pendente.");
            assert(state.HasPendingTransition, "Deveria registrar escopo pendente.");

            var nextPending = state.Complete("acct_a");
            assert(!state.IsTransitioning && state.CurrentScopeKey == "acct_a" && nextPending == "prof_1",
                $"Complete deve retornar último escopo pendente prof_1, obtido '{nextPending}'.");

            // Converge para prof_1 e valida abort seguro em falha.
            assert(state.TryBegin(nextPending!, out var gen2) && gen2 > gen1,
                "Transição pendente prof_1 deveria iniciar.");
            var pendingOnAbort = state.Abort();
            assert(!state.IsTransitioning && state.CurrentScopeKey == "acct_a" && pendingOnAbort is null,
                "Abort deve liberar bloqueio e manter último escopo confirmado.");

            // Sequência rápida multi-salto sempre converge sem travamento.
            foreach (var scope in new[] { "prof_1", "prof_2", "acct_c", ReplayScope.GuestScopeKey })
            {
                assert(state.TryBegin(scope, out var g), $"Troca rápida para {scope} deveria iniciar.");
                assert(state.Complete(scope) is null, $"Complete de {scope} não deveria deixar pendência.");
                assert(!state.IsStale(scope, g) && state.CurrentScopeKey == scope, $"Escopo final inconsistente: {scope}.");
            }
            return Task.CompletedTask;
        });

        await run("Regressão 0.9.0: fila de 1.000 faixas, A-B-A, aleatório e bloqueio de troca indisponível", () =>
        {
            var library = BuildSyntheticLibrary(1000);
            var engine = new PlayerQueueEngine(new Random(2026));
            var a = library[0];
            var b = library[1];

            // A, B, A explícito seguido de biblioteca sintética completa.
            var items = new List<LocalTrack> { a, b, a };
            items.AddRange(library);
            engine.SetQueue(items, startIndex: 2);
            assert(engine.Queue.Count == 1003, "Fila deveria manter todas as 1.003 ocorrências.");
            assert(engine.Queue[0].OccurrenceId != engine.Queue[2].OccurrenceId, "Ocorrências repetidas de A devem ter IDs distintos.");

            engine.PositionMs = 42_000;
            engine.SetShuffle(true);
            assert(engine.ShuffleOrder.Count == 1003 &&
                   engine.ShuffleOrder[0] == engine.Current!.OccurrenceId &&
                   engine.ShuffleOrder.Distinct(StringComparer.Ordinal).Count() == 1003,
                "Shuffle em fila grande deve ancorar atual e preservar todas as ocorrências sem duplicar IDs.");

            var cp = engine.ExportCheckpoint(0.8, "claro", "Ouvira Windows", [a.RecordingId], []);
            var json = System.Text.Json.JsonSerializer.Serialize(cp, ConnectJson.Options);
            assert(!json.Contains(@"C:\sintetico", StringComparison.OrdinalIgnoreCase),
                "Checkpoint não deve vazar caminhos privados.");

            var contents = engine.CaptureContents();
            var ws = new QueueWorkspace("scope_a").Create("Grande", contents);
            var savedId = ws.Queues[0].Id;
            var switchedOk = ws.TrySwitch(savedId, "scope_a", contents, _ => true, out var missingOk);
            assert(switchedOk is not null && missingOk == 0 && switchedOk.ActiveId == savedId,
                "Troca de fila válida deveria suceder.");

            var switchedBlocked = ws.TrySwitch(savedId, "scope_a", contents, occ => occ.RecordingId != b.RecordingId, out var missingBlocked);
            assert(switchedBlocked is null && missingBlocked == 2,
                $"Esperava bloqueio com 2 ocorrências indisponíveis (B aparece 2x), obtido {missingBlocked}.");
            return Task.CompletedTask;
        });
    }

    private static List<LocalTrack> BuildSyntheticLibrary(int count)
    {
        string[] artists = ["Lia Prado", "João Café", "Clara Mendes", "Orquestra São Paulo", "Beto Luz", "Ana Júlia"];
        string[] albums = ["Mar Aberto", "Coração Urbano", "Noites de Verão", "Acústico", "Estrada Real"];
        string[] folders = ["Brasilidades", "Favoritas 2026", "Viagem", "Estudo", "Live"];
        string[] sources = [StorageSourceKind.Local, StorageSourceKind.OneDrive, StorageSourceKind.GoogleDrive, StorageSourceKind.Dropbox];

        var list = new List<LocalTrack>(count);
        for (var i = 0; i < count; i++)
        {
            var title = i switch
            {
                0 => "Coração & Café",
                1 => "Brisa da Manhã",
                2 => "Som Original Antigo",
                _ => $"Faixa Sintética {i:D4}",
            };
            var artist = i switch
            {
                1 => "Lia Prado",
                _ => artists[i % artists.Length],
            };
            var album = albums[i % albums.Length];
            var folder = folders[i % folders.Length];
            var src = sources[i % sources.Length];

            list.Add(new LocalTrack
            {
                RecordingId = $"rec_syn_{i:D5}",
                SourceRefId = $"win-{src}:rec_syn_{i:D5}",
                Title = title,
                Artist = artist,
                Album = album,
                Folder = folder,
                SourceKind = src,
                DurationMs = 120_000 + (i % 180) * 1000L,
                HasLyrics = i % 5 == 0,
                Available = true,
                AvailabilityStatus = "available",
                FilePath = $@"C:\sintetico\{folder}\{i:D4}.mp3",
            });
        }
        return list;
    }
}
