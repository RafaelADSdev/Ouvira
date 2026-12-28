package app.ouvira

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal const val IMPORT_LIMIT_BYTES = 8 * 1024 * 1024
internal const val IMPORT_LIMIT_ENTRIES = 20_000
internal const val IMPORT_LIMIT_LISTS = 200
internal class ImportFileError(message: String) : IllegalArgumentException(message)

internal fun InputStream.readImportFile(): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return result.toByteArray()
        if (result.size() + count > IMPORT_LIMIT_BYTES) throw ImportFileError("O arquivo ultrapassa 8 MB.")
        result.write(buffer, 0, count)
    }
}

internal fun decodeImportFile(bytes: ByteArray, legacy: Boolean = false): String {
    val encoding = when {
        bytes.take(2) == listOf(0xff.toByte(), 0xfe.toByte()) -> Charsets.UTF_16LE
        bytes.take(2) == listOf(0xfe.toByte(), 0xff.toByte()) -> Charsets.UTF_16BE
        else -> Charsets.UTF_8
    }
    return try {
        encoding.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes))
            .toString().removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        if (legacy && encoding == Charsets.UTF_8) bytes.toString(charset("windows-1252"))
        else throw ImportFileError("A codificação do arquivo não é compatível. Exporte em UTF-8.")
    }
}

internal data class ImportList(val name: String, val tracks: List<ImportTrack>) {
    fun draft(): ImportedPlaylist {
        val encoded = JSONObject().put("name", name).put("tracks", JSONArray(tracks.map { it.toImportJson() }))
        val id = MessageDigest.getInstance("SHA-256").digest(encoded.toString().toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return ImportedPlaylist(id, name, tracks.map { ImportEntry(it) })
    }
}

internal data class ImportDocument(val lists: List<ImportList> = emptyList(), val csv: ImportCsv? = null)

internal fun parseImport(name: String, bytes: ByteArray): ImportDocument {
    val extension = name.substringAfterLast('.', "").lowercase()
    val fallback = name.substringBeforeLast('.').importText().ifBlank { "Playlist importada" }
    val body = decodeImportFile(bytes, legacy = extension in setOf("csv", "m3u")).trimStart()
    if (body.isBlank()) throw ImportFileError("O arquivo está vazio.")
    if (extension == "csv") return ImportDocument(csv = parseImportCsv(fallback, body))
    val lists = when {
        body.startsWith('{') || body.startsWith('[') -> spotifyLists(body, fallback)
        body.startsWith('<') -> appleLists(body, fallback)
        extension in setOf("m3u", "m3u8") || body.startsWith("#EXTM3U", ignoreCase = true) ->
            listOf(ImportList(fallback, m3uTracks(body)))
        else -> throw ImportFileError("Escolha um arquivo Spotify JSON, CSV, M3U, M3U8 ou Apple XML.")
    }.filter { it.tracks.isNotEmpty() }
    validateImportSize(lists.size, lists.sumOf { it.tracks.size })
    return ImportDocument(lists)
}

internal fun validateImportSize(lists: Int, tracks: Int) {
    if (lists == 0 || tracks == 0) throw ImportFileError("Nenhuma playlist com faixas foi encontrada.")
    if (lists > IMPORT_LIMIT_LISTS || tracks > IMPORT_LIMIT_ENTRIES) {
        throw ImportFileError("Use até 200 playlists e 20 mil faixas por arquivo.")
    }
}

internal fun String.importText() = trim().take(512)
internal fun JSONObject.importString(key: String): String = (opt(key) as? String).orEmpty().importText()
internal fun ImportTrack.toImportJson() = JSONObject().put("title", title).put("artist", artist)
    .put("album", album).put("duration", duration).put("reference", reference).put("fileName", fileName)

private fun spotifyLists(body: String, fallback: String): List<ImportList> {
    limitImportJsonDepth(body)
    val groups = if (body.startsWith('[')) JSONArray(body) else {
        val root = JSONObject(body)
        if (root.has("format")) throw ImportFileError("Para um backup do Ouvira, use Restaurar backup.")
        root.optJSONArray("playlists") ?: JSONArray().put(root)
    }
    if (groups.length() > IMPORT_LIMIT_LISTS) throw ImportFileError("O arquivo contém mais de 200 playlists.")
    var total = 0L
    return List(groups.length()) { index ->
        val group = groups.optJSONObject(index) ?: throw ImportFileError("Estrutura JSON de playlist incompatível.")
        val items = group.optJSONArray("items") ?: group.optJSONArray("tracks")
            ?: group.optJSONObject("tracks")?.optJSONArray("items")
            ?: throw ImportFileError("O JSON não contém itens de uma playlist Spotify.")
        total += items.length()
        if (total > IMPORT_LIMIT_ENTRIES) throw ImportFileError("O arquivo contém mais de 20 mil faixas.")
        val name = group.importString("name").ifBlank { fallback }
        ImportList(name, List(items.length()) { row -> spotifyTrack(items.optJSONObject(row)) })
    }
}

private fun spotifyTrack(item: JSONObject?): ImportTrack {
    if (item == null) return ImportTrack()
    val track = item.optJSONObject("track") ?: item.optJSONObject("localTrack")
        ?: item.optJSONObject("episode") ?: item
    val artists = track.optJSONArray("artists")
    val artist = track.importString("artistName").ifBlank {
        artists?.optJSONObject(0)?.importString("name").orEmpty()
    }
    val album = track.importString("albumName").ifBlank { track.optJSONObject("album")?.importString("name").orEmpty() }
    val title = track.importString("trackName").ifBlank { track.importString("name") }.ifBlank { track.importString("episodeName") }
    return ImportTrack(title, artist, album,
        track.optLong("duration_ms").coerceAtLeast(0), spotifyReference(track))
}

private val spotifyId = Regex("spotify:(track|episode):[A-Za-z0-9]{22}")
private fun spotifyReference(track: JSONObject) = track.importString("uri").ifBlank { track.importString("trackUri") }
    .takeIf(spotifyId::matches).orEmpty()

private fun m3uTracks(body: String): List<ImportTrack> {
    val tracks = mutableListOf<ImportTrack>()
    var metadata = ImportTrack()
    for (raw in body.lineSequence()) {
        val line = raw.trim()
        when {
            line.startsWith("#EXT-X-", ignoreCase = true) ->
                throw ImportFileError("Este M3U8 é um manifesto HLS. Escolha uma playlist de arquivos.")
            line.startsWith("#EXTINF:", ignoreCase = true) -> {
                val header = line.substringAfter(':')
                val duration = header.substringBefore(',').toDoubleOrNull()?.takeIf { it in 0.0..86400.0 }
                val label = header.substringAfter(',', "").importText()
                val split = label.split(" - ", limit = 2)
                metadata = if (split.size == 2) ImportTrack(split[1].trim(), split[0].trim())
                    else ImportTrack(title = label)
                metadata = metadata.copy(duration = duration?.times(1000)?.toLong() ?: 0)
            }
            line.isBlank() || line.startsWith('#') -> Unit
            else -> {
                val file = if (line.contains("://") && !line.startsWith("file://", ignoreCase = true)) ""
                    else line.substringAfterLast('/').substringAfterLast('\\').importText().takeUnless { ':' in it }.orEmpty()
                tracks.add(metadata.copy(fileName = file))
                metadata = ImportTrack()
                if (tracks.size > IMPORT_LIMIT_ENTRIES) throw ImportFileError("O arquivo contém mais de 20 mil faixas.")
            }
        }
    }
    return tracks
}

private fun appleLists(body: String, fallback: String): List<ImportList> {
    val reader = Xml.newPullParser()
    reader.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    reader.setInput(StringReader(body))
    if (reader.nextTag() != XmlPullParser.START_TAG || reader.name != "plist" || reader.nextTag() != XmlPullParser.START_TAG) {
        throw ImportFileError("O XML não é uma playlist exportada pelo app Música.")
    }
    val root = reader.plistValue() as? Map<*, *> ?: throw ImportFileError("Estrutura Apple XML incompatível.")
    reader.nextTag()
    reader.require(XmlPullParser.END_TAG, null, "plist")
    if (reader.next() != XmlPullParser.END_DOCUMENT) throw ImportFileError("Estrutura Apple XML incompatível.")
    val catalog = (root["Tracks"] as? Map<*, *>).orEmpty().mapNotNull { (id, value) ->
        val track = value as? Map<*, *> ?: return@mapNotNull null
        id.toString() to ImportTrack(track.plistText("Name"), track.plistText("Artist"), track.plistText("Album"),
            track.plistText("Total Time").toLongOrNull()?.coerceAtLeast(0) ?: 0)
    }.toMap()
    val groups = (root["Playlists"] as? List<*>).orEmpty()
    if (groups.isEmpty()) return listOf(ImportList(fallback, catalog.values.toList()))
    return groups.mapNotNull { value ->
        val group = value as? Map<*, *> ?: return@mapNotNull null
        val items = group["Playlist Items"] as? List<*> ?: return@mapNotNull null
        ImportList(group.plistText("Name").ifBlank { fallback }, items.map { item ->
            val id = (item as? Map<*, *>)?.plistText("Track ID").orEmpty()
            catalog[id] ?: ImportTrack(reference = id.takeIf { it.matches(Regex("[0-9]{1,20}")) }.orEmpty())
        })
    }
}

private fun Map<*, *>.plistText(key: String) = (get(key) as? String).orEmpty().importText()

private fun XmlPullParser.plistValue(): Any {
    if (depth > 24) throw ImportFileError("Estrutura Apple XML incompatível.")
    return when (name) {
        "dict" -> buildMap {
            while (nextTag() == XmlPullParser.START_TAG) {
                require(XmlPullParser.START_TAG, null, "key")
                val key = nextText()
                require(nextTag() == XmlPullParser.START_TAG)
                put(key, plistValue())
            }
        }
        "array" -> buildList {
            while (nextTag() == XmlPullParser.START_TAG) {
                if (size >= IMPORT_LIMIT_ENTRIES) throw ImportFileError("O arquivo contém mais de 20 mil itens.")
                add(plistValue())
            }
        }
        else -> nextText()
    }
}
