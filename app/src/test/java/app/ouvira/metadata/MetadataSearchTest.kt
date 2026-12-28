package app.ouvira

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],qualifiers="w360dp-h800dp",application=Application::class)
class MetadataSearchTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val net=MetadataNet { MetadataFake(it,200,METADATA_TEST_RESULT.toByteArray()) }
    private val used=mutableListOf<MetadataTerms>()

    private fun open(terms:MetadataTerms)=compose.setContent {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            MetadataSearch({ terms },emptyList(),net.online,{ true },{ used.add(it) },{})
        }
    }

    @Test fun nothingIsSentBeforeTheTermsAreConfirmed() {
        open(MetadataTerms("Na estrada","Lia"))
        compose.waitForIdle()
        assertTrue(net.calls.isEmpty())
        compose.onNodeWithText("Buscar no MusicBrainz").performClick()
        compose.onNodeWithText("Enviar busca ao MusicBrainz?").assertExists()
        assertTrue(net.calls.isEmpty())
        compose.onNodeWithText("Cancelar").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(net.calls.isEmpty())
        compose.onNodeWithText("Buscar no MusicBrainz").performClick()
        compose.onNodeWithText("Enviar busca").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(32,TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Na estrada").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1,net.calls.size)
        compose.onAllNodesWithText("Usar nos campos").onFirst().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(MetadataTerms("Na estrada","Lia & Bia","Coletânea")),used) }
    }

    @Test fun privateTermsDisableTheSend() {
        open(MetadataTerms("fulano@example.com"))
        compose.onNodeWithText("Buscar no MusicBrainz").performClick()
        compose.onNodeWithText("Enviar busca").assertIsNotEnabled()
        assertTrue(net.calls.isEmpty())
    }
}
