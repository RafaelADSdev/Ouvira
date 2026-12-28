package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Consent(val text:String,val button:String,val action:SyncAction)

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun SyncScreen(vm:LibraryModel) {
    val center=remember(vm){SyncCenter(vm)}
    val scope=rememberCoroutineScope()
    val sessions by remember(vm){vm.dao.sessions()}.collectAsStateWithLifecycle(emptyList())
    val index by vm.library.collectAsStateWithLifecycle()
    var state by remember {mutableStateOf(CloudPanel())}
    var busy by remember {mutableStateOf(false)}
    var loaded by remember {mutableStateOf(false)}
    var consent by remember {mutableStateOf<Consent?>(null)}
    var expanded by remember {mutableStateOf<String?>(null)}
    var name by remember {mutableStateOf("Principal")}
    val tv=isTelevision()
    var label by remember {mutableStateOf(if(tv)"TV" else "Android")}
    var tab by remember {mutableIntStateOf(0)}
    fun execute(action:SyncAction) {
        if(busy)return
        busy=true
        scope.launch {
            try {
                val result=center.perform(action)
                if(state.link!=result.link || !result.signedIn) {tab=0;expanded=null}
                state=result
                if(action is SyncAction.Upload || action is SyncAction.Delete)tab=0
            } finally {busy=false;loaded=true}
        }
    }
    LaunchedEffect(center){execute(SyncAction.Reload)}
    val link=state.link
    val docs=state.view.documents
    val pending=state.view.pending
    val profile=state.profiles.firstOrNull {it.id==link?.profile}
    val localName=remember {vm.app.profiles.list()[vm.app.profiles.active.id]}
    Column(Modifier.fillMaxSize()) {
        Top("Sincronização",vm::back)
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(contentPadding=PaddingValues(bottom=LocalPlayerInset.current+24.dp)) {
            item {
                Column(Modifier.padding(horizontal=20.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Label("Neste aparelho · $localName",14,muted)
                    if(state.note.isNotEmpty())Text(state.note,color=lilac)
                    if(loaded && !state.signedIn) {
                        Text("Conta Ouvira",style=MaterialTheme.typography.headlineSmall)
                        Text("Entre para levar filas a outro aparelho. Como visitante, você continua com suas sessões locais.",color=muted)
                        Row {
                            Button(onClick={if(vm.stack.getOrNull(vm.stack.size-2)=="account")vm.back() else vm.go("account")}){Text("Abrir conta")}
                            if(state.note.isNotEmpty())TextButton(onClick={execute(SyncAction.Reload)}){Text("Tentar de novo")}
                        }
                    }
                    if(state.signedIn && link==null) {
                        Text("Vincular aparelho",style=MaterialTheme.typography.headlineSmall)
                        Text("Escolha o mesmo perfil da conta nos dois aparelhos. O vínculo permite consultar as filas que você enviar.",color=muted)
                        OutlinedTextField(label,{label=it.take(40)},Modifier.fillMaxWidth(),label={Text("Nome do aparelho")},singleLine=true)
                    }
                    if(link!=null) {
                        Text(profile?.name.orEmpty(),style=MaterialTheme.typography.headlineSmall)
                        Text("Envie somente as filas que escolher. O áudio fica na origem. Cada aparelho procura as músicas na própria biblioteca.",color=muted)
                        Button(enabled=!busy,onClick={execute(SyncAction.Refresh)}) {Text("Sincronizar")}
                    }
                }
            }
            if(state.signedIn && link==null) {
                items(state.profiles,key={it.id}) { p->
                    ItemRow(I.PersonOutline,p.name,"Vincular a este perfil") {
                        if(!busy && label.isNotBlank())consent=Consent("Vincular $label a ${p.name}?","Vincular",SyncAction.Bind(p.id,"Principal",label.trim()))
                    }
                }
                item {
                    Column(Modifier.padding(horizontal=20.dp)) {
                        OutlinedTextField(name,{name=it.take(40)},Modifier.fillMaxWidth(),singleLine=true,label={Text("Novo perfil da conta")})
                        TextButton(enabled=!busy && name.isNotBlank() && label.isNotBlank(),onClick={
                            consent=Consent("Criar $name e vincular $label?","Criar e vincular",SyncAction.Bind(null,name.trim(),label.trim()))
                        }){Text("Criar e vincular")}
                    }
                }
            }
            if(link!=null) {
                items(pending,key={"op:"+it.op}) { edit->
                    Column(Modifier.padding(horizontal=20.dp,vertical=8.dp)) {
                        val what=edit.body?.name ?: "Exclusão"
                        if(edit.conflict) {
                            Text("$what · Outra versão na conta",color=lilac)
                            Text("A sessão original deste aparelho continua salva. Escolha como resolver a alteração pendente.")
                            if(edit.body!=null)TextButton(enabled=!busy,onClick={execute(SyncAction.Resolve(edit,true))}){Text("Enviar como nova fila")}
                            TextButton(enabled=!busy,onClick={execute(SyncAction.Resolve(edit,false))}){Text("Manter versão da conta")}
                        } else {
                            Text("$what · Envio pendente",color=lilac)
                            TextButton(enabled=!busy,onClick={
                                consent=Consent("Parar de tentar este envio? Se o servidor já recebeu a versão, ela continuará na conta.","Parar tentativas",SyncAction.Resolve(edit,false))
                            }){Text("Parar tentativas")}
                        }
                    }
                }
                item {
                    PrimaryScrollableTabRow(selectedTabIndex=tab,edgePadding=12.dp) {
                        listOf("Na conta","Enviar","Aparelhos").forEachIndexed { i,title->
                            Tab(selected=tab==i,onClick={tab=i;expanded=null},text={Text(title)})
                        }
                    }
                }
                when(tab) {
                    0->{
                        if(docs.isEmpty())item { HintLine("Nenhuma fila na conta. Escolha uma sessão em Enviar.") }
                        items(docs,key={it.id}) { doc->
                            val queue=requireNotNull(doc.body)
                            ItemRow(Icons.AutoMirrored.Rounded.QueueMusic,queue.name,"${queue.items.size} faixas · Versão ${doc.version}") {
                                expanded=if(expanded==doc.id)null else doc.id
                            }
                            if(expanded==doc.id) {
                                key(doc,index) {
                                    val matches by produceState<List<Song?>?>(null,doc,index){
                                        value=withContext(Dispatchers.Default){queue.match(index)}
                                    }
                                    val missing=matches?.mapIndexedNotNull { i,s-> if(s==null)queue.items[i].title else null }
                                    Column(Modifier.padding(horizontal=20.dp)) {
                                        Text(when {
                                            missing==null->"Procurando músicas…"
                                            missing.isEmpty()->"Todas as faixas foram encontradas."
                                            else->"${missing.size} sem correspondência única · "+missing.take(3).joinToString()
                                        },color=muted)
                                        TextButton(enabled=!busy && missing?.isEmpty()==true,onClick={
                                            consent=Consent("Salvar ${queue.name} neste aparelho? A fila em reprodução não muda.","Salvar cópia",SyncAction.Copy(doc))
                                        }){Text("Copiar para Sessões salvas")}
                                        TextButton(enabled=!busy && pending.none { it.id==doc.id },onClick={
                                            consent=Consent("Excluir ${queue.name} da conta em todos os aparelhos? Cópias locais serão mantidas.","Excluir da conta",SyncAction.Delete(doc))
                                        }){Text("Excluir da conta",color=MaterialTheme.colorScheme.error)}
                                    }
                                }
                            }
                        }
                    }
                    1->{
                        item { ItemRow(I.Bookmarks,"Sessões salvas","Salve a fila atual antes de enviar"){if(vm.stack.getOrNull(vm.stack.size-2)=="sessions")vm.back() else vm.go("sessions")} }
                        items(sessions,key={it.id}) { row->
                            ItemRow(I.CloudUpload,row.name,"${row.queue.ids.size} faixas"){expanded=if(expanded==row.id)null else row.id}
                            if(expanded==row.id) {
                                val notice="A conta receberá o nome da fila, títulos, artistas, álbuns, durações, ordem, posição e modos de reprodução."
                                Column(Modifier.padding(horizontal=20.dp)) {
                                    TextButton(enabled=!busy && pending.isEmpty(),onClick={
                                        consent=Consent("Enviar ${row.name}? $notice","Enviar",SyncAction.Upload(row,null))
                                    }){Text("Enviar como nova fila")}
                                    docs.filter { it.body?.name==row.name }.forEach { doc->
                                        TextButton(enabled=!busy && pending.isEmpty(),onClick={
                                            consent=Consent("Substituir a versão ${doc.version} de ${row.name} na conta? $notice","Atualizar",SyncAction.Upload(row,doc))
                                        }){Text("Atualizar versão ${doc.version} · ${doc.id.take(6)}")}
                                    }
                                }
                            }
                        }
                    }
                    else->items(state.devices,key={it.id}) { d->
                        val here=d.id==link.device
                        val detail=if(d.revoked)"Revogado" else if(here)"Neste aparelho · Desvincular" else "Revogar vínculo"
                        ItemRow(I.Devices,d.label,"$detail · ${d.id.take(6)}") {
                            if(!busy && !d.revoked)consent=Consent("Revogar ${d.label}? A sincronização deste vínculo será interrompida. Alterações ainda não enviadas serão descartadas. As sessões locais permanecem.","Revogar",SyncAction.Revoke(d.id))
                        }
                    }
                }
            }
        }
    }
    consent?.let { ask->
        AlertDialog(onDismissRequest={consent=null},title={Text(ask.button)},text={Text(ask.text)},
            dismissButton={TextButton(onClick={consent=null}){Text("Cancelar")}},
            confirmButton={TextButton(enabled=!busy,onClick={consent=null;execute(ask.action)}){Text(ask.button)}})
    }
}

@Composable private fun HintLine(text:String)=Text(text,Modifier.padding(20.dp),color=muted)
