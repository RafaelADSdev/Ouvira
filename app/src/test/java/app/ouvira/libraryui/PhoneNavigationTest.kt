package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[34], qualifiers="w320dp-h568dp", application=Application::class)
class PhoneNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun largeFontKeepsCategoryChooserLabelAndOpensIt() {
        var choice = Section.FOLDERS
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                MaterialTheme { LibraryCategories(choice, { choice = it }, {}) }
            }
        }
        compose.onNodeWithText("Categorias").assertIsDisplayed().performClick()
        compose.onNodeWithText("Recentes").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Section.RECENT, choice) }
    }

    @Test fun narrowPhoneCanReachAllEightSectionsAndRefreshAtLargeFont() {
        var choice: Section? = null
        var refreshed = false
        val destinations = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.8f)) {
                MaterialTheme {
                    Column {
                        Box(Modifier.weight(1f)) {
                            CategoryChoices(Section.ARTISTS, { choice = it }, { refreshed = true })
                        }
                        PhoneNavigation("home") { destinations.add(it) }
                    }
                }
            }
        }
        compose.onNodeWithText("Artistas").assertIsSelected()
        Section.entries.forEach { section ->
            val layout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(section.title).performScrollTo().assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp).performClick()
            compose.onNodeWithText(section.title, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertFalse(section.title, layout.single().hasVisualOverflow)
            compose.runOnIdle { assertEquals(section, choice) }
        }
        compose.onNodeWithText("Atualizar biblioteca").performScrollTo().performClick()
        listOf("Biblioteca","Ouvira DJ","Downloads","Mais opções").forEach {
            compose.onNodeWithContentDescription(it).assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        }
        compose.runOnIdle {
            assertTrue(refreshed)
            assertEquals(listOf("home","dj","downloads","menu"),destinations)
        }
    }
}
