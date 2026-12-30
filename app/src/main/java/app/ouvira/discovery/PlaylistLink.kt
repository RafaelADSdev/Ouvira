package app.ouvira

import kotlinx.coroutines.*
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import java.net.URI

internal fun MusicPage.publicPlaylistId(): String? {
    val page = musicPage(url)?.takeIf { it.service == service } ?: return null
    if (OnlineService.fromMusicPage(page) !in setOf(OnlineService.YOUTUBE, OnlineService.YOUTUBE_MUSIC)) return null
    val link = page.catalogLink()?.takeIf { it.kind == OnlineItemKind.PLAYLIST } ?: return null
    return link.page.url.substringAfter("list=").takeUnless { it.startsWith("RD") }
}

/** [matches] are the copies already on the phone. [hidden] counts videos that YouTube left out of the list. */
internal data class PlaylistPreview(
    val list: ImportedPlaylist, val cover: URI?, val matches: List<Song?>, val hidden: Int = 0
) {
    /** A repeated video is downloaded once. */
    val downloads get() = list.entries.filterIndexed { i, _ -> matches[i] == null }.distinctBy { it.track.reference }.size
    fun selected(excluded: Set<Int>): PlaylistPreview = copy(
        list = list.copy(entries = list.entries.filterIndexed { i, _ -> i !in excluded }),
        matches = matches.filterIndexed { i, _ -> i !in excluded }
    )
}

internal class PublicPlaylist(val list: ImportedPlaylist, val cover: URI?, val hidden: Int)

internal fun playlistPreview(source: PublicPlaylist, library: LibraryIndex, files: List<PersonalDownload>): PlaylistPreview {
    val matcher = ImportMatcher(library)
    val byKey = files.associateBy { it.sourceKey }
    val matches = source.list.entries.map { entry ->
        val id = entry.track.reference.removePrefix("YouTube ")
        // The saved request identifies the video, whatever title the file received.
        val saved = (OnlineAudioFormat.SUPPORTED_MP3_RATES + 0).firstNotNullOfOrNull { rate ->
            byKey[shortId("https://www.youtube.com/watch?v=$id\n$rate")]?.let { library.byId["doc:${it.local}"] }
        }
        (saved ?: matcher.match(entry).song)?.takeIf { it.fresh && !it.hidden && !it.trashed }
    }
    return PlaylistPreview(source.list, source.cover, matches, source.hidden)
}

internal suspend fun readPublicPlaylist(id: String, checkAccess: () -> Unit): PublicPlaylist =
    withContext(Dispatchers.IO) {
        checkAccess()
        NewPipe.init(VideoDownloader)
        val source = ServiceList.YouTube.getPlaylistExtractor("https://www.youtube.com/playlist?list=$id")
        source.fetchPage()
        checkAccess()
        val title = source.name.importText().ifBlank { "Playlist do YouTube" }
        val count = runCatching { source.streamCount }.getOrDefault(-1L)
        val image = runCatching { source.thumbnails.sortedByDescending { it.height }.firstNotNullOfOrNull { coverUrl(it.url) } }.getOrNull()
        val entries = collectPlaylistPages(checkAccess) {
            var page = source.initialPage
            while (true) {
                yield(page.items.mapNotNull { item ->
                    val video = musicPage(item.url)?.publicYouTubeVideo() ?: return@mapNotNull null
                    ImportEntry(ImportTrack(
                        title = item.name.orEmpty().importText().ifEmpty { "Vídeo do YouTube" },
                        artist = item.uploaderName.orEmpty().removeSuffix(" - Topic").importText(),
                        duration = item.duration.coerceIn(0, Long.MAX_VALUE / 1000) * 1000,
                        reference = "YouTube " + video.videoId()
                    ))
                })
                if (!page.hasNextPage()) break
                page = source.getPage(page.nextPage)
            }
        }
        // YouTube counts private and removed videos but does not list them.
        PublicPlaylist(ImportedPlaylist(shortId("youtube-list/$id"), title, entries), image,
            (count - entries.size).coerceIn(0, IMPORT_LIMIT_ENTRIES.toLong()).toInt())
    }

internal suspend fun collectPlaylistPages(
    checkAccess: () -> Unit, pages: suspend SequenceScope<List<ImportEntry>>.() -> Unit
): List<ImportEntry> {
    val entries = mutableListOf<ImportEntry>()
    val iterator = sequence(pages).iterator()
    while (true) {
        currentCoroutineContext().ensureActive()
        checkAccess()
        if (!iterator.hasNext()) break
        val rows = iterator.next()
        // An empty page adds nothing and could repeat forever.
        if (rows.isEmpty()) break
        entries.addAll(rows)
        validateImportSize(1, entries.size)
    }
    if (entries.isEmpty()) throw CatalogIssue("Esta playlist está vazia ou não é pública.")
    return entries
}

/** Reuses the playlist of an earlier download of the same videos. Never touches an unrelated one. */
internal suspend fun LibraryDao.playlistName(title: String, videos: List<String>): String {
    val base = title.replace(Regex("[|\\p{Cntrl}]"), " ").trim().ifBlank { "Playlist do YouTube" }
    val first = if (base in setOf("Mais ouvidas", "Top 100 do ano", "Adicionadas recentemente")) "$base (YouTube)" else base
    var name = first
    var copy = 2
    while (mix(name) != null && slotsOf(name).map { it.video } != videos) name = "$first (${copy++})"
    // Rows of a playlist that no longer exists must not reach the new one.
    if (mix(name) == null) forgetSlots(name)
    return name
}

/** Adds the songs that [after] has and [before] had not, without undoing what the person changed in [current]. */
internal fun placeSongs(current: List<String>, before: List<PlaylistSlot>, after: List<PlaylistSlot>): List<String> {
    fun List<PlaylistSlot>.songs() = map { it.song }.filter { it.isNotEmpty() }
    if (current == before.songs()) return after.songs()
    val result = current.toMutableList()
    after.forEachIndexed { i, slot ->
        if (slot.song.isEmpty() || before.getOrNull(i)?.song == slot.song) return@forEachIndexed
        val left = after.take(i).lastOrNull { it.song.isNotEmpty() && it.song in result }
        val right = after.drop(i + 1).firstOrNull { it.song.isNotEmpty() && it.song in result }
        result.add(when {
            left != null -> result.lastIndexOf(left.song) + 1
            right != null -> result.indexOf(right.song)
            else -> result.size
        }, slot.song)
    }
    return result
}
