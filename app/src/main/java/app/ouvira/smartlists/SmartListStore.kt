package app.ouvira

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal class SmartListStore(context: Context, private val profileId: String) {
    private val prefs = context.getSharedPreferences("ouvira_smartlists", Context.MODE_PRIVATE)

    val records = prefs.travelChanges(profileId)
        .map { try { read() } catch (_: IOException) { null } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    fun read(): List<SmartList> = try {
        prefs.getString(profileId, null)?.let(::decodeSmartLists).orEmpty()
    } catch (_: JSONException) {
        throw IOException("Não foi possível ler as playlists dinâmicas.")
    } catch (_: ClassCastException) {
        throw IOException("Não foi possível ler as playlists dinâmicas.")
    }

    suspend fun save(previous: SmartList?, name: String, rules: SmartListRules): SmartList =
        withContext(Dispatchers.IO) {
            val label = name.trim()
            require(label.length in 1..SMART_LIST_NAME_LIMIT && rules.isValid())
            synchronized(prefs) {
                val saved = read()
                if (previous != null && previous !in saved) throw staleSmartList()
                val entry = SmartList(previous?.id ?: UUID.randomUUID().toString(), label, rules)
                write(saved.filterNot { it.id == entry.id } + entry)
                entry
            }
        }

    suspend fun delete(entry: SmartList): Unit = withContext(Dispatchers.IO) {
        synchronized(prefs) {
            val saved = read()
            if (entry !in saved) throw staleSmartList()
            write(saved.filterNot { it.id == entry.id })
        }
    }

    private fun write(saved: List<SmartList>) {
        if (!prefs.edit().putString(profileId, encodeSmartLists(saved)).commit()) {
            throw IOException("Não foi possível gravar as playlists dinâmicas.")
        }
    }
}

internal fun staleSmartList() = IOException("Esta playlist mudou. Abra a versão atual e tente novamente.")

private fun encodeSmartLists(records: List<SmartList>): String = JSONObject().put("version", 1)
    .put("lists", JSONArray().apply {
        for ((id, name, rules) in records) {
            put(JSONObject().put("id", id).put("name", name)
                .put("artist", rules.artist).put("album", rules.album).put("query", rules.query)
                .put("favorites", rules.favorites).put("offline", rules.offline)
                .put("recent", rules.recent).put("littleListening", rules.littleListening)
                .put("minMinutes", rules.minMinutes ?: JSONObject.NULL)
                .put("maxMinutes", rules.maxMinutes ?: JSONObject.NULL)
                .put("origin", rules.origin.name).put("order", rules.order.name).put("limit", rules.limit))
        }
    }).toString()

private fun decodeSmartLists(text: String): List<SmartList> {
    val root = JSONObject(text)
    if (root.getInt("version") != 1) throw JSONException("Versão incompatível")
    val lists = root.getJSONArray("lists")
    val ids = HashSet<String>()
    return List(lists.length()) { index ->
        val value = lists.getJSONObject(index)
        val id = value.getString("id")
        val name = value.getString("name")
        val rules = SmartListRules(
            artist = value.getString("artist"),
            album = value.getString("album"),
            query = value.getString("query"),
            favorites = value.getBoolean("favorites"),
            offline = value.getBoolean("offline"),
            recent = value.getBoolean("recent"),
            littleListening = value.getBoolean("littleListening"),
            minMinutes = value.nullableInt("minMinutes"),
            maxMinutes = value.nullableInt("maxMinutes"),
            origin = value.enumEntry("origin"),
            order = value.enumEntry("order"),
            limit = value.getInt("limit")
        )
        if (id.isBlank() || !ids.add(id) || name.trim().length !in 1..SMART_LIST_NAME_LIMIT || !rules.isValid()) {
            throw JSONException("Playlist inválida")
        }
        SmartList(id, name, rules)
    }.sortedWith(compareBy<SmartList> { it.name.folded() }.thenBy { it.id })
}

private fun JSONObject.nullableInt(key: String): Int? =
    if (get(key) == JSONObject.NULL) null else getInt(key)

private inline fun <reified T : Enum<T>> JSONObject.enumEntry(key: String): T {
    val name = getString(key)
    return enumValues<T>().firstOrNull { it.name == name } ?: throw JSONException("Regra desconhecida")
}
