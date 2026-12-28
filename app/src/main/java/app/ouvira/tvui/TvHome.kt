package app.ouvira.tvui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.ouvira.Cover
import app.ouvira.I
import app.ouvira.Label
import app.ouvira.LocalPlayerInset
import app.ouvira.Mark
import app.ouvira.Song
import app.ouvira.folded
import app.ouvira.millisText
import app.ouvira.muted

internal data class TvDestination(val route: String, val label: String, val icon: ImageVector)

/** Screens reachable straight from the TV home. Each one still applies its own permissions. */
internal fun tvDestinations(restricted: Boolean): List<TvDestination> = buildList {
    add(TvDestination("sessions", "Sessões", I.Bookmarks))
    add(TvDestination("connect", "Connect", I.Devices))
    add(TvDestination("discover", "Integrações", I.Search))
    add(TvDestination("profiles", "Perfis", I.AccountCircle))
    add(TvDestination("dj", "Ouvira DJ", I.GraphicEq))
    add(TvDestination("listening", "Minha escuta", I.History))
    add(TvDestination("downloads", "Downloads", I.Download))
    add(TvDestination("sound", "Áudio e filas", I.Speaker))
    add(TvDestination("about", "Sobre e privacidade", I.Info))
    if (!restricted) {
        add(TvDestination("imports", "Importar playlists", I.PlaylistAdd))
        add(TvDestination("sources", "Pastas e contas", I.FolderOpen))
        add(TvDestination("settings", "Configurações", I.Settings))
    }
}

private const val LIBRARY = "nav:home"
private val playerKeys = setOf("previous", "toggle", "next", "open")

@Composable
internal fun TvHome(
    songs: List<Song>,
    currentId: String?,
    playing: Boolean,
    profileName: String,
    restricted: Boolean,
    covered: Boolean,
    onTop: Boolean,
    go: (String) -> Unit,
    play: (List<Song>, Int) -> Unit,
    previous: () -> Unit,
    toggle: () -> Unit,
    next: () -> Unit,
    openPlayer: () -> Unit,
    chooseFiles: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    val items = remember(songs, query) {
        val term = query.folded()
        if (term.isBlank()) songs else songs.filter { term in it.searchText }
    }
    val ids = remember(items) { items.mapTo(HashSet()) { it.id } }
    val current = remember(songs, currentId) { songs.find { it.id == currentId } }
    val destinations = remember(restricted) { tvDestinations(restricted) }

    val focus = rememberTvFocus("")
    var lastRail by rememberSaveable { mutableStateOf(LIBRARY) }
    var lastContent by rememberSaveable { mutableStateOf("") }
    val rail = remember { FocusRequester() }
    val content = remember { FocusRequester() }

    fun isRail(id: String) = id == LIBRARY || destinations.any { "nav:${it.route}" == id }
    fun isContent(id: String) = when {
        songs.isEmpty() -> id == "choose" || id == "sources"
        id.startsWith("song:") -> id.removePrefix("song:") in ids
        id == "search" -> !editing
        id == "field" -> editing
        id == "clear" -> !editing && query.isNotEmpty()
        else -> false
    }
    val contentDefault = when {
        songs.isEmpty() -> "choose"
        editing -> "field"
        items.isEmpty() -> "search"
        else -> "song:" + (current?.id?.takeIf { it in ids } ?: items.first().id)
    }
    val valid = isRail(focus.key) || isContent(focus.key) || (current != null && focus.key in playerKeys)
    val anchor = if (valid) focus.key else contentDefault
    val contentAnchor = if (isContent(lastContent)) lastContent else contentDefault
    val railAnchor = if (isRail(lastRail)) lastRail else LIBRARY

    // Removing the focused node can briefly give focus to a neighbouring control.
    // Even callbacks from the outgoing composition must respect the new destination.
    var handled by remember { mutableIntStateOf(-1) }
    val restoring by rememberUpdatedState(when {
        covered || !onTop -> ""
        !valid || handled != focus.request -> anchor
        else -> null
    })

    fun slot(id: String, toRail: Boolean = false, toContent: Boolean = false): Modifier =
        Modifier.focusRequester(focus.anchor(id == anchor))
            .focusRequester(focus.anchor(id == railAnchor, rail))
            .focusRequester(focus.anchor(id == contentAnchor, content))
            .onFocusChanged {
                if (it.isFocused && (restoring == null || restoring == id)) {
                    focus.key = id
                    if (id.startsWith("nav:")) lastRail = id
                    else if (id !in playerKeys) lastContent = id
                }
            }
            .focusProperties {
                if (toRail) left = rail
                if (toContent) right = content
            }

    val list = rememberLazyListState()
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(focus.request, covered, onTop, songs.isEmpty(), valid) {
        if (covered) {
            // LocalTvFocusable disables the home controls. Do not clear the overlay's focus.
            handled = -1
            return@LaunchedEffect
        }
        if (!onTop || (inside && valid && handled == focus.request)) return@LaunchedEffect
        if (anchor.startsWith("song:")) {
            withFrameNanos {}
            val row = items.indexOfFirst { "song:${it.id}" == anchor }
            if (row >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == row }) list.scrollToItem(row)
        }
        focus.restore()
        handled = focus.request
    }

    fun finishSearch() {
        editing = false
        focus.move(items.firstOrNull()?.let { "song:${it.id}" } ?: "search")
    }
    BackHandler(onTop && !covered && (editing || query.isNotEmpty())) {
        if (!editing) query = ""
        editing = false
        focus.move("search")
    }

    CompositionLocalProvider(LocalTvFocusable provides !covered) {
        Row(
            Modifier.fillMaxSize().onFocusChanged { inside = it.hasFocus }
                .padding(horizontal = 32.dp).padding(top = 20.dp, bottom = LocalPlayerInset.current + 12.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(Modifier.width(196.dp).fillMaxHeight()) {
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Mark(30)
                    Label("Ouvira", 24, weight = FontWeight.ExtraBold, modifier = Modifier.padding(start = 8.dp))
                }
                Label(profileName, 13, muted, modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 10.dp))
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    NavItem(I.LibraryMusic, "Biblioteca", true, slot(LIBRARY, toContent = true)) {
                        focus.move(contentAnchor)
                    }
                    destinations.forEach {
                        NavItem(it.icon, it.label, false, slot("nav:${it.route}", toContent = true)) { go(it.route) }
                    }
                }
            }

            Column(Modifier.weight(1f).fillMaxHeight()) {
                Label("Sua biblioteca", 26, weight = FontWeight.ExtraBold)
                if (songs.isEmpty()) {
                    Label("Adicione músicas a esta TV", 21, weight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp), lines = 2)
                    Label("Escolha arquivos acessíveis neste aparelho para ouvir sem depender do celular.",
                        15, muted, lines = 3)
                    TextAction("Escolher músicas", slot("choose", toRail = true).padding(top = 16.dp), chooseFiles)
                    TextAction("Pastas e contas", slot("sources", toRail = true).padding(top = 8.dp)) { go("sources") }
                } else {
                    Label(if (items.size == 1) "1 música" else "${items.size} músicas", 13, muted,
                        modifier = Modifier.padding(bottom = 8.dp))
                    if (editing) OutlinedTextField(
                        query, { query = it }, singleLine = true,
                        placeholder = { Text("Buscar na biblioteca") },
                        leadingIcon = { Icon(I.Search, null) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { finishSearch() }),
                        modifier = Modifier.fillMaxWidth().then(slot("field"))
                            .focusProperties { canFocus = !covered }
                            .onPreviewKeyEvent {
                                val down = it.type == KeyEventType.KeyDown && it.key == Key.DirectionDown
                                if (down) finishSearch()
                                down
                            },
                    ) else Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvSurface(
                            { editing = true; focus.move("field") },
                            Modifier.weight(1f).then(slot("search", toRail = true)),
                            idle = MaterialTheme.colorScheme.surfaceContainer,
                        ) { foreground, _ ->
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(I.Search, null, Modifier.size(20.dp))
                                Label(if (query.isEmpty()) "Buscar na biblioteca" else "Busca: $query", 15, foreground,
                                    modifier = Modifier.padding(start = 10.dp))
                            }
                        }
                        if (query.isNotEmpty()) RoundAction(I.Close, "Limpar busca", slot("clear")) {
                            query = ""
                            focus.move("search")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (items.isEmpty()) Label("Nenhuma música encontrada.", 16, muted)
                    else LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(4.dp),
                        contentPadding = PaddingValues(bottom = 4.dp)) {
                        itemsIndexed(items, key = { _, song -> song.id }) { row, song ->
                            SongItem(song, song.id == current?.id, playing,
                                Modifier.fillMaxWidth().then(slot("song:${song.id}", toRail = true))) {
                                play(items, row)
                            }
                        }
                    }
                }
            }

            if (current != null) Column(
                Modifier.width(220.dp).fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Cover(current, Modifier.aspectRatio(1f), 20)
                }
                Label(current.title, 18, weight = FontWeight.Bold, align = TextAlign.Center,
                    modifier = Modifier.padding(top = 10.dp), lines = 2)
                Label(current.artist, 14, muted)
                Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RoundAction(I.SkipPrevious, "Anterior", slot("previous").focusProperties { left = content },
                        click = previous)
                    RoundAction(if (playing) I.Pause else I.PlayArrow, if (playing) "Pausar" else "Reproduzir",
                        slot("toggle"), click = toggle)
                    RoundAction(I.SkipNext, "Próxima", slot("next"), click = next)
                }
                TextAction("Abrir player", slot("open").focusProperties { left = content }, openPlayer)
            }
        }
    }
}

@Composable
private fun NavItem(icon: ImageVector, label: String, active: Boolean, modifier: Modifier, click: () -> Unit) {
    TvSurface(click, Modifier.fillMaxWidth().then(modifier), active) { foreground, quiet ->
        Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(20.dp), tint = quiet)
            Label(label, 15, foreground, FontWeight.SemiBold, Modifier.padding(start = 12.dp))
        }
    }
}

@Composable
private fun TextAction(label: String, modifier: Modifier, click: () -> Unit) {
    // The caller's padding comes after the focus modifiers and stays outside the highlight.
    TvSurface(click, modifier, idle = MaterialTheme.colorScheme.secondaryContainer) { foreground, _ ->
        Label(label, 15, foreground, FontWeight.Bold, Modifier.padding(horizontal = 18.dp, vertical = 9.dp))
    }
}

@Composable
private fun RoundAction(icon: ImageVector, description: String, modifier: Modifier, click: () -> Unit) {
    TvSurface(click, modifier.size(48.dp), idle = Color.Transparent, shape = CircleShape,
        alignment = Alignment.Center) { foreground, _ ->
        Icon(icon, description, Modifier.size(28.dp), tint = foreground)
    }
}

@Composable
private fun SongItem(song: Song, selected: Boolean, playing: Boolean, modifier: Modifier, click: () -> Unit) {
    TvSurface(click, modifier, selected) { foreground, quiet ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Cover(song, Modifier.size(44.dp), 8)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Label(song.title, 16, foreground, FontWeight.Bold)
                Label(song.artist, 13, quiet)
            }
            if (song.cloud) Icon(if (song.offline) I.DownloadDone else I.CloudQueue,
                if (song.offline) "Baixada" else "Drive", Modifier.padding(end = 8.dp).size(16.dp), tint = quiet)
            if (selected) Icon(I.GraphicEq, if (playing) "Em reprodução" else "Faixa atual", tint = foreground)
            else if (song.duration > 0) Label(millisText(song.duration), 12, quiet)
        }
    }
}
