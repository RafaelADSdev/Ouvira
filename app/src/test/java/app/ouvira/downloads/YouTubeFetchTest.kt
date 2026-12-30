package app.ouvira

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.ItagItem
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

class YouTubeFetchTest {
    @get:Rule val temporary = TemporaryFolder()
    private val url = URI("https://r1.googlevideo.com/videoplayback?sig=segredo")
    private val video = VideoPart(url, "video 140 lmt=1", "audio/mp4")
    private val source = ByteArray(1000) { (it % 251).toByte() }
    private val ranges = mutableListOf<String>()

    private inner class Block(
        private val status: Int = 206, private val type: String = "audio/mp4", private val cut: Int = 0, private val shift: Int = 0
    ) : HttpURLConnection(URL("https://example.invalid")) {
        private var start = 0
        private var end = 0
        override fun setRequestProperty(key: String, value: String) {
            if (key != "Range") return
            ranges += value
            val (first, last) = value.removePrefix("bytes=").split('-').map { it.toInt() }
            start = first
            end = minOf(last, source.size - 1)
        }
        override fun getResponseCode() = status
        override fun getContentType() = type
        override fun getHeaderField(name: String) =
            if (name == "Content-Range") "bytes ${start + shift}-$end/${source.size}" else null
        override fun getInputStream() = source.copyOfRange(start, end + 1 - cut).inputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    private suspend fun fetch(folder: File, item: VideoPart = video, open: (URI) -> HttpURLConnection) =
        fetchVideoBlocks(item, folder, {}, {}, open, { Long.MAX_VALUE }, 400)

    private fun failure(folder: File = temporary.newFolder(), open: (URI) -> HttpURLConnection): IOException = runBlocking {
        try {
            fetch(folder, open = open)
        } catch (e: IOException) {
            assertFalse(e.message.orEmpty().contains("segredo"))
            return@runBlocking e
        }
        throw AssertionError("O download deveria falhar")
    }

    @Test fun joinsConsecutiveBlocks() = runBlocking {
        assertArrayEquals(source, fetch(temporary.newFolder()) { Block() }.readBytes())
        assertEquals(listOf("bytes=0-399", "bytes=400-799", "bytes=800-999"), ranges)
    }

    @Test fun continuesTheSameAudioAndRestartsWhenItChanged() = runBlocking {
        val folder = temporary.newFolder()
        assertFalse(failure(folder) { if (ranges.size == 0) Block() else Block(cut = 100) } is PersonalSourceException)
        ranges.clear()
        assertArrayEquals(source, fetch(folder) { Block() }.readBytes())
        assertEquals("bytes=700-999", ranges.single())
        ranges.clear()
        assertArrayEquals(source, fetch(folder, VideoPart(url, "video 140 lmt=2", "audio/mp4")) { Block() }.readBytes())
        assertEquals("bytes=0-399", ranges.first())
    }

    @Test fun expiredAddressRetriesButAnUnexpectedReplyDoesNot() {
        assertFalse(failure { Block(status = 403) } is PersonalSourceException)
        assertFalse(failure { throw IOException("$url") } is PersonalSourceException)
        assertTrue(failure { Block(type = "text/html") } is PersonalSourceException)
        assertTrue(failure { Block(shift = 1) } is PersonalSourceException)
    }

    @Test fun choosesTheOriginalAacTrack() {
        fun stream(id: String, format: MediaFormat, rate: Int, kind: AudioTrackType? = null) = AudioStream.Builder()
            .setId(id).setContent("https://r1.googlevideo.com/$id", true).setMediaFormat(format)
            .setAverageBitrate(rate).setAudioTrackType(kind).build()
        val options = listOf(stream("low", MediaFormat.M4A, 48), stream("best", MediaFormat.M4A, 128, AudioTrackType.ORIGINAL),
            stream("dub", MediaFormat.M4A, 256, AudioTrackType.DUBBED), stream("opus", MediaFormat.WEBMA_OPUS, 160))
        assertEquals("best", bestVideoAudio(options)?.id)
        assertNull(bestVideoAudio(options.takeLast(2)))
    }

    @Test fun choosesTheClosestCompatiblePicture() {
        fun stream(id: String, lines: Int, codec: String) = VideoStream.Builder().setId(id)
            .setContent("https://r1.googlevideo.com/$id", true).setMediaFormat(MediaFormat.MPEG_4).setIsVideoOnly(true)
            .setResolution("${lines}p").setItagItem(ItagItem(lines, ItagItem.ItagType.VIDEO_ONLY, MediaFormat.MPEG_4, "${lines}p")
                .apply { height = lines; setCodec(codec) }).build()
        val options = listOf(stream("small", 360, "avc1.4D401E"), stream("av1", 720, "av01.0.08M.08"),
            stream("medium", 480, "avc1.4D401F"), stream("full", 1080, "avc1.64002A"))
        assertEquals("medium", bestPicture(options, 720)?.id)
        assertEquals("full", bestPicture(options, 1080)?.id)
        assertEquals("small", bestPicture(options, 240)?.id)
        assertNull(bestPicture(options.filter { it.id == "av1" }, 720))
    }

    @Test fun mediaOnlyComesFromTheVideoHost() {
        assertNotNull(videoFileUrl(url.toString()))
        for (other in listOf("http://r1.googlevideo.com/a", "https://googlevideo.com.example.org/a",
            "https://a@r1.googlevideo.com/a", "https://127.0.0.1/a", "")) assertNull(videoFileUrl(other))
    }

    @Test fun nameKeepsTheArtistFormatOfTheLibrary() {
        assertEquals("Banda - Canção", videoTitle("Banda - Canção", "Canal"))
        assertEquals("Banda - Canção", videoTitle("Canção", "Banda - Topic"))
        assertEquals("Canção", videoTitle(" Canção ", ""))
    }

    @Test fun coverPrefersTheLargestThumbnailFromTheImageHosts() {
        fun image(url: String, height: Int, width: Int) = Image(url, height, width, Image.ResolutionLevel.UNKNOWN)
        val images = listOf(image("https://i.ytimg.com/vi/Exemplo1234/default.jpg", 90, 120),
            image("https://i.ytimg.com/vi_webp/Exemplo1234/sddefault.webp", 480, 640),
            image("https://example.org/capa.jpg", 1080, 1920), image("http://i.ytimg.com/vi/x/hq.jpg", 720, 1280))
        assertEquals(listOf("https://i.ytimg.com/vi_webp/Exemplo1234/sddefault.webp",
            "https://i.ytimg.com/vi/Exemplo1234/default.jpg", "https://i.ytimg.com/vi/Exemplo1234/maxresdefault.jpg",
            "https://i.ytimg.com/vi/Exemplo1234/hqdefault.jpg"), coverChoices(images, "Exemplo1234").map { it.toString() })
        assertEquals(2, coverChoices(emptyList(), "Exemplo1234").size)
        assertTrue(coverChoices(emptyList(), "../x").isEmpty())
        assertNotNull(coverUrl("https://lh3.googleusercontent.com/capa=w544"))
        assertNull(coverUrl("https://ytimg.com.example.org/a.jpg"))
    }

    @Test fun coverSkipsMissingThumbnailsAndNeverFailsTheDownload() = runBlocking {
        val picture = byteArrayOf(1, 2, 3)
        fun reply(status: Int, type: String, body: ByteArray = picture) = object : HttpURLConnection(URL("https://example.invalid")) {
            override fun getResponseCode() = status
            override fun getContentType() = type
            override fun getInputStream() = body.inputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
        val file = File(temporary.newFolder(), VIDEO_COVER)
        val choices = listOf(URI("https://i.ytimg.com/a"), URI("https://i.ytimg.com/b"), URI("https://i.ytimg.com/c"))
        val asked = mutableListOf<String>()
        assertTrue(fetchCover(choices, file, {}) {
            asked += it.path
            when (it.path) { "/a" -> reply(404, "image/jpeg"); "/b" -> reply(200, "text/html"); else -> reply(200, "image/jpeg") }
        })
        assertEquals(listOf("/a", "/b", "/c"), asked)
        assertArrayEquals(picture, file.readBytes())
        assertFalse(fetchCover(choices, file, {}) { throw IOException("sem rede") })
        assertFalse(file.exists())
        assertFalse(fetchCover(choices.take(1), file, {}) { reply(200, "image/jpeg", ByteArray(5 * 1024 * 1024)) })
    }

    @Test fun letterboxRowsAreLeftOutOfTheCover() {
        val width = 64
        val height = 48
        val black = 0xFF000000.toInt()
        fun picture(rows: IntRange) = IntArray(width * height) { if (it / width in rows) 0xFF3366CC.toInt() else black }
        assertEquals(6..41, pictureRows(picture(6..41), width, height))
        assertEquals(0 until height, pictureRows(IntArray(width * height) { black }, width, height))
        // A bar never takes more than a third of the height.
        assertEquals(10..31, pictureRows(picture(10..20), width, height))
    }

    @Test fun queueKeepsOnlyThePublicAddress() {
        val draft = YouTubeDraft(musicPage("https://youtu.be/Exemplo1234?si=private")!!, "Canção")
        val request = youTubeRequest(draft, "pasta", 320)
        assertEquals("https://www.youtube.com/watch?v=Exemplo1234", request.address)
        assertEquals("", request.service)
        assertEquals(draft.page.publicYouTubeVideo(), youTubeSource(request.address))
        assertNotEquals(request.sourceKey, youTubeRequest(draft, "pasta", 0).sourceKey)
        assertNull(youTubeSource("https://files.example.invalid/a.mp3"))
    }
}
