package app.ouvira

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class TravelContentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun track(n: Int) = Song("id$n", "local", "Faixa $n", "Artista $n", "", "", "$n.mp3", "audio/mpeg",
        duration = 180_000)

    private fun show(
        entries: List<TravelEntry>,
        fontScale: Float = 1f,
        select: (TravelSelection) -> Unit = {},
        play: (Int?) -> Unit = {}
    ) {
        val snapshot = TravelSnapshot(emptyList(), TravelPlan(entries, emptyList()), "", true, null, null, false)
        compose.setContent {
            MaterialTheme(colorScheme = skinColors(Skin.AMOLED)) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    TravelContent(snapshot, TravelSelection(TravelKind.QUEUE), false, select, play) {}
                }
            }
        }
    }

    @Test fun readyQueueScrollsToLastTrackWithoutPaging() {
        val plays = mutableListOf<Int?>()
        show(List(79) { TravelEntry(track(it + 1), TravelStatus.READY) }, play = { plays.add(it) })
        compose.onNodeWithText("Tudo pronto").assertIsDisplayed()
        compose.onNodeWithText("79 faixas offline").assertIsDisplayed()
        compose.onNodeWithText("3 h 57 min").assertIsDisplayed()
        compose.onNodeWithText("Tocar offline").performClick()
        compose.onNodeWithText("Artista 1").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(80)
        compose.onNodeWithText("Faixa 79").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(null, 78), plays) }
    }

    @Test fun partialQueueShowsReasonsAndOnlyReadyTracksPlay() {
        show(listOf(
            TravelEntry(track(1), TravelStatus.READY),
            TravelEntry(track(2), TravelStatus.MISSING),
            TravelEntry(track(3), TravelStatus.PENDING),
            TravelEntry(null, TravelStatus.UNAVAILABLE)
        ), fontScale = 1.5f)
        compose.onNodeWithText("1 de 4 offline").assertIsDisplayed()
        compose.onNodeWithText("Tocar faixas prontas").assertHasClickAction()
        compose.onNodeWithText("Faixa 1").assertHasClickAction()
        val list = compose.onNode(hasScrollToNodeAction())
        for (reason in listOf("Falta baixar", "Na fila de downloads", "Indisponível")) {
            list.performScrollToNode(hasText(reason))
            compose.onNodeWithText(reason).assertIsDisplayed().assertHasNoClickAction()
        }
    }

    @Test fun emptyQueueStillOffersFavorites() {
        var selection: TravelSelection? = null
        show(emptyList(), select = { selection = it })
        compose.onNodeWithText("Sem faixas").assertIsDisplayed()
        compose.onNodeWithText("Tocar offline").assertDoesNotExist()
        compose.onNodeWithText("Fila atual").performClick()
        compose.onNodeWithText("Favoritas").performClick()
        compose.runOnIdle { assertEquals(TravelSelection(TravelKind.FAVORITES), selection) }
    }
}
