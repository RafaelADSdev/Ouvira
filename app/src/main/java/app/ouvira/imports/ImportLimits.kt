package app.ouvira

import org.json.JSONObject

internal const val IMPORT_LIMIT_ENTRIES = 20_000
internal const val IMPORT_LIMIT_LISTS = 200
internal class ImportFileError(message: String) : IllegalArgumentException(message)

internal fun validateImportSize(lists: Int, tracks: Int) {
    if (lists == 0 || tracks == 0) throw ImportFileError("Nenhuma playlist com faixas foi encontrada.")
    if (lists > IMPORT_LIMIT_LISTS || tracks > IMPORT_LIMIT_ENTRIES) {
        throw ImportFileError("Use até 200 playlists e 20 mil faixas por arquivo.")
    }
}

internal fun String.importText() = trim().take(512)
internal fun JSONObject.importString(key: String): String = (opt(key) as? String).orEmpty().importText()
