package app.ouvira

import app.ouvira.songactions.SongActionId
import app.ouvira.songactions.SongActionsSheet
import app.ouvira.libraryui.PlaylistSongsSheet

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import java.util.UUID
import android.net.Uri
import androidx.media3.common.MediaItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun Sheets(vm:LibraryModel,p:Panel,current:Song?,byId:Map<String,Song>,o:Options) {
    val app=vm.app
    val action=LocalActions.current
    val close={vm.panel=null}
    val lists by vm.lists.collectAsStateWithLifecycle()
    if (p.type == "addListSongs") {
        val playlist = lists.firstOrNull { it.name == p.key }
        if (playlist != null) PlaylistSongsSheet(vm, playlist, close)
        return
    }
    val song=byId[p.key] ?: current
    val sheet=rememberModalBottomSheetState(skipPartiallyExpanded=true)
    ModalBottomSheet(onDismissRequest=close,sheetState=sheet,containerColor=MaterialTheme.colorScheme.surfaceContainer){
        when(p.type){
            "menu"->MoreMenu(vm)
            "queue"->QueuePanel(vm,byId)
            "lyrics"->if(current!=null)Lyrics(vm,current)
            else->Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom=20.dp).imePadding()){
                fun option(change:(Options)->Options){app.change(change);close()}
                when(p.type){
                    "theme"->ThemeOptions(o.skin) { skin -> option { old -> old.copy(skin = skin) } }
                    "start"->Section.entries.forEach {ItemRow(I.Home,it.title,highlight=it==o.start){option { old->old.copy(start=it) }}}
                    "offline"->OfflineRule.entries.forEach {ItemRow(I.CloudOff,ruleName(it),highlight=it==o.offline){option {old->old.copy(offline=it)}}}
                    "deletion"->DeleteRule.entries.forEach {ItemRow(I.DeleteOutline,deletion(it),highlight=it==o.delete){option {old->old.copy(delete=it)}}}
                    "eq"->EqualizerPanel(vm,o)
                    "timer"->{
                        SheetTitle("Parar de tocar")
                        val now by app.playback.timer.collectAsStateWithLifecycle()
                        listOf(10,15,30,45,60,90).forEach {min->
                            ItemRow(I.Timer,"$min minutos"){app.playback.timer.value=System.currentTimeMillis()+min*60000;close()}
                        }
                        if(now>0) ItemRow(I.TimerOff,"Cancelar temporizador","Programado para "+java.text.SimpleDateFormat("HH:mm",LocalConfiguration.current.locales[0]).format(java.util.Date(now)),true){
                            app.playback.timer.value=0;close()
                        }
                    }
                    "driveInfo"->{
                        SheetTitle("Google Drive")
                        Label("Cada pessoa usa a própria conta Google. No piloto, a sincronização de pastas está disponível para e-mails convidados.",
                            14,muted,modifier=Modifier.padding(horizontal=20.dp,vertical=6.dp),lines=5)
                        ItemRow(I.AudioFile,"Escolher arquivos","Abra o Drive no seletor do Android e escolha as músicas.",true){close();action.docs()}
                        ItemRow(I.CloudSync,"Sincronizar uma pasta","A autorização do Google permite ler e baixar todos os arquivos da conta. O Ouvira consulta as pastas que você escolher e preserva os originais."){close();action.connect()}
                    }
                    "disconnect"->Confirm("Desconectar o Drive?","A sincronização será interrompida. Os downloads continuarão no celular.","Desconectar",close){
                        vm.task {
                            app.files.disconnectDrive()
                            vm.message("Drive desconectado. As cópias locais foram mantidas.")
                        };close()
                    }
                    "remove"->Confirm("Remover da biblioteca?","Os arquivos serão preservados.","Remover",close){
                        vm.task { vm.app.files.forgetSource(p.key) };close()
                    }
                    "deleteCopy"->if(song!=null)Confirm("Apagar a cópia local?","“${song.title}” será removida do celular. O original do Drive será preservado.","Apagar",close){
                        vm.task { app.files.removeCopy(song) };close()
                    }
                    "deleteList"->Confirm("Excluir playlist?","As músicas continuarão na biblioteca.","Excluir",close){
                        vm.selection?.let {vm.task {vm.dao.deleteMix(it);app.mixImage(app.profiles.active.id,it).delete()}};vm.selection=null;close()
                    }
                    "song"->if(song!=null) SongMenu(vm,song,close)
                    "list"->{
                        SheetTitle("Adicionar à playlist")
                        ItemRow(I.Add,"Criar playlist",highlight=true){vm.panel=Panel("newList",p.key)}
                        lists.forEach { l->ItemRow(I.QueueMusic,l.name,numberSongs(l.ids.size)){
                            vm.task {vm.dao.edit(l.name){ it+p.key };vm.message("Salva em ${l.name}.")};close()
                        }}
                    }
                    "newList"->{
                        var name by remember { mutableStateOf("") }
                        SheetTitle("Nova playlist")
                        OutlinedTextField(name,{name=it.take(64)},Modifier.fillMaxWidth().padding(horizontal=20.dp),singleLine=true,label={Text("Nome da playlist")})
                        val clean=name.trim()
                        val available=clean.isNotEmpty() && (lists.map { it.name }+listOf("Mais ouvidas","Top 100 do ano","Adicionadas recentemente")).none { it.equals(clean,true) }
                        Button({vm.task {vm.dao.edit(clean){ if(p.key.isEmpty()) it else it+p.key }};close()},Modifier.padding(20.dp).fillMaxWidth(),enabled=available){Text("Criar playlist")}
                    }
                }
            }
        }
    }
}
@Composable
private fun ThemeOptions(active: Skin, select: (Skin) -> Unit) {
    val systemDark = isSystemInDarkTheme()
    SheetTitle("Tema")
    Column(Modifier.selectableGroup()) {
        Skin.entries.forEach { skin ->
            val selected = skin == active
            val colors = remember(skin, systemDark) { skinColors(skin, systemDark) }
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected = selected, role = Role.RadioButton) { select(skin) }
                    .heightIn(min = 52.dp)
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(32.dp).background(colors.surface, CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(Modifier.size(14.dp).background(colors.primary, CircleShape))
                }
                Label(
                    skin.title, 16, if (selected) lilac else ink, FontWeight.SemiBold,
                    modifier = Modifier.weight(1f), lines = 2
                )
                if (selected) Icon(I.Check, contentDescription = null, tint = lilac)
            }
        }
    }
}

@Composable private fun SheetTitle(title:String) {
    Label(title,22,weight=FontWeight.ExtraBold,modifier=Modifier.padding(start=20.dp,bottom=14.dp,end=16.dp),lines=2)
}
@Composable private fun Confirm(title:String,desc:String,yes:String,no:()->Unit,confirm:()->Unit){
    SheetTitle(title)
    Label(desc,15,muted,modifier=Modifier.padding(horizontal=20.dp),lines=5)
    Row(Modifier.padding(18.dp).fillMaxWidth(),horizontalArrangement=Arrangement.End) {
        TextButton(no){Text("Cancelar")};Button(confirm){Text(yes)}
    }
}
@Composable private fun SongMenu(vm:LibraryModel,s:Song,close:()->Unit){
    val actions=LocalActions.current
    val owner=vm.app.profiles.active
    val familyRevision by remember(vm.app){FamilyGate.revision(vm.app)}.collectAsStateWithLifecycle()
    val canEditCover=!remember(vm.app,owner.id,familyRevision){FamilyGate.isProtected(vm.app,owner.id)}
    val name=vm.selection
    val mixes by vm.lists.collectAsStateWithLifecycle()
    val playlistName=name?.takeIf { vm.tab==Section.LISTS && mixes.any { it.name==name } }
    SongActionsSheet(
        song=s,
        isCurrent=vm.isCurrent(s.id),
        canEditCover=canEditCover,
        playlistName=playlistName,
    ){ id->
        when(id){
            SongActionId.PLAY_NEXT->{
                if(vm.queue.isEmpty())vm.play(listOf(s),0) else vm.controller?.addMediaItem(vm.index+1,MediaItem.Builder().setMediaId(s.id).build())
                close()
            }
            SongActionId.ADD_TO_PLAYLIST->vm.panel=Panel("list",s.id)
            SongActionId.TOGGLE_FAVORITE->{
                vm.task { vm.dao.like(s.id) };close()
            }
            SongActionId.TRACK_RADIO->vm.openRadio(s.id)
            SongActionId.ADD_TO_QUEUE_END->{
                if(vm.queue.isEmpty())vm.play(listOf(s),0) else vm.controller?.addMediaItem(MediaItem.Builder().setMediaId(s.id).build())
                close()
            }
            SongActionId.LYRICS->vm.show("lyrics")
            SongActionId.TIMER->vm.show("timer")
            SongActionId.EDIT_INFO->vm.editTrack(s.id)
            SongActionId.COVER->{
                if(!FamilyGate.isProtected(vm.app,vm.app.profiles.active.id)){close();actions.cover(s.id)}
            }
            SongActionId.DOWNLOAD->{close();vm.trip(listOf(s))}
            SongActionId.REMOVE_FROM_PLAYLIST->{
                playlistName?.let { vm.task { vm.dao.edit(it){ list->list-s.id } } };close()
            }
            SongActionId.REMOVE_DOWNLOAD->vm.panel=Panel("deleteCopy",s.id)
        }
    }
}
@Composable private fun QueuePanel(vm:LibraryModel,byId:Map<String,Song>){
    val queue=vm.queue
    var expanded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<Checkpoint?>(null) }
    Row(Modifier.fillMaxWidth().padding(start=20.dp,end=8.dp),verticalAlignment=Alignment.CenterVertically) {
        Label("Fila de reprodução",22,weight=FontWeight.ExtraBold,modifier=Modifier.weight(1f),lines=2)
        Box {
            Action(I.MoreVert,"Opções da fila") { expanded=true }
            DropdownMenu(expanded,{expanded=false}) {
                DropdownMenuItem(text={Text("Salvar fila atual")},enabled=queue.isNotEmpty(),onClick={
                    expanded=false
                    saving=vm.controller?.captureQueue()
                    if(saving==null)vm.message("Não foi possível capturar a fila atual.")
                })
                DropdownMenuItem(text={Text("Minhas filas")},onClick={
                    expanded=false
                    vm.go("multiQueue")
                })
            }
        }
    }
    saving?.let { checkpoint ->
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest={saving=null},
            title={Text("Salvar fila atual")},
            text={OutlinedTextField(name,{name=it.take(40)},Modifier.fillMaxWidth(),label={Text("Nome da fila")},singleLine=true)},
            confirmButton={
                Button(enabled=name.isNotBlank(),onClick={
                    val session=SavedSession(UUID.randomUUID().toString(),name.trim(),System.currentTimeMillis(),checkpoint)
                    saving=null
                    vm.task {
                        vm.dao.saveSession(session)
                        vm.message("Fila salva em Minhas filas.")
                    }
                }){Text("Salvar")}
            },
            dismissButton={TextButton(onClick={saving=null}){Text("Cancelar")}},
        )
    }
    LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.75f),state=rememberLazyListState(vm.index.coerceAtLeast(0))){
        itemsIndexed(queue){i,id->
            val s=byId[id]
            Row(Modifier.fillMaxWidth().clickable {
                if(s!=null && !s.offline && !vm.app.online())vm.message("Sem internet.")
                else vm.controller?.apply { seekToDefaultPosition(i);prepare();play() }
            }.padding(start=18.dp,top=7.dp,bottom=7.dp),verticalAlignment=Alignment.CenterVertically){
                if(s!=null)Cover(s,Modifier.size(42.dp))
                Label(s?.title ?: "Indisponível",15,if(vm.index==i)lilac else ink,FontWeight.Bold,Modifier.weight(1f).padding(start=9.dp))
                if(i>0)Action(I.ArrowUpward,"Mover para cima",size=19){vm.controller?.moveMediaItem(i,i-1)}
                if(i<queue.lastIndex)Action(I.ArrowDownward,"Mover para baixo",size=19){vm.controller?.moveMediaItem(i,i+1)}
                Action(I.Close,"Remover da fila",muted,19){vm.controller?.removeMediaItem(i);if(queue.size==1)vm.panel=null}
            }
        }
    }
}
@Composable private fun EqualizerPanel(vm:LibraryModel,base:Options){
    val owner=remember(vm){vm.app.profiles.active}
    val selection by owner.sound.state.collectAsStateWithLifecycle()
    val expected=selection
    val o=expected.options(base)
    fun update(change:(Options)->Options) {
        if(owner===vm.app.profiles.active) owner.sound.equalize(expected,base,change) { vm.app.change(it) }
    }
    val bands by vm.app.playback.bands.collectAsStateWithLifecycle()
    val range by vm.app.playback.range.collectAsStateWithLifecycle()
    SheetTitle("Equalizador")
    if(expected.tuning!=null) Label(expected.target?.label.orEmpty(),14,lilac,
        modifier=Modifier.padding(horizontal=20.dp),lines=2)
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth().padding(horizontal=18.dp,vertical=6.dp)) {
        OutlinedButton(onClick={expanded=true},modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp)) {
            Icon(I.Tune,null,Modifier.size(20.dp))
            Text(o.eqPreset.label,Modifier.weight(1f).padding(horizontal=12.dp),textAlign=TextAlign.Start)
            Icon(I.KeyboardArrowDown,null)
        }
        DropdownMenu(expanded,{expanded=false},modifier=Modifier.widthIn(min=220.dp).heightIn(max=340.dp)) {
            EqPreset.entries.forEach { preset->
                if(preset==EqPreset.ROCK) HorizontalDivider()
                DropdownMenuItem(text={Text(preset.label)},onClick={
                    expanded=false
                    update { it.copy(eqPreset=preset) }
                },trailingIcon={if(preset==o.eqPreset) Icon(I.Check,null,tint=lilac)})
            }
        }
    }
    val levels=o.eqLevels(bands,range)
    if(bands.isEmpty())Label("Inicie uma música para acessar as bandas disponíveis neste aparelho.",15,muted,modifier=Modifier.padding(20.dp),lines=5)
    bands.forEachIndexed { i,freq->
        val level=levels[i]
        var value by remember(level,o.eqPreset,freq){mutableFloatStateOf(level.toFloat())}
        Row(Modifier.padding(horizontal=18.dp),verticalAlignment=Alignment.CenterVertically){
            Label(if(freq>=1000)"${freq/1000f} kHz" else "$freq Hz",12,muted,modifier=Modifier.width(68.dp))
            Slider(value,{value=it},Modifier.weight(1f).semantics { contentDescription="$freq Hz" },
                valueRange=range.first.toFloat()..range.last.toFloat(),onValueChangeFinished={
                    val gain=value.toInt()
                    update { old->old.adjustBand(bands,range,i,gain) }
                })
            Label("%.1f dB".format(value/100f),12,lilac,modifier=Modifier.width(66.dp),align=TextAlign.End)
        }
    }
    TextButton({update { it.copy(eqPreset=EqPreset.FLAT) }},Modifier.padding(start=15.dp)){Text("Restaurar padrão")}
    if(vm.stack.lastOrNull()!="sound")ItemRow(I.Speaker,"Áudio e filas","Configurar por saída"){vm.go("sound")}
}
@Composable private fun Lyrics(vm:LibraryModel,s:Song){
    val actions=LocalActions.current
    val rawLines by produceState(emptyList<Lyric>(),s.id,s.lyrics) {
        value=withContext(Dispatchers.IO) { runCatching {
            if(s.lyrics.isEmpty())emptyList() else vm.app.contentResolver.openInputStream(Uri.parse(s.lyrics))
                ?.bufferedReader()?.use { parseLyrics(it.readText()) }.orEmpty()
        }.getOrDefault(emptyList()) }
    }
    var offset by remember(s.id){mutableLongStateOf(lyricOffset(vm.app,s.id))}
    val lines=remember(rawLines,offset){applyLyricOffset(rawLines,offset)}
    SheetTitle("Letra • ${s.title}")
    ItemRow(I.Lyrics,"Escolher arquivo LRC",if(lines.isEmpty())"Use uma letra com marcações de tempo." else "",true){
        actions.lyric(s.id)
    }
    if(lines.isEmpty())return
    LyricOffsetControls(s.id){offset=it}
    val list=rememberLazyListState()
    var index by remember {mutableIntStateOf(0)}
    LaunchedEffect(lines){
        while(isActive){
            index=lines.indexOfLast { it.time<=(vm.controller?.currentPosition ?: 0) }
            delay(240)
        }
    }
    LaunchedEffect(index) {list.animateScrollToItem((index-1).coerceAtLeast(0))}
    LazyColumn(Modifier.fillMaxHeight(.6f),state=list) {
        itemsIndexed(lines){ i,line->
            Label(line.line,22,if(i==index)lilac else muted,FontWeight.Bold,
                Modifier.fillMaxWidth().clickable {vm.controller?.seekTo(line.time)}.padding(horizontal=20.dp,vertical=9.dp),lines=6)
        }
    }
}
