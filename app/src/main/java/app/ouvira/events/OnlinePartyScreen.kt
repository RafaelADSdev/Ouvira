package app.ouvira

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID

private const val EVENT_POLL_INTERVAL_MS = 5_000L

private data class EventDialog(
    val title: String,
    val body: String,
    val confirm: String,
    val destructive: Boolean = false,
    val action: () -> Unit
)

private fun eventErrorText(error: Throwable): String = when (error) {
    is CloudFailure -> error.explanation
    is IllegalArgumentException -> error.message?.takeIf { it.isNotBlank() } ?: "Dados inválidos. Confira o que foi informado."
    is IOException -> "Conexão interrompida. Verifique a internet e tente novamente."
    else -> "Não foi possível concluir a ação agora. Sua fila pessoal foi preservada."
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun OnlinePartyScreen(vm: LibraryModel, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val libraryIndex by vm.library.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    var api by remember { mutableStateOf<EventApi?>(null) }
    var myProfile by remember { mutableStateOf<String?>(null) }
    var linked by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var loadedRooms by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }

    var rooms by remember { mutableStateOf<List<EventSummary>>(emptyList()) }
    var snapshot by remember { mutableStateOf<EventSnapshot?>(null) }
    var fetchedAtElapsed by remember { mutableLongStateOf(0L) }
    var latestInvite by remember { mutableStateOf<EventInvite?>(null) }

    // Consentimento explícito para escuta coletiva.
    var following by remember { mutableStateOf(false) }
    var queueBackedUpForEvent by remember { mutableStateOf<String?>(null) }
    var followStatus by remember { mutableStateOf("") }

    // Campos do lobby.
    var roomName by remember { mutableStateOf("") }
    var joinCode by remember { mutableStateOf("") }
    var createApproval by remember { mutableStateOf(false) }
    var createPerPerson by remember { mutableIntStateOf(3) }
    var createDurationMinutes by remember { mutableIntStateOf(240) }
    var createMaxUses by remember { mutableIntStateOf(10) }
    var showCreateForm by remember { mutableStateOf(false) }

    // Campos da sala.
    var tab by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var newInviteMinutes by remember { mutableIntStateOf(60) }
    var newInviteMaxUses by remember { mutableIntStateOf(5) }
    var dialog by remember { mutableStateOf<EventDialog?>(null) }

    fun saveSnapshot(next: EventSnapshot) {
        val previous = snapshot?.event
        if (previous?.id == next.event.id && previous.revision > next.event.revision) return
        snapshot = next
        fetchedAtElapsed = SystemClock.elapsedRealtime()
        next.createdInvite?.let { latestInvite = it }
    }

    suspend fun ensureClient(): EventApi? {
        val cloud = linkedCloud(vm)
        if (cloud == null) {
            api = null
            myProfile = null
            linked = false
            snapshot = null
            following = false
            return null
        }
        val current = api
        val client = if (current != null && myProfile == cloud.profile) current else {
            EventApi { method, body -> cloud.call(method, body) }.also {
                api = it
                myProfile = cloud.profile
            }
        }
        linked = true
        return client
    }

    fun runAction(block: suspend (EventApi) -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try {
                val client = ensureClient() ?: return@launch
                block(client)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice = eventErrorText(e)
            } finally {
                busy = false
            }
        }
    }

    fun copyCode(code: String) {
        val manager = context.getSystemService(ClipboardManager::class.java)
        if (manager == null) {
            vm.message("Não foi possível copiar o código neste aparelho.")
        } else {
            manager.setPrimaryClip(ClipData.newPlainText("Convite Ouvira", code))
            vm.message("Código copiado.")
        }
    }

    fun refreshRooms() = runAction { client ->
        rooms = client.list()
        loadedRooms = true
    }

    fun leaveRoomLocal() {
        snapshot = null
        latestInvite = null
        following = false
        queueBackedUpForEvent = null
        followStatus = ""
        tab = 0
        search = ""
    }

    val currentFollowing by rememberUpdatedState(following)
    val currentSnapshotState by rememberUpdatedState(snapshot)

    suspend fun applyCollectivePlayback(current: EventSnapshot) {
        if (!currentFollowing) return
        val player = vm.controller
        if (player == null) {
            followStatus = "Conectando ao player…"
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - fetchedAtElapsed
        val directive = EventPlaybackSync.decide(
            following = true,
            snapshot = current,
            elapsedSinceFetchMs = elapsed,
            index = vm.library.value,
            currentSongId = vm.current,
            localPositionMs = player.currentPosition.coerceAtLeast(0L),
            authorized = { vm.app.permits(it) },
            availableNow = { it.offline || vm.app.online() }
        )
        when (directive) {
            CollectiveDirective.Idle -> followStatus = "Aguardando o anfitrião iniciar uma música."
            is CollectiveDirective.Stop -> {
                following = false
                followStatus = directive.reason
                if (current.event.ended) vm.message(directive.reason)
            }
            is CollectiveDirective.Unavailable -> {
                player.pause()
                followStatus = directive.reason
            }
            is CollectiveDirective.PauseAt -> {
                if (vm.current == directive.song.id) {
                    player.pause()
                }
                followStatus = "${directive.reason} (${directive.song.title})"
            }
            is CollectiveDirective.PlayAt -> {
                if (queueBackedUpForEvent != current.event.id) {
                    player.captureQueue()?.let { prev ->
                        vm.dao.saveSession(
                            SavedSession(
                                UUID.randomUUID().toString(),
                                "Antes da festa online",
                                System.currentTimeMillis(),
                                prev
                            )
                        )
                    }
                    queueBackedUpForEvent = current.event.id
                }
                if (!currentFollowing || currentSnapshotState !== current ||
                    !vm.app.permits(directive.song) || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
                if (directive.needsLoad) {
                    val mediaItem = androidx.media3.common.MediaItem.Builder()
                        .setMediaId(directive.song.id)
                        .build()
                    player.setMediaItems(listOf(mediaItem), 0, directive.positionMs)
                    player.prepare()
                    player.play()
                } else {
                    if (directive.needsSeek) player.seekTo(directive.positionMs)
                    if (!vm.playing) {
                        player.prepare()
                        player.play()
                    }
                }
                followStatus = "Acompanhando “${directive.song.title}” (~${millisText(directive.positionMs)})."
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshRooms()
    }

    // Atualização automática leve da sala aberta enquanto estiver ativa.
    val activeEventId = snapshot?.event?.id
    val activeLive = snapshot?.event?.live == true
    LaunchedEffect(activeEventId, activeLive, foreground) {
        if (activeEventId == null || !activeLive || !foreground) return@LaunchedEffect
        while (true) {
            delay(EVENT_POLL_INTERVAL_MS)
            val client = api ?: continue
            try {
                val refreshed = client.get(activeEventId)
                if (currentSnapshotState?.event?.id != activeEventId) break
                saveSnapshot(refreshed)
                if (!refreshed.event.live) break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice = eventErrorText(e)
            }
        }
    }

    // Só um efeito controla o player, inclusive após atualização periódica.
    LaunchedEffect(following, fetchedAtElapsed, foreground) {
        val current = currentSnapshotState
        if (foreground && currentFollowing && current != null &&
            SystemClock.elapsedRealtime() - fetchedAtElapsed <= EVENT_POLL_INTERVAL_MS) {
            try {
                applyCollectivePlayback(current)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                followStatus = "Não foi possível sincronizar o player agora."
            }
        }
    }

    val currentRoom = snapshot
    val listState = remember(activeEventId) { LazyListState() }
    BackHandler(enabled = currentRoom != null) {
        leaveRoomLocal()
        refreshRooms()
    }
    Column(Modifier.fillMaxSize()) {
        Top(
            title = currentRoom?.event?.name ?: "Festa online",
            back = {
                if (currentRoom != null) {
                    leaveRoomLocal()
                    refreshRooms()
                } else {
                    onBack()
                }
            }
        )
        if (busy && linked != null) LinearProgressIndicator(Modifier.fillMaxWidth())

        LazyColumn(
            state = listState,
            modifier = Modifier.align(Alignment.CenterHorizontally)
                .widthIn(max = 600.dp).fillMaxWidth().weight(1f).imePadding(),
            contentPadding = PaddingValues(top = 8.dp, bottom = LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (notice.isNotBlank() && linked != null) {
                item {
                    Surface(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(notice, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }

            if (linked == false) {
                item {
                    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        PartyHero(
                            "Ouça junto com amigos",
                            "Crie uma sala ou entre com um convite para pedir músicas, votar e acompanhar a reprodução."
                        )
                        PartyPanel {
                            PartyHeading("Prepare seu acesso")
                            PartyDetail(I.PersonOutline, "Conta Ouvira", "Entre com sua conta.")
                            PartyDetail(I.Link, "Vínculo do aparelho", "Vincule este celular em Sincronização.")
                            Button(
                                onClick = { vm.go("sync") },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text("Ir para Sincronização") }
                            TextButton(onClick = ::refreshRooms, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Text(if (busy) "Verificando vínculo…" else "Verificar vínculo")
                            }
                        }
                        PartyPanel {
                            PartyDetail(I.Celebration, "Festa local", "Disponível sem Conta Ouvira.")
                            OutlinedButton(onClick = { vm.go("party") }, modifier = Modifier.fillMaxWidth()) {
                                Text("Abrir Festa local")
                            }
                        }
                    }
                }
            } else if (linked == null) {
                item {
                    PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                        if (notice.isBlank() || busy) {
                            PartyHeading("Verificando vínculo da conta…")
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        } else {
                            PartyHeading("Não foi possível verificar o vínculo")
                            PartyBody(notice)
                            Button(onClick = ::refreshRooms) { Text("Tentar de novo") }
                        }
                    }
                }
            } else if (currentRoom == null) {
                item {
                    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        PartyHero(
                            "Ouça junto com amigos",
                            "Peçam músicas e votem na fila. Cada pessoa ouve as faixas disponíveis na própria biblioteca."
                        )
                        if (!showCreateForm) {
                            Button(
                                onClick = { showCreateForm = true },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text("Criar sala") }
                        }

                        if (showCreateForm) PartyPanel {
                            PartyHeading("Criar sala")
                            OutlinedTextField(
                                value = roomName,
                                onValueChange = { roomName = it.take(80) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Nome da festa") }
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Aprovar pedidos manualmente", Modifier.weight(1f))
                                Spacer(Modifier.width(12.dp))
                                Switch(
                                    checked = createApproval,
                                    onCheckedChange = { createApproval = it },
                                    modifier = Modifier.semantics { contentDescription = "Aprovar pedidos manualmente" }
                                )
                            }
                            PartyHeading("Pedidos por pessoa")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(2, 3, 5).forEach { limit ->
                                    FilterChip(
                                        selected = createPerPerson == limit,
                                        onClick = { createPerPerson = limit },
                                        label = { Text("$limit") }
                                    )
                                }
                            }
                            PartyHeading("Duração da sala")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(60 to "1 h", 240 to "4 h", 720 to "12 h").forEach { (mins, label) ->
                                    FilterChip(
                                        selected = createDurationMinutes == mins,
                                        onClick = { createDurationMinutes = mins },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            PartyHeading("Usos do convite")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(5, 10, 25).forEach { uses ->
                                    FilterChip(
                                        selected = createMaxUses == uses,
                                        onClick = { createMaxUses = uses },
                                        label = { Text("$uses") }
                                    )
                                }
                            }
                            Button(
                                enabled = !busy && roomName.isNotBlank(),
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    runAction { client ->
                                        val created = client.create(
                                            name = roomName,
                                            durationMinutes = createDurationMinutes,
                                            approval = createApproval,
                                            perPerson = createPerPerson,
                                            inviteMinutes = createDurationMinutes.coerceAtMost(120),
                                            maxUses = createMaxUses
                                        )
                                        saveSnapshot(created)
                                        roomName = ""
                                        showCreateForm = false
                                        tab = 0
                                    }
                                }
                            ) { Text("Criar sala e gerar convite") }
                            TextButton(
                                onClick = { showCreateForm = false },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Fechar formulário") }
                        }

                        PartyPanel {
                            PartyHeading("Entrar com convite")
                            OutlinedTextField(
                                value = joinCode,
                                onValueChange = { joinCode = it.take(40) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                leadingIcon = { Icon(I.Link, null) },
                                label = { Text("Código do convite") }
                            )
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !busy && joinCode.isNotBlank(),
                                onClick = {
                                    runAction { client ->
                                        val joined = client.join(joinCode)
                                        saveSnapshot(joined)
                                        joinCode = ""
                                        tab = 0
                                    }
                                }
                            ) { Text("Entrar na sala") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PartyHeading("Suas salas", Modifier.weight(1f))
                            TextButton(enabled = !busy, onClick = ::refreshRooms) { Text("Atualizar") }
                        }
                    }
                }
                if (loadedRooms && rooms.isEmpty()) {
                    item {
                        PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                            PartyDetail(I.Celebration, "Nenhuma sala ainda", "As salas que você criar ou entrar aparecem aqui.")
                        }
                    }
                } else {
                    items(rooms, key = { it.id }) { room ->
                        val roleLabel = if (room.role == EventRole.HOST) "Anfitrião" else "Convidado"
                        val stateLabel = if (room.live) "Aberta até ${eventTimestampLabel(room.endsAt)}" else "Encerrada"
                        Surface(
                            onClick = {
                                runAction { client ->
                                    saveSnapshot(client.get(room.id))
                                    tab = 0
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                            enabled = !busy,
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Box(Modifier.padding(14.dp)) {
                                PartyDetail(
                                    if (room.live) I.Celebration else I.History,
                                    room.name,
                                    "$roleLabel · ${room.memberCount} participante(s) · ${room.itemCount} na fila\n$stateLabel"
                                ) { Icon(I.ChevronRight, null, tint = muted) }
                            }
                        }
                    }
                }
            } else {
                // Sala aberta
                val room = currentRoom.event
                val isHost = room.role == EventRole.HOST
                val playingItem = currentRoom.currentItem
                val waiting = currentRoom.items.filter { it.status == EventItemStatus.WAITING }
                val queued = currentRoom.items.filter { it.status == EventItemStatus.QUEUED }
                val history = currentRoom.items.filter {
                    it.status == EventItemStatus.PLAYED || it.status == EventItemStatus.REJECTED
                }

                item {
                    Column(
                        Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val roleText = if (isHost) "Anfitrião" else "Convidado"
                        val statusText = if (room.live) "Ativa até ${eventTimestampLabel(room.endsAt)}" else "Encerrada"
                        PartyDetail(I.Groups, statusText, "$roleText · ${currentRoom.members.size} participante(s)") {
                            IconButton(
                                enabled = !busy,
                                onClick = { runAction { saveSnapshot(it.get(room.id)) } }
                            ) { Icon(I.Refresh, "Atualizar sala") }
                        }

                        latestInvite?.let { inv ->
                            inv.code?.let { code ->
                                PartyPanel {
                                    PartyHeading("Código do convite")
                                    Text(code, color = lilac, fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.titleMedium)
                                    PartyBody("Expira em ${eventTimestampLabel(inv.expiresAt)} · Até ${inv.maxUses} uso(s). O código é exibido só agora.")
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilledTonalButton(onClick = { copyCode(code) }) { Text("Copiar código") }
                                        TextButton(onClick = { latestInvite = null }) { Text("Ocultar") }
                                    }
                                }
                            }
                        }

                        // Painel de reprodução coletiva opcional com consentimento.
                        PartyPanel {
                            PartyHeading("Escuta coletiva")
                            if (playingItem != null) {
                                val matched = remember(playingItem, libraryIndex) {
                                    matchEventTrack(playingItem, libraryIndex) { vm.app.permits(it) }
                                }
                                val playbackText = when (room.playbackState) {
                                    EventPlaybackState.PLAYING -> "Tocando"
                                    EventPlaybackState.PAUSED -> "Pausado"
                                    EventPlaybackState.STOPPED -> "Parado"
                                }
                                val matchText = if (matched != null) "Disponível neste aparelho" else "Sem correspondência autorizada"
                                PartyDetail(
                                    I.MusicNote,
                                    playingItem.title,
                                    listOf(playingItem.artist, "$playbackText · $matchText")
                                        .filter { it.isNotBlank() }.joinToString("\n")
                                )
                            } else {
                                PartyDetail(I.MusicNote, "Nenhuma faixa tocando",
                                    if (room.live) "A reprodução começa quando o anfitrião iniciar uma faixa."
                                    else "A escuta coletiva terminou.")
                            }

                            if (followStatus.isNotBlank()) {
                                Text(followStatus, color = lilac, style = MaterialTheme.typography.bodyMedium)
                            }

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (room.live) {
                                    if (!following) {
                                        Button(onClick = {
                                            dialog = EventDialog(
                                                title = "Ativar escuta coletiva?",
                                                body = "Nenhum áudio será enviado pela rede. O Ouvira apenas procura a música atual entre as faixas autorizadas neste aparelho. A sincronização é aproximada e pode variar alguns segundos. Antes de trocar a faixa, sua fila pessoal será salva em Minhas filas.",
                                                confirm = "Concordo e acompanhar"
                                            ) {
                                                following = true
                                                followStatus = "Escuta coletiva ativada."
                                            }
                                        }) { Text("Acompanhar reprodução") }
                                    } else {
                                        OutlinedButton(onClick = {
                                            following = false
                                            queueBackedUpForEvent = null
                                            followStatus = "Você saiu da escuta coletiva. Sua fila pessoal foi mantida."
                                        }) { Text("Parar de acompanhar") }
                                    }
                                }

                                if (isHost && room.live) {
                                    FilledTonalButton(
                                        enabled = !busy,
                                        onClick = {
                                            runAction { client ->
                                                saveSnapshot(client.advance(room.id, room.currentItemId))
                                            }
                                        }
                                    ) { Text("Avançar faixa") }

                                    if (playingItem != null) {
                                        val nextState = if (room.playbackState == EventPlaybackState.PLAYING) {
                                            EventPlaybackState.PAUSED
                                        } else {
                                            EventPlaybackState.PLAYING
                                        }
                                        TextButton(
                                            enabled = !busy,
                                            onClick = {
                                                val pos = vm.controller?.currentPosition?.coerceAtLeast(0L) ?: room.positionMs
                                                runAction { client ->
                                                    saveSnapshot(client.playback(room.id, nextState, pos))
                                                }
                                            }
                                        ) { Text(if (nextState == EventPlaybackState.PAUSED) "Pausar sala" else "Retomar sala") }
                                    }
                                }
                            }
                            if (room.live) PartyBody("A reprodução usa as faixas da sua biblioteca e sincroniza a posição a cada 5 segundos.")
                        }
                    }
                }

                item {
                    PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 12.dp) {
                        listOf("Fila", "Pedir", "Sala").forEachIndexed { idx, label ->
                            Tab(selected = tab == idx, onClick = { tab = idx }, text = { Text(label) })
                        }
                    }
                }

                when (tab) {
                    0 -> {
                        if (waiting.isEmpty() && queued.isEmpty() && history.isEmpty()) {
                            item {
                                PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                                    PartyDetail(I.QueueMusic, "Fila vazia",
                                        if (room.live) "Escolha uma faixa da sua biblioteca para iniciar os pedidos."
                                        else "Esta sala terminou sem pedidos na fila.")
                                    if (room.live) {
                                        FilledTonalButton(onClick = { tab = 1 }) { Text("Pedir música") }
                                    }
                                }
                            }
                        }
                        if (waiting.isNotEmpty()) {
                            item {
                                Label(
                                    "Aguardando aprovação (${waiting.size})",
                                    14,
                                    lilac,
                                    FontWeight.Bold,
                                    modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp)
                                )
                            }
                            items(waiting, key = { "w:${it.id}" }) { item ->
                                Column(Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
                                    Label(item.title, 16, ink, FontWeight.SemiBold, lines = 2)
                                    Label(
                                        listOf(item.artist, "Pedido por ${item.requestedByName}", "${item.votes} voto(s)")
                                            .filter { it.isNotBlank() }.joinToString(" · "),
                                        13,
                                        muted,
                                        lines = 2
                                    )
                                    if (isHost && room.live) {
                                        Row {
                                            TextButton(enabled = !busy, onClick = {
                                                runAction { saveSnapshot(it.review(room.id, item.id, true)) }
                                            }) { Text("Aprovar") }
                                            TextButton(enabled = !busy, onClick = {
                                                runAction { saveSnapshot(it.review(room.id, item.id, false)) }
                                            }) { Text("Recusar") }
                                        }
                                    }
                                }
                            }
                        }
                        if (queued.isNotEmpty()) {
                            item {
                                Label(
                                    "Próximas por votos (${queued.size})",
                                    14,
                                    lilac,
                                    FontWeight.Bold,
                                    modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp)
                                )
                            }
                            items(queued, key = { "q:${it.id}" }) { item ->
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Label(item.title, 16, ink, FontWeight.SemiBold, lines = 2)
                                        Label(
                                            listOf(item.artist, item.requestedByName, "${item.votes} voto(s)")
                                                .filter { it.isNotBlank() }.joinToString(" · "),
                                            13,
                                            muted,
                                            lines = 2
                                        )
                                    }
                                    if (room.live) {
                                        TextButton(
                                            enabled = !busy,
                                            onClick = {
                                                runAction {
                                                    saveSnapshot(it.vote(room.id, item.id, item.myVoteSeq + 1, !item.myVote))
                                                }
                                            }
                                        ) { Text(if (item.myVote) "Retirar" else "Votar") }
                                    }
                                }
                            }
                        }
                        if (history.isNotEmpty()) {
                            item {
                                Label(
                                    "Histórico recente",
                                    14,
                                    muted,
                                    FontWeight.Bold,
                                    modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp)
                                )
                            }
                            items(history, key = { "h:${it.id}" }) { item ->
                                val tag = if (item.status == EventItemStatus.PLAYED) "Tocada" else "Recusada"
                                ItemRow(
                                    icon = if (item.status == EventItemStatus.PLAYED) I.Check else I.Close,
                                    title = item.title,
                                    summary = "$tag · ${item.requestedByName}"
                                ) {}
                            }
                        }
                    }

                    1 -> {
                        if (!room.live) {
                            item {
                                PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                                    PartyDetail(I.History, "Sala encerrada", "Os pedidos estão fechados.")
                                }
                            }
                        } else {
                            item {
                                PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                                    PartyHeading("Pedir música")
                                    PartyBody("Seu pedido compartilha apenas título, artista, álbum e duração.")
                                    OutlinedTextField(
                                        value = search,
                                        onValueChange = { search = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        leadingIcon = { Icon(I.Search, null) },
                                        label = { Text("Buscar na sua biblioteca") }
                                    )
                                }
                            }
                            val term = search.folded()
                            val songs = libraryIndex.songs
                                .asSequence()
                                .filterNot { it.trashed || it.hidden }
                                .filter { vm.app.permits(it) }
                                .filter { term.isEmpty() || term in it.searchText }
                                .take(40)
                                .toList()
                            if (songs.isEmpty()) {
                                item {
                                    PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                                        PartyBody(if (term.isEmpty()) "Nenhuma faixa disponível para pedir."
                                            else "Nenhuma faixa encontrada. Tente outro título ou artista.")
                                    }
                                }
                            }
                            items(songs, key = { "song:${it.id}" }) { song ->
                                ItemRow(I.Add, song.title, song.artist) {
                                    val payload = runCatching { EventTrackPayload.from(song) }
                                    payload.onSuccess { clean ->
                                        runAction { client ->
                                            saveSnapshot(client.request(room.id, UUID.randomUUID().toString(), clean))
                                            tab = 0
                                            vm.message("Pedido enviado.")
                                        }
                                    }.onFailure { err ->
                                        notice = eventErrorText(err)
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        item {
                            PartyHeading("Participantes (${currentRoom.members.size})", Modifier.padding(horizontal = 20.dp))
                        }
                        items(currentRoom.members, key = { it.profile }) { member ->
                            val label = if (member.role == EventRole.HOST) "Anfitrião" else "Convidado"
                            val canRemove = isHost && room.live && member.profile != myProfile
                            ItemRow(
                                icon = if (member.role == EventRole.HOST) I.Star else I.PersonOutline,
                                title = member.name,
                                summary = label,
                                tail = {
                                    if (canRemove) {
                                        Action(I.PersonRemove, "Remover ${member.name}", muted, 20) {
                                            dialog = EventDialog(
                                                title = "Remover ${member.name}?",
                                                body = "A pessoa perderá acesso à sala e os votos dela serão removidos.",
                                                confirm = "Remover",
                                                destructive = true
                                            ) {
                                                runAction { client ->
                                                    client.removeMember(room.id, member.profile)
                                                    saveSnapshot(client.get(room.id))
                                                }
                                            }
                                        }
                                    }
                                }
                            ) {}
                        }

                        if (isHost && room.live) {
                            item {
                                PartyPanel(Modifier.padding(horizontal = 20.dp)) {
                                    PartyHeading("Configurações da sala")
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilterChip(
                                            enabled = !busy,
                                            selected = room.open,
                                            onClick = {
                                                runAction { saveSnapshot(it.settings(room.id, open = !room.open)) }
                                            },
                                            label = { Text(if (room.open) "Aceitando convites" else "Entrada fechada") }
                                        )
                                        FilterChip(
                                            enabled = !busy,
                                            selected = room.approval,
                                            onClick = {
                                                runAction { saveSnapshot(it.settings(room.id, approval = !room.approval)) }
                                            },
                                            label = { Text(if (room.approval) "Aprovar pedidos" else "Pedidos diretos") }
                                        )
                                    }

                                    HorizontalDivider()
                                    PartyHeading("Novo convite")
                                    PartyBody("Validade")
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(15, 60, 180).forEach { mins ->
                                            FilterChip(
                                                selected = newInviteMinutes == mins,
                                                onClick = { newInviteMinutes = mins },
                                                label = { Text("$mins min") }
                                            )
                                        }
                                    }
                                    PartyBody("Limite de usos")
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(1, 5, 20).forEach { uses ->
                                            FilterChip(
                                                selected = newInviteMaxUses == uses,
                                                onClick = { newInviteMaxUses = uses },
                                                label = { Text("$uses usos") }
                                            )
                                        }
                                    }
                                    Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                                        runAction { client ->
                                            latestInvite = client.invite(room.id, newInviteMinutes, newInviteMaxUses)
                                            saveSnapshot(client.get(room.id))
                                        }
                                    }) { Text("Gerar convite") }

                                    if (currentRoom.invites.isNotEmpty()) {
                                        Text("Convites ativos e anteriores", style = MaterialTheme.typography.titleSmall)
                                        currentRoom.invites.forEach { inv ->
                                            val state = when {
                                                inv.revoked -> "Revogado"
                                                inv.active -> "Ativo"
                                                else -> "Expirado/esgotado"
                                            }
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Label(
                                                    "$state · ${inv.usedCount}/${inv.maxUses} uso(s) · ${eventTimestampLabel(inv.expiresAt)}",
                                                    13,
                                                    muted,
                                                    lines = Int.MAX_VALUE,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                if (inv.active) {
                                                    TextButton(enabled = !busy, onClick = {
                                                        runAction { client ->
                                                            client.revokeInvite(room.id, inv.id)
                                                            saveSnapshot(client.get(room.id))
                                                        }
                                                    }) { Text("Revogar") }
                                                }
                                            }
                                        }
                                    }

                                    HorizontalDivider(Modifier.padding(top = 6.dp))
                                    TextButton(enabled = !busy, onClick = {
                                        dialog = EventDialog(
                                            title = "Encerrar festa online?",
                                            body = "Todos os convites serão revogados e a escuta coletiva será interrompida. As filas pessoais de cada participante permanecem intactas.",
                                            confirm = "Encerrar festa",
                                            destructive = true
                                        ) {
                                            runAction { client ->
                                                val ended = client.end(room.id)
                                                saveSnapshot(ended)
                                                following = false
                                                followStatus = "Festa encerrada."
                                            }
                                        }
                                    }) {
                                        Text("Encerrar festa", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        } else if (!isHost) {
                            item {
                                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                                    TextButton(enabled = !busy, onClick = {
                                        val selfId = myProfile ?: return@TextButton
                                        dialog = EventDialog(
                                            title = "Sair da festa?",
                                            body = "Seus votos serão removidos e você sairá da sala. Sua fila pessoal não será alterada.",
                                            confirm = "Sair",
                                            destructive = true
                                        ) {
                                            runAction { client ->
                                                client.removeMember(room.id, selfId)
                                                leaveRoomLocal()
                                                rooms = client.list()
                                                loadedRooms = true
                                            }
                                        }
                                    }) { Text("Sair da festa", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    dialog?.let { active ->
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(active.title) },
            text = { Text(active.body) },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancelar") } },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    active.action()
                }) {
                    Text(
                        active.confirm,
                        color = if (active.destructive) MaterialTheme.colorScheme.error else lilac
                    )
                }
            }
        )
    }
}
