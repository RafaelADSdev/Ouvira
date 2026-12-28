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
import android.net.Uri
import androidx.media3.common.MediaItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun Sheets(vm:LibraryModel,p:Panel,current:Song?,byId:Map<String,Song>,o:Options) {
    val app=vm.app
    val action=LocalActions.current
    val close={vm.panel=null}
    val lists by vm.lists.collectAsStateWithLifecycle()
    val song=byId[p.key] ?: current
    val sheet=rememberModalBottomSheetState(skipPartiallyExpanded=true)
    ModalBottomSheet(onDismissRequest=close,sheetState=sheet,containerColor=MaterialTheme.colorScheme.surfaceContainer){
        when(p.type){
            "queue"->QueuePanel(vm,byId)
            "lyrics"->if(current!=null)Lyrics(vm,current)
            else->Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom=20.dp).imePadding()){
                fun option(change:(Options)->Options){app.change(change);close()}
                when(p.type){
                    "menu"->{
                        ItemRow(I.CloudSync,"Conta Ouvira"){vm.go("account")}
                        ItemRow(I.AccountCircle,"Perfis locais",app.profiles.list()[app.profiles.active.id].orEmpty()){vm.go("profiles")}
                        ItemRow(I.Settings,"Configurações"){vm.go("settings")}
                        ItemRow(I.Groups,"Grupos e permissões"){vm.go("groups")}
                        ItemRow(I.Search,"Integrações e busca","Músicas, listas e pendências"){vm.go("discover")}
                        if(!FamilyGate.isProtected(app,app.profiles.active.id))
                            ItemRow(I.Mic,"Reconhecer música","Comparar com faixas deste aparelho"){vm.go("recognize")}
                        ItemRow(I.PlaylistAdd,"Importar playlists"){vm.go("imports")}
                        ItemRow(I.Celebration,"Festa local"){vm.go("party")}
                        ItemRow(I.Devices,"Ouvira Connect"){vm.go("connect")}
                        ItemRow(I.Speaker,"Áudio e filas"){vm.go("sound")}
                        ItemRow(I.Bookmarks,"Sessões salvas"){vm.go("sessions")}
                        ItemRow(I.FolderOpen,"Pastas e contas"){vm.go("sources")}
                        ItemRow(I.LibraryMusic,"Gerenciar biblioteca","Backup, edições e duplicatas"){vm.go("manageLibrary")}
                        ItemRow(I.Storage,"Armazenamento e nuvens"){vm.go("storage")}
                        ItemRow(I.Download,"Downloads"){vm.go("downloads")}
                        ItemRow(I.Sync,"Atualizar biblioteca"){close();vm.task {app.files.sync();vm.message("Biblioteca atualizada.")}}
                        ItemRow(I.Bedtime,"Temporizador"){vm.show("timer")}
                    }
                    "theme"->Skin.entries.forEach { ItemRow(I.Palette,skinName(it),highlight=it==o.skin){option { old->old.copy(skin=it) }} }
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
                        vm.task { vm.dao.forget(p.key) };close()
                    }
                    "deleteCopy"->if(song!=null)Confirm("Apagar a cópia local?","“${song.title}” será removida do celular. O original do Drive será preservado.","Apagar",close){
                        vm.task { app.files.removeCopy(song) };close()
                    }
                    "deleteList"->Confirm("Excluir playlist?","As músicas continuarão na biblioteca.","Excluir",close){
                        vm.selection?.let {vm.task {vm.dao.deleteMix(it)}};vm.selection=null;close()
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
    SheetTitle(s.title)
    ItemRow(if(s.favorite)I.Favorite else I.FavoriteBorder,if(s.favorite)"Remover das favoritas" else "Favoritar"){
        vm.task { vm.dao.like(s.id) };close()
    }
    ItemRow(I.Radio,"Rádio da faixa"){vm.openRadio(s.id)}
    ItemRow(I.PlaylistAdd,"Adicionar à playlist"){ vm.panel=Panel("list",s.id) }
    ItemRow(I.Edit,"Editar informações"){vm.editTrack(s.id)}
    if(!FamilyGate.isProtected(vm.app,vm.app.profiles.active.id)) ItemRow(I.Image,if(s.art.isBlank()) "Escolher capa" else "Trocar capa"){close();actions.cover(s.id)}
    val name=vm.selection
    val mixes by vm.lists.collectAsStateWithLifecycle()
    if(vm.tab==Section.LISTS && name!=null && mixes.any {it.name==name}){
        ItemRow(I.RemoveCircleOutline,"Remover de $name"){vm.task {vm.dao.edit(name){ it-s.id }};close()}
    }
    ItemRow(I.QueueMusic,"Tocar a seguir"){
        if(vm.queue.isEmpty())vm.play(listOf(s),0) else vm.controller?.addMediaItem(vm.index+1,MediaItem.Builder().setMediaId(s.id).build())
        close()
    }
    ItemRow(I.AddToQueue,"Adicionar ao fim da fila"){
        if(vm.queue.isEmpty())vm.play(listOf(s),0) else vm.controller?.addMediaItem(MediaItem.Builder().setMediaId(s.id).build())
        close()
    }
    if(s.cloud && !s.offline)ItemRow(I.Download,"Baixar no celular"){close();vm.trip(listOf(s))}
    if(s.managed && s.offline)ItemRow(I.DeleteOutline,"Remover download"){vm.panel=Panel("deleteCopy",s.id)}
    if(vm.isCurrent(s.id)){
        ItemRow(I.Lyrics,"Letra sincronizada"){vm.show("lyrics")}
        ItemRow(I.Timer,"Temporizador"){vm.show("timer")}
    }
}
@Composable private fun QueuePanel(vm:LibraryModel,byId:Map<String,Song>){
    SheetTitle("Fila de reprodução")
    val queue=vm.queue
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
