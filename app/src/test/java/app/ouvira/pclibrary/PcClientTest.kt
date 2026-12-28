@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import androidx.media3.common.C
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class PcClientTest {
    companion object {
        private lateinit var good: PcTestIdentity
        private lateinit var other: PcTestIdentity
        private lateinit var expired: PcTestIdentity
        @JvmStatic @BeforeClass fun keys() {
            good = PcTestIdentity("ip:127.0.0.1")
            other = PcTestIdentity("ip:192.168.1.10,dns:localhost")
            expired = PcTestIdentity("ip:127.0.0.1", "-10d")
        }
    }

    private val token = "0a".repeat(32)
    private val id = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
    private val song = ByteArray(5000) { (it * 31).toByte() }
    private val grant = PcReply(200, """{"token":"$token","expiresIn":3600}""")
    private val list = PcReply(200, """{"tracks":[{"id":"$id","title":"Brisa","artist":"Lia","album":"","durationMs":123000,"mime":"audio/mpeg","size":5000}]}""")

    private fun audio(request: PcRequest): PcReply {
        val range = request.headers["range"] ?: return PcReply(200, song)
        val (from, to) = range.removePrefix("bytes=").split('-').map { it.toInt() }
        return PcReply(206, song.copyOfRange(from, to + 1), mapOf("Content-Range" to "bytes $from-$to/${song.size}"))
    }
    private fun server(audio: (PcRequest) -> PcReply = ::audio) = PcTestServer(good) { request ->
        when {
            request.path == "/v1/pair" -> grant
            request.headers["authorization"] != "Bearer $token" -> PcReply(401)
            request.path == "/v1/tracks" -> list
            request.path == "/v1/leave" -> PcReply(200, """{"ok":true}""")
            request.path == "/v1/audio/$id" -> audio(request)
            else -> PcReply(404)
        }
    }
    private fun paired(server: PcTestServer) = PcClient(server.endpoint).apply { pair("12345678"); tracks() }
    private fun fault(block: () -> Unit) = assertThrows(PcFailure::class.java) { block() }.fault
    private fun PcAudio.bytes() = use { source ->
        val buffer = ByteArray(700)
        val output = java.io.ByteArrayOutputStream()
        while (true) { val n = source.read(buffer, 0, buffer.size); if (n < 0) break; output.write(buffer, 0, n) }
        output.toByteArray()
    }

    @Test fun pairsListsAndLeavesAsTheContractSays() = server().use { server ->
        val client = PcClient(server.endpoint)
        assertEquals(3600L, client.pair("12345678"))
        assertEquals("Brisa", client.tracks().single().title)
        client.leave()
        client.leave()
        assertEquals(listOf("POST /v1/pair", "GET /v1/tracks", "POST /v1/leave"), server.requests.map { "${it.method} ${it.path}" })
        val (pair, _, leave) = server.requests
        assertEquals("""{"code":"12345678"}""", pair.body)
        assertNull(pair.headers["authorization"])
        assertEquals("application/json", pair.headers["content-type"])
        assertEquals("{}", leave.body)
        assertTrue(server.requests.all { it.headers["cookie"] == null })
        assertEquals(PcFault.ENDED, fault { client.tracks() })
        assertEquals(3, server.requests.size)
    }

    @Test fun wrongFingerprintSendsNothing() = server().use { server ->
        val client = PcClient(PcEndpoint.loopbackForTest(server.port, other.fingerprint))
        assertEquals(PcFault.IDENTITY, fault { client.pair("12345678") })
        assertTrue(server.requests.isEmpty())
    }

    @Test fun rightFingerprintForAnotherAddressSendsNothing() = PcTestServer(other) { grant }.use { server ->
        assertEquals(PcFault.IDENTITY, fault { PcClient(server.endpoint).pair("12345678") })
        assertTrue(server.requests.isEmpty())
    }

    @Test fun expiredCertificateSendsNothing() = PcTestServer(expired) { grant }.use { server ->
        assertEquals(PcFault.IDENTITY, fault { PcClient(server.endpoint).pair("12345678") })
        assertTrue(server.requests.isEmpty())
    }

    @Test fun trustRejectsEmptyChainsAndClientUse() {
        val trust = PcEndpoint.loopbackForTest(1, good.fingerprint).trust()
        trust.checkServerTrusted(arrayOf(good.certificate), "RSA")
        assertThrows(java.security.cert.CertificateException::class.java) { trust.checkServerTrusted(emptyArray(), "RSA") }
        assertThrows(java.security.cert.CertificateException::class.java) { trust.checkServerTrusted(null, "RSA") }
        // Only the leaf counts. The right certificate behind another one proves nothing.
        assertThrows(java.security.cert.CertificateException::class.java) {
            trust.checkServerTrusted(arrayOf(other.certificate, good.certificate), "RSA")
        }
        assertThrows(java.security.cert.CertificateException::class.java) { trust.checkClientTrusted(arrayOf(good.certificate), "RSA") }
        assertEquals(0, trust.acceptedIssuers.size)
        assertFalse(trust.verify("127.0.0.1", null))
    }

    @Test fun redirectsNeverCarryTheCodeOrTheToken() = server().use { target ->
        val away = mapOf("Location" to "https://127.0.0.1:${target.port}/v1/tracks")
        PcTestServer(good) { PcReply(307, headers = away) }.use { server ->
            assertEquals(PcFault.PROTOCOL, fault { PcClient(server.endpoint).pair("12345678") })
            assertEquals(1, server.requests.size)
        }
        server { PcReply(302, headers = away) }.use { server ->
            assertEquals(PcFault.PROTOCOL, fault { paired(server).audio(id, 0) })
        }
        assertTrue(target.requests.isEmpty())
    }

    @Test fun errorsBecomeSafeMessages() {
        listOf(401 to PcFault.CODE, 403 to PcFault.CODE, 429 to PcFault.BUSY, 500 to PcFault.PROTOCOL).forEach { (status, expected) ->
            PcTestServer(good) { PcReply(status, "C:\\segredo") }.use { server ->
                val error = assertThrows(PcFailure::class.java) { PcClient(server.endpoint).pair("12345678") }
                assertEquals(expected, error.fault)
                assertFalse(error.message!!.contains("segredo"))
            }
        }
        server().use { server ->
            assertEquals(PcFault.CODE, fault { PcClient(server.endpoint).pair("1234567a") })
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test fun oversizedListIsRefused() = PcTestServer(good) { request ->
        if (request.path == "/v1/pair") grant else PcReply(200, ByteArray(4 * 1024 * 1024 + 1) { 32 })
    }.use { server -> assertEquals(PcFault.PROTOCOL, fault { paired(server) }) }

    @Test fun readsWholeFilesAndRanges() = server().use { server ->
        val client = paired(server)
        assertArrayEquals(song, client.audio(id, 0).bytes())
        assertArrayEquals(song.copyOfRange(1234, 5000), client.audio(id, 1234).bytes())
        assertArrayEquals(song.copyOfRange(0, 10), client.audio(id, 0, 10).bytes())
        assertEquals(0, client.audio(id, 5000).bytes().size)
        assertEquals(listOf(null, "bytes=1234-4999", "bytes=0-9"), server.requests.drop(2).map { it.headers["range"] })
        assertTrue(server.requests.drop(1).all { it.headers["authorization"] == "Bearer $token" })
        assertEquals(PcFault.MISSING, fault { client.audio("../pair", 0) })
        assertEquals(5, server.requests.size)
    }

    @Test fun refusesRangesThatDoNotMatch() {
        val wrong = listOf(
            PcReply(200, song),
            PcReply(206, song.copyOf(4900)),
            PcReply(206, song.copyOf(4900), mapOf("Content-Range" to "bytes 0-4899/5000")),
            PcReply(206, song.copyOf(4900), mapOf("Content-Range" to "bytes 100-4999/9000")),
            PcReply(206, song.copyOf(10), mapOf("Content-Range" to "bytes 100-4999/5000")),
            PcReply(416)
        )
        wrong.forEach { reply -> server { reply }.use { server ->
            assertEquals(PcFault.PROTOCOL, fault { paired(server).audio(id, 100) })
        } }
        server { PcReply(200, song.copyOf(4999)) }.use { server -> assertEquals(PcFault.PROTOCOL, fault { paired(server).audio(id, 0) }) }
    }

    @Test fun cutOrRevokedAudioIsNotTheEndOfTheSong() {
        server { PcReply(200, song, sent = 1000) }.use { server ->
            assertEquals(PcFault.UNREACHABLE, fault { paired(server).audio(id, 0).bytes() })
        }
        server { PcReply(401) }.use { server -> assertEquals(PcFault.ENDED, fault { paired(server).audio(id, 0) }) }
    }

    @Test fun leavingDuringPairingReturnsTheAccess() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        PcTestServer(good) { request ->
            if (request.path == "/v1/pair") { asked.countDown(); answer.await(5, TimeUnit.SECONDS); grant }
            else PcReply(200, """{"ok":true}""")
        }.use { server ->
            val client = PcClient(server.endpoint)
            var result: PcFault? = null
            val pairing = thread { result = fault { client.pair("12345678") } }
            assertTrue(asked.await(5, TimeUnit.SECONDS))
            client.leave()
            answer.countDown()
            pairing.join(8000)
            assertEquals(PcFault.ENDED, result)
            assertEquals("Bearer $token", server.requests.last { it.path == "/v1/leave" }.headers["authorization"])
        }
    }

    @Test fun media3SourceSeeksWithoutExposingTheAddress() = server().use { server ->
        val client = paired(server)
        val source = PcAudioSource(client)
        val spec = DataSpec.Builder().setUri(pcTrackUri(id)).setPosition(4000).build()
        assertEquals("ouvira-pc://track/$id", spec.uri.toString())
        assertEquals(1000L, source.open(spec))
        val buffer = ByteArray(2000)
        var filled = 0
        while (true) { val n = source.read(buffer, filled, buffer.size - filled); if (n == C.RESULT_END_OF_INPUT) break; filled += n }
        source.close()
        assertNull(source.uri)
        assertArrayEquals(song.copyOfRange(4000, 5000), buffer.copyOf(filled))
        val beyond = assertThrows(DataSourceException::class.java) { source.open(spec.buildUpon().setPosition(5001).build()) }
        assertTrue(DataSourceException.isCausedByPositionOutOfRange(beyond))
        source.close()
        val before = server.requests.size
        assertEquals(PcFault.PROTOCOL, fault { source.open(DataSpec(android.net.Uri.parse("https://example.invalid/a.mp3"))) })
        client.leave()
        assertEquals(PcFault.MISSING, fault { source.open(spec) })
        assertEquals(before + 1, server.requests.size)
    }
}
