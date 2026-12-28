package app.ouvira

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.tvui.TvDialogButton

@Composable internal fun AboutScreen(vm: LibraryModel, onBack: () -> Unit) {
    val app = vm.app
    val profile = app.profiles.active.id
    val revision by FamilyGate.revision(app).collectAsStateWithLifecycle()
    val restricted = remember(profile, revision) { FamilyGate.isProtected(app, profile) }
    val television = isTelevision()
    var snapshot by remember(television) { mutableStateOf(readAboutSnapshot(app, television)) }
    // Permissions and network may have changed while the user was in the system settings.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { snapshot = readAboutSnapshot(app, television) }
    AboutContent(snapshot, television, restricted, onBack,
        onRefresh = { snapshot = readAboutSnapshot(app, television) },
        onCopy = { copyAboutReport(app, it) })
}

internal fun copyAboutReport(context: Context, report: String): Boolean = runCatching {
    val clipboard = requireNotNull(context.getSystemService(ClipboardManager::class.java))
    clipboard.setPrimaryClip(ClipData.newPlainText("Relatório técnico do Ouvira", report))
}.isSuccess

@Composable internal fun AboutContent(
    snapshot: AboutSnapshot,
    television: Boolean,
    restricted: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onCopy: (String) -> Boolean,
) {
    val report = remember(snapshot) { aboutReport(snapshot) }
    var showReport by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var copied by remember(report) { mutableStateOf<Boolean?>(null) }
    val first = remember { FocusRequester() }
    if (television) LaunchedEffect(Unit) {
        withFrameNanos {}
        runCatching { first.requestFocus() }
    }

    Column(Modifier.fillMaxSize()) {
        Top("Sobre o Ouvira", onBack)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
                .padding(bottom = LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AboutHeading("Diagnóstico")
            snapshot.sections.forEachIndexed { index, section ->
                AboutCard(section.title, section.facts.map { "${it.label}: ${it.value}" },
                    if (index == 0) Modifier.focusRequester(first) else Modifier)
            }
            OutlinedButton(onRefresh, Modifier.smartListFocus()) { Text("Atualizar diagnóstico") }

            AboutHeading("Privacidade e dados")
            aboutPrivacy.forEach { AboutCard(it.title, listOf(it.body)) }

            AboutHeading("Onde gerenciar")
            aboutManagement(television, restricted).forEach { AboutCard(it.title, listOf(it.body)) }

            AboutHeading("Relatório técnico (opcional)")
            Label("Contém só os itens do diagnóstico acima, sem nomes, contas, identificadores, endereços, " +
                "caminhos ou músicas. O Ouvira não o envia.", 14, muted, lines = Int.MAX_VALUE)
            OutlinedButton({ showReport = !showReport }, Modifier.smartListFocus()) {
                Text(if (showReport) "Ocultar relatório" else "Ver relatório")
            }
            if (showReport) {
                // One focus stop per block, so a remote can scroll through the whole text.
                report.split("\n\n").forEach { AboutCard(null, listOf(it)) }
                Button({ copied = null; confirm = true }, Modifier.smartListFocus()) { Text("Copiar relatório") }
                copied?.let {
                    Label(if (it) "Relatório copiado." else "Não foi possível copiar neste aparelho.",
                        14, lilac, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        lines = Int.MAX_VALUE)
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Copiar relatório?") },
        text = { Text("O texto mostrado vai para a área de transferência, onde outros apps podem ter acesso.") },
        dismissButton = { TvDialogButton("Cancelar", initial = television) { confirm = false } },
        confirmButton = { TvDialogButton("Copiar") { confirm = false; copied = onCopy(report) } },
    )
}

@Composable private fun AboutHeading(title: String) {
    Label(title, 18, weight = FontWeight.Bold,
        modifier = Modifier.padding(top = 12.dp).semantics { heading() }, lines = Int.MAX_VALUE)
}

/** Focusable even though nothing happens on click: D-pad scrolling follows the focus. */
@Composable private fun AboutCard(title: String?, lines: List<String>, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth()
            .then(if (title == null) Modifier else Modifier.testTag("about:$title"))
            .smartListFocus()
            .focusable()
            .semantics(mergeDescendants = true) {}
            .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (title != null) Label(title, 15, lilac, FontWeight.Bold, lines = Int.MAX_VALUE)
        lines.forEach { Label(it, 14, lines = Int.MAX_VALUE) }
    }
}
