package app.ouvira

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LinkedCloudTest {
    private val link = CloudLink(syncId(), syncId())

    @Test fun bindingOverridesCallerWithoutChangingOriginal() = runBlocking {
        var sent = 0
        val rpc = CloudRpc { _, body -> sent++; body }
        val cloud = LinkedCloud(link) { rpc }
        val body = JSONObject().put("p_profile", "other").put("p_device", "other").put("p_name", "Grupo")
        for (method in listOf("org_list", "event_list", "connect_list", "collection_pull")) {
            val reply = cloud.call(method, body)
            assertEquals(link.profile, reply.getString("p_profile"))
            assertEquals(link.device, reply.getString("p_device"))
            assertEquals("Grupo", reply.getString("p_name"))
        }
        assertEquals("other", body.getString("p_device"))
        for (bad in listOf("register", "org_../pull", "event_list?x", "connect_", "collection_list/")) {
            assertTrue(runCatching { cloud.call(bad) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(4, sent)
    }

    @Test fun rejectsRevokedLinkBeforeAndAfterTransport() = runBlocking {
        var calls = 0
        var valid = true
        val rpc = CloudRpc { _, _ -> calls++; valid = false; JSONObject() }
        val cloud = LinkedCloud(link) { if (valid) rpc else null }
        repeat(2) { assertTrue(runCatching { cloud.call("org_list") }.exceptionOrNull() is CloudFailure) }
        assertEquals(1, calls)
    }
}
