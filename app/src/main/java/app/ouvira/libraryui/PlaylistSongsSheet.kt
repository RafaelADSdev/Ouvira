package app.ouvira.libraryui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.I
import app.ouvira.Label
import app.ouvira.LibraryModel
import app.ouvira.Mix
import app.ouvira.folded
import app.ouvira.muted

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistSongsSheet(vm: LibraryModel, playlist: Mix, close: () -> Unit) {
    val library by vm.library.collectAsStateWithLifecycle()
    var query by rememberSaveable(playlist.name) { mutableStateOf("") }
    var selected by rememberSaveable(playlist.name) { mutableStateOf(emptyList<String>()) }
    var saving by remember(playlist.name) { mutableStateOf(false) }
    val available = remember(library, playlist.ids) {
        val existing = playlist.ids.toHashSet()
        library.songs.filterNot { it.id in existing }
    }
    val term = query.trim().folded()
    val results = remember(available, term) {
        if (term.isEmpty()) available else available.filter { it.searchText.contains(term) }
    }
    val picked = remember(selected, available) {
        val ids = available.mapTo(HashSet()) { it.id }
        selected.filter(ids::contains)
    }
    val checkedIds = remember(picked) { picked.toHashSet() }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.9f).imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("Adicionar músicas", 22, weight = FontWeight.ExtraBold, lines = 2)
                    Label(playlist.name, 14, muted, lines = 2)
                }
                IconButton(close, enabled = !saving) { Icon(I.Close, "Fechar") }
            }
            if (available.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    enabled = !saving,
                    singleLine = true,
                    label = { Text("Buscar músicas") },
                    leadingIcon = { Icon(I.Search, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton({ query = "" }, enabled = !saving) {
                            Icon(I.Close, "Limpar busca")
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search)
                )
            }
            if (results.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Label(
                        when {
                            library.songs.isEmpty() -> "A biblioteca está vazia."
                            available.isEmpty() -> "Todas as músicas já estão nesta playlist."
                            else -> "Nenhuma música encontrada."
                        },
                        15, muted, lines = 3
                    )
                }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(results, key = { it.id }) { song ->
                        val checked = song.id in checkedIds
                        Row(
                            Modifier.fillMaxWidth()
                                .toggleable(checked, enabled = !saving, role = Role.Checkbox) {
                                    selected = if (it) picked + song.id else picked - song.id
                                }
                                .heightIn(min = 56.dp).padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked, onCheckedChange = null, enabled = !saving)
                            Column(Modifier.weight(1f).padding(start = 4.dp, end = 8.dp)) {
                                Label(song.title, 16, weight = FontWeight.Bold, lines = 2)
                                Label(song.artist, 13, muted, lines = 2)
                            }
                            Icon(
                                if (song.cloud) I.CloudQueue else I.PhoneAndroid,
                                if (song.cloud) "Drive" else "Celular",
                                tint = muted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
            Button(
                onClick = {
                    saving = true
                    vm.task {
                        try {
                            val added = vm.dao.appendToMix(playlist.name, picked)
                            if (added != null && added > 0 && vm.source != 0 &&
                                picked.any { library.byId[it]?.cloud != (vm.source == 2) }
                            ) vm.source = 0
                            vm.message(when (added) {
                                null -> "Playlist indisponível."
                                0 -> "Nenhuma música nova foi adicionada."
                                1 -> "1 música adicionada."
                                else -> "$added músicas adicionadas."
                            })
                            close()
                        } finally {
                            saving = false
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 48.dp),
                enabled = !saving && picked.isNotEmpty()
            ) {
                Text(when {
                    saving -> "Adicionando…"
                    picked.isEmpty() -> "Adicionar"
                    else -> "Adicionar (${picked.size})"
                })
            }
        }
    }
}
