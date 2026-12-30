package app.ouvira.tvui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.ouvira.Song
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Controls only take focus outside touch mode, which is the only mode a remote has. */
private object Remote : InputModeManager {
    override val inputMode = InputMode.Keyboard
    override fun requestInputMode(inputMode: InputMode) = inputMode == InputMode.Keyboard
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television", application = Application::class)
class TvHomeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun song(id: String, title: String) =
        Song(id, "pasta", title, "Lia", "Dia", "Pasta", "$id.mp3", "audio/mpeg")

    private val library = listOf(song("a", "Aurora"), song("b", "Brisa"), song("c", "Cais"))
    private var songs by mutableStateOf(library)
    private var currentId by mutableStateOf<String?>(null)
    private var restricted by mutableStateOf(false)
    private var covered by mutableStateOf(false)
    private var onHome by mutableStateOf(true)
    private val routes = mutableListOf<String>()
    private val played = mutableListOf<String>()
    private var opened = 0

    private fun remote(content: @Composable () -> Unit) {
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides Remote) { MaterialTheme { content() } }
        }
        compose.waitForIdle()
    }

    private fun open() = remote {
        val screens = rememberSaveableStateHolder()
        if (onHome) screens.SaveableStateProvider("home") {
            TvHome(
                songs = songs, currentId = currentId, playing = false, profileName = "Principal",
                restricted = restricted, covered = covered, onTop = onHome,
                go = { routes += it; onHome = false },
                play = { rows, index -> played += rows[index].id },
                previous = {}, toggle = {}, next = {}, openPlayer = { opened++ }, chooseFiles = {},
            )
        } else Text("Outra tela")
    }

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        awaitFocus()
    }

    private fun row(title: String) = compose.onNode(hasText(title) and hasClickAction())

    private fun change(block: () -> Unit) {
        compose.runOnIdle(block)
        awaitFocus()
    }

    private fun awaitFocus() {
        // Restoration may first scroll a lazy row into view, then focus it on the next frame.
        compose.mainClock.advanceTimeBy(64)
        compose.waitForIdle()
    }

    @Test fun remoteCrossesMenuAndSongsAndReturnsWhereItWas() {
        open()
        row("Aurora").assertIsFocused()
        press(Key.DirectionDown)
        row("Brisa").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf("b"), played)

        press(Key.DirectionLeft)
        row("Biblioteca").assertIsFocused()
        press(Key.DirectionDown)
        row("Minhas filas").assertIsFocused()
        press(Key.DirectionRight)
        row("Brisa").assertIsFocused()
        press(Key.DirectionLeft)
        row("Minhas filas").assertIsFocused()

        press(Key.DirectionCenter)
        assertEquals(listOf("multiQueue"), routes)
        compose.onNodeWithText("Outra tela").assertExists()
        change { onHome = true }
        row("Minhas filas").assertIsFocused()
        press(Key.DirectionRight)
        row("Brisa").assertIsFocused()
    }

    @Test fun emptyLibraryStartsOnItsActionAndMovesToTheFirstSongWhenItArrives() {
        songs = emptyList()
        open()
        row("Escolher músicas").assertIsFocused()
        press(Key.DirectionLeft)
        row("Biblioteca").assertIsFocused()
        press(Key.DirectionRight)
        row("Escolher músicas").assertIsFocused()
        change { songs = library }
        row("Aurora").assertIsFocused()
    }

    @Test fun searchIsUsableWithoutTouch() {
        open()
        press(Key.DirectionUp)
        row("Buscar na biblioteca").assertIsFocused()
        press(Key.DirectionCenter)
        compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("bri")
        press(Key.DirectionDown)
        row("Brisa").assertIsFocused()
        compose.onNodeWithText("Aurora").assertDoesNotExist()
        compose.onNodeWithText("Busca: bri").assertExists()
        change { compose.activity.onBackPressedDispatcher.onBackPressed() }
        row("Buscar na biblioteca").assertIsFocused()
        compose.onNodeWithText("Aurora").assertExists()
    }

    @Test fun playerIsOneStepAwayFromTheCurrentSong() {
        currentId = "b"
        open()
        row("Brisa").assertIsFocused()
        compose.onNodeWithContentDescription("Reproduzir").assertExists()
        compose.onNodeWithText("Abrir player").performSemanticsAction(SemanticsActions.RequestFocus)
        press(Key.DirectionCenter)
        assertEquals(1, opened)
        press(Key.DirectionLeft)
        row("Brisa").assertIsFocused()
    }

    @Test fun coveredHomeLetsGoOfTheRemoteAndTakesItBack() {
        open()
        press(Key.DirectionDown)
        change { covered = true }
        row("Brisa").assertIsNotFocused()
        change { covered = false }
        row("Brisa").assertIsFocused()
    }

    @Test fun protectedProfileGetsNoNewAdministrationShortcuts() {
        restricted = true
        open()
        compose.onNodeWithText("Perfis").assertExists()
        compose.onNodeWithText("Integrações").assertDoesNotExist()
        for (label in listOf("Configurações", "Pastas e contas", "Importar playlists", "Biblioteca do PC", "Seleção para amigos"))
            compose.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun profileShortcutsAreAGridTheRemoteCanCross() {
        remote {
            val focus = rememberTvFocus("go:listening")
            LaunchedEffect(Unit) { focus.restore() }
            TvShortcuts(focus) { routes += it }
        }
        row("Minha escuta").assertIsFocused()
        press(Key.DirectionRight)
        row("Ouvira DJ").assertIsFocused()
        press(Key.DirectionDown)
        row("Downloads").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf("downloads"), routes)
        compose.onNodeWithText("Playlists por regras").assertDoesNotExist()
        compose.onNodeWithText("Áudio e filas").assertExists()
    }
}
