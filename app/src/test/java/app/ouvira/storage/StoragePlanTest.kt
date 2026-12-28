package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoragePlanTest {
    @Test
    fun preservesQueuePriorityAndFillsSpaceWithSmallerEligibleTracks() {
        val tracks = listOf(
            StorageTrack("current", StorageTrackState.DOWNLOAD, 6),
            StorageTrack("too-large", StorageTrackState.DOWNLOAD, 5),
            StorageTrack("played", StorageTrackState.LOCAL, 5),
            StorageTrack("favorite", StorageTrackState.DOWNLOAD, 3)
        ).associateBy { it.id }
        val queue = storageQueueOrder(listOf("played", "current", "too-large", "current"), 1)
        val ids = StorageSelection.BOTH.ids(queue, listOf("favorite", "current"))

        val estimate = estimateStorage(ids, tracks, storageBudget(14, 3, listOf(2)))

        assertEquals(listOf("current", "favorite"), estimate.selected.map { it.id })
        assertEquals(9L, estimate.selectedBytes)
        assertEquals(14L, estimate.knownBytes)
        assertEquals(1, estimate.outsideBudget)
        assertEquals(4, estimate.tracks)
    }

    @Test
    fun excludesEveryUnavailableOrUnauthorisedTrackAndUnknownSizes() {
        val tracks = listOf(
            StorageTrack("local", StorageTrackState.LOCAL, 5),
            StorageTrack("pending", StorageTrackState.PENDING, 5),
            StorageTrack("blocked", StorageTrackState.BLOCKED, 2),
            StorageTrack("revoked", StorageTrackState.RECONNECT, 9),
            StorageTrack("provider", StorageTrackState.PROVIDER, 2),
            StorageTrack("unknown", StorageTrackState.DOWNLOAD, -1)
        ).associateBy { it.id }

        val estimate = estimateStorage(tracks.keys.toList(), tracks, 100)

        assertTrue(estimate.selected.isEmpty())
        assertEquals(0L, estimate.knownBytes)
        assertEquals(1, estimate.local)
        assertEquals(1, estimate.pending)
        assertEquals(1, estimate.blocked)
        assertEquals(1, estimate.reconnect)
        assertEquals(1, estimate.provider)
        assertEquals(1, estimate.unknownSizes)
    }

    @Test
    fun preservesEstimatesWhenTheBudgetCannotBeVerified() {
        val track = StorageTrack("track", StorageTrackState.DOWNLOAD, 8)
        val estimate = estimateStorage(listOf(track.id), mapOf(track.id to track), null)

        assertNull(storageBudget(null, 0, emptyList()))
        assertNull(storageBudget(30, 0, listOf(-1)))
        assertEquals(8L, estimate.knownBytes)
        assertTrue(estimate.selected.isEmpty())
        assertEquals(0, estimate.outsideBudget)
    }

    @Test
    fun handlesExpectedByteLimitsWithoutOverflowOrNegativeCapacity() {
        val first = StorageTrack("large", StorageTrackState.DOWNLOAD, Long.MAX_VALUE)
        val second = StorageTrack("small", StorageTrackState.DOWNLOAD, 3)
        val estimate = estimateStorage(listOf(first.id, second.id), mapOf(first.id to first, second.id to second), Long.MAX_VALUE)

        assertEquals(0L, storageBudget(10, 20, emptyList()))
        assertEquals(0L, storageBudget(10, 0, listOf(Long.MAX_VALUE, Long.MAX_VALUE)))
        assertEquals(Long.MAX_VALUE, estimate.knownBytes)
        assertEquals(listOf(first), estimate.selected)
    }
}
