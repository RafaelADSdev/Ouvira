package app.ouvira

import android.annotation.SuppressLint
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSession
import javax.net.ssl.X509TrustManager

internal const val PC_PORT = 47824
private const val PC_MAX_TRACKS = 500
private const val PC_MAX_TEXT = 200
private const val PC_MAX_DURATION = 604_800_000L
private val pcAddress = Regex(
    "(?:https://)?([0-9]{1,3}(?:\\.[0-9]{1,3}){3})(?::([0-9]{1,5}))?/?(?:#sha256=([0-9a-fA-F]{64}))?"
)
private val pcHash = Regex("[0-9a-fA-F]{64}")
private val pcToken = Regex("[0-9a-f]{64}")
private val pcUuid = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
private val pcMime = Regex("audio/[A-Za-z0-9.+-]{1,60}")

internal enum class PcFault(val message: String) {
    IDENTITY("A identidade do computador não confere, então nada foi enviado. Copie o link de novo e confira a data e a hora dos dois aparelhos."),
    UNREACHABLE("O computador não respondeu. Confira se os dois aparelhos estão na mesma rede e se o compartilhamento continua ligado."),
    CODE("Código incorreto ou vencido. Gere outro no computador."),
    BUSY("Muitas tentativas seguidas. Aguarde um minuto e tente de novo."),
    ENDED("O compartilhamento terminou. Para continuar, gere outro código no computador."),
    MISSING("Este arquivo não está mais disponível no computador."),
    PROTOCOL("O computador enviou uma resposta inesperada. Confira se o Ouvira está atualizado nos dois aparelhos.")
}

/** The message never includes the address, the token or anything the server wrote. */
internal class PcFailure(val fault: PcFault, cause: Throwable? = null) : IOException(fault.message, cause)

internal fun Throwable.pcFailure(): PcFailure? =
    generateSequence(this) { it.cause }.take(12).filterIsInstance<PcFailure>().firstOrNull()

/** A literal private IPv4 and the certificate expected there. No name is ever resolved. */
internal class PcEndpoint private constructor(val host: String, val port: Int, private val pin: ByteArray) {
    val origin get() = "https://$host:$port"

    fun trust() = PcTrust(host, pin.copyOf())
    override fun toString() = "PcEndpoint(redacted)"

    companion object {
        /** The address may carry the fingerprint. When both are given, they must agree. */
        fun parse(address: String, fingerprint: String = ""): PcEndpoint? {
            val (host, port, linked) = pcAddress.matchEntire(address.trim())?.destructured ?: return null
            if (port.isNotEmpty() && port != PC_PORT.toString()) return null
            if (!isPrivateIpv4(host)) return null
            val typed = fingerprint.filterNot { it.isWhitespace() || it == ':' || it == '-' }
            if (typed.isNotEmpty() && !pcHash.matches(typed)) return null
            if (typed.isNotEmpty() && linked.isNotEmpty() && !typed.equals(linked, true)) return null
            val hash = linked.ifEmpty { typed }
            return if (hash.isEmpty()) null else PcEndpoint(host, PC_PORT, bytes(hash))
        }

        /** Contract tests run on loopback with a free port. The screen never calls this. */
        internal fun loopbackForTest(port: Int, fingerprint: String) = PcEndpoint("127.0.0.1", port, bytes(fingerprint))

        private fun bytes(hash: String): ByteArray {
            require(pcHash.matches(hash))
            return ByteArray(32) { hash.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}

internal fun isPrivateIpv4(host: String): Boolean {
    val parts = host.split('.').map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } }
    if (parts.size != 4 || null in parts) return false
    val first = parts[0]
    val second = parts[1] ?: return false
    return first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
}

/**
 * Accepts exactly one certificate: the pinned one, within its dates and issued for this IP.
 * It runs during the handshake, before the code or the token leaves this device.
 */
@SuppressLint("CustomX509TrustManager")
internal class PcTrust(private val host: String, private val pin: ByteArray) : X509TrustManager, HostnameVerifier {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val certificate = chain?.firstOrNull() ?: throw CertificateException("Certificado ausente")
        if (!accepts(certificate)) throw CertificateException("Certificado diferente do informado")
        certificate.checkValidity()
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Uso não permitido")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun verify(hostname: String?, session: SSLSession?): Boolean = hostname == host &&
        runCatching { accepts(session!!.peerCertificates.first() as X509Certificate) }.getOrDefault(false)

    private fun accepts(certificate: X509Certificate) =
        MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(certificate.encoded), pin) &&
            certificate.subjectAlternativeNames.orEmpty().any { it[0] == SAN_IP && it[1] == host }

    private companion object { const val SAN_IP = 7 }
}

internal data class PcTrack(
    val id: String, val title: String, val artist: String, val album: String,
    val durationMs: Long, val mime: String, val size: Long
) {
    val searchText = "$title $artist $album".folded()
}

internal class PcGrant(val token: String, val expiresIn: Long) {
    override fun toString() = "PcGrant(redacted)"
}

internal fun parsePcObject(raw: ByteArray): JSONObject = pcReply {
    JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString())
}

internal fun parsePcGrant(json: JSONObject): PcGrant = pcReply {
    val token = json.pcText("token")
    require(pcToken.matches(token))
    PcGrant(token, json.pcWhole("expiresIn", 1L..7200L))
}

internal fun parsePcTracks(json: JSONObject): List<PcTrack> = pcReply {
    val rows = json.getJSONArray("tracks")
    require(rows.length() <= PC_MAX_TRACKS)
    val tracks = List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        val id = row.pcText("id")
        val mime = row.pcText("mime")
        require(pcUuid.matches(id) && pcMime.matches(mime))
        PcTrack(id.lowercase(), row.pcText("title").ifBlank { "Sem título" }, row.pcText("artist"), row.pcText("album"),
            row.pcWhole("durationMs", 0L..PC_MAX_DURATION), mime, row.pcWhole("size", 0L..Long.MAX_VALUE))
    }
    require(tracks.distinctBy { it.id }.size == tracks.size)
    tracks
}

// org.json converts types silently. The contract does not.
private fun JSONObject.pcText(name: String): String {
    val value = get(name) as? String ?: throw IllegalArgumentException()
    require(value.codePointCount(0, value.length) <= PC_MAX_TEXT)
    return value.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
}

private fun JSONObject.pcWhole(name: String, range: LongRange): Long {
    val value = get(name)
    require(value is Int || value is Long)
    return (value as Number).toLong().also { require(it in range) }
}

private inline fun <T> pcReply(read: () -> T): T = try { read() } catch (error: Exception) {
    throw PcFailure(PcFault.PROTOCOL, error)
} catch (error: StackOverflowError) {
    throw PcFailure(PcFault.PROTOCOL, error) // JSON nested without end
}
