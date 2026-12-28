package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.math.roundToInt

private fun cloudStatusLabel(status: String): String = when (status) {
    "pending" -> "Aguardando"
    "sending" -> "Enviando"
    "executed" -> "Executado"
    "awaiting_interaction" -> "Aguardando áudio no destino"
    "rejected" -> "Recusado"
    "expired" -> "Expirado"
    "failed" -> "Falhou"
    else -> status
}

private fun cloudRepeatLabel(mode: Int): String = when (mode) {
    1 -> "Repetir 1 faixa"
    2 -> "Repetir fila"
    else -> "Repetição desligada"
}

private fun cloudPlatformLabel(platform: String?): String = when (platform) {
    "web" -> "Web"
    "android" -> "Android"
    "windows" -> "Windows"
    "tv" -> "TV"
    else -> "Aparelho"
}

@Composable
internal fun CloudRemoteScreen(vm: LibraryModel, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val tv = isTelevision()
    val platform = if (tv) "tv" else "android"
    val playback = remember(vm) { LibraryModelPlayback(vm) }

    var foreground by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> foreground = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> foreground = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var cloud by remember { mutableStateOf<LinkedCloud?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var hostEnabled by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<List<CloudRemoteDevice>>(emptyList()) }
    var selectedTargetId by remember { mutableStateOf<String?>(null) }
    var sentHistory by remember { mutableStateOf<List<CloudSentRecord>>(emptyList()) }
    var receivedHistory by remember { mutableStateOf<List<CloudReceivedRecord>>(emptyList()) }
    var revokeCandidate by remember { mutableStateOf<CloudRemoteDevice?>(null) }

    val engine = remember(cloud, playback, platform) {
        cloud?.let { linked ->
            CloudRemoteEngine(
                api = CloudRemoteApi { method, body -> linked.call(method, body) },
                playback = playback,
                platform = platform
            )
        }
    }

    fun recordSent(record: CloudSentRecord) {
        val updated = sentHistory.filterNot { it.id == record.id }
        sentHistory = (listOf(record) + updated).take(15)
    }

    fun recordReceived(items: List<CloudReceivedRecord>) {
        if (items.isEmpty()) return
        receivedHistory = (items.reversed() + receivedHistory).take(15)
    }

    fun handleCloudError(err: Exception, fallback: String) {
        notice = when (err) {
            is CloudFailure -> err.explanation
            is IOException -> "Conexão interrompida. Verifique a internet e tente novamente."
            else -> fallback
        }
    }

    fun reloadLink() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val linked = linkedCloud(vm)
                cloud = linked
                if (linked == null) {
                    hostEnabled = false
                    devices = emptyList()
                    selectedTargetId = null
                    notice = ""
                } else {
                    val tempEngine = CloudRemoteEngine(
                        api = CloudRemoteApi { method, body -> linked.call(method, body) },
                        playback = playback,
                        platform = platform
                    )
                    val reply = tempEngine.refreshDevices()
                    devices = reply.devices
                    if (selectedTargetId != null && reply.devices.none { it.id == selectedTargetId && !it.revoked }) {
                        selectedTargetId = null
                    }
                    notice = ""
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleCloudError(e, "Não foi possível carregar os aparelhos da conta.")
            } finally {
                busy = false
                loaded = true
            }
        }
    }

    LaunchedEffect(vm) { reloadLink() }

    // Ao sair da tela com opt-in ligado, encerra a presença remota deste aparelho.
    val latestHostEnabled by rememberUpdatedState(hostEnabled)
    val latestEngine by rememberUpdatedState(engine)
    DisposableEffect(Unit) {
        onDispose {
            val activeEngine = latestEngine
            if (latestHostEnabled && activeEngine != null) {
                vm.task { runCatching { activeEngine.setHostEnabled(false) } }
            }
        }
    }

    // Polling limitado SOMENTE quando o usuário ativou voluntariamente e o app está em primeiro plano.
    LaunchedEffect(engine, hostEnabled, foreground) {
        val currentEngine = engine ?: return@LaunchedEffect
        if (!hostEnabled || !foreground) return@LaunchedEffect
        var tick = 0
        var failures = 0
        while (isActive && hostEnabled && foreground) {
            try {
                if (tick % 4 == 0) {
                    currentEngine.heartbeat()
                }
                val polled = currentEngine.pollAndExecute(limit = 10)
                if (!polled.enabled) {
                    hostEnabled = false
                    notice = "O controle remoto deste aparelho foi desativado."
                    break
                }
                recordReceived(polled.processed)
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudFailure) {
                hostEnabled = false
                notice = e.explanation
                break
            } catch (_: Exception) {
                failures += 1
                if (failures >= 5) {
                    hostEnabled = false
                    notice = "Polling pausado após falhas repetidas de conexão. Ative novamente quando a rede voltar."
                    break
                }
            }
            tick += 1
            delay(3500L)
        }
    }

    // Atualização limitada do aparelho alvo selecionado somente em primeiro plano.
    LaunchedEffect(engine, selectedTargetId, foreground) {
        val currentEngine = engine ?: return@LaunchedEffect
        val targetId = selectedTargetId ?: return@LaunchedEffect
        if (!foreground) return@LaunchedEffect
        while (isActive && foreground && selectedTargetId == targetId) {
            delay(8000L)
            try {
                val reply = currentEngine.refreshDevices()
                devices = reply.devices
                if (reply.devices.none { it.id == targetId && !it.revoked }) {
                    selectedTargetId = null
                    break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Mantém o estado anterior até o próximo ciclo ou atualização manual.
            }
        }
    }

    fun toggleHost() {
        val currentEngine = engine ?: return
        if (busy) return
        val next = !hostEnabled
        busy = true
        scope.launch {
            try {
                val reply = currentEngine.setHostEnabled(next)
                hostEnabled = reply.enabled
                val refreshed = currentEngine.refreshDevices()
                devices = refreshed.devices
                notice = if (reply.enabled) {
                    "Este aparelho agora aceita comandos enquanto esta tela estiver aberta em primeiro plano."
                } else {
                    "Recebimento de comandos remotos desativado."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                hostEnabled = false
                handleCloudError(e, "Não foi possível alterar o recebimento remoto.")
            } finally {
                busy = false
            }
        }
    }

    fun refreshNow() {
        val currentEngine = engine ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val reply = currentEngine.refreshDevices()
                devices = reply.devices
                if (selectedTargetId != null && reply.devices.none { it.id == selectedTargetId && !it.revoked }) {
                    selectedTargetId = null
                }
                notice = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleCloudError(e, "Não foi possível atualizar a lista de aparelhos.")
            } finally {
                busy = false
            }
        }
    }

    fun dispatchCommand(targetId: String, spec: CloudCommandSpec, commandId: String = syncId()) {
        val currentEngine = engine ?: return
        if (busy) return
        busy = true
        recordSent(CloudSentRecord(commandId, targetId, spec, "sending", "Enviando comando…"))
        scope.launch {
            try {
                val sent = currentEngine.sendCommand(targetId, spec, commandId)
                recordSent(
                    CloudSentRecord(
                        id = sent.command.id,
                        target = targetId,
                        spec = spec,
                        status = sent.command.status,
                        message = sent.command.message.ifBlank {
                            if (sent.deduplicated) "Reenvio idempotente confirmado." else "Aguardando aparelho."
                        },
                        deduplicated = sent.deduplicated,
                        retryable = false
                    )
                )
                notice = ""
                delay(700L)
                runCatching { currentEngine.checkCommand(sent.command.id) }.getOrNull()?.let { updated ->
                    recordSent(
                        CloudSentRecord(
                            id = updated.id,
                            target = targetId,
                            spec = spec,
                            status = updated.status,
                            message = updated.message.ifBlank { cloudStatusLabel(updated.status) },
                            deduplicated = sent.deduplicated,
                            retryable = false
                        )
                    )
                }
                runCatching { currentEngine.refreshDevices() }.getOrNull()?.let { devices = it.devices }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val retryable = e is IOException && e !is CloudFailure
                val msg = if (e is CloudFailure) e.explanation else "Falha ao enviar comando."
                recordSent(CloudSentRecord(commandId, targetId, spec, "failed", msg, retryable = retryable))
                handleCloudError(e, "Não foi possível enviar o comando.")
            } finally {
                busy = false
            }
        }
    }

    fun revokeTarget(target: CloudRemoteDevice) {
        val currentEngine = engine ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val reply = currentEngine.revokeDevice(target.id)
                if (reply.selfRevoked) {
                    hostEnabled = false
                    selectedTargetId = null
                    devices = emptyList()
                    cloud = null
                    notice = "Vínculo deste aparelho revogado. Vincule novamente em Sincronização se quiser usar a conta."
                } else {
                    if (selectedTargetId == target.id) selectedTargetId = null
                    devices = currentEngine.refreshDevices().devices
                    notice = "${target.label} foi revogado e perdeu o acesso remoto."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleCloudError(e, "Não foi possível revogar o aparelho.")
            } finally {
                busy = false
            }
        }
    }

    val selectedTarget = devices.firstOrNull { it.id == selectedTargetId }
    val targetState = selectedTarget?.state

    Column(Modifier.fillMaxSize()) {
        Top("Connect pela conta", onBack)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

        LazyColumn(contentPadding = PaddingValues(bottom = LocalPlayerInset.current + 28.dp)) {
            item {
                Column(
                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (notice.isNotBlank()) {
                        Text(notice, color = lilac)
                    }

                    if (loaded && cloud == null) {
                        Text("Vínculo necessário", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Para controlar ou receber comandos entre seus aparelhos pela Conta Ouvira, entre na conta e vincule este aparelho em Sincronização. A reprodução local e o Ouvira Connect na rede local (LAN) continuam disponíveis sem conta.",
                            color = muted
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { vm.go("sync") }) { Text("Abrir Sincronização") }
                            OutlinedButton(enabled = !busy, onClick = { reloadLink() }) { Text("Verificar de novo") }
                        }
                    }
                }
            }

            if (cloud != null) {
                item {
                    Column(
                        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Ativação voluntária: comandos são idempotentes e expiram em 30 s. A presença expira automaticamente em 45 s e o polling funciona somente em primeiro plano.",
                            color = muted
                        )
                    }
                }

                item {
                    ItemRow(
                        icon = if (hostEnabled) I.CloudSync else I.CloudOff,
                        title = "Aceitar controle neste aparelho",
                        summary = if (hostEnabled) {
                            "Ativo em primeiro plano · Outros aparelhos do perfil podem controlar este player"
                        } else {
                            "Desligado · Ative apenas quando quiser controlar este aparelho à distância"
                        },
                        highlight = hostEnabled,
                        tail = { Switch(checked = hostEnabled, onCheckedChange = null, enabled = !busy) },
                        click = { toggleHost() }
                    )
                }

                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Label("Aparelhos do perfil", 14, lilac)
                        TextButton(enabled = !busy, onClick = { refreshNow() }) {
                            Icon(I.Refresh, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Atualizar")
                        }
                    }
                }

                if (devices.isEmpty()) {
                    item {
                        Text(
                            "Nenhum aparelho retornado ainda. Toque em Atualizar para consultar o perfil.",
                            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            color = muted
                        )
                    }
                }

                items(devices, key = { it.id }) { dev ->
                    val statusText = when {
                        dev.revoked -> "Revogado"
                        dev.online && dev.state != null -> {
                            val track = dev.state.title.ifBlank { "Sem faixa ativa" }
                            val playText = if (dev.state.playing) "Tocando" else "Pausado"
                            "${cloudPlatformLabel(dev.platform)} · Online · $playText · $track"
                        }
                        dev.online -> "${cloudPlatformLabel(dev.platform)} · Online"
                        else -> "Offline ou recebimento desligado"
                    }
                    val title = if (dev.self) "${dev.label} (Este aparelho)" else dev.label
                    val isSelected = dev.id == selectedTargetId

                    ItemRow(
                        icon = if (dev.platform == "android" || dev.platform == "tv") I.PhoneAndroid else I.Devices,
                        title = title,
                        summary = statusText,
                        highlight = isSelected || dev.online,
                        tail = {
                            if (!dev.revoked) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = { revokeCandidate = dev }
                                ) {
                                    Text("Revogar", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        },
                        click = {
                            if (!dev.self && dev.online && dev.acceptCommands) {
                                selectedTargetId = if (isSelected) null else dev.id
                            }
                        }
                    )
                }

                if (selectedTarget != null) {
                    item {
                        Card(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            colors = CardDefaults.cardColors(containerColor = tray)
                        ) {
                            Column(
                                Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Label("Controlando ${selectedTarget.label}", 14, lilac)
                                        Label(
                                            targetState?.title?.ifBlank { "Fila vazia" } ?: "Aparelho offline",
                                            18,
                                            lines = 2
                                        )
                                        if (!targetState?.artist.isNullOrBlank()) {
                                            Label(targetState?.artist.orEmpty(), 13, muted)
                                        }
                                    }
                                    Action(I.Close, "Fechar controle") { selectedTargetId = null }
                                }

                                if (targetState?.playbackStatus == "awaiting_interaction") {
                                    Text(
                                        "O navegador de destino aguarda um toque em \"Liberar áudio nesta aba\" para iniciar o som.",
                                        color = lilac
                                    )
                                }

                                if (selectedTarget.online && targetState != null) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceEvenly,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Action(
                                            I.Shuffle,
                                            "Aleatório",
                                            if (targetState.shuffle) lilac else muted,
                                            22
                                        ) {
                                            dispatchCommand(selectedTarget.id, CloudCommandSpec.setShuffle(!targetState.shuffle))
                                        }
                                        Action(I.SkipPrevious, "Anterior", size = 30) {
                                            dispatchCommand(selectedTarget.id, CloudCommandSpec.previous())
                                        }
                                        Action(
                                            if (targetState.playing) I.Pause else I.PlayArrow,
                                            if (targetState.playing) "Pausar" else "Reproduzir",
                                            lilac,
                                            34
                                        ) {
                                            dispatchCommand(selectedTarget.id, CloudCommandSpec.toggle())
                                        }
                                        Action(I.SkipNext, "Próxima", size = 30) {
                                            dispatchCommand(selectedTarget.id, CloudCommandSpec.next())
                                        }
                                        Action(
                                            if (targetState.repeat == 1) I.RepeatOne else I.Repeat,
                                            cloudRepeatLabel(targetState.repeat),
                                            if (targetState.repeat == 0) muted else lilac,
                                            22
                                        ) {
                                            val nextMode = when (targetState.repeat) {
                                                0 -> 2
                                                2 -> 1
                                                else -> 0
                                            }
                                            dispatchCommand(selectedTarget.id, CloudCommandSpec.setRepeat(nextMode))
                                        }
                                    }

                                    var volumeDraft by remember(selectedTarget.id, targetState.volumePct) {
                                        mutableFloatStateOf(targetState.volumePct.toFloat())
                                    }
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(I.VolumeUp, null, tint = muted, modifier = Modifier.size(18.dp))
                                        Slider(
                                            value = volumeDraft,
                                            onValueChange = { volumeDraft = it },
                                            onValueChangeFinished = {
                                                dispatchCommand(
                                                    selectedTarget.id,
                                                    CloudCommandSpec.setVolume(volumeDraft.roundToInt())
                                                )
                                            },
                                            valueRange = 0f..100f,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Label("${volumeDraft.roundToInt()}%", 12, muted)
                                    }

                                    if (targetState.durationMs > 0L) {
                                        var seekDraft by remember(selectedTarget.id, targetState.positionMs, targetState.durationMs) {
                                            mutableFloatStateOf(
                                                (targetState.positionMs.toFloat() / targetState.durationMs.toFloat()).coerceIn(0f, 1f)
                                            )
                                        }
                                        Column {
                                            Slider(
                                                value = seekDraft,
                                                onValueChange = { seekDraft = it },
                                                onValueChangeFinished = {
                                                    val posMs = (seekDraft * targetState.durationMs).toLong()
                                                    dispatchCommand(selectedTarget.id, CloudCommandSpec.seek(posMs))
                                                },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Row(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Label(millisText((seekDraft * targetState.durationMs).toLong()), 12, muted)
                                                Label(millisText(targetState.durationMs), 12, muted)
                                            }
                                        }
                                    }
                                } else {
                                    Text("Este aparelho está offline ou desativou o controle remoto.", color = muted)
                                }
                            }
                        }
                    }
                }

                if (sentHistory.isNotEmpty()) {
                    item {
                        Label(
                            "Comandos enviados",
                            14,
                            lilac,
                            modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp)
                        )
                    }
                    items(sentHistory.take(6), key = { "sent:" + it.id }) { rec ->
                        ItemRow(
                            icon = I.History,
                            title = "${rec.spec.type} · ${cloudStatusLabel(rec.status)}",
                            summary = rec.message,
                            tail = {
                                if (rec.retryable) {
                                    TextButton(enabled = !busy, onClick = {
                                        dispatchCommand(rec.target, rec.spec, rec.id)
                                    }) { Text("Reenviar") }
                                }
                            },
                            click = {}
                        )
                    }
                }

                if (receivedHistory.isNotEmpty()) {
                    item {
                        Label(
                            "Comandos recebidos neste aparelho",
                            14,
                            lilac,
                            modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp)
                        )
                    }
                    items(receivedHistory.take(6), key = { "recv:" + it.id }) { rec ->
                        ItemRow(
                            icon = I.CheckCircle,
                            title = "${rec.type} · ${cloudStatusLabel(rec.status)}",
                            summary = rec.message,
                            click = {}
                        )
                    }
                }
            }
        }
    }

    revokeCandidate?.let { target ->
        AlertDialog(
            onDismissRequest = { revokeCandidate = null },
            title = { Text("Revogar aparelho") },
            text = {
                Text(
                    if (target.self) {
                        "Revogar este aparelho (${target.label})? O controle remoto e a sincronização serão encerrados imediatamente. Suas músicas e sessões locais permanecem intactas."
                    } else {
                        "Revogar ${target.label}? A presença e os comandos pendentes desse aparelho serão encerrados imediatamente."
                    }
                )
            },
            dismissButton = {
                TextButton(onClick = { revokeCandidate = null }) { Text("Cancelar") }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val chosen = target
                        revokeCandidate = null
                        revokeTarget(chosen)
                    }
                ) { Text("Revogar", color = MaterialTheme.colorScheme.error) }
            }
        )
    }
}
