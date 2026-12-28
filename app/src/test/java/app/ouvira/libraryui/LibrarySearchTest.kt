package app.ouvira.libraryui

import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import app.ouvira.MainActivity
import app.ouvira.MusicService
import app.ouvira.Ouvira
import app.ouvira.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class LibrarySearchTest {
    @get:Rule(order = 0)
    val setup = object : ExternalResource() {
        private lateinit var app: Ouvira
        private lateinit var service: ServiceController<MusicService>

        override fun before() {
            app = ApplicationProvider.getApplicationContext()
            runBlocking(Dispatchers.IO) {
                app.db.clearAllTables()
                app.db.withTransaction {
                    repeat(5_000) { index ->
                        val title = "Faixa ${index.toString().padStart(4, '0')}"
                        app.dao.save(track("track-$index", title))
                    }
                    app.dao.save(track("orbita", "Órbita final"))
                }
            }
            service = Robolectric.buildService(MusicService::class.java).create()
            val name = ComponentName(app, MusicService::class.java)
            val intent = Intent("androidx.media3.session.MediaLibraryService").setComponent(name)
            shadowOf(app).setComponentNameAndServiceForBindService(name, service.get().onBind(intent))
        }

        override fun after() {
            service.destroy()
            app.scope.cancel()
            app.db.close()
        }
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    @Test fun searchesAndClearsWithoutLeavingTheLargeLibrary() {
        awaitText("Faixa 0000")
        compose.onNodeWithText("Órbita final").assertDoesNotExist()
        val verticalList = hasScrollToIndexAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        compose.onNode(verticalList).performScrollToKey("song:orbita")
        compose.onNodeWithText("Órbita final").assertIsDisplayed()

        compose.onNodeWithContentDescription("Buscar músicas").performClick()
        val field = compose.onNode(hasSetTextAction())
        field.assertIsFocused().performTextInput("sem correspondencia")
        val empty = "Nenhum resultado para “sem correspondencia”"
        awaitText(empty)
        compose.onNodeWithText(empty).assertIsDisplayed().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        )

        field.performTextReplacement("ORBITA")
        field.performImeAction()
        awaitText("Órbita final")
        compose.onNodeWithText("Órbita final").assertIsDisplayed()
        compose.onNodeWithText("Faixa 0000").assertDoesNotExist()

        compose.onNodeWithContentDescription("Limpar busca").performClick()
        awaitText("Faixa 0000")
        compose.onNodeWithText("Faixa 0000").assertIsDisplayed()
    }

    private fun awaitText(text: String) {
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun track(id: String, title: String) = Song(
        id, "local", title, "Lia", "Álbum", "Pasta", "$id.mp3", "audio/mpeg",
        local = "content://library-test/$id", added = 1
    )
}
