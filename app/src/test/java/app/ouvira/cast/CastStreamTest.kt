package app.ouvira

import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class CastStreamTest {
    private fun address(host: String) = InetAddress.getByName(host) as Inet4Address
    @Test fun rangeValidationHandlesOpenSuffixAndOverflow() {
        assertEquals(0L..11L,castRange(null,12))
        assertEquals(4L..11L,castRange("bytes=4-",12))
        assertEquals(8L..11L,castRange("bytes=-4",12))
        assertEquals(3L..11L,castRange("bytes=3-222",12))
        for (invalid in listOf("bytes=-","bytes=0-3,7-8","bytes=9-3","bytes=12-","bytes=-0","bytes=999999999999999999999-","lines=0-2"))
            assertNull(castRange(invalid,12))
    }

    @Test fun receiverMustBeOnTheSamePrivateNetwork() {
        val local = address("192.168.1.3")
        assertTrue(sameCastNetwork(local,address("192.168.1.100"),24))
        for (host in listOf("192.168.1.3","192.168.2.1","192.168.1.255","192.168.1.0","8.8.8.8","127.0.0.1"))
            assertFalse(sameCastNetwork(local,address(host),24))
    }

    @Test fun realLoopbackServesOnlySelectedBytesAndRejectsUnknownLinks() {
        val local = address("127.0.0.1")
        val allowed = AtomicBoolean(true)
        val data = ByteArray(24) { ('a'.code + it).toByte() }
        val stream = CastStream(local,local,"audio/mpeg",data.size.toLong(),allowed::get) {
            data.inputStream(it.toInt(),data.size-it.toInt())
        }
        val url = URI(stream.url)
        fun send(method:String = "GET",path:String = url.path,range:String = ""): String =
            Socket(local,url.port).use { socket ->
                socket.soTimeout=3000
                socket.getOutputStream().write("$method $path HTTP/1.1\r\nHost: localhost\r\n$range\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readText()
            }
        stream.use {
            assertTrue(send().endsWith("abcdefghijklmnopqrstuvwx"))
            assertTrue(send("HEAD").endsWith("\r\n\r\n"))
            assertTrue(send(path="/").startsWith("HTTP/1.1 404"))
            assertTrue(send("POST").startsWith("HTTP/1.1 405"))
            val part = send(range="Range: bytes=5-8\r\n")
            assertTrue(part.startsWith("HTTP/1.1 206"))
            assertTrue(part.contains("Content-Range: bytes 5-8/24"))
            assertTrue(part.endsWith("fghi"))
            assertTrue(send(range="Range: bytes=25-\r\n").startsWith("HTTP/1.1 416"))
        }
        assertFalse(stream.active)
        assertTrue(runCatching { send() }.isFailure)
    }
}
