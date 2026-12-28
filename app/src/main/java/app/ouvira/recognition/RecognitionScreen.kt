package app.ouvira

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean

@Composable internal fun RecognitionScreen(vm: LibraryModel) {
    val app = vm.app
    val owner = remember { app.profiles.active }
    val revision by FamilyGate.revision(app).collectAsStateWithLifecycle()
    val allowed = remember(revision, app.profiles.active) { app.recognitionAllowed(owner) }
    Column(Modifier.fillMaxSize()) {
        Top("Reconhecer música", vm::back)
        if (!allowed) {
            Label("Reconhecimento indisponível neste perfil.", modifier = Modifier.padding(20.dp), lines = 3)
        } else if (vm.recognitionVisible()) RecognitionContent(vm, owner)
    }
}

private fun LibraryModel.recognitionVisible() = stack.lastOrNull() == "recognize" && !full && panel == null

private data class LocalMatch(val key: String, val score: Int, val offset: Long)
private data class RecognitionProgress(val label: String, val fraction: Float? = null)

@Composable private fun RecognitionContent(vm: LibraryModel, owner: ProfileLibrary) {
    val app = vm.app
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val store = remember(owner) { RecognitionIndex(app.noBackupFilesDir, owner.id) }
    var signatures by remember { mutableStateOf<Map<String, ByteArray>>(emptyMap()) }
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    var found by remember { mutableStateOf<LocalMatch?>(null) }
    var query by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf<RecognitionProgress?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var damaged by remember { mutableStateOf(false) }
    val requests = remember { RecognitionRequests() }
    val closed = remember(lifecycle) { AtomicBoolean(false) }
    val mic = remember { app.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) }
    val songs by produceState<RecognitionCatalog?>(null, owner, lifecycle) {
        var previous = RecognitionCatalog.Empty
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // StateFlow conflates changes while a pass finishes, including the initial scan.
            owner.library.collect { snapshot ->
                if (snapshot !== app.loadingLibrary) {
                    previous = withContext(Dispatchers.Default) { previous.update(snapshot.songs) }
                    value = previous
                }
            }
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
    val catalog = songs?.byKey.orEmpty()
    val chosen = selected.orEmpty().filterTo(linkedSetOf()) { it in catalog }
    val ready = signatures.keys.filter { it in catalog }
    val busy = work != null
    val controlsEnabled = !busy && requests.pending == null
    val scroll = rememberLazyListState()
    LaunchedEffect(busy) { if (busy) scroll.scrollToItem(0) }
    val term = remember(query) { query.trim().folded() }
    val allRows = songs?.rows.orEmpty()
    val filtered by produceState<Pair<String, List<Map.Entry<String, Song>>>?>(null, songs, term) {
        if (term.isEmpty()) { value = null; return@produceState }
        value = term to withContext(Dispatchers.Default) {
            allRows.filter { entry ->
                ensureActive()
                term in entry.value.searchText
            }
        }
    }
    val results = if (term.isEmpty()) allRows else filtered?.takeIf { it.first == term }?.second.orEmpty()
    val loaded = selected != null && songs != null
    fun active() = !closed.get() && vm.recognitionVisible() && app.recognitionAllowed(owner)
    fun foreground() = active() && lifecycle.currentStateFlow.value == Lifecycle.State.RESUMED
    fun requireForeground() {
        if (!foreground()) throw CancellationException("Tela de reconhecimento ocultada")
    }
    fun perform(errorText: String, permissionError: String = errorText, task: suspend () -> Unit) {
        if (work != null || !active() || requests.pending != null) return
        note = ""
        found = null
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                yield()
                progress = RecognitionProgress("Preparando…")
                lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
                requireForeground()
                task()
            }
            catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { if (isActive) note = permissionError }
            catch (_: Exception) { if (isActive) note = errorText }
            finally { progress = null; work = null }
        }
        if (!job.isCompleted) work = job
    }
    fun cancel() {
        work?.cancel()
        if (work != null) note = "Operação interrompida."
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) cancel()
            if (event == Lifecycle.Event.ON_STOP) requests.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            closed.set(true)
            requests.close()
            lifecycle.removeObserver(observer)
            work?.cancel()
        }
    }

    suspend fun saveIndex(stillPermitted: () -> Boolean, save: suspend (() -> Boolean) -> Unit, saved: () -> Unit) {
        val operation = currentCoroutineContext().job
        // Keep the in-memory index in sync if pausing races the atomic write's completion.
        withContext(NonCancellable) {
            save { operation.isActive && foreground() && stillPermitted() }
            saved()
        }
    }

    fun indexSongs() = perform("Não foi possível atualizar o índice. As referências anteriores foram mantidas.") {
        val requested = chosen.associateWith(catalog::getValue)
        val update = updateReferences(requested, signatures,
            validate = { song ->
                requireForeground()
                app.readReference(owner, song)
            },
            fingerprint = { song ->
                try {
                    val pcm = RecognitionAudio.decode(app, song.local.toUri())
                    try { withContext(Dispatchers.Default) { AcousticMatcher.fingerprint(pcm) } }
                    finally { pcm.fill(0f) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            },
            onProgress = { processed ->
                progress = RecognitionProgress("Processando faixa ${processed + 1} de ${requested.size}…",
                    0.8f * processed / requested.size)
            },
            onVerify = { processed, total ->
                progress = RecognitionProgress("Confirmando acesso · ${processed + 1}/$total…",
                    0.8f + 0.2f * processed / total)
            },
        )
        val next = update.signatures
        val summary = buildString {
            if (next.isEmpty()) append("Nenhuma referência pronta. O índice anterior foi mantido.")
            else append("Referências prontas: ${next.size}. Reaproveitadas: ${update.reused}.")
            if (update.unavailable > 0) append(" Sem acesso ou com cópia desatualizada: ${update.unavailable}.")
            if (update.unreadable > 0) append(" Sem áudio analisável: ${update.unreadable}. Verifique o formato, a duração e o silêncio.")
        }
        if (next.isEmpty()) {
            note = summary
        } else {
            progress = RecognitionProgress("Salvando referências deste perfil…", 1f)
            saveIndex({ next.keys.all { app.permits(requested.getValue(it)) } }, { store.replace(next, it) }) {
                signatures = next
                note = summary
            }
        }
    }

    val microphonePermission = "Microfone não autorizado. Permita o acesso nas configurações do Android ou compare um arquivo local."
    fun microphoneGranted() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    fun recognize(uri: Uri?) = perform(
        if (uri == null) "Não foi possível gravar o trecho. Verifique se o microfone está disponível ou compare um arquivo local."
        else "Não foi possível ler o trecho. Escolha um arquivo de áudio no aparelho com pelo menos cinco segundos.",
        permissionError = if (uri == null) microphonePermission else "Sem acesso ao arquivo. Escolha novamente uma cópia no aparelho.",
    ) {
        if (uri == null && !microphoneGranted()) throw SecurityException()
        val refs = linkedMapOf<String, ByteArray>()
        for ((i, key) in ready.withIndex()) {
            requireForeground()
            progress = RecognitionProgress("Verificando referências · ${i + 1}/${ready.size}…", i.toFloat() / ready.size)
            if (app.readReference(owner, catalog.getValue(key)) != null) refs[key] = signatures.getValue(key)
        }
        if (refs.isEmpty()) {
            note = "As referências estão indisponíveis. Verifique o acesso e atualize o índice."
            return@perform
        }
        requireForeground()
        val pcm = if (uri != null) {
            progress = RecognitionProgress("Lendo trecho…")
            RecognitionAudio.sample(app, uri)
        } else {
            if (!microphoneGranted()) throw SecurityException()
            vm.controller?.pause()
            progress = RecognitionProgress("Ouvindo por 10 segundos…", 0f)
            RecognitionAudio.listen(app, isVisible = ::foreground) { elapsed ->
                withContext(Dispatchers.Main.immediate) {
                    requireForeground()
                    progress = RecognitionProgress("Ouvindo · ${10 - elapsed} s restantes", elapsed / 10f)
                }
            }
        }
        val best = try {
            requireForeground()
            progress = RecognitionProgress("Comparando no aparelho…")
            val permitted = refs.filterKeys { app.permits(catalog.getValue(it)) }
            if (permitted.isEmpty()) {
                note = "As referências ficaram indisponíveis. Verifique o acesso às faixas."
                return@perform
            }
            withContext(Dispatchers.Default) { confidentMatch(AcousticMatcher.identify(pcm, permitted)) }
        } finally { pcm.fill(0f) }
        requireForeground()
        if (best == null) {
            note = "Sem correspondência segura. Tente um trecho mais claro dos dois primeiros minutos."
        } else if (app.readReference(owner, catalog.getValue(best.id)) == null) {
            note = "A faixa reconhecida ficou indisponível. Verifique a cópia local e o acesso."
        } else {
            requireForeground()
            found = LocalMatch(best.id, best.score, best.offsetMs)
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requested = requests.pending == RecognitionRequest.Microphone
        val mayListen = requests.take(RecognitionRequest.Microphone)
        if (requested && active()) {
            when {
                !granted -> note = microphonePermission
                mayListen -> recognize(null)
                else -> note = "Microfone autorizado. Toque em Ouvir por 10 segundos para começar."
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (requests.take(RecognitionRequest.LocalFile) && uri != null && active()) recognize(uri)
    }
    fun launchRequest(request: RecognitionRequest, error: String, launch: () -> Unit) {
        if (!foreground() || !controlsEnabled || !requests.begin(request)) return
        note = ""
        try { launch() }
        catch (_: ActivityNotFoundException) { requests.take(request); note = error }
        catch (_: IllegalStateException) { requests.take(request); note = error }
        catch (_: SecurityException) { requests.take(request); note = error }
    }

    fun useMatch(song: Song, action: (Song) -> Unit) {
        scope.launch {
            if (!foreground() || work != null || requests.pending != null) return@launch
            val checked = try { app.readReference(owner, song) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
            if (!foreground() || work != null || requests.pending != null) return@launch
            if (checked != null) action(checked)
            else { found = null; note = "Faixa indisponível." }
        }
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
            val current = progress ?: RecognitionProgress("Preparando…")
            Label(current.label, 16, lilac, modifier = pad, lines = 2)
            val bar = pad.fillMaxWidth().padding(vertical = 8.dp)
            val fraction = current.fraction
            if (fraction == null) LinearProgressIndicator(bar)
            else LinearProgressIndicator(progress = { fraction }, modifier = bar)
            OutlinedButton({ cancel() }, pad.fillMaxWidth()) { Text("Cancelar") }
        }
        if (note.isNotBlank()) item { Label(note, 14, muted, modifier = pad, lines = 6) }
        if (loaded && !busy && ready.size < signatures.size) item {
            Label("Referências sem cópia local atual e acessível · ${signatures.size - ready.size}. Atualize a seleção.",
                14, muted, modifier = pad, lines = 4)
        }
        if (ready.isNotEmpty() && !busy) item {
            Column(pad, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Label("Referências disponíveis · ${ready.size}", 15, ink, FontWeight.SemiBold)
                if (mic) Button({
                    if (foreground() && microphoneGranted()) recognize(null)
                    else launchRequest(RecognitionRequest.Microphone, microphonePermission) {
                        permission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }, Modifier.fillMaxWidth(), enabled = controlsEnabled) {
                    Icon(I.Mic, null)
                    Text(" Ouvir por 10 segundos")
                }
                OutlinedButton({
                    launchRequest(RecognitionRequest.LocalFile, "Seletor de arquivos indisponível.") {
                        picker.launch(arrayOf("audio/*"))
                    }
                }, Modifier.fillMaxWidth(), enabled = controlsEnabled) { Text("Comparar arquivo local") }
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
                useMatch(song) { vm.play(listOf(it), 0) }
            }
            ItemRow(I.Edit, "Conferir dados e capa") { useMatch(song) { vm.lookupMetadata(it.id) } }
            ItemRow(I.OpenInNew, "Buscar em outros serviços") {
                useMatch(song) {
                    val terms = initialSearchTerms(it.title, it.artist, it.album, it.fileName)
                    vm.musicServices("${terms.artist} ${terms.title}".trim())
                }
            }
        }
        if (loaded && controlsEnabled && !damaged) {
            if (catalog.isEmpty()) item {
                ItemRow(I.FolderOpen, "Adicione músicas locais", "Use arquivos do aparelho ou cópias baixadas e atualizadas.") { vm.go("storage") }
            } else item {
                Column(pad, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Label("Seleção · ${chosen.size}/$MAX_REFERENCES", 17, ink, FontWeight.Bold)
                    OutlinedTextField(query, { query = it.take(150) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Filtrar músicas locais") })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton({
                            val shown = results.asSequence().map { it.key }.filter { key ->
                                key !in chosen && catalog[key]?.let { term in it.searchText } == true
                            }
                            selected = chosen + shown.take(MAX_REFERENCES - chosen.size).toList()
                        }) {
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
        if (controlsEnabled && (damaged || signatures.isNotEmpty())) item {
            TextButton({ confirmClear = true }, pad.fillMaxWidth()) { Text("Apagar índice deste perfil") }
        }
        if (controlsEnabled && !damaged) items(results, key = { it.key }) { item ->
            val key = item.key
            val row = catalog[key] ?: return@items
            if (!app.permits(row)) return@items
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
                saveIndex({ true }, { store.clear(it) }) {
                    signatures = emptyMap()
                    selected = emptySet()
                    damaged = false
                    note = "Índice apagado."
                }
            }
        }) { Text("Apagar") } })
}
