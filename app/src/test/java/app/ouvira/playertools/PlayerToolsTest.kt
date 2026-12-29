package app.ouvira.playertools

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.ouvira.PlaybackProgressBar
import app.ouvira.PlayerContent
import app.ouvira.Song
import app.ouvira.playerToolColumns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class PlayerToolsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val sampleSong = Song(
        id = "track-1",
        source = "local",
        title = "Chuva sobre a cidade vazia",
        artist = "Marina Silva",
        album = "Noite Clara",
        folder = "Músicas",
        fileName = "chuva.flac",
        mime = "audio/flac",
        duration = 183_000L,
        local = "content://player-test/track-1"
    )

    @Test fun allFourToolsAreDiscoverableAndOpenTheirPanels() {
        val opened = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                PlayerContent(
                    song = sampleSong,
                    playing = false,
                    shuffle = false,
                    repeat = 0,
                    queueCount = 4,
                    notice = "",
                    equalizerLabel = null,
                    timerLabel = null,
                    active = true,
                    onClose = {},
                    onMore = {},
                    onFavorite = {},
                    onShuffle = {},
                    onPrevious = {},
                    onToggle = {},
                    onNext = {},
                    onRepeat = {},
                    onOpenTool = { opened += it },
                    progress = { PlaybackProgressBar(positionMs = 62_000L, durationMs = sampleSong.duration) },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        compose.onNodeWithText("Tocando agora").assertIsDisplayed()
        for (label in listOf("Letra", "Fila", "Equalizador", "Temporizador")) {
            compose.onNodeWithText(label)
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
                .performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf("lyrics", "queue", "eq", "timer"), opened)
        }
    }

    @Test fun activeEqualizerAndTimerExposeStatusAndAccessibilityState() {
        val opened = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                PlayerContent(
                    song = sampleSong,
                    playing = true,
                    shuffle = true,
                    repeat = 2,
                    queueCount = 2,
                    notice = "",
                    equalizerLabel = "Rock",
                    timerLabel = "22:30",
                    active = true,
                    onClose = {},
                    onMore = {},
                    onFavorite = {},
                    onShuffle = {},
                    onPrevious = {},
                    onToggle = {},
                    onNext = {},
                    onRepeat = {},
                    onOpenTool = { opened += it },
                    progress = { PlaybackProgressBar(positionMs = 45_000L, durationMs = sampleSong.duration) },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        compose.onNodeWithText("Rock").assertIsDisplayed()
        compose.onNodeWithText("Até 22:30").assertIsDisplayed()
        compose.onNodeWithText("Temporizador")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ativo, para às 22:30"))
            .performClick()
        compose.onNodeWithText("Equalizador")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Rock"))
            .performClick()
        compose.runOnIdle {
            assertEquals(listOf("timer", "eq"), opened)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp")
    fun narrow320dpWithLargeFontKeepsToolsReadableAndClickable() {
        assertEquals(2, playerToolColumns(288.dp, 1.0f))
        assertEquals(1, playerToolColumns(288.dp, 1.8f))

        val opened = mutableListOf<String>()
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                MaterialTheme {
                    PlayerContent(
                        song = sampleSong,
                        playing = false,
                        shuffle = false,
                        repeat = 0,
                        queueCount = 1,
                        notice = "",
                        equalizerLabel = null,
                        timerLabel = null,
                        active = true,
                        onClose = {},
                        onMore = {},
                        onFavorite = {},
                        onShuffle = {},
                        onPrevious = {},
                        onToggle = {},
                        onNext = {},
                        onRepeat = {},
                        onOpenTool = { opened += it },
                        progress = { PlaybackProgressBar(positionMs = 30_000L, durationMs = sampleSong.duration) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        for (label in listOf("Letra", "Fila", "Equalizador", "Temporizador")) {
            compose.onNodeWithText(label)
                .performScrollTo()
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
                .performClick()

            val layout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertFalse("Unexpected visual overflow for $label", layout.single().hasVisualOverflow)
        }

        compose.runOnIdle {
            assertEquals(listOf("lyrics", "queue", "eq", "timer"), opened)
        }
    }

    @Test
    @Config(qualifiers = "w640dp-h320dp-land")
    fun landscapeKeepsControlsAndAllFourToolsReachable() {
        val opened = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                PlayerContent(
                    song = sampleSong,
                    playing = false,
                    shuffle = false,
                    repeat = 0,
                    queueCount = 3,
                    notice = "",
                    equalizerLabel = null,
                    timerLabel = null,
                    active = true,
                    onClose = {},
                    onMore = {},
                    onFavorite = {},
                    onShuffle = {},
                    onPrevious = {},
                    onToggle = {},
                    onNext = {},
                    onRepeat = {},
                    onOpenTool = { opened += it },
                    progress = { PlaybackProgressBar(positionMs = 15_000L, durationMs = sampleSong.duration) },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        compose.onNodeWithText("Tocando agora").assertIsDisplayed()
        compose.onNodeWithContentDescription("Reproduzir").performScrollTo().assertIsDisplayed()
        for (label in listOf("Letra", "Fila", "Equalizador", "Temporizador")) {
            compose.onNodeWithText(label)
                .performScrollTo()
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
                .performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf("lyrics", "queue", "eq", "timer"), opened)
        }
    }
}
