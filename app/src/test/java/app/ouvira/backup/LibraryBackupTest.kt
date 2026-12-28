package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private val tags = LibraryBackupTags("Aurora", "Lia", "Dia")
private val edit = LibraryBackupTags("Aurora azul", "Lia", "Dia")
private val track = LibraryBackupTrack(tags, 120_000, favorite = true, edit = edit)
private val playlist = LibraryBackupPlaylist("Viagem", listOf(0, 0))
private val session = LibraryBackupSession("Estrada", listOf(0, 0), current = 1, positionMs = 4_000)
private val backup = LibraryBackup(listOf(track), listOf(playlist), listOf(session))
private const val contractJson = """{"format":"ouvira-library","version":1,"tracks":[{"title":"Aurora","artist":"Lia","album":"Dia","durationMs":120000,"favorite":true,"edit":{"title":"Aurora azul","artist":"Lia","album":"Dia"}}],"playlists":[{"name":"Viagem","items":[0,0]}],"sessions":[{"name":"Estrada","items":[0,0],"current":1,"positionMs":4000}]}"""

class LibraryBackupTest {
    @Test fun roundTripsTheContractInUtf8WithRepeatedOccurrences() {
        assertEquals(backup, readLibraryBackup(contractJson.byteInputStream()))
        assertEquals(contractJson, encodeLibraryBackup(backup).toString(Charsets.UTF_8))
        val unicode = backup.copy(tracks = listOf(track.copy(edit = edit.copy(title = "Manhã \"azul\" 🎶"))))
        assertEquals(unicode, readLibraryBackup(encodeLibraryBackup(unicode).inputStream()))
    }

    @Test fun rejectsUnknownDuplicateMissingAndImproperlyTypedFields() {
        val invalid = listOf(
            contractJson.replace(""""version":1""", """"version":"1""""),
            contractJson.replace(""""version":1""", """"version":1,"version":1"""),
            contractJson.replace(""""version":1""", """"version":1,"history":[]"""),
            contractJson.replace(""""favorite":true""", """"favorite":TRUE"""),
            contractJson.replace(""""favorite":true,""", ""),
            contractJson.replace("120000", "1.2"),
            contractJson.replace("120000", "12e4"),
            contractJson.replace("120000", "0120000"),
            contractJson.replace("120000", "604800001"),
            contractJson.replace("[0,0]", "[1,0]"),
            contractJson.replace("[0,0]", "[]"),
            contractJson.replace(""""current":1""", """"current":2"""),
            contractJson.replace(""""positionMs":4000""", """"positionMs":-4000"""),
            contractJson.replace(""""edit":{"title":"Aurora azul","artist":"Lia","album":"Dia"}""", """"edit":null"""),
            contractJson.replace("Aurora azul", """\ud800"""),
            contractJson + "[]",
            contractJson.insertAfterFirstBrace(",")
        )
        invalid.forEach { raw -> assertThrows(raw, LibraryBackupException::class.java) { readLibraryBackup(raw.byteInputStream()) } }
        assertThrows(LibraryBackupException::class.java) {
            readLibraryBackup(byteArrayOf(0xC3.toByte(), 0x28).inputStream())
        }
    }

    @Test fun excludesPrivateDataAndChecksSizeAndCollectionLimits() {
        val privateValues = listOf(
            "https://example.com/audio", "local@example.com", "content://file", "C:\\music\\song.mp3",
            "/music/album/song.mp3", "music/album/song.mp3", "Abrir ../track", "token=example",
            "rec_FAKE123", "12345678-abcd-abcd-abcd-123456789abc", "\u202E", "Música\nLia"
        )
        for (value in privateValues) {
            val unsafe = backup.copy(tracks = listOf(track.copy(original = tags.copy(album = value))))
            assertThrows(LibraryBackupException::class.java) { encodeLibraryBackup(unsafe) }
        }
        val overLimit = listOf(
            backup.copy(tracks = List(20_001) { track }),
            backup.copy(playlists = List(201) { playlist }),
            backup.copy(sessions = List(101) { session }),
            backup.copy(playlists = listOf(playlist.copy(items = List(5_001) { 0 }))),
            backup.copy(playlists = List(10) { playlist.copy(items = List(5_000) { 0 }) }),
            backup.copy(playlists = listOf(playlist.copy(name = "n".repeat(81)))),
            backup.copy(tracks = listOf(track.copy(original = tags.copy(title = "🎶".repeat(101))))),
            backup.copy(tracks = listOf(track.copy(original = tags.copy(title = "　"))))
        )
        overLimit.forEach { invalid -> assertThrows(LibraryBackupException::class.java) { encodeLibraryBackup(invalid) } }
        assertThrows(LibraryBackupException::class.java) {
            readLibraryBackup(ByteArray(8 * 1024 * 1024 + 1) { 0x20 }.inputStream())
        }
    }

    @Test fun matchesOriginalTagsAndPreservesLocalEditsAndFavorites() {
        val original = song("original", title = "  Áurora ", artist = "Lia\u00A0  Luz", duration = 123_000)
        val remote = track.copy(original = tags.copy(artist = "LIA Luz"), favorite = false)
        val edited = original.copy(title = "Minha edição", originalTitle = original.title, favorite = true)
        val plan = planLibraryBackup(backup.copy(tracks = listOf(remote)), LibraryIndex(listOf(edited)), emptyList(), emptyList())
        assertEquals("original", plan.matches.single().songId)
        assertTrue(plan.favorites.isEmpty())
        assertTrue(plan.edits.isEmpty())
        assertEquals(1, plan.editConflicts)
        assertEquals(listOf("original", "original"), plan.playlists.single().ids)
        assertEquals(LibraryBackupSessionContent(listOf("original", "original"), 1, 4_000), plan.sessions.single().content)
    }

    @Test fun leavesMissingAmbiguousAndTitleOnlyRecordingsUntouched() {
        val available = listOf(song("known"), song("noDuration", duration = 0), song("live", title = "Ao vivo", duration = 124_000),
            song("fallback", title = "Outro", artist = "Artista desconhecido", album = "Sem álbum"))
        val otherTracks = listOf(track,
            track.copy(original = tags.copy(title = "Ao vivo")),
            track.copy(original = LibraryBackupTags("Outro", "Artista desconhecido", "Sem álbum")))
        val plan = planLibraryBackup(backup.copy(tracks = otherTracks), LibraryIndex(available), emptyList(), emptyList())
        assertEquals(listOf(LibraryBackupMatchKind.AMBIGUOUS, LibraryBackupMatchKind.MISSING,
            LibraryBackupMatchKind.MISSING), plan.matches.map { it.kind })
        assertFalse(plan.hasChanges)
        assertEquals(1, plan.incompletePlaylists)
        assertEquals(1, plan.incompleteSessions)
    }

    @Test fun doesNotCollapseDistinctBackupTracksOntoOneLocalRecording() {
        val source = backup.copy(tracks = listOf(track, track.copy(durationMs = 122_000)),
            playlists = listOf(playlist.copy(items = listOf(0, 1))))
        val plan = planLibraryBackup(source, LibraryIndex(listOf(song("only"))), emptyList(), emptyList())
        assertTrue(plan.matches.all { it.kind == LibraryBackupMatchKind.AMBIGUOUS })
        assertFalse(plan.hasChanges)
    }

    @Test fun renamesGenuineConflictsAndFindsPriorCopiesEvenAfterTheOriginalIsDeleted() {
        val local = song("local", favorite = true, title = edit.title, originalTitle = tags.title)
        val index = LibraryIndex(listOf(local, song("other", title = "Outra")))
        val queue = Checkpoint(ids = listOf("other"), current = 0, position = 0, shuffle = false, repeat = 0)
        val plan = planLibraryBackup(backup, index, listOf(Mix("Viagem", listOf("other"))),
            listOf(SavedSession("old", "Estrada", 42, queue)))
        assertEquals(2, plan.nameConflicts)
        assertEquals("Viagem (2)", plan.playlists.single().name)
        assertEquals("Estrada (2)", plan.sessions.single().name)
        val previous = plan.sessions.single()
        val again = planLibraryBackup(backup, index, plan.playlists, listOf(SavedSession("new", previous.name, 44,
            queue.copy(ids = previous.content.ids, current = previous.content.current, position = previous.content.position))))
        assertFalse(again.hasChanges)
        assertEquals(1, again.existingPlaylists)
        assertEquals(1, again.existingSessions)
    }

    @Test fun exportsOriginalAndEffectiveTagsWithoutInternalFieldsOrIncompleteCollections() {
        val local = song("synthetic-id", title = edit.title, originalTitle = tags.title, favorite = true)
        val source = "sensitive-source"
        val stored = local.copy(source = source, fileName = "sensitive-file", folder = "sensitive-folder",
            local = "content://sensitive-media", lyrics = "sensitive-lyrics", art = "sensitive-art", played = 100)
        val ids = listOf(stored.id, stored.id)
        val queue = Checkpoint(ids = ids, current = 1, position = 4_000, shuffle = true, repeat = 2)
        val exported = prepareLibraryBackup(LibraryIndex(listOf(stored)),
            listOf(Mix("Viagem", ids), Mix("Incompleta", listOf(stored.id, "blocked"))),
            listOf(SavedSession("internal-session", "Estrada", 50, queue),
                SavedSession("another", "Indisponível", 60, queue.copy(ids = listOf("blocked")))))
        assertEquals(backup, exported.backup)
        assertEquals(1, exported.omittedPlaylists)
        assertEquals(1, exported.omittedSessions)
        assertFalse(encodeLibraryBackup(exported.backup).toString(Charsets.UTF_8).contains("sensitive"))
    }

    private fun String.insertAfterFirstBrace(value: String) = substring(0, 1) + value + substring(1)

    private fun song(
        id: String,
        title: String = tags.title,
        artist: String = tags.artist,
        album: String = tags.album,
        duration: Long = 120_000,
        favorite: Boolean = false,
        originalTitle: String? = null
    ) = Song(id, "manual", title, artist, album, "", "sample.mp3", "audio/mpeg",
        duration = duration, favorite = favorite, originalTitle = originalTitle)
}
