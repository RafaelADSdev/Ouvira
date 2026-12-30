package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalIdentityTest {
    @Test fun replacesBrokenSubtitleTagFromDownloadedFileName() {
        val song = track("Lia - Na Estrada (Tradução/Legendado).mp3", "Legendado)")
        val corrected = song.copy(title = "Na Estrada", artist = "Lia")

        assertEquals(corrected, song.withLocalIdentity())
        assertEquals(corrected, corrected.withLocalIdentity())
    }

    @Test fun treatsABareQualifierAsNoiseOnlyWhenTheFileNameConfirmsIt() {
        val download = track("Lia - Na Estrada (Tradução - Legendado).mp3", "Legendado")
        val tagged = download.copy(artist = "LIA", album = "Disco 1")
        val titled = track("Lia - Legendado.mp3", "Legendado")
        val different = track("Lia - Outra Faixa.mp3", "Legendado")
        val differentQualifier = track("Lia - Outra Faixa (Tradução).mp3", "Legendado")
        val conflictingArtist = tagged.copy(artist = "Outra artista")

        assertEquals(download.copy(title = "Na Estrada", artist = "Lia"), download.withLocalIdentity())
        assertEquals(tagged.copy(title = "Na Estrada"), tagged.withLocalIdentity())
        assertEquals(titled.copy(artist = "Lia"), titled.withLocalIdentity())
        assertEquals(different, different.withLocalIdentity())
        assertEquals(differentQualifier, differentQualifier.withLocalIdentity())
        assertEquals(conflictingArtist, conflictingArtist.withLocalIdentity())
    }

    @Test fun derivesIdentityFromFileNameFallbackAndKeepsMusicalQualifiers() {
        val song = track(
            "01 - AC/DC — Na Estrada (Ao Vivo) [Vídeo Oficial] {Legendado}.FLAC",
            "01 - AC/DC — Na Estrada (Ao Vivo) [Vídeo Oficial] {Legendado}"
        )

        assertEquals(song.copy(title = "Na Estrada (Ao Vivo)", artist = "AC/DC"), song.withLocalIdentity())
    }

    @Test fun fillsOnlyTheMissingFieldWhenTheOtherTagAgreesWithTheFileName() {
        val taggedTitle = track("Lia - Cancao [Letra].ogg", "Canção", album = "Disco 1")
        val taggedArtist = track("Lia — Canção (Tradução).mp3", "", artist = "LIA", album = "Disco 1")
        val titleOnly = track("Canção (Legendado).mp3", "Título desconhecido")

        assertEquals(taggedTitle.copy(artist = "Lia"), taggedTitle.withLocalIdentity())
        assertEquals(taggedArtist.copy(title = "Canção"), taggedArtist.withLocalIdentity())
        assertEquals(titleOnly.copy(title = "Canção"), titleOnly.withLocalIdentity())
    }

    @Test fun preservesKnownTagsAndAvoidsSplitsThatConflictWithThem() {
        val tagged = track("Upload - Outro nome.mp3", "Canção", "Lia", "Disco 1")
        val conflictingTitle = tagged.copy(artist = "Artista desconhecido")
        val conflictingArtist = tagged.copy(title = "")

        for (song in listOf(tagged, conflictingTitle, conflictingArtist)) {
            assertEquals(song, song.withLocalIdentity())
        }
    }

    @Test fun leavesAmbiguousNamesAndAutomaticRecordingsAlone() {
        for (fileName in listOf(
            "Lia - Disco - Canção.mp3", "AUD-20240101-WA0001.m4a", "01.mp3",
            "Lia - (Legendado).mp3", "Lia - .mp3"
        )) {
            val song = track(fileName, fileName.substringBeforeLast('.'))
            assertEquals(fileName, song, song.withLocalIdentity())
        }
    }

    @Test fun preservesStandaloneNumericTitlesAndTitleWordsInsideParentheses() {
        val numeric = track("Lia - 1999.mp3", "")
        val meaningful = track("Lia - Canção (Vídeo da Minha Vida).mp3", "")

        assertEquals(numeric.copy(title = "1999", artist = "Lia"), numeric.withLocalIdentity())
        assertEquals(meaningful.copy(title = "Canção (Vídeo da Minha Vida)", artist = "Lia"),
            meaningful.withLocalIdentity())
    }

    private fun track(
        fileName: String,
        title: String,
        artist: String = "Artista desconhecido",
        album: String = "Sem álbum"
    ) = Song(
        id = "test", source = "local", title = title, artist = artist, album = album,
        folder = "Músicas", fileName = fileName, mime = "audio/mpeg", local = "content://test/1",
        duration = 180_000, favorite = true
    )
}
