package app.ouvira.libraryui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.ouvira.Song
import app.ouvira.SongRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class LibraryLegibilityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longTrackWrapsAtLargeFontAndKeepsBothActionsReachable() {
        val title = "Chuva sobre a cidade vazia"
        val song = Song("track", "local", title, "Marina Silva", "Álbum", "Pasta", "a.mp3", "audio/mpeg",
            duration = 183_000, local = "content://library-test/track")
        var played = false
        var opened = false
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                MaterialTheme {
                    Column { SongRow(song, false, false, { opened = true }, { played = true }) }
                }
            }
        }

        val layout = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(title, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertEquals(2, layout.single().lineCount)
        assertFalse(layout.single().hasVisualOverflow)
        compose.onNodeWithText("3:03").assertIsDisplayed()
        compose.onNodeWithContentDescription("Celular").assertIsDisplayed()

        val options = compose.onNodeWithContentDescription("Opções de $title")
        // Material may draw a smaller icon button inside its accessible touch target.
        options.assertTouchWidthIsEqualTo(48.dp)
        options.assertTouchHeightIsEqualTo(48.dp)
        options.performClick()
        compose.onNodeWithText(title).performClick()
        compose.runOnIdle {
            assertTrue(opened)
            assertTrue(played)
        }
    }
}
