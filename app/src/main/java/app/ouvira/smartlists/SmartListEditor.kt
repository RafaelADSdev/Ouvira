package app.ouvira

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

internal data class SmartListDraft(
    val previous: SmartList?,
    val name: String = previous?.name.orEmpty(),
    val filters: SmartListRules = previous?.rules ?: SmartListRules(),
    val minimum: String = filters.minMinutes?.toString().orEmpty(),
    val maximum: String = filters.maxMinutes?.toString().orEmpty(),
    val limit: String = filters.limit.toString()
) {
    val rules: SmartListRules?
        get() = filters.copy(
            minMinutes = minimum.takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: 0 },
            maxMinutes = maximum.takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: 0 },
            limit = limit.toIntOrNull() ?: 0
        ).takeIf { it.isValid() }
}

@Composable
internal fun SmartListEditor(
    draft: SmartListDraft,
    historyEnabled: Boolean,
    enabled: Boolean,
    firstFocus: FocusRequester,
    change: (SmartListDraft) -> Unit
) {
    val filters = draft.filters
    fun update(value: SmartListRules) = change(draft.copy(filters = value))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SmartListField("Nome da playlist", draft.name, SMART_LIST_NAME_LIMIT, enabled,
            Modifier.fillMaxWidth().focusRequester(firstFocus)) { change(draft.copy(name = it)) }
        Text("As faixas precisam atender a todas as regras preenchidas.", style = MaterialTheme.typography.bodyMedium)
        SmartListField("Artista", filters.artist, SMART_LIST_TEXT_LIMIT, enabled) { update(filters.copy(artist = it)) }
        SmartListField("Álbum", filters.album, SMART_LIST_TEXT_LIMIT, enabled) { update(filters.copy(album = it)) }
        SmartListField("Buscar na faixa", filters.query, SMART_LIST_TEXT_LIMIT, enabled) { update(filters.copy(query = it)) }
        SmartListChoice("Origem", filters.origin, SmartListOrigin.entries, { it.label }, enabled) {
            update(filters.copy(origin = it))
        }
        SmartListToggle("Somente favoritas", filters.favorites, enabled) { update(filters.copy(favorites = it)) }
        SmartListToggle("Somente disponíveis no aparelho", filters.offline, enabled) { update(filters.copy(offline = it)) }
        SmartListToggle("Ouvidas nos últimos 30 dias", filters.recent, enabled && (historyEnabled || filters.recent)) {
            update(filters.copy(recent = it))
        }
        SmartListToggle(
            "Pouco ouvidas · menos de 10 min de escuta", filters.littleListening,
            enabled && (historyEnabled || filters.littleListening)
        ) { update(filters.copy(littleListening = it)) }
        if (!historyEnabled) Text(
            "Ative o registro em Minha escuta para usar regras de histórico.",
            style = MaterialTheme.typography.bodyMedium
        )
        SmartListBounds(draft, enabled, change)
        val orders = SmartListOrder.entries.filter { historyEnabled || !it.usesHistory }
        SmartListChoice("Ordem", filters.order, orders, { it.label }, enabled) { update(filters.copy(order = it)) }
    }
}

@Composable
private fun SmartListBounds(draft: SmartListDraft, enabled: Boolean, change: (SmartListDraft) -> Unit) {
    val min = draft.minimum.toIntOrNull()
    val max = draft.maximum.toIntOrNull()
    val invalidRange = min != null && max != null && min > max
    Text("Duração da faixa", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmartListNumber("Mín. (min)", draft.minimum, SMART_LIST_DURATION_LIMIT, enabled, Modifier.weight(1f), invalidRange) {
            change(draft.copy(minimum = it))
        }
        SmartListNumber("Máx. (min)", draft.maximum, SMART_LIST_DURATION_LIMIT, enabled, Modifier.weight(1f), invalidRange) {
            change(draft.copy(maximum = it))
        }
    }
    if (invalidRange) Text("A duração mínima deve ser menor ou igual à máxima.", color = MaterialTheme.colorScheme.error)
    else Text("Duração opcional, de 1 a $SMART_LIST_DURATION_LIMIT min.", style = MaterialTheme.typography.bodyMedium)
    SmartListNumber("Limite de faixas", draft.limit, SMART_LIST_TRACK_LIMIT, enabled, required = true) {
        change(draft.copy(limit = it))
    }
    Text("De 1 a $SMART_LIST_TRACK_LIMIT faixas.", style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun SmartListField(
    label: String,
    value: String,
    limit: Int,
    enabled: Boolean,
    modifier: Modifier = Modifier.fillMaxWidth(),
    change: (String) -> Unit
) {
    OutlinedTextField(value, { if (it.length <= limit) change(it) }, modifier,
        enabled = enabled, singleLine = true, label = { Text(label) })
}

@Composable
private fun SmartListNumber(
    label: String,
    value: String,
    max: Int,
    enabled: Boolean,
    modifier: Modifier = Modifier.fillMaxWidth(),
    invalidRange: Boolean = false,
    required: Boolean = false,
    change: (String) -> Unit
) {
    val invalid = if (value.isEmpty()) required else value.toIntOrNull()?.let { it !in 1..max } ?: true
    OutlinedTextField(
        value, { if (it.length <= max.toString().length && it.all { digit -> digit in '0'..'9' }) change(it) },
        modifier, enabled = enabled, isError = invalid || invalidRange, singleLine = true,
        label = { Text(label) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
    )
}

@Composable
internal fun SmartListToggle(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).smartListFocus()
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyLarge, color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun <T> SmartListChoice(label: String, value: T, options: List<T>, text: (T) -> String, enabled: Boolean, change: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().smartListFocus(), enabled = enabled) {
            Text("$label: ${text(value)}", Modifier.fillMaxWidth())
        }
        DropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }) {
            for (option in options) {
                DropdownMenuItem(
                    text = { Text(text(option)) },
                    onClick = { open = false; change(option) },
                    modifier = Modifier.smartListFocus()
                )
            }
        }
    }
}
