package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private object AboutRemote : InputModeManager {
    override val inputMode = InputMode.Keyboard
    override fun requestInputMode(inputMode: InputMode) = inputMode == InputMode.Keyboard
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class AboutScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val snapshot = AboutSnapshot(listOf(
        AboutSection("Aplicativo", listOf(AboutFact("Versão", "9.9.9 (99)"))),
        AboutSection("Rede", listOf(AboutFact("Conexão", "Wi-Fi"))),
    ))
    private val copies = mutableListOf<String>()

    private fun open(television: Boolean = false, restricted: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides AboutRemote) {
                MaterialTheme {
                    AboutContent(snapshot, television, restricted, onBack = {}, onRefresh = {},
                        onCopy = { copies += it; true })
                }
            }
        }
        compose.waitForIdle()
    }

    private fun button(text: String) = compose.onNode(hasText(text) and hasClickAction())

    @Test fun showsNewPipeVersionAndIncludedNoticesOffline() {
        open()
        compose.onNodeWithText("NewPipe Extractor 0.27.1").performScrollTo().assertIsDisplayed()
        button("Ver licença do NewPipe").performScrollTo().performClick()
        compose.onNodeWithText("GNU GPL 3.0").assertIsDisplayed()
        compose.onNodeWithText("GNU GENERAL PUBLIC LICENSE", substring = true).assertExists()
        button("Fechar").performClick()
        button("Ver avisos das dependências do NewPipe").performScrollTo().performClick()
        compose.onNodeWithText("Dependências do NewPipe").assertIsDisplayed()
        compose.onNodeWithText("Protocol Buffers Java Lite", substring = true).assertExists()
        button("Fechar").performClick()
    }

    @Test fun reportIsOptionalAndCopiedOnlyWithConsent() {
        open()
        compose.onNodeWithText("Relatório técnico do Ouvira").assertDoesNotExist()
        button("Ver relatório").performScrollTo().performClick()
        button("Copiar relatório").performScrollTo().performClick()
        button("Cancelar").performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), copies) }

        button("Copiar relatório").performScrollTo().performClick()
        button("Copiar").performClick()
        compose.runOnIdle { assertEquals(listOf(aboutReport(snapshot)), copies) }
        compose.onNodeWithText("Relatório copiado.").performScrollTo().assertIsDisplayed()
    }

    @Test fun protectedProfileSeesNoPathToManagement() {
        open(restricted = true)
        compose.onNodeWithText("peça ajuda ao responsável", substring = true).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Mais opções", substring = true).assertCountEquals(0)
    }

    @Test @Config(qualifiers = "w960dp-h540dp-land-television")
    fun remoteStartsOnDiagnosisAndMovesDown() {
        open(television = true)
        compose.onNodeWithTag("about:Aplicativo").assertIsFocused()
        compose.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        compose.waitForIdle()
        compose.onNodeWithTag("about:Rede").assertIsFocused()
    }
}
