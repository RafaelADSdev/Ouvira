package app.ouvira

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable internal fun RecognitionScreen(vm: LibraryModel) {
    val app = vm.app
    val owner = remember { app.profiles.active }
    val revision by FamilyGate.revision(app).collectAsStateWithLifecycle()
    val allowed = remember(revision, app.profiles.active) { app.recognitionAllowed(owner) }
    Column(Modifier.fillMaxSize()) {
        Top("Reconhecer música", vm::back)
        if (!allowed) {
            Label("Reconhecimento indisponível neste perfil.", modifier = Modifier.padding(20.dp), lines = 3)
        } else if (vm.stack.lastOrNull() == "recognize") RecognitionContent(vm, owner)
    }
}

private data class LocalMatch(val key: String, val score: Int, val offset: Long)

@Composable private fun RecognitionContent(vm: LibraryModel, owner: ProfileLibrary) {
    val app = vm.app
    val library by vm.library.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val store = remember(owner) { RecognitionIndex(app.noBackupFilesDir, owner.id) }
    var signatures by remember { mutableStateOf<Map<String, ByteArray>>(emptyMap()) }
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    var found by remember { mutableStateOf<LocalMatch?>(null) }
    var query by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf("") }
    var work by remember { mutableStateOf<Job?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var damaged by remember { mutableStateOf(false) }
    var awaitingPermission by remember { mutableStateOf(false) }
    val mic = remember { app.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) }
    val songs by produceState<Map<String, Song>?>(null, library) {
        val snapshot = library
        if (snapshot === app.loadingLibrary) { value = null; return@produceState }
        value = withContext(Dispatchers.Default) {
            snapshot.songs.filter { it.canIndex() }.associateBy { it.referenceKey() }
        }
    }
    LaunchedEffect(store) {
        try {
            signatures = store.read()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            damaged = true
            note = "Não foi possível ler as referências. Apague o índice para começar de novo."
        }
        selected = signatures.keys
    }
    val catalog = songs.orEmpty()
    val chosen = selected.orEmpty().filterTo(linkedSetOf()) { it in catalog }
    val ready = signatures.keys.filter { it in catalog }
    val busy = work != null
    val scroll = rememberLazyListState()
    LaunchedEffect(busy) { if (busy) scroll.scrollToItem(0) }
    val results by produceState(emptyList<Pair<String, Song>>(), songs, query) {
        val term = query.trim().folded()
        value = withContext(Dispatchers.Default) {
            catalog.entries.filter { term in it.value.searchText }.map { it.key to it.value }
        }
    }
    val loaded = selected != null && songs != null
    fun active() = app.recognitionAllowed(owner) && vm.stack.lastOrNull() == "recognize"
    fun perform(errorText: String, task: suspend () -> Unit) {
        if (work != null || !active()) return
        note = ""
        found = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { note = errorText }
            finally { phase = ""; work = null }
        }
        work = job
        job.start()
    }
    fun cancel() {
        work?.cancel()
        if (work != null) note = "Operação interrompida."
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) cancel()
            if (event == Lifecycle.Event.ON_STOP) awaitingPermission = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); work?.cancel() }
    }

    fun indexSongs() = perform("Não foi possível atualizar o índice. As referências anteriores foram mantidas.") {
        val next = linkedMapOf<String, ByteArray>()
        for ((i, key) in chosen.withIndex()) {
            currentCoroutineContext().ensureActive()
            check(active())
            phase = "Analisando ${i + 1} de ${chosen.size}…"
            val same = app.readReference(owner, catalog.getValue(key)) ?: continue
            val bytes = try {
                val pcm = RecognitionAudio.decode(app, same.local.toUri())
                try { withContext(Dispatchers.Default) { AcousticMatcher.fingerprint(pcm) } }
                finally { pcm.fill(0f) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { continue }
            if (bytes.isNotEmpty() && app.readReference(owner, same) != null) next[key] = bytes
        }
        if (next.isEmpty()) {
            note = "Nenhuma faixa pôde ser analisada. Verifique o formato, a duração e o acesso aos arquivos locais."
        } else {
            store.replace(next) { app.recognitionAllowed(owner) }
            signatures = next
            selected = next.keys
            note = "Referências prontas: ${next.size}. Não analisadas: ${chosen.size - next.size}."
        }
    }

    fun recognize(uri: Uri?) = perform(if (uri == null)
        "Microfone indisponível. Confira a permissão ou escolha um arquivo."
        else "Escolha um arquivo de áudio local com pelo menos cinco segundos.") {
        lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
        phase = "Verificando referências…"
        val refs = ready.filter { app.readReference(owner, catalog.getValue(it)) != null }
            .associateWith { signatures.getValue(it) }
        if (refs.isEmpty()) {
            note = "As referências estão indisponíveis. Verifique o acesso e atualize o índice."
            return@perform
        }
        check(active())
        val pcm = if (uri != null) {
            phase = "Lendo trecho…"
            RecognitionAudio.sample(app, uri)
        } else {
            vm.controller?.pause()
            phase = "Ouvindo por 10 segundos…"
            RecognitionAudio.listen(app) { elapsed -> phase = "Ouvindo · ${10 - elapsed} s restantes" }
        }
        val best = try {
            phase = "Comparando no aparelho…"
            withContext(Dispatchers.Default) { confidentMatch(AcousticMatcher.identify(pcm, refs)) }
        } finally { pcm.fill(0f) }
        if (best == null || !active() || app.readReference(owner, catalog.getValue(best.id)) == null) {
            note = "Sem correspondência segura. Tente um trecho mais claro dos dois primeiros minutos."
        } else {
            found = LocalMatch(best.id, best.score, best.offsetMs)
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requested = awaitingPermission
        awaitingPermission = false
        if (requested && granted && active()) recognize(null)
        else if (!granted) note = "Microfone não autorizado. Você pode comparar um arquivo local."
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && active()) recognize(uri)
    }

    val pad = Modifier.padding(horizontal = 20.dp)
    LazyColumn(state = scroll, contentPadding = PaddingValues(bottom = LocalPlayerInset.current + 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Label("Só neste aparelho", 19, lilac, FontWeight.Bold, pad)
            Label("Escolha até 50 músicas. O Ouvira guarda uma assinatura dos primeiros dois minutos de cada faixa neste perfil. O trecho ouvido é descartado após a comparação.",
                14, muted, modifier = pad.padding(top = 6.dp), lines = 8)
        }
        if (!loaded) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (busy) item {
            Label(phase, 16, lilac, modifier = pad, lines = 2)
            LinearProgressIndicator(pad.fillMaxWidth().padding(vertical = 8.dp))
            OutlinedButton({ cancel() }, pad.fillMaxWidth()) { Text("Cancelar") }
        }
        if (note.isNotBlank()) item { Label(note, 14, muted, modifier = pad, lines = 6) }
        if (ready.isNotEmpty() && !busy) item {
            Column(pad, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Label("Referências disponíveis · ${ready.size}", 15, ink, FontWeight.SemiBold)
                if (mic) Button({
                    if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                        recognize(null)
                    else {
                        awaitingPermission = true
                        permission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }, Modifier.fillMaxWidth(), enabled = !awaitingPermission) {
                    Icon(I.Mic, null)
                    Text(" Ouvir por 10 segundos")
                }
                OutlinedButton({
                    try { picker.launch(arrayOf("audio/*")) }
                    catch (_: android.content.ActivityNotFoundException) { note = "Seletor de arquivos indisponível." }
                }, Modifier.fillMaxWidth()) { Text("Comparar arquivo local") }
                Label("Arquivos usam até 10 segundos do início. A escuta pelo microfone pausa o player.", 13, muted, lines = 4)
            }
        }
        val hit = found
        val song = hit?.let { catalog[it.key] }
        if (hit != null && song != null && app.permits(song)) item {
            val seconds = hit.offset / 1000
            Label("Correspondência · ${hit.score}/100 · ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}",
                14, lilac, modifier = pad, lines = 2)
            ItemRow(I.PlayArrow, song.title, song.artist + " · Tocar") {
                scope.launch {
                    val checked = app.readReference(owner, song)
                    if (checked != null && active()) vm.play(listOf(checked), 0)
                    else { found = null; note = "Faixa indisponível." }
                }
            }
            ItemRow(I.Edit, "Conferir dados e capa") { vm.lookupMetadata(song.id) }
            ItemRow(I.OpenInNew, "Buscar em outros serviços") {
                val terms = initialSearchTerms(song.title, song.artist, song.album, song.fileName)
                vm.musicServices("${terms.artist} ${terms.title}".trim())
            }
        }
        if (loaded && !busy && !damaged) {
            if (catalog.isEmpty()) item {
                ItemRow(I.FolderOpen, "Adicione músicas locais", "Use arquivos do aparelho ou cópias baixadas e atualizadas.") { vm.go("storage") }
            } else item {
                Column(pad, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Label("Seleção · ${chosen.size}/$MAX_REFERENCES", 17, ink, FontWeight.Bold)
                    OutlinedTextField(query, { query = it.take(150) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Filtrar músicas locais") })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton({ selected = (chosen + results.take(MAX_REFERENCES).map { it.first }).take(MAX_REFERENCES).toSet() }) {
                            Text("Marcar até 50")
                        }
                        TextButton({ selected = emptySet() }) { Text("Desmarcar") }
                    }
                    Button({ indexSongs() }, Modifier.fillMaxWidth(), enabled = chosen.isNotEmpty()) {
                        Text(if (signatures.isEmpty()) "Analisar seleção" else "Substituir índice pela seleção")
                    }
                }
            }
        }
        if (!busy && (damaged || signatures.isNotEmpty())) item {
            TextButton({ confirmClear = true }, pad.fillMaxWidth()) { Text("Apagar índice deste perfil") }
        }
        if (!busy && !damaged) items(results, key = { it.first }) { (key, row) ->
            val checked = key in chosen
            ItemRow(if (checked) I.CheckBox else I.CheckBoxOutlineBlank, row.title, row.artist, highlight = checked) {
                when {
                    checked -> selected = chosen - key
                    chosen.size < MAX_REFERENCES -> selected = chosen + key
                    else -> vm.message("Desmarque uma música para escolher outra.")
                }
            }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("Apagar as referências?") },
        text = { Text("Os arquivos de música e as playlists serão mantidos.") },
        dismissButton = { TextButton({ confirmClear = false }) { Text("Cancelar") } },
        confirmButton = { TextButton({
            confirmClear = false
            perform("Não foi possível apagar o índice.") {
                store.clear()
                signatures = emptyMap()
                selected = emptySet()
                damaged = false
                note = "Índice apagado."
            }
        }) { Text("Apagar") } })
}
