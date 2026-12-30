package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TravelPlanTest {
    @Test
    fun plansFromTheCurrentQueuePositionAndKeepsRepeatedLocalOccurrences() {
        val a = song("a").copy(local = "file:///a.mp3")
        val b = song("b")
        val index = LibraryIndex(listOf(a, b))
        val catalog = TravelCatalog(index, emptyList(), emptyList(), protected = false)
        val queue = catalog.songs(TravelSelection(TravelKind.QUEUE), listOf("b", "a", "b", "a"), 1)
        val plan = planTravel(queue, index, emptyList(), false, Song::offline, Song::cloud)

        assertEquals(listOf(a, b, a, b), queue)
        assertEquals(listOf(a, a), plan.ready)
        assertEquals(1, plan.readyIndex(2, a.id))
        assertNull(plan.readyIndex(1, b.id))
        assertNull(plan.readyIndex(2, b.id))
        assertNull(plan.readyIndex(4, a.id))
        assertEquals(listOf(b), plan.withinBudget(100))
        assertEquals(listOf(TravelStatus.READY, TravelStatus.MISSING, TravelStatus.READY, TravelStatus.MISSING),
            plan.entries.map { it.status })
    }

    @Test
    fun resolvesNewImportedMatchesAndKeepsLocalPlaylistEdits() {
        val a = song("a")
        val b = song("b")
        val imported = ImportedPlaylist("imported", "Mesmo nome", listOf(entry(a), entry(b), entry(a)))
        val imports = listOf(imported)
        val local = TravelSelection(TravelKind.MIX, "Mesmo nome")
        val external = TravelSelection(TravelKind.IMPORTED, imported.id)
        val original = TravelCatalog(LibraryIndex(listOf(a)), listOf(Mix(local.id, listOf(a.id))), imports, false)
        val updated = TravelCatalog(LibraryIndex(listOf(a, b)), listOf(Mix(local.id, listOf(b.id, a.id, b.id))), imports, false)

        assertEquals(listOf(a, null, a), original.songs(external))
        assertEquals(listOf(a, b, a), updated.songs(external))
        assertEquals(listOf(b, a, b), updated.songs(local))
        assertEquals(listOf(local, external), updated.playlists().map { it.selection })
    }

    @Test
    fun protectedCatalogOmitsAnInaccessiblePlaylistAndUnresolvedSlots() {
        val allowed = song("a").copy(favorite = true)
        val blocked = song("b")
        val local = Mix("Bloqueada", listOf(blocked.id))
        val imported = ImportedPlaylist("imported", "Importada", listOf(entry(blocked), entry(allowed)))
        val catalog = TravelCatalog(LibraryIndex(listOf(allowed)), listOf(local), listOf(imported), true)

        assertEquals(listOf("Importada"), catalog.playlists().map { it.label })
        assertEquals(listOf(allowed), catalog.songs(TravelSelection(TravelKind.IMPORTED, imported.id)))
        assertEquals(listOf(allowed), catalog.songs(TravelSelection(TravelKind.FAVORITES)))
        assertTrue(catalog.songs(TravelSelection(TravelKind.MIX, local.name)).isEmpty())
    }

    @Test
    fun pendingAliasBlocksDuplicatesAndTerminalJobsRequireManualAction() {
        val a = song("a").copy(revision = "1".repeat(32))
        val alias = a.copy(id = "a-alias", remote = "alternative")
        val paused = song("paused")
        val failed = song("failed")
        val cancelled = song("cancelled")
        val denied = song("denied")
        val new = song("new")
        val songs = listOf(a, paused, failed, cancelled, denied, new)
        val index = LibraryIndex(songs + alias)
        val jobs = listOf(Transfer(alias.id), Transfer(paused.id, TRANSFER_PAUSED), Transfer(failed.id, "Falhou"),
            Transfer(cancelled.id, TRANSFER_CANCELED))

        fun plan(automatic: Boolean) = planTravel(songs, index, jobs, automatic, { false }, { it != denied })

        assertEquals(listOf(new), plan(true).withinBudget(100))
        assertEquals(listOf(paused, failed, cancelled, new), plan(false).withinBudget(100))
        assertEquals(TravelStatus.PENDING, plan(false).entries.first().status)
        assertEquals(TravelStatus.UNAVAILABLE, plan(false).entries.first { it.song == denied }.status)
    }

    @Test
    fun unknownSizesOrFreeSpaceNeedAnExplicitRequestAndCannotExceedAKnownFloor() {
        val large = song("large").copy(bytes = 20)
        val small = song("small").copy(bytes = 4)
        val unknown = song("unknown").copy(bytes = -1)
        val songs = listOf(large, small, unknown)
        val plan = planTravel(songs, LibraryIndex(songs), emptyList(), false, { false }, { true })

        val budget = storageBudget(14, 5, listOf(4))
        assertEquals(listOf(small), plan.withinBudget(budget))
        assertEquals(24L, plan.estimate(budget).knownBytes)
        assertEquals(1, plan.estimate(budget).unknownSizes)
        assertEquals(unknown, plan.unverifiedDownload(budget, 9))
        assertTrue(plan.withinBudget(null).isEmpty())
        assertEquals(large, plan.unverifiedDownload(null, null))
        assertEquals(small, plan.unverifiedDownload(null, 9))
        assertNull(plan.unverifiedDownload(0, 0))
    }

    private fun entry(song: Song) = ImportEntry(ImportTrack(song.title, song.artist, song.album, song.duration))

    private fun song(id: String) = Song(id, "drive:account:folder", "Faixa $id", "Ana", "Disco", "Pasta",
        "$id.mp3", "audio/mpeg", duration = 180_000, remote = id, bytes = 10)
}
