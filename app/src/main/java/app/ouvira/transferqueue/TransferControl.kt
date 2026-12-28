package app.ouvira

import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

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
        supervisorScope {
            val job = async(start = CoroutineStart.LAZY) { block() }
            val run = Run(profile, id, job)
            // Publish before checking the row. A control writes the row before looking here,
            // therefore at least one side always notices the other.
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
            } finally {
                current = null
            }
        }

    /** A blocked network read ends by its own timeout, so the wait is limited. */
    suspend fun stop(profile: String, ids: Set<String>) {
        val run = current ?: return
        if (run.profile != profile || run.id !in ids) return
        run.stopped = true
        run.job.cancel()
        withTimeoutOrNull(3000) { run.job.join() }
    }
}

internal val transferRuns = TransferRuns()
private val controls = Mutex()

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
        controls.withLock {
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
            if (changed.isNotEmpty()) {
                // With nothing in flight, replacing also discards an old retry delay.
                if (starts) transfers(options.wifi, replace = transferRuns.idle)
                else transferRuns.stop(profileId, changed)
            }
            changed.size
        }
    }
}

private val partialName = Regex("""\.ouvira-([0-9a-f-]{36})-\d+\.part""")
internal fun partialFileName(id: String) = ".ouvira-${shortId(id)}-${System.nanoTime().and(Long.MAX_VALUE)}.part"

/** [owners] holds the short ids of this profile's own rows. Anything else is never ours to delete. */
internal fun isOwnPartial(name: String, owners: Set<String>) =
    partialName.matchEntire(name)?.let { it.groupValues[1] in owners } == true
