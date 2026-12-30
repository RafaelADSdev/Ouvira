package app.ouvira

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class YouTubeLinksDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val video = musicPage("https://youtu.be/Exemplo1234")!!
    private val calls = AtomicInteger()
    private var selected: ChannelLink? = null
    private val downloads = mutableListOf<String>()

    private fun show(reply: (Int) -> YouTubePagesTest.Reply) {
        val web = YouTubePages({}) { address ->
            assertEquals("https://www.youtube.com/watch?v=Exemplo1234", address.toString())
            reply(calls.incrementAndGet())
        }
        compose.setContent {
            MaterialTheme {
                YouTubeLinksDialog(video, "Título", web, dismiss = {}, openVideo = {}, download = { downloads += it }, choose = { selected = it })
            }
        }
        compose.onNodeWithText("Procurar links").assertIsDisplayed()
        assertEquals(0, calls.get())
    }

    private fun awaitText(text: String) {
        compose.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun confirmPageThenChooseOneHostWithoutRequestingTheFile() {
        show { YouTubePagesTest.Reply("""<meta name="description" content="Baixe https://audio.example/Teste.mp3?key=hidden">""") }
        compose.onNodeWithText("Procurar links").performClick()
        awaitText("audio.example")
        compose.onNodeWithText("key=hidden", substring = true).assertDoesNotExist()
        assertNull(selected)
        compose.onNodeWithText("audio.example").performClick()
        compose.runOnIdle { assertEquals("audio.example", selected?.url?.host) }
        assertEquals(1, calls.get())
    }

    @Test fun audioCanBeChosenWithoutReadingTheDescription() {
        show { error("Nenhuma consulta é necessária") }
        compose.onNodeWithText("Baixar áudio ou vídeo").performClick()
        compose.runOnIdle { assertEquals(listOf(""), downloads) }
        assertEquals(0, calls.get())
    }

    @Test fun retryIsExplicitAndAnEmptyDescriptionDoesNotOfferDownload() {
        show { if (it == 1) YouTubePagesTest.Reply("", 429)
            else YouTubePagesTest.Reply("""<meta name="description" content="Vídeo sem download">""") }
        compose.onNodeWithText("Procurar links").performClick()
        awaitText("Tentar novamente")
        assertEquals(1, calls.get())
        compose.onNodeWithText("Tentar novamente").performClick()
        awaitText("Não encontramos")
        assertEquals(2, calls.get())
        compose.onNodeWithText("Baixar").assertDoesNotExist()
        compose.onNodeWithText("Abrir no YouTube").assertExists()
        assertNull(selected)
    }
}
