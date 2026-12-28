package app.ouvira

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnlinePartyTest {
    private val hostId = UUID.randomUUID().toString()
    private val guestId = UUID.randomUUID().toString()
    private val eventId = UUID.randomUUID().toString()
    private val itemId = UUID.randomUUID().toString()
    private val inviteId = UUID.randomUUID().toString()

    private val localSong = Song(
        id = "local-secret-id-1",
        source = "drive:conta@exemplo.invalid:pasta",
        title = "Canção do Sol",
        artist = "Banda Exemplo",
        album = "Verão",
        folder = "/storage/emulated/0/Music",
        fileName = "cancao.mp3",
        mime = "audio/mpeg",
        duration = 180_000L,
        remote = "drive-private-file-id"
    )

    private fun snapshotJson(
        role: String = "GUEST",
        live: Boolean = true,
        ended: Boolean = false,
        playbackState: String = "PLAYING",
        positionMs: Long = 15_000L,
        currentItemId: String? = itemId,
        code: String? = null
    ): JSONObject {
        val room = JSONObject()
            .put("id", eventId)
            .put("name", "Noite no Terraço")
            .put("host", hostId)
            .put("role", role)
            .put("approval", true)
            .put("perPerson", 3)
            .put("open", true)
            .put("ended", ended)
            .put("live", live)
            .put("endsAt", "2026-12-28T22:00:00Z")
            .put("serverNow", "2026-12-28T18:00:00Z")
            .put("revision", 2)
            .put("currentItemId", currentItemId ?: JSONObject.NULL)
            .put("playbackState", playbackState)
            .put("positionMs", positionMs)
            .put("stateAt", "2026-12-28T18:00:00Z")
        val member = JSONObject()
            .put("profile", hostId)
            .put("name", "Ana")
            .put("role", "HOST")
        val item = JSONObject()
            .put("id", itemId)
            .put("requestedBy", guestId)
            .put("requestedByName", "Bia")
            .put("title", "Canção do Sol")
            .put("artist", "Banda Exemplo")
            .put("album", "Verão")
            .put("durationMs", 180_000L)
            .put("status", if (currentItemId == null) "QUEUED" else "PLAYING")
            .put("votes", 2)
            .put("myVote", true)
            .put("myVoteSeq", 1)
            .put("createdAt", "2026-12-28T17:59:00Z")
        val json = JSONObject()
            .put("event", room)
            .put("members", JSONArray().put(member))
            .put("items", JSONArray().put(item))
            .put("invites", JSONArray())
        if (code != null) {
            json.put(
                "invite",
                JSONObject()
                    .put("id", inviteId)
                    .put("expiresAt", "2026-12-28T20:00:00Z")
                    .put("maxUses", 5)
                    .put("usedCount", 0)
                    .put("revoked", false)
                    .put("code", code)
            )
        }
        return json
    }

    @Test
    fun payloadSanitizationRejectsLeaksAndAcceptsSafeMetadata() {
        val safe = EventTrackPayload.from(localSong)
        assertEquals("Canção do Sol", safe.title)
        assertEquals("Banda Exemplo", safe.artist)
        assertEquals("Verão", safe.album)
        assertEquals(180_000L, safe.durationMs)

        assertEquals("AC/DC", eventSafeText("AC/DC", 80))
        assertEquals("50/50", eventSafeText("50/50", 80))

        val forbidden = listOf(
            "ana@exemplo.com",
            "https://exemplo.com/audio.mp3",
            "content://media/1",
            "file:/sdcard/a.mp3",
            "/storage/emulated/0/Music/a.mp3",
            "C:\\Musicas\\a.mp3",
            "Music/Disco/a.mp3",
            "Bearer token123",
            "sb_secret_xyz",
            "Linha\nQuebrada",
            "www.exemplo.com"
        )
        for (bad in forbidden) {
            assertThrows(IllegalArgumentException::class.java) {
                EventTrackPayload(title = bad)
            }
            assertThrows(IllegalArgumentException::class.java) {
                EventTrackPayload(title = "Ok", artist = bad)
            }
        }
    }

    @Test
    fun apiUsesEventPrefixAndNeverLeaksLocalIdentifiers() = runBlocking {
        val captured = mutableListOf<Pair<String, JSONObject>>()
        val fakeCode = "0123456789abcdef0123456789abcdef"
        val api = EventApi { method, body ->
            captured += method to body
            snapshotJson(role = "HOST", code = fakeCode)
        }

        val payload = EventTrackPayload.from(localSong)
        val newItemId = UUID.randomUUID().toString()
        api.request(eventId, newItemId, payload)
        api.join(" ${fakeCode.uppercase()} ")
        api.advance(eventId, itemId)
        api.vote(eventId, itemId, 2L, false)

        assertEquals(
            listOf("event_request", "event_join", "event_advance", "event_vote"),
            captured.map { it.first }
        )

        val requestBody = captured[0].second.toString()
        listOf("local-secret-id-1", "drive:", "conta@exemplo.invalid", "/storage", "cancao.mp3", "drive-private-file-id")
            .forEach { secret -> assertFalse("Vazou $secret", requestBody.contains(secret)) }

        assertEquals(fakeCode, captured[1].second.getString("p_code"))
        assertEquals(itemId, captured[2].second.getString("p_seen"))
        assertEquals(2L, captured[3].second.getLong("p_seq"))
        assertEquals(false, captured[3].second.getBoolean("p_up"))
    }

    @Test
    fun matchingRequiresUniqueAuthorizedVisibleTrack() {
        val snap = EventJson.parseSnapshot(snapshotJson())
        val item = snap.items.single()

        val accented = localSong.copy(id = "ok", title = "Cancao do Sol", artist = "banda exemplo", album = "verao")
        assertEquals("ok", matchEventTrack(item, LibraryIndex(listOf(accented))) { true }?.id)

        // Bloqueada pelo perfil não corresponde.
        assertNull(matchEventTrack(item, LibraryIndex(listOf(accented))) { false })

        // Ambígua (duas cópias iguais) não corresponde.
        val dup = accented.copy(id = "dup", remote = "other-remote")
        assertNull(matchEventTrack(item, LibraryIndex(listOf(accented, dup))) { true })

        // Lixeira, oculta ou duração muito distante não correspondem.
        assertNull(matchEventTrack(item, LibraryIndex(listOf(accented.copy(trashed = true)))) { true })
        assertNull(matchEventTrack(item, LibraryIndex(listOf(accented.copy(hidden = true)))) { true })
        assertNull(matchEventTrack(item, LibraryIndex(listOf(accented.copy(duration = 240_000L)))) { true })
    }

    @Test
    fun collectivePlaybackRespectsOptInDriftAndAvailability() {
        val snap = EventJson.parseSnapshot(snapshotJson(positionMs = 10_000L))
        val index = LibraryIndex(listOf(localSong))

        // Sem consentimento/adesão, nunca interfere no player.
        assertEquals(
            CollectiveDirective.Idle,
            EventPlaybackSync.decide(false, snap, 0L, index, "", 0L, { true }, { true })
        )

        // Com adesão e faixa já tocando perto da posição (< 2,5 s), não dá seek.
        val close = EventPlaybackSync.decide(
            following = true,
            snapshot = snap,
            elapsedSinceFetchMs = 1_000L,
            index = index,
            currentSongId = localSong.id,
            localPositionMs = 10_500L,
            authorized = { true },
            availableNow = { true }
        ) as CollectiveDirective.PlayAt
        assertFalse(close.needsLoad)
        assertFalse(close.needsSeek)

        // Deriva grande (> 2,5 s) aciona seek aproximado.
        val drifted = EventPlaybackSync.decide(
            following = true,
            snapshot = snap,
            elapsedSinceFetchMs = 5_000L,
            index = index,
            currentSongId = localSong.id,
            localPositionMs = 10_000L,
            authorized = { true },
            availableNow = { true }
        ) as CollectiveDirective.PlayAt
        assertTrue(drifted.needsSeek)
        assertEquals(15_000L, drifted.positionMs)

        // Faixa sem internet/offline fica indisponível sem trocar por outra música.
        assertTrue(
            EventPlaybackSync.decide(
                true, snap, 0L, index, "", 0L, { true }, { false }
            ) is CollectiveDirective.Unavailable
        )

        // Sala encerrada encerra acompanhamento.
        val ended = EventJson.parseSnapshot(snapshotJson(live = false, ended = true, playbackState = "STOPPED"))
        assertTrue(
            EventPlaybackSync.decide(
                true, ended, 0L, index, localSong.id, 0L, { true }, { true }
            ) is CollectiveDirective.Stop
        )
    }

    @Test
    fun estimatedPositionClampsToDurationAndStopsWhenPaused() {
        val playing = EventJson.parseSnapshot(snapshotJson(positionMs = 175_000L)).event
        assertEquals(180_000L, estimatedPositionMs(playing, 180_000L, 12_000L))

        val paused = EventJson.parseSnapshot(snapshotJson(playbackState = "PAUSED", positionMs = 42_000L)).event
        assertEquals(42_000L, estimatedPositionMs(paused, 180_000L, 20_000L))
    }
}
