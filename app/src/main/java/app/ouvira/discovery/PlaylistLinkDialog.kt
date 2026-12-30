package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.*
import java.io.File
import java.net.URI

@Composable
internal fun PlaylistLinkDialog(
    vm: LibraryModel, access: MusicSearchAccess, id: String, checkWeb: () -> Unit,
    dismiss: () -> Unit, loadOnOpen: Boolean = false, open: () -> Unit
) {
    val app = vm.app
    val owner = remember { app.profiles.active }
    val options by owner.options.collectAsStateWithLifecycle()
    val chooseFolder = LocalActions.current.personalTarget
    val askNotifications = rememberNotificationAsk()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<PlaylistPreview?>(null) }
    val rates by produceState<List<Int>?>(null) { value = withContext(Dispatchers.Default) { availableMp3Rates() } }
    fun checkProfile() {
        if (app.profiles.active !== owner || app.downloadAccess() != access || access.isProtected)
            throw CatalogIssue("O perfil mudou. Abra o link novamente.")
    }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                checkProfile()
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (e) {
                    is CatalogIssue -> e.explanation
                    is ImportFileError -> e.message
                    is SecurityException -> "Confira o perfil e escolha novamente a pasta."
                    else -> if (preview == null) "Confira se a playlist é pública e tente novamente."
                        else "Não foi possível iniciar os downloads. Confira a pasta e tente novamente."
                }
            } finally { busy = false }
        }
    }
    fun read() = run {
        val source = withTimeoutOrNull(90_000) { readPublicPlaylist(id, checkWeb) }
            ?: throw CatalogIssue("A consulta demorou. Tente novamente.")
        checkProfile()
        preview = withContext(Dispatchers.IO) {
            playlistPreview(source, app.personalIndex(), owner.db.dao().completedPersonalFiles())
        }
    }
    fun download(chosen: PlaylistPreview, bitrate: Int) = run {
        if (chosen.downloads > 0) askNotifications()
        val queued = app.enqueuePlaylist(owner.id, chosen.list, chosen.matches, options.personalTarget, bitrate)
        // The cover is optional, so it never holds the queue.
        app.scope.launch(Dispatchers.IO) { app.savePlaylistCover(queued.name, chosen.cover, access) }
        vm.message(if (queued.added > 0) "Baixando ${queued.added} músicas. Elas entram na playlist ${queued.name}."
            else "Playlist ${queued.name} salva.")
        open()
    }
    LaunchedEffect(id, access, loadOnOpen) { if (loadOnOpen && preview == null) read() }
    val result = preview
    if (result != null) {
        PlaylistPicker(result, options.personalTarget, options.personalBitrate, rates, busy, error, dismiss, chooseFolder, ::download)
        return
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Baixar playlist") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("O Ouvira lê a lista pública no YouTube e você escolhe as faixas. Baixe apenas conteúdo próprio ou autorizado.")
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(::read, enabled = !busy) { Text("Ver faixas") } },
        dismissButton = { TextButton(dismiss) { Text("Cancelar") } }
    )
}

private val Ouvira.playlistImages get() = File(cacheDir, "playlist-images")

internal fun Ouvira.mixImage(profile: String, name: String) =
    File(playlistImages, "${shortId(profile)}/mix-${shortId(name)}.jpg")

private suspend fun Ouvira.savePlaylistCover(name: String, cover: URI?, access: MusicSearchAccess) {
    val image = mixImage(access.profile, name)
    image.parentFile?.mkdirs()
    if (cover != null) cacheListImage(image, cover, access)
}

private suspend fun Ouvira.cacheListImage(file: File, url: URI, access: MusicSearchAccess) {
    if (file.exists() || access.isProtected || downloadAccess() != access || !online()) return
    val wifi = readOptionsFor(access.profile).wifi
    val temp = try {
        File.createTempFile("list-", ".jpg", file.parentFile)
    } catch (_: java.io.IOException) { return }
    try {
        if (fetchCover(listOf(url), temp, {
            if (downloadAccess() != access) throw SecurityException()
            checkDownloadNetwork(wifi)
        })) temp.renameTo(file)
    } finally { temp.delete() }
}

@Composable
internal fun PlaylistImage(track: ImportTrack, song: Song?, modifier: Modifier) {
    val app = LocalContext.current.applicationContext as? Ouvira ?: return
    val image by produceState<File?>(null, track.reference) {
        value = withContext(Dispatchers.IO) {
            val id = track.reference.removePrefix("YouTube ")
            if (!id.matches(Regex("[a-zA-Z0-9_-]{11}"))) return@withContext null
            val access = app.downloadAccess()
            val file = File(app.playlistImages, "${shortId(access.profile)}/$id.jpg")
            file.parentFile?.mkdirs()
            app.cacheListImage(file, URI("https://i.ytimg.com/vi/$id/hqdefault.jpg"), access)
            file.takeIf { it.isFile }
        }
    }
    if (image != null) AsyncImage(image, null, modifier.clip(MaterialTheme.shapes.medium), contentScale = ContentScale.Crop)
    else if (song != null) Cover(song, modifier)
}
