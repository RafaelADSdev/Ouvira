package app.ouvira.access

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule as TestRule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Percorre a tela com o estado real em memória. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = android.app.Application::class)
class AccessScreenTest {
    @get:TestRule val compose = createAndroidComposeRule<ComponentActivity>()
    private var state by mutableStateOf(AccessState())
    private var profiles by mutableStateOf(ProfileList("local", mapOf("local" to "Principal", "bia" to "Bia")))
    private var closed = false

    private fun open() = compose.setContent {
        AccessContent(state, profiles, listOf(AccessTrack("t1", "Canção", "Autora", "s1")), mapOf("s1" to "Pasta"), { closed = true }, {}) { state = state.it() }
    }
    private fun tap(text: String) { compose.onNode(hasText(text) and hasClickAction()).performScrollTo().performClick(); compose.waitForIdle() }

    @Test fun createGroupAddMemberShareAndCheck() {
        open()
        compose.onNodeWithText("O perfil ativo ainda não participa de nenhum grupo.").assertExists()
        tap("Criar grupo")
        compose.onNode(hasSetTextAction()).performTextInput("Família")
        tap("Criar grupo")
        tap("Família")
        tap("Adicionar perfil")
        compose.onNodeWithText("Bia").assertExists()
        tap("Salvar")
        assertEquals(setOf("local", "bia"), state.members.map { it.profile }.toSet())
        tap("Compartilhar músicas")
        compose.onNodeWithText("Buscar música").performTextInput("cancao")
        compose.onNodeWithText("Canção").performScrollTo().performClick()
        tap("Compartilhar")
        assertEquals("t1", state.shares.single().track)
        tap("Nova regra")
        tap("Salvar regra")
        val group = state.groups.single().id
        val offline = AccessRequest("bia", AccessAction.OFFLINE, group, "s1", "t1")
        assertEquals(AccessReason.RULE, state.decide(offline, System.currentTimeMillis()).reason)
        assertTrue(state.decide(offline.copy(action = AccessAction.LISTEN), System.currentTimeMillis()).allowed)
    }

    @Test fun refusalIsShownAndSwitchingProfileLeavesThePrivatePage() {
        state = AccessState().createGroup("local", "Casa", null, 1, "g")
        open()
        tap("Casa")
        compose.onNodeWithText("Participantes").assertExists()
        profiles = profiles.copy(active = "bia")
        compose.waitForIdle()
        compose.onNodeWithText("Casa").assertDoesNotExist()
        tap("Usar convite")
        compose.onNode(hasSetTextAction()).performTextInput("ERRADO")
        tap("Entrar no grupo")
        compose.onNodeWithText("Convite inválido, vencido ou já utilizado.").assertExists()
        compose.onNodeWithContentDescription("Voltar").performClick()
        compose.onNodeWithContentDescription("Voltar").performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test fun principalBlocksASourceForAnotherProfile() {
        open()
        tap("Bia")
        tap("Pasta")
        val request = AccessRequest("bia", AccessAction.LISTEN, source = "s1", track = "t1")
        assertEquals(AccessReason.SOURCE, state.decide(request, System.currentTimeMillis()).reason)
        tap("Pasta")
        assertTrue(state.decide(request, System.currentTimeMillis()).allowed)
    }
}
