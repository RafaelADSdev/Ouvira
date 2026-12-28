package app.ouvira

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NamedQueuePlaybackTest {
    @Test fun serviceConfirmsTheOccurrenceAndRejectsAnOutdatedSwitch() {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        val service = org.robolectric.Robolectric.buildService(MusicService::class.java).create()
        try {
            val client = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName, 1, 1, 0, 0, true, android.os.Bundle.EMPTY, true)
            val player = service.get().onGetSession(client).player
            val songs = listOf("a", "b").map {
                Song(it, "phone", it, "Nilo", "Viagem", "Faixas", "$it.wav", "audio/wav", local="content://test/$it")
            }
            val saved = Checkpoint(ids=listOf("a","b","a"), current=2, position=3210,
                shuffle=true, repeat=1, localOnlyIds=listOf("a"))
            val target = NamedQueue("test", "Viagem", 1L, saved)
            val items = app.multiQueueItems(saved, LibraryIndex(songs), target.id)
            val load = checkNotNull(app.playback.loadNamedQueue)
            load(null, target, items)
            assertEquals(saved, player.captureQueue())
            assertFalse(player.playWhenReady)
            assertTrue(runCatching { load(null, target, items) }.exceptionOrNull() is MultiQueueRefusal)
            assertEquals(saved, player.captureQueue())
        } finally { service.destroy() }
        assertNull(app.playback.loadNamedQueue)
    }

    @Test fun sessionKeepsTheSingleSelectionAndTheOfflineOccurrences() = runBlocking(Dispatchers.IO) {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        val a = File.createTempFile("audioA", ".wav", app.cacheDir)
        val b = File.createTempFile("audioB", ".wav", app.cacheDir)
        fun row(id: String, file: File) = Song(id, "phone", id, "Nilo", "Viagem",
            "Faixas", file.name, "audio/wav", local = Uri.fromFile(file).toString())
        try {
            app.dao.save(row("a", a))
            app.dao.save(row("b", b))
            val saved = Checkpoint(ids = listOf("a","b","a"), current = 2, position = 3210,
                shuffle = false, repeat = 1, localOnlyIds = listOf("a"))
            val target = NamedQueue("named", "Viagem", 1L, saved)
            val resolved = app.resolveNamedQueue(target)
            assertEquals(saved.ids, resolved.map { it.mediaId })
            assertEquals(listOf(app.profiles.active.id, null, app.profiles.active.id), resolved.map { it.travelOwner })
            assertTrue(resolved.all { it.requestMetadata.extras?.getString(MULTI_QUEUE_OWNER) == "named" })
            val single = target.copy(queue=saved.copy(ids=listOf("b"),current=0,localOnlyIds=emptyList()))
            assertEquals("b", app.resolveNamedQueue(single).single().mediaId)
            assertTrue(a.delete())
            assertTrue(runCatching { app.resolveNamedQueue(target) }.exceptionOrNull() is MultiQueueRefusal)
        } finally {
            a.delete()
            b.delete()
        }
    }
}
