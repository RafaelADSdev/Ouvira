package app.ouvira

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class StorageScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val sources = listOf(
        StorageSource("manual:media", Source("manual", "Arquivos escolhidos"),
            "Aparelho", "Permissões salvas", 81, false),
        StorageSource(deviceMusic.id, deviceMusic, "Celular", "Detecção automática ativa", 1, true),
        StorageSource("folder", Source("folder", "Acervo"), "Aparelho",
            "Selecione novamente a pasta", 3, false, needsAttention = true)
    )
    private val snapshot = StorageSnapshot(
        StorageDestination("local", "Músicas", 1024 * STORAGE_MIB), sources,
        queue = listOf("local", "remote"), favorites = emptyList(),
        tracks = listOf(StorageTrack("local", StorageTrackState.LOCAL, 10 * STORAGE_MIB),
            StorageTrack("remote", StorageTrackState.DOWNLOAD, 8 * STORAGE_MIB)).associateBy { it.id },
        songs = emptyMap(), pendingSizes = emptyList()
    )
    private val events = mutableListOf<String>()

    private fun render(scale: Float = 1f, skin: Skin = Skin.AMOLED) {
        compose.setContent {
            var choice by remember { mutableStateOf(StorageSelection.BOTH) }
            var reserve by remember { mutableLongStateOf(512 * STORAGE_MIB) }
            CompositionLocalProvider(LocalPlayerInset provides 76.dp,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                MaterialTheme(colorScheme = skinColors(skin)) {
                    Surface(Modifier.fillMaxSize()) {
                        StorageLayout(onBack = {}, sources = { focus ->
                            StorageSourcesSection(
                                sources, loading = false, failed = false, onRetry = {},
                                linkedDrive = true, scanning = "", modifier = focus,
                                onFolder = { events.add("folder") }, onFiles = { events.add("files") },
                                onMusicAccess = {}, onConnectDrive = { events.add("connect") },
                                onBrowseDrive = { events.add("browse") }, onRefresh = { events.add(it.id) }
                            )
                        }, offline = {
                            StorageOfflineSection(snapshot, failed = false, loading = false,
                                selection = choice, reserve = reserve,
                                onSelection = { choice = it }, onReserve = { reserve = it },
                                onChooseDestination = { events.add("destination") },
                                onRefresh = {}, onReview = { events.add("review") })
                        })
                    }
                }
            }
        }
    }

    @Test fun sourceActionsAndDriveMenuAreIndependent() {
        render()
        compose.onNodeWithText("Fontes").assertIsSelected()
        compose.onNodeWithText("Permissões salvas").assertDoesNotExist()
        compose.onNodeWithText("Aparelho · 81 faixas").assertIsDisplayed()
        compose.onNodeWithText("Celular · 1 faixa").assertIsDisplayed()
        savePreview("fontes")
        compose.onNodeWithText("Escolher pasta").performClick()
        compose.onNodeWithText("Escolher arquivos").performClick()
        compose.onNodeWithText("Google Drive").performClick()
        compose.onNodeWithContentDescription("Opções do Google Drive").performClick()
        compose.onNodeWithText("Reconectar Google Drive").performClick()
        compose.onNodeWithText("Music").performScrollTo().performClick()
        compose.onNodeWithText("Atualizar pasta").performScrollTo().performClick()
        compose.onNodeWithText("Ouvir offline").performClick()
        compose.onNodeWithText("Fontes").performClick()
        compose.onNodeWithText("Detecção automática ativa").performScrollTo().assertIsDisplayed()
        assertEquals(listOf("folder", "files", "browse", "connect", deviceMusic.id), events)
    }

    @Test @Config(qualifiers = "w320dp-h640dp")
    fun lastSourceRemainsAbovePlayerAtLargeFontSize() {
        render(scale = 1.5f, skin = Skin.LIGHT)
        compose.onNodeWithText("Selecione novamente a pasta").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Acervo").performScrollTo().performClick()
        val action = compose.onNodeWithText("Autorizar pasta novamente").performScrollTo().assertIsDisplayed()
        val bottom = action.fetchSemanticsNode().boundsInRoot.bottom
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(bottom <= root.bottom - with(compose.density) { 76.dp.toPx() } + 1f)
        action.performClick()
        assertEquals(listOf("folder"), events)
    }

    @Test fun selectionAndReserveControlReviewAvailability() {
        render()
        compose.onNodeWithText("Ouvir offline").performClick()
        compose.onNodeWithText("Escolher pasta").assertDoesNotExist()
        compose.onNodeWithText("No aparelho · 1 de 2").assertIsDisplayed()
        savePreview("offline")
        compose.onNodeWithText("Favoritas").performClick()
        compose.onNodeWithText("Você ainda não tem favoritas.").assertIsDisplayed()
        compose.onNodeWithText("Revisar cópias", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Fila").performClick()
        compose.onNodeWithText("Reserva de espaço").performScrollTo().performClick()
        compose.onNodeWithText("1 GiB").performScrollTo().performClick()
        compose.onNodeWithText("Sem espaço para copiar · 1").assertExists()
        compose.onNodeWithText("Revisar cópias", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Reserva de espaço").performScrollTo().performClick()
        compose.onNodeWithText("Sem reserva").performScrollTo().performClick()
        compose.onNodeWithText("Revisar cópias", substring = true).performScrollTo().performClick()
        assertEquals(listOf("review"), events)
    }

    @Test @Config(qualifiers = "w900dp-h600dp-land")
    fun wideLayoutKeepsBothPanesVisible() {
        render(skin = Skin.LIGHT)
        compose.onNodeWithText("Escolher pasta").assertIsDisplayed()
        compose.onNodeWithText("Cópias offline").assertIsDisplayed()
        compose.onNodeWithText("Ouvir offline").assertDoesNotExist()
    }

    private fun savePreview(name: String) {
        val bitmap = compose.runOnIdle {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        val file = File("build/reports/storage/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
