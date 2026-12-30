package app.ouvira

import android.content.ContentResolver
import android.content.UriPermission
import android.database.ContentObserver
import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract as Docs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val LOCAL_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
internal const val WATCHED_FOLDER_DEBOUNCE_MS = 450L
internal const val WATCHED_FOLDER_MAX_WAIT_MS = 2_000L
internal const val WATCHED_FOLDER_PERIODIC_MS = 60_000L

private val partialExtensions = setOf(
    "part", "tmp", "temp", "crdownload", "opdownload", "download", "downloading",
    "partial", "incomplete", "aria2", "ytdl", "filepart", "bak", "swp", "swo",
    "lock", "lck", "!ut", "bc!"
)
private val numberedPartialSuffix = Regex("""\.(?:part|tmp)\d+$""")

/**
 * Filters out empty, hidden, Ouvira temporary (`.ouvira-`) and common partial/temp files.
 * Intended to be combined with [audio] when scanning local SAF folders.
 */
internal fun isFinishedAudioFile(name: String, bytes: Long): Boolean {
    if (bytes <= 0L) return false
    val trimmed = name.trim()
    if (trimmed.isEmpty() || trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.endsWith('~')) {
        return false
    }
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith(".ouvira-")) return false
    val ext = lower.substringAfterLast('.', "")
    if (ext in partialExtensions) return false
    return !numberedPartialSuffix.containsMatchIn(lower)
}

internal fun isLocalSafSource(source: Source): Boolean {
    if (source.driveId.isNotBlank()) return false
    if (source.id == deviceMusic.id || source.id == "manual" || source.id.startsWith("drive:")) return false
    val uri = runCatching { source.id.toUri() }.getOrNull() ?: return false
    return uri.scheme == ContentResolver.SCHEME_CONTENT &&
        uri.authority == LOCAL_DOCUMENTS_AUTHORITY &&
        Docs.isTreeUri(uri) &&
        uri.pathSegments.size == 2 &&
        runCatching { Docs.getTreeDocumentId(uri) }.getOrNull()?.isNotBlank() == true
}

internal fun localSafSources(sources: List<Source>): List<Source> =
    sources.filter(::isLocalSafSource).distinctBy { it.id }

internal fun alternativeGrant(song: Song, candidates: List<Source>, readable: (String) -> Boolean): Song? {
    val current = song.local.toUri()
    if (current.authority != LOCAL_DOCUMENTS_AUTHORITY) return null
    val doc = runCatching { Docs.getDocumentId(current) }.getOrNull() ?: return null
    for (candidate in candidates) {
        if (!isLocalSafSource(candidate)) continue
        val tree = candidate.id.toUri()
        val root = Docs.getTreeDocumentId(tree) + "/"
        if (!doc.startsWith(root)) continue
        val uri = Docs.buildDocumentUriUsingTree(tree, doc).toString()
        if (readable(uri)) {
            val subfolder = doc.removePrefix(root).substringBeforeLast('/', "")
            val path = if (subfolder.isEmpty()) candidate.name else candidate.name + "/" + subfolder
            return song.copy(source = candidate.id, folder = path, local = uri)
        }
    }
    return null
}

internal fun isTreeReadGranted(grants: List<UriPermission>, tree: Uri): Boolean =
    grants.any { it.isReadPermission && it.uri == tree }

internal fun registerSafObserver(
    resolver: ContentResolver,
    tree: Uri,
    observer: ContentObserver
): Boolean = registerSafObserver(tree, observer) { uri, notifyForDescendants, target ->
    resolver.registerContentObserver(uri, notifyForDescendants, target)
}

internal fun registerSafObserver(
    tree: Uri,
    observer: ContentObserver,
    register: (Uri, Boolean, ContentObserver) -> Unit
): Boolean {
    val candidates = buildList {
        add(tree)
        runCatching { Docs.buildChildDocumentsUriUsingTree(tree, Docs.getTreeDocumentId(tree)) }
            .getOrNull()?.let(::add)
    }
    for (uri in candidates) {
        try {
            register(uri, true, observer)
            return true
        } catch (_: SecurityException) {
        } catch (_: IllegalArgumentException) {
        }
    }
    return false
}

/**
 * Coalesces bursts of folder notifications, serializes scans under [lock],
 * and re-validates session eligibility, source membership and permissions before each sync.
 */
internal class WatchedFolderCoordinator(
    private val lock: Mutex,
    private val allowed: () -> Boolean,
    private val currentSources: () -> List<Source>,
    private val hasAccess: (Source) -> Boolean,
    private val syncSource: suspend (Source) -> Unit,
    private val onSuccess: (Source) -> Unit = {},
    private val onError: (Source, Throwable) -> Unit = { _, _ -> },
    private val debounceMs: Long = WATCHED_FOLDER_DEBOUNCE_MS,
    private val maxWaitMs: Long = WATCHED_FOLDER_MAX_WAIT_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    awaitBurst: (suspend (timeoutMs: Long) -> Boolean)? = null
) {
    private val stateLock = Any()
    private val dirty = LinkedHashSet<String>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val waitForMore: suspend (Long) -> Boolean = awaitBurst ?: { timeoutMs ->
        withTimeoutOrNull(timeoutMs) { signal.receive() } != null
    }

    fun request(id: String) {
        if (!allowed()) return
        synchronized(stateLock) {
            dirty.add(id)
            signal.trySend(Unit)
        }
    }

    fun request(ids: Collection<String>) {
        if (ids.isEmpty() || !allowed()) return
        synchronized(stateLock) {
            dirty.addAll(ids)
            signal.trySend(Unit)
        }
    }

    fun forget(id: String) {
        synchronized(stateLock) {
            dirty.remove(id)
        }
    }

    fun clear() {
        synchronized(stateLock) {
            dirty.clear()
            signal.tryReceive()
        }
    }

    private fun hasPending(): Boolean = synchronized(stateLock) { dirty.isNotEmpty() }

    private fun drain(): List<String> = synchronized(stateLock) {
        signal.tryReceive()
        if (dirty.isEmpty()) emptyList() else dirty.toList().also { dirty.clear() }
    }

    private suspend fun awaitQuietWindow() {
        val started = nowMs()
        while (true) {
            currentCoroutineContext().ensureActive()
            val elapsed = (nowMs() - started).coerceAtLeast(0L)
            val maxRemaining = maxWaitMs - elapsed
            if (maxRemaining <= 0L) return
            val window = minOf(debounceMs, maxRemaining)
            if (window <= 0L || !waitForMore(window)) return
        }
    }

    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            signal.receive()
            if (!allowed()) {
                clear()
                continue
            }
            awaitQuietWindow()
            if (!allowed()) {
                clear()
                continue
            }
            if (!hasPending()) continue
            lock.withLock {
                currentCoroutineContext().ensureActive()
                if (!allowed()) {
                    clear()
                    return@withLock
                }
                val batch = drain()
                if (batch.isEmpty()) return@withLock
                val activeById = localSafSources(currentSources()).associateBy { it.id }
                for (id in batch) {
                    currentCoroutineContext().ensureActive()
                    if (!allowed()) {
                        clear()
                        return@withLock
                    }
                    val source = activeById[id] ?: continue
                    if (!hasAccess(source)) continue
                    try {
                        syncSource(source)
                        if (allowed()) onSuccess(source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SecurityException) {
                        if (allowed()) onError(source, e)
                    } catch (e: IOException) {
                        if (allowed()) onError(source, e)
                    }
                }
            }
        }
    }
}

/**
 * Watches only user-selected local SAF folders from [LibraryModel.sources].
 * Refreshes on resume (including offline), observes provider changes without broad permissions,
 * falls back to periodic foreground checks, and stops on closed sessions or protected profiles.
 */
@Composable
internal fun WatchAudioFolders(vm: LibraryModel) {
    val app = vm.app
    val profile = remember(vm) { app.profiles.active }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val resolver = app.contentResolver

    fun allowed(): Boolean =
        profile === app.profiles.active &&
            vm.dao === profile.db.dao() &&
            !FamilyGate.isProtected(app, profile.id)

    LaunchedEffect(vm, profile, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            FamilyGate.revision(app)
                .map { allowed() }
                .distinctUntilChanged()
                .collectLatest { canWatch ->
                    if (!canWatch) return@collectLatest
                    coroutineScope {
                        val observers = mutableMapOf<String, ContentObserver>()
                        val reportedFailures = HashSet<String>()
                        val scannedThisResume = HashSet<String>()
                        val coordinator = WatchedFolderCoordinator(
                            lock = app.profiles.work,
                            allowed = ::allowed,
                            currentSources = { vm.sources.value },
                            hasAccess = { source ->
                                val grants = resolver.persistedUriPermissions
                                runCatching { isTreeReadGranted(grants, source.id.toUri()) }
                                    .getOrDefault(false)
                            },
                            syncSource = { source -> profile.files.sync(source) },
                            onSuccess = { source -> reportedFailures.remove(source.id) },
                            onError = { source, error ->
                                if (reportedFailures.add(source.id) && allowed()) {
                                    val message = if (error is SecurityException) {
                                        "Verifique o acesso à pasta ${source.name}."
                                    } else {
                                        "Não foi possível atualizar a pasta ${source.name}."
                                    }
                                    vm.message(message)
                                }
                            }
                        )

                        fun unregister(id: String) {
                            observers.remove(id)?.let { observer ->
                                runCatching { resolver.unregisterContentObserver(observer) }
                            }
                        }

                        fun registerIfNeeded(source: Source) {
                            if (source.id in observers) return
                            val tree = runCatching { source.id.toUri() }.getOrNull() ?: return
                            val observer = object : ContentObserver(null) {
                                override fun onChange(selfChange: Boolean) {
                                    if (allowed()) coordinator.request(source.id)
                                }
                            }
                            if (registerSafObserver(resolver, tree, observer)) {
                                observers[source.id] = observer
                            }
                        }

                        try {
                            launch { coordinator.run() }
                            launch {
                                while (currentCoroutineContext().isActive) {
                                    delay(WATCHED_FOLDER_PERIODIC_MS)
                                    if (!allowed()) break
                                    val grants = resolver.persistedUriPermissions
                                    val accessible = localSafSources(vm.sources.value)
                                        .filter {
                                            runCatching {
                                                isTreeReadGranted(grants, it.id.toUri())
                                            }.getOrDefault(false)
                                        }
                                        .map { it.id }
                                    if (accessible.isNotEmpty()) coordinator.request(accessible)
                                }
                            }
                            vm.sources
                                .map(::localSafSources)
                                .distinctUntilChanged()
                                .collect { watched ->
                                    if (!allowed()) {
                                        coordinator.clear()
                                        return@collect
                                    }
                                    val activeIds = watched.mapTo(HashSet()) { it.id }
                                    observers.keys.toList()
                                        .filter { it !in activeIds }
                                        .forEach { id ->
                                            unregister(id)
                                            scannedThisResume.remove(id)
                                            reportedFailures.remove(id)
                                            coordinator.forget(id)
                                        }
                                    val grants = resolver.persistedUriPermissions
                                    val toScan = mutableListOf<String>()
                                    for (source in watched) {
                                        val tree = runCatching { source.id.toUri() }.getOrNull()
                                            ?: continue
                                        if (!isTreeReadGranted(grants, tree)) {
                                            unregister(source.id)
                                            scannedThisResume.remove(source.id)
                                            coordinator.forget(source.id)
                                            continue
                                        }
                                        registerIfNeeded(source)
                                        if (scannedThisResume.add(source.id)) toScan.add(source.id)
                                    }
                                    if (toScan.isNotEmpty()) coordinator.request(toScan)
                                }
                        } finally {
                            coordinator.clear()
                            observers.keys.toList().forEach(::unregister)
                        }
                    }
                }
        }
    }
}
