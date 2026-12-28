package app.ouvira

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class DjStoreAndUiTest {
    @get:Rule(order = 0)
    val serviceRule = object : org.junit.rules.ExternalResource() {
        private lateinit var service: org.robolectric.android.controller.ServiceController<MusicService>
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Ouvira>()
            runBlocking(Dispatchers.IO) { app.db.clearAllTables() }
            app.getSharedPreferences(PROFILES_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            app.getSharedPreferences(DJ_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
            service = org.robolectric.Robolectric.buildService(MusicService::class.java).create()
            val name = android.content.ComponentName(app, MusicService::class.java)
            val intent = android.content.Intent("androidx.media3.session.MediaLibraryService").setComponent(name)
            shadowOf(app).setComponentNameAndServiceForBindService(name, service.get().onBind(intent))
        }

        override fun after() {
            service.destroy()
            val app = ApplicationProvider.getApplicationContext<Ouvira>()
            app.scope.cancel()
            app.db.close()
        }
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun seedFakeLibrary() {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        runBlocking(Dispatchers.IO) {
            app.dao.save(
                Song(
                    id = "d1",
                    source = "local:demo",
                    title = "Sol da Tarde",
                    artist = "Lia Costa",
                    album = "Verão",
                    folder = "MPB",
                    fileName = "d1.mp3",
                    mime = "audio/mpeg",
                    duration = 210_000L,
                    local = "content://local/d1",
                    lyrics = "content://local/d1.lrc",
                    favorite = true,
                    count = 9,
                    played = now - 20 * day
                )
            )
            app.dao.save(
                Song(
                    id = "d2",
                    source = "drive:demo",
                    title = "Nuvem Alta",
                    artist = "Lia Costa",
                    album = "Verão",
                    folder = "MPB",
                    fileName = "d2.mp3",
                    mime = "audio/mpeg",
                    duration = 195_000L,
                    remote = "drive-d2",
                    favorite = true,
                    count = 14,
                    played = now - 15 * day
                )
            )
            app.dao.save(
                Song(
                    id = "d3",
                    source = "local:demo",
                    title = "Bruma Azul",
                    artist = "Caio Neri",
                    album = "Vértice",
                    folder = "Jazz",
                    fileName = "d3.mp3",
                    mime = "audio/mpeg",
                    duration = 240_000L,
                    local = "content://local/d3",
                    count = 4,
                    played = now - 12 * day
                )
            )
            app.dao.record(
                listOf(
                    Listening("d1", java.time.LocalDate.now().toEpochDay(), java.time.LocalTime.now().hour, 300_000L)
                )
            )
        }
    }

    @Test
    fun storeIsolatesOffsetsMemoryAndOfflineFilterByProfile() {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        assertEquals("local", activeProfileId(app))

        assertEquals(750L, saveLyricOffset(app, "track:1", 750L))
        assertEquals(750L, lyricOffset(app, "track:1"))

        val profilePrefs = app.getSharedPreferences(PROFILES_PREFS_NAME, Context.MODE_PRIVATE)
        profilePrefs.edit().putString(PROFILES_ACTIVE_KEY, "perfil:familia").commit()
        assertEquals("perfil:familia", activeProfileId(app))
        assertEquals(0L, lyricOffset(app, "track:1"))

        assertEquals(-500L, saveLyricOffset(app, "track:1", -500L))
        assertEquals(-500L, lyricOffset(app, "track:1"))
        assertEquals(750L, lyricOffset(app, "track:1", profileId = "local"))

        val shifted = applyLyricOffset(app, "track:1", parseLyrics("[00:05.00]Verso"))
        assertEquals(5_500L, shifted.single().time)

        // Salvar 0 remove o registro
        assertEquals(0L, saveLyricOffset(app, "track:1", 0L))
        assertTrue(DjStore(app).lyricOffsets("perfil:familia").isEmpty())

        // Memória do aleatório e filtro offline isolados por perfil
        val store = DjStore(app)
        store.recordShuffleMemory("local", listOf("d1", "d2"))
        store.recordShuffleMemory("perfil:familia", listOf("d3"))
        assertEquals(listOf("d1", "d2"), store.shuffleMemory("local"))
        assertEquals(listOf("d3"), store.shuffleMemory("perfil:familia"))

        store.setOfflineOnly("local", true)
        assertTrue(DjStore(app).offlineOnly("local"))
        assertFalse(DjStore(app).offlineOnly("perfil:familia"))
    }

    @Test
    fun djScreenSwitchesModesFiltersOfflineAndPersistsLyricsOffset() {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        val vm = ViewModelProvider(
            compose.activity,
            ViewModelProvider.AndroidViewModelFactory(app)
        )[LibraryModel::class.java]
        var backed = false

        compose.setContent {
            MaterialTheme {
                DjScreen(vm = vm, onBack = { backed = true })
            }
        }

        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Sol da Tarde").fetchSemanticsNodes().isNotEmpty()
        }

        // Perfil padrão visível, Mix do momento ativo e nuvem visível enquanto online
        compose.onNodeWithText("Perfil: Principal").assertIsDisplayed()
        compose.onNodeWithText("Tocar agora").assertIsDisplayed()
        compose.onNodeWithText("Nuvem Alta").assertExists()

        // Filtro só offline oculta faixa apenas na nuvem (Nuvem Alta)
        compose.onNodeWithText("Só offline").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Nuvem Alta").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(DjStore(app).offlineOnly("local"))
        compose.onNodeWithText("Sol da Tarde").assertExists()

        // Tocar agora grava memória no perfil ativo
        compose.onNodeWithText("Tocar agora").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            DjStore(app).shuffleMemory("local").isNotEmpty()
        }

        // Redescobertas
        compose.onNodeWithText("Redescobertas").performClick()
        compose.onNodeWithText("Favorita que não toca há 20 dias").assertExists()

        // Rádio por álbum
        compose.onNodeWithText("Rádio").performClick()
        compose.onNodeWithText("Álbuns").performClick()
        compose.onNodeWithText("Vértice · Caio Neri").performClick()
        compose.onNodeWithText("Rádio · Vértice").assertExists()
        compose.onNodeWithText("Do álbum Vértice").assertExists()

        // Aleatório inteligente
        compose.onNodeWithText("Aleatório").performClick()
        compose.onNodeWithText("Aleatório inteligente").assertExists()

        // Ajuste persistido de letras
        compose.onNodeWithText("Letras").performClick()
        compose.onNodeWithContentDescription("Adiantar letra de Sol da Tarde").performClick()
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            lyricOffset(app, "d1") == LYRICS_OFFSET_STEP_MS
        }
        compose.onNodeWithContentDescription("Offset de Sol da Tarde")
            .assert(hasAnyDescendant(hasText("+0,25 s")))
        val readoutBounds = compose.onNodeWithContentDescription("Offset de Sol da Tarde").fetchSemanticsNode().boundsInRoot
        assertTrue("Offset readout should have comfortable width on 360dp", readoutBounds.width >= 60f)

        // Voltar
        compose.onNodeWithContentDescription("Voltar").performClick()
        assertTrue(backed)
    }
}
