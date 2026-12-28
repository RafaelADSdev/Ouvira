package app.ouvira

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
    val tv = isTelevision()
    val initialFocus = remember { FocusRequester() }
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

    Column(Modifier.fillMaxSize()) {
        Top("Armazenamento híbrido", onBack)
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (tv) 28.dp else 20.dp)
                .padding(bottom = LocalPlayerInset.current + 20.dp)
        ) {
            val wide = maxWidth >= 620.dp
            val sourceContent: @Composable () -> Unit = {
                StorageSourcesSection(
                    sources = snapshot?.sources.orEmpty(),
                    linkedDrive = settings.driveAccount.isNotBlank(),
                    scanning = scan,
                    folderFocus = if (tv) Modifier.focusRequester(initialFocus) else Modifier,
                    onFolder = actions.tree,
                    onFiles = actions.docs,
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
            }
            val copyContent: @Composable () -> Unit = {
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
            if (wide) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    Column(Modifier.weight(1f)) { sourceContent() }
                    Column(Modifier.weight(1f)) { copyContent() }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    sourceContent()
                    copyContent()
                }
            }
        }
    }
    LaunchedEffect(tv) { if (tv) initialFocus.requestFocus() }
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
