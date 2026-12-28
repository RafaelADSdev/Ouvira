package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private object RemoteInput : InputModeManager {
    override val inputMode = InputMode.Keyboard
    override fun requestInputMode(inputMode: InputMode) = inputMode == InputMode.Keyboard
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class DuplicatesScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var state by mutableStateOf(DuplicatesState())
    private val edited = mutableListOf<String>()
    private val compared = mutableListOf<String>()

    private fun song(id: String, folder: String) = Song(id, "pasta", "Aurora", "Lia", "Dia", folder, "$id.mp3", "audio/mpeg",
        200_000, local = "file:///music/$id.mp3", added = 1)
    private val group = DuplicateGroup(DuplicateReason.SAME_TAGS, listOf(song("a", "Pasta A"), song("b", "Pasta B")))

    private fun open(tv: Boolean = false) {
        compose.setContent {
            // Buttons only take focus outside touch mode, as with a remote control.
            val input = if (tv) RemoteInput else LocalInputModeManager.current
            CompositionLocalProvider(LocalInputModeManager provides input) { MaterialTheme {
                DuplicatesContent(state, tv, { false }, {}, {}, { edited += it.id },
                    onIgnore = { state = state.copy(ignored = state.ignored?.ignore(it)) },
                    onRestore = { state = state.copy(ignored = state.ignored?.restore(it)) },
                    onCompare = { compared += it.key }, onStopComparing = {})
            } }
        }
        compose.waitForIdle()
    }
    private fun list() = compose.onNode(hasScrollToNodeAction())
    private fun tap(text: String) {
        list().performScrollToNode(hasText(text))
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    @Test fun ignoresAndUndoes() {
        state = DuplicatesState(listOf(group))
        open()
        tap("Ignorar sugestão")
        compose.onNodeWithText("Nenhuma música repetida para revisar.").assertExists()
        compose.onNodeWithText("Desfazer").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Sugestões (1)").assertExists()
        tap("Ignorar sugestão")
        compose.onNodeWithText("Ignoradas (1)").performClick()
        tap("Mostrar novamente")
        compose.onNodeWithText("Sugestões (1)").assertExists()
        compose.onNodeWithText("Ignoradas (0)").assertExists()
    }

    @Test fun editsTheChosenOriginalAndComparesOnlyWhenAsked() {
        state = DuplicatesState(listOf(group))
        open()
        val edit = hasContentDescription("Editar Aurora, Pasta B")
        list().performScrollToNode(edit)
        compose.onNode(edit).performClick()
        assertEquals(listOf("b"), edited)
        assertTrue(compared.isEmpty())
        tap("Comparar arquivos")
        assertEquals(listOf(group.key), compared)
        compose.runOnIdle { state = state.copy(hashes = group.songs.associate { it.id to FileHash(it.local, it.revision, "x") }) }
        list().performScrollToNode(hasText("SHA-256 igual: os arquivos são idênticos."))
    }

    @Test fun unreadableDecisionsCannotBeReplaced() {
        state = DuplicatesState(listOf(group), ignored = null)
        open()
        list().performScrollToNode(hasText("Ignorar sugestão"))
        compose.onNodeWithText("Ignorar sugestão").assertIsNotEnabled()
    }

    @Test fun televisionStartsFocusedAndFollowsTheUndo() {
        state = DuplicatesState(listOf(group))
        open(tv = true)
        compose.onNodeWithText("Sugestões (1)").assertIsFocused()
        tap("Ignorar sugestão")
        compose.onNodeWithText("Desfazer").assertIsFocused()
    }
}
