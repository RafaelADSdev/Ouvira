package app.ouvira

import android.text.format.Formatter.formatShortFileSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
private fun StorageHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
}

@Composable
private fun StorageNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun StorageButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val focusable = modifier.onFocusChanged { focused = it.hasFocus }.heightIn(min = 48.dp)
    if (primary) {
        Button(
            onClick = onClick, modifier = focusable, enabled = enabled,
            border = if (focused) BorderStroke(2.dp, colors.onSurface) else null
        ) { Text(label) }
    } else {
        OutlinedButton(
            onClick = onClick, modifier = focusable, enabled = enabled,
            colors = if (focused) ButtonDefaults.outlinedButtonColors(
                containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer
            ) else ButtonDefaults.outlinedButtonColors(),
            border = when {
                focused -> BorderStroke(2.dp, colors.primary)
                enabled -> BorderStroke(1.dp, colors.outline)
                else -> BorderStroke(1.dp, colors.onSurface.copy(alpha = 0.12f))
            }
        ) { Text(label) }
    }
}

@Composable
internal fun StorageSourcesSection(
    sources: List<StorageSource>,
    linkedDrive: Boolean,
    scanning: String,
    folderFocus: Modifier,
    onFolder: () -> Unit,
    onFiles: () -> Unit,
    onConnectDrive: () -> Unit,
    onBrowseDrive: () -> Unit,
    onRefresh: (Source) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StorageHeading("Fontes da biblioteca")
        StorageNote("O seletor do Android também mostra OneDrive, Dropbox e NAS quando um aplicativo oferece acesso. Pastas já sincronizadas podem ser abertas como pastas do aparelho.")
        StorageButton("Escolher pasta", folderFocus, onClick = onFolder)
        StorageButton("Escolher arquivos", onClick = onFiles)
        if (linkedDrive) StorageButton("Abrir pastas do Google Drive", onClick = onBrowseDrive)
        StorageButton(
            if (linkedDrive) "Reconectar Google Drive" else "Conectar Google Drive",
            onClick = onConnectDrive
        )
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        if (scanning.isNotBlank()) StorageNote(scanning)
        if (sources.isEmpty()) StorageNote("As fontes adicionadas aparecem aqui.")
        sources.forEach { item ->
            key(item.key) {
                Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.source.name, style = MaterialTheme.typography.titleSmall)
                    StorageNote("${item.provider} · ${item.count} na biblioteca")
                    StorageNote(item.status)
                    when {
                        item.source.driveId.isNotEmpty() -> Unit
                        item.source.id == deviceMusic.id -> if (item.canRefresh) {
                            StorageButton("Atualizar pasta", enabled = scanning.isEmpty()) { onRefresh(item.source) }
                        }
                        item.source.id == "manual" -> StorageButton("Selecionar arquivos novamente", onClick = onFiles)
                        item.canRefresh -> {
                            StorageButton("Atualizar pasta", enabled = scanning.isEmpty()) { onRefresh(item.source) }
                            StorageButton("Autorizar pasta novamente", onClick = onFolder)
                        }
                        else -> StorageButton("Autorizar pasta novamente", onClick = onFolder)
                    }
                }
            }
        }
    }
}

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
    var chooseReserve by remember { mutableStateOf(false) }
    val estimate = remember(snapshot, selection, reserve) { snapshot?.estimate(selection, reserve) }
    val destination = snapshot?.destination
    val free = destination?.freeBytes
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StorageHeading("Cópias para ouvir offline")
        StorageNote("A fila tem prioridade a partir da faixa atual. Arquivos que dependem de outro provedor podem precisar de uma cópia local feita nele.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StorageSelection.entries.forEach { option ->
                FilterChip(
                    selected = selection == option, onClick = { onSelection(option) },
                    label = { Text(option.label) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) StorageNote("Não foi possível verificar o armazenamento. Atualize para tentar de novo.")
        if (estimate != null) {
            StorageEstimateText(estimate)
            if (destination?.uri?.isNotBlank() == true) {
                Text(destination.label, style = MaterialTheme.typography.titleSmall)
                if (free == null) {
                    StorageNote("Espaço indisponível. Autorize novamente uma pasta gravável no aparelho.")
                } else {
                    val budget = storageBudget(free, reserve, snapshot?.pendingSizes.orEmpty())
                    StorageNote("${formatShortFileSize(context, free)} livres no destino.")
                    if (budget == null) StorageNote("Há downloads pendentes sem tamanho conhecido. O espaço disponível será atualizado quando eles terminarem.")
                    else StorageNote("${formatShortFileSize(context, budget)} para novas cópias após a reserva e os downloads pendentes.")
                }
            }
        }
        StorageButton("Escolher destino local", onClick = onChooseDestination)
        StorageButton("Reserva deste perfil · ${reserveLabel(reserve)}") { chooseReserve = true }
        StorageButton(
            "Revisar cópias", primary = true, enabled = !loading && estimate?.selected?.isNotEmpty() == true,
            onClick = onReview
        )
        StorageButton("Atualizar disponibilidade", enabled = !loading, onClick = onRefresh)
    }
    if (chooseReserve) {
        AlertDialog(
            onDismissRequest = { chooseReserve = false },
            title = { Text("Reserva de espaço do perfil") },
            text = {
                Column(Modifier.heightIn(max = 270.dp).verticalScroll(rememberScrollState())) {
                    StorageNote("Espaço livre que esta seleção deve deixar no destino.")
                    storageReserves.forEach { bytes ->
                        StorageButton(
                            reserveLabel(bytes), modifier = Modifier.fillMaxWidth(), primary = bytes == reserve
                        ) {
                            onReserve(bytes)
                            chooseReserve = false
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { chooseReserve = false }) { Text("Fechar") } }
        )
    }
}

@Composable
private fun StorageEstimateText(estimate: StorageEstimate) {
    val context = LocalContext.current
    if (estimate.tracks == 0) {
        StorageNote("Nenhuma faixa na seleção.")
        return
    }
    if (estimate.local > 0) StorageNote("${estimate.local} disponíveis no aparelho")
    if (estimate.pending > 0) StorageNote("${estimate.pending} já nos downloads")
    if (estimate.blocked > 0) StorageNote("${estimate.blocked} bloqueadas para este perfil")
    if (estimate.reconnect > 0) StorageNote("${estimate.reconnect} com acesso indisponível")
    if (estimate.provider > 0) StorageNote("${estimate.provider} com disponibilidade dependente do provedor")
    if (estimate.unknownSizes > 0) StorageNote("${estimate.unknownSizes} sem tamanho conhecido")
    if (estimate.knownBytes > 0) {
        StorageNote("Espaço estimado para cópias com tamanho conhecido · ${formatShortFileSize(context, estimate.knownBytes)}")
    }
    if (estimate.outsideBudget > 0) StorageNote("${estimate.outsideBudget} fora do espaço disponível")
    if (estimate.selected.isNotEmpty()) {
        Text("${estimate.selected.size} para revisar · ${formatShortFileSize(context, estimate.selectedBytes)}")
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${songs.size} faixas · ${formatShortFileSize(context, estimate.selectedBytes)}")
                StorageNote("Destino · $destination")
                StorageNote("Os downloads aguardam a rede definida nas configurações.")
                LazyColumn(Modifier.heightIn(max = 144.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(songs, key = { it.id }) { Text(it.title) }
                }
                if (confirming) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !confirming, modifier = Modifier.focusRequester(cancelFocus)) {
                Text("Cancelar")
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !confirming) { Text("Enfileirar") }
        }
    )
    if (isTelevision()) LaunchedEffect(Unit) { cancelFocus.requestFocus() }
}
