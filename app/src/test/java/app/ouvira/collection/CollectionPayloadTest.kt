package app.ouvira

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class CollectionPayloadTest {
    private val track = CollectionTrack("Faixa", "Banda", "Disco", 180_000)

    @Test fun exactWireRoundTripsNeverIncludeIdsOrHistoryOutsideTheHistoryType() {
        val payloads = listOf(
            CollectionPayload.Playlists(listOf(CollectionPlaylist("Viagem", listOf(track, track)))),
            CollectionPayload.References(CollectionKind.FAVORITES, listOf(track)),
            CollectionPayload.References(CollectionKind.LIBRARY, listOf(track)),
            CollectionPayload.History(listOf(CollectionHistory(track, 4, 1_787_000_000_000)))
        )
        for (payload in payloads) {
            val json = payload.json().toString()
            assertEquals(payload, CollectionPayload.parse(payload.kind, JSONObject(json)))
            for (key in listOf("id", "source", "uri", "local", "remote", "audio", "token")) assertFalse(json.contains("\"$key\""))
            assertEquals(payload.kind == CollectionKind.HISTORY, json.contains("\"playedAt\""))
        }
    }

    @Test fun extraFieldsAndWrongTypesAreRejected() {
        for (key in listOf("id", "source", "uri", "audio", "token", "playedAt")) {
            val body = JSONObject().put("items", JSONArray().put(track.json().put(key, "privado")))
            assertThrows(IllegalArgumentException::class.java) { CollectionPayload.parse(CollectionKind.FAVORITES, body) }
        }
        val wrongDuration = JSONObject().put("items", JSONArray().put(track.json().put("durationMs", "180000")))
        assertThrows(IllegalArgumentException::class.java) { CollectionPayload.parse(CollectionKind.LIBRARY, wrongDuration) }
    }
}
