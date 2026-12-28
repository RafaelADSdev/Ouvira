package app.ouvira

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

private const val PC_SKIP_MS = 10_000L

@Composable internal fun PcLibraryScreen(vm: LibraryModel, onBack: () -> Unit) {
    val model = viewModel { PcLibraryModel(vm) }
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val television = isTelevision()

    DisposableEffect(lifecycle, model) {
        // A rotation recreates the screen. Anything else that hides it stops the sound.
        fun rotating() = activity?.isChangingConfigurations == true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !rotating()) model.pause()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (!rotating()) model.disconnect()
        }
    }
    // Playback here is foreground only, so the screen must not time out in the middle of a song.
    DisposableEffect(view, model.playing) {
        view.keepScreenOn = model.playing
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(model.playing) { while (model.playing) { model.tick(); delay(500) } }

    Column(Modifier.fillMaxSize().padding(horizontal = if (television) 28.dp else 0.dp)) {
        Top("Biblioteca do PC", onBack)
        when {
            model.blocked -> Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Indisponível neste perfil", style = MaterialTheme.typography.titleLarge)
                Text("As músicas do computador não passam pela classificação do controle parental. Por isso, perfis protegidos não podem ouvi-las.", color = muted)
            }
            model.connected -> PcTracks(model, television)
            else -> PcPairing(model, television)
        }
    }
}

@Composable private fun PcPairing(model: PcLibraryModel, television: Boolean) {
    val first = remember { FocusRequester() }
    val linked = "#sha256=" in model.address
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .padding(bottom = LocalPlayerInset.current + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Ouça aqui as músicas do seu computador", style = MaterialTheme.typography.titleLarge)
        Text("No Ouvira para Windows, escolha as músicas, ligue o compartilhamento e copie o link. Os dois aparelhos precisam estar na mesma rede.", color = muted)
        OutlinedTextField(model.address, { model.address = it.take(300) }, Modifier.fillMaxWidth().focusRequester(first),
            enabled = !model.connecting, singleLine = true, label = { Text("Link ou endereço do computador") },
            placeholder = { Text("https://192.168.1.10:$PC_PORT/") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri))
        if (!linked) OutlinedTextField(model.fingerprint, { model.fingerprint = it.take(120) }, Modifier.fillMaxWidth(),
            enabled = !model.connecting, singleLine = true, label = { Text("Impressão digital do certificado") },
            supportingText = { Text("São 64 letras e números mostrados no computador. O link completo já inclui a impressão.") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii))
        OutlinedTextField(model.code, { text -> model.code = text.filter { it in '0'..'9' }.take(8) }, Modifier.fillMaxWidth(),
            enabled = !model.connecting, singleLine = true, label = { Text("Código de 8 números") },
            supportingText = { Text("O código vale por até 2 minutos e só pode ser usado uma vez.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Button(onClick = model::connect, enabled = !model.connecting && model.code.length == 8 && model.address.isNotBlank() &&
            (linked || model.fingerprint.isNotBlank())) { Text(if (model.connecting) "Conectando…" else "Conectar") }
        if (model.connecting) LinearProgressIndicator(Modifier.fillMaxWidth())
        PcNotice(model.notice)
        PcPrivacy()
    }
    if (television) LaunchedEffect(Unit) { first.requestFocus() }
}

@Composable private fun PcTracks(model: PcLibraryModel, television: Boolean) {
    val rows = remember(model.tracks, model.query) {
        val term = model.query.trim().folded()
        if (term.isEmpty()) model.tracks else model.tracks.filter { term in it.searchText }
    }
    val first = remember { FocusRequester() }
    if (television) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.weight(.42f).verticalScroll(rememberScrollState()).padding(bottom = LocalPlayerInset.current + 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PcSession(model, Modifier.focusRequester(first))
            PcNotice(model.notice)
            if (model.current != null) PcPlayer(model)
            PcPrivacy()
        }
        PcList(model, rows, Modifier.weight(.58f))
    } else Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PcSession(model)
            PcNotice(model.notice)
            if (model.current != null) PcPlayer(model)
        }
        PcList(model, rows, Modifier.weight(1f)) { PcPrivacy(Modifier.padding(20.dp)) }
    }
    if (television) LaunchedEffect(Unit) { first.requestFocus() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PcSession(model: PcLibraryModel, modifier: Modifier = Modifier) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { model.disconnect("Computador desconectado.") }, modifier = modifier) { Text("Desconectar") }
        OutlinedButton(onClick = model::refresh, enabled = !model.refreshing) {
            Text(if (model.refreshing) "Atualizando…" else "Atualizar lista")
        }
    }
}

@Composable private fun PcList(model: PcLibraryModel, rows: List<PcTrack>, modifier: Modifier, footer: (@Composable () -> Unit)? = null) {
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = LocalPlayerInset.current + 20.dp)) {
        item(key = "search") {
            OutlinedTextField(model.query, { model.query = it.take(100) }, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                singleLine = true, leadingIcon = { Icon(I.Search, null) }, label = { Text("Buscar no computador") })
        }
        if (rows.isEmpty()) item(key = "empty") {
            Text(if (model.tracks.isEmpty()) "O computador não compartilhou nenhuma música." else "Nenhuma música encontrada.",
                Modifier.padding(20.dp), color = muted)
        }
        itemsIndexed(rows, key = { _, track -> track.id }) { index, track ->
            PcRow(track, track.id == model.current?.id) { model.play(rows, index) }
        }
        if (footer != null) item(key = "privacy") { footer() }
    }
}

@Composable private fun PcRow(track: PcTrack, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val background = when {
        focused -> lilac
        selected -> MaterialTheme.colorScheme.secondaryContainer
        else -> Color.Transparent
    }
    val front = if (focused) MaterialTheme.colorScheme.onPrimary else ink
    val soft = if (focused) front else muted
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).background(background, RoundedCornerShape(12.dp))
        .onFocusChanged { focused = it.isFocused }.clickable(onClickLabel = "Ouvir", onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(if (selected) I.GraphicEq else I.MusicNote, if (selected) "Faixa atual" else null, tint = soft)
        Column(Modifier.weight(1f)) {
            Label(track.title, 16, front, FontWeight.SemiBold)
            Label(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" • ").ifEmpty { "Artista desconhecido" }, 13, soft)
        }
        if (track.durationMs > 0) Label(millisText(track.durationMs), 13, soft)
    }
}

@Composable private fun PcPlayer(model: PcLibraryModel) {
    val track = model.current ?: return
    var drag by remember(track.id) { mutableStateOf<Float?>(null) }
    val length = model.duration.coerceAtLeast(1L).toFloat()
    val shown = drag?.toLong() ?: model.position
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(16.dp)).padding(14.dp)) {
        Label(track.title, 18, weight = FontWeight.Bold)
        Label(track.artist.ifBlank { "Artista desconhecido" }, 14, muted)
        Slider(shown.toFloat().coerceIn(0f, length), { drag = it }, valueRange = 0f..length,
            enabled = model.seekable && model.duration > 0,
            onValueChangeFinished = { drag?.let { model.seek(it.toLong()) }; drag = null },
            modifier = Modifier.semantics {
                contentDescription = "Posição na música"
                stateDescription = "${millisText(shown)} de ${millisText(model.duration)}"
            })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Label(millisText(shown), 13, muted)
            Label(if (model.buffering) "Carregando…" else millisText(model.duration), 13, muted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            PcControl(I.SkipPrevious, "Anterior", model.hasPrevious, model::previous)
            PcControl(I.Replay10, "Voltar 10 segundos", model.seekable) { model.seek(model.position - PC_SKIP_MS) }
            FilledIconButton(onClick = model::toggle) {
                Icon(if (model.playing) I.Pause else I.PlayArrow, if (model.playing) "Pausar" else "Reproduzir")
            }
            PcControl(I.Forward10, "Avançar 10 segundos", model.seekable) { model.seek(model.position + PC_SKIP_MS) }
            PcControl(I.SkipNext, "Próxima", model.hasNext, model::next)
        }
    }
}

@Composable private fun PcControl(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, label) }
}

@Composable private fun PcNotice(text: String) {
    if (text.isNotBlank()) Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = lilac)
}

@Composable private fun PcPrivacy(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Privacidade", style = MaterialTheme.typography.titleMedium)
        Text("A lista e o áudio vêm direto do computador, por conexão protegida na rede local. O Ouvira não envia esses dados à internet nem guarda músicas, link ou código neste aparelho. As faixas não entram no seu histórico.", color = muted)
        Text("Use somente o link do seu computador ou de alguém de confiança. A música para quando você sai desta tela, e sua fila continua como estava.", color = muted)
    }
}
