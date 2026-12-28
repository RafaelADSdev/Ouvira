package app.ouvira

import androidx.compose.ui.Modifier

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

@Composable
internal fun ImportComparisonPreview(
    comparison: ImportComparison, busy: Boolean, keepChoices: Boolean, onKeepChoices: (Boolean) -> Unit,
    onUpdate: () -> Unit, onCopy: () -> Unit,
) {
    val destination = comparison.destination
    val incoming = comparison.incoming
    val hasUncertainChoice = comparison.conflicts.any { occurrence ->
        destination.entries[occurrence.oldPosition].choice != null && incoming.entries[occurrence.newPosition].choice == null
    }
    LazyColumn(contentPadding = importPadding(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text("Destino: ${destination.name}", style = MaterialTheme.typography.titleLarge)
            Text("Arquivo: ${incoming.name}")
            Text("${destination.entries.size} → ${incoming.entries.size} faixas")
            Button(onUpdate, Modifier.fillMaxWidth(), enabled = !busy) { Text("Atualizar playlist salva") }
            OutlinedButton(onCopy, Modifier.fillMaxWidth(), enabled = !busy) { Text("Salvar arquivo como cópia separada") }
        }
        item { Text("Conflitos (${comparison.conflicts.size})", style = MaterialTheme.typography.titleMedium) }
        if (hasUncertainChoice) {
            item {
                Text("As associações incertas voltam à busca automática por padrão.")
                FilterChip(keepChoices, { onKeepChoices(!keepChoices) }, enabled = !busy,
                    label = { Text("Manter associações sugeridas") })
            }
        }
        items(comparison.conflicts, key = { "conflict-${it.newPosition}" }) { occurrence ->
            val old = destination.entries[occurrence.oldPosition]
            val new = incoming.entries[occurrence.newPosition]
            val details = when (occurrence.conflict) {
                ImportConflict.AMBIGUOUS_OCCURRENCE -> "Mudou a quantidade de ocorrências iguais."
                ImportConflict.DIFFERENT_RECORDING -> "Álbum ou duração sugerem outra gravação."
                ImportConflict.DIFFERENT_CHOICE -> "Será usada a associação escolhida na importação."
                null -> ""
            }
            ListItem(
                headlineContent = { Text("${occurrence.newPosition + 1}. ${new.track.label}") },
                supportingContent = {
                    Text(listOfNotNull(details, old.choice?.recording?.label?.let { "Associação anterior: $it" },
                        new.choice?.recording?.label?.let { "Escolha na importação: $it" }).joinToString("\n"))
                },
            )
        }
        item { Text("Inclusões (${comparison.added.size})", style = MaterialTheme.typography.titleMedium) }
        items(comparison.added, key = { "added-$it" }) { position ->
            ComparisonEntry(incoming.entries[position], "Posição ${position + 1} no arquivo")
        }
        item { Text("Remoções (${comparison.removed.size})", style = MaterialTheme.typography.titleMedium) }
        items(comparison.removed, key = { "removed-$it" }) { position ->
            ComparisonEntry(destination.entries[position], "Posição ${position + 1} na lista salva")
        }
        item { Text("Mudanças de ordem (${comparison.reordered.size})", style = MaterialTheme.typography.titleMedium) }
        items(comparison.reordered, key = { "order-${it.newPosition}" }) { occurrence ->
            ComparisonEntry(incoming.entries[occurrence.newPosition],
                "Posição ${occurrence.oldPosition + 1} na lista salva → ${occurrence.newPosition + 1} no arquivo")
        }
    }
}

@Composable
private fun ComparisonEntry(entry: ImportEntry, position: String) {
    ListItem(headlineContent = { Text(entry.track.label) }, supportingContent = {
        Text(listOf(entry.track.artist, position).filter(String::isNotBlank).joinToString(" · "))
    })
}
