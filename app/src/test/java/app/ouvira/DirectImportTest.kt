package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class DirectImportTest {
    @Test fun downloadPagesRemoveNotesAndNeverShadowFilesOrServiceLinks() {
        val page = "https://studio.example.invalid/album?release=2"
        assertEquals(page, sharedDownloadPage("minha nota privada\n$page#faixas")?.toString())
        for(text in listOf("$page e https://site.example.invalid/a","https://host.example.invalid/a.mp3",
            "https://open.spotify.com/track/x","https://music.youtube.com/watch?v=x",
            "https://www.youtube.com/watch?v=x","http://studio.example.invalid/album",
            "https://studio.example.invalid/list.m3u8")) assertNull(text,sharedDownloadPage(text))
    }

    @Test fun sharingDiscardsPrivateNotesAndRejectsAmbiguousLinks() {
        val audio="https://audio.example.invalid/fixture.wav"
        assertEquals(audio,sharedAudioLink("Minha anotação privada\n$audio")?.toString())
        assertNull(sharedAudioLink("$audio e https://outro.example.invalid/faixa.mp3"))
        assertNull(sharedAudioLink("Confira https://open.spotify.com/track/exemplo"))
    }

    @Test fun acceptsOnlyDirectHttpsFiles(){
        val link=audioLink(" https://files.example.invalid/Mix%202.FLAC?token=example ")
        assertEquals("files.example.invalid",link?.host)
        assertEquals("/Mix 2.FLAC",link?.path)
        for(bad in listOf("https://example.invalid/watch?v=music.mp3",
            "https://example.invalid/list.m3u8","http://example.invalid/file.mp3",
            "file:///music.flac","https://user:pass@example.invalid/song.mp3",
            "https://example.invalid/song.wav#fragment","not a link")){
            assertNull(bad,audioLink(bad))
        }
    }
}
