package app.ouvira

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
fun ImportScreen(vm: LibraryModel, onBack: () -> Unit, initialListId: String? = null, initialPosition: Int? = null) {
    val library by vm.library.collectAsStateWithLifecycle()
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val progress by vm.app.progress.collectAsStateWithLifecycle()
    ImportFileWorkflow(vm.app, library, jobs, progress, onBack, canStream = { vm.app.online() },
        onPlay = { vm.play(it, 0) }, onDownload = vm::trip, onTransfers = { vm.go("driveDownloads") },
        initialListId = initialListId, initialPosition = initialPosition)
}

@Composable
internal fun ImportFileWorkflow(
    context: Context, library: LibraryIndex, jobs: List<Transfer>, progress: Pair<String, Int>?,
    onBack: () -> Unit, canStream: () -> Boolean, onPlay: (List<Song>) -> Unit,
    onDownload: (List<Song>) -> Unit, onTransfers: () -> Unit,
    initialListId: String? = null, initialPosition: Int? = null,
) {
    val store = remember(context) { ImportLibraryStore(context) }
    var profile by remember(store) { mutableStateOf(store.activeProfile()) }
    val initialProfile = rememberSaveable(initialListId, initialPosition) { store.activeProfile() }
    var opened by rememberSaveable(initialListId, initialPosition) { mutableStateOf(false) }
    DisposableEffect(store) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "active" || key == null) profile = store.activeProfile()
        }
        store.profiles.registerOnSharedPreferenceChangeListener(listener)
        profile = store.activeProfile()
        onDispose { store.profiles.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    key(profile) {
        ProfileImportScreen(context, store, profile, library, jobs, progress, onBack, canStream, onPlay, onDownload, onTransfers,
            initialListId.takeIf { !opened && profile == initialProfile }, initialPosition, onInitialOpened = { opened = true })
    }
}

@Composable
private fun ProfileImportScreen(
    context: Context, store: ImportLibraryStore, profile: String, library: LibraryIndex, jobs: List<Transfer>,
    progress: Pair<String, Int>?, onBack: () -> Unit, canStream: () -> Boolean, onPlay: (List<Song>) -> Unit,
    onDownload: (List<Song>) -> Unit, onTransfers: () -> Unit,
    initialListId: String?, initialPosition: Int?, onInitialOpened: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resolver = context.contentResolver
    var saved by remember { mutableStateOf<List<ImportedPlaylist>?>(null) }
    var drafts by remember { mutableStateOf(emptyList<ImportedPlaylist>()) }
    var csv by remember { mutableStateOf<ImportCsv?>(null) }
    var restore by remember { mutableStateOf<List<ImportedPlaylist>?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var viewingDraft by rememberSaveable { mutableStateOf(false) }
    var review by rememberSaveable { mutableStateOf<Int?>(null) }
    var documentProfile by rememberSaveable { mutableStateOf<String?>(null) }
    var csvExportId by rememberSaveable { mutableStateOf<String?>(null) }
    var choosingDestination by remember { mutableStateOf(false) }
    var comparison by remember { mutableStateOf<ImportComparison?>(null) }
    var confirmUpdate by remember(comparison) { mutableStateOf(false) }
    var keepUncertainChoices by remember(comparison) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    val matcherState = remember(library) { mutableStateOf<ImportMatcher?>(null) }
    val matcher by matcherState
    LaunchedEffect(library) { matcherState.value = withContext(Dispatchers.Default) { ImportMatcher(library) } }

    fun withProfile(action: () -> Unit) {
        if (store.activeProfile() == profile) action()
        else note = "O perfil mudou. Abra a biblioteca do perfil ativo."
    }

    fun operation(action: suspend () -> Unit) {
        if (busy) return
        withProfile {
            busy = true
            note = ""
            scope.launch {
                try { action() }
                catch (error: CancellationException) { throw error }
                catch (error: ImportFileError) { note = error.message.orEmpty() }
                catch (_: Exception) { note = "Não foi possível concluir. Confira o formato do arquivo e o acesso ao local." }
                finally { busy = false }
            }
        }
    }

    LaunchedEffect(store) {
        try { saved = withContext(Dispatchers.IO) { store.load(profile) } }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { note = "Não foi possível ler as playlists salvas neste perfil." }
    }

    LaunchedEffect(saved, initialListId, initialPosition) {
        val lists = saved ?: return@LaunchedEffect
        if (initialListId == null || store.activeProfile() != profile) return@LaunchedEffect
        onInitialOpened()
        val target = lists.firstOrNull { it.id == initialListId }
        if (target == null) {
            note = "Esta playlist não está salva neste perfil."
        } else {
            viewingDraft = false
            selectedId = target.id
            review = initialPosition?.takeIf { it in target.entries.indices }
        }
    }

    fun selectDraft(list: ImportedPlaylist) {
        viewingDraft = true
        selectedId = list.id
        review = null
    }

    fun offerDrafts(lists: List<ImportedPlaylist>) {
        drafts = lists.distinctBy { it.id }
        if (drafts.size == 1) selectDraft(drafts.single())
    }

    fun receive(uri: Uri?, onRead: suspend (Uri) -> Unit) {
        val owner = documentProfile
        documentProfile = null
        if (uri != null && owner == profile) operation { onRead(uri) }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        receive(uri) { document ->
            val result = withContext(Dispatchers.IO) {
                val name = resolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "Playlist importada"
                val bytes = resolver.openInputStream(document)?.use { it.readImportFile() } ?: throw IOException()
                parseImport(name, bytes)
            }
            csv = result.csv
            offerDrafts(withContext(Dispatchers.Default) { result.lists.map { it.draft() } })
        }
    }
    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        receive(uri) { document ->
            restore = withContext(Dispatchers.IO) {
                val bytes = resolver.openInputStream(document)?.use { it.readImportFile() } ?: throw IOException()
                ImportBackup.read(bytes)
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        receive(uri) { document ->
            val lists = saved ?: withContext(Dispatchers.IO) { store.load(profile) }
            if (lists.isEmpty()) throw ImportFileError("Salve uma playlist antes de exportar.")
            withContext(Dispatchers.IO) {
                val bytes = ImportBackup.write(lists).toByteArray(Charsets.UTF_8)
                val output = resolver.openOutputStream(document, "wt") ?: throw IOException()
                output.use { it.write(bytes) }
            }
            note = "Backup de playlists exportado."
        }
    }
    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val id = csvExportId
        csvExportId = null
        receive(uri) { document ->
            withContext(Dispatchers.IO) {
                val playlist = store.load(profile).firstOrNull { it.id == id }
                    ?: throw ImportFileError("A playlist não está mais disponível neste perfil.")
                val output = resolver.openOutputStream(document, "wt") ?: throw IOException()
                output.bufferedWriter(Charsets.UTF_8).use { writePortableImportCsv(playlist, it) }
            }
            note = "Playlist exportada em CSV."
        }
    }
    fun launchPicker(launch: () -> Unit) = withProfile {
        documentProfile = profile
        launch()
    }

    val stored = if (viewingDraft) null else saved.orEmpty().firstOrNull { it.id == selectedId }
    val list = if (viewingDraft) drafts.firstOrNull { it.id == selectedId } else stored
    val identical = remember(list, saved) {
        list != null && saved.orEmpty().any { it.sameFileTracks(list) }
    }
    val matchState = remember(matcher, list) { mutableStateOf<List<ImportMatch>?>(null) }
    val matches by matchState
    LaunchedEffect(matcher, list) {
        val engine = matcher ?: return@LaunchedEffect
        val entries = list?.entries ?: return@LaunchedEffect
        matchState.value = withContext(Dispatchers.Default) {
            val seen = mutableMapOf<ImportEntry, ImportMatch>()
            entries.map { seen.getOrPut(it) { engine.match(it) } }
        }
    }

    fun back() {
        if (busy) return
        when {
            comparison != null -> comparison = null
            choosingDestination -> choosingDestination = false
            review != null -> review = null
            list != null -> {
                viewingDraft = false
                selectedId = null
            }
            csv != null -> csv = null
            drafts.isNotEmpty() -> drafts = emptyList()
            else -> onBack()
        }
        note = ""
    }
    BackHandler(choosingDestination || review != null || list != null || csv != null || drafts.isNotEmpty() || busy) { back() }

    fun choose(position: Int, choice: ImportChoice?) {
        val current = list ?: return
        operation {
            if (stored != null) {
                saved = withContext(Dispatchers.IO) { store.choose(profile, current.id, position, choice) }
            } else {
                val entries = current.entries.toMutableList()
                entries[position] = entries[position].copy(choice = choice)
                drafts = drafts.map { if (it.id == current.id) current.copy(entries = entries) else it }
            }
            review = null
        }
    }

    fun finishDraft(draft: ImportedPlaylist, destinationId: String) {
        drafts = drafts.filterNot { it.id == draft.id }
        viewingDraft = false
        selectedId = destinationId
        comparison = null
        choosingDestination = false
    }

    fun saveDraft(draft: ImportedPlaylist, asCopy: Boolean = false) = operation {
        val (id, lists) = withContext(Dispatchers.IO) { store.saveFile(profile, draft, asCopy) }
        saved = lists
        finishDraft(draft, id)
        note = when {
            asCopy -> "Cópia salva neste perfil."
            identical -> "Esta playlist já foi importada. As associações foram mantidas."
            else -> "Playlist salva neste perfil."
        }
    }

    val currentComparison = comparison
    val reviewIndex = review
    val reviewEntry = list?.entries?.getOrNull(reviewIndex ?: -1)
    val csvDocument = csv
    Column(Modifier.fillMaxSize()) {
        Top(when {
            currentComparison != null -> "Comparar playlists"
            choosingDestination -> "Escolher playlist de destino"
            reviewEntry != null -> "Associar faixa"
            list != null -> if (stored == null) "Prévia da importação" else "Playlist importada"
            csvDocument != null -> "Colunas do CSV"
            drafts.isNotEmpty() -> "Playlists no arquivo"
            else -> "Importar playlists"
        }, ::back)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (note.isNotEmpty()) Text(note, Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        when {
            currentComparison != null -> ImportComparisonPreview(
                currentComparison, busy, keepUncertainChoices, { keepUncertainChoices = it },
                onUpdate = { confirmUpdate = true }, onCopy = { saveDraft(currentComparison.incoming, asCopy = true) },
            )
            choosingDestination && list != null -> ImportListPicker(saved.orEmpty()) { destination ->
                operation { comparison = withContext(Dispatchers.Default) { ImportComparison(destination, list) } }
            }
            reviewIndex != null && reviewEntry != null && matcher != null -> ImportReview(
                position = reviewIndex, entry = reviewEntry, match = matches?.getOrNull(reviewIndex),
                matcher = matcher!!, busy = busy, onChoose = { choose(reviewIndex, it?.asImportChoice()) },
                onListen = { song -> withProfile { onPlay(listOf(song)) } },
            )
            reviewEntry != null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            list != null -> ImportPlaylistDetail(
                playlist = list, matches = matches, saved = stored != null, busy = busy,
                jobs = jobs, progress = progress, onReview = { if (!busy) review = it },
                onSave = { saveDraft(list) },
                identical = identical,
                onCompare = if (stored == null && saved.orEmpty().isNotEmpty()) ({
                    operation {
                        saved = withContext(Dispatchers.IO) { store.load(profile) }
                        if (saved.orEmpty().isEmpty()) note = "Não há playlists salvas neste perfil."
                        else choosingDestination = true
                    }
                }) else null,
                onExportCsv = { launchPicker {
                    csvExportId = list.id
                    exportCsv.launch("Ouvira-playlist.csv")
                } },
                onPlay = { songs -> withProfile {
                    val queue = if (canStream()) songs else songs.filter { it.offline }
                    if (queue.isEmpty()) note = "As faixas disponíveis precisam de internet."
                    else onPlay(queue)
                } },
                onDownload = { songs -> withProfile { onDownload(songs) } },
                onTransfers = { withProfile(onTransfers) },
            )
            csvDocument != null -> key(csvDocument) {
                ImportCsvMapping(csvDocument, busy) { columns -> operation {
                    val draft = withContext(Dispatchers.Default) { csvDocument.playlist(columns).draft() }
                    csv = null
                    offerDrafts(listOf(draft))
                } }
            }
            drafts.isNotEmpty() -> ImportListPicker(drafts) { selectDraft(it) }
            else -> ImportLibraryHome(saved, busy, { viewingDraft = false; selectedId = it.id },
                onImport = { launchPicker { pick.launch(arrayOf("*/*")) } },
                onRestore = { launchPicker { pickBackup.launch(arrayOf("*/*")) } },
                onExport = { launchPicker { export.launch("Ouvira-playlists.json") } },
            )
        }
    }

    if (confirmUpdate && currentComparison != null) {
        AlertDialog(
            onDismissRequest = { confirmUpdate = false },
            title = { Text("Atualizar playlist salva?") },
            text = { Text("A playlist ${currentComparison.destination.name} receberá as faixas e a ordem mostradas na prévia.") },
            dismissButton = { TextButton({ confirmUpdate = false }) { Text("Cancelar") } },
            confirmButton = { TextButton({
                confirmUpdate = false
                val keepChoices = keepUncertainChoices
                operation {
                    try {
                        saved = withContext(Dispatchers.IO) { store.applyComparison(profile, currentComparison, keepChoices) }
                        finishDraft(currentComparison.incoming, currentComparison.destination.id)
                        note = "Playlist atualizada neste perfil."
                    } catch (error: ImportFileError) {
                        saved = withContext(Dispatchers.IO) { store.load(profile) }
                        comparison = null
                        if (saved.orEmpty().isEmpty()) choosingDestination = false
                        throw error
                    }
                }
            }, enabled = !busy) { Text("Confirmar atualização") } },
        )
    }

    restore?.let { backup ->
        AlertDialog(
            onDismissRequest = { restore = null },
            title = { Text("Restaurar playlists?") },
            text = { Text("${backup.size} playlists e ${backup.sumOf { it.entries.size }} faixas no arquivo. A restauração mantém as listas existentes e procura as faixas na biblioteca deste perfil.") },
            dismissButton = { TextButton({ restore = null }) { Text("Cancelar") } },
            confirmButton = { TextButton({
                restore = null
                operation {
                    saved = withContext(Dispatchers.IO) { store.restore(profile, backup) }
                    note = "Backup conferido. Abra uma playlist para revisar as pendências."
                }
            }, enabled = !busy) { Text("Restaurar") } },
        )
    }
}

@Composable
private fun ImportLibraryHome(
    saved: List<ImportedPlaylist>?, busy: Boolean, onSelect: (ImportedPlaylist) -> Unit,
    onImport: () -> Unit, onRestore: () -> Unit, onExport: () -> Unit,
) {
    LazyColumn(contentPadding = importPadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Escolha um arquivo Spotify JSON, CSV, M3U, M3U8 ou Apple XML para localizar as faixas na sua biblioteca.")
            Button(onImport, Modifier.fillMaxWidth().padding(top = 10.dp), enabled = !busy && saved != null) {
                Text("Escolher arquivo")
            }
        }
        if (saved.orEmpty().isNotEmpty()) {
            item { Text("Playlists importadas", style = MaterialTheme.typography.titleMedium) }
            items(saved.orEmpty(), key = { it.id }) { list -> ImportListRow(list) { onSelect(list) } }
        }
        item {
            HorizontalDivider(Modifier.padding(vertical = 10.dp))
            Text("Backup de playlists", style = MaterialTheme.typography.titleMedium)
            Text("Inclui a ordem, as pendências e os metadados das associações.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onRestore, Modifier.fillMaxWidth(), enabled = !busy && saved != null) { Text("Restaurar backup") }
            OutlinedButton(onExport, Modifier.fillMaxWidth(), enabled = !busy && saved.orEmpty().isNotEmpty()) { Text("Exportar backup") }
        }
    }
}

@Composable
private fun ImportListPicker(drafts: List<ImportedPlaylist>, onSelect: (ImportedPlaylist) -> Unit) {
    LazyColumn(contentPadding = importPadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(drafts, key = { it.id }) { list -> ImportListRow(list) { onSelect(list) } }
    }
}

@Composable
private fun ImportListRow(list: ImportedPlaylist, onClick: () -> Unit) {
    ListItem(headlineContent = { Text(list.name) }, supportingContent = { Text("${list.entries.size} faixas") },
        modifier = Modifier.clickable(onClick = onClick))
}

@Composable
internal fun importPadding() = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp + LocalPlayerInset.current)
