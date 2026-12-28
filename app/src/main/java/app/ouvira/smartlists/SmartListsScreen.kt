package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private sealed interface SmartListRecords {
    data object Loading : SmartListRecords
    data object Failed : SmartListRecords
    data class Loaded(val lists: List<SmartList>) : SmartListRecords
}

@Composable
internal fun SmartListsScreen(vm: LibraryModel, onBack: () -> Unit) {
    val app = vm.app
    val library = remember(vm) { SmartListLibrary(app, app.profiles.active) }
    val recordsFlow: Flow<SmartListRecords> = remember(library) {
        library.store.records.map { lists ->
            if (lists == null) SmartListRecords.Failed else SmartListRecords.Loaded(lists)
        }
    }
    val records by recordsFlow.collectAsStateWithLifecycle(initialValue = SmartListRecords.Loading)
    var selectedId by remember(library) { mutableStateOf<String?>(null) }
    var draft by remember(library) { mutableStateOf<SmartListDraft?>(null) }
    var removing by remember(library) { mutableStateOf<SmartList?>(null) }
    var working by remember(library) { mutableStateOf(false) }
    var refresh by remember(library) { mutableIntStateOf(0) }
    val history by library.historyChanges.collectAsStateWithLifecycle(initialValue = library.historyEnabled)

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(library) { app.travelProfileChanges().collect { refresh++ } }
    if (!library.isActive) return

    val saved = (records as? SmartListRecords.Loaded)?.lists.orEmpty()
    val selected = saved.firstOrNull { it.id == selectedId }
    val editing = draft
    val rules = if (editing != null) editing.rules else selected?.rules
    val preview = smartListPreview(library, rules, history, refresh)
    val tv = isTelevision()
    val back: () -> Unit = {
        when {
            editing != null -> draft = null
            selectedId != null -> selectedId = null
            else -> onBack()
        }
    }
    BackHandler(enabled = editing != null || selectedId != null, onBack = back)

    fun perform(action: suspend () -> Unit) {
        if (working) return
        working = true
        vm.task { try { action() } finally { working = false } }
    }

    Column(Modifier.fillMaxSize()) {
        Top(when {
            editing?.previous != null -> "Editar regras"
            editing != null -> "Nova playlist"
            else -> "Playlists dinâmicas"
        }, back)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            key(editing != null, selected?.id) {
                val focus = remember { FocusRequester() }
                LazyColumn(
                    Modifier.widthIn(max = 680.dp).fillMaxWidth(),
                    contentPadding = PaddingValues(
                        start = if (tv) 32.dp else 16.dp, end = if (tv) 32.dp else 16.dp,
                        top = 4.dp, bottom = LocalPlayerInset.current + 20.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when {
                        editing != null -> {
                            item {
                                SmartListEditor(editing, history, !working, focus) { draft = it }
                                SmartListInitialFocus(tv, focus)
                            }
                            item {
                                Button(
                                    enabled = editing.name.isNotBlank() && rules != null && !working,
                                    onClick = {
                                        val valid = editing.rules ?: return@Button
                                        perform {
                                            val savedList = library.save(editing.previous, editing.name, valid)
                                            selectedId = savedList.id
                                            draft = null
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().smartListFocus()
                                ) { Text("Salvar regras") }
                            }
                            smartListPreviewRows(preview, editor = true) { refresh++ }
                        }
                        selected != null -> {
                            item {
                                SmartListDetail(selected, preview.songs.isNotEmpty() && !working, !working, focus,
                                    onEdit = { draft = SmartListDraft(selected) },
                                    onDelete = { removing = selected },
                                    onPlay = { local -> perform { library.play(vm, selected, local) } },
                                    onCopy = {
                                        perform {
                                            val copy = library.copyForTravel(selected)
                                            vm.message("“$copy” salva nas playlists do Modo Viagem.")
                                        }
                                    })
                                SmartListInitialFocus(tv, focus)
                            }
                            smartListPreviewRows(preview, editor = false) { refresh++ }
                        }
                        records is SmartListRecords.Loaded -> {
                            item {
                                Button(onClick = { draft = SmartListDraft(null) }, enabled = !working,
                                    modifier = Modifier.fillMaxWidth().focusRequester(focus).smartListFocus()) {
                                    Text("Criar playlist dinâmica")
                                }
                                SmartListInitialFocus(tv, focus)
                            }
                            if (saved.isEmpty()) item { Text("Crie regras para montar playlists com músicas da sua biblioteca.") }
                            items(saved, key = { it.id }) { entry ->
                                OutlinedButton(onClick = { selectedId = entry.id }, enabled = !working,
                                    modifier = Modifier.fillMaxWidth().smartListFocus()) {
                                    Text(entry.name, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        records == SmartListRecords.Failed -> item { Text("Não foi possível ler as playlists deste perfil.") }
                        else -> item { Text("Carregando playlists…") }
                    }
                }
            }
        }
    }
    removing?.let { entry ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Excluir playlist dinâmica?") },
            text = { Text("As faixas e as playlists comuns já salvas serão mantidas.") },
            confirmButton = {
                TextButton(enabled = !working, modifier = Modifier.smartListFocus(), onClick = {
                    removing = null
                    perform { library.delete(entry); selectedId = null }
                }) { Text("Excluir regras") }
            },
            dismissButton = {
                val focus = remember { FocusRequester() }
                TextButton(onClick = { removing = null }, modifier = Modifier.focusRequester(focus).smartListFocus()) {
                    Text("Cancelar")
                }
                SmartListInitialFocus(tv, focus)
            }
        )
    }
}

@Composable
private fun SmartListDetail(
    entry: SmartList,
    hasSongs: Boolean,
    enabled: Boolean,
    editFocus: FocusRequester,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onPlay: (Boolean) -> Unit,
    onCopy: () -> Unit
) {
    var onlyLocal by remember(entry.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(entry.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onEdit, enabled = enabled,
                modifier = Modifier.focusRequester(editFocus).smartListFocus()) { Text("Editar") }
            TextButton(onClick = onDelete, enabled = enabled, modifier = Modifier.smartListFocus()) { Text("Excluir") }
        }
        if (entry.rules.offline) Text("Reprodução no aparelho", style = MaterialTheme.typography.bodyMedium)
        else SmartListToggle("Tocar só do aparelho", onlyLocal, enabled) { onlyLocal = it }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = hasSongs, onClick = { onPlay(onlyLocal) }, modifier = Modifier.smartListFocus()) { Text("Tocar") }
            OutlinedButton(enabled = hasSongs, onClick = onCopy, modifier = Modifier.smartListFocus()) {
                Text("Salvar para Viagem")
            }
        }
    }
}

private data class SmartListPreview(val label: String, val songs: List<Song> = emptyList(), val retry: Boolean = false)

@Composable
private fun smartListPreview(library: SmartListLibrary, rules: SmartListRules?, history: Boolean, refresh: Int): SmartListPreview {
    val catalog by library.profile.library.collectAsStateWithLifecycle()
    val policy by library.policy.collectAsStateWithLifecycle()
    val family by library.family.collectAsStateWithLifecycle()
    val usesHistory = rules?.usesHistory == true && history
    var historyRevision by remember(library, usesHistory) { mutableIntStateOf(0) }
    LaunchedEffect(library, usesHistory) {
        if (usesHistory) library.profile.db.dao().listening().collect { historyRevision++ }
    }
    LaunchedEffect(library, rules?.recent, history) {
        if (rules?.recent == true && history) while (true) {
            delay(60_000)
            historyRevision++
        }
    }
    if (rules == null) return SmartListPreview("Confira a duração e o limite de faixas.")
    if (rules.usesHistory && !history) return SmartListPreview("Ative o registro em Minha escuta para ver as faixas desta playlist.")
    var preview by remember(library, rules, catalog, family, policy, refresh, historyRevision) {
        mutableStateOf(SmartListPreview("Atualizando prévia…"))
    }
    LaunchedEffect(library, rules, catalog, family, policy, refresh, historyRevision) {
        preview = try {
            val songs = library.preview(rules)
            val label = when (songs.size) {
                0 -> "Nenhuma faixa atende a estas regras."
                1 -> "1 faixa"
                else -> "${songs.size} faixas"
            }
            SmartListPreview(label, songs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            SmartListPreview("Não foi possível atualizar a prévia.", retry = true)
        }
    }
    return preview
}

private fun LazyListScope.smartListPreviewRows(preview: SmartListPreview, editor: Boolean, onRetry: () -> Unit) {
    item {
        Column {
            Text("Prévia", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            Text(preview.label, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (preview.retry) TextButton(onClick = onRetry, modifier = Modifier.smartListFocus()) { Text("Atualizar") }
        }
    }
    items(if (editor) preview.songs.take(8) else preview.songs, key = { "preview:${it.id}" }) { song ->
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(song.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (song.artist.isNotBlank()) Text(song.artist, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (editor && preview.songs.size > 8) item { Text("Mostrando as 8 primeiras faixas.") }
}

@Composable
private fun SmartListInitialFocus(tv: Boolean, requester: FocusRequester) {
    LaunchedEffect(tv, requester) { if (tv) requester.requestFocus() }
}

@Composable
internal fun Modifier.smartListFocus(): Modifier {
    var focused by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.primary
    return onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.dp, color, RoundedCornerShape(12.dp)) else Modifier)
}
