package app.ouvira

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class ConnectTest {
    @Test fun onlyHttpsOriginsAndShortLivedCommands() {
        assertEquals("https://player.test:47823",remoteOrigin(" https://player.test:47823/ "))
        listOf("http://player.test","https://x@y","https://x/?code=1","https://x/test","https://x#z",
            "https://x:99999","https://").forEach { assertNull(it,remoteOrigin(it)) }
        val first=remoteCommand("s","next",100)
        assertEquals("s",first.getString("targetSessionId"))
        assertEquals(15000,first.getInt("ttlMs"))
        assertNotEquals(first.getString("commandId"),remoteCommand("s","next",100).getString("commandId"))
    }
}
