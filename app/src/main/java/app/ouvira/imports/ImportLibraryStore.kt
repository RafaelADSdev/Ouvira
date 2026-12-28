package app.ouvira

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private const val BACKUP_FORMAT = "ouvira-imported-playlists"

internal object ImportBackup {
    fun write(lists: List<ImportedPlaylist>): String = encode(lists, includeLocalIds = false)

    fun read(bytes: ByteArray): List<ImportedPlaylist> {
        val body = decodeImportFile(bytes)
        limitImportJsonDepth(body)
        return decode(body, includeLocalIds = false).also { validateImportSize(it.size, it.sumOf { list -> list.entries.size }) }
    }

    internal fun encode(lists: List<ImportedPlaylist>, includeLocalIds: Boolean): String {
        val playlists = lists.map { list ->
            JSONObject().put("id", list.id).put("name", list.name).put("entries", JSONArray(list.entries.map { entry ->
                JSONObject().put("track", entry.track.toImportJson()).apply {
                    entry.choice?.let { choice ->
                        put("recording", choice.recording.toImportJson())
                        if (includeLocalIds) put("songId", choice.songId)
                    }
                }
            }))
        }
        return JSONObject().put("format", BACKUP_FORMAT).put("version", 1).put("playlists", JSONArray(playlists)).toString()
    }

    internal fun decode(body: String, includeLocalIds: Boolean): List<ImportedPlaylist> {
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
                    val songId = if (includeLocalIds) row.optString("songId") else ""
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

internal fun limitImportJsonDepth(body: String) {
    var depth = 0
    var quote: Char? = null
    var escaped = false
    for (char in body) {
        when {
            escaped -> escaped = false
            quote != null && char == '\\' -> escaped = true
            quote != null && char == quote -> quote = null
            quote != null -> Unit
            char == '"' || char == '\'' -> quote = char
            char == '{' || char == '[' -> if (++depth > 48) throw ImportFileError("O JSON contém níveis demais.")
            char == '}' || char == ']' -> if (--depth < 0) throw ImportFileError("A estrutura JSON é inválida.")
        }
    }
    if (depth != 0 || quote != null) throw ImportFileError("A estrutura JSON está incompleta.")
}

internal class ImportLibraryStore(context: Context) {
    val profiles = context.getSharedPreferences("ouvira_profiles", Context.MODE_PRIVATE)
    private val data = context.getSharedPreferences("ouvira_imported_playlists", Context.MODE_PRIVATE)

    fun activeProfile() = profiles.getString("active", "local") ?: "local"

    fun load(profile: String): List<ImportedPlaylist> = data.getString(profile, null)
        ?.let { ImportBackup.decode(it, includeLocalIds = true) }.orEmpty()

    fun add(profile: String, playlist: ImportedPlaylist): List<ImportedPlaylist> = update(profile) { current ->
        if (current.any { it.id == playlist.id }) current else current + playlist
    }

    fun saveFile(profile: String, draft: ImportedPlaylist, asCopy: Boolean = false): Pair<String, List<ImportedPlaylist>> {
        var id = draft.id
        val lists = update(profile) { current ->
            val existing = if (asCopy) null else current.firstOrNull { it.sameFileTracks(draft) }
            if (existing != null) {
                id = existing.id
                current
            } else {
                if (asCopy || current.any { it.id == id }) id = UUID.randomUUID().toString()
                current + draft.copy(id = id)
            }
        }
        return id to lists
    }

    fun applyComparison(profile: String, comparison: ImportComparison, keepUncertainChoices: Boolean): List<ImportedPlaylist> =
        update(profile) { current ->
            val destination = current.firstOrNull { it.id == comparison.destination.id }
            if (destination != comparison.destination) {
                throw ImportFileError("A playlist salva mudou. Confira uma nova comparação antes de atualizar.")
            }
            val updated = comparison.updated(keepUncertainChoices)
            current.map { if (it.id == updated.id) updated else it }
        }

    fun choose(profile: String, playlistId: String, position: Int, choice: ImportChoice?): List<ImportedPlaylist> =
        update(profile) { current ->
            current.map { list ->
                if (list.id != playlistId) list else list.copy(entries = list.entries.mapIndexed { i, entry ->
                    if (i != position) entry else entry.copy(choice = choice)
                })
            }
        }

    fun restore(profile: String, backup: List<ImportedPlaylist>): List<ImportedPlaylist> = update(profile) { current ->
        val merged = current.toMutableList()
        val contents = current.mapTo(HashSet()) { it.withoutLocalIds() }
        val ids = current.mapTo(HashSet()) { it.id }
        for (list in backup) {
            if (!contents.add(list.withoutLocalIds())) continue
            val id = if (list.id in ids) UUID.randomUUID().toString() else list.id
            ids.add(id)
            merged.add(list.copy(id = id))
        }
        merged
    }

    private fun ImportedPlaylist.withoutLocalIds() = copy(id = "", entries = entries.map { entry ->
        entry.copy(choice = entry.choice?.copy(songId = ""))
    })

    private fun update(profile: String, transform: (List<ImportedPlaylist>) -> List<ImportedPlaylist>): List<ImportedPlaylist> =
        synchronized(writeLock) {
            if (profile != activeProfile()) throw ImportFileError("O perfil mudou. Abra a biblioteca do perfil ativo.")
            val previous = load(profile)
            val lists = transform(previous)
            if (lists != previous) {
                validateImportSize(lists.size, lists.sumOf { it.entries.size })
                val encoded = ImportBackup.encode(lists, includeLocalIds = true)
                if (encoded.toByteArray().size > IMPORT_LIMIT_BYTES) throw ImportFileError("O catálogo importado ultrapassa 8 MB.")
                if (!data.edit().putString(profile, encoded).commit()) throw ImportFileError("Não foi possível salvar as playlists.")
            }
            lists
        }

    private companion object { val writeLock = Any() }
}
