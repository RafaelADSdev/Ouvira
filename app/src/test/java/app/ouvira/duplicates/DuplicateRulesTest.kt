package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class DuplicateRulesTest {
    private val digest = "0123456789abcdef0123456789abcdef"

    private fun song(id: String, title: String = "Aurora", artist: String = "Lia", album: String = "Dia",
                     duration: Long = 200_000, file: String = "$id.mp3", bytes: Long = -1, local: String = "file:$id") =
        Song(id, "pasta", title, artist, album, "Músicas", file, "audio/mpeg", duration, local = local, bytes = bytes, added = 1)
    private fun drive(id: String, revision: String = digest, bytes: Long = 1200, account: String = "one@example.invalid") =
        Song(id, "drive:$account:folder", id, "Google Drive", "Sem álbum", "Música", "$id.mp3", "audio/mpeg",
            remote = id, revision = revision, bytes = bytes, added = 1)
    private fun ids(rows: List<Song>, accessible: (Song) -> Boolean = { true }) =
        findDuplicates(rows, accessible).map { group -> group.songs.map { it.id }.toSet() }

    @Test fun sameTagsAndCloseDurationAreOnlySimilar() {
        val group = findDuplicates(listOf(song("a"), song("b", "AURORA", "Lía", "Coletânea", 202_000), song("c", "Outra"))).single()
        assertEquals(DuplicateReason.SAME_TAGS, group.reason)
        assertFalse(group.reason.exact)
        assertEquals(setOf("a", "b"), group.songs.map { it.id }.toSet())
        assertTrue(group.differences().containsAll(listOf("título", "álbum", "duração")))
    }

    @Test fun versionsAreNeverSuggestedTogether() {
        val studio = song("a")
        assertTrue(ids(listOf(studio, song("b", "Aurora (Ao Vivo)"))).isEmpty())
        assertTrue(ids(listOf(studio, song("b", album = "Dia ao vivo"))).isEmpty())
        assertTrue(ids(listOf(studio, song("b", file = "Aurora acústico.mp3"))).isEmpty())
        assertTrue(ids(listOf(studio, song("b", "Aurora - Remix"))).isEmpty())
        assertTrue(ids(listOf(song("a", "Aurora (feat. Bia)"), song("b", "Aurora (feat. Bia - Live)"))).isEmpty())
        assertTrue(ids(listOf(studio, song("b", artist = "Ana"))).isEmpty())
        assertTrue(ids(listOf(studio, song("b").copy(originalTitle = "Aurora (Ao Vivo)", originalArtist = "Lia",
            originalAlbum = "Dia"))).isEmpty())
        assertEquals(1, ids(listOf(studio, song("b", "Aurora (feat. Bia)", "Lia feat. Bia"))).size)
    }

    @Test fun durationLimitCoversTheWholeGroup() {
        assertEquals(listOf(setOf("a", "b")),
            ids(listOf(song("a", duration = 200_000), song("b", duration = 203_000), song("c", duration = 206_000))))
        assertTrue(ids(listOf(song("a"), song("b", duration = 203_001))).isEmpty())
    }

    @Test fun missingDurationNeedsTheSameAlbumAndOneCandidate() {
        val unknown = song("b", duration = 0)
        assertEquals(1, ids(listOf(song("a"), unknown)).size)
        assertTrue(ids(listOf(song("a"), unknown.copy(album = "Noite"))).isEmpty())
        assertTrue(ids(listOf(song("a"), unknown.copy(album = "Sem álbum"))).isEmpty())
        assertTrue(ids(listOf(song("a"), song("c", duration = 300_000), unknown)).isEmpty())
    }

    @Test fun placeholdersAndGenericTitlesAreNotEvidence() {
        assertTrue(ids(listOf(song("a", artist = "Artista desconhecido"), song("b", artist = "Artista desconhecido"))).isEmpty())
        assertTrue(ids(listOf(song("a", "Faixa 01"), song("b", "Faixa 01", album = "Noite"))).isEmpty())
        assertEquals(1, ids(listOf(song("a", "Faixa 01"), song("b", "Faixa 01"))).size)
        assertEquals(1, ids(listOf(song("a", "Tracks of my tears"), song("b", "Tracks of my tears", album = "Noite"))).size)
    }

    @Test fun sameNameAndSizeSuggestsAnUntaggedCopy() {
        val tagged = song("a", file = "Aurora.mp3", bytes = 900)
        val untagged = song("b", "Aurora (1)", "Artista desconhecido", "Sem álbum", 0, "Aurora (1).mp3", 900)
        val group = findDuplicates(listOf(tagged, untagged)).single()
        assertEquals(DuplicateReason.SAME_NAME_AND_SIZE, group.reason)
        assertTrue(ids(listOf(tagged, untagged.copy(bytes = 901))).isEmpty())
        assertTrue(ids(listOf(tagged, untagged.copy(fileName = "Aurora.flac"))).isEmpty())
        val live = song("c", "Aurora (ao vivo)", file = "Aurora.mp3", bytes = 900)
        assertTrue("Sem saber a qual versão pertence", ids(listOf(tagged, live, untagged)).isEmpty())
    }

    @Test fun driveDigestIsExactButRevisionNumbersAndStaleCopiesAreNot() {
        val group = findDuplicates(listOf(drive("a"), drive("b", digest.uppercase()), drive("c", account = "two@example.invalid"))).single()
        assertEquals(DuplicateReason.SAME_CONTENT, group.reason)
        assertEquals(3, group.songs.size)
        assertTrue(ids(listOf(drive("a", "1"), drive("b", "1"))).isEmpty())
        assertTrue(ids(listOf(drive("a"), drive("b", bytes = 1201))).isEmpty())
        assertTrue(ids(listOf(drive("a"), drive("b", bytes = -1))).isEmpty())
        assertTrue(ids(listOf(drive("a"), drive("b").copy(local = "file:old", savedRevision = "old"))).isEmpty())
    }

    @Test fun sharedFileIsExactAndManagedDownloadIsNotAnotherCopy() {
        val file = "file:same"
        assertEquals(DuplicateReason.SAME_FILE,
            findDuplicates(listOf(song("a", local = file), song("b", "Outro nome", local = file))).single().reason)
        val download = drive("g").copy(local = file, savedRevision = digest, managed = true)
        assertTrue(ids(listOf(download, song("a", local = file))).isEmpty())
    }

    @Test fun unavailableRowsAreIgnoredBeforeGrouping() {
        val rows = listOf(song("a"), song("b"), song("c"))
        assertEquals(listOf(setOf("a", "c")), ids(rows) { it.id != "b" })
        assertTrue(ids(rows) { it.id == "a" }.isEmpty())
        assertTrue(ids(listOf(song("a"), song("b").copy(hidden = true))).isEmpty())
        assertTrue(ids(listOf(drive("a"), drive("b").copy(trashed = true))).isEmpty())
        // The first song would otherwise hold the limit and leave the other two apart.
        val chain = listOf(song("a", duration = 200_000), song("b", duration = 202_500), song("c", duration = 205_000))
        assertEquals(listOf(setOf("b", "c")), ids(chain) { it.id != "a" })
    }

    @Test fun repeatedEvidenceDoesNotRepeatTheSuggestion() {
        val rows = listOf(song("a", file = "Aurora.mp3", bytes = 9), song("b", file = "Aurora.mp3", bytes = 9))
        assertEquals(1, findDuplicates(rows).size)
        val exact = rows.map { it.copy(local = "file:same") }
        assertEquals(DuplicateReason.SAME_FILE, findDuplicates(exact).single().reason)
    }

    @Test fun largeLibraryOnlyChecksPossibleCopies() {
        val rows = List(20_000) { song("s$it", "Canção número $it x") } + song("copy", "Canção número 7 x")
        var checks = 0
        assertEquals(listOf(setOf("s7", "copy")), ids(rows) { checks++; true })
        assertEquals(2, checks)
    }

    @Test fun oneHugeGroupStaysLinear() {
        val rows = List(20_000) { song("s$it") }
        var checks = 0
        assertEquals(20_000, findDuplicates(rows) { checks++; true }.single().songs.size)
        assertEquals(20_000, checks)
    }

    @Test fun decisionsSurviveALostCopyButNotANewOne() {
        fun group(vararg ids: String) = DuplicateGroup(DuplicateReason.SAME_TAGS, ids.map { song(it) })
        val saved = IgnoredDuplicates().ignore(group("a", "b", "c"))
        assertTrue(group("a", "b") in saved)
        assertFalse(group("a", "b", "c", "d") in saved)
        assertFalse(group("a", "z") in saved)
        assertFalse(group("a", "b") in saved.restore(group("a", "b")))
        assertFalse(saved.sets.flatten().any { it == "a" })
    }

    @Test fun contentIsComparedOnlyForTheFilesThatWereRead() {
        val rows = listOf(song("a"), song("b"), song("c"))
        val group = DuplicateGroup(DuplicateReason.SAME_TAGS, rows)
        fun read(vararg sums: Pair<Int, String>) =
            sums.associate { (i, sum) -> rows[i].id to FileHash(rows[i].local, rows[i].revision, sum) }
        assertNull(group.compareContent(read(0 to "x")))
        assertEquals(ContentComparison.IDENTICAL, group.compareContent(read(0 to "x", 1 to "x", 2 to "x")))
        assertEquals(ContentComparison.PARTIAL, group.compareContent(read(0 to "x", 1 to "x")))
        assertEquals(ContentComparison.PARTIAL, group.compareContent(read(0 to "x", 1 to "x", 2 to "y")))
        assertEquals(ContentComparison.DIFFERENT, group.compareContent(read(0 to "x", 1 to "y")))
        val changed = group.copy(songs = rows.map { it.copy(revision = "new") })
        assertNull(changed.compareContent(read(0 to "x", 1 to "x", 2 to "x")))
    }
}
