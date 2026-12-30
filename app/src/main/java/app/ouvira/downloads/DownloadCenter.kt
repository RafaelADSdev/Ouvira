package app.ouvira

import android.content.ClipboardManager
import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.view.ViewTreeObserver

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun DownloadCenter(vm: LibraryModel, options: Options) {
    val familyRevision by FamilyGate.revision(vm.app).collectAsStateWithLifecycle()
    val profile = vm.app.profiles.active.id
    val access = MusicSearchAccess(profile, familyRevision, FamilyGate.isProtected(vm.app, profile))
    val askNotifications = rememberNotificationAsk()
    val history = vm.downloadHistory
    val input = vm.downloadLinkInput
    var error by remember(profile) { mutableStateOf<String?>(null) }
    val draft = vm.linkDraft

    Column(Modifier.fillMaxSize()) {
        Top("Downloads", vm::back)
        PrimaryTabRow(selectedTabIndex = if (history) 1 else 0) {
            Tab(!history, { vm.downloadHistory = false }, text = { Text("Por link") })
            Tab(history, { vm.downloadHistory = true }, text = { Text("Baixados") })
        }
        if (history) DownloadHistory(vm, access)
        else if (access.isProtected) {
            Text("Downloads por link estão indisponíveis neste perfil.", Modifier.padding(24.dp))
        } else {
            val focus = LocalFocusManager.current
            DownloadLinkForm(input, error, allowAutoFill = draft == null,
                edit = { vm.downloadLinkInput = it; error = null }, pasteError = { error = it }) {
                val link = downloadLink(input)
                if (link == null) error = "Cole um único link HTTPS válido."
                else {
                    focus.clearFocus()
                    vm.downloadLinkInput = link
                    vm.linkDraft = link
                    vm.autoReviewLink = true
                }
            }
        }
    }

    if (draft != null && !access.isProtected) key(draft, access) {
        val playlist = musicPage(draft)?.publicPlaylistId()
        if (playlist != null) {
            PlaylistLinkDialog(vm, access, playlist, {
                if (vm.app.downloadAccess() != access) throw CatalogIssue("O perfil mudou. Abra o link novamente.")
                if (!vm.app.online()) throw CatalogIssue("Confira sua conexão com a internet.")
            }, dismiss = { vm.linkDraft = null }, loadOnOpen = vm.autoReviewLink) {
                vm.linkDraft = null
                vm.downloadLinkInput = ""
                vm.downloadHistory = true
            }
        } else PersonalImport(vm, options, access, startScan = vm.autoReviewLink,
            askNotifications = askNotifications, editLink = {
                vm.downloadLinkInput = downloadLink(draft).orEmpty()
                vm.downloadHistory = false
                vm.linkDraft = null
            }) {
            vm.downloadLinkInput = ""
            vm.downloadHistory = true
        }
    }
    LaunchedEffect(draft, access) {
        if (access.isProtected && draft != null) vm.linkDraft = null
    }
}

@Composable private fun DownloadLinkForm(
    input: String, error: String?, allowAutoFill: Boolean, edit: (String) -> Unit,
    pasteError: (String) -> Unit, submit: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    fun copiedLink(): String? = runCatching {
        clipboard?.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.let { item ->
            (item.text ?: item.uri?.toString())?.toString()?.let(::downloadLink)
        }
    }.getOrNull()

    // Android allows clipboard reads while the window is focused, including on return from another app.
    val shouldFill by rememberUpdatedState(allowAutoFill && input.isBlank())
    val fill by rememberUpdatedState(edit)
    DisposableEffect(view, clipboard) {
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused && shouldFill) copiedLink()?.let(fill)
        }
        val observer = view.viewTreeObserver
        observer.addOnWindowFocusChangeListener(listener)
        if (view.hasWindowFocus() && shouldFill) copiedLink()?.let(fill)
        onDispose { if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener) }
    }

    val colors = MaterialTheme.colorScheme
    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 24.dp,
        bottom = 24.dp + LocalPlayerInset.current)) {
        item {
            Surface(shape = RoundedCornerShape(26.dp), color = colors.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(14.dp), color = colors.primaryContainer) {
                            Icon(I.Download, null, Modifier.padding(12.dp), tint = colors.onPrimaryContainer)
                        }
                        Canvas(Modifier.width(100.dp).height(44.dp)) {
                            val bars = listOf(.18f, .34f, .62f, .40f, .91f, .56f, .78f, .35f, .21f)
                            bars.forEachIndexed { i, bar ->
                                val x = size.width * (i + .5f) / bars.size
                                val half = size.height * bar / 2f
                                drawLine(colors.primary.copy(alpha = .46f), Offset(x, center.y - half),
                                    Offset(x, center.y + half), 3.dp.toPx(), StrokeCap.Round)
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Label("Música por link", 25, weight = FontWeight.ExtraBold)
                        Text("Abra o link de uma faixa ou playlist para escolher o que baixar.",
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                    OutlinedTextField(input, { edit(it.take(8192)) }, Modifier.fillMaxWidth(),
                        label = { Text("Link da música ou playlist") }, placeholder = { Text("https://…") },
                        leadingIcon = { Icon(I.Link, null) }, singleLine = true, isError = error != null,
                        supportingText = error?.let { message -> { Text(message) } },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { submit() }))
                    Button(submit, Modifier.fillMaxWidth().heightIn(min = 50.dp), enabled = input.isNotBlank()) {
                        Text("Continuar")
                        Spacer(Modifier.width(8.dp))
                        Icon(I.ArrowForward, null, Modifier.size(18.dp))
                    }
                    TextButton({
                        copiedLink()?.let(edit) ?: pasteError("Nenhum link válido na área de transferência.")
                    }, Modifier.align(Alignment.CenterHorizontally)) {
                        Icon(I.ContentPaste, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Colar link")
                    }
                }
            }
        }
    }
}

@Composable internal fun VideoDownloads(vm: LibraryModel, options: Options) {
    val revision by FamilyGate.revision(vm.app).collectAsStateWithLifecycle()
    val profile = vm.app.profiles.active.id
    val access = MusicSearchAccess(profile, revision, FamilyGate.isProtected(vm.app, profile))
    val askNotifications = rememberNotificationAsk()
    Column(Modifier.fillMaxSize()) {
        Top("Fila de vídeos", vm::back)
        DownloadHistory(vm, access, video = true)
    }
    vm.linkDraft?.let { draft ->
        if (!access.isProtected) key(draft, access) { PersonalImport(vm, options, access, false, askNotifications) {} }
    }
}

@Composable private fun DownloadHistory(vm: LibraryModel, access: MusicSearchAccess, video: Boolean = false) {
    val queue by remember(vm) { vm.dao.personalQueue() }.collectAsStateWithLifecycle(emptyList())
    val saved by remember(vm) { vm.dao.downloadedAudio() }.collectAsStateWithLifecycle(emptyList())
    val library by vm.library.collectAsStateWithLifecycle()
    val songs = remember(saved, library) {
        saved.mapNotNull { file ->
            library.byId["doc:${file.local}"]?.takeIf { !it.hidden && !it.trashed && it.offline }?.let { file to it }
        }.distinctBy { it.second.id }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var cancel by remember { mutableStateOf<PersonalDownload?>(null) }
    val matches = remember(songs, query) { songs.filter { query.trim().folded() in it.second.searchText } }
    val active = queue.filter { it.isVideo == video }
    val context = LocalContext.current
    fun control(command: TransferCommand, id: String) {
        vm.task {
            if (vm.app.downloadAccess() == access && !access.isProtected && !vm.app.controlPersonal(access.profile, id, command))
                vm.message("O download já mudou. Confira a fila.")
        }
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp + LocalPlayerInset.current)) {
        if (!access.isProtected && active.size > 1) item {
            PersonalBulkActions(active) { command, ids ->
                vm.task {
                    if (vm.app.downloadAccess() == access) vm.app.controlPersonalAll(access.profile, ids, command)
                }
            }
        }
        if (!access.isProtected && (active.isNotEmpty() || video)) personalQueue(active, ::control) { cancel = it }
        if (!video) item {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Label("No aparelho", 22, weight = FontWeight.ExtraBold)
                if (songs.isNotEmpty()) OutlinedTextField(query, { query = it.take(100) }, Modifier.fillMaxWidth(),
                    label = { Text("Buscar nos baixados") }, singleLine = true, leadingIcon = { Icon(I.Search, null) })
                if (matches.isEmpty()) Text(if (songs.isEmpty()) "As músicas baixadas por link vão aparecer aqui."
                    else "Nenhuma música corresponde à busca.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (!video) items(matches, key = { it.first.id }) { (file, song) ->
            Row(Modifier.fillMaxWidth().clickable {
                vm.play(matches.map { it.second }, matches.indexOfFirst { it.first.id == file.id })
            }.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Cover(song, Modifier.size(58.dp))
                Column(Modifier.weight(1f)) {
                    Text(song.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                    Text(listOfNotNull(song.artist.takeIf { it.isNotBlank() },
                        durationLabel(song.duration).takeIf { song.duration > 0 },
                        Formatter.formatShortFileSize(context, file.bytes).takeIf { file.bytes > 0 }).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(I.PlayArrow, null, tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
    cancel?.let { file ->
        AlertDialog(onDismissRequest = { cancel = null }, title = { Text("Cancelar download?") },
            text = { Text("O pedido de ${file.title} será removido da fila.") },
            dismissButton = { TextButton({ cancel = null }) { Text("Voltar") } },
            confirmButton = { TextButton({ control(TransferCommand.CANCEL, file.id); cancel = null }) { Text("Cancelar download") } })
    }
}
