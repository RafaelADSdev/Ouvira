package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class DirectImportTest {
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
