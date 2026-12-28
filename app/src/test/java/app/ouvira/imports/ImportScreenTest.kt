package app.ouvira

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp", application = Application::class)
class ImportScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun importsThroughDocumentPickerAndSavesReviewedOccurrence() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val a = fakeSong("a", "Primeira")
        val live = fakeSong("live", "Gravação ao vivo")
        val json = """{"playlists":[{"name":"Seleção de viagem","items":[
            {"track":{"trackName":"Primeira","artistName":"Ana"}},
            {"track":{"trackName":"Pendente","artistName":"Bruno"}},
            {"track":{"trackName":"Primeira","artistName":"Ana"}}
        ]}]}"""
        val played = mutableListOf<List<String>>()
        showWithFile(app, json, LibraryIndex(listOf(a, live))) { songs -> played.add(songs.map { it.id }) }
        awaitEnabled("Escolher arquivo")
        compose.onNodeWithText("Escolher arquivo").performClick()
        awaitEnabled("2. Pendente")
        compose.onNodeWithText("1. Primeira").assertExists()
        compose.onNodeWithText("3. Primeira").assertExists()
        compose.onNodeWithText("2. Pendente").performClick()
        compose.onNodeWithText("Buscar na biblioteca").performTextInput("Gravação ao vivo")
        awaitText("Gravação ao vivo")
        compose.waitUntil(10_000) { tick(); compose.onAllNodesWithText("Associar").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("Associar").performClick()
        awaitEnabled("Salvar playlist")
        compose.onNodeWithText("Salvar playlist").performClick()
        awaitEnabled("Tocar faixas encontradas")
        compose.onNodeWithText("Tocar faixas encontradas").performClick()
        compose.runOnIdle { assertEquals(listOf(listOf(a.id, live.id, a.id)), played) }
        val stored = ImportLibraryStore(app).load("local").single()
        assertEquals(listOf("Primeira", "Pendente", "Primeira"), stored.entries.map { it.track.title })
        assertEquals(live.id, stored.entries[1].choice?.songId)
    }

    @Test fun fileComparisonDoesNotChangeTheDestinationUntilConfirmed() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = ImportLibraryStore(app)
        val saved = ImportList("Destino", listOf(ImportTrack("A"), ImportTrack("B"))).draft()
        store.add("local", saved)
        val json = """{"name":"Arquivo atualizado","tracks":[{"name":"B"},{"name":"C"}]}"""
        showWithFile(app, json, LibraryIndex(emptyList()))

        awaitEnabled("Escolher arquivo")
        compose.onNodeWithText("Escolher arquivo").performClick()
        awaitEnabled("Comparar com playlist salva")
        compose.onNodeWithText("Comparar com playlist salva").performClick()
        awaitText("Escolher playlist de destino")
        compose.onNodeWithText("Destino").performClick()
        awaitEnabled("Atualizar playlist salva")
        compose.onNodeWithText("Salvar arquivo como cópia separada").assertExists()
        compose.onNodeWithText("Inclusões (1)").assertExists()
        compose.onNodeWithText("Remoções (1)").assertExists()
        compose.onNodeWithText("Atualizar playlist salva").performClick()
        awaitText("Confirmar atualização")
        assertEquals(listOf(saved), store.load("local"))
        compose.onNodeWithText("Cancelar").performClick()
        assertEquals(listOf(saved), store.load("local"))
        compose.onNodeWithText("Atualizar playlist salva").performClick()
        compose.onNodeWithText("Confirmar atualização").performClick()
        awaitText("Playlist atualizada neste perfil.")

        val result = store.load("local").single()
        assertEquals(saved.id, result.id)
        assertEquals(listOf("B", "C"), result.entries.map { it.track.title })
    }

    private fun showWithFile(app: Application, json: String, library: LibraryIndex, onPlay: (List<Song>) -> Unit = {}) {
        val file = app.cacheDir.resolve("fixture-playlist.json").apply { writeText(json) }
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/json"
            override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(file.name)) }
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
            override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val authority = "app.ouvira.test.imports"
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                check(contract is ActivityResultContracts.OpenDocument)
                dispatchResult(requestCode, Uri.parse("content://$authority/playlist"))
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                MaterialTheme {
                    ImportFileWorkflow(app, library, emptyList(), null, onBack = {}, canStream = { false },
                        onPlay = onPlay, onDownload = {}, onTransfers = {})
                }
            }
        }
    }

    @Test fun directLinkOpensTheZeroBasedOccurrenceOnlyOnce() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val saved = ImportList("Viagem", listOf(ImportTrack("A"), ImportTrack("B"), ImportTrack("A"))).draft()
        ImportLibraryStore(app).add("local", saved)
        val library = LibraryIndex(emptyList())
        compose.setContent {
            MaterialTheme {
                ImportFileWorkflow(app, library, emptyList(), null, onBack = {}, canStream = { false },
                    onPlay = {}, onDownload = {}, onTransfers = {}, initialListId = saved.id, initialPosition = 2)
            }
        }

        awaitText("Buscar na biblioteca")
        compose.onNodeWithText("3. A").assertExists()
        compose.onNodeWithContentDescription("Voltar").performClick()
        awaitText("Playlist importada")
        compose.onNodeWithText("Buscar na biblioteca").assertDoesNotExist()
        compose.onNodeWithContentDescription("Voltar").performClick()
        awaitText("Importar playlists")
        compose.onNodeWithText("Viagem").assertExists()
        compose.onNodeWithText("Associar faixa").assertDoesNotExist()
    }

    private fun awaitText(text: String) = compose.waitUntil(10_000) {
        tick()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun awaitEnabled(text: String) = compose.waitUntil(10_000) {
        tick()
        compose.onAllNodes(hasText(text) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun tick() = shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)

    private fun fakeSong(id: String, name: String) = Song(id, "fictional", name, "Ana", "Ar", "Pasta", "$name.mp3",
        "audio/mpeg", local = "content://local/$id")
}
