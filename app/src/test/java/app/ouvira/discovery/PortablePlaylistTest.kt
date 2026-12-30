package app.ouvira

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],manifest=Config.NONE,application=android.app.Application::class)
class PortablePlaylistTest {
    @Test fun readsPreviouslyImportedPlaylistsWithoutChangingTheirEntries(){
        val context = ApplicationProvider.getApplicationContext<Context>()
        val data = requireNotNull(javaClass.getResourceAsStream("/portable-v1.json"))
            .bufferedReader().use { it.readText() }
        context.getSharedPreferences("ouvira_imported_playlists", Context.MODE_PRIVATE)
            .edit().putString("local", data).apply()
        val store = ImportLibraryStore(context)
        val lists = store.load("local")
        val entries=lists.single().entries
        assertEquals(listOf("Manhã","","Manhã"),entries.map{it.track.title})
        assertNull(entries.first().choice)
        assertEquals("YouTube a1234567890",entries[1].track.reference)
        assertEquals("Manhã (ao vivo)",entries.last().choice?.recording?.title)
        assertTrue(store.load("other").isEmpty())
    }
}
