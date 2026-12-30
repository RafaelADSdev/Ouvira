package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.libraryui.LibraryNotice
import app.ouvira.libraryui.LibrarySearchBar
import app.ouvira.libraryui.LibraryWelcome
import app.ouvira.libraryui.awaitLibrarySearch
import app.ouvira.libraryui.collectLibraryContent
import kotlinx.coroutines.*
import java.io.File
import coil3.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale

val I get()=Icons.Rounded
@Composable fun Label(text:String,size:Int=15,color:Color=ink,weight:FontWeight=FontWeight.Medium,
    modifier:Modifier=Modifier,lines:Int=1,align:TextAlign=TextAlign.Start){
    Text(text,modifier=modifier,fontSize=size.sp,lineHeight=(size*1.32).sp,color=color,fontWeight=weight,
        fontFamily=manrope,letterSpacing=if(size>22)(-0.8).sp else 0.sp,overflow=TextOverflow.Ellipsis,maxLines=lines,textAlign=align)
}
@Composable fun Action(icon:ImageVector,desc:String,color:Color=ink,size:Int=24,click:()->Unit){
    IconButton(onClick=click){Icon(icon,desc,tint=color,modifier=Modifier.size(size.dp))}
}
@Composable fun Mark(size:Int=28){Icon(painterResource(R.drawable.mark),null,tint=lilac,modifier=Modifier.size(size.dp))}
@Composable fun ItemRow(icon:ImageVector,title:String,summary:String="",highlight:Boolean=false,
    tail:@Composable ()->Unit={},click:()->Unit){
    Row(Modifier.fillMaxWidth().clickable(onClick=click).padding(horizontal=20.dp,vertical=13.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(16.dp)) {
        Icon(icon,null,tint=if(highlight)lilac else muted)
        Column(Modifier.weight(1f)){
            Label(title,16,if(highlight)lilac else ink,FontWeight.SemiBold,lines=2)
            if(summary.isNotBlank())Label(summary,13,muted,lines=4)
        }
        tail()
    }
}

private val palettes=listOf(0xfff79964 to 0xff872559,0xff9373f2 to 0xff38207c,0xffffcd69 to 0xffb04336,
    0xff66dcc6 to 0xff09454e,0xff739ffc to 0xff22359b,0xfff99cc2 to 0xff713767)
@Composable fun Cover(song:Song,mod:Modifier,rounded:Int=12){
    if((song.cloud || song.offline) && song.art.isEmpty()){
        val app=LocalContext.current.applicationContext as? Ouvira
        LaunchedEffect(app,song.id,song.revision,song.local) {
            app?.files?.loadEmbeddedCover(song.id,song.revision)
        }
    }
    CachedCover(song,mod,rounded)
}

@Composable internal fun CachedCover(song:Song,modifier:Modifier,rounded:Int=12){
    val colors=remember(song.album,song.title){palettes[(song.album+song.title).hashCode().ushr(1)%palettes.size]}
    val art=remember(song.art){song.art.takeIf(String::isNotEmpty)?.let(::File)}
    Box(modifier.clip(RoundedCornerShape(rounded.dp))) {
        Box(Modifier.matchParentSize().drawWithCache {
            val w=size.width
            val gradient=Brush.linearGradient(listOf(Color(colors.first),Color(colors.second)))
            val sun=Offset(.67f*w,.33f*w)
            val hills=List(5){i->
                Path().apply{
                    moveTo(0f,(.45f+i*.075f)*w)
                    cubicTo(.36f*w,(.21f+i*.08f)*w,.62f*w,(.89f+i*.035f)*w,w,(.43f+i*.083f)*w)
                    lineTo(w,w);lineTo(0f,w);close()
                }
            }
            onDrawBehind {
                drawRect(gradient)
                drawCircle(Color(0xffffecc6),w*.177f,sun)
                hills.forEachIndexed { i,path->drawPath(path,Color(0xff11102d).copy(alpha=.18f+i*.07f)) }
            }
        })
        if(art!=null) AsyncImage(art,null,Modifier.matchParentSize(),contentScale=ContentScale.Crop)
    }
}
@Composable fun Bars(){
    val t=rememberInfiniteTransition(label="Áudio")
    val v by t.animateFloat(0f,1f,infiniteRepeatable(tween(580),RepeatMode.Reverse),label="Ritmo")
    val tint=lilac
    Canvas(Modifier.size(22.dp).semantics {contentDescription="Tocando"}) {
        val phase=v
        for(i in 0..3){
            val a=when(i){
                0->.2f+phase*.33f
                1->.83f-phase*.4f
                2->.4f+phase*.36f
                else->.5f-phase*.32f
            }
            val x=size.width*(i*.23f+.15f)
            drawLine(tint,Offset(x,size.height*(.5f-a/2)),Offset(x,size.height*(.5f+a/2)),2.4.dp.toPx(),StrokeCap.Round)
        }
    }
}
@Composable fun SongRow(song:Song,selected:Boolean,playing:Boolean,more:()->Unit,click:()->Unit){
    val largeText=LocalDensity.current.fontScale>=1.3f
    val showBars=selected && playing
    val duration=remember(song.duration){if(song.duration>0) millisText(song.duration) else ""}
    Row(Modifier.fillMaxWidth().clickable(onClick=click).semantics { if(selected) this.selected=true }
        .padding(start=16.dp,end=4.dp).heightIn(min=69.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Cover(song,Modifier.size(52.dp))
        Column(Modifier.weight(1f).padding(start=12.dp,end=4.dp,top=8.dp,bottom=8.dp),
            verticalArrangement=Arrangement.spacedBy(2.dp)) {
            Label(song.title,16,if(selected)lilac else ink,FontWeight.Bold,lines=2)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                val icon=when{ !song.cloud->I.PhoneAndroid;song.offline->I.DownloadDone;else->I.CloudQueue }
                val desc=when{ !song.cloud->"Celular";song.offline->"Baixada";else->"Drive" }
                Icon(icon,desc,tint=if(song.cloud && song.offline)lilac else muted,modifier=Modifier.size(14.dp))
                Label(song.artist,13,muted,lines=if(largeText) 2 else 1)
            }
            if(largeText && !showBars && duration.isNotEmpty()) Label(duration,12,muted)
        }
        if(showBars) Bars() else if(!largeText && duration.isNotEmpty()) Label(duration,12,muted)
        Action(I.MoreVert,"Opções de ${song.title}",muted,21,more)
    }
}

@Composable private fun BrandHeader(vm:LibraryModel) {
    Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp).heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically){
        Mark(26)
        Label("Ouvira",20,weight=FontWeight.ExtraBold,modifier=Modifier.weight(1f).padding(start=6.dp),lines=2)
        Action(I.Leaderboard,"Minha escuta"){vm.go("listening")}
        Action(I.Search,"Buscar músicas"){vm.searching=true}
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable fun LibraryScreen(vm:LibraryModel,o:Options,rows:List<Song>){
    val sources by vm.sources.collectAsStateWithLifecycle()
    val status by vm.app.files.status.collectAsStateWithLifecycle()
    val content by collectLibraryContent(vm.content)
    val tracks=content.songs
    val tab=vm.tab
    val selection=vm.selection
    val playlist=if(tab==Section.LISTS && selection!=null){
        val mixes by vm.lists.collectAsStateWithLifecycle()
        mixes.firstOrNull { it.name==selection }
    } else null
    val addSongs=playlist?.let { mix -> { vm.panel=Panel("addListSongs",mix.name) } }
    val searching=vm.searching
    var draft by rememberSaveable { mutableStateOf(vm.query) }
    val searchingLibrary=searching && draft!=vm.query
    fun finishSearch(){
        draft=""
        vm.query=""
        vm.searching=false
    }
    // Keep one viewport per category, separate from search results and album details.
    val positions = Section.entries.map { rememberSaveable(vm.source, saver = LazyListState.Saver) { LazyListState() } }
    val detail = rememberSaveable(selection, saver = LazyListState.Saver) { LazyListState() }
    val results = rememberSaveable(tab, vm.query, selection, vm.source, saver = LazyListState.Saver) { LazyListState() }
    val scroll = when {
        searching -> results
        selection != null -> detail
        else -> positions[tab.ordinal]
    }
    LaunchedEffect(searching,draft){
        val requested=draft
        if(searching && requested!=vm.query){
            val query=awaitLibrarySearch(requested,rows.size)
            if(vm.searching && draft==requested) vm.query=query
        }
    }
    BackHandler(selection!=null || searching){
        if(searching) finishSearch() else vm.selection=null
    }
    Column(Modifier.fillMaxSize()) {
        if(searching) LibrarySearchBar(draft,{draft=it},{vm.query=draft},::finishSearch) else BrandHeader(vm)
        if(searchingLibrary || status.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        else if(searching) Spacer(Modifier.height(2.dp))
        if(status.isNotEmpty()){
            Label(status,12,muted,modifier=Modifier.padding(horizontal=16.dp,vertical=4.dp),lines=2)
        }
        if(rows.isEmpty() && sources.isEmpty() && !searching && playlist==null){
            if(status.isNotEmpty()) LibraryNotice(I.LibraryMusic,"Lendo suas músicas…")
            else EmptyLibrary(vm)
            return@Column
        }
        if(selection!=null) SelectionHeader(vm,selection,searching,addSongs)
        // Never feed the previous category's rows into the newly restored viewport.
        if (content.filters != Filters(tab,vm.query,vm.source,selection)) return@Column
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=scroll,
            contentPadding=PaddingValues(bottom=18.dp+LocalPlayerInset.current)){
            if(selection==null){
                stickyHeader(key="library-filters",contentType="filters"){
                    LibraryFilters(o.separate,vm.source,{vm.source=it},tab,{vm.tab=it}) {
                        vm.task { vm.app.files.sync(); vm.message("Biblioteca atualizada.") }
                    }
                }
            }
            if(tab==Section.LISTS && selection==null){
                item(key="smart",contentType="action") {
                    ItemRow(I.Tune,"Playlists por regras","Atualizadas com a sua biblioteca"){vm.go("smartlists")}
                }
                item(key="imports",contentType="action") { ItemRow(I.PlaylistAdd,"Importar e revisar playlists"){vm.go("imports")} }
                item(key="travel",contentType="action") { ItemRow(I.Luggage,"Modo Viagem 2.0","Playlists sempre offline"){vm.go("travel")} }
                item(key="new-list",contentType="action") { ItemRow(I.Add,"Nova playlist",highlight=true){vm.show("newList")} }
            }
            if(tab==Section.FOLDERS && selection==null) item(key="manage-folders",contentType="action") {
                ItemRow(I.CreateNewFolder,"Gerenciar pastas",highlight=true){vm.go("sources")}
            }
            if(selection!=null && tracks.isNotEmpty()) item(key="trip",contentType="trip") { TripRow(vm,tracks) }
            items(content.groups,key={"group:"+it.title},contentType={"group"}){group->
                LibraryGroupRow(group,tab==Section.LISTS){vm.selection=group.title}
            }
            itemsIndexed(tracks,key={i,s->if(tab==Section.LISTS) "song:$i:${s.id}" else "song:${s.id}"},contentType={_,_->"song"}){i,s->
                val selected=vm.isCurrent(s.id)
                SongRow(s,selected,selected && vm.playing,{vm.panel=Panel("song",s.id)}){vm.play(tracks,i)}
            }
            if(tracks.isEmpty() && content.groups.isEmpty() && !searchingLibrary) item(key="empty",contentType="empty") {
                LibraryEmpty(vm,status,rows.isEmpty(),draft,selection,tab,searching,addSongs){draft=""}
            }
        }
    }
}

private val sourceLabels=listOf("Todas","Celular","Drive")

@Composable private fun LibraryFilters(separate:Boolean,source:Int,onSource:(Int)->Unit,tab:Section,onTab:(Section)->Unit,onRefresh:()->Unit){
    Column(Modifier.fillMaxWidth().background(base)) {
        if(separate) LazyRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),
            contentPadding=PaddingValues(horizontal=16.dp)){
            itemsIndexed(sourceLabels,key={i,_->i}){i,name->
                FilterChip(source==i,onClick={onSource(i)},label={Label(name,14,color=if(source==i) ink else muted,lines=2)})
            }
        }
        LibraryCategories(tab, onTab, onRefresh)
        HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable private fun SelectionHeader(vm:LibraryModel,selection:String,searching:Boolean,addSongs:(()->Unit)?){
    Row(Modifier.fillMaxWidth().padding(end=8.dp),verticalAlignment=Alignment.CenterVertically) {
        if(!searching) Action(I.ArrowBack,"Voltar"){vm.selection=null}
        Label(selection,23,weight=FontWeight.Bold,lines=2,
            modifier=Modifier.weight(1f).padding(start=if(searching) 16.dp else 0.dp).semantics { heading() })
        if(addSongs!=null){
            Action(I.Add,"Adicionar músicas",lilac,click=addSongs)
            Action(I.DeleteOutline,"Excluir playlist"){vm.show("deleteList")}
        }
    }
}

@Composable private fun LibraryGroupRow(group:Group,playlist:Boolean,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().clickable(onClick=onClick).padding(horizontal=16.dp,vertical=9.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
        val cover=group.tracks.firstOrNull()
        val app=LocalContext.current.applicationContext as? Ouvira
        val profile=app?.profiles?.active?.id
        val image by produceState<File?>(null,profile,group.title,cover?.id,playlist){
            value=if(playlist && app!=null && profile!=null) withContext(Dispatchers.IO) {
                app.mixImage(profile,group.title).takeIf { it.isFile }
            } else null
        }
        if(image!=null) AsyncImage(image,null,Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)),contentScale=ContentScale.Crop)
        else if(cover!=null) Cover(cover,Modifier.size(52.dp))
        else Box(Modifier.size(52.dp).background(tray,RoundedCornerShape(12.dp)),Alignment.Center){Icon(I.QueueMusic,null,tint=lilac)}
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
            Label(group.title,16,weight=FontWeight.Bold,lines=2)
            Label(numberSongs(group.tracks.size),13,muted)
        }
        Icon(I.ChevronRight,null,tint=muted)
    }
}

@Composable private fun LibraryEmpty(vm:LibraryModel,status:String,libraryEmpty:Boolean,query:String,selection:String?,tab:Section,
    searching:Boolean,addSongs:(()->Unit)?,clearSearch:()->Unit){
    when {
        status.isNotEmpty()->LibraryNotice(I.LibraryMusic,"Lendo suas músicas…")
        searching && query.isNotBlank()->LibraryNotice(I.SearchOff,"Nenhum resultado para “${query.trim()}”",
            if(selection!=null) "Tente outro termo nesta coleção." else "Tente outro termo ou mude o filtro da biblioteca.",
            announce=true){TextButton(clearSearch){Text("Limpar busca")}}
        searching && libraryEmpty->LibraryNotice(I.Search,"A biblioteca está vazia","Adicione músicas para começar a buscar."){
            TextButton({vm.go("sources")}){Text("Gerenciar pastas")}
        }
        addSongs!=null->LibraryNotice(I.QueueMusic,"Nenhuma música nesta coleção"){
            FilledTonalButton(addSongs){Text("Adicionar músicas")}
        }
        selection!=null->LibraryNotice(I.QueueMusic,"Nenhuma música nesta coleção","Confira os filtros da biblioteca.")
        tab==Section.LIKES->LibraryNotice(I.FavoriteBorder,"Nenhuma favorita","Toque no coração para guardar suas favoritas.")
        tab==Section.RECENT->LibraryNotice(I.History,"Nenhuma reprodução recente","As músicas que você ouvir vão aparecer aqui.")
        tab==Section.SAVED->LibraryNotice(I.DownloadDone,"Nenhuma música offline","As músicas do celular e as baixadas do Drive aparecem aqui.")
        else->LibraryNotice(I.LibraryMusic,"Nenhuma música encontrada.",
            if(libraryEmpty) "Confira as pastas da sua biblioteca." else "Confira os filtros da biblioteca."){
            if(libraryEmpty && tab!=Section.FOLDERS) TextButton({vm.go("sources")}){Text("Gerenciar pastas")}
        }
    }
}
fun numberSongs(count:Int)=if(count==1)"1 música" else "$count músicas"

@OptIn(ExperimentalLayoutApi::class)
@Composable fun TripRow(vm:LibraryModel,tracks:List<Song>){
    var missing by remember(tracks){mutableStateOf<List<Song>?>(null,referentialEqualityPolicy())}
    LaunchedEffect(tracks){missing=withContext(Dispatchers.Default){ tracks.filterNot { it.offline } }}
    Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically){
        FlowRow(Modifier.weight(1f),horizontalArrangement=Arrangement.spacedBy(8.dp),itemVerticalAlignment=Alignment.CenterVertically){
            val pending=missing
            if(pending!=null){
                Label("${tracks.size-pending.size} de ${tracks.size} offline",13,muted,lines=2)
                if(pending.isNotEmpty()) TextButton({vm.trip(pending)}){Text("Baixar ${pending.size} restantes")}
            }
        }
        Action(I.PlayCircle,"Reproduzir lista",lilac,32){vm.play(tracks,0)}
    }
}
@Composable private fun EmptyLibrary(vm: LibraryModel) {
    val app = vm.app
    val profileId = app.profiles.active.id
    val familyRevision by remember(app) { FamilyGate.revision(app) }.collectAsStateWithLifecycle()
    val protected = remember(app, profileId, familyRevision) { FamilyGate.isProtected(app, profileId) }
    val actions = LocalActions.current

    fun addMusic(action: () -> Unit) {
        if (app.profiles.active.id == profileId && !FamilyGate.isProtected(app, profileId)) action()
    }

    LibraryWelcome(
        profileId = profileId,
        canAddMusic = !protected,
        onFolder = { addMusic(actions.tree) },
        onFiles = { addMusic(actions.docs) },
        onDrive = { addMusic { vm.show("driveInfo") } },
        onPrivacy = { vm.go("about") }
    )
}
