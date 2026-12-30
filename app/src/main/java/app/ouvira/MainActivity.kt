package app.ouvira

import app.ouvira.access.AccessScreen

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.navigation3.runtime.*
import androidx.navigation3.ui.NavDisplay
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.tasks.await
import java.io.IOException

class MainActivity:FragmentActivity(){
    private val library by viewModels<LibraryModel> { ViewModelProvider.AndroidViewModelFactory(application) }
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { OuviraApp(library) }
        if(savedInstanceState==null)handleIntent(intent)
    }
    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }
    private fun handleIntent(intent:Intent) {
        if(intent.action==OPEN_PERSONAL_DOWNLOADS) {
            if (intent.getBooleanExtra(OPEN_VIDEO_QUEUE, false)) library.go("videoDownload")
            else library.openDownloadHistory()
            return
        }
        if(intent.action==Intent.ACTION_VIEW && intent.data?.scheme=="app.ouvira" && intent.data?.host=="auth" && intent.data?.path=="/callback") {
            OuviraAccount.handleRedirect(intent,library)
            return
        }
        voice(intent)
        library.acceptSharedLink(intent)
    }
    private fun voice(intent:Intent) {
        if(intent.action!=android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)return
        val vm=library
        val q=intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty().folded()
        vm.task {
            vm.controllerFuture.await()
            val rows=withContext(Dispatchers.IO){vm.app.personalIndex().songs.filter {it.searchText.contains(q)}}
            if(rows.isNotEmpty())vm.play(rows,0) else vm.message("Música não encontrada.")
        }
    }
}
data class Panel(val type:String,val key:String="")
data class Group(val title:String,val tracks:List<Song>)
data class Content(val songs:List<Song> = emptyList(),val groups:List<Group> = emptyList(),val filters:Filters? = null)
data class Filters(val tab:Section,val query:String,val source:Int,val selection:String?)

class LibraryModel(application:Application):AndroidViewModel(application) {
    val app=application as Ouvira
    val dao=app.dao
    internal var party by mutableStateOf(LocalParty(app.profiles.active.id))
    internal val library=app.library
    val lists=combine(library,dao.lists()) { index,mixes ->
        mixes.map { it.copy(ids=index.playlistIds(it.ids)) }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val jobs=dao.transfers().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val sources=dao.sources().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val stack=mutableStateListOf("home")
    var current by mutableStateOf("")
    fun isCurrent(id:String)=current==id || library.value.byId[current]?.id==id
    var controller by mutableStateOf<MediaController?>(null)
    var playing by mutableStateOf(false)
    var shuffle by mutableStateOf(false)
    var repeat by mutableIntStateOf(0)
    var queue by mutableStateOf(emptyList<String>())
    var index by mutableIntStateOf(0)
    var panel by mutableStateOf<Panel?>(null)
    internal var radioSource by mutableStateOf<String?>(null)
    internal var catalogDraft by mutableStateOf<OnlineDownloadConfirmation?>(null)
    internal var pageReview by mutableStateOf<AudioPageReview?>(null)
    internal var channelDraft by mutableStateOf<ReviewedChannelLink?>(null)
        private set
    internal var videoDraft by mutableStateOf<YouTubeDraft?>(null)
        private set
    internal var downloadLinkInput by mutableStateOf("")
    internal var downloadHistory by mutableStateOf(false)
    internal var autoReviewLink by mutableStateOf(false)
    internal fun openDownloadHistory() {
        downloadHistory = true
        go("downloads")
    }
    private var directDraft by mutableStateOf<String?>(null)
    var linkDraft:String?
        get()=directDraft
        set(value) {
            autoReviewLink=false
            pageReview?.cancel()
            pageReview=null
            catalogDraft=null
            channelDraft=null
            videoDraft=null
            directDraft=value
        }
    internal fun reviewVideo(page:MusicPage,title:String,access:MusicSearchAccess) {
        val video=page.publicYouTubeVideo() ?: return
        if(access.isProtected || app.downloadAccess()!=access) return
        linkDraft=video.url
        videoDraft=YouTubeDraft(video,title)
        go("videoDownload")
    }
    internal fun reviewChannelLink(link:ChannelLink,access:MusicSearchAccess) {
        if(access.isProtected || app.downloadAccess()!=access) return
        val address=link.url.toString()
        if(extractionUrl(address)!=link.url || (audioLink(address)!=null)!=link.audio) return
        linkDraft=address
        channelDraft=ReviewedChannelLink(link,access)
        go("downloads")
    }
    internal var sharedMusicPage by mutableStateOf<MusicPage?>(null)
    var tab by mutableStateOf(Section.SONGS)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var source by mutableIntStateOf(0)
    var selection by mutableStateOf<String?>(null)
    var full by mutableStateOf(false)
    var drivePath by mutableStateOf(listOf("root" to "Meu Drive"))
    var folders by mutableStateOf(emptyList<DriveEntry>())
    var driveLoading by mutableStateOf(false)
    var driveError by mutableStateOf("")
    var folderAccount by mutableStateOf("")
        private set
    private var folderJob:Job?=null
    val controllerFuture=app.controllerFuture()
    init {
        viewModelScope.launch {
            val o=app.readOptions()
            tab=o.start
            source=if(o.separate) 1 else 0
        }
        task {
            val c=controllerFuture.await()
            controller=c
            c.addListener(object:Player.Listener{
                override fun onEvents(player:Player,events:Player.Events) {
                    update(player,events.contains(Player.EVENT_TIMELINE_CHANGED))
                }
            })
            update(c,true)
        }
    }
    private fun update(p:Player,rebuild:Boolean) {
        current=p.currentMediaItem?.mediaId.orEmpty()
        playing=p.playWhenReady && p.playbackState!=Player.STATE_ENDED && p.playerError==null
        shuffle=p.shuffleModeEnabled
        repeat=p.repeatMode
        index=p.currentMediaItemIndex
        if(rebuild) queue=List(p.mediaItemCount){ p.getMediaItemAt(it).mediaId }
        if(current.isBlank()) full=false
    }
    private var released=false
    fun releasePlayer(){
        if(released)return
        released=true
        controller=null
        MediaController.releaseFuture(controllerFuture)
    }
    override fun onCleared(){ releasePlayer() }
    fun message(s:String){app.notices.tryEmit(s)}
    fun task(job:suspend ()->Unit)=viewModelScope.launch {
        try { job() } catch(e:CancellationException){ throw e }
        catch(e:ApiException){
            message(when(e.statusCode) {
                10 -> "Google (10) • Verifique a configuração OAuth do Ouvira no Google Cloud."
                7 -> "Google (7) • Verifique a internet e tente de novo."
                16,12501 -> "Google (${e.statusCode}) • Autorização interrompida. Tente conectar novamente."
                else -> "Google • erro ${e.statusCode}. Não foi possível autorizar o Drive."
            })
        }
        catch(_:SecurityException){ message("Acesso recusado. Selecione a pasta novamente.") }
        catch(e:IOException){ message(e.message?.takeIf { !it.contains('/') } ?: "Não foi possível ler os arquivos.") }
        catch(_:Exception){message("Não foi possível concluir. Verifique a conexão e as permissões.")}
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val annual=snapshotFlow { tab==Section.LISTS }.flatMapLatest { visible->
        if(!visible) flowOf(emptyList()) else {
            val first=java.time.LocalDate.now().withDayOfYear(1)
            dao.annualTimes(first.toEpochDay(),first.plusYears(1).toEpochDay()-1).distinctUntilChanged()
        }
    }
    val content=combine(library,lists,annual,snapshotFlow { Filters(tab,query,source,selection) }) { library,mixes,top,f->
        val q=f.query.folded()
        val items=library.songs.filter { (f.source==0 || (f.source==2)==it.cloud) && (q.isEmpty() || it.searchText.contains(q)) }
        val grouped=when(f.tab){
            Section.ARTISTS -> items.groupBy { it.artist }
            Section.ALBUMS -> items.groupBy { it.album }
            Section.FOLDERS -> items.groupBy { it.folder }
            Section.LISTS -> {
                val indexed=items.associateBy {it.id}
                linkedMapOf("Mais ouvidas" to items.filter {it.count>0}.sortedByDescending {it.count}.take(100),
                    "Top 100 do ano" to library.annualTop(top).mapNotNull(indexed::get),
                    "Adicionadas recentemente" to items.sortedByDescending {it.added}.take(100))+
                    mixes.associate { it.name to it.ids.mapNotNull(indexed::get) }
            }
            else -> emptyMap()
        }
        val filtered=when(f.tab){
            Section.LIKES -> items.filter { it.favorite }
            Section.RECENT -> items.filter { it.played>0 }.sortedByDescending { it.played }
            Section.SAVED -> items.filter { it.offline }
            Section.SONGS -> items
            else -> grouped[f.selection].orEmpty()
        }
        Content(filtered,if(f.selection==null) grouped.map { Group(it.key,it.value) } else emptyList(),f)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope,SharingStarted.Eagerly,Content())
    fun show(name:String){panel=Panel(name)}
    internal var editingId by mutableStateOf("")
        private set
    internal var lookupSongId:String?=null
        private set
    internal var serviceQuery=""
        private set
    internal fun lookupMetadata(songId:String?=null){ lookupSongId=songId;go("metadata") }
    internal fun musicServices(query:String=""){ serviceQuery=query;go("services") }
    fun editTrack(id:String){ editingId=id;go("editTrack") }
    fun go(name:String){
        panel=null
        full=false
        if(stack.last()==name) return
        // Opening a parent from its own child should behave like Back, not create a loop.
        if(stack.getOrNull(stack.lastIndex-1)==name) back() else stack.add(name)
    }
    fun back(){
        if(stack.last() in setOf("downloads", "videoDownload")) linkDraft=null
        if(stack.last()=="drive"){
            folderJob?.cancel()
            folderAccount=""
            folders=emptyList()
            drivePath=listOf("root" to "Meu Drive")
        }
        if(stack.size>1)stack.removeAt(stack.lastIndex)
    }
    fun play(items:List<Song>,pos:Int){
        val c=controller ?: return message("Conectando ao player…")
        val s=items.getOrNull(pos) ?: return
        if(!app.permits(s))return message("Este perfil não pode ouvir a faixa.")
        if(!s.offline && !app.online())return message("Esta música precisa de internet.")
        task {
            val ids=withContext(Dispatchers.Default){
                if(FamilyGate.isProtected(app,app.profiles.active.id) && items.any { !app.permits(it) })null
                else items.map { androidx.media3.common.MediaItem.Builder().setMediaId(it.id).build() }
            } ?: return@task message("A fila inclui uma faixa bloqueada para este perfil.")
            c.setMediaItems(ids,pos,0);c.prepare();c.play()
        }
    }
    fun toggle(){ controller?.let { c->
        if(playing) c.pause() else {
            if(c.playbackState==Player.STATE_ENDED) c.seekToDefaultPosition(0)
            c.prepare();c.play()
        }
    }}
    fun trip(rows:List<Song>){
        if(app.options.value.target.isEmpty()) {go("downloadSettings");message("Escolha a pasta das cópias do Drive.");return}
        task { if(app.queue(rows,true)>0) message("Adicionado aos downloads.") else message("Nenhuma nova faixa liberada para baixar.") }
    }
    fun browse(path:List<Pair<String,String>> = listOf("root" to "Meu Drive")){
        go("drive")
        folderJob?.cancel()
        drivePath=path;folders=emptyList();driveLoading=true;driveError="";folderAccount=""
        folderJob=task {
            try {
                val email=app.readOptions().driveAccount
                val result=app.drive.list(email,path.last().first,true)
                currentCoroutineContext().ensureActive()
                folderAccount=email
                folders=result
            }
            catch(e:CancellationException){ throw e }
            catch(e:DriveAccessError){ driveError=e.message.orEmpty() }
            catch(_:Exception){driveError="Não foi possível listar as pastas. Verifique a conexão ou reconecte sua conta."}
            finally { if(currentCoroutineContext().isActive) driveLoading=false }
        }
    }
    fun chooseFolder(){
        val (folder,name)=drivePath.last()
        val email=folderAccount
        if(folder=="root" || email.isEmpty() || driveLoading || driveError.isNotEmpty())return
        back()
        task { app.files.addDriveFolder(email,folder,name);message("Pasta sincronizada.") }
    }
}
class Actions(val tree:()->Unit,val docs:()->Unit,val target:()->Unit,val connect:()->Unit,val lyric:(String)->Unit,val cover:(String)->Unit,
    val music:()->Unit,val personalTarget:()->Unit)
internal fun <T> driveAuthorization(res:ActivityResult, parse:(Intent)->T):T {
    val data=res.data ?: throw IOException("O Google voltou sem detalhes (resultado ${res.resultCode}). Tente conectar novamente.")
    if(data.hasExtra(StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION)) {
        throw IOException("Não foi possível abrir a autorização. Confira o Google Play Services.")
    }
    // Mesmo com RESULT_CANCELED, o Google pode enviar um status de erro no Intent.
    return parse(data)
}

val LocalActions=staticCompositionLocalOf<Actions>{error("Ações indisponíveis")}
@Composable private fun actions(vm:LibraryModel):Actions{
    val app=vm.app
    val context=LocalContext.current
    val music=musicAccess(vm)
    WatchAudioFolders(vm)
    var destinationOwner by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val localTree=remember {
        object:OpenDocumentTree() {
            override fun createIntent(context:android.content.Context,input:Uri?)=
                super.createIntent(context,input).putExtra(Intent.EXTRA_LOCAL_ONLY,true)
        }
    }
    val personalFolder=rememberLauncherForActivityResult(localTree){ uri->
        val owner=app.profiles.active
        if(uri!=null && destinationOwner==owner.id && vm.dao===owner.db.dao()) vm.task {
            if(!app.mayDownload(owner))return@task
            app.contentResolver.retain(uri,true)
            app.requirePersonalFolder(uri)
            if(app.mayDownload(owner)) {
                app.editOptions(owner.prefix){it.copy(personalTarget=uri.toString())}
                vm.message("Pasta dos novos downloads salva.")
            }
        }
        destinationOwner=""
    }
    var lyricId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var coverId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var coverOwner by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val cover=rememberLauncherForActivityResult(OpenDocument()){ uri->
        val id=coverId
        val profile=app.profiles.active
        if(uri!=null && coverOwner==profile.id && vm.dao===profile.db.dao()) vm.task {
            profile.files.chooseCover(id,uri)
        }
        coverOwner="";coverId=""
    }
    val dir=rememberLauncherForActivityResult(OpenDocumentTree()){ u-> u?.let { vm.task { app.files.addTree(it) } } }
    val docs=rememberLauncherForActivityResult(OpenMultipleDocuments()){ list-> if(list.isNotEmpty())vm.task {app.files.addDocs(list)} }
    val lrc=rememberLauncherForActivityResult(OpenDocument()){ u->u?.let {vm.task {
        app.contentResolver.retain(it)
        vm.dao.find(lyricId)?.let { s->vm.dao.merge(s.copy(lyrics=u.toString())) }
    }} }
    val target=rememberLauncherForActivityResult(OpenDocumentTree()){ u->u?.let {
        vm.task {
            app.contentResolver.retain(u,true)
            app.change { o->o.copy(target=u.toString()) }.join()
            vm.message("Pasta das cópias do Drive salva.")
        }
    }}
    val auth=rememberLauncherForActivityResult(StartIntentSenderForResult()){ res->
        vm.task {
            val result=driveAuthorization(res) { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(it) }
            app.drive.connect(result.accessToken);vm.browse()
        }
    }
    fun pick(launch:()->Unit) {
        try { launch() } catch(_:android.content.ActivityNotFoundException) {
            vm.message("Este aparelho não tem um seletor de arquivos compatível.")
        }
    }
    return Actions({pick{dir.launch(null)}},{pick{docs.launch(arrayOf("audio/*"))}},{pick{target.launch(null)}},{
        vm.task {
            val result=Identity.getAuthorizationClient(context).authorize(app.drive.request(app.readOptions().driveAccount)).await()
            if(result.hasResolution()) auth.launch(IntentSenderRequest.Builder(requireNotNull(result.pendingIntent)).build())
            else { app.drive.connect(result.accessToken);vm.browse() }
        }
    },{id->lyricId=id;lrc.launch(arrayOf("*/*"))},{id->coverOwner=app.profiles.active.id;coverId=id;cover.launch(arrayOf("image/*"))},music,{
        val owner=app.profiles.active
        if(app.mayDownload(owner) && vm.dao===owner.db.dao()) pick {
            destinationOwner=owner.id
            personalFolder.launch(owner.options.value.personalTarget.takeIf { it.isNotEmpty() }?.let(Uri::parse))
        }
    })
}

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
val manrope=FontFamily(*listOf(400,500,600,700,800).map { w->
    Font(R.font.manrope,FontWeight(w),variationSettings=FontVariation.Settings(FontVariation.weight(w)))
}.toTypedArray())
val ink @Composable get()=MaterialTheme.colorScheme.onSurface
val muted @Composable get()=MaterialTheme.colorScheme.onSurfaceVariant
val lilac @Composable get()=MaterialTheme.colorScheme.primary
val base @Composable get()=MaterialTheme.colorScheme.surface
val tray @Composable get()=MaterialTheme.colorScheme.secondaryContainer

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable fun OuviraApp(vm:LibraryModel){
    val o by vm.app.options.collectAsStateWithLifecycle()
    val light=o.skin==Skin.LIGHT || (o.skin==Skin.SYSTEM && !isSystemInDarkTheme())
    val bg=if(o.skin==Skin.AMOLED) Color.Black else Color(0xff101016)
    val colors=if(light) lightColorScheme(
        primary=Color(0xff6543ae),onPrimary=Color.White,surface=Color(0xfffaf9ff),background=Color(0xfffaf9ff),
        onSurface=Color(0xff211e30),onSurfaceVariant=Color(0xff666078),secondaryContainer=Color(0xffeae4fc),
        surfaceContainer=Color(0xfff4f0ff),surfaceContainerHigh=Color(0xffeee9f8))
    else darkColorScheme(primary=Color(0xffbca8ff),onPrimary=Color(0xff21163e),surface=bg,background=bg,
        onSurface=Color(0xfff7f6ff),onSurfaceVariant=Color(0xffb8b5c8),secondaryContainer=Color(0xff312d47),
        surfaceContainer=Color(0xff1b1925),surfaceContainerHigh=Color(0xff252233))
    val view=LocalView.current
    SideEffect { WindowCompat.getInsetsController((view.context as ComponentActivity).window,view).apply {
        isAppearanceLightStatusBars=light;isAppearanceLightNavigationBars=light
    }}
    val snack=remember { SnackbarHostState() }
    LaunchedEffect(Unit){vm.app.notices.collectLatest { snack.showSnackbar(it) }}
    val library by vm.library.collectAsStateWithLifecycle()
    val rows=library.songs
    val byId=library.byId
    val song=byId[vm.current]
    val actions=actions(vm)
    MaterialTheme(colorScheme=colors,typography=Typography(bodyLarge=TextStyle(fontFamily=manrope,fontSize=16.sp),
        bodyMedium=TextStyle(fontFamily=manrope,fontSize=14.sp),labelLarge=TextStyle(fontFamily=manrope,fontWeight=FontWeight.Bold,fontSize=14.sp))) {
        CompositionLocalProvider(LocalActions provides actions,LocalContentColor provides ink){
            Box(Modifier.fillMaxSize().background(base).windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))) {
                val density=LocalDensity.current
                var playerHeight by remember { mutableStateOf(72.dp) }
                var barHeight by remember { mutableStateOf(63.dp) }
                val tv = isTelevision()
                val destination = if (tv || vm.searching) null else phoneDestination(vm.stack)
                val showMini = song != null && !(tv && vm.stack.lastOrNull() == "home")
                val bottomClearance = if (vm.full) 0.dp else
                    (if (showMini) playerHeight else 0.dp) + (if (destination != null) barHeight else 0.dp)
                SharedTransitionLayout {
                    val backdrop=rememberGraphicsLayer()
                    CompositionLocalProvider(LocalPlayerInset provides if(showMini) playerHeight else 0.dp) {
                        Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                          Box(Modifier.weight(1f).fillMaxWidth()) {
                            Box(Modifier.fillMaxSize().glassSource(backdrop,showMini).background(base)){
                                NavDisplay(backStack=vm.stack,onBack={vm.back()},entryProvider=entryProvider {
                                    entry<String> { page->
                                        when(page.substringBefore('|')) {
                                            "home"->if(tv) TelevisionLibrary(vm,rows) else LibraryScreen(vm,o,rows)
                                            "sessions"->SessionsScreen(vm)
                                            "sound"->SoundScreen(vm)
                                            "multiQueue"->MultiQueueScreen(vm,vm::back)
                                            "profiles"->ProfileScreen(vm)
                                            "about"->AboutScreen(vm,vm::back)
                                            "family"->FamilyScreen(vm,vm::back)
                                            "account"->AccountScreen(vm,vm::back){vm.go("sync")}
                                            "sync"->SyncScreen(vm)
                                            "organizations"->OrganizationScreen(vm,vm::back)
                                            "collection"->CollectionSyncScreen(vm,vm::back)
                                            "cloudRemote"->CloudRemoteScreen(vm,vm::back)
                                            "onlineParty"->OnlinePartyScreen(vm,vm::back)
                                            "shared"->SharedScreen(vm,vm::back)
                                            "storage"->StorageScreen(vm,vm::back)
                                            "dj"->DjScreen(vm,vm::back)
                                            "trackRadio"->TrackRadioScreen(vm)
                                            "djPreferences"->DjPreferencesScreen(vm)
                                            "smartlists"->SmartListsScreen(vm,vm::back)
                                            "manageLibrary"->LibraryCenter(vm)
                                            "editTrack"->ParentArea(vm) { TrackEditor(vm) }
                                            "libraryBackup"->ParentArea(vm) { LibraryBackupScreen(vm,vm::back) }
                                            "duplicates"->DuplicatesScreen(vm,vm::back)
                                            "groups"->ParentArea(vm) { AccessScreen(vm::back) }
                                            "connect"->ConnectScreen(vm)
                                            "cast"->CastScreen(vm)
                                            "pcLibrary"->PcLibraryScreen(vm,vm::back)
                                            "friends"->FriendsScreen(vm,vm::back)
                                            "party"->LocalPartyScreen(vm)
                                            "discover"->DiscoveryScreen(vm)
                                            "recognize"->RecognitionScreen(vm)
                                            "metadata"->MetadataScreen(vm,vm.lookupSongId,vm::back)
                                            "services"->MusicServicesScreen(vm,vm.serviceQuery,vm::back)
                                            "downloads"->DownloadCenter(vm,o)
                                            "videoDownload"->VideoDownloads(vm,o)
                                            "driveDownloads"->DriveDownloadQueue(vm)
                                            "travel"->TravelScreen(vm,vm::back)
                                            "imports"->{
                                                val parts=page.split('|')
                                                ImportScreen(vm,vm::back,parts.getOrNull(1),parts.getOrNull(2)?.toIntOrNull())
                                            }
                                            "listening"->ListeningScreen(vm,byId,o.dynamic)
                                            "drive"->DriveScreen(vm)
                                            else->OptionsScreen(vm,page,o,rows)
                                        }
                                    }
                                })
                            }
                            androidx.compose.animation.AnimatedVisibility(!vm.full && showMini,modifier=Modifier.align(Alignment.BottomCenter)
                                .onSizeChanged { size-> if(size.height>0) playerHeight=with(density){size.height.toDp()} },
                                enter=fadeIn(),exit=fadeOut()){
                                if(song!=null) MiniPlayer(vm,song,Modifier.sharedElement(rememberSharedContentState("art"),this),backdrop)
                            }
                          }
                          if (destination != null) {
                              PhoneNavigation(destination, Modifier.onSizeChanged {
                                  barHeight = with(density) { it.height.toDp() }
                              }, vm::selectPhoneDestination)
                          }
                        }
                    }
                    AnimatedVisibility(vm.full && song!=null,enter=fadeIn(tween(220))+slideInVertically{it/7},
                        exit=fadeOut(tween(180))+slideOutVertically{it/8}) {
                        if(song!=null) PlayerScreen(vm,song,o,Modifier.sharedElement(rememberSharedContentState("art"),this))
                    }
                }
                BackHandler(vm.full){vm.full=false}
                SnackbarHost(snack,Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom=bottomClearance))
                vm.panel?.let { Sheets(vm,it,song,byId,o) }
            }
        }
    }
}
