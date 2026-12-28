package app.ouvira

import java.io.Closeable
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun homeIPv4(ip: InetAddress): Boolean = ip is Inet4Address && ip.isSiteLocalAddress

internal fun castRange(value: String?, size: Long): LongRange? {
    if (size <= 0) return null
    if (value == null) return 0L until size
    val match = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE).matchEntire(value) ?: return null
    val (first,last) = match.destructured
    if (first.isEmpty()) {
        val tail = last.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (size - tail.coerceAtMost(size)) until size
    }
    val start = first.toLongOrNull()?.takeIf { it < size } ?: return null
    val end = if (last.isEmpty()) size-1 else last.toLongOrNull()?.coerceAtMost(size-1) ?: return null
    return (start..end).takeUnless { it.isEmpty() }
}

// A capability for one local track, scoped to one receiver, one interface and one screen.
// No file paths are interpreted from requests. The first byte of openAt is exactly the requested offset.
internal class CastStream(
    bind: Inet4Address,
    private val receiver: Inet4Address,
    private val mime: String,
    private val size: Long,
    private val allowed: () -> Boolean,
    private val openAt: (Long) -> InputStream
) : Closeable {
    private val server = ServerSocket()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val closed = AtomicBoolean(false)
    private val pool = Executors.newFixedThreadPool(4)
    private val expires = System.nanoTime() + TimeUnit.HOURS.toNanos(2)
    private val path = "/" + ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    val url: String
    val active get() = !closed.get() && System.nanoTime() - expires < 0

    init {
        require((homeIPv4(bind) && homeIPv4(receiver)) || (bind.isLoopbackAddress && receiver.isLoopbackAddress))
        require(size > 0 && mime.matches(Regex("audio/[a-z0-9.+-]+")))
        server.bind(InetSocketAddress(bind, 0), 4)
        url = "http://${bind.hostAddress}:${server.localPort}$path"
        server.soTimeout = 1500
        pool.execute {
            try {
                while (active && allowed()) {
                    val socket = try { server.accept() } catch (_: java.net.SocketTimeoutException) { continue }
                    if (!active || socket.inetAddress != receiver || clients.size >= 3) {
                        socket.close()
                        continue
                    }
                    clients.add(socket)
                    if (!active) { socket.close(); break }
                    pool.execute {
                        try { socket.use { respond(it) } }
                        catch (_: Exception) { /* Cast closes the old connection when seeking. */ }
                        finally { clients.remove(socket) }
                    }
                }
            } catch (_: Exception) {
                // A route change or a closed screen invalidates the link.
            } finally { close() }
        }
    }

    private fun respond(socket: Socket) {
        socket.soTimeout = 4000
        val input = socket.getInputStream().buffered()
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            if (header.length >= 8192 || System.nanoTime()-limit >= 0) return
            val c = input.read()
            if (c !in 32..126 && c !in listOf(9,10,13)) return
            header.append(c.toChar())
        }
        val lines = header.toString().split("\r\n")
        val request = lines.first().split(" ")
        val out = socket.getOutputStream()
        fun send(code: String, more: String = "") {
            out.write(("HTTP/1.1 $code\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n" +
                more + "\r\n").toByteArray(Charsets.US_ASCII))
        }
        if (request.size != 3 || request[1] != path || !active || !allowed()) return send("404 Not Found")
        if (request[0] == "OPTIONS") return send("204 No Content",
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: Range, Content-Type\r\n")
        if (request[0] !in listOf("HEAD","GET")) return send("405 Method Not Allowed")
        val ranges = lines.drop(1).filter { it.substringBefore(':').trim().equals("Range", true) }
        val range = castRange(ranges.singleOrNull()?.substringAfter(':')?.trim(), size)
        if (range == null || ranges.size > 1) return send("416 Range Not Satisfiable","Content-Range: bytes */$size\r\n")
        var remaining = range.last-range.first+1
        val info = "Content-Type: $mime\r\nAccept-Ranges: bytes\r\nContent-Length: $remaining\r\n"
        if (ranges.isEmpty()) send("200 OK",info)
        else send("206 Partial Content",info+"Content-Range: bytes ${range.first}-${range.last}/$size\r\n")
        if (request[0] == "HEAD") return
        openAt(range.first).use { audio ->
            val bytes = ByteArray(64*1024)
            while (remaining > 0 && active && allowed()) {
                val n = audio.read(bytes,0,minOf(remaining,bytes.size.toLong()).toInt())
                if (n <= 0 || !active) break
                out.write(bytes,0,n)
                remaining -= n
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        pool.shutdownNow()
    }
}
