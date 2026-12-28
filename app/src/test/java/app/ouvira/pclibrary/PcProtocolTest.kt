package app.ouvira

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class PcProtocolTest {
    private val pin = "ab".repeat(32)
    private val id = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
    private fun track(change: JSONObject.() -> Unit = {}) = JSONObject().put("id", id).put("title", "Brisa").put("artist", "Lia")
        .put("album", "").put("durationMs", 123000).put("mime", "audio/mpeg").put("size", 512000).apply(change)
    private fun list(vararg rows: JSONObject) = JSONObject("""{"tracks":[${rows.joinToString(",")}]}""")
    private fun refused(block: () -> Unit) =
        assertEquals(PcFault.PROTOCOL, assertThrows(PcFailure::class.java) { block() }.fault)

    @Test fun acceptsTheLinkOrTheTwoPartsSeparately() {
        val origin = "https://192.168.1.10:47824"
        assertEquals(origin, PcEndpoint.parse(" $origin/#sha256=$pin ")?.origin)
        assertEquals(origin, PcEndpoint.parse("192.168.1.10", pin.uppercase().chunked(2).joinToString(":"))?.origin)
        assertEquals(origin, PcEndpoint.parse("$origin/#sha256=$pin", pin)?.origin)
        assertNull(PcEndpoint.parse("$origin/#sha256=$pin", "cd".repeat(32)))
        assertNull(PcEndpoint.parse(origin))
        assertNull(PcEndpoint.parse(origin, pin.dropLast(1)))
    }

    @Test fun refusesEverythingOutsideAPrivateLiteralAddress() {
        listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.0.2").forEach { assertNotNull(it, PcEndpoint.parse(it, pin)) }
        listOf("8.8.8.8", "127.0.0.1", "169.254.1.1", "100.64.0.1", "172.15.0.1", "172.32.0.1", "192.169.0.1", "0.0.0.0",
            "192.168.1.256", "192.168.01.1", "010.0.0.1", "192.168.1", "3232235786", "pc.local", "[fd00::1]",
            "http://192.168.1.10:47824", "https://192.168.1.10:443", "https://a@192.168.1.10:47824",
            "https://192.168.1.10:47824@evil.example", "https://192.168.1.10:47824/v1", "https://192.168.1.10:47824/?a=1",
            "https://192.168.1.10.evil.example", "١٩٢.168.1.10").forEach { assertNull(it, PcEndpoint.parse(it, pin)) }
    }

    @Test fun readsTheContractExample() {
        val row = parsePcTracks(list(track())).single()
        assertEquals(PcTrack(id, "Brisa", "Lia", "", 123000, "audio/mpeg", 512000), row)
        assertEquals("Sem título", parsePcTracks(list(track { put("title", "") })).single().title)
        assertTrue("brisa" in row.searchText)
    }

    @Test fun refusesTracksOutsideTheContract() {
        refused { parsePcTracks(JSONObject()) }
        refused { parsePcTracks(list(track(), track())) }
        refused { parsePcTracks(list(track { put("id", "../segredo") })) }
        refused { parsePcTracks(list(track { put("title", "a".repeat(201)) })) }
        refused { parsePcTracks(list(track { put("title", 7) })) }
        refused { parsePcTracks(list(track { put("durationMs", -1) })) }
        refused { parsePcTracks(list(track { put("durationMs", 604_800_001L) })) }
        refused { parsePcTracks(list(track { put("durationMs", "123") })) }
        refused { parsePcTracks(list(track { put("size", 1.5) })) }
        refused { parsePcTracks(list(track { put("mime", "text/html") })) }
        val many = Array(501) { n -> track { put("id", id.dropLast(3) + n.toString().padStart(3, '0')) } }
        assertEquals(500, parsePcTracks(list(*many.copyOf(500).requireNoNulls())).size)
        refused { parsePcTracks(list(*many)) }
    }

    @Test fun refusesBrokenGrantsAndBytes() {
        fun grant(token: Any, seconds: Any) = JSONObject().put("token", token).put("expiresIn", seconds)
        assertEquals(3600L, parsePcGrant(grant("0a".repeat(32), 3600)).expiresIn)
        refused { parsePcGrant(grant("0a".repeat(31), 3600)) }
        refused { parsePcGrant(grant("0a".repeat(32) + "\r\nX: y", 3600)) }
        refused { parsePcGrant(grant("0a".repeat(32), 0)) }
        refused { parsePcGrant(grant("0a".repeat(32), "3600")) }
        refused { parsePcObject(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28)) }
        assertFalse(parsePcGrant(grant("0a".repeat(32), 60)).toString().contains("0a0a"))
    }

    @Test fun protectedOrChangedProfilesNeverReachThePc() {
        assertTrue(pcLibraryAllowed("local", "local", false))
        assertFalse(pcLibraryAllowed("child", "child", true))
        assertFalse(pcLibraryAllowed("local", "other", false))
    }
}
