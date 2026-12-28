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
        runs.stop("local", setOf("b"))
        runs.stop("outro", setOf("a"))
        assertTrue(result.isActive)
        assertFalse(cleaned)
        runs.stop("local", setOf("a", "b"))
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
        runs.stop("local", setOf("a"))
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
        val worker = async(SupervisorJob()) {
            runs.run("local", "a", { true }) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        worker.cancelAndJoin()
        assertTrue(worker.isCancelled)
        assertTrue(runs.idle)
    }

    @Test fun onlyGeneratedPartialsOfKnownRowsAreOurs() {
        val name = partialFileName("a")
        val owners = setOf(shortId("a"))
        assertTrue(isOwnPartial(name, owners))
        assertFalse(isOwnPartial(name, setOf(shortId("b"))))
        assertFalse(isOwnPartial("$name.mp3", owners))
        assertFalse(isOwnPartial(".ouvira-musica.part", owners))
        assertFalse(isOwnPartial("a.mp3", owners))
    }
}
