package app.ouvira

internal enum class TravelKind { QUEUE, FAVORITES, MIX, IMPORTED }

internal data class TravelSelection(val kind: TravelKind, val id: String = "") {
    val isPlaylist get() = kind == TravelKind.MIX || kind == TravelKind.IMPORTED
}

internal data class TravelPlaylist(val selection: TravelSelection, val label: String)

internal class TravelCatalog(
    private val index: LibraryIndex,
    mixes: List<Mix>,
    imports: List<ImportedPlaylist>,
    private val protected: Boolean
) {
    private val local = mixes.associateBy { it.name }
    private val imported = imports.associateBy { it.id }
    private val matcher by lazy { ImportMatcher(index) }

    fun playlists(): List<TravelPlaylist> {
        val choices = local.keys.map { TravelPlaylist(TravelSelection(TravelKind.MIX, it), it) } +
            imported.values.map { TravelPlaylist(TravelSelection(TravelKind.IMPORTED, it.id), it.name) }
        return if (protected) choices.filter { songs(it.selection).any { song -> song != null } } else choices
    }

    fun songs(selection: TravelSelection, queue: List<String> = emptyList(), current: Int = 0): List<Song?> =
        when (selection.kind) {
            TravelKind.QUEUE -> storageQueueOrder(queue, current).mapNotNull(index.byId::get)
            TravelKind.FAVORITES -> index.songs.filter { it.favorite }
            TravelKind.MIX -> local[selection.id]?.ids.orEmpty().mapNotNull(index.byId::get)
            TravelKind.IMPORTED -> {
                val matches = imported[selection.id]?.entries.orEmpty().map { matcher.match(it).song }
                if (protected) matches.filterNotNull() else matches
            }
        }
}

internal enum class TravelStatus { READY, MISSING, PENDING, UNAVAILABLE }

internal data class TravelEntry(val song: Song?, val status: TravelStatus)

internal data class TravelPlan(val entries: List<TravelEntry>, val candidates: List<Song>) {
    val ready get() = entries.filter { it.status == TravelStatus.READY }.mapNotNull { it.song }

    // The offline queue skips non-ready rows, but keeps repeated occurrences of the same song.
    fun readyIndex(position: Int, expectedId: String?): Int? {
        val entry = entries.getOrNull(position) ?: return null
        if (entry.status != TravelStatus.READY || expectedId == null || entry.song?.id != expectedId) return null
        return entries.subList(0, position).count { it.status == TravelStatus.READY }
    }

    fun estimate(budget: Long?): StorageEstimate {
        val tracks = candidates.associate { it.id to StorageTrack(it.id, StorageTrackState.DOWNLOAD, it.bytes) }
        return estimateStorage(candidates.map { it.id }, tracks, budget)
    }

    fun withinBudget(budget: Long?): List<Song> {
        val selected = estimate(budget).selected.mapTo(HashSet()) { it.id }
        return candidates.filter { it.id in selected }
    }
}

internal fun planTravel(
    songs: List<Song?>,
    index: LibraryIndex,
    transfers: List<Transfer>,
    automatic: Boolean,
    playable: (Song) -> Boolean,
    downloadable: (Song) -> Boolean
): TravelPlan {
    val byRecording = transfers.groupBy { index.byId[it.id]?.id ?: it.id }
    val entries = HashMap<String, TravelEntry>()
    val candidates = LinkedHashMap<String, Song>()
    val occurrences = songs.map { song ->
        if (song == null) TravelEntry(null, TravelStatus.UNAVAILABLE)
        else entries.getOrPut(song.id) {
            val jobs = byRecording[song.id].orEmpty()
            val status = when {
                playable(song) -> TravelStatus.READY
                jobs.any { !it.paused && it.error.isBlank() } -> TravelStatus.PENDING
                !downloadable(song) -> TravelStatus.UNAVAILABLE
                else -> TravelStatus.MISSING
            }
            // Paused and failed rows require a manual request. The queue also enforces
            // this rule atomically in case a transfer changes after planning.
            if (status == TravelStatus.MISSING && (!automatic || jobs.isEmpty())) candidates[song.id] = song
            TravelEntry(song, status)
        }
    }
    return TravelPlan(occurrences, candidates.values.toList())
}

internal fun TravelPlan.unverifiedDownload(budget: Long?, knownSpaceAfterReserve: Long?): Song? {
    if (knownSpaceAfterReserve == 0L || budget == 0L) return null
    if (budget == null) {
        return candidates.firstOrNull { it.bytes <= 0 || knownSpaceAfterReserve == null || it.bytes <= knownSpaceAfterReserve }
    }
    return candidates.firstOrNull { it.bytes <= 0 }
}
