package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class PlaylistLinkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val a = ImportEntry(ImportTrack("Um", "Ana", duration = 187000, reference = "YouTube abc12345678"))
    private val b = ImportEntry(ImportTrack("Dois", "Bia", reference = "YouTube def12345678"))
    private val draft = ImportedPlaylist(shortId("test"), "Passeio", listOf(a, b, a))
    private val local = Song("a", "x", "Um", "Ana", "Ar", "Pasta", "Um.mp3", "audio/mpeg",
        local = "content://x/document/um", duration = 187000)

    @Test fun canonicalPublicLinksOnly() {
        for (host in listOf("music.youtube.com", "www.youtube.com")) {
            assertEquals("PLabc123", musicPage("https://$host/playlist?list=PLabc123&si=tracking")?.publicPlaylistId())
            assertNull(musicPage("https://$host/watch?v=abc12345678&list=PLabc123")?.publicPlaylistId())
            assertNull(musicPage("https://$host/playlist?list=RDabc123")?.publicPlaylistId())
        }
        assertNull(musicPage("https://other.test/playlist?list=PLabc123")?.publicPlaylistId())
    }

    @Test fun pagesKeepRepeatsAndStopWhenAccessEnds() = runBlocking {
        assertEquals(draft.entries, collectPlaylistPages({}) { yield(listOf(a, b)); yield(listOf(a)) })
        assertTrue(runCatching { collectPlaylistPages({}) { yield(emptyList()) } }.exceptionOrNull() is CatalogIssue)
        var active = true
        var next = false
        runCatching { collectPlaylistPages({ check(active) }) {
            active = false
            yield(listOf(a))
            next = true
        } }
        assertFalse(next)
    }

    @Test fun onlyCopiesOnThePhoneAvoidTheDownload() {
        val source = PublicPlaylist(draft, null, 0)
        assertEquals(listOf(local, null, local), playlistPreview(source, LibraryIndex(listOf(local)), emptyList()).matches)
        val cloud = local.copy(local = "", remote = "file")
        val preview = playlistPreview(source, LibraryIndex(listOf(cloud)), emptyList())
        assertEquals(listOf(null, null, null), preview.matches)
        assertEquals(2, preview.downloads)
    }

    @Test fun finishedSongsTakeTheirPlaceWithoutUndoingEdits() {
        fun slots(vararg songs: String) = songs.mapIndexed { i, song -> PlaylistSlot("P", i, "v$i", song) }
        assertEquals(listOf("a", "c"), placeSongs(listOf("c"), slots("", "", "c"), slots("a", "", "c")))
        assertEquals(listOf("c", "a", "b"), placeSongs(listOf("c", "a"), slots("a", "", "c"), slots("a", "b", "c")))
        assertEquals(listOf("x", "b"), placeSongs(listOf("x"), slots("a", ""), slots("a", "b")))
        assertEquals(listOf("a", "b", "a"), placeSongs(listOf("b"), slots("", "b", ""), slots("a", "b", "a")))
    }

    @Test fun selectAllAndIndividualPositions() {
        var saved: Pair<PlaylistPreview, Int>? = null
        compose.setContent { MaterialTheme {
            PlaylistPicker(PlaylistPreview(draft, null, listOf(local, null, local), hidden = 3), "content://x/tree/primary%3AMusic",
                0, listOf(192), false, null, {}, {}) { result, rate -> saved = result to rate }
        } }
        compose.onNodeWithText("Baixar (1)").assertIsEnabled()
        compose.onNodeWithText("3 vídeos da lista são privados ou foram removidos.").assertExists()
        compose.onNodeWithText("Selecionar tudo").performClick()
        compose.onNodeWithText("Salvar playlist (0)").assertIsNotEnabled()
        compose.onNodeWithText("Dois").performClick()
        compose.onNodeWithText("Qualidade · Original").performClick()
        compose.onNodeWithText("MP3 192 kbps").performClick()
        compose.onNodeWithText("Baixar (1)").performClick()
        compose.runOnIdle {
            assertEquals(listOf(b), saved?.first?.list?.entries)
            assertEquals(192, saved?.second)
        }
    }

    @Test fun missingFolderIsRequestedBeforeTheDownload() {
        var chosen = false
        compose.setContent { MaterialTheme {
            PlaylistPicker(PlaylistPreview(draft, null, listOf(null, null, null)), "", 0, null, false, null, {},
                { chosen = true }) { _, _ -> error("Sem pasta") }
        } }
        compose.onNodeWithText("Escolher pasta").performClick()
        compose.runOnIdle { assertTrue(chosen) }
    }
}
