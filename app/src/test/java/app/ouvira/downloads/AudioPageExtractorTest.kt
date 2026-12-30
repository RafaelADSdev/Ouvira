package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

class AudioPageExtractorTest {
    private val page = URI("https://studio.example.invalid/musicas/disco")
    private val access = MusicSearchAccess("principal", 7, false)
    private fun parse(text: String, type: String = "text/html") =
        extractPageAudio(page, text.toByteArray(), type)

    @Test fun readsNamedDownloadsRelativeUrlsFormatsAndSizesWithoutDuplicates() {
        val options = parse("""
            <base href="/arquivos/">
            <a download="Primeira &amp; última.flac" href="A%20B.FLAC?i=1&amp;t=xyz">Baixar</a>
            <a href="/arquivos/A%20B.FLAC?i=1&amp;t=xyz" download>outra vez</a>
            <a href="//cdn.example.invalid/segundo.mp3" aria-label="Download MP3"><svg/></a>
            <a download href="audio?id=3" type="Audio/ogg">Pôr do sol</a>
            <link rel="enclosure" length="1200" type="audio/wav" href="/amostra">
        """)
        assertEquals(listOf("flac", "mp3", "ogg", "wav"), options.map { it.extension })
        assertEquals("Primeira & última", options.first().title)
        assertEquals("https://studio.example.invalid/arquivos/A%20B.FLAC?i=1&t=xyz", options.first().url.toString())
        assertEquals("cdn.example.invalid", options[1].url.host)
        assertEquals("segundo", options[1].title)
        assertEquals("Pôr do sol", options[2].title)
        assertEquals(1200L, options[3].bytes)
    }

    @Test fun readsFeedEnclosuresButIgnoresNavigationAndOversizedFiles() {
        val rss = parse("""
            <rss><channel><title>Canal</title>
              <item><title><![CDATA[Dia 1 & 2]]></title><enclosure type="audio/mpeg" length="120" url="1.mp3"/></item>
              <item><title>Grande</title><enclosure type="audio/mpeg" length="209715201" url="2.mp3"/></item>
              <item><title>Vídeo</title><enclosure type="video/mp4" url="clip.mp3"/></item>
            </channel></rss>
        ""","application/rss+xml; charset=UTF-8").single()
        assertEquals("Dia 1 & 2", rss.title)
        assertEquals(120L, rss.bytes)
        val atom = parse("""
            <feed xmlns="http://www.w3.org/2005/Atom">
             <entry><title>Episódio</title><link rel="alternate" href="link.mp3"/>
             <link rel="enclosure" type="audio/mp4" href="https://media.example.invalid/f?token=x"/></entry>
            </feed>
        """, "application/atom+xml").single()
        assertEquals("m4a", atom.extension)
        assertEquals("Episódio", atom.title)
    }

    @Test fun excludesPlayerOnlyLinksScriptsCatalogsPrivateAddressesAndDisguisedFiles() {
        val unsafe = listOf("http://studio.example.invalid/a.mp3", "https://user:pass@studio.example.invalid/a.mp3",
            "https://localhost/a.mp3", "https://router.local/a.mp3", "https://127.0.0.1/private.mp3",
            "https://[::1]/private.mp3", "https://example.invalid:8080/a.mp3", "data:audio/wav,123",
            "https://www.youtube.com/a.mp3","https://music.youtube.com/a.mp3","https://open.spotify.com/track/a.mp3",
            "https://external.scdn.co/a.mp3", "https://cdn.googlevideo.com/v", "https://spotify.link/a",
            "https://example.invalid/stream.m3u8?test=.mp3","https://example.invalid/stream.mpd", "javascript:foo()")
        unsafe.forEach { assertNull(it, extractionUrl(it)) }
        val links = unsafe.joinToString("") { """<a href="$it" download="audio.mp3"></a>""" }
        assertTrue(parse("""
            $links
            <script>let download="/secret.mp3"</script>
            <audio src="player.mp3"><source src="stream.ogg"></audio>
            <a href="/play.mp3">Ouvir</a>
            <div hidden><a download href="/hidden.mp3">Baixar</a></div>
            <template><a download href="/hidden2.mp3"></a></template>
            <a download type="text/html" href="/page.mp3">Baixar</a>
            <link rel="preload" as="audio" href="b.mp3">
        """).isEmpty())
    }

    @Test fun limitsResultsAndKeepsTheReviewedHostWhenBaseTriesToChangeIt() {
        val files = (1..90).joinToString("") { """<a download href="$it.wav">Teste $it</a>""" }
        val choices = parse("""<base href="https://other.example.invalid/not-here/">$files""")
        assertEquals(MAX_AUDIO_OPTIONS, choices.size)
        assertTrue(choices.all { it.url.host == page.host })
        assertEquals("https://studio.example.invalid/musicas/disco?k=1",page.resolveOffer("?k=1")?.toString())
    }

    @Test fun keepsTemporaryLinksInMemoryAndValidatesTheSelectedResource() {
        val item = parse("""<a download="Mar.wav" href="/baixar?signature=private">Baixar</a>""").single()
        val picked = ReviewedAudio(item, access)
        val queued = personalRequest(item.url, "dest", 192, reviewed = picked)
        assertEquals("", queued.address)
        assertEquals("Mar", queued.title)
        assertFalse(queued.toString().contains("private"))
        assertThrows(IllegalArgumentException::class.java) { personalRequest(item.url, "dest", 192) }
        assertThrows(IllegalArgumentException::class.java) {
            personalRequest(page.resolve("outro.mp3"), "dest", 192, reviewed = picked)
        }
        assertThrows(IllegalArgumentException::class.java) {
            personalRequest(item.url, "dest", 192, reviewed = ReviewedAudio(item, access.copy(isProtected = true)))
        }
    }

    @Test fun acceptsExplicitFormatOnAnImageButtonButNeverGuessesAnUnspecifiedFileType() {
        val option = parse("""
            <a href="/d?id=1"><img alt="Baixar MP3"></a>
            <a download href="/d?id=2">Baixar</a>
            <a href="/d?id=3">Ouvir MP3</a>
        """).single()
        assertEquals("mp3",option.extension)
        assertEquals("id=1",option.url.query)
    }

    @Test fun inspectsOnlyThePageAndSameSiteRedirects() = runBlocking {
        val target = page.resolve("album/")
        val redirect = Response(status = 302, headers = mapOf("Location" to "album/"))
        val response = Response(body = """<a download href="https://cdn.example.invalid/download.mp3">Música</a>""")
        val opened = mutableListOf<URI>()
        val item = findPageAudio(page, {}) {
            opened.add(it)
            if (it == page) redirect else response
        }.single()
        assertEquals("cdn.example.invalid", item.url.host)
        assertEquals(listOf(page,target), opened)
        assertTrue(redirect.disconnected && response.disconnected)
        assertFalse(redirect.instanceFollowRedirects)
        assertFalse(response.useCaches)
        assertFalse(redirect.readBody)
    }

    @Test fun staticPlaylistListsWholeFilesWithoutFetchingThem() = runBlocking {
        val link = page.resolve("disco.m3u")
        val response = Response(headers = mapOf("Content-Type" to "application/x-mpegurl"), body = """
            #EXTM3U
            #EXTINF:127,Faixa A
            audio/a.flac
            audio/a.flac
            http://example.invalid/audio/b.mp3
            #EXTINF:159,Faixa B
            https://cdn.example.invalid/audio/b.mp3
            stream.m3u8
        """.trimIndent())
        val offers = findPageAudio(link, {}) { url -> assertEquals(link, url); response }
        assertEquals(listOf("Faixa A", "Faixa B"), offers.map { it.title })
        assertEquals(listOf(127_000L, 159_000L), offers.map { it.duration })
        assertEquals("https://studio.example.invalid/musicas/audio/a.flac", offers.first().url.toString())
        assertTrue(extractPlaylistAudio(link, "#EXTM3U\n#EXT-X-VERSION:3\na.mp3".toByteArray()).isEmpty())
    }

    @Test fun anAttachmentIsOfferedWithoutConsumingTheAudioAndInlineMediaIsIgnored() = runBlocking {
        val response = Response(headers = mapOf("Content-Type" to "audio/mpeg", "Content-Length" to "3000000",
            "Content-Disposition" to "attachment; filename=\"Amostra.mp3\""))
        val selected = findPageAudio(page, {}) { response }.single()
        assertEquals("Amostra", selected.title)
        assertEquals(3000000L, selected.bytes)
        assertFalse(response.readBody)
        assertEquals("", personalRequest(page, "dest", 0, reviewed = ReviewedAudio(selected, access)).address)
        val inline = Response(headers = mapOf("Content-Type" to "audio/mpeg"))
        failsSafely { findPageAudio(page, {}) { inline } }
        assertFalse(inline.readBody)
    }

    @Test fun refusesCrossSiteRedirectsAndExcessivePayloadsIncludingWithoutLength() = runBlocking {
        for (location in listOf("https://www.youtube.com/watch?v=abc","https://other.example.invalid/album",
                "http://studio.example.invalid","https://127.0.0.1/")) {
            var calls = 0
            val response = Response(status = 302, headers = mapOf("Location" to location))
            failsSafely { findPageAudio(page, {}) { calls++; response } }
            assertEquals(1, calls)
            assertTrue(response.disconnected)
        }
        val huge = Response(headers = mapOf("Content-Length" to "999999999"))
        failsSafely { findPageAudio(page, {}) { huge } }
        assertFalse(huge.readBody)
        val chunked = Response(body = "X".repeat(MAX_PAGE_BYTES + 1))
        failsSafely { findPageAudio(page, {}) { chunked } }
        assertTrue(chunked.disconnected)
    }

    @Test fun sanitizesNetworkErrorsAndPropagatesCancellation() = runBlocking {
        failsSafely { findPageAudio(page, {}) { throw IOException("secretException ?signature=private") } }
        val response = Response()
        var checks = 0
        try {
            findPageAudio(page, { if (++checks > 1) throw CancellationException() }) { response }
            fail()
        } catch (_: CancellationException) {
            assertTrue(response.disconnected)
            assertFalse(response.readBody)
        }
    }

    private suspend fun failsSafely(block: suspend () -> Unit) {
        try {
            block()
            fail("Esperava falha na análise")
        } catch (e: PersonalSourceException) {
            assertFalse(e.message.orEmpty().contains("private"))
            assertFalse(e.message.orEmpty().contains("secretException"))
        }
    }

    private inner class Response(
        private val status: Int = 200, private val body: String = "",
        private val headers: Map<String, String> = emptyMap()
    ) : HttpURLConnection(page.toURL()) {
        var disconnected = false
        var readBody = false
        override fun connect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun disconnect() { disconnected = true }
        override fun getHeaderField(name: String) = headers[name] ?: if (name == "Content-Type") "text/html" else null
        override fun getInputStream(): ByteArrayInputStream {
            readBody = true
            return ByteArrayInputStream(body.toByteArray())
        }
    }
}
