package app.ouvira

import org.json.JSONArray
import org.json.JSONObject
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlin.math.abs

internal const val EVENT_MAX_TIME_MS = 604_800_000L

private val eventForbiddenText = Regex(
    """(?i)(?:[\p{C}\\]|[^\s@]@[^\s@]+\.[^\s@]+|[a-z][a-z0-9+.-]*://|\b(?:content|file|mailto|magnet|blob|urn|spotify):\S|\bdata:[a-z]+/|\bwww\.\S|\b[a-z0-9-]+\.(?:com|net|org|app|io|gl|be|br|ly|co)(?::[0-9]+)?/\S|\b[a-z]:[\\/]|(?:^|[\s"'(])~?/(?:storage|sdcard|emulated|data|mnt|media|home|users|volumes|private|system|root|var|tmp|etc)(?:/|$)|(?:^|[\s"'(])~/|[\\/][^\\/]*\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc|m3u8?)\s*$|bearer\s|sb_secret_)"""
)

internal fun eventSafeText(value: String, max: Int, required: Boolean = true): String {
    val clean = if (required) value.trim() else value
    require((!required || clean.isNotBlank()) && clean.length <= max && !eventForbiddenText.containsMatchIn(clean)) {
        "Remova e-mails, links, caminhos ou caracteres inválidos do texto."
    }
    return clean
}

internal fun eventNormalizeCode(raw: String): String {
    val clean = raw.filterNot { it.isWhitespace() }.lowercase()
    require(clean.matches(Regex("^[0-9a-f]{32}$"))) { "Código de convite inválido." }
    return clean
}

internal enum class EventRole { HOST, GUEST }
internal enum class EventItemStatus { WAITING, QUEUED, PLAYING, PLAYED, REJECTED }
internal enum class EventPlaybackState { STOPPED, PLAYING, PAUSED }

internal data class EventTrackPayload(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L
) {
    init {
        eventSafeText(title, 200, required = true)
        eventSafeText(artist, 200, required = false)
        eventSafeText(album, 200, required = false)
        require(durationMs in 0L..EVENT_MAX_TIME_MS) { "Duração inválida." }
    }

    companion object {
        fun from(song: Song): EventTrackPayload = EventTrackPayload(
            title = eventSafeText(song.title, 200, required = true),
            artist = eventSafeText(song.artist, 200, required = false),
            album = eventSafeText(song.album, 200, required = false),
            durationMs = song.duration.coerceIn(0L, EVENT_MAX_TIME_MS)
        )
    }
}

internal data class EventSummary(
    val id: String,
    val name: String,
    val host: String,
    val role: EventRole,
    val approval: Boolean,
    val open: Boolean,
    val ended: Boolean,
    val live: Boolean,
    val endsAt: String,
    val memberCount: Int,
    val itemCount: Int,
    val revision: Long,
    val playbackState: EventPlaybackState
)

internal data class EventRoom(
    val id: String,
    val name: String,
    val host: String,
    val role: EventRole,
    val approval: Boolean,
    val perPerson: Int,
    val open: Boolean,
    val ended: Boolean,
    val live: Boolean,
    val endsAt: String,
    val serverNow: String,
    val revision: Long,
    val currentItemId: String?,
    val playbackState: EventPlaybackState,
    val positionMs: Long,
    val stateAt: String
)

internal data class EventMember(
    val profile: String,
    val name: String,
    val role: EventRole
)

internal data class EventInvite(
    val id: String,
    val expiresAt: String,
    val maxUses: Int,
    val usedCount: Int,
    val revoked: Boolean,
    val active: Boolean,
    val code: String? = null
)

internal data class EventItem(
    val id: String,
    val requestedBy: String,
    val requestedByName: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val status: EventItemStatus,
    val votes: Long,
    val myVote: Boolean,
    val myVoteSeq: Long,
    val createdAt: String
)

internal data class EventSnapshot(
    val event: EventRoom,
    val members: List<EventMember>,
    val items: List<EventItem>,
    val invites: List<EventInvite>,
    val createdInvite: EventInvite? = null
) {
    val currentItem: EventItem?
        get() = event.currentItemId?.let { id -> items.firstOrNull { it.id == id } }
}

internal fun eventTimestampLabel(iso: String): String = try {
    val dt = OffsetDateTime.parse(iso).atZoneSameInstant(java.time.ZoneId.systemDefault())
    "%02d/%02d %02d:%02d".format(dt.dayOfMonth, dt.monthValue, dt.hour, dt.minute)
} catch (_: DateTimeParseException) {
    iso.take(16)
}

internal fun matchEventTrack(
    item: EventItem,
    index: LibraryIndex,
    authorized: (Song) -> Boolean
): Song? {
    val targetTitle = item.title.folded()
    if (targetTitle.isEmpty()) return null
    val targetArtist = item.artist.folded()
    val targetAlbum = item.album.folded()
    return index.songs
        .asSequence()
        .filterNot { it.trashed || it.hidden }
        .filter(authorized)
        .filter { song ->
            song.title.folded() == targetTitle &&
                (targetArtist.isEmpty() || song.artist.folded() == targetArtist) &&
                (targetAlbum.isEmpty() || song.album.folded() == targetAlbum) &&
                (item.durationMs == 0L || song.duration <= 0L || abs(song.duration - item.durationMs) <= 2_000L)
        }
        .toList()
        .singleOrNull()
}

internal fun estimatedPositionMs(
    room: EventRoom,
    itemDurationMs: Long,
    elapsedSinceFetchMs: Long
): Long {
    if (!room.live || room.playbackState == EventPlaybackState.STOPPED) return 0L
    val raw = if (room.playbackState == EventPlaybackState.PLAYING) {
        (room.positionMs + elapsedSinceFetchMs.coerceAtLeast(0L)).coerceIn(0L, EVENT_MAX_TIME_MS)
    } else {
        room.positionMs.coerceIn(0L, EVENT_MAX_TIME_MS)
    }
    return if (itemDurationMs > 0L) raw.coerceAtMost(itemDurationMs) else raw
}

internal object EventJson {
    private fun JSONObject.uuid(field: String): String =
        getString(field).also { require(UUID.fromString(it).toString() == it.lowercase()) { "Identificador inválido." } }

    private fun JSONObject.nullableUuid(field: String): String? =
        if (!has(field) || isNull(field)) null else uuid(field)

    private fun JSONObject.intIn(field: String, min: Int, max: Int): Int {
        val value = number(field, min.toLong(), max.toLong())
        return value.toInt()
    }

    private fun JSONObject.bool(field: String): Boolean = get(field) as Boolean

    private fun JSONObject.optArray(field: String): JSONArray =
        if (!has(field) || isNull(field)) JSONArray() else getJSONArray(field)

    fun parseList(json: JSONObject): List<EventSummary> {
        val rows = json.getJSONArray("events")
        return List(rows.length()) { i ->
            val r = rows.getJSONObject(i)
            EventSummary(
                id = r.uuid("id"),
                name = r.getString("name"),
                host = r.uuid("host"),
                role = EventRole.valueOf(r.getString("role")),
                approval = r.bool("approval"),
                open = r.bool("open"),
                ended = r.bool("ended"),
                live = r.bool("live"),
                endsAt = r.getString("endsAt"),
                memberCount = r.intIn("memberCount", 0, 10_000),
                itemCount = r.intIn("itemCount", 0, 10_000),
                revision = r.number("revision", 1L),
                playbackState = EventPlaybackState.valueOf(r.getString("playbackState"))
            )
        }
    }

    fun parseInvite(row: JSONObject): EventInvite {
        val code = if (row.has("code") && !row.isNull("code")) row.getString("code") else null
        return EventInvite(
            id = row.uuid("id"),
            expiresAt = row.getString("expiresAt"),
            maxUses = row.intIn("maxUses", 1, 100),
            usedCount = row.intIn("usedCount", 0, 100),
            revoked = row.bool("revoked"),
            active = if (row.has("active") && !row.isNull("active")) row.bool("active") else !row.bool("revoked"),
            code = code
        )
    }

    fun parseSnapshot(json: JSONObject): EventSnapshot {
        val e = json.getJSONObject("event")
        val room = EventRoom(
            id = e.uuid("id"),
            name = e.getString("name"),
            host = e.uuid("host"),
            role = EventRole.valueOf(e.getString("role")),
            approval = e.bool("approval"),
            perPerson = e.intIn("perPerson", 1, 20),
            open = e.bool("open"),
            ended = e.bool("ended"),
            live = e.bool("live"),
            endsAt = e.getString("endsAt"),
            serverNow = e.getString("serverNow"),
            revision = e.number("revision", 1L),
            currentItemId = e.nullableUuid("currentItemId"),
            playbackState = EventPlaybackState.valueOf(e.getString("playbackState")),
            positionMs = e.number("positionMs", 0L, EVENT_MAX_TIME_MS),
            stateAt = e.getString("stateAt")
        )
        val memberRows = json.optArray("members")
        val members = List(memberRows.length()) { i ->
            val m = memberRows.getJSONObject(i)
            EventMember(
                profile = m.uuid("profile"),
                name = m.getString("name"),
                role = EventRole.valueOf(m.getString("role"))
            )
        }
        val itemRows = json.optArray("items")
        val items = List(itemRows.length()) { i ->
            val itRow = itemRows.getJSONObject(i)
            EventItem(
                id = itRow.uuid("id"),
                requestedBy = itRow.uuid("requestedBy"),
                requestedByName = itRow.getString("requestedByName"),
                title = itRow.getString("title"),
                artist = itRow.optString("artist", ""),
                album = itRow.optString("album", ""),
                durationMs = itRow.number("durationMs", 0L, EVENT_MAX_TIME_MS),
                status = EventItemStatus.valueOf(itRow.getString("status")),
                votes = itRow.number("votes", 0L),
                myVote = itRow.bool("myVote"),
                myVoteSeq = itRow.number("myVoteSeq", 0L),
                createdAt = itRow.getString("createdAt")
            )
        }
        val inviteRows = json.optArray("invites")
        val invites = List(inviteRows.length()) { i -> parseInvite(inviteRows.getJSONObject(i)) }
        val createdInvite = if (json.has("invite") && !json.isNull("invite")) {
            parseInvite(json.getJSONObject("invite"))
        } else null
        return EventSnapshot(room, members, items, invites, createdInvite)
    }
}
