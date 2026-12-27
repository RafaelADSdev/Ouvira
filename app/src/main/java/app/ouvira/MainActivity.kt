package app.ouvira

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.IntentSenderRequest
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

class MainActivity:ComponentActivity(){
    private val library by viewModels<LibraryModel> { ViewModelProvider.AndroidViewModelFactory(application) }
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { OuviraApp(library) }
        if(savedInstanceState==null) voice(intent)
    }
    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        voice(intent)
    }
    private fun voice(intent:Intent) {
        if(intent.action!=android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)return
        val vm=library
        val q=intent.getStringExtra(android.app.SearchManager.QUERY).orEmpty().folded()
        vm.task {
            vm.controllerFuture.await()
            val rows=withContext(Dispatchers.IO){vm.dao.catalog().filter {it.searchText.contains(q)}}
            if(rows.isNotEmpty())vm.play(rows,0) else vm.message("Música não encontrada.")
        }
    }
}
data class Panel(val type:String,val key:String="")
data class Group(val title:String,val tracks:List<Song>)
data class Content(val songs:List<Song> = emptyList(),val groups:List<Group> = emptyList())
data class Filters(val tab:Section,val query:String,val source:Int,val selection:String?)

class LibraryModel(application:Application):AndroidViewModel(application) {
    val app=application as Ouvira
    val dao=app.dao
    val songs=dao.watch().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val lists=dao.lists().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val jobs=dao.transfers().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val sources=dao.sources().stateIn(viewModelScope,SharingStarted.Eagerly,emptyList())
    val stack=mutableStateListOf("home")
    var current by mutableStateOf("")
    var controller by mutableStateOf<MediaController?>(null)
    var playing by mutableStateOf(false)
    var shuffle by mutableStateOf(false)
    var repeat by mutableIntStateOf(0)
    var queue by mutableStateOf(emptyList<String>())
    var index by mutableIntStateOf(0)
    var panel by mutableStateOf<Panel?>(null)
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
    override fun onCleared(){ MediaController.releaseFuture(controllerFuture) }
    fun message(s:String){app.notices.tryEmit(s)}
    fun task(job:suspend ()->Unit)=viewModelScope.launch {
        try { job() } catch(e:CancellationException){ throw e }
        catch(e:ApiException){
            message(if(e.statusCode==10) "Conexão Google ainda não configurada. Use Selecionar arquivos."
                else "Google • erro ${e.statusCode}. Tente selecionar arquivos manualmente.")
        }
        catch(_:SecurityException){ message("Acesso recusado. Selecione a pasta novamente.") }
        catch(e:IOException){ message(e.message?.takeIf { !it.contains('/') } ?: "Não foi possível ler os arquivos.") }
        catch(_:Exception){message("Não foi possível concluir. Verifique a conexão e as permissões.")}
    }
    val content=combine(songs,lists,snapshotFlow { Filters(tab,query,source,selection) }) { rows,mixes,f->
        val q=f.query.folded()
        val items=rows.filter { (f.source==0 || (f.source==2)==it.cloud) && (q.isEmpty() || it.searchText.contains(q)) }
        val grouped=when(f.tab){
            Section.ARTISTS -> items.groupBy { it.artist }
            Section.ALBUMS -> items.groupBy { it.album }
            Section.FOLDERS -> items.groupBy { it.folder }
            Section.LISTS -> {
                val indexed=items.associateBy {it.id}
                linkedMapOf("Mais ouvidas" to items.filter {it.count>0}.sortedByDescending {it.count}.take(100),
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
        Content(filtered,if(f.selection==null) grouped.map { Group(it.key,it.value) } else emptyList())
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope,SharingStarted.Eagerly,Content())
    fun show(name:String){panel=Panel(name)}
    fun go(name:String){panel=null;full=false;if(stack.last()!=name)stack.add(name)}
    fun back(){if(stack.size>1)stack.removeAt(stack.lastIndex)}
    fun play(items:List<Song>,pos:Int){
        val c=controller ?: return message("Conectando ao player…")
        val s=items.getOrNull(pos) ?: return
        if(!s.offline && !app.online())return message("Esta música precisa de internet.")
        task {
            val ids=withContext(Dispatchers.Default){items.map { androidx.media3.common.MediaItem.Builder().setMediaId(it.id).build() }}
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
        if(app.options.value.target.isEmpty()) {go("downloads");message("Escolha a pasta onde salvar as músicas.");return}
        task { app.queue(rows,true);message("Adicionado aos downloads.") }
    }
    fun browse(path:List<Pair<String,String>> = listOf("root" to "Meu Drive")){
        go("drive")
        folderJob?.cancel()
        drivePath=path;folders=emptyList();driveLoading=true;driveError=""
        folderJob=task {
            try { folders=app.drive.list(app.readOptions().driveAccount,path.last().first,true) }
            catch(e:CancellationException){ throw e }
            catch(_:Exception){driveError="Não foi possível listar as pastas. Verifique a conexão ou reconecte sua conta."}
            finally { driveLoading=false }
        }
    }
    fun chooseFolder(){
        val (folder,name)=drivePath.last()
        if(folder=="root")return
        val s=Source("drive:${app.options.value.driveAccount}:$folder",name,folder)
        back()
        task { if(sources.value.none { it.id==s.id })dao.save(s);app.files.sync(s) }
    }
}
class Actions(val tree:()->Unit,val docs:()->Unit,val target:()->Unit,val connect:()->Unit,val lyric:(String)->Unit)
val LocalActions=staticCompositionLocalOf<Actions>{error("Ações indisponíveis")}
@Composable private fun actions(vm:LibraryModel):Actions{
    val app=vm.app
    val context=LocalContext.current
    var lyricId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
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
            vm.message("Pasta de downloads salva.")
        }
    }}
    val auth=rememberLauncherForActivityResult(StartIntentSenderForResult()){ res->
        if(res.resultCode==android.app.Activity.RESULT_OK) vm.task {
            val result=Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(res.data)
            app.drive.connect(result);vm.browse()
        } else vm.message("Conexão cancelada. Você pode selecionar arquivos manualmente.")
    }
    return Actions({dir.launch(null)},{docs.launch(arrayOf("audio/*"))},{target.launch(null)},{
        vm.task {
            val result=Identity.getAuthorizationClient(context).authorize(app.drive.request(app.readOptions().driveAccount)).await()
            if(result.hasResolution()) auth.launch(IntentSenderRequest.Builder(requireNotNull(result.pendingIntent)).build())
            else { app.drive.connect(result);vm.browse() }
        }
    },{id->lyricId=id;lrc.launch(arrayOf("*/*"))})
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
    val rows by vm.songs.collectAsStateWithLifecycle()
    val byId=remember(rows){rows.associateBy { it.id }}
    val song=byId[vm.current]
    val actions=actions(vm)
    MaterialTheme(colorScheme=colors,typography=Typography(bodyLarge=TextStyle(fontFamily=manrope,fontSize=16.sp),
        bodyMedium=TextStyle(fontFamily=manrope,fontSize=14.sp),labelLarge=TextStyle(fontFamily=manrope,fontWeight=FontWeight.Bold,fontSize=14.sp))) {
        CompositionLocalProvider(LocalActions provides actions,LocalContentColor provides ink){
            Box(Modifier.fillMaxSize().background(base).windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))) {
                SharedTransitionLayout {
                    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().widthIn(max=820.dp)) {
                        Box(Modifier.weight(1f)){
                            NavDisplay(backStack=vm.stack,onBack={vm.back()},entryProvider=entryProvider {
                                entry<String> { page->
                                    when(page) {
                                        "home"->LibraryScreen(vm,o,rows)
                                        "drive"->DriveScreen(vm)
                                        else->OptionsScreen(vm,page,o,rows)
                                    }
                                }
                            })
                        }
                        AnimatedVisibility(!vm.full && song!=null,enter=fadeIn(),exit=fadeOut()){
                            if(song!=null) MiniPlayer(vm,song,Modifier.sharedElement(rememberSharedContentState("art"),this))
                        }
                    }
                    AnimatedVisibility(vm.full && song!=null,enter=fadeIn(tween(220))+slideInVertically{it/7},
                        exit=fadeOut(tween(180))+slideOutVertically{it/8}) {
                        if(song!=null) PlayerScreen(vm,song,o,Modifier.sharedElement(rememberSharedContentState("art"),this))
                    }
                }
                BackHandler(vm.full){vm.full=false}
                SnackbarHost(snack,Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom=84.dp))
                vm.panel?.let { Sheets(vm,it,song,byId,o) }
            }
        }
    }
}
