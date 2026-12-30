package app.ouvira

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.access.AccessStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private data class CopyReview(
    val selection: StorageSelection,
    val estimate: StorageEstimate,
    val target: String,
    val destinationLabel: String,
    val songs: List<Song>
) {
    fun stillMatches(snapshot: StorageSnapshot, reserve: Long): Boolean {
        if (target != snapshot.destination.uri || estimate.selected != snapshot.estimate(selection, reserve).selected)
            return false
        return songs.all { song ->
            val latest = snapshot.songs[song.id]
            latest != null && latest.revision == song.revision && latest.source == song.source && latest.remote == song.remote
        }
    }
}

@Composable
fun StorageScreen(vm: LibraryModel, onBack: () -> Unit) {
    val app = vm.app
    val profile = remember(vm) { app.profiles.active }
    val preferences = remember(profile) { StoragePreferences(app, profile) }
    val actions = LocalActions.current
    val settings by profile.options.collectAsStateWithLifecycle()
    val sources by vm.sources.collectAsStateWithLifecycle()
    val library by vm.library.collectAsStateWithLifecycle()
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val rules by AccessStore.get(app).state.collectAsStateWithLifecycle()
    val scan by profile.files.status.collectAsStateWithLifecycle()
    val queue = vm.queue
    val current = vm.index
    var refresh by remember { mutableIntStateOf(0) }
    var reserve by remember(profile) { mutableLongStateOf(preferences.reserve()) }
    var selection by rememberSaveable(profile.id) { mutableStateOf(StorageSelection.BOTH) }
    var snapshot by remember(profile) { mutableStateOf<StorageSnapshot?>(null) }
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var confirming by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<CopyReview?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(profile, sources, library, jobs, rules, settings, queue, current, refresh) {
        loading = true
        failed = false
        try {
            snapshot = app.storageSnapshot(profile, queue, current, sources)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            snapshot = null
            failed = true
        } finally {
            loading = false
        }
    }
    val destinationPicker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) vm.task {
            val local = withContext(Dispatchers.IO) { app.acceptStorageDestination(uri) }
            if (!local) {
                vm.message("Escolha uma pasta gravável no aparelho ou em uma unidade local.")
            } else if (app.profiles.active === profile) {
                app.change { it.copy(target = uri.toString()) }.join()
                refresh++
            }
        }
    }
    fun chooseDestination() {
        try {
            destinationPicker.launch(settings.target.takeIf { it.isNotBlank() }?.let(Uri::parse))
        } catch (_: ActivityNotFoundException) {
            vm.message("Este aparelho não tem um seletor de pastas compatível.")
        }
    }
    fun confirm(plan: CopyReview) {
        if (confirming) return
        confirming = true
        vm.task {
            try {
                val latest = app.storageSnapshot(profile, vm.queue, vm.index, vm.dao.sources().first())
                if (app.profiles.active === profile && app.options.value.target == plan.target &&
                    plan.stillMatches(latest, preferences.reserve())) {
                    vm.trip(plan.songs)
                } else {
                    vm.message("A seleção, o acesso ou o espaço mudou. Revise as cópias novamente.")
                }
                snapshot = latest
            } finally {
                review = null
                confirming = false
                refresh++
            }
        }
    }

    StorageLayout(
        onBack = onBack,
        sources = { folderFocus ->
            StorageSourcesSection(
                sources = snapshot?.sources.orEmpty(),
                loading = loading && snapshot == null,
                failed = failed,
                onRetry = { refresh++ },
                linkedDrive = settings.driveAccount.isNotBlank(),
                scanning = scan,
                modifier = folderFocus,
                onFolder = actions.tree,
                onFiles = actions.docs,
                onMusicAccess = actions.music,
                onConnectDrive = actions.connect,
                onBrowseDrive = { vm.browse() },
                onRefresh = { source -> vm.task {
                    if (app.profiles.active === profile) {
                        try {
                            profile.files.sync(source)
                            vm.message("Pasta atualizada.")
                        } finally {
                            refresh++
                        }
                    }
                } }
            )
        },
        offline = {
            StorageOfflineSection(
                snapshot = snapshot,
                failed = failed,
                loading = loading || confirming,
                selection = selection,
                reserve = reserve,
                onSelection = { selection = it },
                onReserve = { bytes ->
                    preferences.reserve(bytes)
                    reserve = bytes
                },
                onChooseDestination = ::chooseDestination,
                onRefresh = { refresh++ },
                onReview = {
                    snapshot?.let { data ->
                        val estimate = data.estimate(selection, reserve)
                        val songs = estimate.selected.mapNotNull { data.songs[it.id] }
                        if (songs.isNotEmpty() && songs.size == estimate.selected.size) {
                            review = CopyReview(selection, estimate, data.destination.uri, data.destination.label, songs)
                        }
                    }
                }
            )
        }
    )
    review?.let { plan ->
        StorageReviewDialog(
            destination = plan.destinationLabel,
            estimate = plan.estimate,
            songs = plan.songs,
            confirming = confirming,
            onDismiss = { if (!confirming) review = null },
            onConfirm = { confirm(plan) }
        )
    }
}

@Composable
internal fun StorageLayout(
    onBack: () -> Unit,
    sources: @Composable (Modifier) -> Unit,
    offline: @Composable () -> Unit
) {
    val tv = isTelevision()
    val initialFocus = remember { FocusRequester() }
    var showOffline by rememberSaveable { mutableStateOf(false) }
    val sourceScroll = rememberScrollState()
    val offlineScroll = rememberScrollState()
    val tabState = rememberSaveableStateHolder()
    Column(Modifier.fillMaxSize().padding(bottom = LocalPlayerInset.current)) {
        Top("Armazenamento", onBack)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (tv) 28.dp else 16.dp)) {
            val wide = maxWidth >= 620.dp
            val folderFocus = if (tv) Modifier.focusRequester(initialFocus) else Modifier
            val pane = Modifier.fillMaxHeight()
            if (wide) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    Column(pane.weight(1f).verticalScroll(sourceScroll)) {
                        tabState.SaveableStateProvider("sources") { sources(folderFocus) }
                    }
                    Column(pane.weight(1f).verticalScroll(offlineScroll)) {
                        tabState.SaveableStateProvider("offline") { offline() }
                    }
                }
            } else {
                Column {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).selectableGroup()
                        .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(18.dp))
                        .padding(4.dp)) {
                        listOf("Fontes", "Ouvir offline").forEachIndexed { index, title ->
                            val selected = showOffline == (index == 1)
                            Row(
                                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                                    .then(if (selected) Modifier.background(lilac) else Modifier)
                                    .selectable(selected, role = Role.Tab, onClick = { showOffline = index == 1 })
                                    .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                            ) {
                                val color = if (selected) MaterialTheme.colorScheme.onPrimary else muted
                                Icon(if (index == 0) I.Folder else I.OfflinePin, null, Modifier.size(19.dp), color)
                                Label(title, 14, color, FontWeight.Bold, lines = 3)
                            }
                        }
                    }
                    if (showOffline) Column(pane.verticalScroll(offlineScroll)) {
                        tabState.SaveableStateProvider("offline") { offline() }
                    } else Column(pane.verticalScroll(sourceScroll)) {
                        tabState.SaveableStateProvider("sources") { sources(folderFocus) }
                    }
                }
            }
            LaunchedEffect(tv, wide) {
                if (tv && (wide || !showOffline)) initialFocus.requestFocus()
            }
        }
    }
}
