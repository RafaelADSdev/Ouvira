package app.ouvira

import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

internal enum class TransferCommand { PAUSE, RESUME, RETRY, CANCEL }

// The v3 schema has no state column, so two reserved values live in Transfer.error.
// They are persisted: changing either one requires converting existing rows.
// The pause marker is readable because older screens print the error as is.
internal const val TRANSFER_PAUSED = "Pausado. Ao retomar, o download recomeça do início."
// Kept as a row so automatic rules do not bring the download back. Hidden by LibraryDao.transfers().
internal const val TRANSFER_CANCELED = "#canceled"

internal val Transfer.paused: Boolean get() = error == TRANSFER_PAUSED
internal val Transfer.canceled: Boolean get() = error == TRANSFER_CANCELED
internal val Transfer.failed: Boolean get() = error.isNotEmpty() && !paused && !canceled

/** Tracks the only file being downloaded, so a control can stop it and wait for its cleanup. */
internal class TransferRuns {
    private class Run(val profile: String, val id: String, val job: Job) {
        @Volatile var stopped = false
    }
    @Volatile private var current: Run? = null
    val idle: Boolean get() = current == null

    /** Returns false when a control stopped the item. Stopping the caller still throws. */
    suspend fun run(profile: String, id: String, requested: suspend () -> Boolean, block: suspend () -> Unit): Boolean =
        try {
            supervisorScope {
                val job = async(start = CoroutineStart.LAZY) { block() }
                val run = Run(profile, id, job)
                // Publish before reading the row so either the read or cancel sees the change.
                current = run
                try {
                    if (requested()) {
                        job.await()
                        true
                    } else {
                        job.cancel()
                        false
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    when {
                        // A cancelled read may surface as an I/O error. It is still a stop.
                        run.stopped -> false
                        // A provider can also report its own failure as a cancellation.
                        e is CancellationException -> throw IOException("Download interrompido.", e)
                        else -> throw e
                    }
                }
            }
        } finally {
            // await() may throw before the child clears its temporary document.
            current = null
        }

    /** Mark the attempt stopped before another command can make its row pending again. */
    fun cancel(profile: String, ids: Set<String>): Job? {
        val run = current ?: return null
        if (run.profile != profile || run.id !in ids) return null
        run.stopped = true
        run.job.cancel()
        return run.job
    }
}

internal val transferRuns = TransferRuns()
internal val transferChanges = Mutex()

/**
 * Applies [command] to the rows it makes sense for and returns how many changed.
 * Only the active profile can be controlled. Paused and failed items restart from zero.
 */
internal suspend fun Ouvira.controlTransfers(profileId: String, ids: Set<String>, command: TransferCommand): Int {
    val owner = profiles.active
    if (ids.isEmpty() || owner.id != profileId) return 0
    val starts = command == TransferCommand.RESUME || command == TransferCommand.RETRY
    val options = readOptionsFor(profileId)
    if (starts && options.target.isBlank()) {
        notices.emit("Escolha uma pasta de destino em Downloads.")
        return 0
    }
    // Once the rows change, finish stopping or scheduling even if the screen closes.
    return withContext(Dispatchers.IO + NonCancellable) {
        val (changed, stopping) = transferChanges.withLock {
            if (profiles.active !== owner) return@withContext 0
            val dao = owner.db.dao()
            val changed = owner.db.withTransaction {
                val rows = dao.allJobs().filter { it.id in ids }
                val eligible = when (command) {
                    TransferCommand.PAUSE -> rows.filter { it.error.isEmpty() }
                    TransferCommand.RESUME -> rows.filter { it.paused }
                    TransferCommand.RETRY -> rows.filter { it.failed }
                    TransferCommand.CANCEL -> rows.filter { !it.canceled }
                }.filter { row -> !starts || dao.find(row.id)?.let { permits(it, true) } != false }
                val state = when (command) {
                    TransferCommand.PAUSE -> TRANSFER_PAUSED
                    TransferCommand.CANCEL -> TRANSFER_CANCELED
                    else -> ""
                }
                eligible.map { it.id }.chunked(900).forEach { dao.markJobs(it, state) }
                eligible.mapTo(HashSet()) { it.id }
            }
            val stopping = if (changed.isEmpty()) null else if (starts) {
                // With nothing in flight, replacing also discards an old retry delay.
                startProfileTransfers(profileId, options.wifi, replace = transferRuns.idle)
                null
            } else {
                transferRuns.cancel(profileId, changed)
            }
            changed.size to stopping
        }
        // A provider read can remain blocked until its own timeout.
        if (stopping != null) withTimeoutOrNull(3000) { stopping.join() }
        changed
    }
}

private val partialName = Regex("""\.ouvira-download-([0-9a-f-]{36})-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\.part""")
internal fun partialFileName(profileId: String) = ".ouvira-download-${shortId(profileId)}-${UUID.randomUUID()}.part"

// Legacy names did not identify a profile, so they cannot be attributed in shared folders.
internal fun isOwnPartial(name: String, profileId: String) =
    partialName.matchEntire(name)?.let { it.groupValues[1] == shortId(profileId) } == true
