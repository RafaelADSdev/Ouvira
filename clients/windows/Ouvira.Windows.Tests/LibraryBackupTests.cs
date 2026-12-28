using System.Text;
using Ouvira.Windows.Core;

internal static class LibraryBackupTests
{
    private const string Example = """
        {"format":"ouvira-library","version":1,"tracks":[{"title":"Aurora","artist":"Lia","album":"Dia","durationMs":120000,"favorite":true,"edit":{"title":"Aurora azul","artist":"Lia","album":"Dia"}}],"playlists":[{"name":"Viagem","items":[0,0]}],"sessions":[{"name":"Estrada","items":[0,0],"current":1,"positionMs":4000}]}
        """;

    public static async Task RunAsync(Func<string, Func<Task>, Task> test, Action<bool, string> assert)
    {
        await test("Biblioteca 0.5.0: esquema portátil, ocorrências e validação estrita", () =>
        {
            var import = Read(Example);
            var encoded = LibraryBackupCodec.Encode(import);
            var decoded = LibraryBackupCodec.Decode(encoded);
            assert(decoded.Tracks[0].Edit?.Title == "Aurora azul" && decoded.Tracks[0].Favorite, "Metadados portáteis incorretos.");
            assert(decoded.Playlists[0].Items.SequenceEqual([0, 0]) && decoded.Sessions[0].Current == 1 &&
                decoded.Sessions[0].PositionMs == 4_000, "Ordem, repetições ou cursor perdidos.");
            byte[] withBom = [.. Encoding.UTF8.Preamble, .. encoded];
            assert(LibraryBackupCodec.Decode(withBom).Tracks.Length == 1, "BOM UTF-8 opcional rejeitado.");

            foreach (var invalid in new[]
            {
                Example.Replace("\"version\":1", "\"version\":2"),
                Example.Replace("\"version\":1", "\"version\":1,\"version\":1"),
                Example.Replace("\"version\":1", "\"version\":1,\"scope\":\"guest\""),
                Example.Replace("\"favorite\":true,", ""),
                Example.Replace("\"favorite\":true", "\"favorite\":\"true\""),
                Example.Replace("\"title\":\"Aurora azul\",", ""),
                Example.Replace("{\"title\":\"Aurora azul\",\"artist\":\"Lia\",\"album\":\"Dia\"}", "null"),
                Example.Replace("[0,0]", "[]"),
                Example.Replace("[0,0]", "[1,0]"),
                Example.Replace("\"current\":1", "\"current\":2"),
                Example.Replace("120000", "120000.0"),
                Example.Replace("120000", "604800001"),
                Example.Replace("Viagem", new string('v', 81)),
                Example.Replace("Aurora azul", string.Concat(Enumerable.Repeat("🎵", 101))),
                Example.Replace("Aurora azul", "  "),
                Example.Replace("Aurora azul", "Aurora\\tazul"),
                Example.Replace("Aurora azul", "https://example.org/music"),
                Example.Replace("Aurora azul", @"C:\\local\\music.mp3"),
                Example.Replace("Aurora azul", "cliente@example.org"),
                Example.Replace("Aurora azul", "Bearer valor"),
            })
            {
                try { _ = Read(invalid); }
                catch (LibraryBackupException) { continue; }
                assert(false, $"JSON inválido aceito no caso {invalid}.");
            }

            var oversized = new byte[LibraryBackupCodec.MaxBytes + 1];
            try { _ = LibraryBackupCodec.Decode(oversized); }
            catch (LibraryBackupException) { return Task.CompletedTask; }
            assert(false, "Arquivo acima de 8 MiB foi aceito.");
            return Task.CompletedTask;
        });

        await test("Biblioteca 0.5.0: comparação pelos originais, conflitos e revalidação", () =>
        {
            var backup = Read(Example);
            var track = Track("um", "  Àurorá ", "LÍA", "DIA", 123_000);
            var localEdit = new LibraryMetadata("Minha Aurora", "Lia", "Dia");
            track.MetadataEdit = localEdit;
            var local = new LibraryScopeState { Edits = { ["um"] = localEdit }, Favorites = { "outra" } };
            var old = new LibraryCollection("old", "Viagem", ["outra"]);
            var version = Track("versão", "Aurora (Ao Vivo)", "Lia", "Dia", 120_000);
            var far = Track("longe", "Aurora", "Lia", "Dia", 123_001);
            var preview = LibraryRestore.Preview(backup, [track, version, far], local, [old]);

            assert(preview.Tracks[0].Match == LibraryMatchKind.Matched && preview.Tracks[0].EditConflict, "Edição local ocultou metadados originais ou conflito.");
            assert(preview.Result.Edits["um"] == localEdit && preview.Result.Favorites.SetEquals(["um", "outra"]), "Mesclagem alterou dados locais.");
            assert(preview.Result.Collections[0].Name == "Viagem (2)" && preview.Result.Collections[0].RecordingIds.SequenceEqual(["um", "um"]), "Colisão ou ordem incorreta.");
            assert(preview.Result.Collections[1] is { Current: 1, PositionMs: 4_000 }, "Sessão não reteve ocorrência e posição.");
            assert(local.Collections.Count == 0 && !local.Favorites.Contains("um"), "A prévia produziu efeitos colaterais.");
            assert(PlayerQueueEngine.FromTrack(track, 1).Title == track.OriginalMetadata.Title, "A edição local foi incorporada ao checkpoint da fila.");

            var again = LibraryRestore.Preview(backup, [track, version, far], preview.Result, [old]);
            assert(!again.HasChanges && again.Result.Collections.Count == 2, "Reimportação duplicou coleções.");
            var uncertain = LibraryRestore.Preview(backup, [track, Track("dois", "Aurora", "Lia", "Dia", 0)], local, [old]);
            assert(!preview.AgreesWith(uncertain) && uncertain.Tracks[0].Match == LibraryMatchKind.Ambiguous &&
                uncertain.Collections.All(c => c.Action == LibraryCollectionAction.Incomplete), "Mudança no catálogo não invalidou a prévia.");
            var missing = LibraryRestore.Preview(backup, [far, version], local, []);
            assert(missing.Tracks[0].Match == LibraryMatchKind.Missing && !missing.HasChanges, "Uma versão incompatível foi restaurada.");
            var titleOnly = LibraryRestore.Preview(backup with
            {
                Tracks = [new("Aurora", "", "", 0, true)],
            }, [Track("um", "Aurora", "", "", 0)], new(), []);
            assert(titleOnly.Tracks[0].Match == LibraryMatchKind.Missing, "Título sozinho deveria ser insuficiente.");
            foreach (var label in new[] { "Arquivos locais", "Downloads offline", "Pastas locais", "Sem álbum" })
            {
                var generic = LibraryRestore.Preview(backup with
                {
                    Tracks = [new("Aurora", "Google Drive", label, 0, true)],
                }, [Track("um", "Aurora", "Google Drive", label, 0)], new(), []);
                assert(generic.Tracks[0].Match == LibraryMatchKind.Missing, "A origem não identifica o artista nem o álbum.");
            }
            return Task.CompletedTask;
        });
    }

    private static LibraryBackup Read(string json) => LibraryBackupCodec.Decode(Encoding.UTF8.GetBytes(json));

    private static LocalTrack Track(string id, string title, string artist, string album, long duration) => new()
    {
        RecordingId = id,
        Title = title,
        Artist = artist,
        Album = album,
        DurationMs = duration,
    };
}
