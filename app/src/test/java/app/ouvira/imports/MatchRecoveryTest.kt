package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class MatchRecoveryTest {
    @Test fun punctuationAndAccentsDoNotBlockAnOtherwiseEqualTrack() {
        val a = song("a", "Don’t Stop – Coração", artist = "AC/DC")
        assertFound(a, matcher(a).match(entry("Dont stop (coracao)", "ac-dc")))
        val question = song("q", "Quem?")
        val plain = song("p", "Quem")
        assertFound(question, matcher(question, plain).match(entry("Quem?")))
        assertFound(plain, matcher(question, plain).match(entry("Quem")))
    }

    @Test fun durationAndArtistMustAgree() {
        val a = song("a", "Canção", duration = 200_000)
        assertFound(a, matcher(a).match(entry("Canção", duration = 203_000)))
        assertReview(listOf(a), matcher(a).match(entry("Canção", duration = 203_001)))
        assertReview(listOf(a), matcher(a).match(entry("Canção", artist = "Bruno")))
        assertReview(listOf(a), matcher(a).match(entry("Canção", artist = "")))
        assertReview(listOf(a), matcher(a).match(entry("Canção", album = "Outro disco")))
    }

    @Test fun guestArtistNeedsTheSameAlbumAndDuration() {
        val duet = song("a", "Canção", artist = "Ana feat. Bruno", duration = 200_000)
        assertFound(duet, matcher(duet).match(entry("Canção", album = "Vento", duration = 200_500)))
        assertReview(listOf(duet), matcher(duet).match(entry("Canção", album = "Vento")))
        assertReview(listOf(duet), matcher(duet).match(entry("Canção", duration = 200_500)))
    }

    @Test fun differentVersionsAlwaysNeedReview() {
        for (version in listOf("Ao vivo", "Live", "Acústico", "Remix", "Remastered 2011", "Radio Edit", "Explicit", "Clean")) {
            val other = song("other", "Canção ($version)")
            assertReview(listOf(other), matcher(other).match(entry("Canção")))
            val studio = song("studio", "Canção")
            assertReview(listOf(studio), matcher(studio).match(entry("Canção ($version)")))
            assertFound(studio, matcher(other, studio).match(entry("Canção")))
            assertFound(other, matcher(other, studio).match(entry("Canção ($version)")))
        }
        val clean = song("clean", "Canção (Clean)")
        assertReview(listOf(clean), matcher(clean).match(entry("Canção (Explicit)")))
    }

    @Test fun albumAndFileNameCanRevealAnotherVersion() {
        val file = song("file", "Canção", file = "Canção (ao vivo).mp3")
        assertReview(listOf(file), matcher(file).match(entry("Canção")))
        val untagged = song("untagged", "Canção", album = "Sem álbum")
        assertReview(listOf(untagged), matcher(untagged).match(entry("Canção", album = "Ao vivo no Rio")))
        val band = song("band", "Canção", artist = "Live", file = "Live - Canção.mp3")
        assertFound(band, matcher(band).match(entry("Canção", artist = "Live")))
    }

    @Test fun duplicatesNeedReviewUnlessAlbumOrFileTellsThemApart() {
        val first = song("first", "Canção", file = "um.mp3")
        val second = song("second", "Canção", album = "Sem álbum", file = "dois.mp3")
        val matcher = matcher(first, second)
        assertReview(listOf(first, second), matcher.match(entry("Canção")))
        assertFound(first, matcher.match(entry("Canção", album = "Vento")))
        assertFound(second, matcher.match(ImportEntry(ImportTrack("Canção", "Ana", fileName = "dois.mp3"))))
    }

    @Test fun movedFileRestoresTheManualChoice() {
        val chosen = song("old", "Canção (Ao vivo)", duration = 200_000)
        val pending = ImportEntry(ImportTrack("Canção", "Ana"), chosen.asImportChoice())
        val moved = chosen.copy(id = "new", folder = "Outra pasta", local = "content://local/new")
        val studio = song("studio", "Canção", duration = 200_000)
        assertFound(chosen, matcher(chosen, studio).match(pending))
        assertFound(moved, matcher(moved, studio).match(pending))
    }

    @Test fun lostManualChoiceIsNeverReplacedByAnUncertainTrack() {
        val chosen = song("old", "Canção", duration = 200_000)
        val pending = ImportEntry(ImportTrack("Canção", "Ana"), chosen.asImportChoice())
        val copy = chosen.copy(id = "copy", local = "content://local/copy")
        for (other in listOf(copy.copy(album = "Coletânea"), copy.copy(album = "Sem álbum"), copy.copy(duration = 0),
            copy.copy(duration = 210_000), copy.copy(title = "Canção (Ao vivo)"))) {
            val match = matcher(other).match(pending)
            assertEquals(ImportMatchKind.UNAVAILABLE, match.kind)
            assertNull(match.song)
            assertEquals(listOf(other), match.suggestions)
        }
        val twin = copy.copy(id = "twin", local = "content://local/twin")
        val ambiguous = matcher(copy, twin).match(pending)
        assertEquals(ImportMatchKind.UNAVAILABLE, ambiguous.kind)
        assertEquals(listOf(copy, twin), ambiguous.suggestions)
    }

    @Test fun blockedAndUnavailableSongsAreNeverOffered() {
        val hidden = song("hidden", "Canção").copy(hidden = true)
        val trashed = song("trashed", "Canção").copy(local = "", remote = "cloud", trashed = true)
        val matcher = matcher(hidden, trashed)
        assertEquals(ImportMatchKind.MISSING, matcher.match(entry("Canção")).kind)
        assertEquals(emptyList<Song>(), matcher.search("cancao"))
        val copy = song("copy", "Canção")
        val chosen = ImportEntry(ImportTrack("Canção", "Ana"), hidden.asImportChoice())
        val match = matcher(hidden, copy).match(chosen)
        assertEquals(ImportMatchKind.UNAVAILABLE, match.kind)
        assertEquals(listOf(copy), match.suggestions)
    }

    @Test fun repeatedEntriesKeepTheirPositionsAndIndependentChoices() {
        val a = song("a", "A")
        val b = song("b", "B")
        val list = listOf(entry("A"), entry("B"), entry("A"))
        assertEquals(listOf(a, null, a), matcher(a).let { m -> list.map { m.match(it).song } })
        assertEquals(listOf(a, b, a), matcher(a, b).let { m -> list.map { m.match(it).song } })
        val chosen = listOf(list[0].copy(choice = b.asImportChoice()), list[1], list[2])
        assertEquals(listOf(b, b, a), matcher(a, b).let { m -> chosen.map { m.match(it).song } })
    }

    @Test fun referenceWithoutTitleStaysPendingEvenWithUntitledSongs() {
        val untitled = song("untitled", "", file = "")
        val reference = ImportEntry(ImportTrack(reference = "YouTube abcABC01_-z"))
        assertEquals(ImportMatchKind.MISSING, matcher(untitled).match(reference).kind)
        val chosen = song("a", "Canção")
        assertFound(chosen, matcher(untitled, chosen).match(reference.copy(choice = chosen.asImportChoice())))
    }

    @Test fun fileNamesOnlySuggest() {
        val a = song("a", "Canção", file = "faixa.flac")
        val matcher = matcher(a)
        for (name in listOf("faixa.mp3", "Canção.mp3", "01 - Canção.mp3", "Ana - Canção.mp3")) {
            assertReview(listOf(a), matcher.match(ImportEntry(ImportTrack(fileName = name))))
        }
        val untagged = song("b", "Ana - Canção", artist = "Artista desconhecido")
        assertReview(listOf(untagged), matcher(untagged).match(entry("Canção")))
    }

    @Test fun searchIgnoresAccentsPunctuationAndWordOrder() {
        val other = song("other", "Vento", album = "Canção")
        val a = song("a", "Canção d'Água", artist = "AC/DC")
        val exact = song("exact", "Canção")
        val matcher = matcher(other, a, exact)
        assertEquals(listOf(a), matcher.search("ac-dc CANCAO"))
        assertEquals(listOf(a), matcher.search("dagua cancao"))
        assertEquals(listOf(exact, a, other), matcher.search("cancao"))
        assertEquals(listOf(other, a, exact), matcher.search(" "))
        assertEquals(emptyList<Song>(), matcher.search("inexistente"))
        val symbols = song("symbols", "!!!")
        assertEquals(listOf(symbols), matcher(a, symbols).search("!!!"))
    }

    @Test(timeout = 60_000) fun handlesTwentyThousandPendingEntriesWithACommonTitle() {
        val songs = List(20_000) { i ->
            if (i % 2 == 0) song("s$i", "Canção $i") else song("s$i", "Intro", artist = "Artista $i")
        }
        val matcher = ImportMatcher(LibraryIndex(songs))
        for (i in 0 until 20_000) {
            if (i % 2 == 0) assertEquals(songs[i], matcher.match(entry("Cancao $i")).song)
            else {
                val match = matcher.match(entry("Intro", artist = "Pessoa $i"))
                assertEquals(ImportMatchKind.REVIEW, match.kind)
                assertEquals(50, match.suggestions.size)
            }
        }
    }

    private fun matcher(vararg songs: Song) = ImportMatcher(LibraryIndex(songs.toList()))

    private fun entry(title: String, artist: String = "Ana", album: String = "", duration: Long = 0) =
        ImportEntry(ImportTrack(title, artist, album, duration))

    private fun assertFound(song: Song, match: ImportMatch) {
        assertEquals(ImportMatchKind.FOUND, match.kind)
        assertEquals(song, match.song)
    }

    private fun assertReview(songs: List<Song>, match: ImportMatch) {
        assertEquals(ImportMatchKind.REVIEW, match.kind)
        assertNull(match.song)
        assertEquals(songs, match.suggestions)
    }

    private fun song(id: String, title: String, artist: String = "Ana", album: String = "Vento",
                     duration: Long = 0, file: String = "$title.mp3") =
        Song(id, "source", title, artist, album, "Pasta", file, "audio/mpeg", duration = duration,
            added = 0, local = "content://local/$id")
}
