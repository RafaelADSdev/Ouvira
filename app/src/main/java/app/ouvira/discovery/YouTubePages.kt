package app.ouvira

import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.coroutineContext

private const val MAX_YOUTUBE_HTML = 4 * 1024 * 1024
private const val MAX_RESULTS = 20
private const val UNSUPPORTED = "Não foi possível ler a página pública do YouTube. Tente abrir no serviço."

// Only a public video identifier is needed. Discard the shared note, playlist and tracking parameters.
internal fun MusicPage.publicYouTubeVideo(): MusicPage? {
    val verified = musicPage(url)?.takeIf { it.service == service } ?: return null
    if (OnlineService.fromMusicPage(verified) !in setOf(OnlineService.YOUTUBE, OnlineService.YOUTUBE_MUSIC)) return null
    val track = verified.catalogLink()?.takeIf { it.kind == OnlineItemKind.TRACK }?.page ?: return null
    // Both sites use the same identifier. Keep one address so the queue recognizes the same recording.
    return MusicPage(OnlineService.YOUTUBE.label, "https://${OnlineService.YOUTUBE.host}/watch?v=" + track.url.substringAfter("watch?v="))
}

internal class ChannelLink(val url: URI, val label: String, val audio: Boolean)
internal class ChannelLinks(val title: String, val files: List<ChannelLink>)
internal class ReviewedChannelLink(val link: ChannelLink, val access: MusicSearchAccess) {
    val direct = if (link.audio) {
        val file = OfferedAudio(link.url, personalTitle(link.url), link.url.path.substringAfterLast('.').lowercase(), null)
        ReviewedAudio(file, access)
    } else null
}

private val descriptionUrl = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
private val downloadVerb = Regex("""\b(baixar|baixe|descarregue|descarregar|download)\b""")
private val unrelated = Regex("""\b(nao|sem|no download|not|never|don't|app|software|programa|aplicativo|installer|apk|video|wallpaper|pdf)\b""")
private val audioLabel = Regex("""\b(audio|musicas?|faixas?|cancao|tracks?|songs?|music|album|mp3|m4a|wav|flac|opus|ogg|aac)\b""")
private val plainDownload = Regex("""(?:free |link de )?(?:baixar|baixe|descarregue|descarregar|download)(?: aqui| gratis| gratuito| here| link)?""")
private val labelSeparators = Regex("""[^\p{L}\d']+""")
private val controlCharacters = Regex("""[\p{Cc}\p{Cf}]""")

// Only the words next to a single visible link can qualify it. Never use text from its URL,
// a comment, a suggested video or a previous paragraph to infer that a file was offered.
internal fun publishedDownloads(description: String): List<ChannelLink> {
    val results = linkedMapOf<URI, ChannelLink>()
    var previous = ""
    if (description.length > 12_000) return emptyList()
    for (line in description.lineSequence()) {
        val matches = descriptionUrl.findAll(line).take(2).toList()
        val caption = descriptionUrl.replace(line, " ").folded().replace(labelSeparators, " ").trim()
        val label = caption.ifEmpty { previous }
        previous = if (matches.isEmpty()) caption else ""
        val raw = matches.singleOrNull()?.value ?: continue
        if (!downloadVerb.containsMatchIn(label) || unrelated.containsMatchIn(label) ||
            "..." in raw || '…' in raw) continue
        val link = raw.substringBefore('#').trimEnd('.', ',', ')', '!', ']', ';')
        val url = extractionUrl(link) ?: continue
        if (controlCharacters.containsMatchIn(url.path)) continue
        val direct = audioLink(link) != null
        if (!direct && !audioLabel.containsMatchIn(label) && !plainDownload.matches(label)) continue
        val title = if (direct) {
            val format = url.path.substringAfterLast('.').uppercase()
            val name = personalTitle(url).take(80)
            "$format · $name"
        } else "Página de download"
        results[url] = ChannelLink(url, title, direct)
        if (results.size == 10) break
    }
    return results.values.toList()
}

// The public search and description reader has no account and never grants an audio-export capability.
internal class YouTubePages(
    private val checkAccess: () -> Unit,
    private val open: (URI) -> HttpURLConnection = ::publicDownloadConnection
) : OnlineCatalogAdapter {
    override val service = OnlineService.YOUTUBE
    override val capabilities = setOf(CatalogCapability.SEARCH)

    override suspend fun search(terms: String): List<OnlineRecording> {
        val valid = musicSearchTerms(terms) ?: throw CatalogIssue("Confira os termos da pesquisa.")
        return read(URI(service.externalSearchUrl(valid)), ::publicYouTubeResults)
    }

    suspend fun downloads(page: MusicPage): ChannelLinks {
        val video = page.publicYouTubeVideo() ?: throw CatalogIssue("Use um link de vídeo do YouTube.")
        return read(URI(video.url)) { publicChannelLinks(it, video) }
    }

    // Requests only go to one of the two canonical pages built above. No follow-up requests to
    // third parties, accounts, media or scripts, even when the site responds with a redirect.
    private suspend fun <T : Any> read(uri: URI, parse: (Document) -> T): T = withContext(Dispatchers.IO) {
        require(uri.scheme == "https" && uri.rawAuthority == service.host && uri.path in setOf("/results", "/watch"))
        try {
            withTimeoutOrNull(22_000) {
                checkAccess()
                val connection = open(uri)
                val html = try {
                    connection.connectTimeout = 8_000
                    connection.readTimeout = 10_000
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("Accept", "text/html")
                    connection.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9")
                    connection.setRequestProperty("User-Agent", "Ouvira/1.0")
                    coroutineContext.ensureActive()
                    checkAccess()
                    val response = connection.responseCode
                    if (response == 429) throw CatalogIssue("O YouTube limitou as consultas. Tente mais tarde.")
                    val type = connection.getHeaderField("Content-Type")?.substringBefore(';')?.trim()
                    if (response != 200 || !type.equals("text/html", true) || connection.contentLengthLong > MAX_YOUTUBE_HTML)
                        throw CatalogIssue(UNSUPPORTED)
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    connection.inputStream.use { input ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (bytes.size() + count > MAX_YOUTUBE_HTML) throw CatalogIssue(UNSUPPORTED)
                            bytes.write(buffer, 0, count)
                        }
                    }
                    bytes.toString("UTF-8")
                } finally {
                    connection.disconnect()
                }
                coroutineContext.ensureActive()
                checkAccess()
                val document = Jsoup.parse(html, uri.toASCIIString(), Parser.htmlParser().setMaxDepth(80))
                parse(document).also { checkAccess() }
            } ?: throw CatalogIssue("A consulta ao YouTube demorou. Tente novamente.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogIssue) {
            throw e
        } catch (_: IOException) {
            throw CatalogIssue("Não foi possível consultar o YouTube. Confira a conexão.")
        } catch (_: Exception) {
            throw CatalogIssue(UNSUPPORTED)
        }
    }
}

// Read the static JSON that describes the visible page. Never execute Javascript or parse a player response.
private val initialData = Regex("""^\s*var\s+ytInitialData\s*=\s*""")
private fun Document.pageContents(): JsonObject? {
    for (node in select("script:not([src])")) {
        val data = node.data()
        val start = initialData.find(data)?.range?.last?.plus(1) ?: continue
        val json = data.substring(start).trim().removeSuffix(";").trimEnd()
        if (json.startsWith('{') && json.endsWith('}')) return JsonParser.`object`().from(json)["contents"] as? JsonObject
    }
    return null
}

private fun JsonObject.objects(key: String): Sequence<JsonObject> =
    getArray(key).asSequence().filterIsInstance<JsonObject>()

private fun JsonObject.visibleText(): String =
    (getString("simpleText") ?: objects("runs").joinToString("") { it.getString("text").orEmpty() }).trim()

internal fun publicYouTubeResults(document: Document): List<OnlineRecording> {
    val contents = document.pageContents() ?: throw CatalogIssue(UNSUPPORTED)
    val sections = contents.getObject("twoColumnSearchResultsRenderer").getObject("primaryContents")
        .getObject("sectionListRenderer").objects("contents")
    val items = sections.flatMap {
        it.getObject("itemSectionRenderer").objects("contents")
    }
    val videos = items.mapNotNull { it["videoRenderer"] as? JsonObject }.mapNotNull(::newPipeRecording)
        .distinctBy { it.id }.take(MAX_RESULTS).toList()
    if (videos.isEmpty() && items.none { it.has("messageRenderer") || it.has("backgroundPromoRenderer") })
        throw CatalogIssue(UNSUPPORTED)
    return videos
}

internal fun publicChannelLinks(document: Document, video: MusicPage): ChannelLinks {
    val source = video.publicYouTubeVideo() ?: throw CatalogIssue(UNSUPPORTED)
    // Resolve site-relative references against the video we requested, ignoring any HTML base tag.
    for (node in document.select("head link[rel=canonical], head meta[property=og:url]")) {
        val raw = node.attr(if (node.normalName() == "link") "href" else "content").trim()
        val url = if (raw.startsWith("/watch?")) "https://www.youtube.com$raw" else raw
        if (musicPage(url)?.publicYouTubeVideo() != source)
            throw CatalogIssue("Não foi possível confirmar o vídeo. Tente novamente ou abra no YouTube.")
    }
    val details = document.pageContents()?.getObject("twoColumnWatchNextResults")
        ?.getObject("results")?.getObject("results")?.objects("contents")
        ?.firstNotNullOfOrNull { it["videoSecondaryInfoRenderer"] as? JsonObject }
    val title = document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty().take(160)
    val description = details?.getObject("attributedDescription")?.getString("content")
        ?: details?.getObject("description")?.visibleText()?.takeIf { it.isNotEmpty() }
        ?: document.selectFirst("meta[name=description]")?.attr("content")
        ?: throw CatalogIssue(UNSUPPORTED)
    return ChannelLinks(title, publishedDownloads(description))
}
