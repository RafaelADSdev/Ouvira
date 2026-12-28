package app.ouvira

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun FriendsScreen(vm: LibraryModel, onBack: () -> Unit) {
    val profile = vm.app.profiles.active
    val library = remember(vm, profile) { FriendsLibrary(vm, profile) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tv = isTelevision()
    val initialFocus = remember { FocusRequester() }
    val scroll = rememberLazyListState()
    var name by remember(profile) { mutableStateOf("Minha seleção") }
    var export by remember(profile) { mutableStateOf<FriendsExport?>(null) }
    var imported by remember(profile) { mutableStateOf<FriendsImport?>(null) }
    var pendingSave by remember(profile) { mutableStateOf<FriendsExport?>(null) }
    var pendingOpen by remember(profile) { mutableStateOf(false) }
    var busy by remember(profile) { mutableStateOf(false) }
    var notice by remember(profile) { mutableStateOf("") }
    val exporting = export
    val importing = imported
    val selection = exporting?.selection ?: importing?.selection
    val reviewing = selection != null

    fun back() {
        if (busy) return
        if (reviewing) {
            export = null
            imported = null
            pendingSave = null
            notice = ""
        } else onBack()
    }

    fun run(failure: String, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: FriendsRefusal) {
                notice = error.message.orEmpty()
            } catch (_: Exception) {
                notice = failure
            } finally {
                busy = false
            }
        }
    }

    fun openSelection(uri: Uri?) {
        val requested = pendingOpen
        pendingOpen = false
        if (uri != null && requested) run("Não foi possível abrir a seleção. Confira o arquivo .ouvira.json e o limite de 256 KiB.") {
            imported = library.openImport(uri)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), ::openSelection)
    val getContent = rememberLauncherForActivityResult(ActivityResultContracts.GetContent(), ::openSelection)
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(FRIENDS_MIME)) { uri: Uri? ->
        val confirmed = pendingSave
        pendingSave = null
        if (uri != null && confirmed != null) run("Não foi possível gravar a seleção no arquivo escolhido.") {
            library.writeExport(confirmed, uri)
            notice = "Seleção salva."
        }
    }

    BackHandler(enabled = reviewing || busy) { back() }
    LaunchedEffect(reviewing) { scroll.scrollToItem(0) }
    LaunchedEffect(tv, reviewing, busy) {
        if (tv && !busy && scroll.firstVisibleItemIndex == 0) {
            withFrameNanos { }
            initialFocus.requestFocus()
        }
    }

    Column(Modifier.fillMaxSize().imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Top("Seleção para amigos", ::back)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (busy || notice.isNotEmpty()) {
            Text(if (busy) "Conferindo a seleção…" else notice,
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.primary)
        }
        LazyColumn(
            state = scroll,
            modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
            contentPadding = PaddingValues(20.dp, 12.dp, 20.dp, LocalPlayerInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (selection == null) {
                        Text("Exporte os títulos, artistas, álbuns e durações da sua fila local. " +
                            "Quem receber usa as músicas do próprio aparelho.")
                        OutlinedButton(enabled = !busy && !pendingOpen, modifier = Modifier.focusRequester(initialFocus), onClick = {
                            run("O seletor de arquivos está indisponível neste aparelho.") {
                                pendingOpen = true
                                try {
                                    try {
                                        open.launch(arrayOf("*/*"))
                                    } catch (_: ActivityNotFoundException) {
                                        getContent.launch("*/*")
                                    }
                                } catch (error: Exception) {
                                    pendingOpen = false
                                    throw error
                                }
                            }
                        }) { Text("Abrir seleção") }
                        OutlinedTextField(name, { name = it.take(FRIENDS_MAX_NAME) }, Modifier.fillMaxWidth(),
                            label = { Text("Nome da seleção") }, enabled = !busy, singleLine = true)
                        Button(enabled = !busy && vm.controller != null && name.isNotBlank() &&
                            vm.queue.size in 1..FRIENDS_MAX_ITEMS, onClick = {
                            run("Confira o nome e as faixas. A seleção deve caber em 256 KiB, sem dados privados.") {
                                export = library.exportPreview(name)
                            }
                        }) { Text("Revisar fila atual") }
                        if (vm.queue.isEmpty()) Text("Adicione músicas locais à fila para montar uma seleção.")
                        else if (vm.queue.size > FRIENDS_MAX_ITEMS) Text("A seleção aceita até $FRIENDS_MAX_ITEMS faixas.")
                    } else {
                        Text(selection.name, style = MaterialTheme.typography.titleLarge)
                        TextButton(::back, Modifier.focusRequester(initialFocus), enabled = !busy) { Text("Voltar") }
                        if (exporting != null) {
                            Text("${selection.tracks.size} faixas na ordem abaixo. O arquivo contém apenas os dados da prévia.")
                            Button(enabled = !busy && pendingSave == null, onClick = {
                                run("Não foi possível abrir o seletor para salvar neste aparelho.") {
                                    library.confirmExport(exporting)
                                    pendingSave = exporting
                                    try {
                                        save.launch(FRIENDS_FILE_NAME)
                                    } catch (error: Exception) {
                                        pendingSave = null
                                        throw error
                                    }
                                }
                            }) { Text("Salvar arquivo") }
                            OutlinedButton(enabled = !busy && pendingSave == null, onClick = {
                                run("O compartilhamento direto está indisponível. Use Salvar arquivo.") {
                                    library.shareExport(context, exporting)
                                }
                            }) { Text("Compartilhar arquivo") }
                        }
                        if (importing != null) {
                            val local = importing.matches.count { it.status == FriendsMatchStatus.LOCAL }
                            val absent = importing.matches.count { it.status == FriendsMatchStatus.MISSING }
                            val ambiguous = importing.matches.size - local - absent
                            Text("$local locais · $absent ausentes · $ambiguous ambíguas")
                            Text("Para substituir a fila, todas as faixas precisam de uma cópia local autorizada. " +
                                "A fila anterior ficará em Sessões salvas.")
                            Button(enabled = !busy && importing.ids != null && vm.controller != null, onClick = {
                                run("Não foi possível carregar a seleção. Atualize a prévia e tente novamente.") {
                                    val updated = library.applyImport(importing)
                                    imported = updated
                                    notice = if (updated == null) "Seleção carregada. Toque em reproduzir para ouvir."
                                        else "A biblioteca mudou. Confira a prévia atualizada."
                                }
                            }) { Text("Confirmar e substituir fila") }
                            OutlinedButton(enabled = !busy, onClick = {
                                run("Não foi possível atualizar a prévia.") {
                                    imported = library.refreshImport(selection)
                                }
                            }) { Text("Atualizar prévia") }
                        }
                    }
                }
            }
            if (selection != null) itemsIndexed(selection.tracks) { i, track ->
                FriendsTrackRow(i, track, importing?.matches?.get(i)?.status, tv)
            }
        }
    }
}

@Composable
private fun FriendsTrackRow(i: Int, track: CollectionTrack, status: FriendsMatchStatus?, television: Boolean) {
    var focused by remember { mutableStateOf(false) }
    val focus = if (television) Modifier.onFocusChanged { focused = it.isFocused }.focusable() else Modifier
    val background = if (focused) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    Column(Modifier.fillMaxWidth().background(background, RoundedCornerShape(8.dp)).then(focus).padding(8.dp)) {
        Text("${i + 1}. ${track.title}", style = MaterialTheme.typography.titleMedium)
        Text(listOf(track.artist, track.album, millisText(track.durationMs)).filter { it.isNotBlank() }.joinToString(" · "))
        when (status) {
            FriendsMatchStatus.MISSING -> Text("Cópia local autorizada ausente", color = MaterialTheme.colorScheme.error)
            FriendsMatchStatus.AMBIGUOUS -> Text("Mais de uma cópia corresponde", color = MaterialTheme.colorScheme.error)
            FriendsMatchStatus.LOCAL, null -> Unit
        }
    }
}
