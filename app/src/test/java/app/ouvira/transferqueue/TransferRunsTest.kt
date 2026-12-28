package app.ouvira

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TransferRunsTest {
    private val runs = TransferRuns()

    @Test fun stopWaitsForCleanupAndOnlyReachesTheRequestedItem() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var cleaned = false
        val result = async {
            runs.run("local", "a", { true }) {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(20) }
                    cleaned = true
                }
            }
        }
        started.await()
        assertNull(runs.cancel("local", setOf("b")))
        assertNull(runs.cancel("outro", setOf("a")))
        assertTrue(result.isActive)
        assertFalse(cleaned)
        runs.cancel("local", setOf("a", "b"))!!.join()
        assertTrue(cleaned)
        assertFalse(result.await())
        assertTrue(runs.idle)
    }

    @Test fun itemPausedBeforeItStartsIsNeverDownloaded() = runBlocking {
        var ran = false
        assertFalse(runs.run("local", "a", { false }) { ran = true })
        assertFalse(ran)
        assertTrue(runs.run("local", "b", { true }) { ran = true })
        assertTrue(ran)
    }

    @Test fun ioErrorCausedByAStopIsNotAFailure() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = async {
            runs.run("local", "a", { true }) {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } catch (_: CancellationException) {
                    throw IOException("fluxo fechado")
                }
            }
        }
        started.await()
        runs.cancel("local", setOf("a"))!!.join()
        assertFalse(result.await())
    }

    @Test fun realFailuresAndForeignCancellationsReachTheWorker() = runBlocking {
        suspend fun failure(error: Exception) =
            runCatching { runs.run("local", "a", { true }) { throw error } }.exceptionOrNull()
        assertTrue(failure(SecurityException()) is SecurityException)
        assertTrue(failure(CancellationException("provedor")) is IOException)
        assertTrue(runs.idle)
    }

    @Test fun stoppingTheWorkerStillCancelsIt() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val allowCleanup = CompletableDeferred<Unit>()
        val worker = async(SupervisorJob()) {
            runs.run("local", "a", { true }) {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleaning.complete(Unit)
                        allowCleanup.await()
                    }
                }
            }
        }
        started.await()
        worker.cancel()
        cleaning.await()
        try {
            assertFalse(runs.idle)
        } finally {
            allowCleanup.complete(Unit)
            worker.join()
        }
        assertTrue(worker.isCancelled)
        assertTrue(runs.idle)
    }

    @Test fun onlyGeneratedPartialsOfTheActiveProfileAreOurs() {
        val name = partialFileName("local")
        assertNotEquals(name, partialFileName("local"))
        assertTrue(isOwnPartial(name, "local"))
        assertFalse(isOwnPartial(name, "outro"))
        assertFalse(isOwnPartial(".ouvira-${shortId("local")}-123.part", "local"))
        assertFalse(isOwnPartial("$name.mp3", "local"))
        assertFalse(isOwnPartial(".ouvira-musica.part", "local"))
        assertFalse(isOwnPartial("a.mp3", "local"))
    }
}
