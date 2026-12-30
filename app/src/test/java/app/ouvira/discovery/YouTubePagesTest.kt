package app.ouvira

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URI

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class YouTubePagesTest {
    private val owner = MusicSearchAccess("profile", 1, false)
    private val video = musicPage("https://www.youtube.com/watch?v=Exemplo1234")!!
    private val search = OnlineService.YOUTUBE
    private val result = """{"videoRenderer":{"videoId":"Exemplo1234","title":{"runs":[{"text":"A "},{"text":"faixa"}]},"ownerText":{"runs":[{"text":"Canal"}]}}}"""

    private fun page(contents: String) =
        """<html><head><meta property="og:title" content="Meu vídeo"></head>
           <body><script>var ytInitialData = {"contents":$contents};</script></body></html>"""
    private fun results(items: String) = page("""{"twoColumnSearchResultsRenderer":{"primaryContents":{
        "sectionListRenderer":{"contents":[{"itemSectionRenderer":{"contents":[$items]}}]}}}}""")
    private fun watch(description: String) = page("""{"twoColumnWatchNextResults":{"results":{"results":{"contents":[
        {"videoSecondaryInfoRenderer":{"attributedDescription":{"content":${JSONObject.quote(description)}}}},
        {"commentRenderer":{"contentText":"Baixar https://unrelated.example/comment.mp3"}}]}}}}""")

    internal class Reply(
        val body: String, val code: Int = 200, val mime: String = "text/html; charset=UTF-8",
        val bytes: Long = -1
    ) : HttpURLConnection(URI("https://www.youtube.com").toURL()) {
        var closed = false
        var opened = false
        override fun connect() {}
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getHeaderField(name: String?) = if (name == "Content-Type") mime else null
        override fun getContentLengthLong() = bytes
        override fun getResponseCode() = code
        override fun getInputStream() = body.byteInputStream().also { opened = true }
    }

    @Test fun publicSearchOnlyReadsVisibleVideoRowsAndSendsNoCredentials() = runBlocking {
        val reply = Reply(results("""$result,$result,${result.replace("Exemplo1234","bad/id")},
            {"adSlotRenderer":$result},{"playlistRenderer":{"title":{"simpleText":"não é um vídeo"}}}"""))
        val requests = mutableListOf<URI>()
        val web = YouTubePages({}) { requests.add(it); reply }
        val catalog = productionOnlineCatalog(publicSearch = web)
        assertTrue(catalog.canSearch(search))
        assertFalse(catalog.canSearch(OnlineService.YOUTUBE_MUSIC))
        assertFalse(catalog.canIdentifyLink(search))
        assertFalse(catalog.canExport(search))
        val found = catalog.search(search, "Canção & voz", owner) { owner } as OnlineSearchOutcome.Results
        val item = found.items.single()
        assertEquals("A faixa", item.title)
        assertEquals("Canal", item.artist)
        assertEquals(video.url, item.pageUrl)
        assertFalse(catalog.canOfferDownload(item))
        assertEquals("https://www.youtube.com/results?search_query=Can%C3%A7%C3%A3o%20%26%20voz", requests.single().toString())
        assertNull(reply.getRequestProperty("Authorization"))
        assertNull(reply.getRequestProperty("Cookie"))
        assertFalse(reply.instanceFollowRedirects)
        assertFalse(reply.useCaches)
        assertTrue(reply.closed)
    }

    @Test fun publicSearchDistinguishesNoMatchesFromPageChanges() {
        assertTrue(publicYouTubeResults(Jsoup.parse(results("""{"messageRenderer":{}}"""))).isEmpty())
        for (html in listOf("<html>login</html>", results("""{"newRenderer":{}}"""),
                """<script src="x">var ytInitialData = {};</script>""")) {
            assertThrows(CatalogIssue::class.java) { publicYouTubeResults(Jsoup.parse(html)) }
        }
        val rows = (1..25).joinToString(",") { result.replace("Exemplo1234", "Example" + it.toString().padStart(4, '0')) }
        assertEquals(20, publicYouTubeResults(Jsoup.parse(results(rows))).size)
    }

    @Test fun onlineCatalogUsesNewPipeDurationAndFiltersUnavailableVideosBeforeShowingResults() = runBlocking {
        val timed = result.replace(""""ownerText"""", """"lengthText":{"simpleText":"4:17"},"ownerText"""")
        val deleted = """{"videoRenderer":{"videoId":"Deleted0001","title":{"simpleText":"[Deleted video]"}}}"""
        val broken = """{"videoRenderer":{"videoId":"Missing0001"}}"""
        val reply = Reply(results("$deleted,$broken,$timed"))
        var requests = 0
        val catalog = productionOnlineCatalog(publicSearch = YouTubePages({}) { requests++; reply })
        val found = catalog.search(search, "Teste", owner) { owner } as OnlineSearchOutcome.Results
        val item = found.items.single()
        assertEquals("Exemplo1234", item.id)
        assertEquals(257_000L, item.durationMs)
        assertEquals(1, requests)
        assertFalse(catalog.canOfferDownload(item))
    }

    @Test fun explicitSessionHasPriorityAndNeverFallsBackToAnotherService() = runBlocking {
        val session = object : OnlineCatalogAdapter {
            override val service = OnlineService.YOUTUBE
            override val capabilities = setOf(CatalogCapability.SEARCH, CatalogCapability.IDENTIFY_LINK)
            override suspend fun search(terms: String): List<OnlineRecording> = throw CatalogIssue("Sessão expirada")
        }
        val web = YouTubePages({}) { throw AssertionError("Unexpected second search") }
        val catalog = productionOnlineCatalog(connected = listOf(session), publicSearch = web)
        assertTrue(catalog.canIdentifyLink(search))
        val result = catalog.search(search, "Exemplo", owner) { owner }
        assertEquals("Sessão expirada", (result as OnlineSearchOutcome.Unavailable).message)
        assertFalse(catalog.canExport(search))
    }

    @Test fun onlyAnExplicitChannelOfferIsConsideredAndNoFileOrSiteIsContacted() = runBlocking {
        val reply = Reply(watch("""Download Android Studio → https://software.example/android
            |Baixe a música em MP3
            |https://artist.example/Musica.mp3?ref=private
            |Download: https://artist.example/Musica.mp3?ref=private
            |Download da faixa → https://label.example/page
            |Não baixar: https://artist.example/no.wav""".trimMargin()))
        val requests = mutableListOf<URI>()
        val web = YouTubePages({}) { requests.add(it); reply }
        val shared = musicPage("Nota privada https://youtu.be/Exemplo1234?si=secret&list=x")!!
        val catalog = productionOnlineCatalog(publicSearch = web)
        assertTrue(catalog.inspectMusicPage(shared, OnlineEntry.SHARED_LINK, owner) { owner } is OnlineLinkOutcome.ServiceNotEnabled)
        assertTrue(requests.isEmpty())
        val found = web.downloads(shared)
        assertEquals("Meu vídeo", found.title)
        assertEquals(listOf(video.url), requests.map { it.toString() })
        assertEquals(listOf("artist.example", "label.example"), found.files.map { it.url.host })
        val first = found.files.first()
        assertEquals("MP3 · Musica", first.label)
        val file = ReviewedChannelLink(first, owner).direct!!
        assertEquals(owner, file.access)
        assertEquals("", personalRequest(first.url, "folder", 0, reviewed = file).address)
        assertNull(ReviewedChannelLink(found.files.last(), owner).direct)
        assertTrue(reply.closed)
    }

    @Test fun ignoresUnrelatedLinksAndUnsafeAddresses() {
        val ignored = listOf(
            "https://artist.example/download.mp3", "Apoie https://artist.example/audio.mp3",
            "Download Android Studio → https://developer.example/studio", "Baixe o aplicativo https://example.org/app",
            "Baixar áudio https://example.org/file.mp3…", "download https://example.org/track...",
            "Download https://a.example/1.mp3 https://b.example/2.mp3", "Baixar\n\nhttps://a.example/1.mp3",
            "Download https://127.0.0.1/private.mp3", "Baixar música https://internal.local/music",
            "Download https://www.youtube.com/watch?v=Exemplo1234", "Download https://open.spotify.com/export",
            "download https://cdn.googlevideo.com/file.mp3", "Baixar áudio https://site.example/file.m3u8",
            "download https://site.example/file.apk", "download https://site.example/file.mp4",
            "Baixar http://artist.example/1.mp3", "Baixar https://user@artist.example/file.mp3",
            "Baixar https://example.org:55/file.mp3", "No download https://artist.example/1.mp3"
        )
        ignored.forEach { assertTrue(it, publishedDownloads(it).isEmpty()) }
        assertEquals(10, publishedDownloads((1..15).joinToString("\n") { "Baixe https://artist.example/$it.flac" }).size)
    }

    @Test fun acceptsOnlyTheCurrentVideoDescriptionAndNeverEmbeddedMedia() {
        val html = """<head><link rel="canonical" href="${video.url}">
            <meta name="description" content="Download gratuito https://creator.example/track"></head>
            <script>var other = "Download https://creator.example/not.mp3";</script>
            <audio src="https://creator.example/embedded.mp3"></audio>"""
        val found = publicChannelLinks(Jsoup.parse(html), video)
        assertEquals("/track", found.files.single().url.path)
        assertEquals(1, publicChannelLinks(Jsoup.parse(html.replace("https://www.youtube.com", "")), video).files.size)
        val mismatch = html.replace("</head>", """<meta property="og:url" content="/watch?v=Another0001"></head>""")
        assertThrows(CatalogIssue::class.java) { publicChannelLinks(Jsoup.parse(mismatch), video) }
        assertThrows(CatalogIssue::class.java) {
            publicChannelLinks(Jsoup.parse(html.replace("Exemplo1234", "Another0001")), video)
        }
        assertTrue(publicChannelLinks(Jsoup.parse(watch("Vídeo sem links")), video).files.isEmpty())
    }

    @Test fun refusesOtherServicesInvalidInputAndRestrictedProfilesBeforeContact() = runBlocking {
        val web = YouTubePages({}) { error("Nenhuma requisição permitida") }
        val catalog = productionOnlineCatalog(publicSearch = web)
        val restricted = owner.copy(isProtected = true)
        assertTrue(catalog.search(search, "Busca", restricted) { restricted } is OnlineSearchOutcome.AccessDenied)
        assertTrue(catalog.search(search, "https://example.org", owner) { owner } is OnlineSearchOutcome.InvalidTerms)
        assertTrue(catalog.search(search, "Teste", owner) { owner.copy(revision = 5) } is OnlineSearchOutcome.AccessChanged)
        assertTrue(catalog.search(OnlineService.SPOTIFY, "Teste", owner) { owner } is OnlineSearchOutcome.ServiceNotEnabled)
        assertEquals(video, musicPage("https://youtube.com/shorts/Exemplo1234?si=foo")!!.publicYouTubeVideo())
        val invalid = listOf(video.copy(url = "https://evil.example/watch?v=Exemplo1234"),
            musicPage("https://youtube.com/playlist?list=123")!!,
            musicPage("https://youtube.com/watch?v=Exemplo1234&v=Another0001")!!)
        invalid.forEach { assertNull(it.publicYouTubeVideo()) }
        assertEquals(video, musicPage("https://music.youtube.com/watch?v=Exemplo1234&list=abc")!!.publicYouTubeVideo())
    }

    @Test fun rejectsRedirectsLimitsWrongMimeAndOversizedResponsesWithoutOpeningTheBody() {
        for (reply in listOf(Reply("secret", 302), Reply("secret", 429), Reply("secret", mime = "audio/mpeg"),
            Reply("secret", bytes = 4L * 1024 * 1024 + 1))) {
            val problem = assertThrows(CatalogIssue::class.java) {
                runBlocking { YouTubePages({}) { reply }.downloads(video) }
            }
            assertFalse(problem.explanation.contains("secret"))
            assertTrue(reply.closed)
            assertFalse(reply.opened)
        }
    }

    @Test fun unannouncedOversizeBodyAndMalformedDataAreRejectedAndClosed() {
        for (reply in listOf(Reply("x".repeat(4 * 1024 * 1024 + 1)), Reply("<script>var ytInitialData = {error:};</script>"))) {
            assertThrows(CatalogIssue::class.java) {
                runBlocking { YouTubePages({}) { reply }.search("Teste") }
            }
            assertTrue(reply.opened)
            assertTrue(reply.closed)
        }
    }

    @Test fun changesToProfileDiscardTheResponseAndCredentialsNeverReachErrors() {
        val reply = Reply(results(result))
        val web = YouTubePages({ if (reply.closed) throw CatalogIssue("Acesso mudou") }) { reply }
        val error = assertThrows(CatalogIssue::class.java) { runBlocking { web.search("Exemplo") } }
        assertEquals("Acesso mudou", error.explanation)
        val failure = YouTubePages({}) { throw java.io.IOException("token=private") }
        val safe = assertThrows(CatalogIssue::class.java) { runBlocking { failure.downloads(video) } }
        assertFalse(safe.explanation.contains("private"))
    }
}
