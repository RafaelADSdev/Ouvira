package app.ouvira

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ImportPlaylistDetail(
    playlist: ImportedPlaylist, matches: List<ImportMatch>?, saved: Boolean, busy: Boolean,
    jobs: List<Transfer>, progress: Pair<String, Int>?, onReview: (Int) -> Unit, onSave: () -> Unit,
    onPlay: (List<Song>) -> Unit, onDownload: (List<Song>) -> Unit, onTransfers: () -> Unit,
    identical: Boolean = false, onCompare: (() -> Unit)? = null, onExportCsv: (() -> Unit)? = null,
) {
    var pendingOnly by rememberSaveable(playlist.id) { mutableStateOf(false) }
    val playable = remember(matches) { matches.orEmpty().mapNotNull { it.song } }
    val downloads = remember(playable, jobs) { importDownloadCandidates(playable, jobs) }
    val jobsById = remember(jobs) { jobs.associateBy { it.id } }
    val pending = playlist.entries.size - playable.size
    val positions = remember(playlist, matches, pendingOnly) {
        playlist.entries.indices.filter { !pendingOnly || pending == 0 || matches?.getOrNull(it)?.song == null }
    }
    LazyColumn(contentPadding = importPadding(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(playlist.name, style = MaterialTheme.typography.headlineSmall)
            if (matches == null) {
                Text("Procurando faixas na biblioteca…")
            } else {
                val pendingLabel = if (pending == 1) "1 pendente" else "$pending pendentes"
                Text("${playlist.entries.size} na lista · ${playable.size} com correspondência · $pendingLabel")
                val offline = playable.count { it.offline }
                Text("$offline com cópia local", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (saved) {
                Button({ onPlay(playable) }, Modifier.fillMaxWidth(), enabled = !busy && playable.isNotEmpty()) {
                    Text("Tocar faixas encontradas")
                }
                if (downloads.isNotEmpty()) {
                    OutlinedButton({ onDownload(downloads) }, Modifier.fillMaxWidth(), enabled = !busy) {
                        Text("Baixar faltantes (${downloads.size})")
                    }
                }
                if (playable.any { it.cloud }) {
                    TextButton(onTransfers, enabled = !busy) { Text("Gerenciar downloads") }
                }
                if (onExportCsv != null) {
                    TextButton(onExportCsv, enabled = !busy) { Text("Exportar CSV") }
                }
            } else {
                Button(onSave, Modifier.fillMaxWidth(), enabled = !busy && matches != null) {
                    Text(if (identical) "Abrir playlist salva" else "Salvar playlist")
                }
                if (onCompare != null) {
                    OutlinedButton(onCompare, Modifier.fillMaxWidth(), enabled = !busy) { Text("Comparar com playlist salva") }
                }
            }
            if (matches != null && pending > 0) {
                FilterChip(pendingOnly, { pendingOnly = !pendingOnly }, label = { Text("Somente pendentes") })
            }
        }
        items(positions, key = { it }) { position ->
            val entry = playlist.entries[position]
            val match = matches?.getOrNull(position)
            val song = match?.song
            val details = when (match?.kind) {
                ImportMatchKind.FOUND -> song?.let { found ->
                    val job = jobsById[found.id]
                    val status = when {
                        job?.paused == true -> "Download pausado"
                        job?.failed == true -> "Falha no download"
                        job != null && progress?.first == found.id && progress.second >= 0 -> "Baixando ${progress.second}%"
                        job != null -> "Na fila de downloads"
                        found.fresh || found.trashed && found.offline -> "Cópia local"
                        found.offline -> "Cópia local com atualização disponível"
                        else -> "Disponível no Drive"
                    }
                    "${found.title} · ${found.artist} · $status"
                }.orEmpty()
                ImportMatchKind.REVIEW -> "Correspondência incerta · Toque para revisar"
                ImportMatchKind.MISSING -> "Pendente · Toque para buscar na biblioteca"
                ImportMatchKind.UNAVAILABLE -> "Associação indisponível · Toque para revisar"
                null -> "Buscando na biblioteca"
            }
            ListItem(
                headlineContent = { Text("${position + 1}. ${entry.track.label}") },
                supportingContent = { Text(listOf(entry.track.artist, details).filter(String::isNotBlank).joinToString("\n")) },
                modifier = Modifier.clickable(enabled = !busy && matches != null) { onReview(position) },
            )
        }
    }
}

@Composable
internal fun ImportReview(
    position: Int, entry: ImportEntry, match: ImportMatch?, matcher: ImportMatcher, busy: Boolean,
    onChoose: (Song?) -> Unit, onListen: (Song) -> Unit,
) {
    var query by rememberSaveable(position) { mutableStateOf("") }
    var results by remember(matcher, query, match) { mutableStateOf<List<Song>?>(null) }
    LaunchedEffect(matcher, query, match) {
        results = withContext(Dispatchers.Default) {
            val suggestions = match?.suggestions.orEmpty()
            if (query.isBlank() && suggestions.isNotEmpty()) suggestions else matcher.search(query)
        }
    }
    LazyColumn(contentPadding = importPadding(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Text("${position + 1}. ${entry.track.label}", style = MaterialTheme.typography.titleLarge)
            val detail = listOf(entry.track.artist, entry.track.album, entry.track.reference).filter(String::isNotBlank)
            if (detail.isNotEmpty()) Text(detail.joinToString(" · "))
            match?.song?.let { Text("Associação atual: ${it.title} · ${it.artist}") }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true,
                label = { Text("Buscar na biblioteca") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search))
            if (entry.choice != null) TextButton({ onChoose(null) }, enabled = !busy) { Text("Voltar à busca automática") }
            if (results?.isEmpty() == true) Text("Nenhuma faixa disponível para esta busca.")
        }
        items(results.orEmpty(), key = { it.id }) { song ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(song.title, style = MaterialTheme.typography.titleMedium)
                    Text("${song.artist} · ${song.album} · ${if (song.offline) "Cópia local" else "Drive"}")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton({ onListen(song) }, enabled = !busy) { Text("Ouvir") }
                        TextButton({ onChoose(song) }, enabled = !busy) { Text("Associar") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ImportCsvMapping(document: ImportCsv, busy: Boolean, onPreview: (Map<CsvField, Int>) -> Unit) {
    var mapping by remember(document) { mutableStateOf(document.defaults) }
    LazyColumn(contentPadding = importPadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Escolha a coluna de título ou ID do vídeo. Use artista e álbum quando estiverem no arquivo.") }
        items(CsvField.entries) { field ->
            var expanded by remember { mutableStateOf(false) }
            val selected = mapping.getValue(field)
            fun label(index: Int) = if (index < 0) "Ignorar" else document.columns[index].ifBlank { "Coluna ${index + 1}" }
            Column {
                Text(field.label, style = MaterialTheme.typography.labelLarge)
                OutlinedButton({ expanded = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(label(selected)) }
                DropdownMenu(expanded, { expanded = false }) {
                    for (index in -1 until document.columns.size) {
                        DropdownMenuItem(text = { Text(label(index)) }, onClick = {
                            mapping = mapping + (field to index)
                            expanded = false
                        })
                    }
                }
            }
        }
        item {
            val identifiable = mapping.getValue(CsvField.TITLE) >= 0 || mapping.getValue(CsvField.VIDEO_ID) >= 0
            Button({ onPreview(mapping) }, Modifier.fillMaxWidth(), enabled = !busy && identifiable) { Text("Ver prévia") }
        }
    }
}
