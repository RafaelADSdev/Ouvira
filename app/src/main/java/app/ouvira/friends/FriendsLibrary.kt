package app.ouvira

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.ouvira.access.AccessAction
import app.ouvira.access.AccessRequest
import app.ouvira.access.AccessState
import app.ouvira.access.AccessStore
import app.ouvira.access.decide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.abs

internal const val FRIENDS_FILE_NAME = "Ouvira-selecao.ouvira.json"
private const val FRIENDS_SHARE_DIRECTORY = "friends-selections"
private const val FRIENDS_PROVIDER = "app.ouvira.covers"

internal class FriendsRefusal(message: String) : Exception(message)

internal data class FriendsExport(val selection: FriendsSelection, val sourceIds: List<String>)

internal enum class FriendsMatchStatus { LOCAL, MISSING, AMBIGUOUS }

internal data class FriendsMatch(val status: FriendsMatchStatus, val id: String? = null)

internal data class FriendsImport(val selection: FriendsSelection, val matches: List<FriendsMatch>) {
    val ids: List<String>? get() = matches.mapNotNull { it.id }.takeIf { it.size == selection.tracks.size }
}

internal fun AccessState.permitsFriendsTrack(profile: String, song: Song, now: Long, exporting: Boolean): Boolean =
    !song.hidden && !song.trashed && song.offline && permits(profile, song, now) &&
        (!exporting || decide(AccessRequest(profile, AccessAction.EXPORT, source = song.source, track = song.id), now).allowed)

internal fun matchFriendsSelection(selection: FriendsSelection, local: LibraryIndex): FriendsImport {
    val groupSelection = SharedSelection(syncId(), selection.name, selection.tracks.map {
        SelectionTrack(it.title, it.artist, it.album, it.durationMs)
    })
    val matches = groupSelection.match(local)
    val byTitle = local.songs.filterNot { it.hidden || it.trashed }.groupBy { it.title.folded() }
    val unresolved = mutableMapOf<CollectionTrack, FriendsMatch>()
    return FriendsImport(selection, selection.tracks.mapIndexed { i, track ->
        val match = matches[i]
        if (match != null) FriendsMatch(FriendsMatchStatus.LOCAL, match.id)
        else unresolved.getOrPut(track) {
            // O seletor de grupos devolve nulo tanto para ausência quanto para ambiguidade.
            // Nessa situação basta encontrar uma candidata com os mesmos critérios.
            val artist = track.artist.folded()
            val album = track.album.folded()
            val ambiguous = byTitle[track.title.folded()].orEmpty().any { song ->
                (track.artist.isBlank() || song.artist.folded() == artist) &&
                    (track.album.isBlank() || song.album.folded() == album) &&
                    (track.durationMs == 0L || song.duration <= 0 || abs(song.duration - track.durationMs) <= 2000)
            }
            FriendsMatch(if (ambiguous) FriendsMatchStatus.AMBIGUOUS else FriendsMatchStatus.MISSING)
        }
    })
}

internal class FriendsLibrary(private val vm: LibraryModel, private val profile: ProfileLibrary) {
    private val app = vm.app

    private fun checkProfile(holdingLock: Boolean = false) {
        if (app.profiles.active !== profile || (!holdingLock && app.profiles.work.isLocked)) {
            throw FriendsRefusal("O perfil mudou ou está sendo trocado. Abra a seleção neste perfil novamente.")
        }
    }

    suspend fun exportPreview(name: String): FriendsExport {
        checkProfile()
        val player = vm.controller ?: throw FriendsRefusal("Aguarde a conexão com o player.")
        val size = player.mediaItemCount
        if (size !in 1..FRIENDS_MAX_ITEMS) throw FriendsRefusal("Use uma fila com 1 a $FRIENDS_MAX_ITEMS faixas.")
        val ids = List(size) { player.getMediaItemAt(it).mediaId }
        return FriendsExport(withContext(Dispatchers.IO) { exportSelection(name.trim(), ids) }, ids)
    }

    private suspend fun exportSelection(name: String, ids: List<String>, holdingLock: Boolean = false): FriendsSelection {
        checkProfile(holdingLock)
        val sourceRows = profile.db.dao().visibleRows()
        val allowed = friendsAuthorization(exporting = true)
        val rows = sourceRows.filter(allowed)
        val index = LibraryIndex(rows)
        val local = ids.distinct().associateWith { id ->
            val song = index.byId[id]
            if (song == null || profile.travelLocal(song) == null) {
                throw FriendsRefusal("Cada faixa da fila precisa ter uma cópia local legível e autorizada para exportação.")
            }
            song
        }
        checkProfile(holdingLock)
        val recheck = friendsAuthorization(exporting = true)
        if (!local.values.all(recheck) || sourceRows.any { it.id in local && !recheck(it) }) {
            throw FriendsRefusal("O acesso às faixas mudou. Abra uma nova prévia.")
        }
        return FriendsSelection(name, ids.map { CollectionTrack.from(local.getValue(it)) }).also { it.encode() }
    }

    private fun friendsAuthorization(exporting: Boolean): (Song) -> Boolean {
        val policy = AccessStore.get(app).state.value
        val now = System.currentTimeMillis()
        return { song ->
            policy.permitsFriendsTrack(profile.id, song, now, exporting) && FamilyGate.allows(app, profile.id, song, now)
        }
    }

    private suspend fun checkedExport(preview: FriendsExport, holdingLock: Boolean = false): ByteArray {
        if (exportSelection(preview.selection.name, preview.sourceIds, holdingLock) != preview.selection) {
            throw FriendsRefusal("As faixas mudaram. Abra uma nova prévia antes de exportar.")
        }
        return preview.selection.encode()
    }

    suspend fun confirmExport(preview: FriendsExport) {
        withContext(Dispatchers.IO) { checkedExport(preview) }
    }

    suspend fun writeExport(preview: FriendsExport, uri: Uri) = withContext(Dispatchers.IO) {
        val work = app.profiles.work
        if (!work.tryLock()) throw FriendsRefusal("Aguarde a troca de perfil terminar.")
        try {
            val bytes = checkedExport(preview, holdingLock = true)
            val resolver = app.contentResolver
            resolver.openOutputStream(uri, "wt")?.use { output ->
                currentCoroutineContext().ensureActive()
                output.write(bytes)
            } ?: throw IOException()
        } finally {
            work.unlock()
        }
    }

    suspend fun shareExport(context: Context, preview: FriendsExport) {
        val work = app.profiles.work
        if (!work.tryLock()) throw FriendsRefusal("Aguarde a troca de perfil terminar.")
        var file: File? = null
        var shared = false
        try {
            val intent = withContext(Dispatchers.IO) {
                val bytes = checkedExport(preview, holdingLock = true)
                val dir = File(app.cacheDir, FRIENDS_SHARE_DIRECTORY)
                check(dir.isDirectory || dir.mkdirs())
                val cutoff = System.currentTimeMillis() - 86_400_000L
                dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
                val outgoing = File.createTempFile("Ouvira-", ".ouvira.json", dir).also { file = it }
                val uri = try {
                    FileProvider.getUriForFile(app, FRIENDS_PROVIDER, outgoing)
                } catch (_: IllegalArgumentException) {
                    throw FriendsRefusal("O compartilhamento direto está indisponível. Use Salvar arquivo.")
                }
                outgoing.writeBytes(bytes)
                Intent(Intent.ACTION_SEND).setType(FRIENDS_MIME).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                        clipData = ClipData.newRawUri(FRIENDS_FILE_NAME, uri)
                    }
            }
            checkProfile(holdingLock = true)
            context.startActivity(Intent.createChooser(intent, "Compartilhar seleção"))
            shared = true
        } finally {
            work.unlock()
            if (!shared) file?.delete()
        }
    }

    suspend fun openImport(uri: Uri): FriendsImport = withContext(Dispatchers.IO) {
        checkProfile()
        val selection = app.contentResolver.openInputStream(uri)?.use(::readFriendsSelection) ?: throw IOException()
        resolveImport(selection).first
    }

    suspend fun refreshImport(selection: FriendsSelection): FriendsImport = withContext(Dispatchers.IO) {
        resolveImport(selection).first
    }

    private suspend fun resolveImport(selection: FriendsSelection): Pair<FriendsImport, LibraryIndex> {
        checkProfile()
        val titles = selection.tracks.mapTo(hashSetOf()) { it.title.folded() }
        val readable = mutableMapOf<String, Boolean>()
        val sourceRows = profile.db.dao().visibleRows()
        val allowed = friendsAuthorization(exporting = false)
        val rows = sourceRows.filter { song ->
            song.title.folded() in titles && allowed(song) &&
                readable.getOrPut(song.local) { profile.travelLocal(song) != null }
        }
        checkProfile()
        val index = LibraryIndex(rows.filter(friendsAuthorization(exporting = false)))
        return matchFriendsSelection(selection, index) to index
    }

    /** Retorna uma nova prévia quando a confirmação ficou desatualizada. */
    suspend fun applyImport(preview: FriendsImport): FriendsImport? {
        checkProfile()
        val (latest, _) = withContext(Dispatchers.IO) { resolveImport(preview.selection) }
        if (latest != preview || latest.ids == null) return latest

        val player = vm.controller ?: throw FriendsRefusal("Aguarde a conexão com o player.")
        val load = profile.playback.loadNamedQueue ?: throw FriendsRefusal("Aguarde a conexão com o player.")
        checkProfile()
        val previous = player.captureQueue()
        if (previous == null && player.mediaItemCount > 0) throw FriendsRefusal("Aguarde o player sincronizar a fila atual.")
        val dao = profile.db.dao()
        val now = System.currentTimeMillis()
        val backup = previous?.let { SavedSession(syncId(), "Antes da seleção para amigos", now, it) }

        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            var saved = false
            var loadAttempted = false
            try {
                if (backup != null) {
                    dao.saveSession(backup)
                    saved = true
                }
                val (reviewed, index) = withContext(Dispatchers.IO) { resolveImport(preview.selection) }
                val ids = reviewed.ids
                if (reviewed != preview || ids == null) return@withContext reviewed
                checkProfile()
                if (vm.controller !== player || profile.playback.loadNamedQueue !== load) {
                    throw FriendsRefusal("A conexão com o player mudou. Atualize a prévia.")
                }
                if (player.captureQueue()?.copy(position = 0L) != previous?.copy(position = 0L)) {
                    throw FriendsRefusal("A fila mudou durante a confirmação. Confira a seleção e tente novamente.")
                }
                val allowed = friendsAuthorization(exporting = false)
                if (!ids.all { allowed(index.byId.getValue(it)) }) {
                    throw FriendsRefusal("O acesso às faixas mudou. Atualize a prévia.")
                }
                val queue = Checkpoint(ids = ids, current = 0, position = 0L, shuffle = false, repeat = 0,
                    localOnlyIds = ids.distinct())
                val target = NamedQueue(syncId(), reviewed.selection.name, now, queue)
                val items = app.multiQueueItems(queue, index, target.id)
                loadAttempted = true
                load(previous, target, items)
                null
            } catch (refusal: MultiQueueRefusal) {
                loadAttempted = false
                throw FriendsRefusal(refusal.message.orEmpty())
            } finally {
                // Uma falha após iniciar a troca pode deixar o player sem a fila antiga.
                // Nesse caso o instantâneo continua disponível para restauração.
                if (saved && !loadAttempted && backup != null) dao.forgetSession(backup.id)
            }
        }
    }
}
