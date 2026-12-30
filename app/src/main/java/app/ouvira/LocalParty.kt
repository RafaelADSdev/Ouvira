package app.ouvira

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
    fun guest(label: String): String? {
        val name = label.trim()
        if (name.isBlank()) return "Digite um apelido."
        if (names.values.any { it.equals(name, true) }) return "Esse apelido já está em uso."
        val person = id()
        change(PartyChange.Join(person), person)?.let { return it }
        names = names + (person to name)
        actor = person
        return null
    }
    fun change(value:PartyChange,by:String=actor,allowed:(PartyItem)->Boolean={false}):String? {
        val now=System.currentTimeMillis()
        val result=party.apply(PartyCommand(id(),by,party.epoch,now+15000,value),now,allowed)
        party=result.party
        return result.refusal?.message
    }
}

private enum class PartyDialog { PEOPLE, GUEST, MODE, HELP, END }

@Composable
internal fun LocalPartyScreen(vm: LibraryModel) {
    val room = vm.party
    val index by vm.library.collectAsStateWithLifecycle()
    fun available(request: PartyItem) = index.byId[request.track]?.takeIf {
        it.source == request.source && vm.app.permits(it) && (it.offline || vm.app.online())
    }

    key(room) {
        LocalPartyContent(room, index, vm::back, vm::message,
            allowed = { available(it) != null },
            end = {
                vm.party = LocalParty(room.host)
                vm.back()
            },
            play = { order ->
                val tracks = order.mapNotNull(::available)
                val player = vm.controller
                if (!room.party.live(System.currentTimeMillis()) || player == null || tracks.size != order.size) {
                    vm.message("Confira o player, a conexão e as músicas disponíveis.")
                } else vm.task {
                    player.captureQueue()?.let {
                        vm.dao.saveSession(SavedSession(UUID.randomUUID().toString(),
                            "Antes da festa", System.currentTimeMillis(), it))
                    }
                    vm.play(tracks, 0)
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun LocalPartyContent(
    room: LocalParty, index: LibraryIndex, back: () -> Unit, message: (String) -> Unit,
    allowed: (PartyItem) -> Boolean, end: () -> Unit, play: (List<PartyItem>) -> Unit
) {
    val party = room.party
    val host = room.actor == room.host
    val waiting = remember(party) { party.items.filter { it.status == PartyItemStatus.WAITING } }
    val order = remember(party) { party.upcoming() }
    val count = waiting.size + order.size
    var queue by rememberSaveable { mutableStateOf(count > 0) }
    var search by rememberSaveable(room.actor) { mutableStateOf("") }
    var dialog by remember { mutableStateOf<PartyDialog?>(null) }
    val close: () -> Unit = { dialog = null }
    val focus = LocalFocusManager.current
    val results = remember(index, search) {
        val term = search.folded()
        if (term.isEmpty()) index.songs else index.songs.filter { term in it.searchText }
    }
    val libraryList = rememberLazyListState()
    val queueList = rememberLazyListState()

    fun showDialog(target: PartyDialog) {
        focus.clearFocus()
        dialog = target
    }
    fun send(action: PartyChange) {
        val error = room.change(action, allowed = allowed)
        if (error != null) message(error)
        else if (action is PartyChange.Request) {
            focus.clearFocus()
            message(if (room.party.items.last().status == PartyItemStatus.WAITING)
                "Pedido enviado para aprovação." else "Música adicionada à fila.")
        }
    }

    Column(Modifier.fillMaxSize().padding(bottom = LocalPlayerInset.current)) {
        PartyToolbar(host, back, ::showDialog)
        LazyColumn(
            state = if (queue) queueList else libraryList,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(bottom = 20.dp)
        ) {
            item {
                if (room.names.size == 1 && count == 0) {
                    Label("Passe o celular para cada pessoa pedir músicas e votar.", 14, muted,
                        modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp), lines = 3)
                }
                ParticipantBar(room) { showDialog(it) }
            }
            stickyHeader {
                PrimaryTabRow(selectedTabIndex = if (queue) 1 else 0, containerColor = base) {
                    Tab(!queue, { queue = false }, text = {
                        Label("Pedir música", 15, if (queue) muted else lilac, FontWeight.Bold)
                    })
                    Tab(queue, { focus.clearFocus(); queue = true }, text = {
                        Label("Fila ($count)", 15, if (queue) lilac else muted, FontWeight.Bold)
                    })
                }
            }
            if (queue) {
                item {
                    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        val mode = modes.getValue(party.settings.mode)
                        if (host) {
                            TextButton(onClick = { showDialog(PartyDialog.MODE) }) {
                                Text(mode)
                                Icon(I.ExpandMore, null, Modifier.size(20.dp))
                            }
                            if (order.isNotEmpty()) Button(onClick = { play(order) }) {
                                Icon(I.PlayArrow, null)
                                Text("Tocar fila")
                            }
                        } else Label(mode, 14, muted)
                    }
                    if (host && order.isNotEmpty()) Label(
                        "A fila anterior fica salva em Minhas filas. A reprodução entra no seu histórico.",
                        13, muted, modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 12.dp), lines = 5
                    )
                    if (count == 0) {
                        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(I.QueueMusic, null, Modifier.size(40.dp), tint = lilac)
                            Label("A fila está vazia", 18, weight = FontWeight.Bold, modifier = Modifier.padding(vertical = 10.dp))
                            FilledTonalButton(onClick = { queue = false }) { Text("Escolher uma música") }
                        }
                    }
                }
                if (waiting.isNotEmpty()) {
                    item { QueueHeading("Aguardando aprovação") }
                    items(waiting, key = { it.id }) { request ->
                        PartyRequest(room, request, index.byId[request.track], ::send)
                    }
                }
                if (order.isNotEmpty()) {
                    item { QueueHeading("Na fila") }
                    items(order, key = { it.id }) { request ->
                        PartyRequest(room, request, index.byId[request.track], ::send, Modifier.animateItem())
                    }
                }
            } else {
                item {
                    PartySearch(search) { search = it }
                }
                if (results.isEmpty()) item {
                    Label(if (index.songs.isEmpty()) "Adicione músicas à biblioteca para começar."
                        else "Nenhuma música encontrada. Tente outro nome ou artista.",
                        15, muted, modifier = Modifier.padding(20.dp), lines = 4)
                }
                items(results, key = { "song:" + it.id }) { song ->
                    Row(
                        Modifier.fillMaxWidth().clickable(onClickLabel = "Pedir música") {
                            send(PartyChange.Request(UUID.randomUUID().toString(), song.source, song.id))
                        }.padding(horizontal = 18.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        Cover(song, Modifier.size(48.dp), 10)
                        Column(Modifier.weight(1f)) {
                            Label(song.title, 15, weight = FontWeight.Bold, lines = 2)
                            Label(song.artist, 13, muted)
                        }
                        Icon(I.Add, null, Modifier.background(lilac.copy(alpha = .12f), CircleShape).padding(6.dp), tint = lilac)
                    }
                }
            }
        }
    }

    when (dialog) {
        PartyDialog.PEOPLE -> PartyChoices("Quem está com o celular?", close) {
            TextButton(onClick = { showDialog(PartyDialog.GUEST) }) { Text("Novo convidado") }
            room.names.forEach { (id, name) ->
                PartyChoice(name, room.actor == id) { room.choose(id); close() }
            }
        }
        PartyDialog.GUEST -> GuestDialog(room, close)
        PartyDialog.MODE -> PartyChoices("Como organizar a fila?", close) {
            modes.forEach { (mode, name) ->
                val hint = when (mode) {
                    PartyMode.DEMOCRATIC -> "As mais votadas vêm primeiro."
                    PartyMode.COLLABORATIVE -> "Vale a ordem dos pedidos."
                    PartyMode.JUKEBOX -> "Uma música por pessoa a cada rodada."
                    PartyMode.DJ -> "O anfitrião aprova os novos pedidos."
                }
                PartyChoice(name, party.settings.mode == mode, hint) { room.mode(mode); close() }
            }
        }
        PartyDialog.HELP -> AlertDialog(onDismissRequest = close, title = { Text("Como funciona") },
            text = { Text("Passe o celular de mão em mão. Cada pessoa escolhe um apelido, pede músicas e vota na fila.\n\n" +
                "Cada convidado pode ter até ${party.settings.perPerson} pedidos na lista. Só o anfitrião organiza e toca a fila. Novos votos não mudam a reprodução em andamento.\n\n" +
                "A festa dura até 12 horas e termina se o app sair da memória.", Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = close) { Text("Entendi") } })
        PartyDialog.END -> AlertDialog(onDismissRequest = close, title = { Text("Encerrar a festa?") },
            text = { Text("Os pedidos, votos e apelidos serão apagados. A música que está tocando vai continuar.") },
            dismissButton = { TextButton(onClick = close) { Text("Cancelar") } },
            confirmButton = { TextButton(onClick = { close(); end() }) { Text("Encerrar", color = MaterialTheme.colorScheme.error) } })
        null -> Unit
    }
}

@Composable
private fun PartyToolbar(host: Boolean, back: () -> Unit, showDialog: (PartyDialog) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Action(I.ArrowBack, "Voltar", click = back)
        Label("Festa local", 24, weight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
        Box {
            Action(I.MoreVert, "Opções da festa") { menu = true }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Como funciona") }, leadingIcon = { Icon(I.HelpOutline, null) },
                    onClick = { menu = false; showDialog(PartyDialog.HELP) })
                if (host) {
                    DropdownMenuItem(text = { Text("Organizar fila") }, leadingIcon = { Icon(I.Sort, null) },
                        onClick = { menu = false; showDialog(PartyDialog.MODE) })
                    DropdownMenuItem(text = { Text("Encerrar festa", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(I.StopCircle, null, tint = MaterialTheme.colorScheme.error) },
                        onClick = { menu = false; showDialog(PartyDialog.END) })
                }
            }
        }
    }
}

@Composable
private fun ParticipantBar(room: LocalParty, showDialog: (PartyDialog) -> Unit) {
    val first = room.names.size == 1
    val action = if (first) "Novo convidado" else "Trocar"
    val largeText = LocalDensity.current.fontScale >= 1.2f
    Surface(
        onClick = { showDialog(if (first) PartyDialog.GUEST else PartyDialog.PEOPLE) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!largeText) Icon(I.Person, null, tint = lilac)
            Column(Modifier.weight(1f)) {
                Label("Você é", 12, muted)
                Label(room.names.getValue(room.actor), 15, weight = FontWeight.Bold, lines = 2)
                if (largeText) Label(action, 14, lilac, FontWeight.Bold, lines = 2)
            }
            if (!largeText) Label(action, 14, lilac, FontWeight.Bold)
            Icon(if (first) I.PersonAdd else I.ExpandMore, null, Modifier.size(20.dp), tint = lilac)
        }
    }
}

@Composable
private fun PartySearch(query: String, update: (String) -> Unit) {
    val surface = MaterialTheme.colorScheme.surfaceContainer
    val focus = LocalFocusManager.current
    TextField(query, update, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        singleLine = true, shape = RoundedCornerShape(18.dp),
        placeholder = { Label("Buscar música ou artista", 15, muted) },
        leadingIcon = { Icon(I.Search, null, tint = muted) },
        trailingIcon = if (query.isEmpty()) null else ({ Action(I.Close, "Limpar busca") { update("") } }),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        colors = TextFieldDefaults.colors(focusedContainerColor = surface, unfocusedContainerColor = surface,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
}

@Composable
private fun QueueHeading(text: String) {
    Label(text, 17, weight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp), lines = 2)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PartyRequest(
    room: LocalParty, request: PartyItem, song: Song?, send: (PartyChange) -> Unit, modifier: Modifier = Modifier
) {
    val party = room.party
    val vote = party.votes[request.id]?.get(room.actor)
    val votes = party.score(request.id)
    val pending = request.status == PartyItemStatus.WAITING
    val name = room.names[request.by].orEmpty()
    val voteCount = if (votes == 1) "1 voto" else "$votes votos"
    val largeText = LocalDensity.current.fontScale >= 1.3f
    val voted = vote?.up == true
    @Composable fun VoteButton() {
        FilledTonalButton(
            onClick = { send(PartyChange.Vote(request.id, (vote?.seq ?: 0) + 1, !voted)) },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            colors = if (voted) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
        ) { Text(if (voted) "Retirar voto" else "Votar") }
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (song != null) Cover(song, Modifier.size(44.dp), 10)
            Column(Modifier.weight(1f)) {
                Label(song?.title ?: "Faixa indisponível", 15, weight = FontWeight.Bold, lines = 2)
                Label(if (pending) name else "$name · $voteCount", 13, muted, lines = 2)
            }
            if (!pending && !largeText) VoteButton()
        }
        if (!pending && largeText) VoteButton()
        if (pending && room.actor == room.host) {
            FlowRow(Modifier.align(Alignment.End)) {
                TextButton(onClick = { send(PartyChange.Decide(request.id, false)) }) { Text("Recusar") }
                FilledTonalButton(onClick = { send(PartyChange.Decide(request.id, true)) }) { Text("Aprovar") }
            }
        }
    }
}

@Composable
private fun PartyChoices(title: String, close: () -> Unit, choices: @Composable () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) { choices() } },
        confirmButton = { TextButton(onClick = close) { Text("Cancelar") } })
}

@Composable
private fun PartyChoice(label: String, selected: Boolean, hint: String? = null, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = choose)
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null)
        Column {
            Label(label, 15, weight = FontWeight.Bold, lines = 3)
            if (hint != null) Label(hint, 13, muted, lines = 4)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GuestDialog(room: LocalParty, close: () -> Unit) {
    val nickname = rememberTextFieldState()
    val name = nickname.text.toString()
    var error by remember(name) { mutableStateOf<String?>(null) }
    val duplicate = room.names.values.any { it.equals(name.trim(), true) }
    val warning = if (duplicate) "Esse apelido já está em uso." else error
    fun join() {
        if (name.isBlank() || duplicate) return
        error = room.guest(name)
        if (error == null) close()
    }
    AlertDialog(onDismissRequest = close, title = { Text("Novo convidado") },
        text = {
            OutlinedTextField(state = nickname, modifier = Modifier.fillMaxWidth(),
                lineLimits = TextFieldLineLimits.SingleLine,
                inputTransformation = InputTransformation.maxLength(24),
                label = { Text("Apelido") }, isError = warning != null,
                supportingText = if (warning != null) { { Text(warning) } } else null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { join() })
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancelar") } },
        confirmButton = { Button(onClick = ::join, enabled = name.isNotBlank() && !duplicate) { Text("Entrar") } })
}
