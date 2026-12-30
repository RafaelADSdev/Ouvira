package app.ouvira

import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** A writable SAF tree, without accounts, external media, or real user storage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class PersonalPublicationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Ouvira>()
    private val authority = "app.ouvira.tests.audio"
    private val tree = Docs.buildTreeDocumentUri(authority, "test")
    private val bytes = ByteArray(4099) { (it % 127).toByte() }
    private val root get() = File(app.cacheDir, "saf-fixture").apply { mkdirs() }

    private fun mount() {
        val provider = object : DocumentsProvider() {
            override fun onCreate() = true
            override fun queryRoots(projection: Array<out String>?) = MatrixCursor(arrayOf("_id"))
            override fun isChildDocument(parentDocumentId: String, documentId: String) =
                parentDocumentId == "test" && '/' !in documentId

            private fun rows(projection: Array<out String>?, names: List<String>): MatrixCursor {
                val columns = projection ?: arrayOf(Doc.COLUMN_DOCUMENT_ID)
                return MatrixCursor(columns).apply {
                    for (name in names) addRow(columns.map { column ->
                        when (column) {
                            Doc.COLUMN_FLAGS -> Doc.FLAG_DIR_SUPPORTS_CREATE or Doc.FLAG_SUPPORTS_RENAME
                            Doc.COLUMN_MIME_TYPE -> if (name == "test") Doc.MIME_TYPE_DIR else "audio/flac"
                            Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME -> name
                            Doc.COLUMN_SIZE -> File(root, name).length()
                            Doc.COLUMN_LAST_MODIFIED -> 1L
                            else -> null
                        }
                    })
                }
            }

            override fun queryDocument(documentId: String, projection: Array<out String>?) =
                rows(projection, listOf(documentId))
            override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?) =
                rows(projection, root.list().orEmpty().toList())
            override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?) =
                ParcelFileDescriptor.open(File(root, documentId), ParcelFileDescriptor.parseMode(mode))
            override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
                check(File(root, displayName).createNewFile())
                return displayName
            }
            override fun renameDocument(documentId: String, displayName: String): String {
                val destination = File(root, displayName)
                check(!destination.exists() && File(root, documentId).renameTo(destination))
                return displayName
            }
            override fun deleteDocument(documentId: String) { File(root, documentId).delete() }
        }
        provider.attachInfo(app, ProviderInfo().also {
            it.authority = authority
            it.exported = true
            it.grantUriPermissions = true
            it.readPermission = "android.permission.MANAGE_DOCUMENTS"
            it.writePermission = it.readPermission
        })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        app.contentResolver.takePersistableUriPermission(tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    private fun request() = personalRequest(URI("https://files.example.invalid/Sample.flac"),tree.toString(),0)

    // One second of deterministic, non-musical PCM noise. Only the network is replaced.
    private fun waveform(): ByteArray {
        val pcm = ByteArray(44100 * 2).also { java.util.Random(43).nextBytes(it) }
        return ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(44100); putInt(88200); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(pcm.size); put(pcm)
        }.array()
    }

    @Test fun reviewedPageOffersAreBoundToTheProfileAndPublishOneMp3FromATemporaryUrl() = runBlocking(Dispatchers.IO) {
        mount()
        val original = app.readOptions()
        val owner = app.profiles.active
        try {
            app.editOptions(owner.prefix) { it.copy(personalTarget = tree.toString()) }
            checkPagePublication()
        } finally {
            app.cancelPersonalWork(owner.id)
            app.editOptions(owner.prefix) { it.copy(personalTarget = original.personalTarget) }
        }
    }

    @Test fun recoversMissingCoverFromOldDownloadWithoutReplacingEditsOrDuplicatingAudio() = runBlocking(Dispatchers.IO) {
        mount()
        val owner = app.profiles.active
        val page = musicPage("https://youtu.be/Exemplo1234")!!
        val source = File(root, "Old.wav").apply { writeBytes(waveform()) }
        val job = youTubeRequest(YouTubeDraft(page), tree.toString(), 192)
        app.dao.savePersonal(job)
        app.publishPersonal(owner, job, FetchedAudio(source, "audio/wav", "wav"))
        val before = app.dao.visibleRows().single()
        val access = app.downloadAccess()
        assertTrue(before.art.isEmpty())
        assertEquals(listOf(before.id), owner.missingVideoCovers(page).map { it.id })
        assertFalse(app.repairVideoCovers(page, access) { _, _, _ -> false })
        assertFalse(app.repairVideoCovers(page, access.copy(revision = access.revision + 1)) { _, _, _ -> error("stale") })
        assertTrue(app.repairVideoCovers(page, access) { urls, file, _ ->
            assertTrue(urls.all { it.host == "i.ytimg.com" && it.path.contains("Exemplo1234") })
            file.outputStream().use {
                android.graphics.Bitmap.createBitmap(80, 60, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        })
        val after = app.dao.visibleRows().single()
        assertTrue(File(after.art).length() > 0)
        assertEquals(before, after.copy(art = ""))
        app.dao.save(after.copy(art = "custom-me.jpg"))
        assertFalse(app.repairVideoCovers(page, access) { _, _, _ -> error("manual") })
        assertNull(app.dao.nextPersonal())
    }

    @Test fun youtubeAudioIsConvertedAndPublishedWithTheVideoTitle() = runBlocking(Dispatchers.IO) {
        mount()
        val original = app.readOptions()
        val owner = app.profiles.active
        val target = tree.toString()
        try {
            app.editOptions(owner.prefix) { it.copy(personalTarget = target) }
            val draft = YouTubeDraft(musicPage("https://youtu.be/Exemplo1234")!!)
            app.enqueuePersonal(owner.id, URI(draft.page.url), target, 192, false, video = draft)
            val request = requireNotNull(app.dao.nextPersonal())
            assertEquals("https://www.youtube.com/watch?v=Exemplo1234", request.address)
            val videos = VideoTransport { page, height, folder, _, progress ->
                assertEquals(0, height)
                assertEquals(request.address, page.url)
                folder.mkdirs()
                progress(50)
                val sample = File(folder, "video.part").apply { writeBytes(waveform()) }
                File(folder, VIDEO_COVER).outputStream().use {
                    android.graphics.Bitmap.createBitmap(320, 180, android.graphics.Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(android.graphics.Color.RED) }
                        .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                FetchedVideo("Banda Fictícia - Canção", FetchedAudio(sample, "audio/wav", "wav"))
            }
            val direct = PersonalTransport { _, _, _, _ -> error("Transporte incorreto") }
            assertEquals(PersonalStep.NEXT, app.processNextPersonal(owner.id, direct, videos) {})
            val saved = requireNotNull(app.dao.personalById(request.id))
            assertEquals(saved.error, "done", saved.state)
            assertEquals("", saved.address)
            val song = app.dao.visibleRows().single()
            assertEquals("Banda Fictícia - Canção.mp3", song.fileName)
            assertEquals("Canção", song.title)
            assertEquals("Banda Fictícia", song.artist)
            val cover = requireNotNull(android.graphics.BitmapFactory.decodeFile(song.art))
            assertEquals(180, cover.width)
            assertEquals(180, cover.height)
        } finally {
            app.cancelPersonalWork(owner.id)
            app.editOptions(owner.prefix) { it.copy(personalTarget = original.personalTarget) }
        }
    }

    @Test fun youtubePlaylistDownloadsEachVideoOnceAndKeepsTheOrder() = runBlocking(Dispatchers.IO) {
        mount()
        val original = app.readOptions()
        val owner = app.profiles.active
        val target = tree.toString()
        fun entry(id: String) = ImportEntry(ImportTrack("Faixa $id", "Lia", reference = "YouTube $id"))
        val list = ImportedPlaylist("x", "Viagem", listOf("Exemplo0001", "Exemplo0002", "Exemplo0001", "Exemplo0003").map(::entry))
        val none = List<Song?>(4) { null }
        var broken = true
        val videos = VideoTransport { page, _, folder, _, _ ->
            if (broken && page.videoId() == "Exemplo0001") throw PersonalSourceException("Vídeo indisponível")
            folder.mkdirs()
            FetchedVideo("Lia - ${page.videoId()}", FetchedAudio(File(folder, "a").apply { writeBytes(waveform()) }, "audio/wav", "wav"))
        }
        val direct = PersonalTransport { _, _, _, _ -> error("Transporte incorreto") }
        suspend fun drain(): List<PersonalDownload> {
            val told = mutableListOf<PersonalDownload>()
            while (app.processNextPersonal(owner.id, direct, videos) { told += it } == PersonalStep.NEXT) Unit
            return told
        }
        suspend fun titles() = app.dao.mix("Viagem")!!.ids.map { app.dao.find(it)!!.title }
        try {
            app.editOptions(owner.prefix) { it.copy(personalTarget = target) }
            app.dao.save(Mix("Viagem", listOf("minha")))
            val other = app.enqueuePlaylist(owner.id, list, none, target, 0)
            assertEquals("Viagem (2)", other.name)
            assertEquals(3, other.added)
            assertEquals(listOf("minha"), app.dao.mix("Viagem")?.ids)
            app.dao.deleteMix("Viagem (2)")
            app.dao.deleteMix("Viagem")

            // The queue still holds the three requests, so nothing is added twice.
            assertEquals(0, app.enqueuePlaylist(owner.id, list, none, target, 0).added)
            val queued = app.dao.personalQueue().first().mapTo(HashSet()) { it.id }
            assertEquals(3, app.controlPersonalAll(owner.id, queued, TransferCommand.PAUSE))
            assertNull(app.dao.nextPersonal())
            assertEquals(3, app.controlPersonalAll(owner.id, queued, TransferCommand.RESUME))
            assertEquals(emptyList<String>(), app.dao.mix("Viagem")?.ids)
            val told = drain()
            assertEquals(listOf("Viagem"), told.filter { it.state == "done" }.map { it.title })
            assertEquals(listOf("Exemplo0002", "Exemplo0003"), titles())

            // Downloading the same list again retries only what failed and fills both places.
            broken = false
            val again = app.enqueuePlaylist(owner.id, list, none, target, 0)
            assertEquals("Viagem", again.name)
            assertEquals(1, again.added)
            drain()
            assertEquals(listOf("Exemplo0001", "Exemplo0002", "Exemplo0001", "Exemplo0003"), titles())
            assertEquals(3, app.dao.visibleRows().size)
            assertEquals(0, app.enqueuePlaylist(owner.id, list, none, target, 0).added)
        } finally {
            app.cancelPersonalWork(owner.id)
            app.editOptions(owner.prefix) { it.copy(personalTarget = original.personalTarget) }
        }
    }

    @Test fun youtubeVideoIsSavedInTheFolderWithoutEnteringTheMusicLibrary() = runBlocking(Dispatchers.IO) {
        mount()
        val original = app.readOptions()
        val owner = app.profiles.active
        val target = tree.toString()
        try {
            app.editOptions(owner.prefix) { it.copy(personalTarget = target) }
            val draft = YouTubeDraft(musicPage("https://music.youtube.com/watch?v=Exemplo1234")!!)
            val url = URI("https://www.youtube.com/watch?v=Exemplo1234")
            assertEquals("Vídeo adicionado à fila de downloads.",
                app.enqueuePersonal(owner.id, url, target, -720, false, video = draft))
            val request = requireNotNull(app.dao.nextPersonal())
            val videos = VideoTransport { _, height, folder, _, _ ->
                assertEquals(720, height)
                folder.mkdirs()
                FetchedVideo("Banda - Clipe", FetchedAudio(File(folder, "o.mp4").apply { writeBytes(bytes) }, "video/mp4", "mp4"))
            }
            assertEquals(PersonalStep.NEXT, app.processNextPersonal(owner.id, videos = videos) {})
            val saved = requireNotNull(app.dao.personalById(request.id))
            assertEquals(saved.error, "done", saved.state)
            assertTrue(saved.local.isNotEmpty())
            assertArrayEquals(bytes, File(root, "Banda - Clipe.mp4").readBytes())
            assertTrue(app.dao.visibleRows().isEmpty())
            assertEquals("Este vídeo já está na pasta.",
                app.enqueuePersonal(owner.id, url, target, -720, false, video = draft))
        } finally {
            app.cancelPersonalWork(owner.id)
            app.editOptions(owner.prefix) { it.copy(personalTarget = original.personalTarget) }
        }
    }

    private suspend fun checkPagePublication() {
        val page = URI("https://studio.example.invalid/sons")
        val html = """<a download="Amostra.wav" href="/audio/1?signature=temporary">Baixar</a>"""
        val audio = extractPageAudio(page, html.toByteArray(), "text/html").single()
        val access = app.downloadAccess()
        val target = tree.toString()
        val expired = ReviewedAudio(audio, access.copy(revision = access.revision - 1))
        try {
            app.enqueuePersonal(access.profile, audio.url, target, 192, false, reviewed = expired)
            fail("Revisão de acesso expirada")
        } catch (_: java.io.IOException) {
            assertNull(app.dao.nextPersonal())
        }
        val reviewed = ReviewedAudio(audio, access)
        suspend fun enqueue() = app.enqueuePersonal(access.profile, audio.url, target, 192, false, reviewed = reviewed)
        assertEquals("Música adicionada à fila de downloads.", enqueue())
        val request = requireNotNull(app.dao.nextPersonal())
        assertEquals("Amostra", request.title)
        assertEquals("", request.address)
        assertEquals("Esta versão da música já está na fila.", enqueue())
        val transport = PersonalTransport { url, folder, _, progress ->
            assertEquals(audio.url, url)
            folder.mkdirs()
            val sample = File(folder, "source.wav").apply { writeBytes(waveform()) }
            progress(100)
            FetchedAudio(sample, "audio/wav", "wav")
        }
        assertEquals(PersonalStep.NEXT, app.processNextPersonal(access.profile, transport) {})
        val saved = requireNotNull(app.dao.personalById(request.id))
        assertEquals(saved.error,"done", saved.state)
        val song = app.dao.visibleRows().single()
        assertEquals("Amostra.mp3", song.fileName)
        assertEquals("audio/mpeg", song.mime)
        assertTrue(File(root, song.fileName).length() in 23_000L..27_000L)
        assertEquals(PersonalStep.EMPTY, app.processNextPersonal(access.profile, transport) {})
    }

    @Test fun queuedWavIsConvertedAndVerifiedBeforeItReachesTheLibrary() = runBlocking(Dispatchers.IO) {
        mount()
        val profile = app.profiles.active.id
        val url = URI("https://files.example.invalid/Noise.wav")
        val req = personalRequest(url, tree.toString(), 192)
        app.dao.savePersonal(req)
        val states = mutableListOf<String>()
        val sample = waveform()
        val transport = PersonalTransport { requested, folder, _, progress ->
            assertEquals(url, requested)
            folder.mkdirs()
            val source = File(folder,"audio.part").apply { writeBytes(sample) }
            progress(100)
            FetchedAudio(source, "audio/wav", "wav")
        }
        val result = app.processNextPersonal(profile, transport) { entry ->
            if (entry.state != "done") assertTrue(app.dao.visibleRows().isEmpty())
            states.add(entry.state)
        }
        assertEquals(PersonalStep.NEXT, result)
        val saved = requireNotNull(app.dao.personalById(req.id))
        assertEquals(saved.error, "done", saved.state)
        assertTrue(states.indexOf("running") < states.indexOf("converting"))
        assertTrue(states.indexOf("converting") < states.lastIndexOf("checking"))
        assertEquals("done", states.last())
        val song = app.dao.visibleRows().single()
        assertEquals("audio/mpeg", song.mime)
        assertEquals("Noise.mp3", song.fileName)
        assertTrue(song.bytes in 23_000L..27_000L)
        val mp3 = File(root, song.fileName).readBytes()
        assertEquals(255, mp3[0].toInt() and 255)
        assertEquals(11, (mp3[2].toInt() and 255) ushr 4)
    }

    @Test fun temporaryFailureDoesNotBlockTheNextTrackOrRequireManualResume() = runBlocking(Dispatchers.IO) {
        mount()
        val first = request().copy(created = 1)
        val second = personalRequest(URI("https://files.example.invalid/Next.flac"), tree.toString(), 0).copy(created = 2)
        app.dao.savePersonal(first)
        app.dao.savePersonal(second)
        val calls = mutableListOf<URI>()
        val transport = PersonalTransport { url, folder, _, _ ->
            calls.add(url)
            if (calls.size == 1) throw java.io.IOException("temporary")
            folder.mkdirs()
            FetchedAudio(File(folder, "audio.part").apply { writeBytes(bytes) }, "audio/flac", "flac")
        }
        val result = drainPersonal({ true }) {
            app.processNextPersonal(app.profiles.active.id, transport, networkAllowed = { true }) {}
        }
        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        assertEquals(listOf(URI(first.address), URI(second.address), URI(first.address)), calls)
        assertTrue(app.dao.personalQueue().first().isEmpty())
    }

    @Test fun offlineWaitDoesNotUseUpAttemptsAndRepeatedFailuresBackOff() = runBlocking(Dispatchers.IO) {
        mount()
        val item = request()
        app.dao.savePersonal(item)
        val transport = PersonalTransport { _, _, _, _ -> throw java.io.IOException("temporary") }
        suspend fun step(online: Boolean) = app.processNextPersonal(
            app.profiles.active.id, transport, networkAllowed = { online }
        ) {}
        assertEquals(PersonalStep.RETRY, step(false))
        assertEquals(0, app.dao.personalById(item.id)?.attempts)
        assertEquals(PersonalStep.RETRY_SOON, step(true))
        assertEquals(PersonalStep.RETRY, step(true))
        assertEquals(2, app.dao.personalById(item.id)?.attempts)
        assertEquals("waiting", app.dao.personalById(item.id)?.state)
    }

    @Test fun restartedQueueSkipsPausedAndExpiredLinksAndFinishesBothValidRequests() = runBlocking(Dispatchers.IO) {
        mount()
        val profile = app.profiles.active.id
        fun item(name: String, order: Long) = personalRequest(
            URI("https://files.example.invalid/$name"), tree.toString(), 0
        ).copy(created = order)
        val paused = item("Paused.wav", 1).copy(state = "paused")
        val expired = item("Expired.wav?temporary=private", 2).copy(state = "running")
        val first = item("First.wav", 3).copy(state = "waiting")
        val second = item("Second.wav", 4)
        for (request in listOf(paused, expired, first, second)) app.dao.savePersonal(request)

        val requested = mutableListOf<URI>()
        val sample = waveform()
        val transport = PersonalTransport { url, folder, _, progress ->
            requested.add(url)
            folder.mkdirs()
            val source = File(folder, "audio.part").apply { writeBytes(sample) }
            progress(100)
            FetchedAudio(source, "audio/wav", "wav")
        }
        val result = drainPersonal({ true }) { app.processNextPersonal(profile, transport) {} }
        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        assertEquals(listOf(URI(first.address), URI(second.address)), requested)
        assertEquals(paused, app.dao.personalById(paused.id))
        val failed = requireNotNull(app.dao.personalById(expired.id))
        assertEquals("failed", failed.state)
        assertTrue(failed.error.contains("novo link"))
        assertFalse(failed.toString().contains("private"))
        assertEquals(setOf("First.wav","Second.wav"), app.dao.visibleRows().map { it.fileName }.toSet())
        assertEquals(2, root.list().orEmpty().size)
        assertArrayEquals(sample, File(root, "First.wav").readBytes())
        assertArrayEquals(sample, File(root, "Second.wav").readBytes())
    }

    @Test fun originalIsVerifiedOnceWithoutOverwritingOtherFiles() = runBlocking(Dispatchers.IO) {
        mount()
        val existing = File(root, "Sample.flac").apply { writeText("preserve") }
        val source = File(app.cacheDir, "authorized.part").apply { writeBytes(bytes) }
        val request = request()
        app.dao.savePersonal(request)
        app.publishPersonal(app.profiles.active, request, FetchedAudio(source, "audio/flac", "flac"))
        assertEquals("preserve", existing.readText())
        assertArrayEquals(bytes, File(root, "Sample (1).flac").readBytes())
        assertEquals(2, root.list().orEmpty().size)
        val saved = app.dao.visibleRows().single()
        assertTrue(saved.offline && !saved.cloud)
        assertEquals("Sample (1).flac", saved.fileName)
        assertEquals(CRC32().apply { update(bytes) }.value, saved.checksum)
        assertTrue(app.dao.personalQueue().first().isEmpty())
        assertEquals(saved.local, app.dao.personalById(request.id)?.local)
    }

    @Test fun interruptionAfterRenameRecoversWithoutConnectingOrCreatingAnotherCopy() = runBlocking(Dispatchers.IO) {
        mount()
        val req = request().copy(state="checking", fileName="Sample.flac", mime="audio/flac",
            bytes=bytes.size.toLong(), checksum=CRC32().apply { update(bytes) }.value)
        File(root, req.fileName).writeBytes(bytes)
        app.dao.savePersonal(req)
        val notices = mutableListOf<String>()
        val profile = app.profiles.active.id
        assertEquals(PersonalStep.NEXT, app.processNextPersonal(profile) { notices.add(it.state) })
        assertEquals(PersonalStep.EMPTY, app.processNextPersonal(profile) {})
        assertEquals("done", notices.last())
        assertEquals(1, app.dao.visibleRows().size)
        assertEquals(listOf(req.fileName), root.list().orEmpty().toList())
    }
}
