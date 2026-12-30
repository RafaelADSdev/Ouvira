package app.ouvira

import android.content.Context
import android.content.UriPermission
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract as Docs
import app.ouvira.access.AccessStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private const val DEVICE_DOCUMENTS = "com.android.externalstorage.documents"
private const val DRIVE_DOCUMENTS = "com.google.android.apps.docs.storage"
private val localAuthorities = setOf(DEVICE_DOCUMENTS, "com.android.providers.media.documents", "media")
internal const val STORAGE_MIB = 1024L * 1024
internal val storageReserves = listOf(0L, 256L, 512L, 1024L, 2048L, 4096L).map { it * STORAGE_MIB }

internal class StoragePreferences(app: Ouvira, private val profile: ProfileLibrary) {
    private val preferences = app.getSharedPreferences("ouvira_storage", Context.MODE_PRIVATE)
    fun reserve() = preferences.getLong(profile.id, 512 * STORAGE_MIB)
    fun reserve(bytes: Long) = preferences.edit().putLong(profile.id, bytes).apply()
}

internal data class StorageDestination(val uri: String, val label: String, val freeBytes: Long?)

internal data class StorageSource(
    val key: String,
    val source: Source,
    val provider: String,
    val status: String,
    val count: Int,
    val canRefresh: Boolean,
    val needsAttention: Boolean = false,
    val driveOffline: Boolean = false
)

internal data class StorageSnapshot(
    val destination: StorageDestination,
    val sources: List<StorageSource>,
    val queue: List<String>,
    val favorites: List<String>,
    val tracks: Map<String, StorageTrack>,
    val songs: Map<String, Song>,
    val pendingSizes: List<Long>
) {
    fun estimate(selection: StorageSelection, reserve: Long): StorageEstimate =
        estimateStorage(
            selection.ids(queue, favorites), tracks,
            storageBudget(destination.freeBytes, reserve, pendingSizes)
        )
}

private fun List<UriPermission>.allows(uri: Uri, write: Boolean = false): Boolean =
    any { grant ->
        grant.isReadPermission && (!write || grant.isWritePermission) &&
            (uri == grant.uri || (Docs.isTreeUri(grant.uri) && uri.authority == grant.uri.authority &&
                uri.pathSegments.size > grant.uri.pathSegments.size &&
                uri.pathSegments.take(grant.uri.pathSegments.size) == grant.uri.pathSegments))
    }

@Suppress("DEPRECATION")
internal fun Ouvira.storageVolumeRoot(tree: Uri): File? {
    if (tree.authority != DEVICE_DOCUMENTS || !Docs.isTreeUri(tree)) return null
    val id = Docs.getTreeDocumentId(tree).substringBefore(':')
    if (id == "primary") return Environment.getExternalStorageDirectory()
        .takeIf { Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED }

    val storage = getSystemService(StorageManager::class.java)
    if (Build.VERSION.SDK_INT >= 30) {
        return storage.storageVolumes.firstOrNull {
            it.uuid.equals(id, ignoreCase = true) && it.state == Environment.MEDIA_MOUNTED
        }?.directory
    }
    return getExternalFilesDirs(null).filterNotNull().firstNotNullOfOrNull { directory ->
        val volume = storage.getStorageVolume(directory)
        if (volume?.uuid.equals(id, ignoreCase = true) && volume?.state == Environment.MEDIA_MOUNTED) {
            directory.path.substringBefore("/Android/data/", "").takeIf { it.isNotEmpty() }?.let(::File)
        } else null
    }
}

internal fun Ouvira.acceptStorageDestination(uri: Uri): Boolean {
    if (runCatching { storageVolumeRoot(uri) }.getOrNull() == null) return false
    contentResolver.retain(uri, write = true)
    return inspectDestination(uri.toString(), contentResolver.persistedUriPermissions).freeBytes != null
}

private fun Ouvira.inspectDestination(value: String, grants: List<UriPermission>): StorageDestination {
    if (value.isEmpty()) return StorageDestination(value, "Escolha uma pasta neste aparelho", null)
    val uri = Uri.parse(value)
    val root = runCatching { storageVolumeRoot(uri) }.getOrNull()
    val id = runCatching { Docs.getTreeDocumentId(uri) }.getOrNull().orEmpty()
    val label = id.substringAfter(':').substringAfterLast('/').ifBlank { "Pasta de destino" }
    if (root == null || !grants.allows(uri, write = true)) return StorageDestination(value, label, null)
    val free = runCatching {
        val writable = contentResolver.query(treeRoot(uri), arrayOf(Docs.Document.COLUMN_FLAGS), null, null, null)
            ?.use { it.moveToFirst() && it.getInt(0) and Docs.Document.FLAG_DIR_SUPPORTS_CREATE != 0 } == true
        if (writable) StatFs(root.path).availableBytes else null
    }.getOrNull()
    return StorageDestination(value, label, free)
}

@Suppress("DEPRECATION")
private fun Ouvira.providerLabel(uri: Uri): String {
    val authority = uri.authority.orEmpty()
    if (authority in localAuthorities) return "Aparelho"
    if (authority == DRIVE_DOCUMENTS) return "Google Drive pelo seletor"
    if (authority.isEmpty()) return "Seletor do Android"
    val provider = packageManager.resolveContentProvider(authority, 0)
    val name = when (provider?.packageName) {
        "com.microsoft.skydrive" -> "OneDrive"
        "com.dropbox.android" -> "Dropbox"
        "com.google.android.apps.docs" -> "Google Drive"
        else -> provider?.applicationInfo?.loadLabel(packageManager)?.toString().orEmpty()
            .takeUnless { it == provider?.packageName }
    }
    return if (name.isNullOrBlank()) "Seletor do Android" else "$name pelo seletor"
}

private fun Song.storageUri() = Uri.parse(remote.takeIf { it.startsWith("content:") } ?: local)

private fun Ouvira.canReadDeviceFolder(uri: Uri): Boolean = runCatching {
    contentResolver.query(treeRoot(uri), arrayOf(Docs.Document.COLUMN_DOCUMENT_ID), null, null, null)
        ?.use { it.moveToFirst() } == true
}.getOrDefault(false)

private fun Ouvira.storageSources(
    sources: List<Source>,
    songs: List<Song>,
    options: Options,
    grants: List<UriPermission>,
    connected: Boolean
): List<StorageSource> {
    val bySource = songs.groupBy { it.source }
    return sources.flatMap { source ->
        val tracks = bySource[source.id].orEmpty()
        when {
            source.driveId.isNotEmpty() -> {
                val accountMatches = source.id.startsWith("drive:${options.driveAccount}:") &&
                    options.driveAccount.isNotBlank()
                val status = when {
                    !accountMatches -> "Reconecte a conta Google desta pasta"
                    !connected -> "Sem internet"
                    else -> "Conta vinculada · acesso verificado ao abrir a pasta"
                }
                listOf(StorageSource(source.id, source, "Google Drive", status, tracks.size, false,
                    needsAttention = !accountMatches || !connected, driveOffline = !connected))
            }
            source.id == deviceMusic.id -> {
                val granted = canReadAudio()
                val status = if (granted) "Detecção automática ativa" else "Acesso ao áudio necessário"
                listOf(StorageSource(source.id, source, "Celular", status, tracks.size, granted, needsAttention = !granted))
            }
            source.id == "manual" -> tracks.groupBy { it.storageUri().authority }.map { (authority, rows) ->
                val granted = rows.count { grants.allows(it.storageUri()) }
                val status = when {
                    granted == 0 -> "Selecione novamente os arquivos"
                    granted < rows.size -> "$granted de ${rows.size} arquivos com permissão salva"
                    else -> "Permissões salvas · disponibilidade depende do provedor"
                }
                StorageSource("manual:$authority", source, providerLabel(rows.first().storageUri()), status, rows.size, false,
                    needsAttention = granted < rows.size)
            }
            else -> {
                val uri = Uri.parse(source.id)
                val granted = grants.allows(uri)
                val unavailable = granted && uri.authority == DEVICE_DOCUMENTS && !canReadDeviceFolder(uri)
                val status = when {
                    !granted -> "Selecione novamente a pasta"
                    uri.authority != DEVICE_DOCUMENTS -> "Permissão salva · disponibilidade depende do provedor"
                    unavailable -> "Pasta indisponível neste aparelho"
                    else -> "Pasta acessível neste aparelho"
                }
                listOf(StorageSource(source.id, source, providerLabel(uri), status, tracks.size, granted,
                    needsAttention = !granted || unavailable))
            }
        }
    }
}

internal suspend fun Ouvira.storageSnapshot(
    profile: ProfileLibrary, queued: List<String>, current: Int, sources: List<Source>
): StorageSnapshot = withContext(Dispatchers.IO) {
    val dao = profile.db.dao()
    val options = readOptionsFor(profile.id)
    val policy = AccessStore.get(this@storageSnapshot).state.value
    val now = System.currentTimeMillis()
    val allRows = dao.visibleRows()
    val allowed = allRows.filter { policy.permits(profile.id, it, now) && FamilyGate.allows(this@storageSnapshot, profile.id, it, now) }
    val index = LibraryIndex(allowed)
    val raw = allRows.associateBy { it.id }
    val grants = contentResolver.persistedUriPermissions
    val pending = dao.transfers().first().filter { it.error.isBlank() }.mapNotNull { raw[it.id] }
        .filter { it.cloud && !it.trashed && !it.fresh }
    val pendingIds = index.ids(pending.map { it.id }).toSet()
    val queue = index.ids(storageQueueOrder(queued, current))
    val favorites = index.songs.filter { it.favorite }.map { it.id }
    val rowsByCanonical = allowed.groupBy { index.byId[it.id]?.id }
    val connected = online()
    val readable = mutableMapOf<String, Boolean>()
    fun onDevice(song: Song): Boolean = song.offline && Uri.parse(song.local).authority in localAuthorities &&
        readable.getOrPut(song.local) { profile.files.readable(song.local) }
    val tracks = (queue + favorites).distinct().mapNotNull { id ->
        currentCoroutineContext().ensureActive()
        val song = index.byId[id]
        if (song == null) {
            return@mapNotNull if (id in raw) StorageTrack(id, StorageTrackState.BLOCKED, -1) else null
        }
        val related = rowsByCanonical[id].orEmpty()
        val providerCopy = related.any { row ->
            row.cloud && row.offline && Uri.parse(row.local).let { uri ->
                uri.authority !in localAuthorities && grants.allows(uri)
            }
        }
        val state = when {
            related.any(::onDevice) -> StorageTrackState.LOCAL
            id in pendingIds -> StorageTrackState.PENDING
            !policy.permits(profile.id, song, now, download = true) -> StorageTrackState.BLOCKED
            song.trashed -> StorageTrackState.RECONNECT
            providerCopy -> StorageTrackState.PROVIDER
            song.fresh && song.cloud -> StorageTrackState.RECONNECT
            !song.cloud && song.storageUri().authority in localAuthorities -> StorageTrackState.RECONNECT
            !song.cloud -> if (grants.allows(song.storageUri())) StorageTrackState.PROVIDER else StorageTrackState.RECONNECT
            song.remote.startsWith("content:") && song.storageUri().authority != DRIVE_DOCUMENTS -> StorageTrackState.PROVIDER
            song.remote.startsWith("content:") -> if (grants.allows(song.storageUri())) StorageTrackState.DOWNLOAD
                else StorageTrackState.RECONNECT
            !song.source.startsWith("drive:") -> StorageTrackState.PROVIDER
            options.driveAccount.isBlank() || song.email() != options.driveAccount -> StorageTrackState.RECONNECT
            else -> StorageTrackState.DOWNLOAD
        }
        StorageTrack(id, state, song.bytes)
    }.associateBy { it.id }
    StorageSnapshot(
        inspectDestination(options.target, grants), storageSources(sources, allowed, options, grants, connected),
        queue, favorites, tracks, index.byId, pending.map { it.bytes }
    )
}
