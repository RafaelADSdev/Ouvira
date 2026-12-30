package app.ouvira

import android.app.Application
import android.net.Uri
import kotlinx.coroutines.runBlocking
import net.openid.appauth.AuthorizationResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
internal class CatalogMetadataTest {
    private val access = MusicSearchAccess("profile", 4, false)
    private val video = "Exemplo1234"
    private val track = "0123456789012345678901"

    private class Fixture(private val response: String, val expected: String? = null) : CatalogJson {
        val requests = mutableListOf<Uri>()
        override suspend fun read(request: Uri, bearer: String?): JSONObject {
            assertEquals(expected, bearer)
            assertFalse(request.toString().contains("private"))
            requests.add(request)
            return JSONObject(response)
        }
    }

    @Test fun linksPreserveOriginAndRemoveOnlySharingContext() {
        val pages = mapOf(
            "https://m.youtube.com/watch?list=PLabc&v=$video&si=private" to "https://www.youtube.com/watch?v=$video",
            "https://youtu.be/$video?si=private" to "https://www.youtube.com/watch?v=$video",
            "https://www.youtube.com/shorts/$video" to "https://www.youtube.com/watch?v=$video",
            "https://music.youtube.com/watch?v=$video&list=PLabc" to "https://music.youtube.com/watch?v=$video",
            "https://open.spotify.com/intl-pt/track/$track?si=private" to "https://open.spotify.com/track/$track"
        )
        for ((input, expected) in pages) {
            val target = requireNotNull(musicPage(input)?.catalogLink())
            assertEquals(OnlineItemKind.TRACK, target.kind)
            assertEquals(expected, target.page.url)
        }
        assertNull(musicPage("https://youtu.be/$video http://other.invalid/two"))
        assertNull(musicPage("https://youtu.be/$video " + "x".repeat(8192)))
        assertNull(musicPage("https://music.youtube.com/watch?v=$video&v=$video")?.catalogLink())
        assertNull(musicPage("https://open.spotify.com/track/$track%2F..")?.catalogLink())
        assertNull(musicPage("https://spotify.link/ambiguous")?.catalogLink())
    }

    @Test fun albumsAndPlaylistsAreNotSentToATrackEndpointEvenOffline() = runBlocking {
        val fixture = Fixture("{}")
        val coordinator = productionOnlineCatalog({ false }, listOf(
            SpotifyMetadata("fake", fixture), YouTubeMetadata("fake", fixture)
        ))
        val pages = mapOf(
            "https://open.spotify.com/album/$track" to OnlineItemKind.ALBUM,
            "https://open.spotify.com/playlist/$track" to OnlineItemKind.PLAYLIST,
            "https://music.youtube.com/playlist?list=PLabc" to OnlineItemKind.PLAYLIST,
            "https://www.youtube.com/playlist?list=PLabc" to OnlineItemKind.PLAYLIST
        )
        for ((input, kind) in pages) {
            val result = coordinator.inspectLink(input, OnlineEntry.SHARED_LINK, access) { access }
            assertEquals(kind, (result as OnlineLinkOutcome.NotSingleTrack).kind)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun youtubeMetadataIsSearchableButDoesNotGrantAudioOrReceiveMusicQueries() = runBlocking {
        val fixture = Fixture("""{"items":[
            {"id":{"videoId":"$video"},"snippet":{"title":"Som &amp; Luz","channelTitle":"Canal"}},
            {"id":{"videoId":"$video"},"snippet":{"title":"Repetição"}},
            {"id":{"playlistId":"abc"},"snippet":{"title":"Lista"}}
        ]}""", "private")
        val catalog = productionOnlineCatalog(connected = listOf(YouTubeMetadata("private", fixture)))
        val result = catalog.search(OnlineService.YOUTUBE, "Som e Luz", access) { access }
        val item = (result as OnlineSearchOutcome.Results).items.single()
        assertEquals("Som & Luz", item.title)
        assertEquals("Canal", item.artist)
        assertEquals("https://www.youtube.com/watch?v=$video", item.pageUrl)
        assertFalse(catalog.canOfferDownload(item))
        assertFalse(catalog.canExport(OnlineService.YOUTUBE))
        assertTrue(catalog.search(OnlineService.YOUTUBE_MUSIC, "Som", access) { access } is OnlineSearchOutcome.ServiceNotEnabled)
        val request = fixture.requests.single()
        assertEquals("youtube.googleapis.com", request.host)
        assertEquals("/youtube/v3/search", request.path)
        assertEquals("Som e Luz", request.getQueryParameter("q"))
        assertEquals("video", request.getQueryParameter("type"))
    }

    @Test fun youtubeIdentityUsesOnlyTheCanonicalVideoId() = runBlocking {
        val fixture = Fixture("""{"items":[{"id":"$video","snippet":{"title":"Exemplo"},
            "contentDetails":{"duration":"PT2M05S"}}]}""", "private")
        val catalog = productionOnlineCatalog(connected = listOf(YouTubeMetadata("private", fixture)))
        val result = catalog.inspectLink("Nota privada https://youtu.be/$video?si=private", OnlineEntry.SHARED_LINK, access) { access }
        assertEquals(125000L, (result as OnlineLinkOutcome.RecordingFound).recording.durationMs)
        assertEquals(video, fixture.requests.single().getQueryParameter("id"))
        assertTrue(catalog.inspectLink("https://youtu.be/00000000000", OnlineEntry.PASTED_LINK, access) { access }
            is OnlineLinkOutcome.Unavailable)
        assertTrue(catalog.inspectLink("https://music.youtube.com/watch?v=$video", OnlineEntry.PASTED_LINK, access) { access }
            is OnlineLinkOutcome.ServiceNotEnabled)
        assertEquals(2, fixture.requests.size)
    }

    @Test fun spotifySearchAndIdentityIgnoreMediaAndThirdPartyUrls() = runBlocking {
        val json = """{"id":"$track","type":"track","name":"Exemplo","duration_ms":125000,
            "album":{"name":"Álbum"},"artists":[{"name":"A"},{"name":"B"}],
            "preview_url":"https://wrong.invalid/track.mp3","external_urls":{"spotify":"https://wrong.invalid/"}}"""
        val fixture = Fixture("""{"tracks":{"items":[$json]}}""", "private")
        val item = SpotifyMetadata("private", fixture).search("Álbum & Artista").single()
        assertEquals("A, B", item.artist)
        assertEquals("Álbum", item.album)
        assertEquals("https://open.spotify.com/track/$track", item.pageUrl)
        assertEquals("Álbum & Artista", fixture.requests.single().getQueryParameter("q"))
        assertEquals("api.spotify.com", fixture.requests.single().host)
        assertEquals("/v1/search", fixture.requests.single().path)
        assertFalse(item.toString().contains("wrong.invalid"))
        val identity = Fixture(json, "private")
        val provider = SpotifyMetadata("private", identity)
        val page = requireNotNull(musicPage("https://open.spotify.com/intl-pt/track/$track?si=private"))
        assertEquals(item, (provider.identifyLink(page) as OnlineLinkMatch.Track).recording)
        assertEquals("/v1/tracks/$track", identity.requests.single().path)
        assertTrue(provider.identifyLink(requireNotNull(musicPage("https://open.spotify.com/track/9999999999999999999999"))) is OnlineLinkMatch.Unavailable)
        assertFalse(CatalogCapability.EXPORT_AUDIO in provider.capabilities)
    }

    @Test fun previewUsesSpotifyWithoutAnAccessTokenAndNeverLoadsEmbeddedHtml() = runBlocking {
        val fixture = Fixture("""{"provider_name":"Spotify","title":"Faixa","html":"<iframe src='https://wrong.invalid'></iframe>"}""")
        val page = requireNotNull(musicPage("https://open.spotify.com/track/$track?si=private"))
        assertEquals("Faixa", spotifyLinkTitle(page, fixture))
        assertNull(spotifyLinkTitle(requireNotNull(musicPage("https://open.spotify.com/album/$track")), fixture))
        assertNull(spotifyLinkTitle(requireNotNull(musicPage("https://youtu.be/$video")), fixture))
        val request = fixture.requests.single()
        assertEquals("open.spotify.com", request.host)
        assertEquals("/oembed", request.path)
        assertEquals("https://open.spotify.com/track/$track", request.getQueryParameter("url"))
    }

    @Test fun canceledOrLateLoginsNeverCrossProfilesOrUnlockDownloads() {
        val session = CatalogSession(access)
        val youtube = OnlineService.YOUTUBE
        assertFalse(session.begin(OnlineService.YOUTUBE_MUSIC, access))
        assertFalse(session.begin(youtube, access.copy(isProtected = true)))
        assertTrue(session.begin(youtube, access))
        session.finish(youtube, access.copy(revision = 5), "private")
        assertTrue(session.adapters.isEmpty())
        assertTrue(session.begin(youtube, access))
        session.finish(youtube, access, "private", canceled = true)
        assertTrue(session.adapters.isEmpty())
        assertTrue(session.begin(youtube, access))
        session.finish(youtube, access, "private")
        val catalog = productionOnlineCatalog(connected = session.adapters)
        assertTrue(catalog.canSearch(youtube))
        assertFalse(catalog.canExport(youtube))
        assertFalse(catalog.canSearch(OnlineService.YOUTUBE_MUSIC))
        session.forget(youtube)
        assertTrue(session.adapters.isEmpty())
        assertTrue(session.begin(youtube, access))
        session.close()
        session.finish(youtube, access, "private")
        assertTrue(session.adapters.isEmpty())
    }

    @Test fun independentGoogleScopeAndPublicSpotifyPkceFlow() {
        assertEquals(listOf("https://www.googleapis.com/auth/youtube.readonly"),
            youtubeAuthorization().requestedScopes.map { it.scopeUri })
        val id = "a".repeat(32)
        val first = spotifyAuthorization(id)
        val second = spotifyAuthorization(id)
        assertEquals("S256", first.codeVerifierChallengeMethod)
        assertNotEquals(first.state, second.state)
        assertNotEquals(first.codeVerifier, second.codeVerifier)
        assertEquals(SPOTIFY_CALLBACK, first.redirectUri.toString())
        assertNull(first.scope)
        val reply = AuthorizationResponse.Builder(first).setState(first.state).setAuthorizationCode("example").build()
        assertTrue(spotifyReplyMatches(first, reply))
        assertFalse(spotifyReplyMatches(second, reply))
    }
}
