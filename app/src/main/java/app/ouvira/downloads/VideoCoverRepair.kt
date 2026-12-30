package app.ouvira

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI

// 1.0.6 erased the URL after publication. Match the user's link against the saved
// fingerprints for all audio qualities, without guessing from a title or channel.
internal suspend fun ProfileLibrary.missingVideoCovers(page: MusicPage): List<Song> {
    val video = page.publicYouTubeVideo() ?: return emptyList()
    val dao = db.dao()
    return (OnlineAudioFormat.SUPPORTED_MP3_RATES + 0).mapNotNull { rate ->
        val key = shortId("${video.url}\n$rate")
        val saved = dao.personalForSource(key) ?: return@mapNotNull null
        if (saved.state != "done" || saved.local.isEmpty() || saved.bitrate != rate) return@mapNotNull null
        dao.find("doc:${saved.local}")?.takeIf {
            it.art.isEmpty() && !it.hidden && !it.trashed && it.local == saved.local &&
                it.bytes == saved.bytes && it.checksum == saved.checksum
        }
    }.distinctBy { it.id }
}

internal suspend fun Ouvira.repairVideoCovers(
    page: MusicPage, access: MusicSearchAccess,
    load: suspend (List<URI>, File, () -> Unit) -> Boolean = { urls, file, check -> fetchCover(urls, file, check) }
): Boolean = withContext(Dispatchers.IO) {
    val owner = profiles.active
    fun allowed() = mayDownload(owner) && downloadAccess() == access
    if (!allowed()) return@withContext false
    val video = page.publicYouTubeVideo() ?: return@withContext false
    val songs = owner.missingVideoCovers(video)
    if (songs.isEmpty()) return@withContext false
    val wifi = readOptionsFor(owner.id).wifi
    val image = File.createTempFile("thumbnail-", ".img", cacheDir)
    try {
        val urls = coverChoices(emptyList(), video.url.substringAfter("v="))
        if (!load(urls, image) {
            if (!allowed()) throw SecurityException()
            checkDownloadNetwork(wifi)
        }) return@withContext false
        var changed = false
        for (song in songs) {
            ensureActive()
            if (!allowed()) break
            val path = owner.files.sideCover(song, image) ?: continue
            if (allowed() && owner.db.dao().replaceCover(song.id, "", song.revision, path) == 1) changed = true
        }
        changed
    } finally {
        image.delete()
    }
}
