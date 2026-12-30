package app.ouvira

import androidx.core.net.toUri
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// Stored in the owning profile's Room database, never in a Drive transfer or cloud backup.
@Entity(tableName = "personal_downloads", indices = [Index("sourceKey"), Index("created")])
data class PersonalDownload(
    @PrimaryKey val id: String,
    val sourceKey: String,
    val address: String,
    val title: String,
    val target: String,
    val bitrate: Int,
    val service: String = "",
    val recordingId: String = "",
    val created: Long = System.currentTimeMillis(),
    val state: String = "queued",
    val progress: Int = -1,
    val error: String = "",
    val attempts: Int = 0,
    val generation: Int = 0,
    val fileName: String = "",
    val mime: String = "",
    val bytes: Long = 0,
    val checksum: Long = -1,
    val local: String = ""
)

internal enum class PersonalStep { NEXT, EMPTY, RETRY_SOON, RETRY }

/** Video qualities share the format column with MP3 rates, as negative heights. */
internal val VIDEO_FORMATS = listOf(-360, -480, -720, -1080)
internal val PersonalDownload.isVideo get() = bitrate < 0

internal val PersonalDownload.pending get() = state in setOf("queued","running","converting","checking","waiting")

internal fun PersonalDownload.command(command: TransferCommand): PersonalDownload? {
    val next = when (command) {
        TransferCommand.PAUSE -> if (pending) "paused" else return null
        TransferCommand.RESUME -> if (state == "paused") "queued" else return null
        TransferCommand.RETRY -> if (state == "failed") "queued" else return null
        TransferCommand.CANCEL -> if (state != "done" && state != "canceled") "canceled" else return null
    }
    return copy(state = next, generation = generation + 1, error = "", attempts = 0)
}

internal fun personalRequest(
    url: URI, target: String, bitrate: Int, catalog: OnlineDownloadConfirmation? = null,
    reviewed: ReviewedAudio? = null
): PersonalDownload {
    val direct = audioLink(url.toString()) != null
    if (reviewed == null) require(direct)
    else require(catalog == null && !reviewed.access.isProtected && reviewed.file.url == url &&
        extractionUrl(url.toString()) == url)
    if (catalog != null) require(catalog.audioUrl == url && catalog.format.bitrateKbps == bitrate)
    val source = url.toASCIIString()
    val identity = if (catalog == null) source else catalog.service.id + "/" + catalog.recording.id
    return PersonalDownload(
        id = UUID.randomUUID().toString(),
        sourceKey = shortId("$identity\n$bitrate"),
        // Query parameters may contain a temporary signature. Require a new link after process death.
        address = if (catalog == null && direct && url.rawQuery == null) source else "",
        title = safeName(catalog?.recording?.title ?: reviewed?.file?.title ?: personalTitle(url)).take(100),
        service = catalog?.service?.id.orEmpty(), recordingId = catalog?.recording?.id.orEmpty(),
        target = target, bitrate = bitrate
    )
}

// The public address is enough to resume after a restart. The temporary file address is never stored.
internal fun youTubeRequest(video: YouTubeDraft, target: String, bitrate: Int): PersonalDownload {
    val page = requireNotNull(video.page.publicYouTubeVideo())
    return PersonalDownload(
        id = UUID.randomUUID().toString(), sourceKey = shortId("${page.url}\n$bitrate"), address = page.url,
        title = safeName(video.title.ifBlank { "Vídeo do YouTube" }).take(100), target = target, bitrate = bitrate
    )
}

internal fun Ouvira.mayDownload(owner: ProfileLibrary) =
    profiles.active === owner && !FamilyGate.isProtected(this, owner.id)

private val temporaryLinks = ConcurrentHashMap<String, URI>()
private val personalChanges = Mutex()
private val personalRuns = TransferRuns()

private fun Ouvira.workspaceFor(item: PersonalDownload) =
    File(noBackupFilesDir, "personal-audio/${UUID.fromString(item.id)}")

private fun Ouvira.clearPersonal(item: PersonalDownload) {
    temporaryLinks.remove(item.id)
    workspaceFor(item).deleteRecursively()
}

internal suspend fun Ouvira.restorePersonal(owner: ProfileLibrary, replace: Boolean = false) {
    if (mayDownload(owner) && owner.db.dao().nextPersonal() != null) {
        schedulePersonal(owner.id, readOptionsFor(owner.id).wifi, replace)
    }
}

internal suspend fun Ouvira.enqueuePersonal(
    profileId: String, url: URI, target: String, bitrate: Int, saveDefault: Boolean,
    catalog: OnlineDownloadConfirmation? = null, reviewed: ReviewedAudio? = null, video: YouTubeDraft? = null
): String = withContext(Dispatchers.IO) {
    val owner = profiles.active
    if (owner.id != profileId || !mayDownload(owner)) throw SecurityException()
    if (catalog == null) require(bitrate == 0 || (video != null && bitrate in VIDEO_FORMATS) ||
        bitrate in availableMp3Rates())
    requirePersonalFolder(target.toUri())
    val request = if (video != null) youTubeRequest(video, target, bitrate)
        else personalRequest(url, target, bitrate, catalog, reviewed)
    val dao = owner.db.dao()
    personalChanges.withLock {
        val options = readOptionsFor(profileId)
        if (!mayDownload(owner) || options.personalTarget != target)
            throw IOException("A pasta mudou. Confirme novamente o destino.")
        val access = downloadAccess()
        if ((catalog != null && !catalog.validFor(access)) || (reviewed != null && reviewed.access != access))
            throw IOException("O perfil mudou. Confirme novamente a gravação.")
        val previous = dao.personalForSource(request.sourceKey)
        if (previous != null) {
            if (previous.state == "done") {
                if (owner.files.readable(previous.local)) return@withContext if (request.isVideo) "Este vídeo já está na pasta." else "Esta música já está na biblioteca."
            } else if (previous.state != "failed") {
                return@withContext "Esta versão da música já está na fila."
            }
        }
        withContext(NonCancellable) {
            if (saveDefault) editOptions(owner.prefix) { it.copy(personalBitrate = bitrate) }
            if (request.address.isEmpty()) temporaryLinks[request.id] = url
            owner.db.withTransaction {
                if (previous != null) dao.forgetPersonal(previous.id)
                dao.savePersonal(request)
            }
            if (previous != null) {
                clearPersonal(previous)
                dismissPersonalNotice(profileId, previous.id)
            }
            schedulePersonal(profileId, options.wifi)
        }
        if (request.isVideo) "Vídeo adicionado à fila de downloads." else "Música adicionada à fila de downloads."
    }
}

internal class QueuedPlaylist(val name: String, val added: Int)

/**
 * Creates the playlist now and queues what is missing. Each finished song enters at its original position,
 * so the order survives failures, pauses and a restart. [songs] are the copies already on the phone.
 */
internal suspend fun Ouvira.enqueuePlaylist(
    profileId: String, list: ImportedPlaylist, songs: List<Song?>, target: String, bitrate: Int
): QueuedPlaylist = withContext(Dispatchers.IO) {
    val owner = profiles.active
    if (owner.id != profileId || !mayDownload(owner)) throw SecurityException()
    require(list.entries.isNotEmpty() && list.entries.size == songs.size)
    val missing = songs.any { it == null }
    if (missing) {
        require(bitrate == 0 || bitrate in availableMp3Rates())
        requirePersonalFolder(target.toUri())
    }
    val videos = list.entries.map { it.track.reference.removePrefix("YouTube ") }
    val pages = videos.map { requireNotNull(musicPage("https://www.youtube.com/watch?v=$it")?.publicYouTubeVideo()) }
    val dao = owner.db.dao()
    personalChanges.withLock {
        val options = readOptionsFor(profileId)
        if (!mayDownload(owner) || (missing && options.personalTarget != target))
            throw IOException("A pasta mudou. Confirme novamente o destino.")
        val replaced = mutableListOf<PersonalDownload>()
        var added = 0
        val name = owner.db.withTransaction {
            val name = dao.playlistName(list.name, videos)
            val previous = dao.slotsOf(name)
            val found = HashMap<String, String>()
            for (i in videos.indices) {
                val id = previous.getOrNull(i)?.song?.takeIf { dao.find(it)?.run { offline && !hidden && !trashed } == true }
                    ?: songs[i]?.id ?: continue
                found.putIfAbsent(videos[i], id)
            }
            val now = System.currentTimeMillis()
            for (i in videos.indices) {
                val video = videos[i]
                if (video in found) continue
                found[video] = ""
                val request = youTubeRequest(YouTubeDraft(pages[i], list.entries[i].track.title), target, bitrate)
                    .copy(created = now + i)
                val old = dao.personalForSource(request.sourceKey)
                if (old?.state == "done") {
                    val saved = dao.find("doc:${old.local}")?.takeIf { !it.hidden && !it.trashed }
                    if (saved != null && owner.files.readable(old.local)) {
                        found[video] = saved.id
                        continue
                    }
                } else if (old?.state == "paused") {
                    old.command(TransferCommand.RESUME)?.let { dao.savePersonal(it); added++ }
                    continue
                } else if (old != null && old.state != "failed") continue
                if (old != null) {
                    dao.forgetPersonal(old.id)
                    replaced += old
                }
                dao.savePersonal(request)
                added++
            }
            // A song whose copy is gone leaves its place empty until the new copy arrives.
            val before = previous.map { if (it.song == found[it.video]) it else it.copy(song = "") }
            val gone = previous.filterIndexed { i, slot -> slot.song != before[i].song }.mapTo(HashSet()) { it.song }
            val after = videos.mapIndexed { i, video -> PlaylistSlot(name, i, video, found.getValue(video)) }
            val ids = dao.mix(name)?.ids.orEmpty().filterNot { it in gone }
            dao.save(Mix(name, placeSongs(ids, before.ifEmpty { after.map { it.copy(song = "") } }, after)))
            dao.saveSlots(after)
            name
        }
        withContext(NonCancellable) {
            for (old in replaced) {
                clearPersonal(old)
                dismissPersonalNotice(profileId, old.id)
            }
            if (added > 0) schedulePersonal(profileId, options.wifi)
        }
        QueuedPlaylist(name, added)
    }
}

/** Cancels, pauses or resumes many items at once, such as a whole playlist. Returns how many changed. */
internal suspend fun Ouvira.controlPersonalAll(profileId: String, ids: Set<String>, command: TransferCommand): Int {
    // The running item goes last, so stopping it does not start another one that is about to stop too.
    val dao = profiles.active.takeIf { it.id == profileId }?.db?.dao() ?: return 0
    val rows = ids.mapNotNull { dao.personalById(it) }
    return rows.sortedBy { it.state != "queued" }.count { controlPersonal(profileId, it.id, command) }
}

internal suspend fun Ouvira.controlPersonal(
    profileId: String, id: String, command: TransferCommand
): Boolean = withContext(Dispatchers.IO + NonCancellable) {
    val owner = profiles.active
    if (profileId != owner.id || !mayDownload(owner)) return@withContext false
    val dao = owner.db.dao()
    personalChanges.withLock {
        if (!mayDownload(owner)) return@withContext false
        val changed = owner.db.withTransaction {
            val next = dao.personalById(id)?.command(command) ?: return@withTransaction null
            if (next.state == "canceled") dao.forgetPersonal(id) else dao.savePersonal(next)
            next
        } ?: return@withContext false
        if (changed.pending) {
            schedulePersonal(profileId, readOptionsFor(profileId).wifi, replace = personalRuns.idle)
        } else {
            val stopped = personalRuns.cancel(profileId, setOf(id))
            if (command == TransferCommand.CANCEL) {
                if (stopped == null) clearPersonal(changed)
                else stopped.invokeOnCompletion { scope.launch(Dispatchers.IO) { clearPersonal(changed) } }
            }
            if (dao.nextPersonal() == null) cancelPersonalWork(profileId)
        }
        updatePersonalNotice(profileId, changed)
        true
    }
}

// Commands advance the generation. Neither a late progress callback nor a stale worker can
// publish a song or restart a paused item, even if the user immediately taps Continue.
internal suspend fun ProfileLibrary.updatePersonal(
    request: PersonalDownload, transform: (PersonalDownload) -> PersonalDownload
): PersonalDownload? = db.withTransaction {
    val current = db.dao().personalById(request.id)
    if (current == null || !current.pending || current.generation != request.generation) return@withTransaction null
    transform(current).also { db.dao().savePersonal(it) }
}

internal fun interface PersonalTransport {
    suspend fun fetch(url: URI, folder: File, wifi: Boolean, progress: suspend (Int) -> Unit): FetchedAudio
}

internal suspend fun Ouvira.processNextPersonal(
    profileId: String,
    transport: PersonalTransport = PersonalTransport(this::fetchPersonalAudio),
    videos: VideoTransport = VideoTransport(this::fetchYouTube),
    networkAllowed: (Boolean) -> Boolean = { wifiOnly ->
        try { checkDownloadNetwork(wifiOnly); true } catch (_: IOException) { false }
    },
    notify: suspend (PersonalDownload) -> Unit
): PersonalStep = profiles.work.withLock {
    withContext(Dispatchers.IO) {
        val owner = profiles.active
        if (profileId != owner.id || !mayDownload(owner)) return@withContext PersonalStep.EMPTY
        val dao = owner.db.dao()
        val request = dao.nextPersonal() ?: return@withContext PersonalStep.EMPTY
        var result = PersonalStep.NEXT
        var phase = "starting"
        suspend fun report(state: String, percent: Int) {
            currentCoroutineContext().ensureActive()
            if (!mayDownload(owner)) throw SecurityException()
            phase = state
            val row = owner.updatePersonal(request) {
                it.copy(state = state, progress = percent, error = "")
            } ?: throw CancellationException("Pedido modificado")
            notify(row)
        }
        try {
            personalRuns.run(profileId, request.id, {
                dao.personalById(request.id)?.let { it.pending && it.generation == request.generation } == true
            }) {
                val playlist = if (request.isVideo) null else youTubeSource(request.address)
                    ?.let { dao.playlistsWaiting(it.videoId()).firstOrNull() }
                report(if (request.fileName.isEmpty()) "queued" else "checking", -1)
                val work = workspaceFor(request)
                val cover = File(work, VIDEO_COVER).takeIf { it.isFile }
                if (!recoverPersonal(owner, request, cover)) {
                    val target = request.target.toUri()
                    requirePersonalFolder(target)
                    val wifi = readOptionsFor(profileId).wifi
                    report("running", -1)
                    val video = youTubeSource(request.address)
                    var current = request
                    val source = if (video != null) {
                        val fetched = videos.fetch(video, -minOf(request.bitrate, 0), work, wifi) { report("running", it) }
                        current = owner.updatePersonal(request) { it.copy(title = fetched.title) }
                            ?: throw CancellationException("Pedido modificado")
                        fetched.file
                    } else {
                        val url = temporaryLinks[request.id] ?: audioLink(request.address)
                            ?: throw PersonalSourceException("Este link temporário expirou. Cole um novo link.")
                        transport.fetch(url, work, wifi) { report("running", it) }
                    }
                    // A catalog supplies the selected variant. Never re-encode it a second time.
                    val output = if (request.bitrate <= 0 || request.service.isNotEmpty()) source else {
                        report("converting", -1)
                        val mp3 = File(work, "output.mp3")
                        if (mp3.exists() && !mp3.delete()) throw IOException()
                        encodePersonalMp3(source.file, mp3, request.bitrate) { report("converting", it) }
                        FetchedAudio(mp3, "audio/mpeg", "mp3")
                    }
                    report("checking", -1)
                    publishPersonal(owner, current, output, source.file.takeIf { it != output.file },
                        File(work, VIDEO_COVER).takeIf { video != null && it.isFile })
                }
                dao.personalById(request.id)?.takeIf { it.state == "done" }?.let {
                    clearPersonal(request)
                    if (playlist != null) {
                        // One notice for the whole playlist instead of one for each song.
                        val ready = dao.playlistPending(playlist) == 0
                        notify(if (ready) it.copy(title = playlist) else it.copy(state = "canceled"))
                        if (ready) notices.tryEmit("Downloads da playlist $playlist concluídos.")
                        return@let
                    }
                    notify(it)
                    notices.tryEmit(if (it.isVideo) "${it.title} foi salvo na pasta escolhida."
                        else "${it.title} foi adicionada à biblioteca.")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val transient = phase == "running" && e is IOException && e !is PersonalSourceException &&
                e !is DownloadSpaceException && e !is VideoLimitException
            val offline = transient && !networkAllowed(readOptionsFor(profileId).wifi)
            val retry = transient && (offline || request.attempts < 4)
            val message = when {
                e is PersonalSourceException -> e.message ?: "Confira o link."
                e is DownloadSpaceException -> "Espaço insuficiente. Libere espaço e tente de novo."
                e is SecurityException -> "Confira o perfil e autorize novamente a pasta."
                e is VideoLimitException -> e.message.orEmpty()
                offline -> "Aguardando uma rede permitida."
                retry -> "Nova tentativa automática em breve."
                phase == "converting" -> "Não foi possível converter. Tente o formato original."
                phase == "checking" -> "Confira o espaço e a permissão para gravar na pasta escolhida."
                else -> "Confira o link e a conexão."
            }
            val row = owner.updatePersonal(request) {
                it.copy(state = if (retry) "waiting" else "failed", error = message,
                    attempts = if (offline) it.attempts else it.attempts + 1)
            }
            if (row != null) {
                if (retry) {
                    // Give the other tracks their turn before backing off the entire queue.
                    val next = dao.nextPersonal()
                    result = when {
                        next == null -> PersonalStep.EMPTY
                        offline -> PersonalStep.RETRY
                        next.attempts < row.attempts -> PersonalStep.NEXT
                        row.attempts == 1 -> PersonalStep.RETRY_SOON
                        else -> PersonalStep.RETRY
                    }
                } else workspaceFor(request).deleteRecursively()
                notify(row)
            }
        }
        result
    }
}
