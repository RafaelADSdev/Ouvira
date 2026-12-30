package app.ouvira

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import app.ouvira.tvui.ProfileEntry
import app.ouvira.tvui.TvDialogButton
import app.ouvira.tvui.TvShortcuts
import app.ouvira.tvui.rememberTvFocus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun Player.localQueueIds() = (0 until mediaItemCount).mapNotNull { i ->
    getMediaItemAt(i).takeIf { it.travelOwner!=null }?.mediaId
}.distinct()

internal fun Player.captureQueue():Checkpoint? {
    val index=currentMediaItemIndex
    if(index !in 0 until mediaItemCount)return null
    return Checkpoint(ids=List(mediaItemCount){getMediaItemAt(it).mediaId},current=index,
        position=resumePosition(playbackState,currentPosition),shuffle=shuffleModeEnabled,repeat=repeatMode,localOnlyIds=localQueueIds())
}

internal enum class RestoreMode(val title:String) {
    REPLACE("Restaurar fila e posição"), APPEND("Adicionar ao fim da fila"), TRACK("Retomar só esta faixa")
}

internal fun LibraryModel.restoreSession(saved:SavedSession,mode:RestoreMode) {
    val player=controller ?: return message("Aguarde a conexão com o player.")
    task {
        val index=app.personalIndex()
        val local=saved.queue.localIds(index)
        val target=index.resume(saved.queue)
        val current=target.songs.getOrNull(target.index)
        val expected=saved.queue.ids.getOrNull(saved.queue.current)?.let(index.byId::get)
        if(current==null || current!=expected ||
            (current.id in local && withContext(Dispatchers.IO){ app.profiles.active.travelLocal(current)==null }) || (mode!=RestoreMode.APPEND &&
            if(current.offline) !withContext(Dispatchers.IO){app.files.readable(current.local)}
            else (!app.online() || current.trashed))) {
            message("A faixa salva não está disponível. Sua fila foi mantida.")
            return@task
        }
        val previous=player.captureQueue()
        val items=withContext(Dispatchers.Default) {
            target.songs.map { if(it.id in local) travelRequest(it,app.profiles.active) else MediaItem.Builder().setMediaId(it.id).build() }
        }
        if(previous!=null) {
            dao.saveSession(SavedSession(UUID.randomUUID().toString(),
                "Antes de "+saved.name.take(40),System.currentTimeMillis(),previous))
        }
        if(mode==RestoreMode.APPEND && previous!=null){
            player.addMediaItems(items)
            message("Faixas adicionadas ao fim da fila.")
            return@task
        }
        player.pause()
        if(mode==RestoreMode.TRACK){
            val oldLocal=previous?.localIds(index).orEmpty()
            val rest=previous?.let { queue->queue.ids.drop(queue.current+1) }.orEmpty()
                .mapNotNull { index.byId[it] }.map { if(it.id in oldLocal) travelRequest(it,app.profiles.active) else it.item(app) }
            player.setMediaItems(listOf(items[target.index])+rest,0,target.position)
        } else {
            player.setMediaItems(items,target.index,target.position)
            player.repeatMode=saved.queue.repeat
            player.shuffleModeEnabled=saved.queue.shuffle
        }
        player.prepare()
        message("Fila restaurada. Toque em reproduzir para continuar.")
    }
}

@Composable private fun NameEditor(hint:String,onClose:()->Unit,confirm:(String)->Unit) {
    var input by remember { mutableStateOf("") }
    Column(Modifier.padding(horizontal=20.dp,vertical=8.dp)){
        OutlinedTextField(input,{input=it.take(40)},Modifier.fillMaxWidth(),label={Text(hint)},singleLine=true)
        Row(Modifier.fillMaxWidth().padding(top=6.dp),horizontalArrangement=Arrangement.End){
            TextButton(onClick=onClose){Text("Cancelar")}
            Button(enabled=input.isNotBlank(),onClick={confirm(input.trim());onClose()}){Text("Salvar")}
        }
    }
}

@Composable fun ProfileScreen(vm:LibraryModel) {
    val activity=LocalActivity.current as MainActivity
    val profiles=vm.app.profiles
    var names by remember {mutableStateOf(profiles.list())}
    var unlock by remember {mutableStateOf<String?>(null)}
    val restricted=FamilyGate.isProtected(vm.app,profiles.active.id)
    val isTv=isTelevision()
    // Declared before the PIN screen so the remote returns to where it was.
    val focus=rememberTvFocus("profile:${profiles.active.id}")
    val tvFocus=focus.takeIf { isTv }
    unlock?.let { id->
        ParentPinDialog(vm.app,{unlock=null},{
            unlock=null
            activity.changeProfile(vm,id)
        })
        if(isTv)return
    }
    var create by remember {mutableStateOf(false)}
    var selected by remember {mutableStateOf<String?>(null)}
    val onTop=vm.stack.lastOrNull()=="profiles"
    if(isTv)LaunchedEffect(focus.request,onTop){ if(onTop && !create)focus.restore() }
    Column {
        Top("Perfis locais",vm::back)
        if(create) {
            val editor=remember { FocusRequester() }
            if(isTv)LaunchedEffect(Unit){ withFrameNanos {};runCatching { editor.requestFocus() } }
            Box(Modifier.focusRequester(editor).focusGroup()) {
                NameEditor("Nome",{create=false;if(isTv)focus.move("new")}) { name ->
                    if(names.values.any{it.equals(name,true)})vm.message("Esse nome já está em uso.")
                    else vm.task {
                        withContext(Dispatchers.IO){ profiles.create(name) }
                        names=profiles.list()
                    }
                }
            }
        }
        LazyColumn(contentPadding=PaddingValues(bottom=LocalPlayerInset.current+24.dp)){
            item {
                Label("Cada perfil tem sua biblioteca, filas, favoritos e histórico neste aparelho. Para sair de um perfil protegido, digite o PIN do responsável.",
                    14,muted,modifier=Modifier.padding(horizontal=20.dp,vertical=12.dp),lines=6)
            }
            items(names.keys.toList(),key={it}) { id->
                val current=profiles.active.id==id
                ProfileEntry(tvFocus,"profile:$id",if(current) I.AccountCircle else I.PersonOutline,names.getValue(id),
                    if(current)"Em uso" else "Trocar perfil",current) { if(!current)selected=id }
            }
            item { ProfileEntry(tvFocus,"family",I.Lock,"Controle parental",
                if(restricted)"Perfil protegido" else "PIN, horários e classificação"){vm.go("family")} }
            if(!create && !restricted)item { ProfileEntry(tvFocus,"new",I.PersonAdd,"Novo perfil",highlight=true){create=true} }
            if(isTv)item { TvShortcuts(focus){vm.go(it)} }
            item { ProfileEntry(tvFocus,"account",I.CloudSync,"Conta Ouvira","Acesso separado do Google Drive"){vm.go("account")} }
        }
    }
    selected?.let { id->
        AlertDialog(onDismissRequest={selected=null},title={Text("Entrar em ${names[id]}?")},
            text={Text("O player vai pausar e a sessão atual ficará salva.")},
            dismissButton={TvDialogButton("Cancelar",initial=isTv){selected=null}},
            confirmButton={TvDialogButton("Trocar"){selected=null;if(FamilyGate.isProtected(vm.app,profiles.active.id))unlock=id else activity.changeProfile(vm,id)}})
    }
}
