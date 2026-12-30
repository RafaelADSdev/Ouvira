package app.ouvira

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

@Composable
internal fun StorageSourcesSection(
    sources: List<StorageSource>,
    loading: Boolean,
    failed: Boolean,
    onRetry: () -> Unit,
    linkedDrive: Boolean,
    scanning: String,
    modifier: Modifier,
    onFolder: () -> Unit,
    onFiles: () -> Unit,
    onMusicAccess: () -> Unit,
    onConnectDrive: () -> Unit,
    onBrowseDrive: () -> Unit,
    onRefresh: (Source) -> Unit
) {
    var help by rememberSaveable { mutableStateOf(false) }
    var driveMenu by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    val dark = MaterialTheme.colorScheme.surfaceContainer.luminance() < .45f
    StorageHeading("Adicionar músicas") {
        Action(I.Info, "Ajuda sobre outras nuvens", muted, 20) { help = true }
    }
    StorageGroup {
        StorageRow(I.Folder, "Escolher pasta", "Inclui as subpastas", modifier,
            accent = if (dark) Color(0xFFFFCA78) else Color(0xFF925700), onClick = onFolder)
        StorageDivider()
        StorageRow(I.AudioFile, "Escolher arquivos", "Selecione faixas avulsas", onClick = onFiles)
        StorageDivider()
        StorageRow(I.Cloud, "Google Drive", if (linkedDrive) "Abrir pastas" else "Conectar conta",
            accent = if (dark) Color(0xFF89C7FF) else Color(0xFF18639E),
            onClick = if (linkedDrive) onBrowseDrive else onConnectDrive,
            trailing = {
                if (linkedDrive) Box {
                    Action(I.MoreVert, "Opções do Google Drive", muted, 22) { driveMenu = true }
                    DropdownMenu(expanded = driveMenu, onDismissRequest = { driveMenu = false }) {
                        DropdownMenuItem(
                            text = { Text("Reconectar Google Drive") },
                            leadingIcon = { Icon(I.Sync, null) },
                            onClick = { driveMenu = false; onConnectDrive() }
                        )
                    }
                } else StorageChevron()
            })
    }

    Spacer(Modifier.height(10.dp))
    StorageHeading("Na biblioteca")
    if (scanning.isNotBlank()) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        StorageNote(scanning, Modifier.padding(vertical = 8.dp))
    }
    when {
        failed -> {
            StorageNote("Não foi possível carregar as fontes.")
            TextButton(onClick = onRetry) { Text("Tentar novamente") }
        }
        loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        sources.isEmpty() -> if (scanning.isBlank()) {
            StorageNote("Nenhuma fonte adicionada. Escolha uma das opções acima para começar.",
                Modifier.padding(horizontal = 4.dp))
        }
        else -> StorageGroup {
            sources.forEachIndexed { index, item ->
                key(item.key) {
                    if (index > 0) StorageDivider()
                    val open = item.key == expanded
                    val source = item.source
                    val icon = when {
                        source.driveId.isNotBlank() -> I.CloudQueue
                        source.id == deviceMusic.id -> I.PhoneAndroid
                        source.id == "manual" -> I.LibraryMusic
                        else -> I.FolderOpen
                    }
                    StorageRow(
                        icon, source.name, "${item.provider} · ${trackCountLabel(item.count)}",
                        accent = if (item.needsAttention) MaterialTheme.colorScheme.error else muted,
                        warning = item.status.takeIf { item.needsAttention },
                        onClick = { expanded = if (open) null else item.key },
                        trailing = { Icon(if (open) I.ExpandLess else I.ExpandMore,
                            if (open) "Ocultar detalhes" else "Ver detalhes", tint = muted) }
                    )
                    AnimatedVisibility(open) {
                        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 10.dp)) {
                            if (!item.needsAttention) StorageNote(item.status)
                            when {
                                item.driveOffline -> StorageNote("Conecte o aparelho à internet para abrir o Drive.")
                                source.driveId.isNotBlank() -> {
                                    if (item.needsAttention) TextButton(onClick = onConnectDrive) { Text("Reconectar conta") }
                                    else TextButton(onClick = onBrowseDrive) { Text("Abrir Google Drive") }
                                }
                                source.id == "manual" -> TextButton(onClick = onFiles) { Text("Selecionar arquivos novamente") }
                                source.id == deviceMusic.id && !item.canRefresh ->
                                    TextButton(onClick = onMusicAccess) { Text("Permitir acesso ao áudio") }
                                else -> {
                                    if (item.canRefresh) {
                                        TextButton(enabled = scanning.isBlank(), onClick = { onRefresh(source) }) {
                                            Icon(I.Refresh, null, Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Atualizar pasta")
                                        }
                                    }
                                    if (source.id != deviceMusic.id) {
                                        TextButton(onClick = onFolder) { Text("Autorizar pasta novamente") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(24.dp))

    if (help) AlertDialog(
        onDismissRequest = { help = false },
        title = { Text("Outras nuvens") },
        text = { Text("Em “Escolher pasta” ou “Escolher arquivos”, abra o menu do seletor do Android. OneDrive, Dropbox e unidades de rede (NAS) aparecem se o aplicativo permitir. Para pastas já sincronizadas no aparelho, use “Escolher pasta”.") },
        confirmButton = { TextButton(onClick = { help = false }) { Text("Entendi") } }
    )
}
