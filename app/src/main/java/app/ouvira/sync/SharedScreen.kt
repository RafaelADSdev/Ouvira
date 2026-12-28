package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SharedScreen(vm:LibraryModel, onBack:()->Unit) {
    val scope=rememberCoroutineScope()
    val library by vm.library.collectAsStateWithLifecycle()
    var link by remember { mutableStateOf<LinkedCloud?>(null) }
    var groups by remember { mutableStateOf(emptyList<OrgGroup>()) }
    var active by remember { mutableStateOf<OrgGroup?>(null) }
    var rows by remember { mutableStateOf(emptyList<SharedHeader>()) }
    var preview by remember { mutableStateOf<SharedSelection?>(null) }
    var pending by remember { mutableStateOf<SharedHeader?>(null) }
    var source by remember { mutableStateOf(emptyList<String>()) }
    var name by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val selection=preview
    val group=active
    val publisher=source.isNotEmpty()
    val matches=remember(selection,library) { selection?.match(library).orEmpty() }
    fun back() {
        if (selection!=null) { preview=null;source=emptyList() }
        else if(group!=null) { active=null;rows=emptyList();name="" }
        else onBack()
        notice=""
    }
    BackHandler(enabled=group!=null) { if(!busy) back() }
    fun run(work:suspend ()->Unit) {
        if(busy) return
        busy=true
        notice=""
        scope.launch {
            try { work() }
            catch(e:CancellationException) { throw e }
            catch(e:CloudFailure) { preview=null;source=emptyList();rows=emptyList();notice=e.explanation }
            catch(_:IllegalArgumentException) { notice="Confira o nome e as faixas. Use até 500 músicas, sem links ou dados privados." }
            catch(_:Exception) { notice="Não foi possível concluir. Confira sua conexão e atualize o grupo." }
            finally { busy=false }
        }
    }
    fun refresh()=run {
        groups=emptyList()
        val c=linkedCloud(vm)
        link=c
        if(c==null) notice="Entre e vincule este aparelho em Sincronização."
        else groups=OrgLink(c.profile,c.device,c::call).list()
    }
    fun open(g:OrgGroup)=run {
        val list=SharedGroup(requireNotNull(link),g.id).list()
        active=g; rows=list
    }
    LaunchedEffect(Unit){ refresh() }
    Column(Modifier.fillMaxSize()) {
        Top("Seleções compartilhadas") { if (!busy) back() }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(notice.isNotEmpty()) Text(notice,Modifier.padding(16.dp),color=MaterialTheme.colorScheme.primary)
        LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(20.dp,8.dp,20.dp,LocalPlayerInset.current+28.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(group==null) {
                item {
                    Text("Meus grupos",style=MaterialTheme.typography.headlineSmall)
                    Text("Compartilhe uma seleção da sua fila. Cada pessoa usa as próprias músicas autorizadas.")
                    if(link==null && !busy) Button({vm.go("sync")}) { Text("Abrir sincronização") }
                    if(link!=null) OutlinedButton({vm.go("organizations")},enabled=!busy){ Text("Gerenciar grupos") }
                    TextButton({refresh()},enabled=!busy) { Text("Atualizar grupos") }
                }
                items(groups,key={it.id}) { g ->
                    OutlinedButton({open(g)},Modifier.fillMaxWidth(),enabled=!busy){ Text(g.name) }
                }
            } else {
                val api=SharedGroup(requireNotNull(link),group.id)
                item { Text(group.name,style=MaterialTheme.typography.titleLarge) }
                if(selection==null) {
                    item {
                        Text("Publicar a fila atual · ${vm.queue.size} faixas")
                        OutlinedTextField(name,{name=it.take(64)},Modifier.fillMaxWidth(),label={Text("Nome da seleção")},singleLine=true)
                        Button({run {
                            val ids=vm.queue.toList()
                            preview=SharedSelection.from(name,ids,library){ vm.app.permits(it) }
                            source=ids
                        }},enabled=!busy && name.isNotBlank() && vm.queue.size in 1..500){ Text("Revisar antes de publicar") }
                        TextButton({open(group)},enabled=!busy) { Text("Atualizar seleções") }
                        if(rows.isEmpty() && !busy) Text("Nenhuma seleção disponível neste grupo.")
                    }
                    items(rows,key={it.id}) { row ->
                        Column {
                            OutlinedButton({run { preview=api.get(row.id) }},Modifier.fillMaxWidth(),enabled=!busy){
                                Text(row.name+" · "+row.count+" faixas"+if(row.mine)" · sua" else "")
                            }
                            if(row.canRemove) TextButton({pending=row},enabled=!busy) { Text("Remover publicação") }
                        }
                    }
                } else {
                    item {
                        Text(selection.name,style=MaterialTheme.typography.titleLarge)
                        if(publisher) {
                            Text("O grupo receberá a ordem, o título, artista, álbum e duração de cada faixa. Os arquivos permanecem com você.")
                            Button({run {
                                val latest=SharedSelection.from(selection.name,source,vm.library.value){vm.app.permits(it)}
                                if(latest.tracks!=selection.tracks) {notice="A biblioteca mudou. Revise a seleção.";return@run}
                                api.publish(selection)
                                preview=null;source=emptyList();name=""
                                rows=api.list()
                                notice="Seleção publicada."
                            }},enabled=!busy){Text("Confirmar publicação")}
                        } else {
                            Text("${matches.count{it!=null}} de ${matches.size} correspondências únicas. Ao tocar, a fila anterior ficará em Sessões salvas.")
                            Button({run {
                                val fresh=api.get(selection.id)
                                val playable=fresh.match(vm.library.value)
                                if(fresh!=selection || playable.any { it==null || !vm.app.permits(it) || (!it.offline && !vm.app.online()) }) {
                                    notice="Alguma faixa está indisponível. A fila foi preservada.";return@run
                                }
                                val controller=checkNotNull(vm.controller)
                                val previous=controller.captureQueue()
                                if(previous!=null) vm.dao.saveSession(SavedSession(syncId(),"Antes da seleção",System.currentTimeMillis(),previous))
                                vm.play(playable.filterNotNull(),0)
                            }},enabled=!busy && matches.none {it==null}){ Text("Confirmar e tocar") }
                        }
                        TextButton({back()},enabled=!busy) { Text("Voltar ao grupo") }
                    }
                    items(selection.tracks.size) { i ->
                        val song=selection.tracks[i]
                        Text("${i+1}. ${song.title} · ${song.artist}")
                        if(!publisher && matches[i]==null) Text("Ausente ou ambígua",color=MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    pending?.let { row ->
        AlertDialog(onDismissRequest={pending=null},title={Text("Remover “${row.name}”?")},
            text={Text("O grupo perderá acesso à publicação. As músicas locais serão mantidas.")},
            confirmButton={TextButton({pending=null;run {
                val api=SharedGroup(requireNotNull(link),requireNotNull(group).id)
                api.remove(row.id);rows=api.list()
            }}){Text("Remover")}},
            dismissButton={TextButton({pending=null}){Text("Cancelar")}})
    }
}
