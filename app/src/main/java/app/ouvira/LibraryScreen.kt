package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.io.File
import coil3.compose.AsyncImage
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.text.BasicTextField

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
    if(song.cloud && song.art.isEmpty()){
        val app=LocalContext.current.applicationContext as? Ouvira
        LaunchedEffect(app,song.id,song.revision,song.local) {
            app?.files?.loadCloudCover(song.id,song.revision)
        }
    }
    val colors=palettes[(song.album+song.title).hashCode().ushr(1)%palettes.size]
    Box(mod.clip(RoundedCornerShape(rounded.dp))) {
        Canvas(Modifier.matchParentSize()){
            val w=size.width
            drawRect(Brush.linearGradient(listOf(Color(colors.first),Color(colors.second))))
            val sun=Offset(.67f*w,.33f*w)
            drawCircle(Color(0xffffecc6),w*.177f,sun)
            repeat(5){i->
                val path=Path().apply{
                    moveTo(0f,(.45f+i*.075f)*w)
                    cubicTo(.36f*w,(.21f+i*.08f)*w,.62f*w,(.89f+i*.035f)*w,w,(.43f+i*.083f)*w)
                    lineTo(w,w);lineTo(0f,w);close()
                }
                drawPath(path,Color(0xff11102d).copy(alpha=.18f+i*.07f))
            }
        }
        if(song.art.isNotEmpty())AsyncImage(File(song.art),null,Modifier.matchParentSize(),contentScale=ContentScale.Crop)
    }
}
@Composable fun Bars(){
    val t=rememberInfiniteTransition(label="Áudio")
    val v by t.animateFloat(0f,1f,infiniteRepeatable(tween(580),RepeatMode.Reverse),label="Ritmo")
    val tint=lilac
    Canvas(Modifier.size(22.dp).semantics {contentDescription="Tocando"}) {
        listOf(.2f+v*.33f,.83f-v*.4f,.4f+.36f*v,.5f-.32f*v).forEachIndexed { i,a->
            val x=size.width*(i*.23f+.15f)
            drawLine(tint,Offset(x,size.height*(.5f-a/2)),Offset(x,size.height*(.5f+a/2)),2.4.dp.toPx(),StrokeCap.Round)
        }
    }
}
@Composable fun SongRow(song:Song,selected:Boolean,playing:Boolean,more:()->Unit,click:()->Unit){
    Row(Modifier.fillMaxWidth().clickable(onClick=click).padding(start=20.dp,end=4.dp).heightIn(min=69.dp),
        verticalAlignment=Alignment.CenterVertically) {
        Cover(song,Modifier.size(52.dp))
        Column(Modifier.weight(1f).padding(horizontal=12.dp,vertical=6.dp)) {
            Label(song.title,16,if(selected)lilac else ink,FontWeight.Bold)
            Row(verticalAlignment=Alignment.CenterVertically){
                val (icon,desc)=when{ !song.cloud-> I.PhoneAndroid to "Celular";song.offline -> I.DownloadDone to "Baixada";else-> I.CloudQueue to "Drive"}
                Icon(icon,desc,tint=if(song.cloud && song.offline)lilac else muted,modifier=Modifier.size(14.dp))
                Label(song.artist,13,muted,modifier=Modifier.padding(start=4.dp))
            }
        }
        if(selected && playing) Bars() else if(song.duration>0) Label(millisText(song.duration),12,muted)
        Action(I.MoreVert,"Opções de ${song.title}",muted,21,more)
    }
}

@Composable private fun BrandHeader(vm:LibraryModel) {
    val focus=remember { FocusRequester() }
    Row(Modifier.fillMaxWidth().padding(start=18.dp,end=5.dp).heightIn(min=62.dp),verticalAlignment=Alignment.CenterVertically){
        if(vm.searching){
            Action(I.ArrowBack,"Voltar"){vm.query="";vm.searching=false}
            BasicTextField(vm.query,{vm.query=it},Modifier.weight(1f).focusRequester(focus),
                textStyle=LocalTextStyle.current.copy(fontFamily=manrope,fontSize=17.sp,color=ink),
                singleLine=true,cursorBrush=SolidColor(lilac),decorationBox={ field->
                    if(vm.query.isEmpty())Label("Buscar na biblioteca",16,muted)
                    field()
                })
            if(vm.query.isNotBlank())Action(I.Close,"Limpar busca"){vm.query=""}
            LaunchedEffect(Unit){ focus.requestFocus() }
        }else{
            Mark(30)
            Label("Ouvira",22,weight=FontWeight.ExtraBold,modifier=Modifier.weight(1f).padding(start=7.dp))
            Action(I.GraphicEq,"Ouvira DJ",lilac){vm.go("dj")}
            Action(I.Leaderboard,"Minha escuta"){vm.go("listening")}
            Action(I.Search,"Buscar músicas"){vm.searching=true}
            Action(I.MoreVert,"Mais opções"){vm.show("menu")}
        }
    }
}

@Composable fun LibraryScreen(vm:LibraryModel,o:Options,rows:List<Song>){
    val sources by vm.sources.collectAsStateWithLifecycle()
    val status by vm.app.files.status.collectAsStateWithLifecycle()
    val content by vm.content.collectAsStateWithLifecycle()
    val tracks=content.songs
    val mixes by vm.lists.collectAsStateWithLifecycle()
    val scroll=rememberLazyListState()
    val atTop by remember(scroll){derivedStateOf { scroll.firstVisibleItemIndex==0 }}
    val tabs=rememberLazyListState()
    LaunchedEffect(vm.tab){tabs.animateScrollToItem((vm.tab.ordinal-1).coerceAtLeast(0))}
    LaunchedEffect(vm.selection,vm.tab,vm.query,vm.source){ scroll.scrollToItem(0) }
    BackHandler(vm.selection!=null || vm.searching){
        if(vm.selection!=null)vm.selection=null else {vm.searching=false;vm.query=""}
    }
    Column {
        BrandHeader(vm)
        if(status.isNotEmpty()){
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            Label(status,12,muted,modifier=Modifier.padding(horizontal=20.dp,vertical=4.dp))
        }
        if(rows.isEmpty() && sources.isEmpty() && !vm.searching){ Welcome(vm); return@Column }
        val selection=vm.selection
        if(selection==null) {
            AnimatedVisibility(!vm.searching && atTop) {
                Label("Biblioteca",34,weight=FontWeight.ExtraBold,modifier=Modifier.padding(start=20.dp,top=9.dp,bottom=8.dp))
            }
            if(o.separate) Row(Modifier.padding(horizontal=20.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                listOf("Todas","Celular","Drive").forEachIndexed { i,name->
                    FilterChip(vm.source==i,onClick={vm.source=i},label={Text(name)})
                }
            }
            LazyRow(Modifier.fillMaxWidth(),state=tabs,horizontalArrangement=Arrangement.spacedBy(25.dp),contentPadding=PaddingValues(horizontal=20.dp)){
                items(Section.entries.toList()){ t->
                    val active=vm.tab==t
                    Column(Modifier.clickable { vm.tab=t }.heightIn(min=48.dp).padding(top=12.dp)
                        .semantics { selected=active },horizontalAlignment=Alignment.Start){
                        Label(t.title,16,if(active)lilac else muted,FontWeight.Bold)
                        Spacer(Modifier.height(9.dp))
                        if(active) Box(Modifier.width(29.dp).height(3.dp).background(lilac,CircleShape))
                    }
                }
            }
            HorizontalDivider(color=muted.copy(alpha=.16f),modifier=Modifier.padding(horizontal=20.dp))
        } else Row(verticalAlignment=Alignment.CenterVertically) {
            Action(I.ArrowBack,"Voltar"){vm.selection=null}
            Label(selection,23,weight=FontWeight.Bold,modifier=Modifier.weight(1f))
            if(vm.tab==Section.LISTS && mixes.any { it.name==selection })
                Action(I.DeleteOutline,"Excluir playlist"){vm.show("deleteList")}
        }
        LazyColumn(Modifier.fillMaxSize(),state=scroll,contentPadding=PaddingValues(top=8.dp,bottom=18.dp+LocalPlayerInset.current)){
            if(vm.tab==Section.LISTS && selection==null)item {
                ItemRow(I.Tune,"Playlists por regras","Atualizadas com a sua biblioteca"){vm.go("smartlists")}
                ItemRow(I.PlaylistAdd,"Importar e revisar playlists"){vm.go("imports")}
                ItemRow(I.Luggage,"Modo Viagem 2.0","Playlists sempre offline"){vm.go("travel")}
            }
            if(vm.tab==Section.LISTS && selection==null)item { ItemRow(I.Add,"Nova playlist",highlight=true){vm.show("newList")} }
            if(vm.tab==Section.FOLDERS && selection==null)item { ItemRow(I.CreateNewFolder,"Gerenciar pastas",highlight=true){vm.go("sources")} }
            if(selection!=null && tracks.isNotEmpty())item { TripRow(vm,tracks) }
            items(content.groups,key={"group:"+it.title}){group->
                Row(Modifier.fillMaxWidth().clickable { vm.selection=group.title }.padding(horizontal=20.dp,vertical=9.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)){
                    group.tracks.firstOrNull()?.let { Cover(it,Modifier.size(54.dp)) } ?: Box(Modifier.size(54.dp).background(tray,RoundedCornerShape(12.dp)),Alignment.Center){Icon(I.QueueMusic,null,tint=lilac)}
                    Column(Modifier.weight(1f)){
                        Label(group.title,16,weight=FontWeight.Bold)
                        Label(numberSongs(group.tracks.size),13,muted)
                    }
                    Icon(I.ChevronRight,null,tint=muted)
                }
            }
            itemsIndexed(tracks,key={i,s->if(vm.tab==Section.LISTS) "$i:${s.id}" else s.id},contentType={_,_->"song"}){i,s->
                SongRow(s,vm.isCurrent(s.id),vm.playing,{vm.panel=Panel("song",s.id)}){vm.play(tracks,i)}
            }
            if(tracks.isEmpty() && content.groups.isEmpty())item {
                Column(Modifier.fillMaxWidth().padding(28.dp),horizontalAlignment=Alignment.CenterHorizontally){
                    Icon(if(vm.searching) I.SearchOff else I.LibraryMusic,null,Modifier.size(42.dp),tint=lilac)
                    Spacer(Modifier.height(12.dp))
                    Label(when { vm.query.isNotEmpty()->"Nenhum resultado para “${vm.query}”"
                        status.isNotEmpty()->"Lendo suas músicas…"
                        vm.tab==Section.LIKES->"Toque no coração para guardar suas favoritas."
                        vm.tab==Section.LISTS->"Adicione músicas pelo menu de cada faixa."
                        vm.tab==Section.RECENT->"As músicas que você ouvir vão aparecer aqui."
                        else->"Nenhuma música encontrada."},15,muted,lines=4,align=TextAlign.Center)
                    if(!vm.searching && rows.isEmpty())TextButton({vm.go("sources")}){Text("Gerenciar pastas")}
                }
            }
        }
    }
}
fun numberSongs(count:Int)=if(count==1)"1 música" else "$count músicas"

@Composable fun TripRow(vm:LibraryModel,tracks:List<Song>){
    val missing=tracks.filterNot {it.offline}
    Row(Modifier.fillMaxWidth().padding(horizontal=20.dp),verticalAlignment=Alignment.CenterVertically){
        Label("${tracks.size-missing.size} de ${tracks.size} offline",13,muted,modifier=Modifier.weight(1f))
        if(missing.isNotEmpty())TextButton({vm.trip(missing)}){Text("Baixar ${missing.size} restantes")}
        Action(I.PlayCircle,"Reproduzir lista",lilac,32){vm.play(tracks,0)}
    }
}
@Composable private fun Welcome(vm:LibraryModel){
    val a=LocalActions.current
    BoxWithConstraints(Modifier.fillMaxSize()){
        val art=maxHeight.times(.32f).coerceIn(104.dp,224.dp)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight)
            .padding(horizontal=26.dp,vertical=18.dp),horizontalAlignment=Alignment.CenterHorizontally,
            verticalArrangement=Arrangement.Center){
            val tint=lilac
            Canvas(Modifier.size(art)) {
                val r=size.width/2
                drawCircle(Brush.linearGradient(listOf(Color(0xff43376b),Color(0xff191625),Color(0xff504373))),r*.94f)
                repeat(17){ drawCircle(Color.White.copy(alpha=.09f),r*(.48f+it*.026f),style=androidx.compose.ui.graphics.drawscope.Stroke(.7.dp.toPx())) }
                drawCircle(Brush.sweepGradient(listOf(Color.Transparent,tint.copy(alpha=.32f),Color.Transparent,
                    Color.Transparent,tint.copy(alpha=.3f),Color.Transparent)),r*.93f)
                drawCircle(Brush.linearGradient(listOf(Color(0xffffd6ac),Color(0xffc29af9),Color(0xff754acc))),r*.455f)
                drawCircle(Color(0xff181425),r*.075f)
                drawArc(Color(0xffffdcc5),205f,42f,false,Offset(r*.06f,r*.06f),Size(r*1.88f,r*1.88f),
                    style=androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx(),cap=StrokeCap.Round))
            }
            Spacer(Modifier.height(26.dp))
            Label("Sua biblioteca",29,weight=FontWeight.ExtraBold)
            Label("Escolha uma pasta para começar a ouvir suas músicas.",16,muted,modifier=Modifier.widthIn(max=305.dp).padding(top=9.dp,bottom=26.dp),lines=3,align=TextAlign.Center)
            Button(onClick=a.tree,modifier=Modifier.widthIn(max=330.dp).fillMaxWidth().heightIn(min=56.dp)){
                Icon(I.FolderOpen,null);Spacer(Modifier.width(10.dp)); Text("Escolher pasta do celular",fontSize=16.sp)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick={vm.show("driveInfo")},modifier=Modifier.widthIn(max=330.dp).fillMaxWidth().heightIn(min=56.dp)){
                Icon(I.CloudQueue,null);Spacer(Modifier.width(10.dp)); Text("Usar Google Drive",fontSize=16.sp)
            }
            TextButton(a.docs,modifier=Modifier.padding(top=8.dp)){Text("Selecionar arquivos")}
        }
    }
}
