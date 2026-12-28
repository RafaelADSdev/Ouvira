package app.ouvira

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer

internal const val FRIENDS_MAX_ITEMS = 500
internal const val FRIENDS_MAX_NAME = 64
internal const val FRIENDS_MAX_BYTES = 256 * 1024
internal const val FRIENDS_MIME = "application/json"
private const val FRIENDS_FORMAT = "ouvira-selection"
private const val FRIENDS_VERSION = 1L

// CollectionTrack and CollectionPlaylist already apply the group-sharing privacy rules.
private val privateFriendText = Regex(
    """(?i)(?:\b(?:drive|nas|smb|ftp|https?|geo|gps)\s*[:=]|\b(?:rec_|occ_|snap_|acct_)\w|""" +
        """\b(?:token|secret|password|senha|api[_ -]?key|(?:file|track|source|device|profile)[_-]?id)\s*[:=]|""" +
        """\b(?:ghp_|github_pat_|AIza[0-9A-Za-z_-]{31}|sk-[a-z0-9_-]{16}|ya29\.)|""" +
        """\b(?:[0-9a-f]{24,}|1[A-Za-z0-9_-]{24,})\b|(?:^|\s)(?:[.~]{1,2}/|\S+/\S+\.[a-z0-9]{1,8}\b)|""" +
        """\b(?:[a-z0-9-]+\.)+[a-z]{2,63}(?=\s|[,:;!?)]|$)|""" +
        """(?<!\d)[+-]?\d{1,3}\.\d{3,}\s*[,;]\s*[+-]?\d{1,3}\.\d{3,}(?!\d))"""
)

internal data class FriendsSelection(val name: String, val tracks: List<CollectionTrack>) {
    init {
        require(name.length <= FRIENDS_MAX_NAME && tracks.size in 1..FRIENDS_MAX_ITEMS)
        CollectionPlaylist(name, tracks)
        require(!privateFriendText.containsMatchIn(name))
        require(tracks.none { track ->
            listOf(track.title, track.artist, track.album).any(privateFriendText::containsMatchIn)
        })
    }

    fun encode(): ByteArray = JSONObject()
        .put("format", FRIENDS_FORMAT)
        .put("version", FRIENDS_VERSION)
        .put("name", name)
        .put("items", JSONArray().apply { tracks.forEach { put(it.json()) } })
        .toString().toByteArray(Charsets.UTF_8).also { require(it.size <= FRIENDS_MAX_BYTES) }
}

internal fun readFriendsSelection(source: InputStream): FriendsSelection {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val length = source.read(buffer, 0, minOf(buffer.size, FRIENDS_MAX_BYTES + 1 - bytes.size()))
        if (length == -1) break
        bytes.write(buffer, 0, length)
        require(bytes.size() <= FRIENDS_MAX_BYTES)
    }
    val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    requireJsonEscapes(text)
    return JsonReader(StringReader(text)).use { json ->
        var format: String? = null
        var version: Long? = null
        var name: String? = null
        var tracks: List<CollectionTrack>? = null
        json.friendsObject { field ->
            when (field) {
                "format" -> format = json.friendsString()
                "version" -> version = json.friendsInteger()
                "name" -> name = json.friendsString()
                "items" -> tracks = json.friendsTracks()
                else -> throw IllegalArgumentException()
            }
        }
        require(json.peek() == JsonToken.END_DOCUMENT && format == FRIENDS_FORMAT && version == FRIENDS_VERSION)
        FriendsSelection(requireNotNull(name), requireNotNull(tracks))
    }
}

// Mesmo sem modo leniente, o JsonReader do Android aceita escapes como \q.
private fun requireJsonEscapes(text: String) {
    var insideString = false
    var index = 0
    while (index < text.length) {
        val char = text[index++]
        when {
            char == '"' -> insideString = !insideString
            char < ' ' -> require(!insideString && char in "\t\r\n")
            insideString && char == '\\' -> {
                val escape = requireNotNull(text.getOrNull(index++))
                require(escape in "\"\\/bfnrtu")
                if (escape == 'u') repeat(4) {
                    val hex = requireNotNull(text.getOrNull(index++))
                    require(hex in '0'..'9' || hex in 'a'..'f' || hex in 'A'..'F')
                }
            }
        }
    }
}

private fun JsonReader.friendsTracks(): List<CollectionTrack> = buildList {
    beginArray()
    while (hasNext()) {
        require(size < FRIENDS_MAX_ITEMS)
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var duration: Long? = null
        friendsObject { field ->
            when (field) {
                "title" -> title = friendsString()
                "artist" -> artist = friendsString()
                "album" -> album = friendsString()
                "durationMs" -> duration = friendsInteger()
                else -> throw IllegalArgumentException()
            }
        }
        add(CollectionTrack(requireNotNull(title), requireNotNull(artist), requireNotNull(album), requireNotNull(duration)))
    }
    endArray()
}

private inline fun JsonReader.friendsObject(consume: (String) -> Unit) {
    val names = mutableSetOf<String>()
    beginObject()
    while (hasNext()) {
        val field = nextName()
        require(names.add(field))
        consume(field)
    }
    endObject()
}

private fun JsonReader.friendsString(): String {
    require(peek() == JsonToken.STRING)
    return nextString()
}

private fun JsonReader.friendsInteger(): Long {
    require(peek() == JsonToken.NUMBER)
    return requireNotNull(nextString().toLongOrNull())
}
