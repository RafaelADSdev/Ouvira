package app.ouvira

internal enum class CsvField(val label: String, vararg val aliases: String) {
    TITLE("Título", "track name", "title", "name", "video title", "song", "track", "titulo", "musica", "nome"),
    ARTIST("Artista", "artist", "artist name", "artists", "channel title", "channel", "artista", "autor"),
    ALBUM("Álbum", "album", "album name"),
    VIDEO_ID("ID do vídeo", "video id", "videoid", "youtube id", "id do video"),
}

internal class ImportCsv(val name: String, val columns: List<String>, private val rows: List<List<String>>) {
    val defaults = CsvField.entries.associateWith { field -> columns.indexOfFirst { it.folded() in field.aliases } }

    fun playlist(mapping: Map<CsvField, Int>): ImportList {
        val tracks = rows.map { row ->
            fun value(field: CsvField) = row.getOrNull(mapping[field] ?: -1).orEmpty().importText()
            ImportTrack(value(CsvField.TITLE), value(CsvField.ARTIST), value(CsvField.ALBUM),
                reference = value(CsvField.VIDEO_ID).takeIf(videoId::matches)?.let { "YouTube $it" }.orEmpty())
        }
        if (tracks.none { it.title.isNotEmpty() || it.reference.isNotEmpty() }) {
            throw ImportFileError("Mapeie uma coluna com o título ou o ID do vídeo.")
        }
        return ImportList(name, tracks)
    }
}

private val videoId = Regex("[A-Za-z0-9_-]{11}")

internal fun writePortableImportCsv(playlist: ImportedPlaylist, output: Appendable) {
    output.append("Posição,Título,Artista,Álbum,ID do vídeo\r\n")
    playlist.entries.forEachIndexed { position, entry ->
        val track = entry.track
        val id = track.reference.takeIf { it.startsWith("YouTube ") }
            ?.removePrefix("YouTube ")?.takeIf(videoId::matches).orEmpty()
        val title = track.title.ifBlank { track.fileName.substringBeforeLast('.') }
        val columns = listOf((position + 1).toString(), title, track.artist, track.album, id)
        output.append(columns.joinToString(",", transform = ::portableCsvCell)).append("\r\n")
    }
}

private fun portableCsvCell(value: String): String {
    val firstContent = value.firstOrNull { !it.isWhitespace() && !it.isISOControl() && it != '\uFEFF' }
    val needsPrefix = value.firstOrNull() in listOf('\t', '\r', '\n') ||
        firstContent != null && firstContent in "=+-@＝＋－＠"
    val safe = if (needsPrefix) "'$value" else value
    return "\"${safe.replace("\"", "\"\"")}\""
}

internal fun parseImportCsv(fallback: String, body: String): ImportCsv {
    val records = csvRecords(body, csvDelimiter(body))
    val header = records.firstOrNull() ?: throw ImportFileError("Nenhum cabeçalho CSV foi encontrado.")
    // Some Takeout exports place playlist metadata above the item table.
    val hasMetadata = header.any { it.folded() == "playlist id" }
    val secondHeader = if (hasMetadata && header.none { it.folded() in CsvField.VIDEO_ID.aliases }) {
        records.indexOfFirst { row -> row.any { it.folded() in CsvField.VIDEO_ID.aliases } }
    } else -1
    val start = secondHeader.coerceAtLeast(0)
    val nameIndex = header.indexOfFirst { it.folded() in CsvField.TITLE.aliases }
    val playlistName = if (secondHeader > 1) records[1].getOrNull(nameIndex).orEmpty().importText() else ""
    val rows = records.drop(start + 1)
    validateImportSize(1, rows.size)
    val columns = records[start]
    val width = maxOf(columns.size, rows.maxOf { it.size })
    return ImportCsv(playlistName.ifBlank { fallback }, List(width) { columns.getOrNull(it).orEmpty().importText() }, rows)
}

private fun csvDelimiter(body: String): Char {
    var quoted = false
    val counts = linkedMapOf(',' to 0, ';' to 0, '\t' to 0)
    for (char in body) {
        if (char == '"') quoted = !quoted
        if (!quoted && (char == '\n' || char == '\r')) break
        if (!quoted && char in counts) counts[char] = counts.getValue(char) + 1
    }
    return counts.maxBy { it.value }.key
}

private fun csvRecords(body: String, delimiter: Char): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    val fields = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var closed = false

    fun endField() {
        if (fields.size >= 128) throw ImportFileError("Use um CSV com até 128 colunas.")
        fields.add(field.toString())
        field.clear()
        closed = false
    }

    fun endRow() {
        endField()
        if (fields.any(String::isNotBlank)) rows.add(fields.toList())
        fields.clear()
        if (rows.size > IMPORT_LIMIT_ENTRIES + 4) throw ImportFileError("O CSV contém mais de 20 mil faixas.")
    }

    var index = 0
    while (index < body.length) {
        val char = body[index++]
        when {
            quoted && char == '"' && body.getOrNull(index) == '"' -> { field.append('"'); index++ }
            quoted && char == '"' -> { quoted = false; closed = true }
            quoted -> field.append(char)
            char == delimiter -> endField()
            char == '\n' || char == '\r' -> {
                if (char == '\r' && body.getOrNull(index) == '\n') index++
                endRow()
            }
            char == '"' && field.isEmpty() && !closed -> quoted = true
            closed && char.isWhitespace() -> Unit
            closed || char == '"' -> throw ImportFileError("Confira as aspas e o separador do CSV.")
            else -> field.append(char)
        }
    }
    if (quoted) throw ImportFileError("Há um campo CSV com aspas abertas.")
    if (field.isNotEmpty() || fields.isNotEmpty() || closed) endRow()
    return rows
}
