package app.ouvira

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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

    @Test @Config(qualifiers="w320dp-h640dp")
    fun onlinePartyWithoutLinkOffersSyncAndLocalPartyOnNarrowScreen() {
        val vm = androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        compose.runOnIdle { vm.go("onlineParty") }
        val sync = "Ir para Sincronização"
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(sync).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(sync).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            Assert.assertEquals("sync", vm.stack.last())
            vm.back()
        }
        val local = "Abrir Festa local"
        val screen = compose.onNode(hasScrollAction())
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(sync).fetchSemanticsNodes().isNotEmpty()
        }
        screen.performScrollToNode(hasText(local))
        compose.onNodeWithText(local).assertIsDisplayed().performClick()
        compose.runOnIdle { Assert.assertEquals("party", vm.stack.last()) }
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun televisionStartsWithoutTouchAndOpensSessions(){
        compose.onNodeWithText("Adicione músicas a esta TV").assertIsDisplayed()
        compose.onNodeWithText("Sessões").performClick()
        compose.onNodeWithText("Salvar fila atual").assertIsDisplayed()
    }

    private fun awaitSmartLists() {
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Criar playlist dinâmica").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun djSmartListsEditorOpensOnPhone() {
        compose.onNodeWithContentDescription("Ouvira DJ").performClick()
        compose.onNodeWithContentDescription("Playlists por regras").performClick()
        awaitSmartLists()
        compose.onNodeWithText("Criar playlist dinâmica").performClick()
        compose.onNodeWithText("Nome da playlist").performTextInput("Caminhada")
        compose.onNodeWithText("Caminhada").assertIsDisplayed()
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun djSmartListsOnTv() {
        compose.onNodeWithText("Perfis").performClick()
        compose.onNodeWithText("Playlists por regras").performScrollTo().performClick()
        awaitSmartLists()
        compose.onNodeWithText("Criar playlist dinâmica").assertIsDisplayed().assertIsFocused()
    }

    @Test fun libraryCenterEditsAndRestoresTags() {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val row=Song("tags","manual","Chuva","Lia","Dia","Teste","chuva.mp3","audio/mpeg")
        runBlocking(Dispatchers.IO) { app.dao.save(row) }
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Gerenciar biblioteca").performScrollTo().performClick()
        fun awaitText(text:String)=compose.waitUntil(15000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        awaitText("Só editadas")
        val search = compose.onNodeWithContentDescription("Buscar música, artista ou álbum")
        search.performTextInput("sem resultado")
        awaitText("Nenhuma faixa encontrada.")
        compose.onNodeWithContentDescription("Limpar busca").performClick()
        awaitText("Chuva")
        compose.onNodeWithText("Chuva").performScrollTo().performClick()
        awaitText("Salvar alterações")
        compose.onNodeWithText("Título").performTextReplacement("Chuva azul")
        compose.onNodeWithText("Salvar alterações").performScrollTo().performClick()
        awaitText("Restaurar informações originais")
        Assert.assertEquals("Chuva azul",runBlocking(Dispatchers.IO){app.dao.find(row.id)!!.title})
        compose.onNodeWithText("Restaurar informações originais").performScrollTo().performClick()
        compose.onNodeWithText("Restaurar").performClick()
        awaitText("Chuva")
        Assert.assertEquals(row,runBlocking(Dispatchers.IO){app.dao.find(row.id)})
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun televisionOpensLibraryCenter() {
        compose.onNodeWithText("Perfis").performClick()
        compose.onNodeWithText("Gerenciar biblioteca").performScrollTo().performClick()
        compose.onNodeWithText("Backup e restauração").assertIsDisplayed()
        compose.onNodeWithText("Revisar duplicatas").assertIsDisplayed()
    }

    @Test fun playlistAddsMultipleSongsAcrossSearches() {
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val first=Song("first","manual","Órbita","Lia","Dia","Teste","orbita.mp3","audio/mpeg")
        val second=first.copy(id="second",title="Chuva",fileName="chuva.mp3")
        val playlist="Caminhada"
        runBlocking(Dispatchers.IO) {
            vm.dao.save(first)
            vm.dao.save(second)
            vm.dao.save(Mix(playlist))
        }
        compose.runOnIdle {
            vm.tab=Section.LISTS
            vm.source=0
            vm.selection=playlist
        }
        fun awaitText(text:String)=compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        awaitText("Nenhuma música nesta coleção")
        compose.onNodeWithContentDescription("Adicionar músicas").performClick()
        val search=compose.onNode(hasSetTextAction())
        search.performTextInput("orbita")
        compose.onNodeWithText("Órbita").performClick()
        search.performTextReplacement("chuva")
        compose.onNodeWithText("Chuva").performClick()
        compose.onNodeWithText("Adicionar (2)").performClick()

        awaitText("Órbita")
        compose.onNodeWithText("Chuva").assertIsDisplayed()
        Assert.assertEquals(listOf(first.id,second.id),runBlocking(Dispatchers.IO) { vm.dao.mix(playlist)?.ids })
        compose.onNodeWithContentDescription("Adicionar músicas").performClick()
        compose.onNodeWithText("Todas as músicas já estão nesta playlist.").assertIsDisplayed()
    }

    @Test fun downloadCenterOpensTravelAndImport(){
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Downloads").performScrollTo().performClick()
        compose.onNodeWithText("Link da música ou playlist").assertIsDisplayed()
        compose.onNodeWithText("Modo Viagem 2.0").assertDoesNotExist()
        compose.onNodeWithText("Baixados").performClick()
        compose.onNodeWithText("No aparelho").assertIsDisplayed()
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Modo Viagem 2.0").performScrollTo().performClick()
        compose.onNodeWithText("Modo Viagem").assertIsDisplayed()
    }

    @Test fun sharedAudioNeedsConfirmationAndItsOwnFolder(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val intent=android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type="text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT,"Anotação privada\nhttps://files.example.invalid/Sample.flac")
        }
        compose.runOnIdle { vm.acceptSharedLink(intent) }
        compose.onNodeWithText("Baixar música").assertIsDisplayed()
        compose.onNodeWithText("Sample").assertExists()
        compose.onNodeWithText("Original").assertExists()
        compose.onNodeWithText("Escolher pasta").assertIsDisplayed()
        compose.onNodeWithText("Cancelar").performClick()
        compose.runOnIdle { Assert.assertNull(vm.linkDraft) }
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun downloadLinkCanBePastedFromClipboardAndReviewed(){
        val vm = androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val url = "https://example.invalid/Audio-autorizado.flac"
        compose.runOnIdle {
            val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Link", "Nota pessoal $url"))
            vm.go("downloads")
        }
        compose.onNodeWithText("Colar link").performClick()
        compose.onNodeWithText("Continuar").performClick()
        compose.onNodeWithText("Baixar música").assertIsDisplayed()
        compose.onNodeWithText("Audio-autorizado").assertExists()
        compose.onNodeWithText("Escolher pasta").assertIsDisplayed()
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun sharedDownloadPageWaitsForReviewAndAllowsBatchSelectionWithoutEnqueueing(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val page=java.net.URI("https://studio.example.invalid/faixas")
        val intent=android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type="text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT,"Nota privada\n$page")
        }
        compose.runOnIdle { vm.acceptSharedLink(intent) }
        compose.onNodeWithText("Procurar áudios").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Original").assertDoesNotExist()
        compose.runOnIdle {
            Assert.assertEquals(page.toString(),vm.linkDraft)
            Assert.assertNull(vm.pageReview)
            val html="""<a href="a.mp3" download>Primeira</a><a href="/b.flac?signature=x" download>Segunda</a>"""
            AudioPageReview(page,vm.app.downloadAccess()).start(vm) { url,_ ->
                extractPageAudio(url,html.toByteArray(),"text/html")
            }
        }
        compose.waitUntil(10_000){
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            vm.pageReview?.options?.size==2
        }
        compose.onNodeWithText("2/2").assertExists()
        compose.onNodeWithText("Selecionar tudo").performClick()
        compose.onNodeWithText("Escolher pasta").assertIsNotEnabled()
        compose.onNodeWithText("Segunda").performClick()
        compose.onNodeWithText("1/2").assertExists()
        compose.onNodeWithText("Qualidade · Original").assertExists()
        compose.onNodeWithText("Escolher pasta").assertIsEnabled()
        compose.onNodeWithText("Editar link").performClick()
        compose.onNodeWithText("Link da música ou playlist").assertExists()
        compose.runOnIdle {
            Assert.assertNull(vm.pageReview)
            Assert.assertNull(vm.linkDraft)
        }
        runBlocking(Dispatchers.IO){Assert.assertNull(vm.dao.nextPersonal())}
    }

    @Test fun pastedDownloadPageAsksBeforeOpeningAndCanRetryOffline(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val page="https://studio.example.invalid/album"
        val main=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        compose.runOnIdle { vm.go("discover") }
        compose.waitUntil(10_000){
            main.idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Músicas · ",substring=true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Colar link").performClick()
        compose.onNodeWithText("Endereço HTTPS").performTextReplacement("Nota privada $page")
        compose.onNodeWithText("Continuar").performClick()
        compose.waitUntil(10_000){
            main.idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            vm.linkDraft==page
        }
        compose.runOnIdle {
            Assert.assertNull(vm.pageReview)
            val network=checkNotNull(vm.app.getSystemService(android.net.ConnectivityManager::class.java))
            org.robolectric.Shadows.shadowOf(network).clearAllNetworks()
        }
        compose.onNodeWithText("Procurar áudios").performScrollTo().performClick()
        compose.waitUntil(10_000){
            main.idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            vm.pageReview?.error!=null
        }
        compose.onNodeWithText("Tentar novamente").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Baixar").assertDoesNotExist()
        compose.onNodeWithText("Editar link").performClick()
        compose.onNodeWithText("Nota privada",substring=true).assertDoesNotExist()
        runBlocking(Dispatchers.IO){Assert.assertNull(vm.dao.nextPersonal())}
    }

    @Test fun editingALinkDiscardsUnfinishedPageAnalysis(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val page=java.net.URI("https://studio.example.invalid/faixas")
        val started=CompletableDeferred<Unit>()
        val canceled=CompletableDeferred<Unit>()
        compose.runOnIdle {
            vm.linkDraft=page.toString()
            vm.go("downloads")
            AudioPageReview(page,vm.app.downloadAccess()).start(vm) { _,_ ->
                started.complete(Unit)
                try { awaitCancellation() } finally { canceled.complete(Unit) }
            }
        }
        compose.waitUntil(10_000){started.isCompleted}
        compose.onNodeWithText("Editar link").performClick()
        compose.waitUntil(10_000){canceled.isCompleted}
        compose.onNodeWithText("Link da música ou playlist").assertExists()
        compose.runOnIdle { Assert.assertNull(vm.pageReview) }
        runBlocking(Dispatchers.IO){Assert.assertNull(vm.dao.nextPersonal())}
    }

    @Test fun catalogRequiresReviewAndDoesNotOfferUnapprovedDownloads(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        compose.runOnIdle { vm.go("discover") }
        compose.onNodeWithText("Online").performClick()
        compose.onNodeWithText("Spotify").performScrollTo().performClick()
        val connect = compose.onNodeWithText("Conectar Spotify para buscar aqui")
        if (BuildConfig.OUVIRA_SPOTIFY_CLIENT_ID.isNotBlank()) {
            connect.performScrollTo().performClick()
            compose.onNodeWithText("O Spotify abrirá o login no navegador",substring=true).assertIsDisplayed()
            compose.onNodeWithText("Cancelar").performClick()
        } else connect.assertDoesNotExist()
        compose.onNodeWithText("Título ou artista").performTextInput("Exemplo")
        compose.onNodeWithText("Revisar e abrir no Spotify").performScrollTo().performClick()
        compose.onNodeWithText("Revisar busca").assertIsDisplayed()
        compose.onNodeWithText("Baixar").assertDoesNotExist()
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun sharedSpotifyTrackCanBeReviewedWithoutSendingItOrStartingADownload(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val share=android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type="text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT,
                "Mensagem pessoal https://open.spotify.com/intl-pt/track/0123456789012345678901?si=private")
        }
        compose.runOnIdle { vm.acceptSharedLink(share) }
        compose.onNodeWithText("Consultar título no Spotify").assertIsDisplayed()
        compose.onNodeWithText("Mensagem pessoal",substring=true).assertDoesNotExist()
        compose.onNodeWithText("Baixar").assertDoesNotExist()
        compose.onNodeWithText("Fechar").performClick()
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun sharedYoutubeVideoWaitsForReviewWithoutSendingTheNoteOrQueuingAnything(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val share=android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type="text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT,"Nota pessoal https://youtu.be/Exemplo1234?si=private")
        }
        compose.runOnIdle { vm.acceptSharedLink(share) }
        compose.onNodeWithText("Procurar links").assertIsDisplayed()
        compose.onNodeWithText("Nota pessoal",substring=true).assertDoesNotExist()
        compose.onNodeWithText("Baixar").assertDoesNotExist()
        compose.onNodeWithText("Fechar").performClick()
        compose.runOnIdle { Assert.assertNull(vm.linkDraft) }
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun previouslyDownloadedSongOffersCoverRepairWithoutStartingAnotherTransfer(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val page=musicPage("https://youtu.be/Exemplo1234")!!
        val uri="content://test/old-song"
        runBlocking(Dispatchers.IO) {
            vm.dao.savePersonal(youTubeRequest(YouTubeDraft(page),"folder",192).copy(
                state="done",address="",local=uri,bytes=42,checksum=12))
            vm.dao.save(Song("doc:$uri","manual","Canção","Canal","","","teste.mp3","audio/mpeg",
                local=uri,bytes=42,checksum=12))
        }
        compose.runOnIdle { vm.reviewVideo(page,"Canção",vm.app.downloadAccess()) }
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Recuperar capa").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Recuperar capa").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Cancelar").performClick()
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun youtubeVideoOpensTheDownloadReviewWithFolderAndFormat(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        compose.runOnIdle { vm.reviewVideo(musicPage("https://youtu.be/Exemplo1234?si=private")!!,"Mar de vidro",vm.app.downloadAccess()) }
        compose.onNodeWithText("Mar de vidro").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("MP4 720p").performScrollTo().performClick()
        compose.onNodeWithText("não entra na lista de músicas",substring=true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Usar como padrão").assertDoesNotExist()
        compose.onNodeWithText("Original").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Escolher pasta").assertIsDisplayed()
        compose.onNodeWithText("private",substring=true).assertDoesNotExist()
        compose.onNodeWithText("Cancelar").performClick()
        compose.runOnIdle { Assert.assertNull(vm.videoDraft) }
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun channelDownloadPresentsTheActualSiteAndFolderWithoutLeakingLinkParameters(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val offer=publishedDownloads("Baixe https://audio.example/Faixa.mp3?ref=private").single()
        compose.runOnIdle { vm.reviewChannelLink(offer,vm.app.downloadAccess()) }
        compose.onNodeWithText("Link do canal · audio.example").assertIsDisplayed()
        compose.onNodeWithText("ref=private",substring=true).assertDoesNotExist()
        compose.onNodeWithText("Original").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Escolher pasta").assertIsDisplayed()
        compose.onNodeWithText("Cancelar").performClick()
        compose.runOnIdle {
            Assert.assertNull(vm.channelDraft)
            Assert.assertNull(vm.linkDraft)
        }
        runBlocking(Dispatchers.IO) { Assert.assertNull(vm.dao.nextPersonal()) }
    }

    @Test fun youtubeSearchAsksBeforeRequestingAnIndependentGoogleScope(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        compose.runOnIdle { vm.go("discover") }
        compose.onNodeWithText("Online").performClick()
        compose.onNodeWithText("YouTube").performScrollTo().performClick()
        compose.onNodeWithText("Pesquisar sem login").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Usar uma conta do YouTube").performScrollTo().performClick()
        compose.onNodeWithText("acesso de leitura à sua conta do YouTube",substring=true).assertIsDisplayed()
        compose.onNodeWithText("Cancelar").performClick()
        compose.onNodeWithText("Revisar e abrir no YouTube").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("YouTube Music").performScrollTo().performClick()
        compose.onNodeWithText("Usar uma conta do YouTube").assertDoesNotExist()
        compose.onNodeWithText("Revisar e abrir no YouTube Music").performScrollTo().assertIsDisplayed()
    }

    @Test fun localPartyPickerAndRemoteAreReachable(){
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Festa local").performScrollTo().performClick()
        compose.onNodeWithText("Novo convidado").performClick()
        compose.onNodeWithText("Apelido").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Ouvira Connect").performScrollTo().performClick()
        compose.onNodeWithText("Conectar").assertIsNotEnabled()
    }

    @Test fun connectOffersPrivateLibraryAndFriendsWithoutAnAccount() {
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Ouvira Connect").performScrollTo().performClick()
        compose.onNodeWithText("Google Cast").assertIsDisplayed()
        compose.onNodeWithText("Biblioteca do PC").performScrollTo().performClick()
        compose.onNodeWithText("Link ou endereço do computador").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Seleção para amigos").performScrollTo().performClick()
        compose.onNodeWithText("Abrir seleção").assertExists()
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun televisionUsesThePcAndFriendsRoutesWithoutACastSender() {
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Google Cast").assertDoesNotExist()
        compose.onNodeWithText("Seleção para amigos").assertExists()
        compose.onNodeWithText("Biblioteca do PC").performScrollTo().performClick()
        compose.onNodeWithText("Ouça aqui as músicas do seu computador").assertExists()
    }

    @Test fun accountShowsProvidersAndIndependentBackupWithoutStartingAuthorization(){
        org.junit.Assume.assumeTrue(BuildConfig.OUVIRA_SUPABASE_URL.isNotBlank())
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Conta Ouvira").performClick()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Continuar com Google").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Continuar com Google").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Continuar com Microsoft").assertDoesNotExist()
        compose.onNodeWithText("Microsoft · Em breve").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Apple · Em breve").assertIsNotEnabled()
        compose.onNodeWithText("Conectar Google Drive").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Senha").assertDoesNotExist()
        compose.onNodeWithText("Entrar com e-mail e senha").performScrollTo().performClick()
        compose.onNodeWithText("Senha").performScrollTo().assertIsDisplayed()
    }

    @Test fun noCloudConfigurationKeepsVisitorAndLocalSessions(){
        org.junit.Assume.assumeTrue(BuildConfig.OUVIRA_SUPABASE_URL.isBlank())
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Conta Ouvira").assertIsDisplayed().performClick()
        compose.onNodeWithText("Modo visitante").assertIsDisplayed()
        compose.onNodeWithText("Senha").assertDoesNotExist()
        for (label in listOf("Sincronizar biblioteca", "Organizações e grupos", "Controle pela internet", "Festa online")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Sessões salvas").performScrollTo().performClick()
        compose.onNodeWithText("Sincronizar filas").performClick()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Abrir conta").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Abrir conta").performClick()
        compose.onNodeWithText("Modo visitante").assertIsDisplayed()
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun televisionOffersFamilyAndReplay(){
        compose.onNodeWithText("Perfis").performClick()
        compose.onNodeWithText("Minha escuta").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Controle parental").performScrollTo().performClick()
        compose.onNodeWithText("Família").assertIsDisplayed()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Cadastrar PIN do responsável").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Cadastrar PIN do responsável").performClick()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        compose.onNodeWithText("Cancelar").performClick()
        compose.onNodeWithText("Família").assertIsDisplayed()
    }

    @Test fun integrationCenterFindsMissingOccurrence(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val list=ImportedPlaylist("77777777-7777-4777-8777-777777777777","Viagem",listOf(ImportEntry(ImportTrack("Canção da noite","Lia"))))
        ImportLibraryStore(app).add("local",list)
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Integrações e busca").performScrollTo().performClick()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Pendências · 1").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Pendências · 1").performClick()
        compose.onNodeWithText("Canção da noite").performClick()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Associar faixa").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun recognitionOpensWithoutRequestingMicrophone() {
        val activity=org.robolectric.Shadows.shadowOf(compose.activity)
        val startup=activity.lastRequestedPermission
        Assert.assertArrayEquals(arrayOf(android.Manifest.permission.READ_MEDIA_AUDIO),startup.requestedPermissions)
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Reconhecer música").performScrollTo().performClick()
        compose.onNodeWithText("Só neste aparelho").assertIsDisplayed()
        compose.onNodeWithText("Ouvir por 10 segundos").assertDoesNotExist()
        Assert.assertSame(startup,activity.lastRequestedPermission)
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun recognitionFromTelevisionProfiles() {
        compose.onNodeWithText("Perfis").performClick()
        compose.onNodeWithText("Integrações e busca").performScrollTo().performClick()
        compose.onNodeWithText("Reconhecer música").performScrollTo().performClick()
        compose.onNodeWithText("Só neste aparelho").assertIsDisplayed()
    }

    @Test fun externalSearchShowsDestinationBeforeLeavingTheApp() {
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Integrações e busca").performScrollTo().performClick()
        compose.onNodeWithText("Buscar em outros serviços").performScrollTo().performClick()
        compose.onNodeWithText("Spotify").assertIsNotEnabled()
        compose.onNodeWithText("Título, artista ou álbum").performTextInput("Faixa de teste")
        compose.onNodeWithText("Spotify").performScrollTo().performClick()
        compose.onNodeWithText("Destino: Spotify (open.spotify.com)").assertIsDisplayed()
        compose.onNodeWithText("Editar termos").performClick()
        compose.onNodeWithText("Revisar busca").assertDoesNotExist()
    }

    @Test fun metadataOpensWithoutAutomaticLookup() {
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Gerenciar biblioteca").performScrollTo().performClick()
        compose.onNodeWithText("Sugerir dados e capas").performScrollTo().performClick()
        compose.onNodeWithText("Buscar música, artista ou álbum").assertIsDisplayed()
    }

    @Test fun menuFiltersOptionsAndOpensTheChosenDestination() {
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Buscar opção").performTextInput("zzzzzzz")
        compose.onNodeWithText("Mostrar todas").performClick()
        compose.onNodeWithText("Buscar opção").performTextInput("backup")
        compose.onNodeWithText("Gerenciar biblioteca").assertIsDisplayed()
        compose.onNodeWithText("Configurações").assertDoesNotExist()
        compose.onNodeWithText("Gerenciar biblioteca").performClick()
        compose.onNodeWithText("Backup e restauração").assertIsDisplayed()
    }

    @Test fun privacyOpensFromMenuWithoutAccountOrPermissionDialog() {
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Buscar opção").performTextInput("diagnostico")
        compose.onNodeWithText("Sobre e privacidade").performClick()
        compose.onNodeWithText("Sobre o Ouvira").assertIsDisplayed()
        compose.onNodeWithText("Privacidade e dados").performScrollTo().assertIsDisplayed()
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun televisionHasDirectAccessToDiagnostics() {
        compose.onNodeWithText("Sobre e privacidade").performScrollTo().performClick()
        compose.onNodeWithText("Sobre o Ouvira").assertIsDisplayed()
        compose.onNodeWithText("Atualizar diagnóstico").performScrollTo().assertIsDisplayed()
    }

    @Test fun mainMenuShowsLocalProfiles(){
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Perfis locais").performClick()
        compose.onNodeWithText("Novo perfil").performClick()
        compose.onNode(hasSetTextAction()).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetText) {
            it(androidx.compose.ui.text.AnnotatedString("Trabalho"))
        }
        compose.onNodeWithText("Salvar").performClick()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Trabalho").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun downloadedDriveRecordingIsListedOnce() {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val source="drive:listener@example.invalid:songs"
        val name="Show na praia"
        val original=Song("g:listener@example.invalid:one",source,name,"Google Drive","Sem álbum",
            "Musica","$name.mp3","audio/mpeg",remote="one",bytes=46000,
            revision="1234567890abcdef1234567890abcdef")
        runBlocking(Dispatchers.IO) {
            app.db.withTransaction {
                app.dao.merge(original)
                app.dao.copyAt(original.id,"content://offline/show",original.revision,true,3421)
                app.dao.merge(original.copy(id="g:listener@example.invalid:two",remote="two"))
            }
        }
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            vm.content.value.songs.any { it.offline }
        }
        compose.onAllNodesWithText(name).assertCountEquals(1)
        compose.onNodeWithContentDescription("Baixada").assertIsDisplayed()
        compose.onNodeWithContentDescription("Drive").assertDoesNotExist()
    }

    @Test fun soundScreenKeepsTheGeneralEqWhenChangingAnOutput() {
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        val store=vm.app.profiles.active.sound
        val original=vm.app.options.value.eqPreset
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Áudio e filas").performScrollTo().performClick()
        compose.onNodeWithText("Automático").performClick()
        compose.onNodeWithText("Fones").performClick()
        compose.onNodeWithText("Volume uniforme").performScrollTo().performClick()
        compose.onNodeWithText("Por álbum").performScrollTo().performClick()
        Assert.assertEquals(LevelMode.ALBUM,store.state.value.mode)
        compose.onNodeWithText("Equalizador").performScrollTo().performClick()
        compose.onAllNodesWithText(original.label).onLast().performClick()
        compose.onNodeWithText("Jazz").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.waitForIdle()
        Assert.assertEquals(EqPreset.JAZZ,store.state.value.tuning?.preset)
        Assert.assertEquals(original,vm.app.options.value.eqPreset)
        compose.runOnIdle { store.select(null,vm.app.options.value) }
        Assert.assertNull(store.state.value.tuning)
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    fun televisionReachesSoundSettingsWithTheAutomaticOptionFocused() {
        compose.onNodeWithText("Perfis").performClick()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Áudio e filas"))
        compose.onNodeWithText("Áudio e filas").assertIsDisplayed().performClick()
        compose.onNodeWithText("Automático").assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText("Minhas filas").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Criar a partir da fila em uso").assertIsDisplayed()
    }

    @Test fun equalizerSelection() {
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        compose.runOnIdle {
            // Robolectric's audio effect reports a zero-width gain range.
            vm.app.playback.range.value=-1500..1500
            vm.app.playback.bands.value=listOf(60,230,910,3600,14000)
            vm.show("eq")
        }
        compose.onNodeWithText("Padrão").performClick()
        fun awaitPreset(preset:EqPreset) {
            compose.waitUntil(10000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
                vm.app.options.value.eqPreset==preset
            }
            Assert.assertEquals(preset,runBlocking { vm.app.readOptions().eqPreset })
        }
        compose.onNodeWithText("Rock").assertIsDisplayed().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        awaitPreset(EqPreset.ROCK)
        compose.onNodeWithContentDescription("60 Hz").assertRangeInfoEquals(
            androidx.compose.ui.semantics.ProgressBarRangeInfo(500f,-1500f..1500f))
        compose.onNodeWithText("Restaurar padrão").performScrollTo().performClick()
        awaitPreset(EqPreset.FLAT)
        compose.onNodeWithText("Padrão").assertExists()
    }

    @Test fun listeningTicksBeforeFirstDatabaseWriteAndStopsWhenPaused(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val privacy=app.profiles.active.privacy
        compose.onNodeWithContentDescription("Minha escuta").performClick()
        val start=android.os.SystemClock.elapsedRealtime()
        runBlocking(Dispatchers.IO){
            privacy.save(emptyList(),privacy.generation,ListeningSegment("a",start))
        }
        val looper=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun waitText(text:String)=compose.waitUntil(10000){
            looper.idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        waitText("agora")
        // Compose schedules delay on its own clock, independent of elapsedRealtime in Robolectric.
        val counter=SemanticsMatcher("tempo em segundos"){
            it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text){emptyList()}
                .any { line->line.text.matches(Regex("[0-9]+ s")) }
        }
        compose.waitUntil(10000){
            looper.idleFor(100,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.mainClock.advanceTimeBy(100)
            compose.onAllNodes(counter).fetchSemanticsNodes().isNotEmpty()
        }
        fun seconds()=compose.onNode(counter).fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.Text].single().text.substringBefore(" ").toInt()
        val before=seconds()
        compose.waitUntil(10000){
            looper.idleFor(100,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.mainClock.advanceTimeBy(100)
            seconds()>before
        }
        runBlocking(Dispatchers.IO){
            Assert.assertTrue(app.dao.listening().first().isEmpty())
            privacy.save(listOf(Listening("a",java.time.LocalDate.now().toEpochDay(),17,3000)),privacy.generation)
        }
        waitText("pico")
        looper.idleFor(2,java.util.concurrent.TimeUnit.SECONDS)
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithText("3 s").assertExists()
        compose.onNodeWithText("17:00").assertExists()
    }

    @Test fun listeningReplay(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        runBlocking(Dispatchers.IO){
            app.dao.save(Song("a","f","Sol","Ana","Ar","f","a","audio/mpeg"))
            app.dao.record(listOf(Listening("a",java.time.LocalDate.now().toEpochDay(),21,120000)))
        }
        compose.onNodeWithContentDescription("Minha escuta").performClick()
        compose.waitUntil(10000){
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("21:00").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Ouvira Replay").performScrollTo().performClick()
        compose.onNodeWithText("Seu mês em música").assertExists()
        compose.onNodeWithContentDescription("Próximo").performClick()
        compose.onNodeWithText("Tempo de escuta").assertExists()
        repeat(7){compose.onNodeWithContentDescription("Próximo").performClick()}
        compose.onNodeWithText("Compartilhar").assertIsDisplayed()
        compose.onNodeWithContentDescription("Rever").performClick()
        compose.onNodeWithText("Seu mês em música").assertExists()
        compose.onNodeWithContentDescription("Fechar Replay").performClick()
    }
    @Test fun musicFolderCanBeEnabledAndRemovedWithoutDeletingFiles(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(audioPermission)
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Pastas e contas").performScrollTo().performClick()
        val enable="Detectar músicas automaticamente"
        fun awaitLabel(label:String)=compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        awaitLabel(enable)
        compose.onNodeWithText(enable).performClick()
        awaitLabel("Detecção automática no celular")
        compose.onNodeWithContentDescription("Remover Music").performScrollTo().performClick()
        compose.onNodeWithText("Os arquivos serão preservados.").assertIsDisplayed()
        compose.onNodeWithText("Remover").performClick()
        awaitLabel(enable)
        Assert.assertTrue(runBlocking(Dispatchers.IO){app.dao.sources().first().none { it.id==deviceMusic.id }})
    }
    @Test fun welcomeToDrive(){
        compose.onNodeWithText("Escolher pasta do celular").assertIsDisplayed()
        compose.onNodeWithText("Usar Google Drive").performClick()
        compose.onNodeWithText("Sincronizar uma pasta").assertIsDisplayed()
        compose.onNodeWithText("Escolher arquivos").assertIsDisplayed()
    }
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun libraryLoadsEmbeddedDriveCoverBeforePlayback() {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val file=java.io.File(app.cacheDir,"embedded-cover.mp3")
        val png=java.io.ByteArrayOutputStream()
        val bitmap=android.graphics.Bitmap.createBitmap(16,16,android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,png)
        bitmap.recycle()
        val picture=byteArrayOf(0) + "image/png".toByteArray() + byteArrayOf(0,3,0) + png.toByteArray()
        val frame="APIC".toByteArray() + java.nio.ByteBuffer.allocate(4).putInt(picture.size).array() +
            byteArrayOf(0,0) + picture
        val size=ByteArray(4) { index -> ((frame.size shr (7*(3-index))) and 127).toByte() }
        val mp3Frame=byteArrayOf(0xff.toByte(),0xfb.toByte(),0x90.toByte(),0x64) + ByteArray(413)
        file.outputStream().use { out ->
            out.write(byteArrayOf(73,68,51,3,0,0) + size + frame)
            repeat(20) { out.write(mp3Frame) }
        }
        val provider=object:android.content.ContentProvider() {
            override fun onCreate()=true
            override fun getType(uri:android.net.Uri)="audio/mpeg"
            override fun query(uri:android.net.Uri,p:Array<out String>?,s:String?,a:Array<out String>?,o:String?)=null
            override fun insert(uri:android.net.Uri,values:android.content.ContentValues?)=null
            override fun update(uri:android.net.Uri,values:android.content.ContentValues?,s:String?,a:Array<out String>?)=0
            override fun delete(uri:android.net.Uri,s:String?,a:Array<out String>?)=0
            override fun openFile(uri:android.net.Uri,mode:String)=android.os.ParcelFileDescriptor.open(
                file,android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        }
        provider.attachInfo(app,android.content.pm.ProviderInfo().apply { authority="google.covers" })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("google.covers",provider)
        val song=Song("doc:cover","manual","Capa remota","Google Drive","Sem álbum","Drive","embedded-cover.mp3",
            "audio/mpeg",remote="content://google.covers/embedded-cover.mp3")
        runBlocking(Dispatchers.IO) { app.dao.save(song) }
        // Room finishes the write before the filtered library reaches Compose.
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(song.title).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(song.title).assertIsDisplayed()
        compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            runBlocking(Dispatchers.IO) { app.dao.find(song.id)!!.art.isNotEmpty() }
        }
        val updated=runBlocking(Dispatchers.IO) { app.dao.find(song.id)!! }
        Assert.assertTrue(java.io.File(updated.art).length()>0)
        Assert.assertFalse(updated.offline)
        Assert.assertEquals("",app.playback.current.value)
    }
    @Test fun settings(){
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNodeWithText("Configurações").performClick()
        compose.onNodeWithText("Android Auto").assertIsDisplayed().performClick()
        compose.onNodeWithText("Início").assertExists()
        compose.onNodeWithText("Como abrir no carro").performClick()
        compose.onNodeWithText("Fontes desconhecidas",substring=true).assertExists()
        compose.onNodeWithText("Como abrir no carro").performClick()
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        fun waitForTabs(tabs:List<Shortcut>){
            compose.waitUntil(10000){
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
                app.options.value.car==tabs
            }
        }
        // DataStore can outlive this activity in a shared Robolectric worker.
        val original=runBlocking(Dispatchers.IO){app.readOptions().car}
        try {
            compose.onNodeWithText("Offline").performScrollTo().performClick()
            waitForTabs(listOf(Shortcut.HOME,Shortcut.LISTS,Shortcut.LIBRARY))
            compose.onNodeWithText("Músicas").performScrollTo().performClick()
            waitForTabs(listOf(Shortcut.HOME,Shortcut.LISTS,Shortcut.LIBRARY,Shortcut.SONGS))
            compose.onNodeWithContentDescription("Mover Músicas para cima").performScrollTo().performClick()
            waitForTabs(listOf(Shortcut.HOME,Shortcut.LISTS,Shortcut.SONGS,Shortcut.LIBRARY))
        } finally {
            val reset=app.change { it.copy(car=original) }
            waitForTabs(original)
            // DataStore can emit the new value before its writer resumes on the main looper.
            compose.waitUntil(10000) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
                reset.isCompleted
            }
            Assert.assertFalse(reset.isCancelled)
            Assert.assertEquals(original,runBlocking(Dispatchers.IO){app.readOptions().car})
        }
    }
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun floatingPlayer(){
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        runBlocking(Dispatchers.IO) {
            repeat(20) { n->
                val title=if(n==0)"All Of Me" else "Faixa ${n.toString().padStart(2,'0')}"
                vm.dao.save(Song("song$n","local",title,"Nao","Album $n","Pasta","$n.mp3","audio/mpeg"))
            }
        }
        fun awaitUi(done:()->Boolean)=compose.waitUntil(15000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            done()
        }
        awaitUi { vm.content.value.songs.size==20 }
        compose.runOnIdle { vm.current="song0";vm.queue=listOf("song0") }
        val play=compose.onNodeWithContentDescription("Reproduzir")
        for(skin in listOf(Skin.LIGHT,Skin.DARK,Skin.AMOLED,Skin.SYSTEM)){
            vm.app.change { it.copy(skin=skin) }
            awaitUi { vm.app.options.value.skin==skin }
            play.assertIsDisplayed()
            compose.onNodeWithContentDescription("Próxima").assertIsDisplayed()
            val file=java.io.File("build/reports/glass/${skin.name}.png")
            file.parentFile?.mkdirs()
            val bitmap=compose.runOnIdle {
                val view=compose.activity.window.decorView
                android.graphics.Bitmap.createBitmap(view.width,view.height,android.graphics.Bitmap.Config.ARGB_8888)
                    .also { view.draw(android.graphics.Canvas(it)) }
            }
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        }
        compose.onNode(hasScrollToIndexAction() and hasScrollToKeyAction() and hasAnyDescendant(hasText("Faixa 01")))
            .performScrollToIndex(19)
        val last=compose.onNodeWithText("Faixa 19").assertIsDisplayed().fetchSemanticsNode()
        Assert.assertTrue(last.boundsInRoot.bottom < play.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("All Of Me").performTouchInput { swipeUp() }
        compose.onNodeWithText("Tocando agora").assertIsDisplayed()
    }
    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun categoriesAndPrimaryDestinationsPreserveLibraryPosition() {
        val vm=androidx.lifecycle.ViewModelProvider(compose.activity)[LibraryModel::class.java]
        runBlocking(Dispatchers.IO) {
            repeat(35) { i ->
                val name = i.toString().padStart(2,'0')
                vm.dao.save(Song("nav$i","local","Faixa $name","Artista","Disco $name","Pasta","$name.mp3","audio/mpeg"))
            }
        }
        fun awaitText(value: String) = compose.waitUntil(10000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32,java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
        }
        awaitText("Faixa 00")
        compose.onNodeWithText("Categorias").performClick()
        for(section in Section.entries) {
            compose.onNode(hasText(section.title) and isSelectable()).assertIsDisplayed()
        }
        compose.onNodeWithText("Álbuns").performClick()
        awaitText("Disco 00")
        compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("Disco 00"))).performScrollToIndex(23)
        compose.onNodeWithText("Disco 23").performClick()
        awaitText("Faixa 23")
        compose.onNodeWithContentDescription("Voltar").performClick()
        awaitText("Disco 23")
        compose.onNodeWithText("Disco 23").assertIsDisplayed()
        compose.onNodeWithContentDescription("Ouvira DJ").performClick()
        compose.onNodeWithContentDescription("Downloads").performClick()
        compose.onNodeWithText("Por link").assertIsDisplayed()
        compose.runOnIdle { Assert.assertEquals(listOf("home","downloads"), vm.stack.toList()) }
        compose.onNodeWithContentDescription("Biblioteca").performClick()
        awaitText("Disco 23")
        compose.onNodeWithText("Disco 23").assertIsDisplayed()
        compose.onNodeWithText("Categorias").performClick()
        compose.onNodeWithText("Favoritas").performClick()
        awaitText("Nenhuma favorita")
        compose.onNodeWithContentDescription("Mais opções").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("aumentar os graves")
        compose.onNodeWithText("Equalizador").performClick()
        compose.runOnIdle { Assert.assertEquals("eq",vm.panel?.type) }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun playerAndQueueLayout(){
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
        compose.onNodeWithText("Temporizador").assertIsDisplayed()
        compose.runOnIdle {
            val view=compose.activity.window.decorView
            val bitmap=android.graphics.Bitmap.createBitmap(view.width,view.height,android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val file=java.io.File("build/reports/player/phone.png")
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        }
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
            println("rows="+vm.library.value.songs.size+" content="+vm.content.value.songs.size)
            println("db="+runBlocking(Dispatchers.IO) { vm.dao.catalog().map { it.title } })
            println(compose.onRoot().printToString())
            throw error
        }
        compose.onNodeWithText("Em órbita").assertIsDisplayed()
        compose.onNodeWithContentDescription("Buscar músicas").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("orbita")
        compose.waitUntil(10_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Em órbita").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Em órbita").assertIsDisplayed()
    }
}
