package app.ouvira

internal enum class StorageTrackState {
    LOCAL, PENDING, BLOCKED, RECONNECT, PROVIDER, DOWNLOAD
}

internal data class StorageTrack(val id: String, val state: StorageTrackState, val bytes: Long)

internal data class StorageEstimate(
    val tracks: Int,
    val local: Int,
    val pending: Int,
    val blocked: Int,
    val reconnect: Int,
    val provider: Int,
    val knownBytes: Long,
    val unknownSizes: Int,
    val selected: List<StorageTrack>,
    val selectedBytes: Long,
    val outsideBudget: Int
)

private fun Long.plusBytes(bytes: Long) =
    if (bytes > Long.MAX_VALUE - this) Long.MAX_VALUE else this + bytes

internal fun storageBudget(freeBytes: Long?, reserveBytes: Long, pendingSizes: List<Long>): Long? {
    if (freeBytes == null || pendingSizes.any { it <= 0 }) return null
    return pendingSizes.fold((freeBytes - reserveBytes).coerceAtLeast(0)) { left, size ->
        (left - size).coerceAtLeast(0)
    }
}

internal fun estimateStorage(ids: List<String>, tracks: Map<String, StorageTrack>, budget: Long?): StorageEstimate {
    val ordered = ids.distinct().mapNotNull(tracks::get)
    val downloads = ordered.filter { it.state == StorageTrackState.DOWNLOAD }
    val known = downloads.filter { it.bytes > 0 }
    var left = budget ?: 0L
    val selected = if (budget == null) emptyList() else known.filter { track ->
        if (track.bytes > left) false else {
            left -= track.bytes
            true
        }
    }
    return StorageEstimate(
        tracks = ordered.size,
        local = ordered.count { it.state == StorageTrackState.LOCAL },
        pending = ordered.count { it.state == StorageTrackState.PENDING },
        blocked = ordered.count { it.state == StorageTrackState.BLOCKED },
        reconnect = ordered.count { it.state == StorageTrackState.RECONNECT },
        provider = ordered.count { it.state == StorageTrackState.PROVIDER },
        knownBytes = known.fold(0L) { sum, track -> sum.plusBytes(track.bytes) },
        unknownSizes = downloads.size - known.size,
        selected = selected,
        selectedBytes = (budget ?: 0L) - left,
        outsideBudget = if (budget == null) 0 else known.size - selected.size
    )
}

internal enum class StorageSelection(val label: String) {
    BOTH("Fila e favoritas"), QUEUE("Fila"), FAVORITES("Favoritas");

    fun ids(queue: List<String>, favorites: List<String>) = when (this) {
        BOTH -> queue + favorites
        QUEUE -> queue
        FAVORITES -> favorites
    }
}

internal fun storageQueueOrder(queue: List<String>, current: Int) =
    if (current in queue.indices) queue.drop(current) + queue.take(current) else queue
