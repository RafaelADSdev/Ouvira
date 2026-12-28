package app.ouvira

import android.text.format.Formatter.formatShortFileSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.access.AccessStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val COPIES_SHOWN = 4

/** [groups] is null while searching, and [ignored] is null when the saved decisions cannot be read. */
internal data class DuplicatesState(
    val groups: List<DuplicateGroup>? = null,
    val failed: Boolean = false,
    val ignored: IgnoredDuplicates? = IgnoredDuplicates(),
    val hashes: Map<String, FileHash> = emptyMap(),
    val comparing: String? = null
)

@Composable
internal fun DuplicatesScreen(vm: LibraryModel, onBack: () -> Unit) {
    val app = vm.app
    val profile = remember(vm) { app.profiles.active }
    val finder = remember(profile) { DuplicateLibrary(app, profile) }
    val scope = rememberCoroutineScope()
    val library by profile.library.collectAsStateWithLifecycle()
    val settings by profile.options.collectAsStateWithLifecycle()
    val access by AccessStore.get(app).state.collectAsStateWithLifecycle()
    val family by FamilyGate.revision(app).collectAsStateWithLifecycle()
    // The outer null means that the decisions are still loading.
    val decisions = remember(finder) { finder.store.changes.map { listOf(it) } }
    val ignored by decisions.collectAsStateWithLifecycle(initialValue = null)
    // A new access rule must not leave a blocked song on the screen during the search.
    var groups by remember(finder, access, family) { mutableStateOf<List<DuplicateGroup>?>(null) }
    var failed by remember(finder, access, family) { mutableStateOf(false) }
    var hashes by remember(finder) { mutableStateOf(emptyMap<String, FileHash>()) }
    var comparing by remember(finder) { mutableStateOf<String?>(null) }
    var comparison by remember(finder) { mutableStateOf<Job?>(null) }
    var refresh by remember { mutableIntStateOf(0) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(finder, access, family, settings.driveAccount, refresh) {
        // Collecting does not cancel a search in progress, so a long sync cannot starve it.
        profile.library.collect {
            try {
                groups = finder.find()
                failed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                groups = null
                failed = true
            }
            delay(500)
        }
    }

    fun compare(group: DuplicateGroup) {
        if (comparing != null) return
        comparing = group.key
        comparison = scope.launch {
            try {
                val read = finder.hash(group)
                hashes = hashes - group.songs.map { it.id }.toSet() + read
                if (read.size < 2) vm.message("Não foi possível ler ao menos dois arquivos para comparar.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                vm.message("Não foi possível comparar os arquivos.")
            } finally {
                comparing = null
            }
        }
    }

    val loaded = ignored
    DuplicatesContent(
        state = DuplicatesState(if (loaded == null) null else groups, failed, loaded?.first(), hashes, comparing),
        tv = isTelevision(),
        joined = { group -> group.songs.map { library.byId[it.id]?.id }.distinct().singleOrNull() != null },
        onBack = onBack,
        onRetry = { failed = false; refresh++ },
        onEdit = { song -> vm.editTrack(song.id) },
        onIgnore = { group -> vm.task { finder.store.ignore(group) } },
        onRestore = { group -> vm.task { finder.store.restore(group) } },
        onCompare = ::compare,
        onStopComparing = { comparison?.cancel() }
    )
}

@Composable
internal fun DuplicatesContent(
    state: DuplicatesState,
    tv: Boolean,
    joined: (DuplicateGroup) -> Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onEdit: (Song) -> Unit,
    onIgnore: (DuplicateGroup) -> Unit,
    onRestore: (DuplicateGroup) -> Unit,
    onCompare: (DuplicateGroup) -> Unit,
    onStopComparing: () -> Unit
) {
    var showIgnored by rememberSaveable { mutableStateOf(false) }
    var undo by remember { mutableStateOf<DuplicateGroup?>(null) }
    val firstFocus = remember { FocusRequester() }
    val undoFocus = remember { FocusRequester() }
    val (dismissed, suggested) = remember(state.groups, state.ignored) {
        state.groups.orEmpty().partition { state.ignored != null && it in state.ignored }
    }
    val shown = if (showIgnored) dismissed else suggested
    // Only offer to undo what is really saved.
    val undoable = undo?.takeIf { !showIgnored && state.ignored != null && it in state.ignored }

    Column(Modifier.fillMaxSize()) {
        Top("Músicas repetidas", onBack)
        Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 760.dp).fillMaxWidth()
            .padding(horizontal = if (tv) 32.dp else 20.dp)) {
            Text("Compare as cópias antes de decidir. O Ouvira não apaga nem altera os arquivos.",
                style = MaterialTheme.typography.bodyMedium, color = muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!showIgnored, { showIgnored = false }, { Text("Sugestões (${suggested.size})") },
                    Modifier.focusRequester(firstFocus).smartListFocus())
                FilterChip(showIgnored, { showIgnored = true }, { Text("Ignoradas (${dismissed.size})") },
                    Modifier.smartListFocus())
            }
            if (undoable != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Sugestão ignorada neste perfil.",
                        Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                    TextButton(onClick = { onRestore(undoable); undo = null },
                        modifier = Modifier.focusRequester(undoFocus).smartListFocus()) { Text("Desfazer") }
                }
                // The focused button left with its group.
                LaunchedEffect(tv, undoable.key) { if (tv) undoFocus.requestFocus() }
            }
        }
        LazyColumn(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = 760.dp).fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(
                start = if (tv) 32.dp else 16.dp, end = if (tv) 32.dp else 16.dp,
                top = 8.dp, bottom = LocalPlayerInset.current + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.ignored == null) item {
                Text("Não foi possível ler as sugestões ignoradas deste perfil. Elas foram preservadas.")
            }
            when {
                state.failed -> item {
                    Column {
                        Text("Não foi possível comparar a biblioteca.", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        TextButton(onClick = onRetry, modifier = Modifier.smartListFocus()) { Text("Tentar novamente") }
                    }
                }
                state.groups == null -> item { Text("Procurando músicas repetidas…") }
                shown.isEmpty() -> item {
                    Text(if (showIgnored) "Nenhuma sugestão ignorada neste perfil."
                        else "Nenhuma música repetida para revisar.")
                }
                else -> items(shown, key = { it.key }) { group ->
                    DuplicateCard(
                        group, state, showIgnored, joined(group), onEdit,
                        onDecide = {
                            if (showIgnored) onRestore(group) else { undo = group; onIgnore(group) }
                        },
                        onCompare = { onCompare(group) }, onStopComparing = onStopComparing
                    )
                }
            }
        }
    }
    LaunchedEffect(tv) { if (tv) firstFocus.requestFocus() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DuplicateCard(
    group: DuplicateGroup,
    state: DuplicatesState,
    ignored: Boolean,
    joined: Boolean,
    onEdit: (Song) -> Unit,
    onDecide: () -> Unit,
    onCompare: () -> Unit,
    onStopComparing: () -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val content = group.compareContent(state.hashes)
    val letters = group.songs.mapNotNull { state.hashes.contentOf(it) }.distinct()
    val differences = remember(group) { group.differences() }
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("${group.songs.size} ${if (group.reason.exact) "cópias exatas" else "cópias semelhantes"}",
            Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(explanation(group), style = MaterialTheme.typography.bodyMedium, color = muted)
        if (differences.isNotEmpty())
            Text("Muda entre elas: ${differences.joinToString()}.", style = MaterialTheme.typography.bodyMedium)
        if (joined) Text("Já aparecem como uma só música na biblioteca.", style = MaterialTheme.typography.bodyMedium, color = muted)
        for (song in if (expanded) group.songs else group.songs.take(COPIES_SHOWN)) key(song.id) {
            val letter = state.hashes.contentOf(song)?.let { letters.indexOf(it) + 1 }
            CopyDetails(song, letter.takeIf { content != null }) { onEdit(song) }
        }
        if (!expanded && group.songs.size > COPIES_SHOWN)
            TextButton(onClick = { expanded = true }, modifier = Modifier.smartListFocus()) {
                Text("Ver todas as ${group.songs.size} cópias")
            }
        if (content != null) Text(when (content) {
            ContentComparison.IDENTICAL -> "SHA-256 igual: os arquivos são idênticos."
            ContentComparison.PARTIAL -> "Parte dos arquivos é idêntica. Confira o número do conteúdo em cada cópia."
            ContentComparison.DIFFERENT -> "SHA-256 diferente: os arquivos lidos não são idênticos. Ainda podem ser a mesma música em outra qualidade ou com outras informações."
        }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onDecide, enabled = state.ignored != null, modifier = Modifier.smartListFocus()) {
                Text(if (ignored) "Mostrar novamente" else "Ignorar sugestão")
            }
            if (state.comparing == group.key) {
                TextButton(onClick = onStopComparing, modifier = Modifier.smartListFocus()) { Text("Cancelar comparação") }
            } else if (group.canCompareContent()) {
                TextButton(onClick = onCompare, enabled = state.comparing == null, modifier = Modifier.smartListFocus()) {
                    Text("Comparar arquivos")
                }
            }
        }
    }
}

private fun explanation(group: DuplicateGroup) = when (group.reason) {
    DuplicateReason.SAME_FILE -> "São entradas do mesmo arquivo. Apagar esse arquivo afeta todas elas."
    DuplicateReason.SAME_CONTENT -> "O conteúdo dos arquivos é o mesmo."
    DuplicateReason.SAME_NAME_AND_SIZE -> "Têm o mesmo nome e tamanho de arquivo. Ouça antes de tratar como iguais."
    DuplicateReason.SAME_TAGS -> if (group.songs.any { it.duration <= 0 })
        "Têm o mesmo título, artista e álbum, mas falta a duração de alguma cópia. Podem ser versões diferentes."
    else "Têm o mesmo título e artista, com duração próxima. Podem ser versões diferentes."
}

private fun origin(song: Song): String {
    val place = when {
        !song.cloud -> if (song.onThisDevice()) "Neste aparelho" else "Pelo seletor de arquivos"
        song.remote.startsWith("content:") -> "Google Drive pelo seletor"
        else -> "Google Drive"
    }
    return when {
        !song.cloud || !song.offline -> place
        song.fresh -> "$place, com cópia offline"
        else -> "$place, com cópia offline desatualizada"
    }
}

@Composable
private fun CopyDetails(song: Song, content: Int?, onEdit: () -> Unit) {
    val context = LocalContext.current
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Label(song.title, 16, weight = FontWeight.SemiBold, lines = 3)
            Label("${song.artist} • ${song.album}", 14, muted, lines = 3)
            Label(listOfNotNull(
                if (song.duration > 0) millisText(song.duration) else "duração não informada",
                song.bytes.takeIf { it > 0 }?.let { formatShortFileSize(context, it) },
                song.fileFormat()
            ).joinToString(" • "), 13, muted, lines = 2)
            Label("${origin(song)} • ${song.folder}", 13, muted, lines = 3)
            Label(song.fileName, 13, muted, lines = 2)
            if (content != null) Label("Conteúdo $content", 13, lilac, FontWeight.Bold)
        }
        TextButton(onClick = onEdit, enabled = !song.trashed, modifier = Modifier.smartListFocus()
            .semantics { contentDescription = "Editar ${song.title}, ${song.folder}" }) { Text("Editar") }
    }
}
