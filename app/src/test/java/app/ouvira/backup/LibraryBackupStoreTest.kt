package app.ouvira

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.ouvira.access.AccessAction
import app.ouvira.access.AccessStore
import app.ouvira.access.SourceBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryBackupStoreTest {
    private val app get() = ApplicationProvider.getApplicationContext<Ouvira>()

    @After fun close() {
        app.scope.cancel()
        app.db.close()
    }

    @Test fun rechecksAccessThenRestoresOnlyTheReviewedCollectionsWithoutTouchingPlayback() = runBlocking(Dispatchers.IO) {
        val owner = app.profiles.active
        val store = LibraryBackupStore(app, owner)
        val dao = owner.db.dao()
        val song = Song("one", "first", "Aurora", "Lia", "Dia", "", "aurora.mp3", "audio/mpeg",
            duration = 120_000)
        val second = song.copy(id = "two", source = "second", title = "Nuvem")
        val hidden = song.copy(id = "hidden", title = "Invisível", hidden = true)
        dao.save(song)
        dao.save(second)
        dao.save(hidden)
        val current = Checkpoint(ids = listOf(second.id), current = 0, position = 1_000, shuffle = true, repeat = 1)
        dao.save(current)
        val payload = LibraryBackup(
            listOf(
                LibraryBackupTrack(LibraryBackupTags(song.title, song.artist, song.album), song.duration,
                    favorite = true, edit = LibraryBackupTags("Aurora azul", song.artist, song.album)),
                LibraryBackupTrack(LibraryBackupTags(second.title, second.artist, second.album), second.duration, favorite = true)
            ),
            listOf(LibraryBackupPlaylist("Par", listOf(0, 1)), LibraryBackupPlaylist("Refrão", listOf(0, 0))),
            listOf(LibraryBackupSession("Estrada", listOf(0, 0), 1, 4_000))
        )
        val input = File.createTempFile("backup-input", ".json", app.cacheDir)
        val output = File.createTempFile("backup-output", ".json", app.cacheDir)
        try {
            input.writeBytes(encodeLibraryBackup(payload))
            val preview = store.preview(Uri.fromFile(input))
            assertEquals(2, preview.plan.playlists.size)
            assertFalse(dao.find(song.id)!!.favorite)

            val policy = AccessStore.get(app)
            policy.update { copy(blocks = listOf(SourceBlock("temporary", second.source))) }
            val changed = store.restore(preview) as LibraryBackupRestore.ReviewAgain
            assertEquals(1, changed.preview.plan.incompletePlaylists)
            assertTrue(dao.lists().first().isEmpty())
            assertFalse(dao.find(song.id)!!.favorite)

            assertTrue(store.restore(changed.preview) is LibraryBackupRestore.Applied)
            assertEquals(listOf(song.id, song.id), dao.mix("Refrão")!!.ids)
            val saved = dao.sessions().first().single()
            assertEquals(1, saved.queue.current)
            assertEquals(4_000L, saved.queue.position)
            assertEquals(current, dao.checkpoint())
            assertEquals("Aurora azul", dao.find(song.id)!!.title)
            assertEquals("Aurora", dao.find(song.id)!!.originalTitle)
            assertTrue(dao.find(song.id)!!.favorite)
            assertFalse(dao.find(second.id)!!.favorite)
            assertFalse(store.preview(Uri.fromFile(input)).plan.hasChanges)

            policy.update { copy(blocks = listOf(SourceBlock("no-export", second.source, action = AccessAction.EXPORT))) }
            store.export(Uri.fromFile(output))
            val exported = output.inputStream().use(::readLibraryBackup)
            assertEquals(listOf(song.title), exported.tracks.map { it.original.title })
            assertEquals(listOf(0, 0), exported.playlists.single().items)
            assertEquals(listOf(0, 0), exported.sessions.single().items)
        } finally {
            input.delete()
            output.delete()
        }
    }
}
