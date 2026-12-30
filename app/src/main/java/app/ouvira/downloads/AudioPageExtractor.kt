package app.ouvira

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URI

internal const val MAX_AUDIO_OPTIONS = 50
internal const val MAX_PAGE_BYTES = 1024 * 1024
private val feedTypes = setOf("application/rss+xml", "application/atom+xml", "application/xml", "text/xml")
internal val pageTypes = feedTypes + setOf("text/html", "application/xhtml+xml")

// The URL can carry a short-lived signature. Keep it out of diagnostic text and saved UI state.
internal class OfferedAudio(val url: URI, val title: String, val extension: String, val bytes: Long?, val duration: Long = 0)

internal val audioPlaylistTypes = setOf("audio/x-mpegurl", "audio/mpegurl", "application/x-mpegurl", "application/vnd.apple.mpegurl")

private val downloadWord = Regex("""\b(baixar|baixe|descarregar|download)\b""", RegexOption.IGNORE_CASE)
private val formatWord = Regex("""\b(${directAudioExtensions.joinToString("|")})\b""", RegexOption.IGNORE_CASE)
private val unsafeTitle = Regex("""[\p{Cc}\p{Cf}]+""")
private val unsupportedMedia = setOf("m3u8", "mpd", "mp4", "webm", "mkv", "ts", "m4s", "pls", "exe", "apk", "zip")
private val privateSuffixes = setOf("local", "internal", "localhost", "lan", "home", "arpa")

internal fun extractionUrl(raw: String): URI? {
    val uri = personalUrl(raw) ?: return null
    val host = uri.host.lowercase()
    val suffix = host.substringAfterLast('.', "")
    if (suffix.isEmpty() || suffix.none { it in 'a'..'z' } || suffix in privateSuffixes ||
        ':' in host || uri.path.substringAfterLast('.', "").lowercase() in unsupportedMedia) return null
    return uri
}

internal fun URI.resolveOffer(raw: String): URI? {
    val path = raw.trim().substringBefore('#')
    if (path.isEmpty() || path.length > 4096 || path.startsWith("///") || '\\' in path) return null
    // URI.resolve("?key=...") on some Android versions drops the last path segment.
    val resolved = runCatching {
        if (path.startsWith('?')) URI(toString().substringBefore('?') + path)
        else resolve(path.replace(" ", "%20"))
    }.getOrNull() ?: return null
    return extractionUrl(resolved.toString())
}

private fun String.audioExtension() =
    substringAfterLast('.', "").lowercase().takeIf { it in directAudioExtensions }

private fun String.audioTitle(): String? {
    val clean = replace(unsafeTitle, " ").trim().take(100)
    return clean.takeIf { it.isNotEmpty() && "://" !in it && '?' !in it && '=' !in it }
}

// A static playlist lists whole audio files. Streaming manifests and nested lists are excluded.
internal fun extractPlaylistAudio(page: URI, body: ByteArray): List<OfferedAudio> {
    val lines = body.toString(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence().map(String::trim)
    if (lines.any { it.startsWith("#EXT-X-", ignoreCase = true) }) return emptyList()
    val result = linkedMapOf<URI, OfferedAudio>()
    var description = ""
    for (line in lines) {
        if (line.startsWith("#EXTINF:", ignoreCase = true)) description = line.substringAfter(':')
        if (line.isEmpty() || line.startsWith('#')) continue
        val details = description
        description = ""
        val url = page.resolveOffer(line) ?: continue
        val extension = url.path.audioExtension() ?: continue
        val title = details.substringAfter(',', "").audioTitle()
            ?: personalTitle(url).audioTitle() ?: "Arquivo de áudio"
        val duration = details.substringBefore(',').trim().toLongOrNull()?.takeIf { it in 1..86_400 } ?: 0
        result.putIfAbsent(url, OfferedAudio(url, title, extension, null, duration * 1_000))
        if (result.size == MAX_AUDIO_OPTIONS) break
    }
    return result.values.toList()
}

private fun offer(
    url: URI, type: String, filename: String, label: String, bytes: Long?
): OfferedAudio? {
    if (bytes != null && bytes !in 1..MAX_PERSONAL_BYTES) return null
    val mime = type.substringBefore(';').trim().lowercase()
    val name = filename.substringAfterLast('/').substringAfterLast('\\').trim()
    val typeExtension = personalAudioTypes[mime]
    if (mime.isNotEmpty() && typeExtension == null && mime != "application/octet-stream") return null
    val extension = typeExtension ?: name.audioExtension() ?: url.path.audioExtension()
        ?: formatWord.find(label)?.value?.lowercase()?.takeIf { downloadWord.containsMatchIn(label) }
        ?: return null
    val title = name.takeIf { it.audioExtension() != null }?.substringBeforeLast('.')?.audioTitle()
        ?: label.audioTitle()?.takeUnless { downloadWord.containsMatchIn(it) }
        ?: if (url.path.audioExtension() != null) personalTitle(url).audioTitle() else null
    return OfferedAudio(url, title ?: "Arquivo de áudio", extension, bytes)
}

internal fun offeredAttachment(url: URI, mime: String, disposition: String, length: Long?): OfferedAudio? {
    if (!disposition.substringBefore(';').trim().equals("attachment", true)) return null
    val filename = disposition.split(';').firstOrNull { it.trim().startsWith("filename=", true) }
        ?.substringAfter('=')?.trim()?.trim('"').orEmpty()
    return offer(url, mime, filename, "", length)
}

private fun Element.enclosure() = attr("rel").split(' ').any { it.equals("enclosure", true) }

// Read download declarations only. No WebView, scripts, embedded players, automatic subrequests or player URLs.
internal fun extractPageAudio(page: URI, body: ByteArray, contentType: String): List<OfferedAudio> {
    require(extractionUrl(page.toString()) == page && body.size <= MAX_PAGE_BYTES)
    val mime = contentType.substringBefore(';').trim().lowercase()
    if (mime !in pageTypes) return emptyList()
    val xml = mime in feedTypes
    val charset = contentType.split(';').firstOrNull { it.trim().startsWith("charset=", true) }
        ?.substringAfter('=')?.trim()?.trim('"', '\'')?.takeIf { it.isNotEmpty() && it.length < 64 }
    val parser = (if (xml) Parser.xmlParser() else Parser.htmlParser()).setMaxDepth(80)
    val document = Jsoup.parse(body.inputStream(), charset, page.toASCIIString(), parser)
    // A base tag can only modify the path at the reviewed site.
    val base = document.selectFirst("head > base[href]")?.let { page.resolveOffer(it.attr("href")) }
        ?.takeIf { it.host.equals(page.host, true) } ?: page
    val selector = if (xml) "item > enclosure[url], entry > link[href]" else "a[href], link[href][rel]"
    val results = linkedMapOf<URI, OfferedAudio>()
    for (node in document.select(selector)) {
        if (node.closest("template, [hidden], [aria-hidden=true]") != null) continue
        val enclosure = node.normalName() == "enclosure"
        val anchor = node.normalName() == "a"
        if (!enclosure && !anchor && !node.enclosure()) continue
        val url = base.resolveOffer(node.attr(if (enclosure) "url" else "href")) ?: continue
        if (url in results) continue
        val label = if (xml) node.parent()?.selectFirst("> title")?.text().orEmpty()
            else node.attr("title").ifBlank { node.attr("aria-label") }.ifBlank { node.text() }
                .ifBlank { node.selectFirst("img[alt]")?.attr("alt").orEmpty() }
        if (anchor && !node.hasAttr("download") && !node.enclosure() &&
            !downloadWord.containsMatchIn(label) && !downloadWord.containsMatchIn(node.text())) continue
        val size = node.attr("length").toLongOrNull()?.takeIf { it != 0L }
        val item = offer(url, node.attr("type"), node.attr("download"), label, size) ?: continue
        results[url] = item
        if (results.size == MAX_AUDIO_OPTIONS) break
    }
    return results.values.toList()
}
