package app.ouvira

import com.grack.nanojson.JsonObject
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamInfoItemExtractor

private val publicVideoId = Regex("[A-Za-z0-9_-]{11}")

// Each result is parsed locally. This entry point uses no global downloader or account.
internal fun newPipeRecording(row: JsonObject): OnlineRecording? {
    val id = row.getString("videoId")?.takeIf(publicVideoId::matches) ?: return null
    val info = YoutubeStreamInfoItemExtractor(row, null)
    if (readField { info.isAd } != false) return null
    val title = readField { info.name.trim() }?.takeIf { it.isNotEmpty() } ?: return null
    val page = readField { musicPage(info.url)?.publicYouTubeVideo() } ?: return null
    if (page.url != "https://www.youtube.com/watch?v=$id") return null
    val channel = readField { info.uploaderName.trim() }.orEmpty()
    val seconds = readField { info.duration }?.takeIf { it in 1..Long.MAX_VALUE / 1000 }
    return OnlineRecording(
        service = OnlineService.YOUTUBE, id = id, title = title.take(240), artist = channel.take(160),
        durationMs = (seconds ?: 0L) * 1000, pageUrl = page.url
    )
}

// A layout change in an optional field should not discard a valid result or the rest of the page.
private inline fun <T> readField(read: () -> T): T? = try {
    read()
} catch (_: ParsingException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: IndexOutOfBoundsException) {
    null
}
