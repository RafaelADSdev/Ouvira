package app.ouvira

import android.text.format.Formatter.formatShortFileSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.access.AccessStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.withLock

private data class TravelFile(val id: String, val source: String, val remote: String, val revision: String, val bytes: Long)

private fun Song.travelFile() = TravelFile(id, source, remote, revision, bytes)

private data class TravelReview(
    val selection: TravelSelection,
    val target: String,
    val files: List<TravelFile>,
    val unverified: Boolean
)

@Composable
internal fun TravelScreen(vm: LibraryModel, onBack: () -> Unit) {
    val app = vm.app
    val profile = remember(vm) { app.profiles.active }
    val preferences = remember(profile) { TravelPreferences(app, profile) }
    val policy by AccessStore.get(app).state.collectAsStateWithLifecycle()
    val family by FamilyGate.revision(app).collectAsStateWithLifecycle()
    val context = LocalContext.current
    var selection by remember(profile) { mutableStateOf(TravelSelection(TravelKind.QUEUE)) }
    var expanded by remember(profile) { mutableStateOf(false) }
    var revision by remember(profile) { mutableIntStateOf(0) }
    var busy by remember(profile) { mutableStateOf(false) }
    var enabling by remember(profile, policy, family) { mutableStateOf(false) }
    var review by remember(profile, policy, family) { mutableStateOf<TravelReview?>(null) }
    val queue = if (selection.kind == TravelKind.QUEUE) vm.queue else emptyList()
    val current = if (selection.kind == TravelKind.QUEUE) vm.index else 0
    var snapshot by remember(profile, selection, queue, current, revision, policy, family) {
        mutableStateOf<TravelSnapshot?>(null)
    }
    var failed by remember(profile, selection, queue, current, revision, policy, family) { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { revision++ }
    LaunchedEffect(profile) {
        merge(vm.library.map { Unit }, vm.jobs.map { Unit }, vm.lists.map { Unit }, profile.options.map { Unit },
            preferences.changes, app.travelProfileChanges(), app.travelImportChanges(profile), app.travelStorageChanges(profile))
            .collect { revision++ }
    }
    LaunchedEffect(profile, selection, queue, current, revision, policy, family) {
        try {
            snapshot = app.readTravel(profile, setOf(selection), queue, current)
            failed = snapshot == null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }

    if (app.profiles.active !== profile) return
    Column(Modifier.fillMaxSize()) {
        Top("Modo Viagem", onBack)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = LocalPlayerInset.current + 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) content@{
            val data = snapshot
            if (data == null) {
                if (failed) {
                    Text("Não foi possível preparar o Modo Viagem.")
                    TextButton(onClick = { revision++ }) { Text("Atualizar") }
                } else CircularProgressIndicator()
                return@content
            }
            val options = listOf(
                TravelPlaylist(TravelSelection(TravelKind.QUEUE), "Fila atual"),
                TravelPlaylist(TravelSelection(TravelKind.FAVORITES), "Favoritas")
            ) + data.playlists
            val selected = options.firstOrNull { it.selection == selection }
            val follow = preferences.followed()
            val following = selection in follow
            Box {
                OutlinedButton(onClick = { expanded = true }) { Text(selected?.label ?: "Escolher playlist") }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 360.dp)) {
                    options.forEach { option ->
                        val suffix = if (option.selection.kind == TravelKind.IMPORTED) " · Importada" else ""
                        DropdownMenuItem(text = { Text(option.label + suffix) }, onClick = {
                            selection = option.selection
                            expanded = false
                        })
                    }
                }
            }
            if (selected == null) {
                if (following) TextButton(onClick = { preferences.setFollowing(selection, false); revision++ }) {
                    Text("Desativar para esta playlist")
                }
                return@content
            }

            val plan = data.plan
            val counts = plan.entries.groupingBy { it.status }.eachCount()
            Text("Preparação offline", style = MaterialTheme.typography.titleLarge)
            Text("${counts[TravelStatus.READY] ?: 0} prontas · ${counts[TravelStatus.MISSING] ?: 0} faltantes")
            Text("${counts[TravelStatus.PENDING] ?: 0} pendentes · ${counts[TravelStatus.UNAVAILABLE] ?: 0} indisponíveis")
            val estimate = plan.estimate(data.budget)
            if (plan.candidates.isNotEmpty()) {
                val known = formatShortFileSize(context, estimate.knownBytes)
                if (estimate.unknownSizes > 0) Text("$known estimados · ${estimate.unknownSizes} sem tamanho conhecido")
                else Text("$known estimados para baixar")
                if (estimate.outsideBudget > 0) Text("${estimate.outsideBudget} acima do espaço disponível após a reserva.")
            }
            Button(enabled = !busy && plan.ready.isNotEmpty(), onClick = {
                val requested = selection
                vm.task {
                    val latest = app.readTravel(profile, setOf(requested), queue, current) ?: return@task
                    val controller = vm.controller ?: return@task vm.message("Conectando ao player…")
                    if (app.profiles.active !== profile) return@task
                    val ready = latest.plan.ready
                    if (ready.isEmpty()) return@task vm.message("Nenhuma faixa pronta para ouvir offline.")
                    controller.setMediaItems(ready.map { travelRequest(it, profile) }, 0, 0L)
                    controller.prepare()
                    controller.play()
                }
            }) { Text("Tocar faixas prontas") }

            val download = data.withinBudget()
            if (download.isNotEmpty()) {
                Button(enabled = !busy, onClick = {
                    review = TravelReview(selection, data.destination, download.map { it.travelFile() }, false)
                }) {
                    Text("Baixar ${download.size} · ${formatShortFileSize(context, estimate.selectedBytes)}")
                }
            }
            val unverified = data.unverified()
            if (unverified != null) {
                OutlinedButton(enabled = !busy, onClick = {
                    review = TravelReview(selection, data.destination, listOf(unverified.travelFile()), true)
                }) { Text("Revisar download sem estimativa completa") }
            }
            if (!data.writable) TextButton(onClick = { vm.go("storage") }) { Text("Configurar pasta de downloads") }

            if (selection.isPlaylist) {
                OutlinedButton(enabled = !busy, onClick = {
                    if (following) {
                        preferences.setFollowing(selection, false)
                        revision++
                    } else enabling = true
                }) { Text(if (following) "Desativar download automático" else "Manter playlist sempre offline") }
            }
            if (follow.isNotEmpty()) TextButton(onClick = { preferences.clear(); revision++ }) {
                Text("Desativar todas as playlists automáticas")
            }
            if (plan.entries.isNotEmpty()) {
                var page by remember(selection) { mutableIntStateOf(0) }
                val currentPage = page.coerceIn(0, plan.entries.lastIndex / 10)
                val start = currentPage * 10
                val end = minOf(start + 10, plan.entries.size)
                Text("Faixas ${start + 1}–$end de ${plan.entries.size}", style = MaterialTheme.typography.titleMedium)
                for (i in start until end) {
                    val entry = plan.entries[i]
                    val title = entry.song?.title ?: "Sem correspondência"
                    val status = when (entry.status) {
                        TravelStatus.READY -> "Pronta"
                        TravelStatus.MISSING -> "Falta baixar"
                        TravelStatus.PENDING -> "Na fila"
                        TravelStatus.UNAVAILABLE -> "Indisponível"
                    }
                    if (entry.song == null && selection.kind == TravelKind.IMPORTED) {
                        TextButton(onClick = { vm.go("imports|${selection.id}|$i") }) {
                            Text("${i+1}. $title · Revisar")
                        }
                    } else Text("${i+1}. $title · $status")
                }
                if (start > 0) TextButton(onClick = { page = currentPage - 1 }) { Text("Anteriores") }
                if (end < plan.entries.size) TextButton(onClick = { page = currentPage + 1 }) { Text("Próximas") }
            }
        }
    }

    if (enabling) AlertDialog(
        onDismissRequest = { enabling = false },
        title = { Text("Manter playlist sempre offline?") },
        text = { Text("O Ouvira vai baixar novas faixas autorizadas desta playlist automaticamente quando puder confirmar o espaço e a reserva. Você pode desligar a qualquer momento. As cópias baixadas ficam no aparelho.") },
        dismissButton = { TextButton(onClick = { enabling = false }) { Text("Cancelar") } },
        confirmButton = {
            TextButton(enabled = snapshot?.playlists?.any { it.selection == selection } == true, onClick = {
                if (app.profiles.active === profile) preferences.setFollowing(selection, true)
                enabling = false
                revision++
            }) { Text("Ativar downloads automáticos") }
        }
    )
    review?.let { confirmation ->
        AlertDialog(
            onDismissRequest = { review = null },
            title = { Text(if (confirmation.unverified) "Baixar sem estimativa completa?" else "Adicionar aos downloads?") },
            text = {
                Text(if (confirmation.unverified) {
                    "O tamanho da faixa ou o espaço para baixá-la não pôde ser confirmado. Esta autorização vale para uma faixa."
                } else "${confirmation.files.size} faixas serão baixadas conforme a rede configurada para downloads.")
            },
            dismissButton = { TextButton(onClick = { review = null }) { Text("Cancelar") } },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    review = null
                    busy = true
                    vm.task {
                        try {
                            app.profiles.work.withLock {
                                val latest = app.readTravel(profile, setOf(confirmation.selection), vm.queue, vm.index)
                                    ?: return@withLock
                                val songs = if (confirmation.unverified) listOfNotNull(latest.unverified()) else latest.withinBudget()
                                if (latest.destination != confirmation.target || songs.map { it.travelFile() } != confirmation.files ||
                                    app.readOptionsFor(profile.id).target != confirmation.target) {
                                    vm.message("A seleção, o acesso ou o espaço mudou. Revise o plano atualizado.")
                                } else if (app.queue(songs, manual = true) > 0) {
                                    vm.message("Adicionado aos downloads.")
                                } else vm.message("Nenhuma nova faixa liberada para baixar.")
                            }
                        } finally {
                            busy = false
                            revision++
                        }
                    }
                }) { Text("Confirmar download") }
            }
        )
    }
}
