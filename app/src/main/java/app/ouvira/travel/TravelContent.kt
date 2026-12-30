package app.ouvira

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun TravelContent(
    data: TravelSnapshot,
    selection: TravelSelection,
    busy: Boolean,
    onSelect: (TravelSelection) -> Unit,
    onPlay: (Int?) -> Unit,
    actions: @Composable (available: Boolean) -> Unit
) {
    val options = remember(data.playlists) {
        listOf(
            TravelPlaylist(TravelSelection(TravelKind.QUEUE), "Fila atual"),
            TravelPlaylist(TravelSelection(TravelKind.FAVORITES), "Favoritas")
        ) + data.playlists
    }
    val selected = options.firstOrNull { it.selection == selection }
    val entries = data.plan.entries
    val duration = remember(entries) {
        val total = entries.sumOf { it.song?.duration?.takeIf { ms -> ms > 0 } ?: return@remember null }
        durationLabel(total)
    }
    key(selection) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 6.dp, bottom = 16.dp)) {
            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TravelSummary(entries, selected, options, busy, onSelect) { onPlay(null) }
                    actions(selected != null)
                }
            }
            if (selected != null && entries.isNotEmpty()) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Label("Faixas", 19, weight = FontWeight.ExtraBold, modifier = Modifier.weight(1f).semantics { heading() })
                        if (duration != null) Label(duration, 13, muted)
                    }
                }
                itemsIndexed(entries, contentType = { _, _ -> "track" }) { index, entry ->
                    TravelTrack(entry, busy) { onPlay(index) }
                }
            }
        }
    }
}

@Composable
private fun TravelSummary(
    entries: List<TravelEntry>,
    selected: TravelPlaylist?,
    options: List<TravelPlaylist>,
    busy: Boolean,
    onSelect: (TravelSelection) -> Unit,
    onPlay: () -> Unit
) {
    val counts = remember(entries) { entries.groupingBy { it.status }.eachCount() }
    val ready = counts[TravelStatus.READY] ?: 0
    val total = entries.size
    val complete = total > 0 && ready == total
    val panel = MaterialTheme.colorScheme.surfaceContainer
    val illustrate = LocalDensity.current.fontScale < 1.3f
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(panel)) {
        Box(Modifier.fillMaxWidth()) {
            if (illustrate) TravelLandscape(Modifier.matchParentSize())
            Column(Modifier.fillMaxWidth(if (illustrate) .68f else 1f)
                .padding(start = 18.dp, end = 12.dp, top = 4.dp, bottom = 16.dp)) {
                TravelSelector(selected, options, onSelect)
                Spacer(Modifier.height(6.dp))
                val title = when {
                    selected == null -> "Playlist indisponível"
                    total == 0 -> "Sem faixas"
                    complete -> "Tudo pronto"
                    else -> "$ready de $total offline"
                }
                Label(title, 25, weight = FontWeight.ExtraBold, lines = 3)
                Spacer(Modifier.height(3.dp))
                val subtitle = when {
                    selected == null -> "Escolha outra playlist."
                    total == 0 -> when (selected.selection.kind) {
                        TravelKind.QUEUE -> "Adicione músicas à fila ou escolha uma playlist."
                        TravelKind.FAVORITES -> "Marque músicas como favoritas para vê-las aqui."
                        else -> "Adicione músicas a esta playlist."
                    }
                    complete -> if (total == 1) "1 faixa offline" else "$total faixas offline"
                    else -> buildList {
                        counts[TravelStatus.MISSING]?.let { add("$it para baixar") }
                        counts[TravelStatus.PENDING]?.let { add("$it na fila") }
                        counts[TravelStatus.UNAVAILABLE]?.let { add(if (it == 1) "1 indisponível" else "$it indisponíveis") }
                    }.joinToString(" · ")
                }
                Label(subtitle, 14, muted, lines = 6)
            }
        }
        if (selected != null && total > 0) {
            if (!complete) {
                LinearProgressIndicator(
                    progress = { ready.toFloat() / total },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 16.dp),
                    trackColor = tray, drawStopIndicator = {}
                )
            }
            if (ready > 0) {
                Button(
                    onClick = onPlay, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)
                        .heightIn(min = 48.dp)
                ) {
                    Icon(I.PlayArrow, null, Modifier.size(24.dp))
                    Spacer(Modifier.width(6.dp))
                    Label(if (complete) "Tocar offline" else "Tocar faixas prontas", 15,
                        LocalContentColor.current, FontWeight.Bold, lines = 3)
                }
            }
        }
    }
}

@Composable
private fun TravelSelector(selected: TravelPlaylist?, options: List<TravelPlaylist>, onSelect: (TravelSelection) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClickLabel = "Escolher playlist") { expanded = true }
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val icon = when (selected?.selection?.kind) {
                TravelKind.QUEUE -> Icons.AutoMirrored.Rounded.QueueMusic
                TravelKind.FAVORITES -> I.Favorite
                else -> I.LibraryMusic
            }
            Icon(icon, null, Modifier.size(20.dp), tint = lilac)
            Label(selected?.label ?: "Escolher playlist", 14, lilac, FontWeight.Bold, Modifier.weight(1f, fill = false))
            Icon(I.KeyboardArrowDown, null, Modifier.size(20.dp), tint = lilac)
        }
        DropdownMenu(expanded, { expanded = false }, Modifier.heightIn(max = 360.dp)) {
            options.forEach { option ->
                val suffix = if (option.selection.kind == TravelKind.IMPORTED) " · Importada" else ""
                DropdownMenuItem(
                    text = { Text(option.label + suffix) },
                    trailingIcon = { if (option == selected) Icon(I.Check, null, tint = lilac) },
                    onClick = { expanded = false; onSelect(option.selection) }
                )
            }
        }
    }
}

@Composable
private fun TravelTrack(entry: TravelEntry, busy: Boolean, onPlay: () -> Unit) {
    val song = entry.song
    val ready = entry.status == TravelStatus.READY
    val large = LocalDensity.current.fontScale >= 1.3f
    val status = when (entry.status) {
        TravelStatus.READY -> "Disponível offline"
        TravelStatus.MISSING -> "Falta baixar"
        TravelStatus.PENDING -> "Na fila de downloads"
        TravelStatus.UNAVAILABLE -> "Indisponível"
    }
    val icon = when (entry.status) {
        TravelStatus.READY -> I.CheckCircle
        TravelStatus.MISSING -> I.Download
        TravelStatus.PENDING -> I.Schedule
        TravelStatus.UNAVAILABLE -> I.Block
    }
    Row(
        Modifier.fillMaxWidth().then(
            if (ready) Modifier.clickable(enabled = !busy, onClickLabel = "Tocar offline", onClick = onPlay)
            else Modifier.semantics(mergeDescendants = true) {}
        ).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (song != null) CachedCover(song, Modifier.size(48.dp), rounded = 10)
        else Box(Modifier.size(48.dp).background(tray, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Icon(I.MusicNote, null, tint = muted)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label(song?.title ?: "Sem correspondência", 16, weight = FontWeight.Bold, lines = if (large) 2 else 1)
            if (song != null && song.artist.isNotBlank()) Label(song.artist, 13, muted, lines = if (large) 2 else 1)
            if (!ready) Label(status, 13, if (entry.status == TravelStatus.UNAVAILABLE) MaterialTheme.colorScheme.error else lilac, lines = 2)
        }
        Icon(icon, if (ready) status else null, Modifier.size(20.dp), tint = if (ready) lilac else muted)
    }
}
