package app.ouvira

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
private fun Mark(checked: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(22.dp).background(if (checked) colors.primary else colors.surfaceVariant, CircleShape),
        contentAlignment = Alignment.Center) {
        if (checked) Icon(I.Check, null, Modifier.size(16.dp), tint = colors.onPrimary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistPicker(
    preview: PlaylistPreview, target: String, defaultRate: Int, mp3Rates: List<Int>?, busy: Boolean, error: String?,
    dismiss: () -> Unit, chooseFolder: () -> Unit, save: (PlaylistPreview, Int) -> Unit
) {
    val list = preview.list
    var excluded by rememberSaveable(preview.list.id) { mutableStateOf(emptyList<Int>()) }
    val selected = remember(preview, excluded) { preview.selected(excluded.toSet()) }
    val count = selected.list.entries.size
    val downloads = remember(selected) { selected.downloads }
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    val rates = listOf(0) + mp3Rates.orEmpty()
    val rate = (picked ?: defaultRate).takeIf { it in rates } ?: 0
    ModalBottomSheet(onDismissRequest = { if (!busy) dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.87f).padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("Baixar playlist", 24, weight = FontWeight.ExtraBold)
                    Text(list.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(dismiss, enabled = !busy) { Icon(I.Close, "Fechar") }
            }
            if (downloads > 0) DownloadQualityMenu(rate, rates, busy) { picked = it }
            val selection = when (count) {
                list.entries.size -> ToggleableState.On
                0 -> ToggleableState.Off
                else -> ToggleableState.Indeterminate
            }
            Row(Modifier.fillMaxWidth().triStateToggleable(selection, enabled = !busy, role = Role.Checkbox) {
                excluded = if (selection == ToggleableState.On) list.entries.indices.toList() else emptyList()
            }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                TriStateCheckbox(selection, null, Modifier.padding(horizontal = 8.dp))
                Text("Selecionar tudo", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                Text("$count / ${list.entries.size}")
            }
            LazyColumn(Modifier.weight(1f)) {
                items(list.entries.size) { i ->
                    val track = list.entries[i].track
                    val song = preview.matches[i]
                    val checked = i !in excluded
                    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                        excluded = if (it) excluded - i else excluded + i
                    }.padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Mark(checked)
                        Box(Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)) {
                            Icon(I.MusicNote, null, Modifier.align(Alignment.Center))
                            PlaylistImage(track, song, Modifier.matchParentSize())
                            val sec = track.duration / 1000
                            if (sec > 0) Text("${sec / 60}:${(sec % 60).toString().padStart(2, '0')}",
                                Modifier.align(Alignment.BottomEnd).padding(4.dp)
                                    .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp),
                                color = Color.White, style = MaterialTheme.typography.labelMedium)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(track.label, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                            val status = if (song != null) "Já está no celular" else ""
                            Text(listOf(track.artist, status).filter { it.isNotBlank() }.joinToString(" · "),
                                maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (preview.hidden > 0) Text("${preview.hidden} vídeos da lista são privados ou foram removidos.",
                style = MaterialTheme.typography.bodySmall)
            if (downloads > 0 && target.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(folderName(target), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium)
                    TextButton(chooseFolder, enabled = !busy) { Text("Alterar pasta") }
                }
            }
            val needsFolder = downloads > 0 && target.isBlank()
            Button({ if (needsFolder) chooseFolder() else save(selected, rate) },
                Modifier.fillMaxWidth().padding(bottom = 12.dp).heightIn(min = 50.dp), enabled = !busy && count > 0) {
                Icon(when { needsFolder -> I.FolderOpen; downloads > 0 -> I.Download; else -> I.PlaylistAdd }, null)
                Spacer(Modifier.width(8.dp))
                Text(when {
                    needsFolder -> "Escolher pasta"
                    downloads > 0 -> "Baixar ($downloads)"
                    else -> "Salvar playlist ($count)"
                })
            }
        }
    }
}
