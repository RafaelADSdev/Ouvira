package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// "Minhas filas". Trocar, atualizar e excluir sempre pedem confirmação. A regra de cada ação
// fica em MultiQueueRules.kt, a gravação em MultiQueueStore.kt e a ponte com o player em
// MultiQueueActions.kt. Todos os controles são focalizáveis, para uso com D-pad na TV.
@Composable internal fun MultiQueueScreen(vm: LibraryModel, onBack: () -> Unit) {
    val profileId = vm.app.profiles.active.id
    val store = remember(profileId) { MultiQueueStore(vm.app, profileId) }
    var revision by remember { mutableIntStateOf(0) }
    val loaded by produceState<Result<MultiQueueState>?>(null, store, revision) {
        value = withContext(Dispatchers.IO) { runCatching { store.read() } }
    }
    // Marcas de origem das faixas do player. Recalculadas quando a fila em uso muda.
    val owners by produceState(emptySet<String>(), vm.queue) {
        value = vm.controller?.multiQueueOwners().orEmpty()
    }
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<NamedQueue?>(null) }
    var switching by remember { mutableStateOf<NamedQueue?>(null) }
    var updating by remember { mutableStateOf<NamedQueue?>(null) }
    var deleting by remember { mutableStateOf<NamedQueue?>(null) }
    val savedQueues by remember(vm) { vm.dao.sessions() }.collectAsStateWithLifecycle(emptyList())
    val library by vm.library.collectAsStateWithLifecycle()
    var selectedSavedQueue by remember { mutableStateOf<String?>(null) }
    var deletingSavedQueue by remember { mutableStateOf<SavedSession?>(null) }
    val changed: () -> Unit = { revision++ }

    val result = loaded
    val state = result?.getOrNull()
    val existing = state?.queues.orEmpty()
    val activeId = state?.active
    val linked = state?.linkedQueue(vm.queue, owners)
    val records = existing.sortedWith(compareBy<NamedQueue> { it.name.folded() }.thenBy { it.id })
    val inUse = vm.queue.size
    val statusText = when {
        inUse == 0 -> "Nada está tocando agora. Toque em uma música para montar a fila em uso."
        linked != null -> "Em uso: «${linked.name}» • $inUse faixas"
        else -> "Fila em uso • $inUse faixas"
    }

    Column {
        Top("Minhas filas", onBack)
        LazyColumn(
            Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = LocalPlayerInset.current + 24.dp),
        ) {
            item {
                Label(
                    "Filas nomeadas",
                    size = 17,
                    weight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }
            item {
                Label(
                    statusText,
                    size = 15,
                    weight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    lines = 3,
                )
            }
            item {
                ItemRow(
                    I.BookmarkAdd,
                    "Criar a partir da fila em uso",
                    if (inUse == 0) "Comece a ouvir para criar uma fila." else "$inUse faixas • a posição atual também é guardada",
                    highlight = inUse > 0,
                ) {
                    if (inUse == 0) {
                        vm.message("Sua fila está vazia.")
                    } else {
                        creating = true
                    }
                }
            }
            item {
                ItemRow(
                    I.Refresh,
                    "Atualizar fila vinculada",
                    if (linked == null) {
                        "Disponível quando a fila em uso vier de uma fila salva."
                    } else {
                        "Guarda a fila em uso em «${linked.name}»."
                    },
                    highlight = linked != null,
                ) {
                    if (linked == null) {
                        vm.message("A fila em uso não está vinculada a uma fila salva.")
                    } else {
                        updating = linked
                    }
                }
            }
            if (result == null) {
                item {
                    Label("Carregando filas…", size = 14, color = muted, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                }
            } else if (result.isFailure) {
                item {
                    Label(
                        result.exceptionOrNull()?.message ?: "Não foi possível ler as filas nomeadas.",
                        size = 14,
                        color = muted,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        lines = 3,
                    )
                }
            } else if (records.isEmpty()) {
                item {
                    Label(
                        "Nenhuma fila nomeada ainda.",
                        size = 14,
                        color = muted,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        lines = 3,
                    )
                }
            }
            items(records, key = { "named:${it.id}" }) { record ->
                val isLinked = linked?.id == record.id
                val note = when {
                    isLinked -> "Em uso"
                    record.id == activeId -> "Alterada fora desta tela"
                    record.automatic -> "Automática"
                    else -> null
                }
                ItemRow(
                    I.QueueMusic,
                    record.name,
                    listOfNotNull("${record.queue.ids.size} faixas", "Parou em ${millisText(record.queue.position)}", note)
                        .joinToString(" • "),
                    highlight = isLinked,
                    tail = {
                        Row {
                            Action(I.Edit, "Renomear ${record.name}") { renaming = record }
                            Action(I.DeleteOutline, "Excluir fila ${record.name}") { deleting = record }
                        }
                    },
                ) {
                    if (isLinked) {
                        vm.message("Esta fila já está em uso. Use Atualizar para salvar alterações.")
                    } else {
                        switching = record
                    }
                }
            }
            item {
                Label(
                    "Filas salvas",
                    size = 17,
                    weight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )
            }
            if (savedQueues.isEmpty()) {
                item {
                    Label(
                        "Abra as opções da fila de reprodução e toque em Salvar fila atual.",
                        size = 14,
                        color = muted,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        lines = 3,
                    )
                }
            }
            items(savedQueues, key = { "saved:${it.id}" }) { saved ->
                val song = saved.queue.ids.getOrNull(saved.queue.current)?.let(library.byId::get)
                ItemRow(
                    I.Bookmarks,
                    saved.name,
                    "${saved.queue.ids.size} faixas • ${song?.title ?: "Indisponível"} • ${millisText(saved.queue.position)}",
                    tail = { Action(I.DeleteOutline, "Excluir cópia ${saved.name}") { deletingSavedQueue = saved } },
                ) {
                    selectedSavedQueue = if (selectedSavedQueue == saved.id) null else saved.id
                }
                if (selectedSavedQueue == saved.id) {
                    Column(Modifier.padding(start = 42.dp, end = 16.dp, bottom = 12.dp)) {
                        Label("A fila anterior ficará salva neste perfil.", 13, muted, lines = 2)
                        RestoreMode.entries.forEach { mode ->
                            if (mode != RestoreMode.APPEND || vm.queue.isNotEmpty()) {
                                TextButton(onClick = {
                                    selectedSavedQueue = null
                                    vm.restoreSession(saved, mode)
                                }) { Text(mode.title) }
                            }
                        }
                    }
                }
            }
        }
    }

    deletingSavedQueue?.let { saved ->
        AlertDialog(
            onDismissRequest = { deletingSavedQueue = null },
            title = { Text("Excluir fila salva?") },
            text = { Text("Os arquivos de música serão mantidos.") },
            confirmButton = {
                TextButton(onClick = {
                    deletingSavedQueue = null
                    if (selectedSavedQueue == saved.id) selectedSavedQueue = null
                    vm.task { vm.dao.forgetSession(saved.id) }
                }) { Text("Excluir") }
            },
            dismissButton = { TextButton(onClick = { deletingSavedQueue = null }) { Text("Cancelar") } },
        )
    }

    if (creating) {
        MultiQueueNameDialog(
            title = "Criar fila",
            initial = "",
            taken = { multiQueueNameTaken(existing, it) },
            onDismiss = { creating = false },
        ) { name ->
            creating = false
            vm.createMultiQueue(store, profileId, name, changed)
        }
    }
    renaming?.let { target ->
        MultiQueueNameDialog(
            title = "Renomear fila",
            initial = target.name,
            taken = { multiQueueNameTaken(existing, it, exceptId = target.id) },
            onDismiss = { renaming = null },
        ) { name ->
            renaming = null
            vm.renameMultiQueue(store, profileId, target, name, changed)
        }
    }
    switching?.let { target ->
        MultiQueueConfirm(
            title = "Trocar para «${target.name}»?",
            text = (if (inUse == 0) "" else "A fila em uso será guardada antes da troca. ") +
                "A reprodução pausa e você toca em reproduzir para continuar.",
            confirm = "Trocar",
            onDismiss = { switching = null },
        ) {
            switching = null
            vm.switchMultiQueue(store, profileId, target, changed)
        }
    }
    updating?.let { target ->
        MultiQueueConfirm(
            title = "Atualizar «${target.name}»?",
            text = "A versão salva será trocada pela fila em uso, com $inUse faixas.",
            confirm = "Atualizar",
            onDismiss = { updating = null },
        ) {
            updating = null
            vm.updateMultiQueue(store, profileId, target, changed)
        }
    }
    deleting?.let { target ->
        MultiQueueConfirm(
            title = "Excluir fila?",
            text = "A fila «${target.name}» sai desta lista. As músicas e os arquivos baixados serão mantidos.",
            confirm = "Excluir",
            onDismiss = { deleting = null },
        ) {
            deleting = null
            vm.deleteMultiQueue(store, profileId, target, changed)
        }
    }
}

@Composable private fun MultiQueueConfirm(
    title: String,
    text: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable private fun MultiQueueNameDialog(
    title: String,
    initial: String,
    taken: (String) -> Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    val clean = cleanMultiQueueName(text)
    val error = if (clean != null && taken(clean)) "Já existe uma fila com este nome." else null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(MULTI_QUEUE_NAME_LIMIT) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Nome da fila") },
                    singleLine = true,
                    isError = error != null,
                )
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = clean != null && error == null,
                onClick = { clean?.let(onConfirm) },
            ) { Text("Salvar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}
