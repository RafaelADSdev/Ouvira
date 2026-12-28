package app.ouvira

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class MusicSearchTest {
    private val access = MusicSearchAccess("profile-one", revision = 7, isProtected = false)
    private val service = MusicSearchService.SPOTIFY

    @Test
    fun everyServiceUsesItsOfficialHttpsSearchAndEncodesTheTerms() {
        val encoded = "Can%C3%A7%C3%A3o%20%26%20Rock%2BPop%20%235%3F"
        val searches = mapOf(
            MusicSearchService.SPOTIFY to "https://open.spotify.com/search/$encoded",
            MusicSearchService.YOUTUBE_MUSIC to "https://music.youtube.com/search?q=$encoded",
            MusicSearchService.DEEZER to "https://www.deezer.com/br/search/$encoded",
            MusicSearchService.APPLE_MUSIC to "https://music.apple.com/br/search?term=$encoded",
            MusicSearchService.SOUNDCLOUD to "https://soundcloud.com/search?q=$encoded",
            MusicSearchService.LAST_FM to "https://www.last.fm/search?q=$encoded",
            MusicSearchService.AMAZON_MUSIC to "https://music.amazon.com.br/search/$encoded",
        )
        assertEquals(MusicSearchService.entries.toSet(), searches.keys)
        for ((provider, expected) in searches) {
            val review = requireNotNull(MusicSearchReview.prepare(provider, "Canção & Rock+Pop #5?", access))
            assertTrue(review.confirm(access) { url ->
                assertEquals(expected, url)
                assertEquals(provider.host, URI(url).host)
                assertNull(URI(url).fragment)
                assertNull(URI(url).userInfo)
            })
        }
    }

    @Test
    fun onlyConfirmationOpensExactlyTheReviewedTermsAndDestinationOnce() {
        val opened = mutableListOf<String>()
        val review = requireNotNull(MusicSearchReview.prepare(MusicSearchService.LAST_FM, "  Bossa Nova  ", access))
        assertEquals("Bossa Nova", review.terms)
        assertEquals(MusicSearchService.LAST_FM, review.service)
        assertTrue(opened.isEmpty())
        assertTrue(review.confirm(access, opened::add))
        assertFalse(review.confirm(access, opened::add))
        assertEquals(listOf("https://www.last.fm/search?q=Bossa%20Nova"), opened)
    }

    @Test
    fun cancellationRequiresAFreshReviewForAnEdit() {
        val opened = mutableListOf<String>()
        val first = requireNotNull(MusicSearchReview.prepare(service, "Primeira versão", access))
        first.cancel()
        assertFalse(first.confirm(access, opened::add))
        assertTrue(opened.isEmpty())

        val edited = requireNotNull(MusicSearchReview.prepare(service, "Outra versão", access))
        assertEquals("Outra versão", edited.terms)
        assertTrue(edited.confirm(access, opened::add))
        assertEquals(listOf("https://open.spotify.com/search/Outra%20vers%C3%A3o"), opened)
    }

    @Test
    fun protectedProfilesCannotRequestOrConfirmAReview() {
        val protectedAccess = access.copy(isProtected = true)
        val review = requireNotNull(MusicSearchReview.prepare(service, "Pesquisa sonora", access))
        assertNull(MusicSearchReview.prepare(service, "Pesquisa sonora", protectedAccess))
        assertFalse(review.confirm(protectedAccess) { error("External launch from protected profile") })
        assertFalse(review.confirm(access) { error("Revoked consent reused") })
    }

    @Test
    fun changingProfileOrRulesInvalidatesConsent() {
        val changed = listOf(null, access.copy(profile = "profile-two"), access.copy(revision = 8))
        for (liveAccess in changed) {
            val review = requireNotNull(MusicSearchReview.prepare(service, "Pesquisa sonora", access))
            assertFalse(review.confirm(liveAccess) { error("External launch with stale consent") })
        }
    }

    @Test
    fun blocksPrivateInputsInsteadOfSilentlySendingPartialText() {
        val privateInputs = listOf(
            "Álbum https://example.invalid/arquivo",
            "open.spotify.com",
            "exemplo.dev",
            "192.0.2.1",
            "Título &redirect=https%3A%2F%2Fexample.invalid",
            "C:\\Pasta privada\\Sessão",
            "/storage/emulated/0/Music",
            "content:com.example.private",
            "Ensaio antes do show.FLAC",
            "Lista reservada.m3u8",
            "cantor@example.invalid",
            "cantor＠example.invalid",
            "drive:cantor@example.invalid:library",
            "Título 6f9619ff-8b86-d011-b42d-00c04fc964ff",
            "playlist|0",
            "spotify:track:a123456789012345678901",
            "YouTube k1234567890",
            "Título A1bcD23eFgHiJkLmnO4pQ",
            "Bearer exemplo-de-teste",
            "access_token=exemplo-de-teste",
            "Título\nArtista",
            "Álbum\u202E oculto",
            " Á".repeat(MUSIC_SEARCH_LIMIT),
            " ... ",
        )
        for (input in privateInputs) {
            assertNull(input, musicSearchTerms(input))
            assertNull(input, MusicSearchReview.prepare(service, input, access))
        }
        assertNull(musicSearchTerms(""))
        assertNotNull(musicSearchTerms("Voz & Violão: versão de estúdio"))
        assertNotNull(musicSearchTerms("𠮷"))
    }
}
