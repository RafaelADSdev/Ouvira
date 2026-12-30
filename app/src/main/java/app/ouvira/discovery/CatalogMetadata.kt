package app.ouvira

import android.net.Uri
import android.text.Html
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.time.Duration
import javax.net.ssl.HttpsURLConnection

/** Messages are local. Response bodies and credentials must never enter notices or logs. */
internal class CatalogIssue(val explanation: String) : Exception(explanation)

internal fun interface CatalogJson {
    suspend fun read(request: Uri, bearer: String?): JSONObject
}

private const val MAX_CATALOG_RESPONSE = 512 * 1024

internal object CatalogNetwork : CatalogJson {
    override suspend fun read(request: Uri, bearer: String?): JSONObject = withContext(Dispatchers.IO) {
        val url = URL(request.toString())
        require(url.protocol == "https" && url.port == -1 && url.userInfo == null)
        require(when (url.host) {
            "youtube.googleapis.com", "api.spotify.com" -> !bearer.isNullOrBlank()
            "open.spotify.com" -> bearer == null && url.path == "/oembed"
            else -> false
        })
        currentCoroutineContext().ensureActive()
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            if (bearer != null) connection.setRequestProperty("Authorization", "Bearer $bearer")
            when (connection.responseCode) {
                200 -> Unit
                401 -> throw CatalogIssue("A sessão expirou. Desconecte o serviço e conecte de novo.")
                403 -> throw CatalogIssue("O serviço não liberou esta consulta para o aplicativo ou para a conta.")
                404 -> throw CatalogIssue("O serviço não encontrou esta gravação.")
                429 -> throw CatalogIssue("O serviço atingiu o limite de consultas. Tente de novo mais tarde.")
                else -> throw CatalogIssue("O serviço não conseguiu atender à consulta.")
            }
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val block = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(block)
                    if (count < 0) break
                    if (bytes.size() + count > MAX_CATALOG_RESPONSE) {
                        throw CatalogIssue("A resposta do catálogo excedeu o tamanho esperado.")
                    }
                    bytes.write(block, 0, count)
                }
            }
            JSONObject(bytes.toString("UTF-8"))
        } catch (_: IOException) {
            throw IOException("Conexão interrompida.")
        } finally {
            connection.disconnect()
        }
    }
}

private fun JSONArray?.rows(): List<JSONObject> {
    val items = this ?: return emptyList()
    return (0 until minOf(items.length(), 10)).mapNotNull { items.optJSONObject(it) }
}

private fun JSONObject.text(key: String): String =
    (opt(key) as? String)?.trim()?.take(300).orEmpty()

private fun MusicPage.trackPage(service: OnlineService): MusicPage? {
    val verified = musicPage(url)?.takeIf { it.service == service.label && it.service == this.service }
    return verified?.catalogLink()?.takeIf { it.kind == OnlineItemKind.TRACK }?.page
}

internal class YouTubeMetadata(private val bearer: String, private val json: CatalogJson = CatalogNetwork) :
    OnlineCatalogAdapter {
    override val service = OnlineService.YOUTUBE
    override val capabilities = setOf(CatalogCapability.SEARCH, CatalogCapability.IDENTIFY_LINK)

    private fun request(method: String) = Uri.parse("https://youtube.googleapis.com/youtube/v3/$method").buildUpon()

    override suspend fun search(terms: String): List<OnlineRecording> {
        val query = request("search").appendQueryParameter("part", "snippet")
            .appendQueryParameter("type", "video").appendQueryParameter("maxResults", "10")
            .appendQueryParameter("q", terms).build()
        return json.read(query, bearer).optJSONArray("items").rows().mapNotNull { item ->
            video(item, item.optJSONObject("id")?.text("videoId").orEmpty(), escaped = true)
        }
    }

    override suspend fun identifyLink(page: MusicPage): OnlineLinkMatch {
        val id = page.trackPage(service)?.url?.substringAfter("watch?v=")
            ?: return OnlineLinkMatch.Unavailable("Use o link de um vídeo do YouTube.")
        val query = request("videos").appendQueryParameter("part", "snippet,contentDetails")
            .appendQueryParameter("id", id).build()
        val match = json.read(query, bearer).optJSONArray("items").rows().singleOrNull { it.text("id") == id }
        val recording = match?.let { video(it, id, escaped = false) }
            ?: return OnlineLinkMatch.Unavailable("O YouTube não encontrou este vídeo.")
        return OnlineLinkMatch.Track(recording)
    }

    private fun video(item: JSONObject, id: String, escaped: Boolean): OnlineRecording? {
        if (!id.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
        val snippet = item.optJSONObject("snippet") ?: return null
        val raw = snippet.text("title").ifBlank { return null }
        val title = if (escaped) Html.fromHtml(raw, Html.FROM_HTML_MODE_COMPACT).toString() else raw
        val duration = item.optJSONObject("contentDetails")?.text("duration")
            ?.let { runCatching { Duration.parse(it).toMillis() }.getOrNull() } ?: 0L
        return OnlineRecording(service, id, title, snippet.text("channelTitle"), durationMs = duration,
            pageUrl = "https://www.youtube.com/watch?v=$id")
    }
}

internal class SpotifyMetadata(private val bearer: String, private val json: CatalogJson = CatalogNetwork) :
    OnlineCatalogAdapter {
    override val service = OnlineService.SPOTIFY
    override val capabilities = setOf(CatalogCapability.SEARCH, CatalogCapability.IDENTIFY_LINK)

    override suspend fun search(terms: String): List<OnlineRecording> {
        val query = Uri.parse("https://api.spotify.com/v1/search").buildUpon()
            .appendQueryParameter("q", terms).appendQueryParameter("type", "track")
            .appendQueryParameter("limit", "10").build()
        return json.read(query, bearer).optJSONObject("tracks")?.optJSONArray("items").rows().mapNotNull(::track)
    }

    override suspend fun identifyLink(page: MusicPage): OnlineLinkMatch {
        val id = page.trackPage(service)?.url?.substringAfterLast('/')
            ?: return OnlineLinkMatch.Unavailable("Use o link completo da faixa no Spotify.")
        val response = json.read(Uri.parse("https://api.spotify.com/v1/tracks/$id"), bearer)
        val item = track(response)?.takeIf { it.id == id }
            ?: return OnlineLinkMatch.Unavailable("O Spotify não confirmou esta faixa.")
        return OnlineLinkMatch.Track(item)
    }

    private fun track(item: JSONObject): OnlineRecording? {
        val id = item.text("id")
        if (!id.matches(Regex("[A-Za-z0-9]{22}")) || item.text("type") != "track") return null
        val artists = item.optJSONArray("artists").rows().map { it.text("name") }.filter { it.isNotBlank() }
        return OnlineRecording(service, id, item.text("name").ifBlank { return null }, artists.joinToString(", "),
            album = item.optJSONObject("album")?.text("name").orEmpty(),
            durationMs = item.optLong("duration_ms").coerceAtLeast(0),
            pageUrl = "https://open.spotify.com/track/$id")
    }
}

// Explicit link preview when this installation has no Spotify client id. Ignore embedded HTML and media.
internal suspend fun spotifyLinkTitle(page: MusicPage, json: CatalogJson = CatalogNetwork): String? {
    val target = page.trackPage(OnlineService.SPOTIFY) ?: return null
    val query = Uri.parse("https://open.spotify.com/oembed").buildUpon()
        .appendQueryParameter("url", target.url).build()
    val response = json.read(query, null)
    if (!response.text("provider_name").equals("Spotify", true)) return null
    return response.text("title").ifBlank { null }
}
