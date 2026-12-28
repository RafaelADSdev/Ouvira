package app.ouvira

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.access.*
import java.util.UUID

private val modes=mapOf(
    PartyMode.DEMOCRATIC to "Por votos", PartyMode.COLLABORATIVE to "Por chegada",
    PartyMode.JUKEBOX to "Por turnos", PartyMode.DJ to "Com aprovação"
)
internal class LocalParty(val host:String) {
    private fun id()=UUID.randomUUID().toString()
    var party by mutableStateOf(Party(id(),null,host,System.currentTimeMillis()+12*3600000L,
        PartySettings(mode=PartyMode.DEMOCRATIC)))
        private set
    var actor by mutableStateOf(host)
        private set
    var names by mutableStateOf(mapOf(host to "Anfitrião"))
        private set
    fun choose(person:String){if(person in names)actor=person}
    fun mode(value:PartyMode){
        if(actor==host)party=party.copy(settings=party.settings.copy(mode=value))
    }
    fun guest(label:String) {
        val person=id()
        if(label.isBlank() || names.values.any { it.equals(label.trim(),true) })return
        if(change(PartyChange.Join(person),person)==null) {
            names=names+(person to label.trim())
            actor=person
        }
    }
    fun change(value:PartyChange,by:String=actor,allowed:(PartyItem)->Boolean={false}):String? {
        val now=System.currentTimeMillis()
        val result=party.apply(PartyCommand(id(),by,party.epoch,now+15000,value),now,allowed)
        party=result.party
        return result.refusal?.message
    }
}

@Composable internal fun LocalPartyScreen(vm:LibraryModel) {
    val room=vm.party
    val party=room.party
    val index by vm.library.collectAsStateWithLifecycle()
    val host=room.actor==room.host
    var search by remember { mutableStateOf("") }
    var guest by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    val songs=remember(search,index) {
        val term=search.folded()
        index.songs.asSequence().filter { term in it.searchText }.take(40).toList()
    }
    fun available(request:PartyItem)=index.byId[request.track]?.takeIf {
        it.source==request.source && vm.app.permits(it) && (it.offline || vm.app.online())
    }
    fun send(action:PartyChange) {
        room.change(action){available(it)!=null}?.let(vm::message)
    }
    val waiting=party.items.filter { it.status==PartyItemStatus.WAITING }
    val order=party.upcoming()
    Column {
        Top("Festa local",vm::back)
        LazyColumn(Modifier.fillMaxWidth().imePadding(),contentPadding=PaddingValues(bottom=LocalPlayerInset.current+20.dp)) {
            item {
                Column(Modifier.padding(horizontal=18.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text("Passe o aparelho para escolher músicas e votar. Os apelidos são livres. A festa fica aberta por até 12 horas enquanto o app estiver em memória.",color=muted)
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        room.names.forEach { (id,name)-> FilterChip(room.actor==id,{room.choose(id)},{Text(name)}) }
                        TextButton(onClick={adding=!adding}){Text("Novo convidado")}
                    }
                    if(adding) Row {
                        OutlinedTextField(guest,{guest=it.take(24)},Modifier.weight(1f),singleLine=true,label={Text("Apelido")})
                        TextButton(onClick={room.guest(guest);guest="";adding=false},enabled=guest.isNotBlank() && room.names.values.none {it.equals(guest.trim(),true)}){Text("Entrar")}
                    }
                    if(host)Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        modes.forEach { (mode,name)->FilterChip(party.settings.mode==mode,{room.mode(mode)},{Text(name)}) }
                    }
                    if(host && order.isNotEmpty()){
                        Text("A fila anterior ficará salva em Sessões. A reprodução entra no histórico deste perfil.",color=muted)
                        Button(onClick={
                            val tracks=order.mapNotNull(::available)
                            val player=vm.controller
                            if(!party.live(System.currentTimeMillis()) || player==null || tracks.size!=order.size) {
                                vm.message("Confira o player, a conexão e as músicas disponíveis.")
                            } else vm.task {
                                player.captureQueue()?.let { vm.dao.saveSession(SavedSession(UUID.randomUUID().toString(),
                                    "Antes da festa",System.currentTimeMillis(),it)) }
                                vm.play(tracks,0)
                            }
                        }){Text("Tocar fila da festa")}
                    }
                    if(host)TextButton(onClick={vm.party=LocalParty(room.host);search="";guest="";adding=false}){Text("Encerrar e limpar pedidos")}
                    Text("Pedidos · "+modes.getValue(party.settings.mode),style=MaterialTheme.typography.titleMedium)
                    if(waiting.isEmpty() && order.isEmpty()) Text("Procure uma faixa abaixo para começar.",color=muted)
                }
            }
            items(waiting+order,key={it.id}) { request->
                val song=index.byId[request.track]
                val vote=party.votes[request.id]?.get(room.actor)
                Column(Modifier.padding(horizontal=18.dp,vertical=6.dp)) {
                    Text(song?.title ?: "Faixa indisponível",maxLines=1)
                    Text(room.names[request.by].orEmpty()+" · "+party.score(request.id)+" voto(s)",color=muted)
                    if(request.status==PartyItemStatus.WAITING) {
                        if(host) Row {
                            TextButton(onClick={send(PartyChange.Decide(request.id,true))}){Text("Aprovar")}
                            TextButton(onClick={send(PartyChange.Decide(request.id,false))}){Text("Recusar")}
                        } else Text("Aguardando aprovação",color=muted)
                    } else TextButton(onClick={send(PartyChange.Vote(request.id,(vote?.seq ?: 0)+1,vote?.up!=true))}){
                        Text(if(vote?.up==true)"Retirar voto" else "Votar")
                    }
                }
            }
            item { OutlinedTextField(search,{search=it},Modifier.fillMaxWidth().padding(horizontal=18.dp),singleLine=true,label={Text("Buscar na biblioteca")}) }
            items(songs,key={"song:"+it.id}) { song->
                ItemRow(I.Add,song.title,song.artist){
                    send(PartyChange.Request(UUID.randomUUID().toString(),song.source,song.id))
                }
            }
        }
    }
}
