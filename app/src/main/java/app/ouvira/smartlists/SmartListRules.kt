package app.ouvira

internal const val SMART_LIST_NAME_LIMIT = 60
internal const val SMART_LIST_TEXT_LIMIT = 120
internal const val SMART_LIST_TRACK_LIMIT = 500
internal const val SMART_LIST_DURATION_LIMIT = 1440
private const val RECENT_DAYS = 30
private const val LITTLE_LISTENING_MS = 10 * 60_000L

internal enum class SmartListOrigin(val label: String) {
    ANY("Todas as origens"),
    DEVICE("Biblioteca local"),
    DRIVE("Google Drive")
}

internal enum class SmartListOrder(val label: String, val usesHistory: Boolean = false) {
    TITLE("Título"),
    ARTIST("Artista"),
    ADDED("Últimas adicionadas"),
    SHORTEST("Menor duração"),
    RECENT("Ouvidas mais recentemente", usesHistory = true),
    LEAST_PLAYED("Menor tempo de escuta", usesHistory = true)
}

internal data class SmartListRules(
    val artist: String = "",
    val album: String = "",
    val query: String = "",
    val favorites: Boolean = false,
    val offline: Boolean = false,
    val recent: Boolean = false,
    val littleListening: Boolean = false,
    val minMinutes: Int? = null,
    val maxMinutes: Int? = null,
    val origin: SmartListOrigin = SmartListOrigin.ANY,
    val order: SmartListOrder = SmartListOrder.TITLE,
    val limit: Int = 100
) {
    val usesHistory get() = recent || littleListening || order.usesHistory

    fun isValid(): Boolean =
        listOf(artist, album, query).all { it.length <= SMART_LIST_TEXT_LIMIT } &&
            limit in 1..SMART_LIST_TRACK_LIMIT &&
            (minMinutes == null || minMinutes in 1..SMART_LIST_DURATION_LIMIT) &&
            (maxMinutes == null || maxMinutes in 1..SMART_LIST_DURATION_LIMIT) &&
            (minMinutes == null || maxMinutes == null || minMinutes <= maxMinutes)
}

internal data class SmartList(val id: String, val name: String, val rules: SmartListRules)

internal data class SmartListListening(val lastDay: Long, val totalMs: Long)

internal fun smartListHistory(
    index: LibraryIndex,
    rows: List<Listening>,
    today: Long
): Map<String, SmartListListening> = buildMap {
    for (row in rows) {
        if (row.ms <= 0 || row.day > today) continue
        val canonicalId = index.byId[row.song]?.id ?: continue
        val previous = get(canonicalId)
        put(canonicalId, SmartListListening(
            maxOf(row.day, previous?.lastDay ?: row.day),
            row.ms + (previous?.totalMs ?: 0L)
        ))
    }
}

/** All rules are required. A null history means it is private or unavailable. */
internal fun evaluateSmartList(
    rules: SmartListRules,
    songs: List<Song>,
    today: Long,
    history: Map<String, SmartListListening>? = null,
    permitted: (Song) -> Boolean,
    local: (Song) -> Boolean
): List<Song> {
    if (!rules.isValid() || (rules.usesHistory && history == null)) return emptyList()
    val listening = if (rules.usesHistory) history.orEmpty() else emptyMap()
    val artist = rules.artist.trim().folded()
    val album = rules.album.trim().folded()
    val query = rules.query.trim().folded()
    val lastDays = (today - RECENT_DAYS + 1)..today
    val minimum = rules.minMinutes?.times(60_000L)
    val maximum = rules.maxMinutes?.times(60_000L)
    val order: Comparator<Song> = when (rules.order) {
        SmartListOrder.TITLE -> compareBy<Song> { it.title.folded() }
        SmartListOrder.ARTIST -> compareBy { it.artist.folded() }
        SmartListOrder.ADDED -> compareByDescending { it.added }
        SmartListOrder.SHORTEST -> compareBy { it.duration.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
        SmartListOrder.RECENT -> compareByDescending { listening[it.id]?.lastDay ?: Long.MIN_VALUE }
        SmartListOrder.LEAST_PLAYED -> compareBy { listening[it.id]?.totalMs ?: 0L }
    }
    return songs.asSequence()
        .filter { !it.hidden && !it.trashed && permitted(it) }
        .filter {
            artist in it.artist.folded() && album in it.album.folded() && query in it.searchText &&
                (!rules.favorites || it.favorite) &&
                (rules.origin == SmartListOrigin.ANY || (rules.origin == SmartListOrigin.DRIVE) == it.cloud)
        }
        .filter {
            (minimum == null || it.duration >= minimum) &&
                (maximum == null || it.duration in 1..maximum) &&
                (!rules.recent || listening[it.id]?.lastDay?.let(lastDays::contains) == true) &&
                (!rules.littleListening || (listening[it.id]?.totalMs ?: 0L) < LITTLE_LISTENING_MS)
        }
        .distinctBy { it.id }
        .sortedWith(order.thenBy { it.title.folded() }.thenBy { it.id })
        .filter { !rules.offline || local(it) }
        .take(rules.limit)
        .toList()
}

internal fun smartListCopyName(name: String, occupied: Collection<String>): String {
    val used = occupied.mapTo(HashSet()) { it.trim().folded() }
    return generateSequence(1) { it + 1 }.map { number ->
        if (number == 1) name else "$name ($number)"
    }.first { it.folded() !in used }
}
