package app.ouvira.songactions

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.ouvira.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private object SongActionsRemote : InputModeManager {
    override val inputMode = InputMode.Keyboard
    override fun requestInputMode(inputMode: InputMode) = inputMode == InputMode.Keyboard
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w320dp-h640dp", application = Application::class)
class SongActionsSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun song(
        title: String = "Chuva sobre a cidade",
        artist: String = "Marina Silva",
        album: String = "Noite Clara",
        duration: Long = 195_000L,
        art: String = "",
        favorite: Boolean = false,
        local: String = "content://local/1",
        remote: String = "",
        managed: Boolean = false,
    ) = Song(
        id = "track-1",
        source = "pasta",
        title = title,
        artist = artist,
        album = album,
        folder = "Pasta",
        fileName = "track.mp3",
        mime = "audio/mpeg",
        duration = duration,
        art = art,
        local = local,
        remote = remote,
        favorite = favorite,
        managed = managed,
    )

    @Test fun modelPrioritizesQuickActionsAndSeparatesRemovals() {
        val model = buildSongActions(
            song = song(favorite = true, art = "/tmp/cover.jpg", remote = "drive-1", local = "", managed = false),
            isCurrent = true,
            canEditCover = true,
            playlistName = "Viagem",
        )
        assertEquals(
            listOf("Tocar a seguir", "Adicionar à playlist", "Remover das favoritas", "Rádio da faixa"),
            model.quickActions.map { it.label },
        )
        assertEquals(
            listOf("Adicionar ao fim da fila", "Letra sincronizada", "Temporizador"),
            model.sections[0].items.map { it.label },
        )
        assertEquals(
            listOf("Editar informações", "Trocar capa", "Baixar no celular"),
            model.sections[1].items.map { it.label },
        )
        assertEquals(listOf("Remover de Viagem"), model.removals?.items?.map { it.label })
        assertTrue(model.removals!!.destructive)
    }

    @Test fun modelRespectsProtectedProfileAndHidesEmptyRemovals() {
        val model = buildSongActions(
            song = song(local = "content://local/1", remote = "", managed = false),
            isCurrent = false,
            canEditCover = false,
            playlistName = null,
        )
        assertEquals(listOf("Favoritar"), listOf(model.quickActions[2].label))
        assertEquals(listOf("Adicionar ao fim da fila"), model.sections[0].items.map { it.label })
        assertEquals(listOf("Editar informações"), model.sections[1].items.map { it.label })
        assertNull(model.removals)
    }

    @Test fun modelShowsRemoveDownloadOnlyForManagedOfflineSong() {
        val managedOffline = buildSongActions(
            song = song(local = "file:///dl.mp3", remote = "drive-1", managed = true),
            isCurrent = false,
            canEditCover = true,
            playlistName = null,
        )
        assertEquals(listOf("Remover download"), managedOffline.removals?.items?.map { it.label })

        val unmanagedOffline = buildSongActions(
            song = song(local = "file:///dl.mp3", remote = "drive-1", managed = false),
            isCurrent = false,
            canEditCover = true,
            playlistName = null,
        )
        assertNull(unmanagedOffline.removals)
    }

    @Test fun subtitleAndSourceLabelFormatCleanly() {
        assertEquals("Marina Silva • Noite Clara • 3:15", songMenuSubtitle(song()))
        assertEquals("Marina Silva", songMenuSubtitle(song(album = "Marina Silva", duration = 0L)))
        assertEquals("Drive • Offline", songSourceLabel(song(remote = "d1", local = "file:///1")))
        assertEquals("Drive", songSourceLabel(song(remote = "d1", local = "")))
        assertEquals("Celular", songSourceLabel(song(remote = "", local = "content://1")))
        assertNull(songSourceLabel(song(remote = "", local = "")))
    }

    @Test fun compact320dpLargeFontKeepsAllActionsReachableAndAccessible() {
        val clicked = mutableListOf<SongActionId>()
        val track = song(remote = "drive-1", local = "file:///dl.mp3", managed = true)
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.8f)) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SongActionsSheet(
                            song = track,
                            isCurrent = true,
                            canEditCover = true,
                            playlistName = "Estrada",
                            onAction = { clicked += it },
                        )
                    }
                }
            }
        }

        val headings = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        assertTrue(headings.fetchSemanticsNodes().size >= 4)

        val expectedLabels = listOf(
            "Tocar a seguir",
            "Adicionar à playlist",
            "Favoritar",
            "Rádio da faixa",
            "Adicionar ao fim da fila",
            "Letra sincronizada",
            "Temporizador",
            "Editar informações",
            "Escolher capa",
            "Remover de Estrada",
            "Remover download",
        )
        for (label in expectedLabels) {
            val node = compose.onNode(hasText(label) and hasClickAction())
            node.performScrollTo()
            node.assertIsDisplayed()
            node.assertHeightIsAtLeast(48.dp)
            node.performClick()
        }

        compose.runOnIdle {
            assertEquals(
                listOf(
                    SongActionId.PLAY_NEXT,
                    SongActionId.ADD_TO_PLAYLIST,
                    SongActionId.TOGGLE_FAVORITE,
                    SongActionId.TRACK_RADIO,
                    SongActionId.ADD_TO_QUEUE_END,
                    SongActionId.LYRICS,
                    SongActionId.TIMER,
                    SongActionId.EDIT_INFO,
                    SongActionId.COVER,
                    SongActionId.REMOVE_FROM_PLAYLIST,
                    SongActionId.REMOVE_DOWNLOAD,
                ),
                clicked,
            )
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television")
    fun tvRemoteNavigatesAndTriggersQuickAndGroupedActions() {
        val clicked = mutableListOf<SongActionId>()
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides SongActionsRemote) {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SongActionsSheet(
                            song = song(),
                            isCurrent = false,
                            canEditCover = true,
                            playlistName = null,
                            onAction = { clicked += it },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val playNext = compose.onNode(hasText("Tocar a seguir") and hasClickAction())
        playNext.requestFocus()
        compose.waitForIdle()
        playNext.assertIsFocused()
        compose.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals(listOf(SongActionId.PLAY_NEXT), clicked) }
    }
}
