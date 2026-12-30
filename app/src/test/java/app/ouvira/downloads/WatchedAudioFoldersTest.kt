package app.ouvira

import android.app.Application
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.provider.DocumentsContract as Docs
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WatchedAudioFoldersTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private val rockUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FRock")
    private val jazzUri = Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3AMusicas%2FJazz")
    private val rockSource = Source(rockUri.toString(), "Rock")
    private val jazzSource = Source(jazzUri.toString(), "Jazz")

    @Test fun finishedAudioAcceptsValidFilesAndRejectsEmptyOrTemporaryOnes() {
        val accepted = listOf(
            "faixa.mp3",
            "Faixa (incomplete).mp3",
            "Parte 2.part.1.flac",
            "Temporary Love.m4a",
            "ao-vivo.ogg",
            "sem_extensao"
        )
        for (name in accepted) {
            assertTrue(name, isFinishedAudioFile(name, 1L))
            assertTrue(name, isFinishedAudioFile(name, 4_096L))
        }

        val rejected = listOf(
            "",
            "   ",
            ".ouvira-download-1234.part",
            ".ouvira-temp.mp3",
            ".OUVIRA-abc.flac",
            partialFileName("local"),
            ".pending-1700000000-faixa.mp3",
            ".trashed-1700000000-faixa.mp3",
            ".oculta.mp3",
            "faixa.mp3.part",
            "faixa.mp3.PART",
            "faixa.mp3.part1",
            "faixa.mp3.tmp",
            "faixa.tmp",
            "faixa.mp3.tmp2",
            "faixa.mp3.temp",
            "faixa.mp3.crdownload",
            "faixa.mp3.opdownload",
            "faixa.mp3.download",
            "faixa.mp3.downloading",
            "faixa.mp3.partial",
            "faixa.mp3.incomplete",
            "faixa.mp3.aria2",
            "faixa.mp3.ytdl",
            "faixa.mp3.filepart",
            "faixa.mp3.bak",
            "faixa.mp3.swp",
            "faixa.mp3.swo",
            "faixa.mp3.lock",
            "faixa.mp3.lck",
            "faixa.mp3.!ut",
            "faixa.mp3.bc!",
            "faixa.mp3~",
            "faixa.mp3.",
            "faixa.mp3.part "
        )
        for (name in rejected) {
            assertFalse(name, isFinishedAudioFile(name, 4_096L))
        }

        assertFalse(isFinishedAudioFile("faixa.mp3", 0L))
        assertFalse(isFinishedAudioFile("faixa.mp3", -1L))
        assertFalse(isFinishedAudioFile("faixa.mp3", Long.MIN_VALUE))
    }

    @Test fun localSafSourcesIncludesOnlyUserSelectedDeviceTrees() {
        val sources = listOf(
            rockSource,
            jazzSource,
            rockSource,
            deviceMusic,
            Source("manual", "Arquivos escolhidos"),
            Source("drive:conta@exemplo.com:abc", "Drive API", driveId = "abc"),
            Source(rockUri.toString(), "Drive disfarçado", driveId = "xyz"),
            Source("content://com.google.android.apps.docs.storage/tree/root", "Drive SAF"),
            Source("content://com.microsoft.skydrive.content.StorageAccessProvider/tree/music", "OneDrive"),
            Source("content://com.android.externalstorage.documents/document/primary%3AMusic%2Fa.mp3", "Documento único"),
            Source("content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fa.mp3", "Documento em árvore"),
            Source("file:///storage/emulated/0/Music", "Caminho direto"),
            Source("", "Vazio")
        )

        assertEquals(listOf(rockSource, jazzSource), localSafSources(sources))
        assertTrue(isLocalSafSource(rockSource))
        assertTrue(isLocalSafSource(jazzSource))
        assertFalse(isLocalSafSource(deviceMusic))
        assertFalse(isLocalSafSource(Source("manual", "Arquivos escolhidos")))
    }

    @Test fun treeReadGrantRequiresExactReadPermission() {
        val resolver = app.contentResolver
        assertFalse(isTreeReadGranted(resolver.persistedUriPermissions, rockUri))

        resolver.takePersistableUriPermission(rockUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertTrue(isTreeReadGranted(resolver.persistedUriPermissions, rockUri))
        assertFalse(isTreeReadGranted(resolver.persistedUriPermissions, jazzUri))

        val childDoc = Docs.buildDocumentUriUsingTree(rockUri, Docs.getTreeDocumentId(rockUri))
        assertFalse(isTreeReadGranted(resolver.persistedUriPermissions, childDoc))
    }

    @Test fun registerSafObserverReceivesRootAndSubfolderNotifications() {
        val resolver = app.contentResolver
        val changes = AtomicInteger(0)
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                changes.incrementAndGet()
            }
        }
        assertTrue(registerSafObserver(resolver, rockUri, observer))
        try {
            val rootChildren = Docs.buildChildDocumentsUriUsingTree(rockUri, Docs.getTreeDocumentId(rockUri))
            val subChildren = Docs.buildChildDocumentsUriUsingTree(rockUri, "primary:Music/Rock/Albuns")
            resolver.notifyChange(rootChildren, null)
            resolver.notifyChange(subChildren, null)
            assertEquals(2, changes.get())
        } finally {
            resolver.unregisterContentObserver(observer)
        }
    }

    @Test fun registerSafObserverFallsBackWhenTreeRegistrationIsRejected() {
        val attempted = mutableListOf<Uri>()
        val observer = object : ContentObserver(null) {}
        val childUri = Docs.buildChildDocumentsUriUsingTree(rockUri, Docs.getTreeDocumentId(rockUri))

        val ok = registerSafObserver(rockUri, observer) { uri, notifyDescendants, _ ->
            assertTrue(notifyDescendants)
            attempted.add(uri)
            if (uri == rockUri) throw SecurityException("tree blocked")
        }
        assertTrue(ok)
        assertEquals(listOf(rockUri, childUri), attempted)

        val denied = registerSafObserver(rockUri, observer) { _, _, _ ->
            throw SecurityException("all blocked")
        }
        assertFalse(denied)
    }

    @Test fun coordinatorCoalescesBurstsIntoSingleSyncPerFolder() = runBlocking {
        val synced = mutableListOf<String>()
        val batchDone = CompletableDeferred<Unit>()
        val burstChecks = AtomicInteger(0)
        val now = AtomicLong(0L)
        lateinit var coordinator: WatchedFolderCoordinator
        coordinator = WatchedFolderCoordinator(
            lock = Mutex(),
            allowed = { true },
            currentSources = { listOf(rockSource, jazzSource) },
            hasAccess = { true },
            syncSource = { source ->
                synced.add(source.id)
                if (synced.size == 2) batchDone.complete(Unit)
            },
            debounceMs = 450L,
            maxWaitMs = 2_000L,
            nowMs = { now.get() },
            awaitBurst = { timeout ->
                when (burstChecks.incrementAndGet()) {
                    1 -> {
                        now.addAndGet(150L)
                        coordinator.request(rockSource.id)
                        coordinator.request(jazzSource.id)
                        true
                    }
                    else -> {
                        now.addAndGet(timeout)
                        false
                    }
                }
            }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(rockSource.id)
        withTimeout(2_000) { batchDone.await() }
        job.cancelAndJoin()

        assertEquals(listOf(rockSource.id, jazzSource.id), synced)
    }

    @Test fun coordinatorFlushesOnceMaxWaitIsReachedDuringContinuousBursts() = runBlocking {
        val synced = CompletableDeferred<List<String>>()
        val calls = mutableListOf<String>()
        val now = AtomicLong(0L)
        val coordinator = WatchedFolderCoordinator(
            lock = Mutex(),
            allowed = { true },
            currentSources = { listOf(rockSource) },
            hasAccess = { true },
            syncSource = { source ->
                calls.add(source.id)
                synced.complete(calls.toList())
            },
            debounceMs = 450L,
            maxWaitMs = 1_000L,
            nowMs = { now.get() },
            awaitBurst = {
                now.addAndGet(400L)
                true
            }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(rockSource.id)
        assertEquals(listOf(rockSource.id), withTimeout(2_000) { synced.await() })
        assertTrue(now.get() >= 1_000L)
        job.cancelAndJoin()
    }

    @Test fun coordinatorWaitsForLockAndDiscardsWhenSessionClosesOrProfileIsProtected() = runBlocking {
        val lock = Mutex()
        assertTrue(lock.tryLock())
        val synced = mutableListOf<String>()
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val waitEntered = CompletableDeferred<Unit>()
        val coordinator = WatchedFolderCoordinator(
            lock = lock,
            allowed = { allowed.get() },
            currentSources = { listOf(rockSource, jazzSource) },
            hasAccess = { true },
            syncSource = { synced.add(it.id) },
            awaitBurst = {
                waitEntered.complete(Unit)
                false
            }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(rockSource.id)
        withTimeout(2_000) { waitEntered.await() }
        assertTrue(synced.isEmpty())

        allowed.set(false)
        lock.unlock()
        coordinator.request(jazzSource.id)
        job.cancelAndJoin()

        assertTrue(synced.isEmpty())
    }

    @Test fun coordinatorStopsBatchIfProfileBecomesProtectedMidSync() = runBlocking {
        val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
        val synced = mutableListOf<String>()
        val firstDone = CompletableDeferred<Unit>()
        val errors = mutableListOf<String>()
        val coordinator = WatchedFolderCoordinator(
            lock = Mutex(),
            allowed = { allowed.get() },
            currentSources = { listOf(rockSource, jazzSource) },
            hasAccess = { true },
            syncSource = { source ->
                synced.add(source.id)
                allowed.set(false)
                firstDone.complete(Unit)
            },
            onError = { source, _ -> errors.add(source.id) },
            awaitBurst = { false }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(listOf(rockSource.id, jazzSource.id))
        withTimeout(2_000) { firstDone.await() }
        job.cancelAndJoin()

        assertEquals(listOf(rockSource.id), synced)
        assertTrue(errors.isEmpty())
    }

    @Test fun coordinatorSkipsRemovedDriveOrRevokedSourcesAndIsolatesErrors() = runBlocking {
        val synced = mutableListOf<String>()
        val succeeded = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val done = CompletableDeferred<Unit>()
        val driveSource = Source("drive:a@b.com:1", "Drive", driveId = "1")
        val revokedUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic%2FRevoked")
        val revokedSource = Source(revokedUri.toString(), "Revoked")
        var failRock = true

        val coordinator = WatchedFolderCoordinator(
            lock = Mutex(),
            allowed = { true },
            currentSources = { listOf(rockSource, jazzSource, driveSource, revokedSource) },
            hasAccess = { it.id != revokedSource.id },
            syncSource = { source ->
                synced.add(source.id)
                if (source.id == rockSource.id && failRock) {
                    failRock = false
                    throw IOException("unmounted")
                }
                if (source.id == jazzSource.id) done.complete(Unit)
            },
            onSuccess = { succeeded.add(it.id) },
            onError = { source, _ -> failed.add(source.id) },
            awaitBurst = { false }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(listOf(driveSource.id, revokedSource.id, "content://missing/tree/1", rockSource.id, jazzSource.id))
        withTimeout(2_000) { done.await() }
        job.cancelAndJoin()

        assertEquals(listOf(rockSource.id, jazzSource.id), synced)
        assertEquals(listOf(rockSource.id), failed)
        assertEquals(listOf(jazzSource.id), succeeded)
    }

    @Test fun coordinatorReRunsSourceWhenChangedDuringActiveSync() = runBlocking {
        val runs = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val coordinator = WatchedFolderCoordinator(
            lock = Mutex(),
            allowed = { true },
            currentSources = { listOf(rockSource) },
            hasAccess = { true },
            syncSource = {
                when (runs.incrementAndGet()) {
                    1 -> {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    2 -> secondDone.complete(Unit)
                }
            },
            awaitBurst = { false }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(rockSource.id)
        withTimeout(2_000) { firstStarted.await() }
        coordinator.request(rockSource.id)
        releaseFirst.complete(Unit)
        withTimeout(2_000) { secondDone.await() }
        job.cancelAndJoin()

        assertEquals(2, runs.get())
    }

    @Test fun coordinatorPropagatesCancellationDuringSync() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val coordinator = WatchedFolderCoordinator(
            lock = Mutex(),
            allowed = { true },
            currentSources = { listOf(rockSource) },
            hasAccess = { true },
            syncSource = {
                started.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } catch (e: CancellationException) {
                    cancelled.complete(Unit)
                    throw e
                }
            },
            awaitBurst = { false }
        )

        val job = launch(Dispatchers.Default) { coordinator.run() }
        coordinator.request(rockSource.id)
        withTimeout(2_000) { started.await() }
        job.cancelAndJoin()
        withTimeout(2_000) { cancelled.await() }
    }
}
