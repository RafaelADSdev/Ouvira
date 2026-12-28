package app.ouvira

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlaylistImportTest {
    @Test fun spotifyOccurrencesKeepTheirOrderIncludingAnEmptyItem() {
        val json = """{"playlists":[{"name":"Viagem","items":[
            {"track":{"trackName":"A","artistName":"Ana","albumName":"Vento"}},
            {"track":null},
            {"track":{"trackName":"A","artistName":"Ana","albumName":"Vento"}},
            {"track":{"name":"B","artists":[{"name":"Bruno"}],"duration_ms":123456}}
        ]}]}"""
        val list = parseImport("Playlist1.json", json.toByteArray()).lists.single()
        assertEquals("Viagem", list.name)
        assertEquals(listOf("A", "", "A", "B"), list.tracks.map { it.title })
        assertEquals("Bruno", list.tracks.last().artist)
        assertEquals(123456L, list.tracks.last().duration)
        assertEquals(list.draft().id, parseImport("Playlist1.json", json.toByteArray()).lists.single().draft().id)
    }

    @Test fun takeoutVideoIdsAndCsvMappingKeepMissingTitlesAndQuotedFields() {
        val takeout = "\uFEFFPlaylist ID,Title\r\nPL0001,Viagem\r\n\r\nVideo ID,Time Added\r\nabcABC01_-z,2026-01-01\r\nabcABC01_-z,2026-01-02"
        val csv = parseImport("Viagem-videos.csv", takeout.toByteArray()).csv!!
        val list = csv.playlist(csv.defaults)
        assertEquals("Viagem", list.name)
        assertEquals(listOf("", ""), list.tracks.map { it.title })
        assertEquals(listOf("YouTube abcABC01_-z", "YouTube abcABC01_-z"), list.tracks.map { it.reference })

        val custom = "Nome personalizado;Criador\r\n\"A; B \"\"ao vivo\"\"\";Ana\r\n;Bruno\r\n\"Faixa\nLonga\";Ana"
        val mapped = parseImport("custom.csv", custom.toByteArray()).csv!!
            .playlist(mapOf(CsvField.TITLE to 0, CsvField.ARTIST to 1))
        assertEquals(listOf("A; B \"ao vivo\"", "", "Faixa\nLonga"), mapped.tracks.map { it.title })
    }

    @Test fun m3uAcceptsLegacyEncodingAndDoesNotKeepPathsOrStreamingCredentials() {
        val input = "#EXTM3U\n#EXTINF:130,Ana - Mês\nC:\\Coleção privada\\01.mp3\nhttps://user:pass@example.invalid/audio?token=abc\n01.mp3"
        val list = parseImport("viagem.m3u", input.toByteArray(charset("windows-1252"))).lists.single()
        assertEquals(listOf("Mês", "Faixa sem título", "01"), list.tracks.map { it.label })
        assertEquals(130000L, list.tracks.first().duration)
        assertEquals(listOf("01.mp3", "", "01.mp3"), list.tracks.map { it.fileName })
        assertThrows(ImportFileError::class.java) {
            parseImport("live.m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n01.ts".toByteArray())
        }
    }

    @Test fun applePlaylistUsesTrackIdsAndKeepsUnavailableOccurrences() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0"><dict><key>Tracks</key><dict>
            <key>42</key><dict><key>Name</key><string>A &amp; B</string><key>Artist</key><string>Ana</string>
            <key>Total Time</key><integer>20000</integer><key>Location</key><string>file:///private/A.mp3</string></dict>
            </dict><key>Playlists</key><array><dict><key>Name</key><string>Escolhas</string><key>Playlist Items</key><array>
            <dict><key>Track ID</key><integer>42</integer></dict><dict><key>Track ID</key><integer>9</integer></dict>
            <dict><key>Track ID</key><integer>42</integer></dict></array></dict></array></dict></plist>""".trimIndent()
        val playlist = parseImport("itunes.xml", xml.toByteArray(Charsets.UTF_16)).lists.single()
        assertEquals("Escolhas", playlist.name)
        assertEquals(listOf("A & B", "", "A & B"), playlist.tracks.map { it.title })
        assertEquals("9", playlist.tracks[1].reference)
        assertEquals(20000L, playlist.tracks.first().duration)
        assertTrue(playlist.tracks.all { it.fileName.isBlank() })
    }

    @Test fun matcherRequiresReviewOfVersionsAndRestoresPendingInPlace() {
        val a = song("a", "Canção")
        val live = song("live", "Outra (Ao vivo)")
        val studio = song("studio", "Outra")
        val pending = listOf(ImportEntry(ImportTrack("Cancao", "Ana")), ImportEntry(ImportTrack("Outra", "Ana")),
            ImportEntry(ImportTrack("Canção", "Ana")), ImportEntry(ImportTrack(reference = "YouTube abcABC01_-z")))
        val initial = ImportMatcher(LibraryIndex(listOf(a, live))).let { matcher -> pending.map(matcher::match) }
        assertEquals(listOf(ImportMatchKind.FOUND, ImportMatchKind.REVIEW, ImportMatchKind.FOUND, ImportMatchKind.MISSING),
            initial.map { it.kind })
        assertEquals(listOf(live), initial[1].suggestions)
        val recovered = ImportMatcher(LibraryIndex(listOf(a, live, studio)))
        assertEquals(listOf(a, studio, a), pending.mapNotNull { recovered.match(it).song })
        val duplicateStudio = studio.copy(id = "studio-two", album = "Segundo")
        assertEquals(ImportMatchKind.REVIEW, ImportMatcher(LibraryIndex(listOf(studio, duplicateStudio))).match(pending[1]).kind)
        val liveAlbum = studio.copy(id = "live-album", album = "Ao vivo no Rio")
        assertEquals(ImportMatchKind.REVIEW, ImportMatcher(LibraryIndex(listOf(liveAlbum))).match(pending[1]).kind)
    }

    @Test fun savedManualChoiceSurvivesReimportAndBackupWithoutPrivateIdentifiers() {
        val store = ImportLibraryStore(ApplicationProvider.getApplicationContext())
        val a = ImportTrack("A", "Ana")
        val unknown = ImportTrack(reference = "YouTube abcABC01_-z")
        val list = ImportList("Viagem", listOf(a, unknown, a)).draft()
        val manual = song("g:listener@example.invalid:abc", "Escolha (Ao vivo)").copy(local = "content://secret/path")
        store.add("local", list)
        store.choose("local", list.id, 1, manual.asImportChoice())
        assertEquals(manual.id, store.add("local", list).single().entries[1].choice?.songId)
        val backup = ImportBackup.write(store.load("local"))
        assertFalse(backup.contains("listener@example.invalid"))
        assertFalse(backup.contains("content://"))
        assertFalse(backup.contains("songId"))
        val restored = ImportBackup.read(backup.toByteArray())
        assertEquals(listOf(a, unknown, a), restored.single().entries.map { it.track })
        assertEquals("", restored.single().entries[1].choice?.songId)
        store.profiles.edit().putString("active", "other").commit()
        assertEquals(emptyList<ImportedPlaylist>(), store.load("other"))
        assertThrows(ImportFileError::class.java) { store.add("local", list) }
        store.restore("other", restored)
        assertEquals(1, store.restore("other", restored).size)
        val entry = store.load("other").single().entries[1]
        val newDeviceMatch = manual.copy(id = "device-two")
        val matcher = ImportMatcher(LibraryIndex(listOf(newDeviceMatch)))
        assertEquals(newDeviceMatch, matcher.match(entry).song)
        assertEquals(ImportMatchKind.UNAVAILABLE, ImportMatcher(LibraryIndex(emptyList())).match(entry).kind)

        val different = list.copy(entries = list.entries.toMutableList().apply { set(0, ImportEntry(ImportTrack("Different"))) })
        assertEquals(2, store.restore("other", listOf(different)).size)
        assertEquals(2, store.restore("other", listOf(different)).size)
    }

    @Test fun batchDownloadDeduplicatesPhysicalTracksAndRetriesOnlyEligibleJobs() {
        val a = song("a", "A").copy(local = "", remote = "cloud-aa")
        val b = song("b", "B").copy(local = "", remote = "cloud-bb")
        val c = song("c", "C").copy(remote = "cloud-cc", revision = "3", savedRevision = "3")
        val d = song("d", "D").copy(remote = "cloud-dd", trashed = true)
        val jobs = listOf(Transfer("a"), Transfer("b", error = "Conexão perdida"))
        assertEquals(listOf(b), importDownloadCandidates(listOf(a, b, b, c, d, song("e", "E")), jobs))
    }

    @Test fun comparisonUpdatesOnlyTheSelectedListAndRejectsStaleOrCrossProfileWrites() {
        val store = ImportLibraryStore(ApplicationProvider.getApplicationContext())
        val a = ImportTrack("A", "Ana")
        val b = ImportTrack("B", "Bruno")
        val saved = ImportList("Viagem", listOf(a, b, a)).draft()
        val draft = ImportList("Arquivo novo", listOf(a, a, b)).draft()
        val untouched = ImportList("Outra", listOf(b)).draft()
        val manual = song("manual", "Uma gravação").asImportChoice()
        store.add("local", saved)
        store.add("local", untouched)
        val stale = ImportComparison(saved, draft)
        val chosen = store.choose("local", saved.id, 2, manual).first()
        assertThrows(ImportFileError::class.java) { store.applyComparison("local", stale, false) }
        assertEquals(listOf(chosen, untouched), store.load("local"))

        val comparison = ImportComparison(chosen, draft)
        store.profiles.edit().putString("active", "other").commit()
        assertThrows(ImportFileError::class.java) { store.applyComparison("local", comparison, false) }
        assertThrows(ImportFileError::class.java) { store.saveFile("local", draft, asCopy = true) }
        assertTrue(store.load("other").isEmpty())
        store.profiles.edit().putString("active", "local").commit()

        val (copyId, _) = store.saveFile("local", draft, asCopy = true)
        assertNotEquals(draft.id, copyId)
        val lists = store.applyComparison("local", comparison, false)
        val updated = lists.first()
        assertEquals(saved.id, updated.id)
        assertEquals(saved.name, updated.name)
        assertEquals(listOf(a, a, b), updated.entries.map { it.track })
        assertEquals(listOf(null, manual, null), updated.entries.map { it.choice })
        assertEquals(untouched, lists[1])
        assertEquals(draft.copy(id = copyId), lists[2])
        val backup = ImportBackup.read(ImportBackup.write(lists).toByteArray())
        assertEquals(lists.map { it.id }, backup.map { it.id })
        assertEquals(manual.recording, backup.first().entries[1].choice?.recording)

        // The original file hash is now also the ID of a playlist with different contents.
        val (originalFileId, afterReimport) = store.saveFile("local", saved)
        assertNotEquals(saved.id, originalFileId)
        assertEquals(saved.entries, afterReimport.last().entries)
        assertEquals(originalFileId, store.saveFile("local", saved).first)
    }

    private fun song(id: String, title: String) = Song(id, "source", title, "Ana", "Álbum", "Pasta", "$title.mp3",
        "audio/mpeg", local = "content://local/$id")
}
