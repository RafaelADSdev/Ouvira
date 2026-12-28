package app.ouvira.libraryui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class LibraryWelcomeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun actionsOnlyRunOnTap() {
        val opened = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                LibraryWelcome("local", true,
                    { opened.add("pasta") }, { opened.add("arquivos") }, { opened.add("drive") },
                    { opened.add("privacidade") })
            }
        }

        compose.onNodeWithText("Modo visitante").assertExists()
        compose.runOnIdle { assertEquals(emptyList<String>(), opened) }
        compose.onNodeWithText("Escolher pasta do celular").performClick()
        compose.onNodeWithText("Selecionar arquivos").performClick()
        compose.onNodeWithText("Usar Google Drive").performClick()
        compose.onNodeWithText("Privacidade e permissões").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("pasta", "arquivos", "drive", "privacidade"), opened) }
    }

    @Test fun dismissalSurvivesLeavingAndReturningAndIsScopedToTheProfile() {
        var profile by mutableStateOf("local")
        var visible by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (visible) LibraryWelcome(profile, true, {}, {}, {}, {})
            }
        }

        compose.onNodeWithText("Dispensar ajuda").performScrollTo().performClick()
        compose.onNodeWithText("Modo visitante").assertDoesNotExist()
        compose.onNodeWithText("Escolher pasta do celular").assertIsDisplayed()
        compose.onNodeWithText("Selecionar arquivos").assertIsDisplayed()
        compose.onNodeWithText("Usar Google Drive").assertIsDisplayed()

        compose.runOnIdle { visible = false }
        compose.onNodeWithText("Sua biblioteca").assertDoesNotExist()
        compose.runOnIdle { visible = true }
        compose.onNodeWithText("Mostrar ajuda").assertExists()
        compose.runOnIdle { profile = "outro-perfil" }
        compose.onNodeWithText("Dispensar ajuda").assertExists()
        compose.runOnIdle { profile = "local" }
        compose.onNodeWithText("Mostrar ajuda").performScrollTo().performClick()
        compose.onNodeWithText("Modo visitante").assertExists()
    }

    @Test fun protectedProfileShowsNoImportShortcuts() {
        compose.setContent {
            MaterialTheme {
                LibraryWelcome("protegido", false, {}, {}, {}, {})
            }
        }

        compose.onNodeWithText("Escolher pasta do celular").assertDoesNotExist()
        compose.onNodeWithText("Selecionar arquivos").assertDoesNotExist()
        compose.onNodeWithText("Usar Google Drive").assertDoesNotExist()
        compose.onNodeWithText("Privacidade e permissões").assertIsDisplayed()
    }
}
