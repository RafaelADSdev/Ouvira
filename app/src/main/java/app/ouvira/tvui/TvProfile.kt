package app.ouvira.tvui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.ouvira.I
import app.ouvira.ItemRow
import app.ouvira.Label
import app.ouvira.lilac
import app.ouvira.smartListFocus

/** A row of the profile screen: the usual one on a phone, a strongly focused card on TV. */
@Composable
internal fun ProfileEntry(
    focus: TvFocus?,
    id: String,
    icon: ImageVector,
    title: String,
    summary: String = "",
    highlight: Boolean = false,
    click: () -> Unit,
) {
    if (focus == null) ItemRow(icon, title, summary, highlight, click = click)
    else TvEntry(icon, title, summary, highlight,
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 3.dp).tvSlot(focus, id), click)
}

@Composable
private fun TvEntry(
    icon: ImageVector,
    title: String,
    summary: String,
    active: Boolean,
    modifier: Modifier,
    click: () -> Unit,
) {
    TvSurface(click, modifier, active, idle = MaterialTheme.colorScheme.surfaceContainer) { foreground, quiet ->
        Row(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = quiet)
            Column(Modifier.padding(start = 12.dp)) {
                Label(title, 15, foreground, FontWeight.SemiBold)
                if (summary.isNotBlank()) Label(summary, 12, quiet)
            }
        }
    }
}

private data class TvShortcut(val route: String, val title: String, val summary: String, val icon: ImageVector)

/** Everything a phone keeps in menus, as a two column grid that the remote crosses quickly. */
@Composable
internal fun TvShortcuts(focus: TvFocus, go: (String) -> Unit) {
    val shortcuts = listOf(
        TvShortcut("discover", "Integrações e busca", "Links, listas e reconhecimento", I.Search),
        TvShortcut("listening", "Minha escuta", "Estatísticas e Replay", I.History),
        TvShortcut("dj", "Ouvira DJ", "Mix, rádio e redescobertas", I.GraphicEq),
        TvShortcut("smartlists", "Playlists por regras", "Atualizadas sozinhas", I.Tune),
        TvShortcut("manageLibrary", "Gerenciar biblioteca", "Backup, edições e duplicatas", I.LibraryMusic),
        TvShortcut("downloads", "Downloads", "Baixar por link e ver músicas baixadas", I.Download),
        TvShortcut("downloadSettings", "Ajustes de downloads", "Pastas, rede e fila do Drive", I.Settings),
        TvShortcut("travel", "Modo Viagem 2.0", "Preparar playlists offline", I.Luggage),
        TvShortcut("sound", "Áudio e filas", "Som por saída e filas salvas", I.Speaker),
    )
    // One lazy item on purpose: every shortcut exists as soon as the grid comes into view.
    Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label("Ouvir e organizar", 14, lilac, FontWeight.Bold)
        shortcuts.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach {
                    TvEntry(it.icon, it.title, it.summary, false,
                        Modifier.weight(1f).tvSlot(focus, "go:${it.route}")) { go(it.route) }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Dialog button with a visible focus ring. On TV, the initial one receives the remote. */
@Composable
internal fun TvDialogButton(label: String, initial: Boolean = false, click: () -> Unit) {
    val requester = remember { FocusRequester() }
    TextButton(onClick = click, modifier = Modifier.focusRequester(requester).smartListFocus()) { Text(label) }
    if (initial) LaunchedEffect(Unit) {
        withFrameNanos {}
        runCatching { requester.requestFocus() }
    }
}
