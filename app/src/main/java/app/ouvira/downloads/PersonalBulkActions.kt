package app.ouvira

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Actions for the whole queue of links, since a playlist adds many items at once. */
@Composable
internal fun PersonalBulkActions(jobs: List<PersonalDownload>, run: (TransferCommand, Set<String>) -> Unit) {
    if (jobs.size < 2) return
    var confirm by remember { mutableStateOf(false) }
    fun ids(match: (PersonalDownload) -> Boolean) = jobs.filter(match).mapTo(HashSet()) { it.id }
    val active = ids { it.pending }
    val paused = ids { it.state == "paused" }
    val failed = ids { it.state == "failed" }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp)) {
        if (active.isNotEmpty()) TextButton({ run(TransferCommand.PAUSE, active) }) { Text("Pausar tudo") }
        if (paused.isNotEmpty()) TextButton({ run(TransferCommand.RESUME, paused) }) { Text("Continuar tudo") }
        if (failed.isNotEmpty()) TextButton({ run(TransferCommand.RETRY, failed) }) { Text("Repetir falhas (${failed.size})") }
        TextButton({ confirm = true }) { Text("Cancelar tudo (${jobs.size})") }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Cancelar ${jobs.size} downloads?") },
        text = { Text("As músicas já baixadas continuam no celular e na playlist.") },
        dismissButton = { TextButton({ confirm = false }) { Text("Voltar") } },
        confirmButton = { TextButton({ run(TransferCommand.CANCEL, ids { true }); confirm = false }) { Text("Cancelar downloads") } }
    )
}
