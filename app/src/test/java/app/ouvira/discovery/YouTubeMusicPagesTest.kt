package app.ouvira

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.IOException

class YouTubeMusicPagesTest {
    private val owner = MusicSearchAccess("local", 1, false)
    private fun item(url: String, name: String) = StreamInfoItem(0, url, name, StreamType.AUDIO_STREAM).apply {
        uploaderName = "Banda Fictícia"
        duration = 125
    }

    @Test fun songsKeepArtistDurationAndAValidAddress() = runBlocking {
        val music = YouTubeMusicPages({}) { terms ->
            assertEquals("Mar de vidro", terms)
            listOf(item("https://music.youtube.com/watch?v=Exemplo1234", "Mar de vidro"),
                item("https://music.youtube.com/watch?v=Exemplo1234", "Repetida"),
                item("https://evil.example/watch?v=Exemplo1235", "Outro site"))
        }
        val catalog = productionOnlineCatalog(musicSearch = music)
        val result = catalog.search(OnlineService.YOUTUBE_MUSIC, "Mar de vidro", owner) { owner }
        val song = (result as OnlineSearchOutcome.Results).items.single()
        assertEquals("Banda Fictícia", song.artist)
        assertEquals(125_000L, song.durationMs)
        assertEquals("https://www.youtube.com/watch?v=Exemplo1234", musicPage(song.pageUrl!!)!!.publicYouTubeVideo()!!.url)
    }

    @Test fun failuresAndLostAccessNeverExposeDetails() {
        val offline = assertThrows(CatalogIssue::class.java) {
            runBlocking { YouTubeMusicPages({}) { throw IOException("segredo") }.search("Teste") }
        }
        assertFalse(offline.explanation.contains("segredo"))
        assertThrows(CatalogIssue::class.java) {
            runBlocking { YouTubeMusicPages({ throw CatalogIssue("Perfil") }) { error("Sem consulta") }.search("Teste") }
        }
    }
}
