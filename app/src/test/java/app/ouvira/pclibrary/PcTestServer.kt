package app.ouvira

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

/** A throwaway key made by the JDK for each run, so no private key is ever versioned. */
internal class PcTestIdentity(san: String, startDate: String = "-1d") {
    private val password = "ouvira-teste".toCharArray()
    val store: KeyStore
    val certificate: X509Certificate
    val fingerprint: String

    init {
        val file = File.createTempFile("ouvira-pc", ".jks").also { check(it.delete()) }
        try {
            val tool = File(System.getProperty("java.home"), "bin/keytool").path
            val process = ProcessBuilder(tool, "-genkeypair", "-alias", "pc", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=Ouvira PC", "-startdate", startDate, "-validity", "2", "-ext", "san=$san", "-storetype", "JKS",
                "-keystore", file.path, "-storepass", String(password), "-keypass", String(password))
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
            store = KeyStore.getInstance("JKS").apply { file.inputStream().use { load(it, password) } }
        } finally { file.delete() }
        certificate = store.getCertificate("pc") as X509Certificate
        fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }
    }

    // Use the same TLS provider as the Robolectric runtime. Forcing SunJSSE
    // while Conscrypt is first makes initialization depend on test order.
    fun context(): SSLContext = SSLContext.getInstance("TLS").apply {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        init(keys.keyManagers, null, null)
    }
}

internal class PcRequest(val method: String, val path: String, val headers: Map<String, String>, val body: String)

/** [sent] shorter than [body] simulates a connection cut in the middle. */
internal class PcReply(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap(),
    val sent: Int = body.size) {
    constructor(status: Int, body: String) : this(status, body.toByteArray(), mapOf("Content-Type" to "application/json"))
}

internal class PcTestServer(identity: PcTestIdentity, private val answer: (PcRequest) -> PcReply) : Closeable {
    private val socket = identity.context().serverSocketFactory
        .createServerSocket(0, 20, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    val requests = CopyOnWriteArrayList<PcRequest>()
    val endpoint = PcEndpoint.loopbackForTest(socket.localPort, identity.fingerprint)
    val port get() = socket.localPort

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: return@thread
                thread(isDaemon = true) { runCatching { client.use(::serve) } }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 5000
        val input = BufferedInputStream(client.getInputStream())
        val (method, path) = input.line().split(' ')
        val headers = generateSequence { input.line().ifEmpty { null } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
        var filled = 0
        while (filled < body.size) filled += input.read(body, filled, body.size - filled).also { check(it > 0) }
        val request = PcRequest(method, path, headers, String(body))
        requests.add(request)
        val reply = answer(request)
        val head = buildString {
            append("HTTP/1.1 ${reply.status} X\r\nContent-Length: ${reply.body.size}\r\nConnection: close\r\n")
            reply.headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        client.getOutputStream().apply { write(head.toByteArray()); write(reply.body, 0, reply.sent); flush() }
    }

    private fun InputStream.line(): String = buildString {
        while (true) when (val next = read()) { -1 -> error("fim"); 10 -> return@buildString; 13 -> Unit; else -> append(next.toChar()) }
    }

    override fun close() = socket.close()
}
