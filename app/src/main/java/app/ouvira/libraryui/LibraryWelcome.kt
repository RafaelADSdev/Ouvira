package app.ouvira.libraryui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.ouvira.I
import app.ouvira.Label
import app.ouvira.LocalPlayerInset
import app.ouvira.Mark
import app.ouvira.ink
import app.ouvira.lilac
import app.ouvira.muted
import app.ouvira.tray

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryWelcome(
    profileId: String,
    canAddMusic: Boolean,
    onFolder: () -> Unit,
    onFiles: () -> Unit,
    onDrive: () -> Unit,
    onPrivacy: () -> Unit
) {
    if (!canAddMusic) {
        LibraryNotice(I.LibraryMusic, "Sua biblioteca", "As músicas liberadas para este perfil aparecem aqui.") {
            TextButton(onClick = onPrivacy) { Text("Privacidade e permissões") }
        }
        return
    }

    val context = LocalContext.current.applicationContext
    val preferences = remember(context) { context.getSharedPreferences("ouvira_library_help", Context.MODE_PRIVATE) }
    var showHelp by remember(preferences, profileId) { mutableStateOf(!preferences.getBoolean(profileId, false)) }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
            .padding(top = 20.dp, bottom = 18.dp + LocalPlayerInset.current),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(46.dp).background(tray, CircleShape), contentAlignment = Alignment.Center) {
                    Mark(26)
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Label("Sua biblioteca", 27, weight = FontWeight.ExtraBold, lines = 3,
                        modifier = Modifier.semantics { heading() })
                    Label("Adicione suas primeiras músicas.", 14, muted, lines = 3)
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WelcomeAction(I.FolderOpen, "Escolher pasta do celular",
                    if (showHelp) "Inclui as músicas da pasta e das subpastas." else null,
                    featured = true, onClick = onFolder)
                WelcomeAction(I.AudioFile, "Selecionar arquivos",
                    if (showHelp) "Escolha faixas avulsas no seletor do Android." else null, onClick = onFiles)
                WelcomeAction(I.CloudQueue, "Usar Google Drive",
                    if (showHelp) "Escolha arquivos ou autorize a sincronização de uma pasta." else null, onClick = onDrive)
            }

            Column {
                if (showHelp) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Label("Modo visitante", 15, weight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp), lines = 2)
                    Text("Ouça sem uma conta Ouvira. Com sua permissão, a pasta Music é atualizada automaticamente. Você também pode escolher arquivos e pastas.",
                        modifier = Modifier.padding(top = 4.dp), color = muted, style = MaterialTheme.typography.bodyMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onPrivacy) { Text("Privacidade e permissões") }
                    TextButton(onClick = {
                        showHelp = !showHelp
                        preferences.edit { putBoolean(profileId, !showHelp) }
                    }) { Text(if (showHelp) "Dispensar ajuda" else "Mostrar ajuda") }
                }
            }
        }
    }
}

@Composable
private fun WelcomeAction(
    icon: ImageVector,
    title: String,
    detail: String?,
    featured: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = if (featured) tray else MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, tint = if (featured) lilac else muted)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Label(title, 15, ink, FontWeight.Bold, lines = 4)
                if (detail != null) Text(detail, color = muted, style = MaterialTheme.typography.bodyMedium)
            }
            Icon(I.ChevronRight, null, Modifier.size(18.dp), tint = muted)
        }
    }
}
