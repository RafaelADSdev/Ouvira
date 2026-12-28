package app.ouvira

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

private const val BACKUP_FORMAT = "ouvira-library"
private const val BACKUP_VERSION = 1
internal const val BACKUP_NAME_LIMIT = 80
private const val TRACK_LIMIT = 20_000
private const val PLAYLIST_LIMIT = 200
private const val SESSION_LIMIT = 100
private const val ITEM_LIMIT = 5_000
private const val TOTAL_ITEM_LIMIT = 50_000
private const val BYTE_LIMIT = 8 * 1024 * 1024
internal const val BACKUP_TIME_LIMIT = 604_800_000L

internal data class LibraryBackupTags(val title: String, val artist: String, val album: String)

internal data class LibraryBackupTrack(
    val original: LibraryBackupTags,
    val durationMs: Long,
    val favorite: Boolean,
    val edit: LibraryBackupTags? = null
)

internal data class LibraryBackupPlaylist(val name: String, val items: List<Int>)

internal data class LibraryBackupSession(
    val name: String,
    val items: List<Int>,
    val current: Int,
    val positionMs: Long
)

internal data class LibraryBackup(
    val tracks: List<LibraryBackupTrack>,
    val playlists: List<LibraryBackupPlaylist>,
    val sessions: List<LibraryBackupSession>
)

internal class LibraryBackupException(message: String) : IllegalArgumentException(message)

internal fun requireBackup(condition: Boolean, message: String) {
    if (!condition) throw LibraryBackupException(message)
}

private val privateMetadata = Regex(
    """(?i)(?:\b(?:[a-z][a-z0-9+.-]*://|mailto:|content:|file:|urn:)|www\.\S+|""" +
        """[\p{L}\w.+%-]+@[\p{L}\w.-]+\.[\p{L}]{2,}|\\|""" +
        """(?:^|[\s("'=])(?:~?/|\.\.?/)\S|(?:^|\s)(?:\S+/\S+\.[a-z0-9]{1,8}\b|[^/\s]+/[^/\s]+/\S)|""" +
        """\b(?:rec_|occ_|snap_|acct_|web-local:|web-offline:)[\w-]+|""" +
        """\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\b|""" +
        """\b(?:bearer|basic)\s+[a-z0-9+/_=-]{12,}|\beyJ[\w-]+\.[\w-]+\.[\w-]+|""" +
        """\b(?:ghp_|github_pat_|sb_secret_|sb_publishable_|sk-[a-z0-9_-]{16}|AIza[0-9A-Za-z_-]{31})\S*|""" +
        """\b(?:(?:access_|refresh_|id_)?token|secret|password|senha|api[_ -]?key)\s*[:=]\s*\S+)"""
)

private fun validText(value: String, limit: Int, required: Boolean): Boolean {
    if (value.length > limit || (required && value.isBlank()) || privateMetadata.containsMatchIn(value)) return false
    var index = 0
    while (index < value.length) {
        val char = value[index++]
        if (char.isISOControl() || char in '\u202A'..'\u202E' || char in '\u2066'..'\u2069') return false
        if (char.isLowSurrogate()) return false
        if (char.isHighSurrogate() && (index == value.length || !value[index++].isLowSurrogate())) return false
    }
    return true
}

private fun validateBackup(backup: LibraryBackup) {
    requireBackup(
        backup.tracks.size <= TRACK_LIMIT && backup.playlists.size <= PLAYLIST_LIMIT &&
            backup.sessions.size <= SESSION_LIMIT,
        "O backup excede o limite de faixas, playlists ou sessões."
    )
    fun checkTags(tags: LibraryBackupTags) {
        requireBackup(
            validText(tags.title, 200, true) && validText(tags.artist, 200, false) && validText(tags.album, 200, false),
            "Há metadados vazios, longos demais ou com informações privadas ou caracteres inválidos."
        )
    }
    for (track in backup.tracks) {
        checkTags(track.original)
        track.edit?.let(::checkTags)
        requireBackup(track.durationMs in 0..BACKUP_TIME_LIMIT, "Duração de faixa fora do limite.")
    }
    var total = 0
    fun checkCollection(name: String, items: List<Int>) {
        requireBackup(
            validText(name, BACKUP_NAME_LIMIT, true),
            "Há um nome vazio, longo demais ou com informações privadas ou caracteres inválidos."
        )
        requireBackup(
            items.size in 1..ITEM_LIMIT && items.all { it in backup.tracks.indices },
            "Há uma playlist ou sessão com referências inválidas."
        )
        total += items.size
        requireBackup(total <= TOTAL_ITEM_LIMIT, "O backup excede o limite de 50.000 posições.")
    }
    for (playlist in backup.playlists) checkCollection(playlist.name, playlist.items)
    for (session in backup.sessions) {
        checkCollection(session.name, session.items)
        requireBackup(
            session.current in session.items.indices && session.positionMs in 0..BACKUP_TIME_LIMIT,
            "A faixa atual ou a posição de uma sessão é inválida."
        )
    }
}

internal fun readLibraryBackup(input: InputStream): LibraryBackup {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer, 0, minOf(buffer.size, BYTE_LIMIT - bytes.size() + 1))
        if (count == -1) break
        requireBackup(count > 0, "Não foi possível ler o arquivo inteiro.")
        requireBackup(bytes.size() + count <= BYTE_LIMIT, "O arquivo excede 8 MiB.")
        bytes.write(buffer, 0, count)
    }
    val json = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    } catch (_: CharacterCodingException) {
        throw LibraryBackupException("O arquivo precisa estar em UTF-8.")
    }
    return BackupJson(json).read().also(::validateBackup)
}

// The schema fixes the maximum depth. Each object rejects extra and duplicate
// keys, and primitive readers do not coerce strings, fractions or exponents.
private class BackupJson(private val json: String) {
    private var index = 0
    private var totalItems = 0

    fun read(): LibraryBackup {
        val fields = fields { key ->
            when (key) {
                "format" -> string()
                "version" -> number()
                "tracks" -> array(TRACK_LIMIT, ::track)
                "playlists" -> array(PLAYLIST_LIMIT, ::playlist)
                "sessions" -> array(SESSION_LIMIT, ::session)
                else -> invalid()
            }
        }
        requireBackup(
            fields.required<String>("format") == BACKUP_FORMAT && fields.required<Long>("version") == BACKUP_VERSION.toLong(),
            "Este arquivo usa outro formato ou outra versão de backup."
        )
        if (peek() != null) invalid()
        return LibraryBackup(fields.required("tracks"), fields.required("playlists"), fields.required("sessions"))
    }

    private fun track(): LibraryBackupTrack {
        val values = fields { key ->
            when (key) {
                "title", "artist", "album" -> string()
                "durationMs" -> number()
                "favorite" -> boolean()
                "edit" -> tags(fields { if (it == "title" || it == "artist" || it == "album") string() else invalid() })
                else -> invalid()
            }
        }
        return LibraryBackupTrack(tags(values), values.required("durationMs"), values.required("favorite"),
            values["edit"] as LibraryBackupTags?)
    }

    private fun tags(values: Map<String, Any>) =
        LibraryBackupTags(values.required("title"), values.required("artist"), values.required("album"))

    private fun playlist(): LibraryBackupPlaylist {
        val values = fields { key ->
            when (key) {
                "name" -> string()
                "items" -> items()
                else -> invalid()
            }
        }
        return LibraryBackupPlaylist(values.required("name"), values.required("items"))
    }

    private fun session(): LibraryBackupSession {
        val values = fields { key ->
            when (key) {
                "name" -> string()
                "items" -> items()
                "current" -> position()
                "positionMs" -> number()
                else -> invalid()
            }
        }
        return LibraryBackupSession(values.required("name"), values.required("items"), values.required("current"),
            values.required("positionMs"))
    }

    private fun items() = array(ITEM_LIMIT) {
        requireBackup(++totalItems <= TOTAL_ITEM_LIMIT, "O backup excede o limite de 50.000 posições.")
        position()
    }

    private fun position(): Int = number().also { if (it !in 0L until TRACK_LIMIT.toLong()) invalid() }.toInt()

    private fun fields(value: (String) -> Any): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        elements('{', '}') {
            val name = string()
            if (name in result) invalid()
            take(':')
            result[name] = value(name)
        }
        return result
    }

    private fun <T> array(limit: Int, value: () -> T): List<T> = buildList {
        elements('[', ']') {
            requireBackup(size < limit, "O backup excede o limite de registros ou posições.")
            add(value())
        }
    }

    private inline fun elements(open: Char, close: Char, element: () -> Unit) {
        take(open)
        if (peek() != close) {
            while (true) {
                element()
                if (peek() != ',') break
                index++
            }
        }
        take(close)
    }

    private fun string(): String {
        take('"')
        return buildString {
            while (index < json.length) {
                val char = json[index++]
                if (char == '"') return@buildString
                if (char < ' ') invalid()
                append(if (char == '\\') escapedChar() else char)
                requireBackup(length <= 200, "O backup contém texto com mais de 200 caracteres UTF-16.")
            }
            invalid()
        }
    }

    private fun escapedChar(): Char = when (val escape = json.getOrNull(index++)) {
        '"', '\\', '/' -> escape
        'b' -> '\b'
        'f' -> '\u000C'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> {
            if (index + 4 > json.length) invalid()
            val hex = json.substring(index, index + 4)
            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) invalid()
            index += 4
            hex.toInt(16).toChar()
        }
        else -> invalid()
    }

    private fun number(): Long {
        val first = peek()
        if (first == '0') {
            index++
            return 0
        }
        if (first == null || first !in '1'..'9') invalid()
        val start = index
        while (json.getOrNull(index)?.let { it in '0'..'9' } == true) {
            if (++index - start > 10) invalid()
        }
        return json.substring(start, index).toLong()
    }

    private fun boolean(): Boolean {
        peek()
        val value = when {
            json.startsWith("true", index) -> true
            json.startsWith("false", index) -> false
            else -> invalid()
        }
        index += if (value) 4 else 5
        return value
    }

    private fun peek(): Char? {
        while (index < json.length && json[index] in " \r\n\t") index++
        return json.getOrNull(index)
    }

    private fun take(char: Char) {
        if (peek() != char) invalid()
        index++
    }

    private inline fun <reified T> Map<String, Any>.required(key: String): T = get(key) as? T ?: invalid()

    private fun invalid(): Nothing = throw LibraryBackupException("O arquivo contém JSON inválido ou campos incorretos.")
}

internal fun encodeLibraryBackup(backup: LibraryBackup): ByteArray {
    validateBackup(backup)
    val json = buildString {
        append("""{"format":"$BACKUP_FORMAT","version":$BACKUP_VERSION,"tracks":""")
        array(backup.tracks) { track ->
            append('{')
            tags(track.original)
            append(""","durationMs":${track.durationMs},"favorite":${track.favorite}""")
            track.edit?.let {
                append(""","edit":{""")
                tags(it)
                append('}')
            }
            append('}')
        }
        append(""","playlists":""")
        array(backup.playlists) { playlist ->
            collection(playlist.name, playlist.items)
            append('}')
        }
        append(""","sessions":""")
        array(backup.sessions) { session ->
            collection(session.name, session.items)
            append(""","current":${session.current},"positionMs":${session.positionMs}}""")
        }
        append('}')
    }
    // Every UTF-16 unit in a well-formed string takes at least one UTF-8 byte
    // on average. Check both sizes before passing a buffer to the provider.
    requireBackup(json.length <= BYTE_LIMIT, "O backup excede 8 MiB.")
    return json.toByteArray(Charsets.UTF_8).also {
        requireBackup(it.size <= BYTE_LIMIT, "O backup excede 8 MiB.")
    }
}

private inline fun <T> StringBuilder.array(values: List<T>, appendValue: (T) -> Unit) {
    append('[')
    values.forEachIndexed { index, value ->
        if (index > 0) append(',')
        appendValue(value)
        requireBackup(length <= BYTE_LIMIT, "O backup excede 8 MiB.")
    }
    append(']')
}

private fun StringBuilder.tags(tags: LibraryBackupTags) {
    append(""""title":""")
    quoted(tags.title)
    append(""","artist":""")
    quoted(tags.artist)
    append(""","album":""")
    quoted(tags.album)
}

private fun StringBuilder.collection(name: String, items: List<Int>) {
    append("""{"name":""")
    quoted(name)
    append(""","items":""")
    array(items) { append(it) }
}

private fun StringBuilder.quoted(value: String) {
    append('"')
    for (char in value) {
        if (char == '"' || char == '\\') append('\\')
        append(char)
    }
    append('"')
}
