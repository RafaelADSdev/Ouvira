package app.ouvira

import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import androidx.room.withTransaction
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException

internal suspend fun Ouvira.requirePersonalFolder(tree: Uri) = withContext(Dispatchers.IO) {
    if (!Docs.isTreeUri(tree) || contentResolver.persistedUriPermissions.none {
            it.uri == tree && it.isReadPermission && it.isWritePermission
        }) throw SecurityException()
    val flags = contentResolver.query(treeRoot(tree), arrayOf(Doc.COLUMN_FLAGS), null, null)
        ?.use { if (it.moveToFirst()) it.getInt(0) else null } ?: throw SecurityException()
    if ((flags and Doc.FLAG_DIR_SUPPORTS_CREATE) == 0) throw IOException("Escolha uma pasta com permissão para criar arquivos.")
}

internal fun personalFileName(title: String, extension: String, names: Collection<String>): String {
    val used = names.mapTo(HashSet()) { it.lowercase() }
    val base = safeName(title).take(100)
    var next = "$base.$extension"
    var n = 1
    while (next.lowercase() in used) next = "$base (${n++}).$extension"
    return next
}

private suspend fun Ouvira.folderEntries(tree: Uri): Map<String, Uri> {
    val children = Docs.buildChildDocumentsUriUsingTree(tree, Docs.getTreeDocumentId(tree))
    val fields = arrayOf(Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_DOCUMENT_ID)
    val context = currentCoroutineContext()
    return contentResolver.query(children, fields, null, null)?.use { rows ->
        val result = mutableMapOf<String, Uri>()
        while (rows.moveToNext()) {
            context.ensureActive()
            val name = rows.getString(0) ?: continue
            result[name] = Docs.buildDocumentUriUsingTree(tree, rows.getString(1))
        }
        if (rows.extras.getBoolean(Docs.EXTRA_LOADING, false)) throw IOException()
        result
    } ?: throw IOException()
}

private val PersonalDownload.partialName get() = ".ouvira-${id}.part"

// A document provider cannot participate in Room's transaction. Remember the intended
// name and checksum before rename, then reconcile that narrow crash window on restart.
internal suspend fun Ouvira.recoverPersonal(owner: ProfileLibrary, request: PersonalDownload, cover: File? = null): Boolean {
    if (request.fileName.isEmpty() && request.attempts == 0 && request.state == "queued" && request.generation == 0)
        return false
    val tree = request.target.toUri()
    requirePersonalFolder(tree)
    val children = folderEntries(tree)
    children[request.partialName]?.let { Docs.deleteDocument(contentResolver, it) }
    val existing = children[request.fileName] ?: return false
    if (request.bytes <= 0 || request.checksum < 0) return false
    try {
        contentResolver.openInputStream(existing)?.use {
            verifyTransfer(it, TransferContents(request.bytes, request.checksum))
        } ?: throw IOException()
    } catch (_: IOException) {
        // Never replace or delete another file that happens to use the same name.
        return false
    }
    return saveVerifiedPersonal(owner, request, if (request.isVideo) null else personalSong(owner, request, existing, cover = cover), existing)
}

internal suspend fun Ouvira.publishPersonal(
    owner: ProfileLibrary, request: PersonalDownload, audio: FetchedAudio, original: File? = null, cover: File? = null
) {
    val tree = request.target.toUri()
    requirePersonalFolder(tree)
    val space = DownloadSpace(this, tree, owner)
    space.requireRoom(audio.file.length())
    val resolver = contentResolver
    val part = Docs.createDocument(resolver, treeRoot(tree), "application/octet-stream", request.partialName)
        ?: throw IOException()
    var cleanup: Uri? = part
    try {
        val contents = audio.file.inputStream().use { input ->
            val out = resolver.openOutputStream(part, "w") ?: throw IOException()
            out.use { copyTransfer(input, it, audio.file.length(), null, space::requireRoom) {} }
        }
        resolver.openInputStream(part)?.use { verifyTransfer(it, contents) } ?: throw IOException()
        val name = personalFileName(request.title, audio.extension, folderEntries(tree).keys)
        val prepared = owner.updatePersonal(request) {
            it.copy(fileName = name, mime = audio.mime, bytes = contents.length, checksum = contents.crc)
        } ?: return
        space.requireRoom(0)
        currentCoroutineContext().ensureActive()
        if (!mayDownload(owner)) throw SecurityException()
        val saved = Docs.renameDocument(resolver, part, name) ?: throw IOException()
        cleanup = saved
        val actual = resolver.label(saved)
        val renamed = owner.updatePersonal(prepared) { it.copy(fileName = actual) } ?: return
        val song = if (renamed.isVideo) null else personalSong(owner, renamed, saved, original, cover)
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            if (saveVerifiedPersonal(owner, renamed, song, saved)) cleanup = null
        }
    } finally {
        cleanup?.let { runCatching { Docs.deleteDocument(resolver, it) } }
    }
}

private fun personalSong(
    owner: ProfileLibrary, request: PersonalDownload, uri: Uri, original: File? = null, cover: File? = null
): Song {
    val folder = request.target.toUri().lastPathSegment?.substringAfter(':')?.substringAfterLast('/')
    val item = Song(
        "doc:$uri", "manual", request.fileName.substringBeforeLast('.'), "Artista desconhecido",
        "Sem álbum", folder?.ifBlank { null } ?: "Downloads", request.fileName, request.mime,
        local = uri.toString(), bytes = request.bytes, checksum = request.checksum,
        revision = "${request.bytes}-${request.checksum}"
    )
    // An encoder may omit tags. Import artwork and credits from the source before
    // removing the private file, but always point playback at the verified document.
    val tagged = if (original == null) item else owner.files.metadata(
        item.copy(local = Uri.fromFile(original).toString())
    ).copy(local = item.local)
    val song = owner.files.metadata(tagged)
    // A YouTube download has no embedded picture. Its thumbnail becomes the cover.
    if (song.art.isNotEmpty() || cover == null || !cover.isFile) return song
    return owner.files.sideCover(song, cover)?.let { song.copy(art = it) } ?: song
}

internal suspend fun Ouvira.saveVerifiedPersonal(
    owner: ProfileLibrary, request: PersonalDownload, song: Song?, file: Uri? = null
): Boolean = owner.db.withTransaction {
    val dao = owner.db.dao()
    val current = dao.personalById(request.id) ?: return@withTransaction false
    if (!current.pending || current.generation != request.generation || !mayDownload(owner))
        return@withTransaction false
    // A video is only a file in the chosen folder. The library lists music.
    if (song != null) {
        dao.save(Source("manual", "Arquivos escolhidos"))
        dao.merge(song)
        youTubeSource(current.address)?.let { dao.fillSlots(it.videoId(), song.id) }
    }
    dao.savePersonal(current.copy(state = "done", progress = 100, local = song?.local ?: file?.toString().orEmpty(), address = "", error = ""))
    true
}
