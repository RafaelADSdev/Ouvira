package app.ouvira

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract as Docs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private fun Ouvira.travelPreferences(name: String) = getSharedPreferences(name, Context.MODE_PRIVATE)

internal fun SharedPreferences.travelChanges(entry: String): Flow<Unit> = callbackFlow {
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == entry) trySend(Unit)
    }
    registerOnSharedPreferenceChangeListener(listener)
    trySend(Unit)
    awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
}.conflate()

internal class TravelPreferences(app: Ouvira, private val profile: ProfileLibrary) {
    private val preferences = app.travelPreferences("ouvira_travel")
    val changes = preferences.travelChanges(profile.id)

    fun followed(): Set<TravelSelection> = preferences.getStringSet(profile.id, emptySet()).orEmpty().mapNotNull { key ->
        when {
            key.startsWith("mix:") -> TravelSelection(TravelKind.MIX, key.removePrefix("mix:"))
            key.startsWith("import:") -> TravelSelection(TravelKind.IMPORTED, key.removePrefix("import:"))
            else -> null
        }
    }.toSet()

    fun setFollowing(selection: TravelSelection, enabled: Boolean) {
        if (!selection.isPlaylist) return
        val lists = followed().toMutableSet()
        if (enabled) lists.add(selection) else lists.remove(selection)
        val stored = lists.mapTo(LinkedHashSet()) { (kind, id) ->
            (if (kind == TravelKind.MIX) "mix:" else "import:") + id
        }
        preferences.edit().putStringSet(profile.id, stored).apply()
    }

    fun clear() = preferences.edit().remove(profile.id).apply()
}

internal fun Ouvira.travelImportChanges(profile: ProfileLibrary) =
    travelPreferences("ouvira_imported_playlists").travelChanges(profile.id)

internal fun Ouvira.travelStorageChanges(profile: ProfileLibrary) =
    travelPreferences("ouvira_storage").travelChanges(profile.id)

internal fun Ouvira.travelProfileChanges() = travelPreferences("ouvira_profiles").travelChanges("active")

private const val PHONE_DOCUMENTS = "com.android.externalstorage.documents"
private val phoneAuthorities = setOf(PHONE_DOCUMENTS, "com.android.providers.media.documents", "media")

internal fun ProfileLibrary.travelLocal(song: Song): String? {
    if (song.hidden || !song.offline) return null
    val uri = Uri.parse(song.local)
    val onDevice = uri.scheme == "file" || (uri.scheme == "content" && uri.authority in phoneAuthorities)
    return song.local.takeIf { onDevice && files.readable(it) }
}

internal data class TravelSnapshot(
    val playlists: List<TravelPlaylist>,
    val plan: TravelPlan,
    val destination: String,
    val writable: Boolean,
    val spaceAfterReserve: Long?,
    val budget: Long?,
    val pendingUnmeasured: Boolean
) {
    fun withinBudget() = if (writable) plan.withinBudget(budget) else emptyList()
    fun unverified() = if (writable && !pendingUnmeasured) plan.unverifiedDownload(budget, spaceAfterReserve) else null
}

internal suspend fun Ouvira.readTravel(
    profile: ProfileLibrary,
    selections: Set<TravelSelection>,
    queue: List<String> = emptyList(),
    current: Int = 0,
    automatic: Boolean = false
): TravelSnapshot? = withContext(Dispatchers.IO) {
    if (profiles.active !== profile) return@withContext null
    val dao = profile.db.dao()
    val options = readOptionsFor(profile.id)
    val index = personalIndex()
    val imports = try {
        ImportLibraryStore(this@readTravel).load(profile.id)
    } catch (_: org.json.JSONException) {
        emptyList()
    } catch (_: ImportFileError) {
        emptyList()
    }
    val catalog = TravelCatalog(index, dao.lists().first(), imports, FamilyGate.isProtected(this@readTravel, profile.id))
    val songs = selections.sortedWith(compareBy({ it.kind }, { it.id })).flatMap { catalog.songs(it, queue, current) }
    val grants = contentResolver.persistedUriPermissions
    val readable = HashMap<String, Boolean>()
    val plan = planTravel(songs, index, dao.allJobs(), automatic,
        playable = { song ->
            permits(song) && readable.getOrPut(song.local) { profile.travelLocal(song) != null }
        },
        downloadable = { song ->
            song.cloud && !song.trashed && !song.fresh && permits(song, download = true) &&
                if (song.remote.startsWith("content:")) {
                    val uri = Uri.parse(song.remote)
                    grants.any { grant ->
                        grant.isReadPermission && (grant.uri == uri || (Docs.isTreeUri(grant.uri) &&
                            uri.authority == grant.uri.authority && uri.pathSegments.size > grant.uri.pathSegments.size &&
                            uri.pathSegments.take(grant.uri.pathSegments.size) == grant.uri.pathSegments))
                    }
                } else {
                    song.source.startsWith("drive:") && options.driveAccount.isNotBlank() && options.driveAccount == song.email()
                }
        }
    )
    val target = Uri.parse(options.target)
    val writable = target.authority == PHONE_DOCUMENTS && Docs.isTreeUri(target) &&
        grants.any { it.uri == target && it.isReadPermission && it.isWritePermission } && runCatching {
            contentResolver.query(treeRoot(target), arrayOf(Docs.Document.COLUMN_FLAGS), null, null, null)?.use { row ->
                row.moveToFirst() && row.getInt(0) and Docs.Document.FLAG_DIR_SUPPORTS_CREATE != 0
            } == true
        }.getOrDefault(false)
    // Share the destination measurement and pending-byte accounting with Storage.
    val storage = if (writable && plan.candidates.isNotEmpty()) storageSnapshot(profile, emptyList(), 0, emptyList()) else null
    if (profiles.active !== profile || (storage != null && storage.destination.uri != options.target)) return@withContext null
    val reserve = StoragePreferences(this@readTravel, profile).reserve().coerceAtLeast(0)
    val free = storage?.destination?.freeBytes
    val pending = storage?.pendingSizes.orEmpty()
    TravelSnapshot(if (automatic) emptyList() else catalog.playlists(), plan, options.target, writable,
        storageBudget(free, reserve, emptyList()), storageBudget(free, reserve, pending), pending.any { it <= 0 })
}

// Start once after profiles.active refers to this profile, using its lifetime scope.
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Ouvira.watchTravel(profile: ProfileLibrary, scope: CoroutineScope) {
    val preferences = TravelPreferences(this, profile)
    scope.launch {
        preferences.changes.map { preferences.followed() }.distinctUntilChanged().flatMapLatest { followed ->
            if (followed.isEmpty()) emptyFlow()
            else merge(
                profile.library.filter { it !== loadingLibrary }.map { Unit },
                profile.db.dao().lists().map { Unit },
                profile.db.dao().transfers().map { Unit },
                profile.options.map { Unit },
                travelImportChanges(profile), travelStorageChanges(profile)
            )
        }.conflate().collect {
            if (profiles.active !== profile) return@collect
            try {
                profiles.work.withLock {
                    val followed = preferences.followed()
                    if (profiles.active !== profile || followed.isEmpty()) return@withLock
                    val latest = readTravel(profile, followed, automatic = true) ?: return@withLock
                    val candidates = latest.withinBudget().filter { profile.db.dao().pendingDownload(it.id) != null }
                    if (candidates.isNotEmpty() && preferences.followed() == followed &&
                        readOptionsFor(profile.id).target == latest.destination) {
                        queue(candidates, manual = false)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                android.util.Log.w("Ouvira", "Modo Viagem: atualização indisponível")
            }
        }
    }
}
