package app.ouvira

import android.content.Context
import android.content.UriPermission
import android.net.Uri
import android.provider.DocumentsContract as Docs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Suggestions dismissed by one profile. Never touches songs, playlists or files. */
internal class DuplicateStore(context: Context, private val profileId: String) {
    private val prefs = context.getSharedPreferences("ouvira_duplicates", Context.MODE_PRIVATE)

    /** Emits null when the saved decisions cannot be read. */
    val changes = prefs.travelChanges(profileId)
        .map { try { read() } catch (_: IOException) { null } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    fun read(): IgnoredDuplicates = try {
        prefs.getString(profileId, null)?.let(::decode) ?: IgnoredDuplicates()
    } catch (_: JSONException) {
        throw IOException("Não foi possível ler as sugestões ignoradas.")
    } catch (_: ClassCastException) {
        throw IOException("Não foi possível ler as sugestões ignoradas.")
    }

    suspend fun ignore(group: DuplicateGroup) = update { it.ignore(group) }
    suspend fun restore(group: DuplicateGroup) = update { it.restore(group) }

    // Reads first: unreadable decisions are reported instead of being replaced.
    private suspend fun update(change: (IgnoredDuplicates) -> IgnoredDuplicates): Unit = withContext(Dispatchers.IO) {
        synchronized(prefs) {
            if (!prefs.edit().putString(profileId, encode(change(read()))).commit())
                throw IOException("Não foi possível gravar esta escolha.")
        }
    }

    private fun encode(value: IgnoredDuplicates) = JSONObject().put("version", 1).put("ignored",
        JSONArray(value.sets.map { set -> JSONArray(set.sorted()) })).toString()

    private fun decode(text: String): IgnoredDuplicates {
        val root = JSONObject(text)
        if (root.getInt("version") != 1) throw JSONException("Versão incompatível")
        val saved = root.getJSONArray("ignored")
        return IgnoredDuplicates((0 until saved.length()).mapTo(LinkedHashSet()) { i ->
            val set = saved.getJSONArray(i)
            (0 until set.length()).mapTo(HashSet()) { set.getString(it) }
        })
    }
}

private val deviceAuthorities = setOf("com.android.externalstorage.documents", "com.android.providers.media.documents", "media")

/** Other providers may download the file when it is opened. */
internal fun Song.onThisDevice(): Boolean {
    if (!offline) return false
    val uri = Uri.parse(local)
    return uri.scheme == "file" || (uri.scheme == "content" && uri.authority in deviceAuthorities)
}

internal fun DuplicateGroup.canCompareContent() = !reason.exact &&
    songs.filter { it.fresh && it.onThisDevice() }.distinctBy { documentKey(it.local) }.size > 1

private fun List<UriPermission>.reads(uri: Uri) = any { grant ->
    grant.isReadPermission && (grant.uri == uri || (Docs.isTreeUri(grant.uri) &&
        uri.authority == grant.uri.authority && uri.pathSegments.size > grant.uri.pathSegments.size &&
        uri.pathSegments.take(grant.uri.pathSegments.size) == grant.uri.pathSegments))
}

internal suspend fun sha256(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    while (true) {
        currentCoroutineContext().ensureActive()
        val size = input.read(buffer)
        if (size < 0) break
        digest.update(buffer, 0, size)
    }
    return digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
}

internal class DuplicateLibrary(private val app: Ouvira, private val profile: ProfileLibrary) {
    val store = DuplicateStore(app, profile.id)
    private val active get() = app.profiles.active === profile

    /** Checks permissions and local files only. The Drive is not contacted. */
    suspend fun find(): List<DuplicateGroup> = withContext(Dispatchers.IO) {
        if (!active) return@withContext emptyList()
        val context = currentCoroutineContext()
        val account = app.readOptionsFor(profile.id).driveAccount
        val grants = app.contentResolver.persistedUriPermissions
        val rows = profile.db.dao().visibleRows().filter { context.ensureActive(); app.permits(it) }
        val groups = findDuplicates(rows) { song ->
            context.ensureActive()
            when {
                song.onThisDevice() && profile.files.readable(song.local) -> true
                song.offline && !song.onThisDevice() && grants.reads(Uri.parse(song.local)) -> true
                !song.cloud || song.trashed -> false
                song.remote.startsWith("content:") -> grants.reads(Uri.parse(song.remote))
                else -> song.source.startsWith("drive:") && account.isNotBlank() && song.email() == account
            }
        }
        if (active) groups else emptyList()
    }

    /** Reads only complete files stored on this device. Files that changed or cannot be read are left out. */
    suspend fun hash(group: DuplicateGroup): Map<String, FileHash> = withContext(Dispatchers.IO) {
        val read = HashMap<String, String>()
        val result = HashMap<String, FileHash>()
        for (song in group.songs) {
            currentCoroutineContext().ensureActive()
            if (!song.fresh || !song.onThisDevice() || !unchanged(song)) continue
            val key = documentKey(song.local)
            val sum = read[key] ?: try {
                app.contentResolver.openInputStream(Uri.parse(song.local))?.use { sha256(it) }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            } ?: continue
            read[key] = sum
            if (unchanged(song)) result[song.id] = FileHash(song.local, song.revision, sum)
        }
        result
    }

    private suspend fun unchanged(shown: Song): Boolean {
        if (!active) return false
        val song = profile.db.dao().find(shown.id) ?: return false
        return !song.hidden && song.fresh && song.local == shown.local && song.revision == shown.revision && app.permits(song)
    }
}
