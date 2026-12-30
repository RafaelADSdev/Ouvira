package app.ouvira

import android.net.Uri
import android.provider.DocumentsContract as Docs
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URI

class PersonalRulesTest {
    private val source = "https://files.example.invalid/my%20sample.flac"
    private val job = personalRequest(URI(source), "folder", 0)

    @Test fun variantsAndAuthorization() {
        assertEquals("my sample", job.title)
        assertEquals(source, job.address)
        assertEquals(job.sourceKey, personalRequest(URI(source), "new", 0).sourceKey)
        assertNotEquals(job.sourceKey, personalRequest(URI(source), "folder", 320).sourceKey)
        val signed = personalRequest(URI("$source?signature=shortLived"), "folder", 192)
        assertEquals("", signed.address)
        assertFalse(signed.toString().contains("shortLived"))
        for (host in listOf("YouTube.com","m.youtube.com","music.youtube.com","spotify.com",
                "open.spotify.com","spotify.link","a.googlevideo.com","youtu.be")) {
            assertNull(audioLink("https://$host/music.mp3"))
        }
    }

    @Test fun validTransitionsKeepVariantAndDestination() {
        val running = job.copy(state = "running", progress = 56, bitrate = 256)
        val paused = requireNotNull(running.command(TransferCommand.PAUSE))
        assertFalse(paused.pending)
        assertNull(paused.command(TransferCommand.RETRY))
        assertNull(running.command(TransferCommand.RESUME))
        val resumed = requireNotNull(paused.command(TransferCommand.RESUME))
        assertTrue(resumed.pending)
        assertEquals(256, resumed.bitrate)
        assertEquals(56, resumed.progress)
        assertEquals("folder", resumed.target)
        assertNotEquals(running.generation, resumed.generation)
        for (state in listOf("done", "canceled")) for (cmd in TransferCommand.entries) {
            assertNull(job.copy(state = state).command(cmd))
        }
        val failed = job.copy(state = "failed", attempts = 4, error = "Rede")
        val retry = requireNotNull(failed.command(TransferCommand.RETRY))
        assertTrue(retry.pending)
        assertEquals(0, retry.attempts)
        assertEquals("", retry.error)
    }

    @Test fun keepNamesAlreadyPresent() {
        assertEquals("Faixa (2).mp3", personalFileName("Faixa", "mp3", listOf("FAIXA.MP3", "faixa (1).mp3")))
        assertEquals("A_B.flac", personalFileName("A/B", "flac", emptyList()))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersonalDownloadsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Ouvira>()
    private val root = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
    private val child = "$root%2FRock"
    private val key = "primary:Music/Rock/Sample.flac"
    private val job = personalRequest(URI("https://files.example.invalid/Sample.flac"), child, 0)
    private fun doc(tree: String) = Docs.buildDocumentUriUsingTree(Uri.parse(tree), key).toString()
    private fun file() = Song("doc:${doc(child)}", "manual", "Sample", "Artist", "Album",
        "Rock", "Sample.flac", "audio/flac", local = doc(child), bytes = 45000)

    @Test fun sameDocumentDifferentGrantIsOneTrackAndRetainsAliases() {
        val download = file().copy(favorite = true)
        val scanned = download.copy(id = "local", source = root, local = doc(root), favorite = false, added = 1)
        val different = scanned.copy(id="other", local=doc(root).replace("Sample","Different"))
        val index = LibraryIndex(listOf(scanned, download, different))
        assertEquals(2, index.songs.size)
        assertEquals(index.byId[download.id], index.byId[scanned.id])
        assertTrue(index.byId.getValue(scanned.id).favorite)
        assertEquals(1, index.playlistIds(listOf(download.id, scanned.id)).size)
    }

    @Test fun removingASubfolderKeepsTheParentGrantWithoutChangingID() {
        val item = file().copy(id = "local", source = child)
        val parent = Source(root, "Music")
        val alternative = requireNotNull(alternativeGrant(item, listOf(parent)) { it == doc(root) })
        assertEquals("local", alternative.id)
        assertEquals(doc(root), alternative.local)
        assertEquals("Music/Rock", alternative.folder)
        assertNull(alternativeGrant(item, listOf(parent)) { false })
        assertNull(alternativeGrant(item, listOf(Source("$root%2FRoc", "Roc"))) { true })
    }

    @Test fun failedPausedAndCanceledJobsNeverPublishAndStaleCallbacksCannotRestart() = runBlocking(Dispatchers.IO) {
        val owner = app.profiles.active
        val dao = owner.db.dao()
        val paused = requireNotNull(job.command(TransferCommand.PAUSE))
        for (state in listOf("paused", "failed", "canceled")) {
            dao.savePersonal(paused.copy(state = state))
            assertNull(dao.nextPersonal())
            assertFalse(app.saveVerifiedPersonal(owner, job, file()))
            assertTrue(dao.visibleRows().isEmpty())
        }
        val resumed = requireNotNull(paused.command(TransferCommand.RESUME))
        dao.savePersonal(resumed)
        assertNull(owner.updatePersonal(job) { it.copy(progress = 90) })
        assertFalse(app.saveVerifiedPersonal(owner, job, file()))
        assertTrue(app.saveVerifiedPersonal(owner, resumed, file()))
        assertFalse(app.saveVerifiedPersonal(owner, resumed, file()))
        assertTrue(dao.personalQueue().first().isEmpty())
        assertEquals("done", dao.personalById(job.id)?.state)
        assertEquals("", dao.personalById(job.id)?.address)
        assertEquals(file().id, dao.visibleRows().single().id)
        assertEquals("manual", dao.sources().first().single().id)
    }

    @Test fun persistedQueueHasNoSongUntilPublicationAndDoesNotAffectDrive() = runBlocking(Dispatchers.IO) {
        val dbName = "personal-restart.db"
        val paused = requireNotNull(job.command(TransferCommand.PAUSE))
        val second = job.copy(id = "next", bitrate = 128, target = root, created = job.created + 1)
        val drive = Transfer("drive-fixture")
        fun open() = Room.databaseBuilder(app, LibraryDb::class.java, dbName).build()
        val first = open()
        try {
            first.dao().enqueue(listOf(drive))
            first.dao().savePersonal(paused)
            first.dao().savePersonal(second)
        } finally { first.close() }
        val reopened = open()
        try {
            val dao = reopened.dao()
            assertTrue(dao.visibleRows().isEmpty())
            assertEquals(listOf(paused,second), dao.personalQueue().first())
            assertEquals(second, dao.nextPersonal())
            assertEquals(drive, dao.next())
        } finally { reopened.close(); app.deleteDatabase(dbName) }
    }
}
