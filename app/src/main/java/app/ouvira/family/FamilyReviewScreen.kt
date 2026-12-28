package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.ouvira.access.AccessStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable internal fun FamilyReviewScreen(
    vm: LibraryModel,
    profile: String,
    rules: FamilyRules,
    feedback: String?,
    onBack: () -> Unit,
    save: ((FamilyRules) -> FamilyRules) -> Unit
) {
    val sourceStore = remember(vm) { AccessStore.get(vm.app) }
    val access by sourceStore.state.collectAsState()
    val records: List<Song>? by remember(vm, profile) { vm.app.dao.watchRows() }.collectAsState(initial = null)
    val allowedRows = key(records, access, profile) {
        val rows = records
        val policy = access
        val filtered by produceState<List<Song>?>(null) {
            if (rows == null) return@produceState
            do {
                val now = System.currentTimeMillis()
                value = withContext(Dispatchers.Default) { rows.filter { policy.permits(profile, it, now) } }
                val next = policy.blocks.asSequence().flatMap { sequenceOf(it.from, it.until) }
                    .filterNotNull().filter { it > now }.minOrNull() ?: break
                delay((next - System.currentTimeMillis()).coerceAtLeast(1))
            } while (true)
        }
        filtered
    }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<String?>(null) }
    val shown = remember(allowedRows, query) {
        val term = query.trim().folded()
        val rows = allowedRows.orEmpty()
        if (term.isEmpty()) rows else rows.filter { term in it.searchText }
    }

    Column(Modifier.fillMaxSize()) {
        Top("Revisar faixas", onBack)
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            singleLine = true, label = { Text("Buscar faixa, artista ou álbum") })
        if (feedback != null) Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) { FamilyFeedback(feedback) }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp + LocalPlayerInset.current)) {
            if (shown.isEmpty()) item {
                Text(when {
                    allowedRows == null -> "Carregando faixas…"
                    query.isNotBlank() -> "Nenhuma faixa encontrada."
                    else -> "Nenhuma faixa disponível para revisão."
                }, Modifier.padding(20.dp))
            }
            items(shown, key = { it.id }) { song ->
                val decision = familyDecisionLabel(rules.decisions[song.id], rules.mode)
                val subtitle = listOf(song.artist, song.album, decision).filter { it.isNotBlank() }.joinToString(" · ")
                ItemRow(I.MusicNote, song.title, subtitle) {
                    if (sourceStore.state.value.permits(profile, song, System.currentTimeMillis())) selected = song.id
                }
            }
        }
    }

    val song = allowedRows?.firstOrNull { it.id == selected }
    if (song != null && access.permits(profile, song, System.currentTimeMillis())) {
        val choices = rules.decisions
        val rows = allowedRows.orEmpty()
        val suggestion = key(song, rules.assistance, choices, rows) {
            val result by produceState<String?>(null) {
                if (rules.assistance) value = withContext(Dispatchers.Default) {
                    val (allowed, blocked) = choices.entries.partition { it.value == FamilyDecision.ALLOW }
                    FamilyClassifier(rows, allowed.mapTo(HashSet()) { it.key }, blocked.mapTo(HashSet()) { it.key }).suggest(song)
                }
            }
            result
        }
        FamilyTrackDialog(song, rules, suggestion, onDismiss = { selected = null }) { decision ->
            if (sourceStore.state.value.permits(profile, song, System.currentTimeMillis())) {
                save { it.decide(song.id, decision) }
            }
            selected = null
        }
    }
}

private fun familyDecisionLabel(decision: FamilyDecision?, mode: FamilyMode): String = when (decision) {
    FamilyDecision.ALLOW -> "Permitida pelo responsável"
    FamilyDecision.BLOCK -> "Bloqueada pelo responsável"
    null -> when (mode) {
        FamilyMode.REVIEW -> "Pendente de revisão"
        FamilyMode.BLOCK_UNKNOWN -> "Bloqueada por padrão"
        FamilyMode.ALLOW_UNKNOWN -> "Sem classificação"
        FamilyMode.CHILD_LIBRARY -> "Fora da seleção infantil"
    }
}

@Composable private fun FamilyTrackDialog(
    song: Song, rules: FamilyRules, suggestion: String?, onDismiss: () -> Unit,
    onDecision: (FamilyDecision?) -> Unit
) {
    val decision = rules.decisions[song.id]
    AlertDialog(onDismissRequest = onDismiss, title = { Text(song.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val details = listOf(song.artist, song.album, song.fileName).filter { it.isNotBlank() }.distinct().joinToString(" · ")
                if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall)
                Text(familyDecisionLabel(decision, rules.mode))
                if (rules.assistance) {
                    Text("Sugestão local", style = MaterialTheme.typography.titleSmall)
                    Text(suggestion ?: "Sem sugestão para esta faixa.")
                }
                Button({ onDecision(FamilyDecision.ALLOW) }, Modifier.fillMaxWidth(), enabled = decision != FamilyDecision.ALLOW) {
                    Text(if (rules.mode == FamilyMode.CHILD_LIBRARY) "Incluir na seleção infantil" else "Permitir faixa")
                }
                OutlinedButton({ onDecision(FamilyDecision.BLOCK) }, Modifier.fillMaxWidth(), enabled = decision != FamilyDecision.BLOCK) {
                    Text("Bloquear faixa")
                }
                if (decision != null) TextButton({ onDecision(null) }, Modifier.fillMaxWidth()) { Text("Remover decisão") }
            }
        }, confirmButton = { TextButton(onDismiss) { Text("Fechar") } })
}
