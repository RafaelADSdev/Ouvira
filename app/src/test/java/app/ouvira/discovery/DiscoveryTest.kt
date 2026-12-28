package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class DiscoveryTest {
    private val track=ImportTrack("Canção","José","Azul",150000)
    private val song=Song("s","f","Canção","José","Azul","","a.mp3","audio/mpeg",duration=150000,local="file")
    private val list=ImportedPlaylist("id","São João",listOf(ImportEntry(track),ImportEntry(ImportTrack("Outro")),ImportEntry(track)))

    @Test fun recoversEachOccurrenceWhenLibraryIsUpdated(){
        val empty=LibraryIndex(emptyList())
        val all=unresolved(listOf(list),empty)
        assertEquals(listOf("id|0","id|1","id|2"),all.map { it.key })
        assertEquals(listOf(0,2),discover("jose cancao",empty,listOf(list),all).pending.map { it.position })
        val ready=LibraryIndex(listOf(song))
        val remaining=unresolved(listOf(list),ready)
        assertEquals(listOf(1),remaining.map { it.position })
        assertEquals(listOf(song),discover("AZUL jose",ready,listOf(list),remaining).songs)
        assertEquals(listOf(list),discover("joao",ready,listOf(list),remaining).lists)
    }

    @Test fun acceptsOnlyKnownPagesAndNeverGuessesAReference(){
        assertEquals("Spotify",musicPage("Ouça https://open.spotify.com/playlist/abc?si=1")?.service)
        assertEquals("YouTube Music",ImportTrack(reference="YouTube 12345678901").servicePage()?.service)
        assertEquals("Spotify",ImportTrack(reference="spotify:track:1234567890123456789012").servicePage()?.service)
        assertNull(ImportTrack(reference="YouTube ../fake").servicePage())
        listOf("https://open.spotify.com.invalid/playlist/x","http://music.youtube.com/watch",
            "https://user@music.apple.com/music","https://open.spotify.com:444/x",
            "https://youtu.be/one https://youtu.be/two","https://soundcloud.com@bad.test/track",
            "https://files.example.invalid/a.mp3","javascript:alert(1)").forEach { assertNull(it,musicPage(it)) }
    }
}
