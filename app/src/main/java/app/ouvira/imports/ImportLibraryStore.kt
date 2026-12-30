package app.ouvira

import android.content.Context
import org.json.JSONObject

private const val BACKUP_FORMAT = "ouvira-imported-playlists"

/** Read playlists saved by older versions for Modo Viagem. */
internal class ImportLibraryStore(context: Context) {
    private val data = context.getSharedPreferences("ouvira_imported_playlists", Context.MODE_PRIVATE)

    fun load(profile: String): List<ImportedPlaylist> =
        data.getString(profile, null)?.let(::decode).orEmpty()

    private fun decode(body: String): List<ImportedPlaylist> {
        val root = JSONObject(body)
        if (root.importString("format") != BACKUP_FORMAT || root.optInt("version") != 1) {
            throw ImportFileError("Este arquivo não é um backup compatível do Ouvira.")
        }
        val playlists = root.getJSONArray("playlists")
        if (playlists.length() == 0) return emptyList()
        if (playlists.length() > IMPORT_LIMIT_LISTS) throw ImportFileError("O backup contém mais de 200 playlists.")
        var total = 0L
        val result = List(playlists.length()) { i ->
            val playlist = playlists.getJSONObject(i)
            val id = playlist.importString("id")
            val rows = playlist.getJSONArray("entries")
            total += rows.length()
            if (total > IMPORT_LIMIT_ENTRIES || rows.length() == 0 || !id.matches(backupId)) {
                throw ImportFileError("Uma playlist do backup contém dados inválidos.")
            }
            ImportedPlaylist(id, playlist.importString("name").ifBlank { "Playlist importada" }, List(rows.length()) { j ->
                val row = rows.getJSONObject(j)
                val choice = row.optJSONObject("recording")?.let { recording ->
                    val songId = row.optString("songId")
                    ImportChoice(songId, recording.importTrack())
                }
                ImportEntry(row.getJSONObject("track").importTrack(), choice)
            })
        }
        if (result.map { it.id }.toSet().size != result.size) throw ImportFileError("O backup repete uma playlist.")
        return result
    }

    private val backupId = Regex("[0-9a-f]{64}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val reference = Regex("spotify:(track|episode):[A-Za-z0-9]{22}|YouTube [A-Za-z0-9_-]{11}|[0-9]{1,20}")

    private fun JSONObject.importTrack() = ImportTrack(
        importString("title"), importString("artist"), importString("album"), optLong("duration").coerceAtLeast(0),
        importString("reference").takeIf(reference::matches).orEmpty(),
        importString("fileName").takeUnless { it.any { char -> char == '/' || char == '\\' || char == ':' } }.orEmpty(),
    )
}
