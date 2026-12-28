package app.ouvira

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalTime

private enum class DjSection(val label: String) {
    MOMENT(DjMode.MOMENT.label),
    REDISCOVERY(DjMode.REDISCOVERY.label),
    RADIO(DjMode.RADIO.label),
    SHUFFLE(DjMode.SHUFFLE.label),
    LYRICS("Letras")
}

/**
 * Tela principal da experiência DJ do Ouvira, usando o tema atual do app.
 * Totalmente local: não consulta serviços externos, não baixa músicas e respeita o perfil ativo.
 */
@Composable
fun DjScreen(
    vm: LibraryModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember(context) { DjStore(context) }
    val profilePrefs = remember(context) {
        context.getSharedPreferences(PROFILES_PREFS_NAME, Context.MODE_PRIVATE)
    }

    var profileId by remember { mutableStateOf(activeProfileId(context)) }
    val profileName=remember(profileId){ vm.app.profiles.list()[profileId] ?: "Principal" }
    var offlineOnly by remember(profileId) { mutableStateOf(store.offlineOnly(profileId)) }
    var recentIds by remember(profileId) { mutableStateOf(store.shuffleMemory(profileId)) }
    var savedOffsets by remember(profileId) { mutableStateOf(store.lyricOffsets(profileId)) }

    var section by rememberSaveable { mutableStateOf(DjSection.MOMENT) }
    var seedType by rememberSaveable { mutableIntStateOf(0) } // 0 = Artistas, 1 = Álbuns
    var selectedSeedKey by rememberSaveable { mutableStateOf("") }
    var refreshSeed by rememberSaveable { mutableLongStateOf(1L) }
    var resumeTick by remember { mutableLongStateOf(0L) }

    // Sincroniza troca de perfil e alterações feitas em Sheets.kt em tempo real.
    DisposableEffect(profilePrefs, store, lifecycleOwner) {
        val profileListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == PROFILES_ACTIVE_KEY) {
                profileId = activeProfileId(context)
            }
        }
        val djListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            val currentProfile = activeProfileId(context)
            profileId = currentProfile
            offlineOnly = store.offlineOnly(currentProfile)
            recentIds = store.shuffleMemory(currentProfile)
            savedOffsets = store.lyricOffsets(currentProfile)
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val currentProfile = activeProfileId(context)
                profileId = currentProfile
                offlineOnly = store.offlineOnly(currentProfile)
                recentIds = store.shuffleMemory(currentProfile)
                savedOffsets = store.lyricOffsets(currentProfile)
                resumeTick += 1L
            }
        }
        profilePrefs.registerOnSharedPreferenceChangeListener(profileListener)
        store.registerListener(djListener)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            profilePrefs.unregisterOnSharedPreferenceChangeListener(profileListener)
            store.unregisterListener(djListener)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val library by vm.library.collectAsStateWithLifecycle()
    val profile = remember(vm) { vm.app.profiles.active }
    val preferences = remember(profile) { DjPreferences(vm.app,profile) }
    val taste = rememberTaste(preferences,profile,library)
    val listening by remember(vm,taste.history) {
        if (taste.history) vm.dao.listening() else kotlinx.coroutines.flow.flowOf(emptyList<Listening>())
    }.collectAsStateWithLifecycle(emptyList())
    val online = remember(vm.app, refreshSeed, offlineOnly, section, resumeTick) { vm.app.online() }
    val effectiveOffline = offlineOnly || !online

    val songs = remember(library,taste) { taste.candidates(library.songs) }
    val seeds = remember(songs, effectiveOffline) {
        DjEngine.radioSeeds(songs, offlineOnly = effectiveOffline)
    }
    val artistSeeds = remember(seeds) { seeds.filterIsInstance<RadioSeed.Artist>() }
    val albumSeeds = remember(seeds) { seeds.filterIsInstance<RadioSeed.Album>() }
    val activeSeeds = if (seedType == 0) artistSeeds else albumSeeds
    val activeSeed = remember(activeSeeds, selectedSeedKey) {
        activeSeeds.firstOrNull { seedKey(it) == selectedSeedKey } ?: activeSeeds.firstOrNull()
    }

    val now = remember(refreshSeed, section, profileId) { System.currentTimeMillis() }
    val hour = remember(refreshSeed, section, profileId) { LocalTime.now().hour }
    val ctx = remember(profileId, now, hour, effectiveOffline, recentIds, refreshSeed, taste) {
        DjContext(
            profileId = profileId,
            nowMillis = now,
            hour = hour,
            offlineOnly = effectiveOffline,
            recentIds = if(taste.history) recentIds else emptyList(),
            useHistory = taste.history,
            boostedIds = taste.boosted,
            excludedIds = taste.hidden,
            maxItems = 25,
            randomSeed = refreshSeed
        )
    }

    val selection = remember(section, songs, listening, ctx, activeSeed) {
        when (section) {
            DjSection.MOMENT -> DjEngine.momentMix(songs, listening, ctx)
            DjSection.REDISCOVERY -> DjEngine.rediscoveries(songs, ctx)
            DjSection.RADIO -> activeSeed?.let { DjEngine.radio(songs, it, ctx) }
            DjSection.SHUFFLE -> DjEngine.smartShuffle(songs, ctx)
            DjSection.LYRICS -> null
        }
    }

    fun playSelection(target: DjSelection, startIndex: Int) {
        if (target.songs.isEmpty()) return
        val start = startIndex.coerceIn(0, target.songs.lastIndex)
        vm.playDj(target.picks,start,effectiveOffline,if(target.mode==DjMode.SHUFFLE)5 else 1)
    }

    fun toggleOfflineFilter() {
        val next = !offlineOnly
        offlineOnly = next
        store.setOfflineOnly(profileId, next)
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(end=4.dp),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.weight(1f)){ Top("DJ Ouvira",onBack) }
            Action(I.Radio,"Rádio da faixa",lilac){vm.openRadio()}
            Action(I.PlaylistAdd,"Playlists por regras"){vm.go("smartlists")}
            Action(I.Tune,"Ajustar DJ"){vm.go("djPreferences")}
        }

        // Barra de perfil e filtro offline
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(I.Person, null, tint = lilac, modifier = Modifier.size(15.dp))
                    Label("Perfil: $profileName", 12, ink, FontWeight.SemiBold, Modifier.widthIn(max=110.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            FilterChip(
                selected = offlineOnly,
                onClick = ::toggleOfflineFilter,
                label = { Text("Só offline") },
                leadingIcon = {
                    Icon(
                        if (offlineOnly) I.CloudOff else I.OfflinePin,
                        null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            )
        }

        if (!online) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(I.WifiOff, null, tint = lilac, modifier = Modifier.size(18.dp))
                    Label(
                        "Sem internet. Exibindo apenas faixas disponíveis offline.",
                        12,
                        muted,
                        lines = 2
                    )
                }
            }
        }

        // Navegação entre experiências
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(DjSection.entries) { item ->
                val active = section == item
                FilterChip(
                    selected = active,
                    onClick = { section = item },
                    label = { Text(item.label) },
                    modifier = Modifier.semantics { selected = active }
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 6.dp,
                bottom = 24.dp + LocalPlayerInset.current
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (section == DjSection.RADIO) {
                item { TextButton(onClick={vm.openRadio()}) { Text("Criar rádio a partir de uma faixa") } }
                item {
                    RadioControls(
                        seedType = seedType,
                        onSeedTypeChange = {
                            seedType = it
                            selectedSeedKey = ""
                        },
                        seeds = activeSeeds,
                        selectedSeed = activeSeed,
                        onSelectSeed = { selectedSeedKey = seedKey(it) }
                    )
                }
            }

            if (section == DjSection.LYRICS) {
                lyricsSection(
                    songs = library.songs,
                    currentId = vm.current,
                    profileId = profileName,
                    savedOffsets = savedOffsets,
                    onUpdateOffset = { songId, target ->
                        store.setLyricOffset(songId, target, profileId)
                        savedOffsets = store.lyricOffsets(profileId)
                    }
                )
            } else if (selection != null && selection.picks.isNotEmpty()) {
                item {
                    HeroSelectionCard(
                        selection = selection,
                        memoryCount = ctx.recentIds.size,
                        onPlay = { playSelection(selection, 0) },
                        onRemix = { refreshSeed += 1L },
                        onClearMemory = if (selection.mode == DjMode.SHUFFLE && ctx.recentIds.isNotEmpty()) {
                            {
                                store.clearShuffleMemory(profileId)
                                recentIds = emptyList()
                                refreshSeed += 1L
                                vm.message("Memória do aleatório limpa.")
                            }
                        } else null
                    )
                }

                itemsIndexed(
                    items = selection.picks,
                    key = { _, pick -> "${section.name}:${pick.song.id}" }
                ) { index, pick ->
                    DjPickRow(
                        pick = pick,
                        selected = vm.isCurrent(pick.song.id),
                        playing = vm.playing,
                        onPlay = { playSelection(selection, index) },
                        feedback = { DjFeedback(pick.song,preferences,taste,library) },
                        onMore = { vm.panel = Panel("song", pick.song.id) }
                    )
                }
            } else {
                item {
                    DjEmptyState(
                        section = section,
                        offlineOnly = effectiveOffline,
                        canDisableOffline = offlineOnly && online,
                        onDisableOffline = ::toggleOfflineFilter
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroSelectionCard(
    selection: DjSelection,
    memoryCount: Int,
    onPlay: () -> Unit,
    onRemix: () -> Unit,
    onClearMemory: (() -> Unit)?
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(tray),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(modeIcon(selection.mode), null, tint = lilac, modifier = Modifier.size(22.dp))
                }
                Column(Modifier.weight(1f)) {
                    Label(selection.title, 20, ink, FontWeight.ExtraBold, lines = 2)
                    Label(selection.subtitle, 13, muted, lines = 2)
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Label(numberSongs(selection.picks.size), 12, lilac, FontWeight.Bold)
                if (selection.mode == DjMode.SHUFFLE && memoryCount > 0) {
                    Label("· $memoryCount na memória", 12, muted)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onPlay,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp)
                ) {
                    Icon(I.PlayArrow, null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Tocar agora")
                }
                OutlinedButton(
                    onClick = onRemix,
                    modifier = Modifier.heightIn(min = 46.dp)
                ) {
                    Icon(I.Refresh, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Nova")
                }
            }

            if (onClearMemory != null) {
                TextButton(
                    onClick = onClearMemory,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Icon(I.History, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Limpar memória")
                }
            }
        }
    }
}

@Composable
private fun RadioControls(
    seedType: Int,
    onSeedTypeChange: (Int) -> Unit,
    seeds: List<RadioSeed>,
    selectedSeed: RadioSeed?,
    onSelectSeed: (RadioSeed) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = seedType == 0,
                onClick = { onSeedTypeChange(0) },
                label = { Text("Artistas") }
            )
            FilterChip(
                selected = seedType == 1,
                onClick = { onSeedTypeChange(1) },
                label = { Text("Álbuns") }
            )
        }
        if (seeds.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(seeds.take(20), key = { seedKey(it) }) { seed ->
                    val chosen = selectedSeed != null && seedKey(selectedSeed) == seedKey(seed)
                    FilterChip(
                        selected = chosen,
                        onClick = { onSelectSeed(seed) },
                        label = { Text(seed.label, maxLines = 1) }
                    )
                }
            }
        }
    }
}

@Composable
internal fun DjPickRow(
    pick: DjPick,
    selected: Boolean,
    playing: Boolean,
    onPlay: () -> Unit,
    feedback: @Composable () -> Unit,
    onMore: () -> Unit
) {
    val song = pick.song
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onPlay),
        color = if (selected) tray else MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, top = 10.dp, bottom = 10.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Cover(song, Modifier.size(52.dp), rounded = 12)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Label(song.title, 15, if (selected) lilac else ink, FontWeight.Bold)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val (icon, desc) = when {
                        !song.cloud -> I.PhoneAndroid to "Celular"
                        song.offline -> I.DownloadDone to "Baixada"
                        else -> I.CloudQueue to "Drive"
                    }
                    Icon(
                        icon,
                        desc,
                        tint = if (song.cloud && song.offline) lilac else muted,
                        modifier = Modifier.size(13.dp)
                    )
                    Label(song.artist, 12, muted)
                }
                Label(pick.reason, 12, lilac, FontWeight.Medium, lines = 2)
            }
            if (selected && playing) Bars()
            feedback()
            Action(I.MoreVert, "Opções de ${song.title}", muted, 20, onMore)
        }
    }
}

private fun LazyListScope.lyricsSection(
    songs: List<Song>,
    currentId: String,
    profileId: String,
    savedOffsets: Map<String, Long>,
    onUpdateOffset: (String, Long) -> Unit
) {
    val withLyricsOrOffset = songs.filter {
        it.id == currentId || it.lyrics.isNotBlank() || savedOffsets.containsKey(it.id)
    }.sortedWith(
        compareByDescending<Song> { it.id == currentId }
            .thenByDescending { savedOffsets.containsKey(it.id) }
            .thenByDescending { it.lyrics.isNotBlank() }
            .thenBy { it.title.folded() }
    )

    item {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Label("Ajuste de letras", 19, ink, FontWeight.ExtraBold)
                Label(
                    "Os ajustes ficam salvos por faixa no perfil \"$profileId\". " +
                        "Valores positivos adiantam a letra; negativos atrasam.",
                    13,
                    muted,
                    lines = 4
                )
            }
        }
    }

    if (withLyricsOrOffset.isEmpty()) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(I.Lyrics, null, tint = lilac, modifier = Modifier.size(38.dp))
                Label(
                    "Nenhuma faixa com letra ou ajuste salvo neste perfil. " +
                        "Vincule um arquivo .lrc no player para sincronizar.",
                    14,
                    muted,
                    lines = 4,
                    align = TextAlign.Center
                )
            }
        }
        return
    }

    items(withLyricsOrOffset, key = { "lyric:${it.id}" }) { song ->
        val offset = savedOffsets[song.id] ?: 0L
        LyricOffsetCard(
            song = song,
            isCurrent = song.id == currentId,
            offsetMs = offset,
            onStep = { delta -> onUpdateOffset(song.id, offset + delta) },
            onReset = { onUpdateOffset(song.id, 0L) }
        )
    }
}

@Composable
private fun LyricOffsetCard(
    song: Song,
    isCurrent: Boolean,
    offsetMs: Long,
    onStep: (Long) -> Unit,
    onReset: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = if (isCurrent) tray else MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Cover(song, Modifier.size(44.dp), rounded = 10)
                Column(Modifier.weight(1f)) {
                    Label(song.title, 15, ink, FontWeight.Bold)
                    Label(
                        buildString {
                            append(song.artist)
                            if (song.lyrics.isBlank()) append(" · sem LRC")
                        },
                        12,
                        muted
                    )
                }
                TextButton(
                    onClick = onReset,
                    enabled = offsetMs != 0L,
                    modifier = Modifier.semantics {
                        contentDescription = "Zerar offset de ${song.title}"
                    }
                ) {
                    Text("Zerar")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onStep(-LYRICS_OFFSET_STEP_MS) },
                    enabled = offsetMs > LYRICS_OFFSET_MIN_MS,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Atrasar letra de ${song.title}" }
                ) {
                    Text("−0,25 s", maxLines = 1)
                }
                Column(
                    modifier = Modifier
                        .width(92.dp)
                        .semantics { contentDescription = "Offset de ${song.title}" },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Label(
                        formatLyricOffset(offsetMs),
                        15,
                        if (offsetMs == 0L) muted else lilac,
                        FontWeight.ExtraBold,
                        align = TextAlign.Center
                    )
                    Label(
                        when {
                            offsetMs > 0L -> "adiantada"
                            offsetMs < 0L -> "atrasada"
                            else -> "original"
                        },
                        11,
                        muted,
                        align = TextAlign.Center
                    )
                }
                OutlinedButton(
                    onClick = { onStep(LYRICS_OFFSET_STEP_MS) },
                    enabled = offsetMs < LYRICS_OFFSET_MAX_MS,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Adiantar letra de ${song.title}" }
                ) {
                    Text("+0,25 s", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun DjEmptyState(
    section: DjSection,
    offlineOnly: Boolean,
    canDisableOffline: Boolean,
    onDisableOffline: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            if (offlineOnly) I.CloudOff else I.AutoAwesome,
            null,
            tint = lilac,
            modifier = Modifier.size(42.dp)
        )
        Label(
            when {
                offlineOnly -> "Nenhuma música offline encontrada para ${section.label.lowercase()}."
                section == DjSection.RADIO -> "Adicione músicas com artista ou álbum para montar uma rádio."
                else -> "Sua biblioteca ainda está vazia. Adicione músicas para o DJ montar sugestões."
            },
            15,
            muted,
            lines = 4,
            align = TextAlign.Center
        )
        if (canDisableOffline) {
            TextButton(onClick = onDisableOffline) {
                Text("Mostrar também músicas da nuvem")
            }
        }
    }
}

private fun modeIcon(mode: DjMode) = when (mode) {
    DjMode.MOMENT -> I.AutoAwesome
    DjMode.REDISCOVERY -> I.History
    DjMode.RADIO -> I.Radio
    DjMode.SHUFFLE -> I.Shuffle
}

private fun seedKey(seed: RadioSeed): String = when (seed) {
    is RadioSeed.Artist -> "a:${seed.name}"
    is RadioSeed.Album -> "b:${seed.artist}:${seed.title}"
}
