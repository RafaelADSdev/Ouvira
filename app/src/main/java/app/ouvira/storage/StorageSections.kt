package app.ouvira

import android.text.format.Formatter.formatShortFileSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private fun reserveLabel(bytes: Long) = when {
    bytes == 0L -> "Sem reserva"
    bytes >= 1024 * STORAGE_MIB -> "${bytes / (1024 * STORAGE_MIB)} GiB"
    else -> "${bytes / STORAGE_MIB} MiB"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StorageOfflineSection(
    snapshot: StorageSnapshot?,
    failed: Boolean,
    loading: Boolean,
    selection: StorageSelection,
    reserve: Long,
    onSelection: (StorageSelection) -> Unit,
    onReserve: (Long) -> Unit,
    onChooseDestination: () -> Unit,
    onRefresh: () -> Unit,
    onReview: () -> Unit
) {
    val context = LocalContext.current
    var chooseReserve by rememberSaveable { mutableStateOf(false) }
    val estimate = remember(snapshot, selection, reserve) { snapshot?.estimate(selection, reserve) }
    val destination = snapshot?.destination?.takeIf { it.uri.isNotBlank() }
    val free = destination?.freeBytes
    StorageHeading("Cópias offline") {
        IconButton(onClick = onRefresh, enabled = !loading) {
            Icon(I.Refresh, "Atualizar disponibilidade")
        }
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) {
        StorageNote("Não foi possível verificar o armazenamento.")
        TextButton(onClick = onRefresh) { Text("Tentar novamente") }
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StorageSelection.entries.forEach { option ->
            val selected = selection == option
            FilterChip(
                selected = selected,
                onClick = { onSelection(option) },
                label = { Text(option.label) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = tray, selectedLabelColor = lilac
                ),
                modifier = Modifier.heightIn(min = 48.dp)
            )
        }
    }
    if (estimate != null) {
        StorageGroup { StorageSummary(estimate, selection) }
    }
    Spacer(Modifier.height(10.dp))
    StorageHeading("Onde salvar")
    StorageGroup {
        StorageRow(
            I.FolderOpen, destination?.label ?: "Escolher destino local",
            when {
                destination == null -> "Pasta para as cópias neste aparelho"
                free == null -> "Toque para autorizar outra pasta"
                else -> "${formatShortFileSize(context, free)} livres"
            },
            warning = if (destination != null && free == null) "Espaço indisponível" else null,
            onClick = onChooseDestination
        )
        StorageDivider()
        StorageRow(I.Storage, "Reserva de espaço", reserveLabel(reserve), onClick = { chooseReserve = true })
    }
    if (free != null) {
        val budget = storageBudget(free, reserve, snapshot?.pendingSizes.orEmpty())
        StorageNote(
            if (budget == null) "Aguarde os downloads sem tamanho conhecido para calcular o espaço livre."
            else "${formatShortFileSize(context, budget)} disponíveis após a reserva e os downloads pendentes.",
            Modifier.padding(horizontal = 4.dp, vertical = 12.dp)
        )
    }
    if (estimate != null && estimate.selected.isNotEmpty()) {
        Button(onClick = onReview, enabled = !loading, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Text("Revisar cópias · ${formatShortFileSize(context, estimate.selectedBytes)}")
        }
    }
    Spacer(Modifier.height(24.dp))

    if (chooseReserve) {
        AlertDialog(
            onDismissRequest = { chooseReserve = false },
            title = { Text("Reserva de espaço") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    StorageNote("Quanto espaço deixar livre neste aparelho para este perfil?")
                    storageReserves.forEach { bytes ->
                        Row(Modifier.fillMaxWidth().selectable(
                            selected = bytes == reserve, role = Role.RadioButton,
                            onClick = { onReserve(bytes); chooseReserve = false }
                        ).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = bytes == reserve, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Text(reserveLabel(bytes))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { chooseReserve = false }) { Text("Cancelar") } }
        )
    }
}

@Composable
private fun StorageSummary(estimate: StorageEstimate, selection: StorageSelection) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (estimate.tracks == 0) {
            StorageNote(when (selection) {
                StorageSelection.BOTH -> "Adicione músicas à fila ou às favoritas para ouvir offline."
                StorageSelection.QUEUE -> "A fila está vazia."
                StorageSelection.FAVORITES -> "Você ainda não tem favoritas."
            })
            return@Column
        }
        Label("No aparelho · ${estimate.local} de ${estimate.tracks}", 17,
            weight = FontWeight.Bold, lines = 3)
        LinearProgressIndicator(
            progress = { estimate.local.toFloat() / estimate.tracks },
            modifier = Modifier.fillMaxWidth(), color = lilac, trackColor = tray
        )
        if (estimate.knownBytes > 0) {
            val size = formatShortFileSize(context, estimate.knownBytes)
            StorageNote("Tamanho estimado para baixar · $size")
        }
        if (estimate.selected.isNotEmpty()) {
            Label("Para revisar · ${trackCountLabel(estimate.selected.size)}", 15, lilac, FontWeight.Bold, lines = 3)
            if (selection != StorageSelection.FAVORITES) StorageNote("A fila tem prioridade a partir da faixa atual.")
        }
        if (estimate.pending > 0) StorageNote("Nos downloads · ${estimate.pending}")
        if (estimate.blocked > 0) StorageNote("Bloqueadas para este perfil · ${estimate.blocked}")
        if (estimate.reconnect > 0) StorageNote("Sem acesso · ${estimate.reconnect}")
        if (estimate.provider > 0) StorageNote("Dependem do aplicativo de origem · ${estimate.provider}")
        if (estimate.unknownSizes > 0) StorageNote("Sem tamanho conhecido · ${estimate.unknownSizes}")
        if (estimate.outsideBudget > 0) StorageNote("Sem espaço para copiar · ${estimate.outsideBudget}")
    }
}

@Composable
internal fun StorageReviewDialog(
    destination: String,
    estimate: StorageEstimate,
    songs: List<Song>,
    confirming: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val context = LocalContext.current
    val cancelFocus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Confirmar cópias offline") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("${trackCountLabel(songs.size)} · ${formatShortFileSize(context, estimate.selectedBytes)}")
                    StorageNote("Destino · $destination")
                    StorageNote("Os downloads aguardam a rede definida nas configurações.")
                }
                if (confirming) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                items(songs, key = { it.id }) { Text(it.title, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !confirming, modifier = Modifier.focusRequester(cancelFocus)) {
                Text("Cancelar")
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !confirming) { Text("Adicionar aos downloads") }
        }
    )
    if (isTelevision()) LaunchedEffect(Unit) { cancelFocus.requestFocus() }
}
