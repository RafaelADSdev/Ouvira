package app.ouvira

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private data class CollectionConsent(val title: String, val text: String, val button: String, val action: CollectionAction)

@Composable
internal fun CollectionSyncScreen(vm: LibraryModel, onBack: () -> Unit) {
    val center = remember(vm) { CollectionCenter(vm) }
    val scope = rememberCoroutineScope()
    var state by remember(center) { mutableStateOf(CollectionPanel(linked = false)) }
    var selection by remember(center) { mutableStateOf<CollectionKind?>(null) }
    var consent by remember(center) { mutableStateOf<CollectionConsent?>(null) }
    var busy by remember(center) { mutableStateOf(false) }
    var loaded by remember(center) { mutableStateOf(false) }

    fun execute(action: CollectionAction) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = center.perform(action)
                if (state.link != result.link) selection = null
                state = result
            } finally {
                loaded = true
                busy = false
            }
        }
    }

    LaunchedEffect(center) { execute(CollectionAction.Open) }
    Column(Modifier.fillMaxSize()) {
        Top("Sincronizar coleção", onBack)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.message.isNotBlank()) Text(state.message, color = MaterialTheme.colorScheme.primary)
            if (loaded && !state.linked) {
                Text("Vincule este aparelho a um perfil da Conta Ouvira para sincronizar a coleção.")
                Button(enabled = !busy, onClick = { vm.go("sync") }) { Text("Abrir sincronização") }
                OutlinedButton(enabled = !busy, onClick = { execute(CollectionAction.Open) }) { Text("Verificar vínculo") }
            }
            if (state.linked) {
                Text("Escolha o que enviar para sua conta ou recuperar neste aparelho. As músicas continuam nas suas fontes.")
                Column(Modifier.selectableGroup()) {
                    CollectionKind.entries.forEach { kind ->
                        val pending = state.states[kind]?.pending
                        Row(
                            Modifier.fillMaxWidth().selectable(selection == kind, enabled = !busy, role = Role.RadioButton) { selection = kind }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selection == kind, onClick = null, enabled = !busy, modifier = Modifier.padding(end = 12.dp))
                            Column {
                                Text(kind.label, style = MaterialTheme.typography.titleSmall)
                                Text(when {
                                    pending?.conflictVersion != null -> "Conflito com a versão da conta"
                                    pending != null -> "Operação pendente"
                                    else -> kind.details
                                }, color = muted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                selection?.let { kind ->
                    val pending = state.states[kind]?.pending
                    Button(enabled = !busy && pending == null, onClick = {
                        consent = CollectionConsent("Enviar ${kind.label.lowercase()}?",
                            "${kind.details} Os itens deste tipo serão enviados ao perfil vinculado e ficarão disponíveis nos seus aparelhos vinculados. A publicação anterior pode ser atualizada.",
                            "Enviar", CollectionAction.Send(kind))
                    }) { Text("Enviar deste aparelho") }
                    OutlinedButton(enabled = !busy, onClick = {
                        consent = CollectionConsent("Consultar ${kind.label.lowercase()}?",
                            "A versão deste tipo será carregada da conta para conferir as correspondências neste aparelho.",
                            "Consultar", CollectionAction.Receive(kind))
                    }) { Text("Recuperar da conta") }
                    if (pending != null) CollectionPendingActions(kind, pending, busy) { consent = it }
                    state.preview?.takeIf { it.kind == kind }?.let { preview ->
                        CollectionPreviewCard(preview, busy, pending != null) { consent = it }
                    }
                }
            }
        }
    }

    consent?.let { request ->
        AlertDialog(onDismissRequest = { consent = null }, title = { Text(request.title) }, text = { Text(request.text) },
            confirmButton = { TextButton(onClick = { consent = null; execute(request.action) }) { Text(request.button) } },
            dismissButton = { TextButton(onClick = { consent = null }) { Text("Cancelar") } })
    }
}

@Composable
private fun CollectionPendingActions(kind: CollectionKind, pending: CollectionPending, busy: Boolean,
    confirm: (CollectionConsent) -> Unit) {
    val conflict = pending.conflictVersion
    HorizontalDivider()
    Text(if (conflict == null) "Operação pendente" else "Conflito com a versão da conta", style = MaterialTheme.typography.titleSmall)
    if (conflict == null) {
        TextButton(enabled = !busy, onClick = {
            confirm(CollectionConsent("Tentar novamente?", "O aparelho repetirá a operação que você já confirmou.",
                "Tentar novamente", CollectionAction.Retry(kind, pending)))
        }) { Text("Tentar novamente") }
    } else if (pending.body != null || conflict > 0) {
        val button = if (pending.body == null) "Remover versão da conta" else "Substituir versão da conta"
        TextButton(enabled = !busy, onClick = {
            confirm(CollectionConsent("$button?", "A versão $conflict deste tipo será alterada na conta. As cópias já recuperadas ficam nos aparelhos.",
                button, CollectionAction.Replace(kind, pending)))
        }) { Text(button) }
    }
    val discard = if (conflict == null) "Descartar tentativa" else "Manter versão da conta"
    TextButton(enabled = !busy, onClick = {
        confirm(CollectionConsent("$discard?", "O aparelho deixará de tentar esta operação. Envios recebidos pela conta permanecem disponíveis.",
            discard, CollectionAction.Discard(kind, pending)))
    }) { Text(discard) }
}

@Composable
private fun CollectionPreviewCard(preview: CollectionPreview, busy: Boolean, pending: Boolean, confirm: (CollectionConsent) -> Unit) {
    val body = preview.snapshot.body ?: return
    val matches = requireNotNull(preview.matches)
    val available = if (body is CollectionPayload.Playlists) body.items.count { matches.playlist(it) != null } else matches.ids.values.toSet().size
    HorizontalDivider()
    Text("Na conta · Versão ${preview.snapshot.version}", style = MaterialTheme.typography.titleMedium)
    Text(if (body is CollectionPayload.Playlists) "$available de ${body.items.size} playlists prontas para copiar."
        else "$available faixas localizadas neste aparelho.")
    if (preview.kind == CollectionKind.LIBRARY) {
        Text("Adicione as músicas pendentes pelas fontes do Ouvira e consulte de novo para atualizar as correspondências.", color = muted)
    }
    if (body is CollectionPayload.Playlists) {
        body.items.take(6).forEach { playlist ->
            Text(if (matches.playlist(playlist) == null) "${playlist.name} · pendente" else playlist.name, color = muted)
        }
    } else if (preview.kind == CollectionKind.LIBRARY) {
        matches.ids.keys.take(6).forEach { Text(it.title, color = muted) }
    }
    if (matches.missing.isNotEmpty()) {
        Text("Sem correspondência (${matches.missing.size}) · ${matches.missing.take(4).joinToString { it.title }}", color = muted)
    }
    if (matches.ambiguous.isNotEmpty()) {
        Text("Correspondência ambígua (${matches.ambiguous.size}) · ${matches.ambiguous.take(4).joinToString { it.title }}", color = muted)
    }
    if (preview.kind != CollectionKind.LIBRARY) {
        val effect = when (preview.kind) {
            CollectionKind.PLAYLISTS -> "As playlists completas serão copiadas. Quando o mesmo nome já existir com outras faixas, será criada uma cópia com outro nome."
            CollectionKind.FAVORITES -> "As faixas com correspondência serão marcadas como favoritas neste aparelho."
            else -> "As faixas com correspondência recebem a data mais recente e o maior total entre a conta e o aparelho."
        }
        Button(enabled = !busy && available > 0, onClick = {
            confirm(CollectionConsent("Aplicar neste aparelho?", effect, "Aplicar", CollectionAction.Apply(preview)))
        }) { Text("Aplicar neste aparelho") }
    }
    TextButton(enabled = !busy && !pending, onClick = {
        confirm(CollectionConsent("Remover publicação da conta?",
            "Os itens deste tipo serão removidos da conta. As cópias locais ficam nos aparelhos.",
            "Remover da conta", CollectionAction.Remove(preview)))
    }) { Text("Remover publicação da conta", color = MaterialTheme.colorScheme.error) }
}
