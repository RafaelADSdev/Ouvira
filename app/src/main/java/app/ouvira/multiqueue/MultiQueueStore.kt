package app.ouvira

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

private val damagedMessage = "As filas salvas não puderam ser lidas. Nada foi alterado."
private val saveMessage = "Não foi possível gravar as filas. Tente de novo."

// Um arquivo JSON por perfil em noBackupFilesDir/ouvira-multiqueue. Fica fora do Room para
// não mexer no banco de cada perfil nem misturar com as sessões salvas.
// Dados ilegíveis são preservados: nenhuma gravação os sobrescreve.
internal class MultiQueueStore(context: Context, val profileId: String) {
    private val file = AtomicFile(multiQueueFile(context, profileId))

    fun read(): MultiQueueState = synchronized(lock) { readLocked() }

    // Lê, aplica a regra e grava dentro do mesmo bloqueio. Se a regra recusar, nada é gravado.
    suspend fun change(rule: (MultiQueueState) -> MultiQueueState): MultiQueueState =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val before = readLocked()
                val after = rule(before)
                if (after != before) writeLocked(after)
                after
            }
        }

    private fun readLocked(): MultiQueueState {
        val raw = try {
            readRaw()
        } catch (_: IOException) {
            throw IOException(damagedMessage)
        }
        if (raw == null) return MultiQueueState()
        return try {
            decodeMultiQueueState(raw)
        } catch (_: Exception) {
            throw IOException(damagedMessage)
        }
    }

    private fun readRaw(): String? = try {
        file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: FileNotFoundException) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw IOException(damagedMessage)
        null
    }

    private fun writeLocked(state: MultiQueueState) {
        val parent = file.baseFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException(saveMessage)
        val output = try {
            file.startWrite()
        } catch (_: IOException) {
            throw IOException(saveMessage)
        }
        try {
            output.write(encodeMultiQueueState(state).toByteArray(Charsets.UTF_8))
            output.fd.sync()
            file.finishWrite(output)
        } catch (_: Exception) {
            file.failWrite(output)
            throw IOException(saveMessage)
        }
        if (readLocked() != state) throw IOException(saveMessage)
    }

    private companion object {
        val lock = Any()
    }
}

internal fun multiQueueFile(context: Context, profileId: String): File {
    require(profileId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Perfil inválido" }
    return File(File(context.noBackupFilesDir, "ouvira-multiqueue"), "$profileId.json")
}

internal fun encodeMultiQueueState(state: MultiQueueState): String = JSONObject()
    .put("version", 1)
    .put("active", state.active ?: JSONObject.NULL)
    .put("queues", JSONArray().apply {
        state.queues.forEach { record ->
            put(
                JSONObject()
                    .put("id", record.id)
                    .put("name", record.name)
                    .put("savedAt", record.savedAt)
                    .put("automatic", record.automatic)
                    .put("current", record.queue.current)
                    .put("position", record.queue.position)
                    .put("shuffle", record.queue.shuffle)
                    .put("repeat", record.queue.repeat)
                    .put("ids", record.queue.ids.toJsonArray())
                    .put("localOnlyIds", record.queue.localOnlyIds.toJsonArray())
            )
        }
    })
    .toString()

internal fun decodeMultiQueueState(text: String): MultiQueueState {
    val root = JSONObject(text)
    require(root.getInt("version") == 1) { "Versão incompatível" }
    val active = if (root.isNull("active")) null else root.getString("active")
    val values = root.getJSONArray("queues")
    val records = List(values.length()) { index -> decodeNamedQueue(values.getJSONObject(index)) }
    require(records.map { it.id }.distinct().size == records.size) { "Id repetido" }
    require(records.map { it.name.folded() }.distinct().size == records.size) { "Nome repetido" }
    require(active == null || records.any { it.id == active }) { "Fila ativa inexistente" }
    return MultiQueueState(active, records)
}

private fun decodeNamedQueue(value: JSONObject): NamedQueue {
    val id = value.getString("id")
    val name = value.getString("name")
    require(id.isNotBlank() && cleanMultiQueueName(name) == name) { "Nome inválido" }
    val queue = Checkpoint(
        ids = value.getJSONArray("ids").strings(),
        current = value.getInt("current"),
        position = value.getLong("position"),
        shuffle = value.getBoolean("shuffle"),
        repeat = value.getInt("repeat"),
        localOnlyIds = value.getJSONArray("localOnlyIds").strings(),
    )
    require(storabilityProblem(queue) == null) { "Fila inválida" }
    return NamedQueue(id, name, value.getLong("savedAt"), queue, value.getBoolean("automatic"))
}

private fun List<String>.toJsonArray(): JSONArray = JSONArray().also { array ->
    forEach { array.put(it) }
}

private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
