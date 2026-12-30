package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import app.ouvira.access.PartyMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h680dp", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalPartyScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val room = LocalParty("host")
    private val songs = LibraryIndex(listOf(
        Song("one", "manual", "Órbita", "Ana", "Dia", "Pasta", "one.mp3", "audio/mpeg"),
        Song("two", "manual", "Horizonte", "Bia", "Dia", "Pasta", "two.mp3", "audio/mpeg")
    ))
    private var ended = false
    private var played = emptyList<String>()

    private fun showParty() {
        compose.setContent {
            MaterialTheme(colorScheme = skinColors(Skin.AMOLED)) {
                LocalPartyContent(room, songs, back = {}, message = {}, allowed = { true },
                    end = { ended = true }, play = { requests -> played = requests.map { it.track } })
            }
        }
    }

    @Test fun searchRequestVoteAndPlayOnSmallPhone() {
        showParty()
        compose.onNodeWithText("Novo convidado").assertIsDisplayed()
        compose.onNodeWithText("Encerrar festa").assertDoesNotExist()
        compose.onNodeWithText("Fila (0)").performClick()
        compose.onNodeWithText("Escolher uma música").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("orbita")
        compose.onNodeWithText("Horizonte").assertDoesNotExist()
        compose.onNodeWithText("Órbita").performClick()
        compose.onNodeWithText("Fila (1)").performClick()
        compose.onNodeWithText("Votar").performClick()
        compose.onNodeWithText("Anfitrião · 1 voto").assertExists()
        compose.onNodeWithText("Retirar voto").performClick()
        compose.onNodeWithText("Anfitrião · 0 votos").assertExists()
        compose.onNodeWithText("Tocar fila").performClick()
        compose.runOnIdle { assertEquals(listOf("one"), played) }
    }

    @Test fun guestCannotApproveOrPlayAndEndingRequiresConfirmation() {
        showParty()
        compose.onNodeWithContentDescription("Opções da festa").performClick()
        compose.onNodeWithText("Organizar fila").performClick()
        compose.onNodeWithText("Com aprovação").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(PartyMode.DJ, room.party.settings.mode) }
        compose.onNodeWithText("Novo convidado").performClick()
        val nickname = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        nickname.performTextInput("anfitrião")
        compose.onNodeWithText("Entrar").assertIsNotEnabled()
        nickname.performTextReplacement("Lia")
        compose.onNodeWithText("Entrar").performClick()
        compose.onNodeWithText("Horizonte").performClick()
        compose.onNodeWithText("Fila (1)").performClick()
        compose.onNodeWithText("Aguardando aprovação").assertExists()
        compose.onNodeWithText("Aprovar").assertDoesNotExist()
        compose.onNodeWithText("Tocar fila").assertDoesNotExist()
        compose.onNodeWithText("Trocar").performClick()
        compose.onNodeWithText("Anfitrião").performClick()
        compose.onNodeWithText("Aprovar").performClick()
        compose.onNodeWithText("Tocar fila").assertIsDisplayed()
        compose.onNodeWithContentDescription("Opções da festa").performClick()
        compose.onNodeWithText("Encerrar festa").performClick()
        compose.onNodeWithText("Cancelar").performClick()
        compose.runOnIdle { assertFalse(ended) }
        compose.onNodeWithContentDescription("Opções da festa").performClick()
        compose.onNodeWithText("Encerrar festa").performClick()
        compose.onNodeWithText("Encerrar").performClick()
        compose.runOnIdle { assertTrue(ended) }
    }
}
