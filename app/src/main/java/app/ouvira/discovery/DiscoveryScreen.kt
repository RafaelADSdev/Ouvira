package app.ouvira

import android.content.Intent
import android.text.format.Formatter
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

private data class PendingOnlineSelection(
    val entry: OnlineEntry,
    val recording: OnlineRecording,
    val formats: List<OnlineAudioFormat>,
    val canExport: Boolean,
)

private data class LinkNotice(
    val title: String,
    val message: String,
    val page: MusicPage? = null,
    val showImport: Boolean = false,
    val offerTitle: Boolean = false,
)

private fun MusicPage.reviewNotice(): LinkNotice {
    val link = catalogLink()
    val target = link?.page ?: this
    val message = when (link?.kind) {
        OnlineItemKind.TRACK -> "Você pode abrir esta faixa no $service. O download direto ainda não está disponível."
        OnlineItemKind.PLAYLIST -> "Abra a playlist no $service ou importe uma lista exportada para procurar as músicas na biblioteca."
        OnlineItemKind.ALBUM -> "Este link abre um álbum. Para escolher uma música, compartilhe o link da faixa."
        else -> "O link abre ${target.url.toUri().host}. O download direto deste serviço ainda não está disponível."
    }
    return LinkNotice(service, message, target, showImport = link?.kind == OnlineItemKind.PLAYLIST,
        offerTitle = link?.kind == OnlineItemKind.TRACK && OnlineService.fromMusicPage(target) == OnlineService.SPOTIFY)
}

@Composable
internal fun DiscoveryScreen(
    vm: LibraryModel,
    catalogOverride: OnlineCatalogCoordinator? = null,
) {
    val context = LocalContext.current
    val library by vm.library.collectAsStateWithLifecycle()
    val profile = vm.app.profiles.active.id
    val familyRevision = remember(vm.app) { FamilyGate.revision(vm.app) }
    val familyVersion by familyRevision.collectAsStateWithLifecycle()
    val restricted = FamilyGate.isProtected(vm.app, profile)

    fun currentAccess(): MusicSearchAccess? {
        if (vm.app.profiles.active.id != profile) return null
        return MusicSearchAccess(profile, familyRevision.value, FamilyGate.isProtected(vm.app, profile))
    }

    val owner = MusicSearchAccess(profile, familyVersion, restricted)
    val session = remember(owner) { CatalogSession(owner) }
    val checkWeb = remember(vm.app, owner) {
        {
            if (owner.isProtected || vm.app.downloadAccess() != owner)
                throw CatalogIssue("O acesso ao perfil mudou. Confira a busca novamente.")
            if (!vm.app.online()) throw CatalogIssue("Confira sua conexão com a internet.")
        }
    }
    val web = remember(checkWeb) { YouTubePages(checkWeb) }
    val music = remember(checkWeb) { YouTubeMusicPages(checkWeb) }
    val connect = rememberCatalogLogin(session, ::currentAccess)
    val connected = session.adapters
    val catalog = catalogOverride ?: remember(vm.app, connected, web, music) {
        productionOnlineCatalog(vm.app::online, connected, web, music)
    }

    var mode by rememberSaveable { mutableIntStateOf(0) } // 0 = Biblioteca, 1 = Online
    var query by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val active = vm.stack.lastOrNull() == "discover"
    var lists by remember(profile) { mutableStateOf<List<ImportedPlaylist>>(emptyList()) }
    var pending by remember(profile, library) { mutableStateOf<List<Unresolved>?>(null) }
    var linkText by remember { mutableStateOf("") }
    var linkDialog by remember { mutableStateOf(false) }

    // Keep online drafts, results and pending approvals out of saved instance state.
    var selectedService by remember(profile) { mutableStateOf(OnlineService.YOUTUBE) }
    var onlineQuery by remember(profile) { mutableStateOf("") }
    var onlineBusy by remember(profile) { mutableStateOf(false) }
    var onlineOutcome by remember(profile) { mutableStateOf<OnlineSearchOutcome?>(null) }
    var externalReview by remember(profile) { mutableStateOf<OnlineExternalReview?>(null) }
    var pendingSelection by remember(profile) { mutableStateOf<PendingOnlineSelection?>(null) }
    var selectedFormat by remember(profile) { mutableStateOf<OnlineAudioFormat?>(null) }
    var resolvingFormat by remember(profile) { mutableStateOf(false) }
    var linkNotice by remember(profile) { mutableStateOf<LinkNotice?>(null) }
    var onlineJob by remember(profile) { mutableStateOf<Job?>(null) }
    var onlineToken by remember(profile) { mutableStateOf<Any?>(null) }

    fun openExternal(url: String) {
        if (currentAccess()?.isProtected != false) return
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
            )
        }.onFailure { vm.message("Nenhum aplicativo disponível para abrir o link.") }
    }

    fun runOnlineTask(block: suspend () -> Unit) {
        onlineJob?.cancel()
        val token = Any()
        onlineToken = token
        onlineJob = scope.launch {
            onlineBusy = true
            try {
                block()
            } finally {
                if (onlineToken === token) onlineBusy = false
            }
        }
    }

    suspend fun loadSelection(entry: OnlineEntry, recording: OnlineRecording, access: MusicSearchAccess) {
        if (currentAccess() != access || access.isProtected) return
        if (!catalog.canOfferDownload(recording)) {
            val page = recording.pageUrl?.let(::musicPage)?.takeIf {
                OnlineService.fromMusicPage(it) == recording.service
            }
            linkNotice = LinkNotice(
                recording.title,
                recording.unavailableReason.ifBlank {
                    "O download desta faixa ainda não está disponível no ${recording.service.label}."
                },
                page?.catalogLink()?.page ?: page,
            )
            return
        }
        when (val outcome = catalog.listFormats(recording, access, ::currentAccess)) {
            is OnlineFormatsOutcome.Available -> {
                pendingSelection = PendingOnlineSelection(entry, outcome.recording, outcome.formats, outcome.canExport)
                val preferred = vm.app.options.value.personalBitrate
                selectedFormat = outcome.formats.firstOrNull { it.bitrateKbps == preferred }
            }
            is OnlineFormatsOutcome.ServiceNotEnabled -> {
                linkNotice = LinkNotice(recording.service.label, outcome.message)
            }
            is OnlineFormatsOutcome.Unavailable -> {
                linkNotice = LinkNotice(recording.service.label, outcome.message)
            }
            is OnlineFormatsOutcome.Offline -> vm.message(outcome.message)
            is OnlineFormatsOutcome.AccessDenied -> vm.message(outcome.message)
            OnlineFormatsOutcome.AccessChanged -> vm.message("O acesso ao perfil mudou. Confira a busca novamente.")
        }
    }

    fun openSelection(entry: OnlineEntry, recording: OnlineRecording) {
        val access = currentAccess()
        if (access == null || access.isProtected) {
            vm.message("Downloads estão indisponíveis neste perfil.")
            return
        }
        runOnlineTask { loadSelection(entry, recording, access) }
    }

    suspend fun handleLinkOutcome(outcome: OnlineLinkOutcome, access: MusicSearchAccess) {
        when (outcome) {
            is OnlineLinkOutcome.DownloadPage -> {
                if (currentAccess() != access || access.isProtected) return
                vm.linkDraft = outcome.url.toString()
                vm.go("downloads")
            }
            is OnlineLinkOutcome.DirectAudio -> {
                val ok = outcome.confirmation.confirm(currentAccess()) { url ->
                    vm.linkDraft = url.toString()
                    vm.go("downloads")
                }
                if (!ok) vm.message("O acesso ao perfil mudou. Confira o link novamente.")
            }
            is OnlineLinkOutcome.RecordingFound -> loadSelection(outcome.entry, outcome.recording, access)
            is OnlineLinkOutcome.NotSingleTrack -> {
                linkNotice = LinkNotice(outcome.page.service, outcome.message, outcome.page,
                    showImport = outcome.kind == OnlineItemKind.PLAYLIST)
            }
            is OnlineLinkOutcome.ServiceNotEnabled -> linkNotice = outcome.page.reviewNotice()
            is OnlineLinkOutcome.Unavailable -> {
                linkNotice = LinkNotice(outcome.page.service, outcome.message, outcome.page, showImport = false)
            }
            is OnlineLinkOutcome.Offline -> vm.message(outcome.message)
            is OnlineLinkOutcome.AccessDenied -> vm.message(outcome.message)
            OnlineLinkOutcome.AccessChanged -> vm.message("O acesso ao perfil mudou. Confira o link novamente.")
            is OnlineLinkOutcome.Invalid -> vm.message(outcome.message)
        }
    }

    LaunchedEffect(profile, familyVersion, restricted) {
        onlineJob?.cancel()
        onlineJob = null
        onlineToken = null
        onlineBusy = false
        onlineOutcome = null
        externalReview?.cancel()
        externalReview = null
        pendingSelection = null
        selectedFormat = null
        resolvingFormat = false
        linkNotice = null
        if (restricted) {
            mode = 0
            onlineQuery = ""
            linkDialog = false
        }
    }

    val incoming = vm.sharedMusicPage
    LaunchedEffect(incoming) {
        if (incoming != null) {
            vm.sharedMusicPage = null
            val access = currentAccess()
            if (access != null && !access.isProtected) {
                runOnlineTask {
                    val outcome = catalog.inspectMusicPage(incoming, OnlineEntry.SHARED_LINK, access, ::currentAccess)
                    handleLinkOutcome(outcome, access)
                }
            }
        }
    }

    LaunchedEffect(active, profile, library, revision) {
        if (!active || library === vm.app.loadingLibrary) return@LaunchedEffect
        error = false
        pending = null
        try {
            lists = if (restricted) emptyList() else withContext(Dispatchers.IO) { ImportLibraryStore(vm.app).load(profile) }
            pending = withContext(Dispatchers.Default) { unresolved(lists, library) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true
            lists = emptyList()
            pending = emptyList()
        }
    }

    val results by produceState<DiscoveryResults?>(null, library, query, lists, pending) {
        value = null
        if (query.isNotEmpty()) delay(160)
        value = withContext(Dispatchers.Default) { discover(query, library, lists, pending.orEmpty()) }
    }
    val data = results
    val scroll = rememberLazyListState()
    LaunchedEffect(mode, tab, query) { scroll.scrollToItem(0) }

    Column(Modifier.fillMaxSize()) {
        Top("Integrações e busca", vm::back)
        if (!restricted) {
            PrimaryTabRow(selectedTabIndex = mode) {
                Tab(selected = mode == 0, onClick = { mode = 0 }, text = { Text("Biblioteca") })
                Tab(selected = mode == 1, onClick = { mode = 1 }, text = { Text("Online") })
            }
        }

        if (mode == 0 || restricted) {
            OutlinedTextField(
                query,
                { query = it.take(180) },
                singleLine = true,
                label = { Text("Música, artista, álbum ou lista") },
                leadingIcon = { Icon(I.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) Action(I.Close, "Limpar busca") { query = "" } },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            )
            LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val tabs = if (restricted) listOf("Músicas") else listOf("Músicas", "Listas", "Pendências")
                itemsIndexed(tabs) { i, title ->
                    val count = when (i) {
                        0 -> data?.songs?.size
                        1 -> data?.lists?.size
                        else -> data?.pending?.size
                    }
                    FilterChip(
                        tab == i,
                        { tab = i },
                        { Text(if (count == null || (i == 2 && pending == null)) title else "$title · $count") },
                    )
                }
            }
            if (data == null || pending == null || syncing || onlineBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(state = scroll, contentPadding = PaddingValues(bottom = LocalPlayerInset.current + 24.dp)) {
                if (!restricted) item {
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { Button({ vm.go("imports") }) { Text("Importar arquivo") } }
                        item { OutlinedButton({ linkText = ""; linkDialog = true }) { Text("Colar link") } }
                        item { OutlinedButton({ vm.go("downloads") }) { Text("Downloads") } }
                    }
                }
                if (!restricted && tab == 0) item {
                    if (query.isBlank()) ItemRow(I.Mic, "Reconhecer música", "Ouça um trecho e compare com faixas deste aparelho") {
                        vm.go("recognize")
                    }
                    ItemRow(I.OpenInNew, "Buscar em outros serviços", "Revise a busca antes de abrir o Spotify, YouTube Music e outros") {
                        vm.musicServices(query)
                    }
                    if (query.isBlank()) ItemRow(I.Album, "Dados e capas", "Revise título, artista, álbum e capa") {
                        vm.lookupMetadata()
                    }
                }
                if (error) item { Label("Não foi possível ler as listas deste perfil.", 14, muted, modifier = Modifier.padding(20.dp)) }
                if (tab == 2 || (data?.songs?.isEmpty() == true && tab == 0)) item {
                    ItemRow(
                        I.Sync,
                        if (syncing) "Atualizando fontes…" else "Atualizar biblioteca",
                        "Confira as pastas conectadas e procure as faixas que faltam.",
                    ) {
                        if (!syncing) scope.launch {
                            syncing = true
                            try {
                                vm.app.files.sync()
                                revision++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                vm.message("Confira as permissões das pastas e a conexão.")
                            } finally {
                                syncing = false
                            }
                        }
                    }
                    ItemRow(I.FolderOpen, "Gerenciar fontes", "Celular, Drive e outras pastas") { vm.go("storage") }
                }
                if (data == null) return@LazyColumn
                when (tab) {
                    0 -> {
                        if (data.songs.isEmpty()) item { DiscoveryHint("Nenhuma música disponível com esses critérios.") }
                        items(data.songs, key = { it.id }) { song ->
                            ItemRow(
                                if (song.offline) I.OfflinePin else I.Cloud,
                                song.title,
                                listOf(song.artist, song.album, if (song.offline) "Offline" else "Nuvem")
                                    .filter(String::isNotBlank)
                                    .joinToString(" · "),
                                tail = {
                                    if (!song.offline && song.cloud && vm.app.permits(song, true)) {
                                        Action(I.Download, "Baixar ${song.title}") { vm.trip(listOf(song)) }
                                    }
                                },
                            ) { vm.play(listOf(song), 0) }
                        }
                    }
                    1 -> {
                        if (data.lists.isEmpty()) item {
                            DiscoveryHint("Importe suas playlists do Spotify, YouTube Music, Música da Apple, M3U ou CSV. A busca usa os arquivos disponíveis neste perfil.")
                        }
                        items(data.lists, key = { it.id }) { list ->
                            ItemRow(I.LibraryMusic, list.name, "${list.entries.size} itens") { vm.go("imports|${list.id}") }
                        }
                    }
                    2 -> {
                        if (data.pending.isEmpty() && pending != null && !error) item {
                            DiscoveryHint("Nenhuma pendência nesta busca.")
                        }
                        items(data.pending, key = { it.key }) { row ->
                            ItemRow(
                                I.Search,
                                row.track.label,
                                "${row.playlist} · posição ${row.position + 1} · ${row.hint}",
                                tail = {
                                    row.track.servicePage()?.let { page ->
                                        Action(I.OpenInNew, "Abrir no ${page.service}") { linkNotice = page.reviewNotice() }
                                    }
                                },
                            ) { vm.go("imports|${row.key}") }
                        }
                    }
                }
            }
        } else {
            val validOnlineTerms = remember(onlineQuery) { musicSearchTerms(onlineQuery) != null }
            val invalidOnlineTerms = onlineQuery.isNotEmpty() && !validOnlineTerms
            val searchEnabled = catalog.canSearch(selectedService)
            val publicSearch = catalogOverride == null && selectedService != OnlineService.SPOTIFY &&
                !session.connected(selectedService)

            if (onlineBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            LazyColumn(
                state = scroll,
                contentPadding = PaddingValues(top = 12.dp, bottom = LocalPlayerInset.current + 24.dp),
            ) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = onlineQuery,
                            onValueChange = {
                                onlineJob?.cancel()
                                onlineOutcome = null
                                onlineQuery = it.take(MUSIC_SEARCH_LIMIT + 1)
                            },
                            singleLine = true,
                            label = { Text("Título ou artista") },
                            leadingIcon = { Icon(I.Search, null) },
                            trailingIcon = {
                                if (onlineQuery.isNotEmpty()) Action(I.Close, "Limpar busca online") {
                                    onlineJob?.cancel()
                                    onlineQuery = ""
                                    onlineOutcome = null
                                }
                            },
                            isError = invalidOnlineTerms,
                            supportingText = {
                                Text(
                                    when {
                                        onlineQuery.length > MUSIC_SEARCH_LIMIT -> "Use até $MUSIC_SEARCH_LIMIT caracteres."
                                        invalidOnlineTerms -> "Use apenas termos musicais. Remova links, arquivos, caminhos e dados privados."
                                        publicSearch -> "Pesquise no ${selectedService.label} sem login e baixe para a sua pasta."
                                        searchEnabled -> "Somente ${selectedService.label} recebe os termos desta pesquisa."
                                        else -> "Os termos só saem do aparelho se você revisar e confirmar a abertura no serviço."
                                    }
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Label("Serviço escolhido", 13, muted, FontWeight.SemiBold)
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OnlineService.entries.forEach { service ->
                                FilterChip(
                                    selected = selectedService == service,
                                    onClick = {
                                        if (selectedService != service) {
                                            onlineJob?.cancel()
                                            selectedService = service
                                            onlineOutcome = null
                                        }
                                    },
                                    label = { Text(service.label) },
                                )
                            }
                        }

                        if (searchEnabled) {
                            Button(
                                enabled = validOnlineTerms && !onlineBusy,
                                onClick = {
                                    val access = currentAccess()
                                    if (access == null || access.isProtected) {
                                        vm.message("A busca online está indisponível neste perfil.")
                                        return@Button
                                    }
                                    runOnlineTask {
                                        onlineOutcome = catalog.search(selectedService, onlineQuery, access, ::currentAccess)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(if (publicSearch) "Pesquisar sem login" else "Pesquisar no ${selectedService.label}") }
                        } else {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Label(
                                        "Busca externa no ${selectedService.label}",
                                        15,
                                        weight = FontWeight.SemiBold,
                                        lines = 2,
                                    )
                                    Label(
                                        "Pesquise no aplicativo ou site do serviço. O download direto deste catálogo ainda não está disponível.",
                                        13,
                                        muted,
                                        lines = 5,
                                    )
                                }
                            }
                        }
                        if (catalogOverride == null) {
                            CatalogLoginAction(selectedService, session, connect) {
                                onlineJob?.cancel()
                                onlineOutcome = null
                                linkNotice = null
                                session.forget(selectedService)
                            }
                        }
                        if (!searchEnabled || publicSearch) {
                            TextButton(
                                enabled = validOnlineTerms && !onlineBusy,
                                onClick = {
                                    externalReview = OnlineExternalReview.prepare(selectedService, onlineQuery, currentAccess())
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Revisar e abrir no ${selectedService.label}") }
                        }
                    }
                }

                when (val outcome = onlineOutcome) {
                    is OnlineSearchOutcome.Results -> {
                        item {
                            Label(
                                "Resultados em ${outcome.service.label} · ${outcome.items.size}",
                                13,
                                muted,
                                FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
                            )
                        }
                        items(outcome.items, key = { "${it.service.id}|${it.id}" }) { recording ->
                            val duration = if (recording.durationMs > 0L) millisText(recording.durationMs) else ""
                            val canDownload = catalog.canOfferDownload(recording)
                            val canReview = !canDownload &&
                                recording.pageUrl?.let(::musicPage)?.publicYouTubeVideo() != null
                            val details = buildList {
                                if (recording.artist.isNotBlank()) add(recording.artist)
                                if (duration.isNotBlank()) add(duration)
                                add(recording.service.label)
                                if (canReview) add("Baixar")
                                else if (!canDownload) {
                                    add(recording.unavailableReason.ifBlank { "Indisponível para download" })
                                }
                            }.joinToString(" · ")
                            ItemRow(
                                icon = I.MusicNote,
                                title = recording.title,
                                summary = details,
                                tail = {
                                    if (canDownload) {
                                        Action(I.Download, "Escolher formato de ${recording.title}") {
                                            openSelection(OnlineEntry.SEARCH, recording)
                                        }
                                    } else if (canReview) {
                                        Action(I.Download, "Baixar ${recording.title}") {
                                            recording.pageUrl?.let(::musicPage)?.let { vm.reviewVideo(it, recording.title, owner) }
                                        }
                                    }
                                },
                            ) {
                                openSelection(OnlineEntry.SEARCH, recording)
                            }
                        }
                    }
                    is OnlineSearchOutcome.Empty -> item {
                        DiscoveryHint("Nenhum resultado para \"${outcome.terms}\" no ${outcome.service.label}.")
                    }
                    is OnlineSearchOutcome.ServiceNotEnabled -> item { DiscoveryHint(outcome.message) }
                    is OnlineSearchOutcome.InvalidTerms -> item { DiscoveryHint(outcome.message) }
                    is OnlineSearchOutcome.Offline -> item { DiscoveryHint(outcome.message) }
                    is OnlineSearchOutcome.AccessDenied -> item { DiscoveryHint(outcome.message) }
                    OnlineSearchOutcome.AccessChanged -> item {
                        DiscoveryHint("O perfil ou as regras de acesso mudaram durante a busca.")
                    }
                    is OnlineSearchOutcome.Unavailable -> item { DiscoveryHint(outcome.message) }
                    null -> Unit
                }

                item {
                    HorizontalDivider(Modifier.padding(top = 14.dp, bottom = 6.dp))
                    Label(
                        "Arquivos próprios e fluxo externo",
                        13,
                        muted,
                        FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                    ItemRow(
                        I.Link,
                        "Colar link de áudio ou serviço",
                        "Encontre áudios para baixar em uma página, abra um arquivo ou confira um serviço musical",
                    ) {
                        linkText = ""
                        linkDialog = true
                    }
                    ItemRow(
                        I.Download,
                        "Central de Downloads",
                        "Importe por link HTTPS autorizado e acompanhe a fila",
                    ) { vm.go("downloads") }
                    ItemRow(
                        I.LibraryMusic,
                        "Importar arquivo ou playlist",
                        "Traga listas exportadas para encontrar suas faixas na biblioteca",
                    ) { vm.go("imports") }
                    ItemRow(
                        I.OpenInNew,
                        "Outros serviços musicais",
                        "Revise os termos antes de abrir Spotify, YouTube Music, Deezer e outros",
                    ) { vm.musicServices(onlineQuery) }
                }
            }
        }
    }

    if (linkDialog && !restricted) {
        val page = musicPage(linkText)
        val audio = sharedAudioLink(linkText)
        val downloadPage = sharedDownloadPage(linkText)
        val pageService = page?.let(OnlineService::fromMusicPage)
        val kind = page?.catalogLink()?.kind
        val canIdentify = pageService != null && catalog.canIdentifyLink(pageService)
        AlertDialog(
            // Keep the dialog width independent of the changing link text and its description.
            modifier = Modifier.padding(horizontal = 20.dp).widthIn(max = 460.dp).fillMaxWidth(),
            properties = DialogProperties(usePlatformDefaultWidth = false),
            onDismissRequest = { linkDialog = false; linkText = "" },
            title = { Text("Abrir link") },
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        linkText,
                        { linkText = it.take(4096) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Endereço HTTPS") },
                        maxLines = 3,
                    )
                    Text(
                        when {
                            kind == OnlineItemKind.ALBUM -> "Link de álbum. Para consultar uma música, cole o link da faixa."
                            page?.publicPlaylistId() != null -> "Escolha as faixas e baixe a playlist inteira."
                            kind == OnlineItemKind.PLAYLIST -> "Link de playlist. Você pode abrir a lista ou importar um arquivo exportado."
                            page?.publicYouTubeVideo() != null -> "Baixe o áudio ou o vídeo ou confira os links que o canal publicou."
                            page != null && canIdentify -> "Conferir gravação no ${page.service}."
                            page != null -> "Abrir no ${page.service}. O download integrado ainda não está habilitado para este serviço."
                            audio != null -> "Arquivo de áudio HTTPS. Confira a origem e o destino antes de baixar."
                            downloadPage != null -> "Procure áudios oferecidos para download em ${downloadPage.host}."
                            else -> "Use um link de serviço, página ou arquivo de áudio próprio ou autorizado."
                        }
                    )
                }
            },
            dismissButton = { TextButton({ linkDialog = false; linkText = "" }) { Text("Cancelar") } },
            confirmButton = {
                TextButton(
                    enabled = (page != null || audio != null || downloadPage != null) && !onlineBusy,
                    onClick = {
                        val submitted = linkText
                        val access = currentAccess()
                        linkDialog = false
                        linkText = ""
                        if (access == null || access.isProtected) {
                            vm.message("Links e downloads estão indisponíveis neste perfil.")
                            return@TextButton
                        }
                        runOnlineTask {
                            val outcome = catalog.inspectLink(submitted, OnlineEntry.PASTED_LINK, access, ::currentAccess)
                            handleLinkOutcome(outcome, access)
                        }
                    },
                ) { Text("Continuar") }
            },
        )
    }

    if (!restricted) externalReview?.let { pendingReview ->
        fun cancelReview() {
            pendingReview.cancel()
            externalReview = null
        }

        AlertDialog(
            onDismissRequest = ::cancelReview,
            title = { Text("Revisar busca") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Destino: ${pendingReview.service.label} (${pendingReview.service.host})")
                    Text("Termos enviados", style = MaterialTheme.typography.labelLarge)
                    Text(pendingReview.terms, style = MaterialTheme.typography.bodyLarge)
                    Text("O link abre no aplicativo ou navegador. O serviço pode registrar a busca.")
                }
            },
            dismissButton = { TextButton(onClick = ::cancelReview) { Text("Editar termos") } },
            confirmButton = {
                TextButton(onClick = {
                    externalReview = null
                    val confirmed = pendingReview.confirm(currentAccess(), ::openExternal)
                    if (!confirmed) vm.message("O acesso ao perfil mudou. Revise a busca novamente.")
                }) { Text("Abrir no serviço") }
            },
        )
    }

    if (!restricted) pendingSelection?.let { selection ->
        val chosen = selectedFormat
        val duration = if (selection.recording.durationMs > 0L) " · ${millisText(selection.recording.durationMs)}" else ""
        AlertDialog(
            onDismissRequest = {
                if (!resolvingFormat) {
                    pendingSelection = null
                    selectedFormat = null
                }
            },
            title = { Text("Baixar música") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Label(selection.recording.title, 16, weight = FontWeight.Bold, lines = 2)
                    Label(
                        "${selection.recording.artist}$duration",
                        13,
                        muted,
                        lines = 2,
                    )
                    Text("Origem: ${selection.recording.service.label} · ${selection.entry.label}")
                    Label("Formato disponível", 13, muted, FontWeight.SemiBold)
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        selection.formats.forEach { format ->
                            FilterChip(
                                selected = chosen?.sameVariant(format) == true,
                                onClick = { selectedFormat = format },
                                label = { Text(format.label) },
                            )
                        }
                    }
                    chosen?.estimatedBytes?.takeIf { it > 0L }?.let { bytes ->
                        Text("Tamanho estimado: ${Formatter.formatFileSize(context, bytes)}")
                    }
                    if (!selection.canExport) {
                        Text("O download autorizado ainda não foi liberado para ${selection.recording.service.label}.")
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !resolvingFormat, onClick = {
                    pendingSelection = null
                    selectedFormat = null
                }) { Text("Cancelar") }
            },
            confirmButton = {
                TextButton(
                    enabled = selection.canExport && chosen != null && !resolvingFormat,
                    onClick = {
                        val format = chosen ?: return@TextButton
                        val access = currentAccess()
                        if (access == null || access.isProtected) {
                            pendingSelection = null
                            selectedFormat = null
                            vm.message("Downloads estão indisponíveis neste perfil.")
                            return@TextButton
                        }
                        val token = Any()
                        onlineToken = token
                        resolvingFormat = true
                        onlineJob?.cancel()
                        onlineJob = scope.launch {
                            try {
                                when (
                                    val outcome = catalog.prepareConfirmation(
                                        selection.recording,
                                        format,
                                        selection.entry,
                                        access,
                                        ::currentAccess,
                                    )
                                ) {
                                    is OnlineResolutionOutcome.Ready -> {
                                        pendingSelection = null
                                        selectedFormat = null
                                        val ok = outcome.confirmation.confirm(currentAccess()) { url ->
                                            vm.linkDraft = url.toString()
                                            vm.catalogDraft = outcome.confirmation
                                            vm.go("downloads")
                                        }
                                        if (!ok) vm.message("O acesso ao perfil mudou. Confira a gravação novamente.")
                                    }
                                    is OnlineResolutionOutcome.ServiceNotEnabled -> {
                                        pendingSelection = null
                                        selectedFormat = null
                                        linkNotice = LinkNotice(outcome.service.label, outcome.message)
                                    }
                                    is OnlineResolutionOutcome.Unavailable -> {
                                        pendingSelection = null
                                        selectedFormat = null
                                        linkNotice = LinkNotice(outcome.service.label, outcome.message)
                                    }
                                    is OnlineResolutionOutcome.Offline -> vm.message(outcome.message)
                                    is OnlineResolutionOutcome.AccessDenied -> {
                                        pendingSelection = null
                                        selectedFormat = null
                                        vm.message(outcome.message)
                                    }
                                    OnlineResolutionOutcome.AccessChanged -> {
                                        pendingSelection = null
                                        selectedFormat = null
                                        vm.message("O acesso ao perfil mudou. Confira a gravação novamente.")
                                    }
                                }
                            } finally {
                                if (onlineToken === token) resolvingFormat = false
                            }
                        }
                    },
                ) { Text(if (resolvingFormat) "Verificando…" else "Continuar") }
            },
        )
    }

    if (!restricted) linkNotice?.let { notice ->
        val playlist = notice.page?.publicPlaylistId()
        if (playlist != null && active) {
            key(owner, playlist) {
                PlaylistLinkDialog(vm, owner, playlist, checkWeb, { linkNotice = null }) {
                    linkNotice = null
                    vm.openDownloadHistory()
                }
            }
            return@let
        }
        val video = notice.page?.publicYouTubeVideo()
        if (video != null && active) {
            YouTubeLinksDialog(
                video, notice.title, web,
                dismiss = { linkNotice = null },
                openVideo = { linkNotice = null; openExternal(video.url) },
                download = { found ->
                    if (currentAccess() == owner && linkNotice === notice) {
                        linkNotice = null
                        // A shared link only has the service name until its page is read.
                        vm.reviewVideo(video, found.ifBlank { notice.title.takeIf { it != notice.page?.service }.orEmpty() }, owner)
                    }
                },
                choose = { link ->
                    if (currentAccess() == owner && linkNotice === notice) {
                        linkNotice = null
                        vm.reviewChannelLink(link, owner)
                    }
                }
            )
            return@let
        }
        AlertDialog(
            onDismissRequest = { linkNotice = null },
            title = { Text(notice.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(notice.message)
                    val page = notice.page
                    if (notice.offerTitle && page != null) {
                        TextButton(enabled = !onlineBusy, onClick = {
                            val access = currentAccess() ?: return@TextButton
                            if (access.isProtected) return@TextButton
                            runOnlineTask {
                                val title = try {
                                    spotifyLinkTitle(page)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) { null }
                                if (currentAccess() != access || linkNotice !== notice) return@runOnlineTask
                                if (title != null) linkNotice = notice.copy(title = title, offerTitle = false)
                                else vm.message("Não foi possível consultar o título no Spotify.")
                            }
                        }) { Text(if (onlineBusy) "Consultando…" else "Consultar título no Spotify") }
                    }
                }
            },
            dismissButton = {
                if (notice.showImport) {
                    TextButton({
                        linkNotice = null
                        vm.go("imports")
                    }) { Text("Importar arquivo") }
                } else if (notice.page != null) {
                    TextButton({ linkNotice = null }) { Text("Fechar") }
                }
            },
            confirmButton = {
                val page = notice.page
                if (page != null) {
                    TextButton({
                        linkNotice = null
                        openExternal(page.url)
                    }) { Text("Abrir no serviço") }
                } else {
                    TextButton({ linkNotice = null }) { Text("Entendi") }
                }
            },
        )
    }

}

@Composable
private fun DiscoveryHint(text: String) {
    Label(text, 14, muted, modifier = Modifier.padding(20.dp), lines = 5)
}
