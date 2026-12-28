package app.ouvira

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private data class LibraryBackupStatus(val message: String, val error: Boolean = false)

@Composable
internal fun LibraryBackupScreen(vm: LibraryModel, onBack: () -> Unit) {
    val store = remember(vm) { LibraryBackupStore(vm.app, vm.app.profiles.active) }
    val scope = rememberCoroutineScope()
    val isTv = isTelevision()
    val mainFocus = remember { FocusRequester() }
    val previewFocus = remember { FocusRequester() }
    var preview by remember { mutableStateOf<LibraryBackupPreview?>(null) }
    var status by remember { mutableStateOf<LibraryBackupStatus?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun runOperation(fallback: String, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = null
        scope.launch {
            try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: LibraryBackupException) {
                status = LibraryBackupStatus(error.message ?: fallback, error = true)
            } catch (_: Exception) {
                status = LibraryBackupStatus(fallback, error = true)
            } finally {
                busy = false
            }
        }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runOperation("Não foi possível gravar o backup no arquivo escolhido.") {
            val result = store.export(uri)
            val omitted = result.omittedPlaylists + result.omittedSessions
            val message = if (omitted == 0) "Backup exportado."
                else "Backup exportado. ${result.omittedPlaylists} playlists e ${result.omittedSessions} sessões " +
                    "vazias ou com faixas indisponíveis ficaram de fora."
            status = LibraryBackupStatus(message)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runOperation("Não foi possível abrir o arquivo escolhido.") {
            preview = store.preview(uri)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Top("Backup portátil", onBack)
        Column(
            modifier = Modifier.widthIn(max = 700.dp).align(Alignment.CenterHorizontally).verticalScroll(rememberScrollState())
                .padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            val pending = preview
            if (pending == null) {
                Text("Leve favoritas, edições de faixas, playlists e sessões salvas para outro aparelho. " +
                    "As músicas precisam estar acessíveis ao perfil que restaurar o backup.")
                Button(
                    enabled = !busy,
                    modifier = Modifier.focusRequester(mainFocus),
                    onClick = {
                        runOperation("Não foi possível abrir o seletor para exportar neste aparelho.") {
                            store.checkExport()
                            export.launch("Ouvira-biblioteca.json")
                        }
                    }
                ) { Text("Exportar backup") }
                OutlinedButton(enabled = !busy, onClick = {
                    status = null
                    try {
                        open.launch(arrayOf("application/json", "text/json", "application/octet-stream", "text/plain"))
                    } catch (_: Exception) {
                        status = LibraryBackupStatus("O seletor de arquivos está indisponível neste aparelho.", error = true)
                    }
                }) { Text("Abrir backup") }
            } else {
                LibraryBackupSummary(pending)
                if (pending.plan.hasChanges) {
                    Button(
                        enabled = !busy,
                        modifier = Modifier.focusRequester(previewFocus),
                        onClick = {
                            runOperation("Não foi possível restaurar o backup. Tente novamente.") {
                                when (val result = store.restore(pending)) {
                                    is LibraryBackupRestore.ReviewAgain -> {
                                        preview = result.preview
                                        status = LibraryBackupStatus("A biblioteca mudou. Confira a prévia atualizada.")
                                    }
                                    is LibraryBackupRestore.Applied -> {
                                        preview = null
                                        val plan = result.plan
                                        status = LibraryBackupStatus("Restauração concluída. ${plan.favorites.size} favoritas, " +
                                            "${plan.edits.size} edições, ${plan.playlists.size} playlists e " +
                                            "${plan.sessions.size} sessões salvas neste perfil.")
                                    }
                                }
                            }
                        }
                    ) { Text("Restaurar neste perfil") }
                }
                val modifier = if (pending.plan.hasChanges) Modifier else Modifier.focusRequester(previewFocus)
                TextButton(enabled = !busy, modifier = modifier, onClick = {
                    preview = null
                    status = null
                }) {
                    Text(if (pending.plan.hasChanges) "Cancelar" else "Voltar aos backups")
                }
            }
            val notice = status
            if (busy || notice != null) {
                Text(
                    if (busy) "Processando backup…" else notice?.message.orEmpty(),
                    color = if (notice?.error == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
            }
        }
    }

    LaunchedEffect(isTv, preview, busy) {
        if (isTv && !busy) {
            withFrameNanos { }
            (if (preview == null) mainFocus else previewFocus).requestFocus()
        }
    }
}

@Composable
private fun LibraryBackupSummary(preview: LibraryBackupPreview) {
    val plan = preview.plan
    val missing = plan.matches.count { it.kind == LibraryBackupMatchKind.MISSING }
    val ambiguous = plan.matches.count { it.kind == LibraryBackupMatchKind.AMBIGUOUS }
    val matched = plan.matches.size - missing - ambiguous
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Prévia da restauração", style = MaterialTheme.typography.titleLarge)
        Text("$matched faixas encontradas · $missing ausentes · $ambiguous ambíguas")
        Text("${plan.favorites.size} novas favoritas · ${plan.edits.size} edições de faixas")
        Text("${plan.playlists.size} playlists · ${plan.sessions.size} sessões a salvar")
        if (plan.editConflicts > 0) Text("${plan.editConflicts} conflitos de edição. As edições deste perfil serão mantidas.")
        if (plan.nameConflicts > 0) Text("${plan.nameConflicts} nomes em uso receberão um sufixo.")
        if (plan.incompletePlaylists + plan.incompleteSessions > 0) {
            Text("${plan.incompletePlaylists} playlists e ${plan.incompleteSessions} sessões com faixas pendentes ficarão de fora.")
        }
        if (plan.existingPlaylists + plan.existingSessions > 0) {
            Text("${plan.existingPlaylists} playlists e ${plan.existingSessions} sessões já existem neste perfil.")
        }
        if (!plan.hasChanges) Text("Nenhuma alteração está disponível para restaurar.")
    }
}
