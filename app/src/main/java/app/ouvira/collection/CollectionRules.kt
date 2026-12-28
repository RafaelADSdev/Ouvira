package app.ouvira

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal enum class CollectionKind(val wire: String, val label: String, val details: String) {
    PLAYLISTS("playlists", "Playlists", "Nomes e ordem das faixas."),
    FAVORITES("favorites", "Favoritos", "Faixas marcadas como favoritas."),
    HISTORY("history", "Histórico recente", "Última reprodução e total de reproduções por faixa."),
    LIBRARY("library", "Referências da biblioteca", "Metadados para localizar as músicas na biblioteca deste aparelho.");
}

private const val MAX_TRACKS = 2500
private const val MAX_PLAYLISTS = 100
private const val MAX_PLAYLIST_TRACKS = 500
private const val MAX_PLAYED_AT = 253_402_300_799_999L
private const val MAX_DURATION = 604_800_000L
internal const val COLLECTION_SEND_BYTES = 950_000

private val privateCollectionText = listOf(
    """\b(?:[a-z0-9-]+\.)+[a-z]{2,63}(?:[/?#]|$)""",
    """\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?:[/:]|$)""",
    """(?:^|\s)[^/\s]+/[^/\s]+/\S""",
    """/[^/\\]*\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc|m3u8?)\s*$""",
    """\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b""",
    """\b(?:sb_publishable_|eyj[a-z0-9_-]+\.[a-z0-9_-]+\.)""",
    """\b(?:access_token|refresh_token|id_token|api_key)[=:]"""
).map { Regex(it, RegexOption.IGNORE_CASE) }

private val collectionTrackOrder = compareBy<Song>(
    { it.title }, { it.artist }, { it.album }, { it.duration }
)

private fun collectionText(value: String, limit: Int, blank: Boolean = false) {
    safeLabel(value, limit, blank)
    require(privateCollectionText.none { it.containsMatchIn(value) })
}

internal data class CollectionTrack(val title: String, val artist: String, val album: String, val durationMs: Long) {
    init {
        collectionText(title, 200)
        collectionText(artist, 200, blank = true)
        collectionText(album, 200, blank = true)
        require(durationMs in 0..MAX_DURATION)
    }

    fun json() = JSONObject().put("title", title).put("artist", artist).put("album", album).put("durationMs", durationMs)

    companion object {
        fun from(song: Song) = CollectionTrack(song.title, song.artist, song.album, song.duration)

        fun parse(row: JSONObject): CollectionTrack {
            row.collectionKeys("title", "artist", "album", "durationMs")
            return CollectionTrack(row.get("title") as String, row.get("artist") as String,
                row.get("album") as String, row.number("durationMs", 0, MAX_DURATION))
        }
    }
}

internal data class CollectionPlaylist(val name: String, val tracks: List<CollectionTrack>) {
    init {
        collectionText(name, 80)
        require(tracks.size <= MAX_PLAYLIST_TRACKS)
    }

    fun json() = JSONObject().put("name", name).put("tracks", tracks.collectionJson { it.json() })
}

internal data class CollectionHistory(val track: CollectionTrack, val plays: Int, val playedAt: Long) {
    init { require(plays >= 0 && playedAt in 1..MAX_PLAYED_AT) }

    fun json() = JSONObject().put("track", track.json()).put("plays", plays).put("playedAt", playedAt)
}

internal sealed interface CollectionPayload {
    val kind: CollectionKind
    val references: List<CollectionTrack>
    fun json(): JSONObject

    data class Playlists(val items: List<CollectionPlaylist>) : CollectionPayload {
        init {
            require(items.size <= MAX_PLAYLISTS && items.map { it.name }.toSet().size == items.size)
            require(items.sumOf { it.tracks.size } <= MAX_TRACKS)
        }
        override val kind = CollectionKind.PLAYLISTS
        override val references get() = items.flatMap { it.tracks }
        override fun json() = JSONObject().put("items", items.collectionJson { it.json() })
    }

    data class References(override val kind: CollectionKind, override val references: List<CollectionTrack>) : CollectionPayload {
        init {
            require(kind == CollectionKind.LIBRARY || kind == CollectionKind.FAVORITES)
            require(references.size <= MAX_TRACKS)
        }
        override fun json() = JSONObject().put("items", references.collectionJson { it.json() })
    }

    data class History(val items: List<CollectionHistory>) : CollectionPayload {
        init { require(items.size <= MAX_TRACKS) }
        override val kind = CollectionKind.HISTORY
        override val references get() = items.map { it.track }
        override fun json() = JSONObject().put("items", items.collectionJson { it.json() })
    }

    companion object {
        fun from(kind: CollectionKind, index: LibraryIndex, playlists: List<Mix> = emptyList()): CollectionPayload {
            val songs = index.songs.filterNot { it.trashed || it.hidden }
            return when (kind) {
                CollectionKind.PLAYLISTS -> Playlists(playlists.map { mix ->
                    CollectionPlaylist(mix.name, mix.ids.map { id ->
                        CollectionTrack.from(requireNotNull(index.byId[id]).also { require(!it.trashed && !it.hidden) })
                    })
                })
                CollectionKind.FAVORITES -> References(kind, songs.filter { it.favorite }.sortedWith(collectionTrackOrder).map(CollectionTrack::from))
                CollectionKind.LIBRARY -> References(kind, songs.sortedWith(collectionTrackOrder).map(CollectionTrack::from))
                CollectionKind.HISTORY -> History(songs.filter { it.played > 0 }
                    .sortedWith(collectionTrackOrder.thenBy { it.played }.thenBy { it.count })
                    .map { CollectionHistory(CollectionTrack.from(it), it.count, it.played) })
            }
        }

        fun parse(kind: CollectionKind, body: JSONObject): CollectionPayload {
            body.collectionKeys("items")
            val rows = body.getJSONArray("items")
            return when (kind) {
                CollectionKind.PLAYLISTS -> Playlists(rows.collectionList(MAX_PLAYLISTS) { row ->
                    row.collectionKeys("name", "tracks")
                    CollectionPlaylist(row.get("name") as String,
                        row.getJSONArray("tracks").collectionList(MAX_PLAYLIST_TRACKS, CollectionTrack::parse))
                })
                CollectionKind.HISTORY -> History(rows.collectionList(MAX_TRACKS) { row ->
                    row.collectionKeys("track", "plays", "playedAt")
                    CollectionHistory(CollectionTrack.parse(row.getJSONObject("track")),
                        row.number("plays", 0, Int.MAX_VALUE.toLong()).toInt(), row.number("playedAt", 1, MAX_PLAYED_AT))
                })
                CollectionKind.FAVORITES, CollectionKind.LIBRARY -> References(kind, rows.collectionList(MAX_TRACKS, CollectionTrack::parse))
            }
        }
    }
}

private fun <T> List<T>.collectionJson(encode: (T) -> JSONObject) = JSONArray().apply {
    for (item in this@collectionJson) put(encode(item))
}

private fun <T> JSONArray.collectionList(limit: Int, decode: (JSONObject) -> T): List<T> {
    require(length() <= limit)
    return List(length()) { decode(getJSONObject(it)) }
}

private fun JSONObject.collectionKeys(vararg expected: String) {
    require(keys().asSequence().toSet() == expected.toSet())
}

private data class CollectionTags(val title: String, val artist: String, val album: String) {
    val enoughWithoutDuration get() = artist.isNotBlank() && artist != "artista desconhecido" && artist != "google drive" &&
        album.isNotBlank() && album != "sem album"
}

private fun collectionTags(title: String, artist: String, album: String) = CollectionTags(title.folded(), artist.folded(), album.folded())

internal data class CollectionMatches(val ids: Map<CollectionTrack, String>, val missing: Set<CollectionTrack>,
    val ambiguous: Set<CollectionTrack>) {
    fun playlist(playlist: CollectionPlaylist): List<String>? {
        val tracks = playlist.tracks.mapNotNull(ids::get)
        return tracks.takeIf { it.size == playlist.tracks.size }
    }
}

internal fun matchCollection(payload: CollectionPayload, index: LibraryIndex): CollectionMatches {
    val candidates = index.songs.filterNot { it.trashed || it.hidden }
        .groupBy { collectionTags(it.title, it.artist, it.album) }
    val missing = mutableSetOf<CollectionTrack>()
    val ambiguous = mutableSetOf<CollectionTrack>()
    val ids = mutableMapOf<CollectionTrack, String>()
    for (track in payload.references.distinct()) {
        val tags = collectionTags(track.title, track.artist, track.album)
        val tagged = candidates[tags].orEmpty()
        val possible = tagged.filter {
            if (track.durationMs == 0L) tags.enoughWithoutDuration
            else it.duration in 1..MAX_DURATION && abs(it.duration - track.durationMs) <= 2000
        }
        when {
            possible.isEmpty() -> missing.add(track)
            possible.size > 1 || (track.durationMs > 0L && tagged.any { it.duration <= 0L }) -> ambiguous.add(track)
            else -> ids[track] = possible.single().id
        }
    }
    // Distinct reference durations that point to a single local file need review too.
    for (group in ids.entries.groupBy { it.value }.values) {
        if (group.map { it.key.durationMs }.distinct().size > 1) {
            for ((track, _) in group) {
                ids.remove(track)
                ambiguous.add(track)
            }
        }
    }
    return CollectionMatches(ids, missing, ambiguous)
}

internal fun collectionPlaylistCopy(name: String, ids: List<String>, existing: Map<String, List<String>>): Mix? {
    val candidates = (0..existing.size + 1).asSequence().map { n ->
        if (n == 0) name else {
            val suffix = if (n == 1) " (da conta)" else " (da conta $n)"
            val prefix = name.take(80 - suffix.length)
            (if (prefix.lastOrNull()?.isHighSurrogate() == true) prefix.dropLast(1) else prefix) + suffix
        }
    }
    if (candidates.any { existing[it] == ids }) return null
    return Mix(candidates.first { it !in existing }, ids)
}

// The projected count can include aliases. Add only the delta to the original row.
internal fun mergeCollectionHistory(remote: CollectionHistory, projected: Song, original: Song): Song {
    val delta = (remote.plays.toLong() - projected.count).coerceAtLeast(0)
    return original.copy(count = (original.count + delta).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        played = maxOf(original.played, remote.playedAt.takeIf { it > projected.played } ?: 0))
}
