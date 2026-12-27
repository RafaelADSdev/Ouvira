package app.ouvira

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], qualifiers="w360dp-h800dp")
class UiTest {
    @get:Rule(order=0) val serviceRule=object:org.junit.rules.ExternalResource(){
        private lateinit var service:org.robolectric.android.controller.ServiceController<MusicService>
        override fun before(){
            val app=ApplicationProvider.getApplicationContext<Ouvira>()
            runBlocking(Dispatchers.IO) { app.db.clearAllTables() }
            service=org.robolectric.Robolectric.buildService(MusicService::class.java).create()
            val name=android.content.ComponentName(app,MusicService::class.java)
            val intent=android.content.Intent("androidx.media3.session.MediaLibraryService").setComponent(name)
            org.robolectric.Shadows.shadowOf(app).setComponentNameAndServiceForBindService(name,service.get().onBind(intent))
        }
        override fun after(){
            service.destroy()
            val app=ApplicationProvider.getApplicationContext<Ouvira>()
            app.scope.cancel()
            app.db.close()
        }
    }
    @get:Rule(order=1) val compose=createAndroidComposeRule<MainActivity>()

    @Test fun welcomeToDrive(){
        compose.onNodeWithText("Escolher pasta do celular").assertIsDisplayed()
        compose.onNodeWithText("Usar Google Drive").performClick()
        compose.onNodeWithText("Sincronizar uma pasta").assertIsDisplayed()
        compose.onNodeWithText("Escolher arquivos").assertIsDisplayed()
    }
    @Test fun settings(){
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Configurações").performClick()
        compose.onNodeWithText("Android Auto").assertIsDisplayed().performClick()
        compose.onNodeWithText("Início").assertExists()
    }
    @Test fun playerAndQueueLayout(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        runBlocking(Dispatchers.IO) {
            vm.dao.save(Song("track","folder","Farol","Maré","Céu","Praia","teste.flac","audio/flac",duration=222000,local="content://test/track"))
        }
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodesWithText("Farol").fetchSemanticsNodes().isNotEmpty()
        }
        // Simulate a paused track. This exercises Compose, not a codec or a device.
        compose.runOnIdle { vm.current="track";vm.queue=listOf("track") }
        compose.onNodeWithContentDescription("Reproduzir").assertIsDisplayed()
        compose.onAllNodesWithText("Farol").onLast().performClick()
        compose.onNodeWithText("Tocando agora").assertIsDisplayed()
        compose.onNodeWithText("Fila").performClick()
        compose.onNodeWithText("Fila de reprodução").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remover da fila").assertExists()
    }

    @Test fun catalog(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val app=vm.app
        runBlocking(Dispatchers.IO) {
            val row=Song("a","doc","Em órbita","Nilo","Álbum","Pasta","a.mp3","audio/mpeg",local="content://test/a")
            app.dao.save(row); app.dao.like(row.id); app.dao.merge(row.copy(folder="Pasta nova"))
            Assert.assertTrue(app.dao.find(row.id)!!.favorite)
            app.dao.edit("Viagem"){ listOf("a","a") }
            Assert.assertEquals(listOf("a"),app.dao.mix("Viagem")!!.ids)
        }
        try {
            compose.waitUntil(10000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
                compose.onAllNodesWithText("Em órbita").fetchSemanticsNodes().isNotEmpty()
            }
        } catch(error:Throwable) {
            println("rows="+vm.songs.value.size+" content="+vm.content.value.songs.size)
            println("db="+runBlocking(Dispatchers.IO) { vm.dao.catalog().map { it.title } })
            println(compose.onRoot().printToString())
            throw error
        }
        compose.onNodeWithText("Em órbita").assertIsDisplayed()
        compose.onNodeWithContentDescription("Buscar músicas").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("orbita")
        compose.onNodeWithText("Em órbita").assertIsDisplayed()
    }
}
