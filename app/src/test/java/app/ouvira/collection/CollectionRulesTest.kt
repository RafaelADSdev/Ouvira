package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class CollectionRulesTest {
    private fun song(id: String = "local-private-id", title: String = "Coração", duration: Long = 180_000) =
        Song(id = id, source = "private-source", title = title, artist = "Artista", album = "Álbum",
            folder = "private-folder", fileName = "original.mp3", mime = "audio/mpeg", duration = duration,
            local = "content://sintetico/faixa-mp3")

    @Test fun exportsOnlyTheChosenType() {
        val favorite = song().copy(favorite = true, count = 6, played = 1_787_000_000_000)
        val second = song("second", "Segunda")
        val index = LibraryIndex(listOf(favorite, second))
        val playlists = listOf(Mix("Ordem", listOf(second.id, favorite.id, second.id)))
        val playlist = CollectionPayload.from(CollectionKind.PLAYLISTS, index, playlists) as CollectionPayload.Playlists
        assertEquals(listOf("Segunda", "Coração", "Segunda"), playlist.references.map { it.title })
        assertEquals(listOf(CollectionTrack.from(favorite)), CollectionPayload.from(CollectionKind.FAVORITES, index).references)
        assertEquals(2, CollectionPayload.from(CollectionKind.LIBRARY, index).references.size)
        val history = CollectionPayload.from(CollectionKind.HISTORY, index) as CollectionPayload.History
        assertEquals(listOf(CollectionHistory(CollectionTrack.from(favorite), 6, favorite.played)), history.items)
    }

    @Test fun unavailablePlaylistExportDoesNotSilentlyDropReferences() {
        val hidden = song().copy(hidden = true)
        val trashed = song("trashed").copy(trashed = true)
        val index = LibraryIndex(listOf(hidden, trashed))
        for (id in listOf(hidden.id, trashed.id, "unknown")) {
            assertThrows(IllegalArgumentException::class.java) {
                CollectionPayload.from(CollectionKind.PLAYLISTS, index, listOf(Mix("Original", listOf(id))))
            }
        }
        assertTrue(CollectionPayload.from(CollectionKind.LIBRARY, index).references.isEmpty())
    }

    @Test fun matchesRequireUniqueTagsAndDurationEvidence() {
        val remote = CollectionTrack("Coracao", "artista", "album", 180_001)
        val original = song()
        val data = CollectionPayload.References(CollectionKind.LIBRARY, listOf(remote))
        val variation = song("live", duration = 201_000)
        assertEquals(mapOf(remote to original.id), matchCollection(data, LibraryIndex(listOf(original, variation))).ids)
        val duplicates = LibraryIndex(listOf(original, song("different").copy(artist = "ARTISTA")))
        assertEquals(setOf(remote), matchCollection(data, duplicates).ambiguous)
        val unknown = song("unknown", duration = 0)
        assertEquals(setOf(remote), matchCollection(data, LibraryIndex(listOf(original, unknown))).ambiguous)
        assertEquals(setOf(remote), matchCollection(data, LibraryIndex(listOf(variation, unknown))).missing)
        assertEquals(setOf(remote), matchCollection(data, LibraryIndex(listOf(original.copy(trashed = true)))).missing)
        val withoutTags = remote.copy(artist = "", album = "", durationMs = 0)
        val incomplete = original.copy(artist = "", album = "", duration = 0)
        assertEquals(setOf(withoutTags), matchCollection(data.copy(references = listOf(withoutTags)), LibraryIndex(listOf(incomplete))).missing)
    }

    @Test fun unresolvedTracksKeepAPlaylistPendingAndDurationsCannotCollapseTwoRecordings() {
        val local = song()
        val first = CollectionTrack.from(local)
        val other = first.copy(durationMs = first.durationMs + 1_000)
        val playlist = CollectionPlaylist("Pendente", listOf(first, other))
        val payload = CollectionPayload.Playlists(listOf(playlist))
        val index = LibraryIndex(listOf(local))
        val matches = matchCollection(payload, index)
        assertEquals(setOf(first, other), matches.ambiguous)
        assertNull(matches.playlist(playlist))
        val repeated = CollectionPlaylist("Repetições", listOf(first, first))
        assertEquals(listOf(local.id, local.id), matchCollection(payload.copy(items = listOf(repeated)), index).playlist(repeated))
    }

    @Test fun recoveryPreservesNameCollisionsAndRepeatedRecoveryDoesNotCopyAgain() {
        val original = mapOf("Viagem" to listOf("original"), "Viagem (da conta)" to listOf("edição"))
        val ids = listOf("recebido", "recebido")
        val copied = collectionPlaylistCopy("Viagem", ids, original)
        assertEquals(Mix("Viagem (da conta 2)", ids), copied)
        assertNull(collectionPlaylistCopy("Viagem", ids, original + (requireNotNull(copied).name to ids)))
        assertNull(collectionPlaylistCopy("Viagem", ids, mapOf("Viagem (da conta)" to ids)))
        assertEquals(listOf("original"), original["Viagem"])
    }

    @Test fun historyUsesMaximaAndWritesOnlyTheDeltaToTheOriginalTrack() {
        val original = song().copy(count = 3, played = 400L, favorite = true)
        val projection = original.copy(count = 7, played = 550L)
        val ref = CollectionTrack.from(original)
        val first = mergeCollectionHistory(CollectionHistory(ref, 10, 700L), projection, original)
        assertEquals(original.copy(count = 6, played = 700L), first)
        assertEquals(first, mergeCollectionHistory(CollectionHistory(ref, 10, 700L), projection.copy(count = 10, played = 700), first))
        assertEquals(original, mergeCollectionHistory(CollectionHistory(ref, 2, 500L), projection, original))
    }

    @Test fun commonPrivateIdentifiersAndOversizedDataAreRefused() {
        val track = CollectionTrack.from(song())
        for (text in listOf("user@host", "content://media/4", "host.invalid/track", "relative/music/a.flac",
            "C:/m/4.mp3", "10.0.0.1/track", "sb_publishable_test", "eyJabc.example.signature", syncId())) {
            assertThrows(IllegalArgumentException::class.java) { track.copy(title = text) }
            assertThrows(IllegalArgumentException::class.java) { CollectionPlaylist(text, emptyList()) }
        }
        assertThrows(IllegalArgumentException::class.java) { CollectionPlaylist("Grande", List(501) { track }) }
        assertThrows(IllegalArgumentException::class.java) { CollectionPayload.References(CollectionKind.LIBRARY, List(2501) { track }) }
    }

    @Test fun conflictResolutionRequiresANewOperationAndUsesTheObservedVersion() {
        val body = CollectionPayload.References(CollectionKind.FAVORITES, listOf(CollectionTrack.from(song())))
        val pending = CollectionPending(body, base = 1, conflictVersion = 4)
        val retry = pending.retryAgainstLatest()
        assertNotEquals(pending.op, retry.op)
        assertEquals(4L, retry.base)
        assertEquals(body, retry.body)
        assertNull(retry.conflictVersion)
        assertThrows(IllegalArgumentException::class.java) { CollectionPending(null, base = 0) }
    }
}
