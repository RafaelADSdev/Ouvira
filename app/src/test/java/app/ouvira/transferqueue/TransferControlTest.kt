package app.ouvira

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransferControlTest {
    private val app get() = ApplicationProvider.getApplicationContext<Ouvira>()
    private val profile get() = app.profiles.active.id

    private fun track(id: String) = Song(id, "folder", "Faixa $id", "Artista", "Álbum", "Pasta", "$id.mp3",
        "audio/mpeg", remote = "drive-$id", revision = "v1", bytes = 10)

    // DataStore outlives each Robolectric application, and change() resumes on the main looper.
    private fun target(value: String) {
        val job = app.change { it.copy(target = value) }
        val limit = System.currentTimeMillis() + 10000
        while (!job.isCompleted && System.currentTimeMillis() < limit) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(job.isCompleted)
    }

    @Before fun prepare() {
        // Holding the profile lock keeps any scheduled worker from consuming the rows.
        assertTrue(app.profiles.work.tryLock())
        target("content://test/tree/musicas")
        runBlocking(Dispatchers.IO) {
            app.db.clearAllTables()
            listOf("a", "b", "c", "d").forEach { app.dao.save(track(it)) }
        }
    }

    @After fun reset() {
        runBlocking(Dispatchers.IO) { app.db.clearAllTables() }
        target("")
    }

    private suspend fun states() = app.dao.allJobs().associate { it.id to it.error }
    private suspend fun seed() = app.dao.enqueue(listOf(Transfer("a", created = 1), Transfer("b", "Sem acesso", 2),
        Transfer("c", TRANSFER_PAUSED, 3), Transfer("d", TRANSFER_CANCELED, 4)))

    @Test fun commandsChangeOnlyTheRowsTheyApplyTo() = runBlocking(Dispatchers.IO) {
        val all = setOf("a", "b", "c", "d", "desconhecida")
        seed()
        assertEquals(1, app.controlTransfers(profile, all, TransferCommand.PAUSE))
        assertEquals(mapOf("a" to TRANSFER_PAUSED, "b" to "Sem acesso", "c" to TRANSFER_PAUSED,
            "d" to TRANSFER_CANCELED), states())
        assertEquals(1, app.controlTransfers(profile, all, TransferCommand.RETRY))
        assertEquals("", states()["b"])
        assertEquals(TRANSFER_PAUSED, states()["a"])
        assertEquals(1, app.controlTransfers(profile, setOf("c"), TransferCommand.RESUME))
        assertEquals("", states()["c"])
        assertEquals(3, app.controlTransfers(profile, all, TransferCommand.CANCEL))
        assertEquals(0, app.controlTransfers(profile, all, TransferCommand.CANCEL))
        assertTrue(app.dao.transfers().first().isEmpty())
        assertNull(app.dao.next())
    }

    @Test fun otherProfilesAndMissingDestinationChangeNothing() {
        runBlocking(Dispatchers.IO) {
            seed()
            assertEquals(0, app.controlTransfers("outro", setOf("a"), TransferCommand.CANCEL))
            assertEquals(0, app.controlTransfers(profile, emptySet(), TransferCommand.CANCEL))
        }
        target("")
        runBlocking(Dispatchers.IO) {
            assertEquals(0, app.controlTransfers(profile, setOf("c"), TransferCommand.RESUME))
            assertEquals(TRANSFER_PAUSED, states()["c"])
            assertEquals(1, app.controlTransfers(profile, setOf("a"), TransferCommand.PAUSE))
        }
    }

    @Test fun automaticQueueRespectsEveryPreviousDecision() = runBlocking(Dispatchers.IO) {
        val songs = listOf("a", "b", "c", "d").map(::track)
        seed()
        val before = app.dao.allJobs()
        repeat(3) { assertEquals(0, app.queue(songs, manual = false)) }
        assertEquals(before, app.dao.allJobs())
        // An explicit request restarts what had stopped and keeps the pending row in place.
        assertEquals(3, app.queue(songs, manual = true))
        assertEquals(setOf(""), states().values.toSet())
        assertEquals("a", app.dao.next()!!.id)
    }

    @Test fun automaticQueueAddsNewSongsOnce() = runBlocking(Dispatchers.IO) {
        val songs = listOf(track("a"), track("b"))
        assertEquals(2, app.queue(songs))
        assertEquals(0, app.queue(songs))
        assertEquals(2, app.dao.transfers().first().size)
    }

    @Test fun manualRequeueCanFollowCancelWhileTheOldAttemptCleansUp() = runBlocking(Dispatchers.IO) {
        app.dao.enqueue(listOf(Transfer("a")))
        val started = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val old = async {
            transferRuns.run(profile, "a", { app.dao.requested("a") != 0 }) {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleaning.complete(Unit)
                        finishCleanup.await()
                    }
                }
            }
        }
        val cancel = async {
            started.await()
            app.controlTransfers(profile, setOf("a"), TransferCommand.CANCEL)
        }
        try {
            withTimeout(5000) { cleaning.await() }
            assertEquals(TRANSFER_CANCELED, states()["a"])
            assertEquals(1, app.queue(listOf(track("a")), manual = true))
            assertFalse(transferRuns.idle)
        } finally {
            finishCleanup.complete(Unit)
        }
        assertEquals(1, cancel.await())
        assertFalse(old.await())
        assertEquals("", states()["a"])
    }

    @Test fun batchesLargerThanTheSqliteVariableLimit() = runBlocking(Dispatchers.IO) {
        val ids = (1..2000).map { "lote-$it" }
        app.dao.enqueue(ids.map { Transfer(it) })
        assertEquals(2000, app.controlTransfers(profile, ids.toSet(), TransferCommand.PAUSE))
        assertTrue(app.dao.transfers().first().all { it.paused })
    }

    @Test fun stoppedOrChangedDownloadIsNotCommitted() = runBlocking(Dispatchers.IO) {
        val dao = app.dao
        val copy = "content://test/copia"
        for (state in listOf(TRANSFER_PAUSED, TRANSFER_CANCELED)) {
            dao.enqueue(listOf(Transfer("a", state)))
            assertNull(dao.commitDownload("a", copy, "v1", 42) { true })
            // A late error from the stopped attempt must not hide the user's choice.
            dao.failed("a", "Erro tardio")
            dao.discardJob("a")
            assertEquals(state, states()["a"])
        }
        dao.enqueue(listOf(Transfer("a")))
        assertNull(dao.commitDownload("a", copy, "v0", 42) { true })
        assertNull(dao.commitDownload("a", copy, "v1", 42) { false })
        assertFalse(dao.find("a")!!.offline)
        assertEquals(copy, dao.commitDownload("a", copy, "v1", 42) { true }!!.local)
        assertTrue(dao.find("a")!!.fresh)
        assertTrue(states().isEmpty())
        assertEquals(0, app.controlTransfers(profile, setOf("a"), TransferCommand.CANCEL))
    }

    @Test fun pausedRowIsNotReportedAsAFailure() {
        assertTrue(Transfer("a", TRANSFER_PAUSED).paused)
        assertFalse(Transfer("a", TRANSFER_PAUSED).failed)
        assertFalse(Transfer("a").paused)
        assertTrue(Transfer("a", "Sem acesso").failed)
        // Older consumers treat a blank error as an active download.
        assertTrue(TRANSFER_PAUSED.isNotBlank())
    }
}
