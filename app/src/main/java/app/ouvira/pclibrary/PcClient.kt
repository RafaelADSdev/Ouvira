package app.ouvira

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpRetryException
import java.net.Proxy
import java.net.URL
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import org.json.JSONObject

private const val PC_MAX_REPLY = 4 * 1024 * 1024
private val pcCode = Regex("[0-9]{8}")

/**
 * One paired session. Every call blocks, so use it away from the main thread.
 * The token lives only here and is dropped by [leave].
 */
internal class PcClient(private val endpoint: PcEndpoint) {
    private val trust = endpoint.trust()
    private val sockets = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    private val streams = ConcurrentHashMap.newKeySet<HttpsURLConnection>()
    private var token: String? = null
    private var closed = false
    @Volatile private var catalog = emptyMap<String, PcTrack>()

    /** Returns the lifetime of the session in seconds. */
    fun pair(code: String): Long {
        if (!pcCode.matches(code)) throw PcFailure(PcFault.CODE)
        val grant = parsePcGrant(exchange("POST", "pair", JSONObject().put("code", code), null))
        val accepted = synchronized(this) { (!closed).also { if (it) token = grant.token } }
        if (!accepted) {
            // The person left while the PC was answering. Do not keep the access alive there.
            farewell(grant.token)
            throw PcFailure(PcFault.ENDED)
        }
        return grant.expiresIn
    }

    fun tracks(): List<PcTrack> = parsePcTracks(exchange("GET", "tracks", null, bearer())).also { rows ->
        catalog = rows.associateBy { it.id }
    }

    /** Opens [position] up to [length] bytes, or up to the end when [length] is negative. */
    fun audio(id: String, position: Long, length: Long = -1): PcAudio {
        val track = catalog[id] ?: throw PcFailure(PcFault.MISSING)
        require(position in 0..track.size)
        val count = if (length < 0) track.size - position else minOf(length, track.size - position)
        if (count == 0L) return PcAudio(null, 0) {}
        val connection = connect("audio/${track.id}", bearer())
        streams.add(connection)
        val release = { streams.remove(connection); connection.disconnect() }
        try {
            val last = position + count - 1
            val whole = count == track.size
            if (!whole) connection.setRequestProperty("Range", "bytes=$position-$last")
            val status = connection.status()
            refuse(status, if (whole) 200 else 206, pairing = false)
            bearer() // leave() may have run while the PC was answering
            val range = connection.getHeaderField("Content-Range")
            if ((!whole && range != "bytes $position-$last/${track.size}") ||
                connection.contentLengthLong != count ||
                connection.contentEncoding?.equals("identity", true) == false
            ) throw PcFailure(PcFault.PROTOCOL)
            return PcAudio(connection.inputStream, count, release)
        } catch (error: Exception) {
            release()
            throw explain(error)
        }
    }

    /** Safe to repeat. Cuts active audio before telling the PC. */
    fun leave() {
        val old = synchronized(this) { closed = true; token.also { token = null } }
        catalog = emptyMap()
        streams.toList().forEach { runCatching { it.disconnect() } }
        old?.let(::farewell)
    }

    private fun farewell(old: String) {
        try { exchange("POST", "leave", JSONObject(), old, 3000) }
        catch (_: IOException) { /* The PC still expires the access on its own. */ }
    }

    @Synchronized private fun bearer(): String = token ?: throw PcFailure(PcFault.ENDED)

    private fun connect(path: String, bearer: String?, timeout: Int = 8000): HttpsURLConnection {
        // Skip any proxy: the address is on this network and the reply is for this device only.
        val connection = URL("${endpoint.origin}/v1/$path").openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        connection.sslSocketFactory = sockets
        connection.hostnameVerifier = trust
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = minOf(timeout, 5000)
        connection.readTimeout = timeout
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("Cache-Control", "no-store")
        connection.setRequestProperty("Connection", "close")
        if (bearer != null) connection.setRequestProperty("Authorization", "Bearer $bearer")
        return connection
    }

    private fun exchange(method: String, path: String, body: JSONObject?, bearer: String?, timeout: Int = 8000): JSONObject {
        val connection = connect(path, bearer, timeout)
        try {
            connection.requestMethod = method
            if (body != null) {
                val bytes = body.toString().toByteArray()
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                // A fixed length also stops the platform from silently repeating a single-use code.
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            refuse(connection.status(), 200, pairing = bearer == null)
            return parsePcObject(connection.inputStream.use(::readReply))
        } catch (error: Exception) {
            throw explain(error)
        } finally {
            connection.disconnect()
        }
    }

    private fun readReply(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > PC_MAX_REPLY) throw PcFailure(PcFault.PROTOCOL)
            output.write(buffer, 0, count)
        }
    }

    private fun HttpsURLConnection.status(): Int =
        try { responseCode } catch (error: HttpRetryException) { error.responseCode() }

    private fun refuse(status: Int, expected: Int, pairing: Boolean) {
        if (status == expected) return
        throw PcFailure(when (status) {
            401, 403 -> if (pairing) PcFault.CODE else PcFault.ENDED
            404 -> if (pairing) PcFault.PROTOCOL else PcFault.MISSING
            429 -> PcFault.BUSY
            else -> PcFault.PROTOCOL // includes every redirect
        })
    }

    private fun explain(error: Exception): Exception {
        error.pcFailure()?.let { return it }
        if (error !is IOException) return PcFailure(PcFault.PROTOCOL, error)
        val identity = generateSequence<Throwable>(error) { it.cause }.take(12)
            .any { it is CertificateException || it is SSLPeerUnverifiedException }
        return PcFailure(if (identity) PcFault.IDENTITY else PcFault.UNREACHABLE, error)
    }
}

internal class PcAudio(private val input: InputStream?, val length: Long, private val release: () -> Unit) : Closeable {
    private var remaining = length

    /** Returns -1 only after every promised byte. An early end is a failure, not the end of the song. */
    fun read(buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (remaining == 0L || input == null) return -1
        val count = try { input.read(buffer, offset, minOf(size.toLong(), remaining).toInt()) }
            catch (error: IOException) { throw PcFailure(PcFault.UNREACHABLE, error) }
        if (count < 0) throw PcFailure(PcFault.UNREACHABLE)
        remaining -= count
        return count
    }

    // Disconnecting first avoids draining the rest of the file on every seek.
    override fun close() = release()
}
