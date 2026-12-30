package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext

private const val PAGE_TOO_LARGE = "A página ultrapassa 1 MiB. Use o link direto do arquivo."
private const val UNSUPPORTED_PAGE = "Use um arquivo de áudio, uma playlist M3U ou uma página ou feed que ofereça áudio para baixar."
private const val UNSAFE_ADDRESS = "Confira o endereço. Use um site público com HTTPS."

internal fun publicDownloadConnection(url: URI): HttpURLConnection {
    val addresses = InetAddress.getAllByName(url.host)
    if (addresses.isEmpty() || addresses.any {
        it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isSiteLocalAddress ||
            it.isMulticastAddress || (it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc)
    }) throw PersonalSourceException(UNSAFE_ADDRESS)
    return url.toURL().openConnection() as HttpsURLConnection
}

private suspend fun HttpURLConnection.readPage(checkAccess: () -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    inputStream.use { input ->
        while (true) {
            coroutineContext.ensureActive()
            checkAccess()
            val count = input.read(buffer, 0, minOf(buffer.size, MAX_PAGE_BYTES + 1 - bytes.size()))
            if (count < 0) break
            if (bytes.size() + count > MAX_PAGE_BYTES) throw PersonalSourceException(PAGE_TOO_LARGE)
            bytes.write(buffer, 0, count)
        }
    }
    return bytes.toByteArray()
}

// Only the page explicitly submitted by the person is inspected. Other hosts are presented for
// confirmation as individual files and are never probed while gathering options.
internal suspend fun findPageAudio(
    page: URI, checkAccess: () -> Unit, open: (URI) -> HttpURLConnection = ::publicDownloadConnection
): List<OfferedAudio> {
    try {
        return withTimeoutOrNull(25_000) {
            var current = extractionUrl(page.toString()) ?: throw PersonalSourceException(UNSAFE_ADDRESS)
            for (redirect in 0..3) {
                coroutineContext.ensureActive()
                checkAccess()
                val connection = open(current)
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 8_000
                    connection.readTimeout = 10_000
                    connection.useCaches = false
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    connection.setRequestProperty("Accept", (pageTypes + audioPlaylistTypes).joinToString(","))
                    val status = connection.responseCode
                    coroutineContext.ensureActive()
                    checkAccess()
                    if (status in listOf(301, 302, 303, 307, 308)) {
                        val next = current.resolveOffer(connection.getHeaderField("Location").orEmpty())
                        if (next == null || !next.host.equals(page.host, true) || next == current || redirect == 3)
                            throw PersonalSourceException("O endereço mudou. Cole o link final da página.")
                        current = next
                        continue
                    }
                    if (status != 200) throw PersonalSourceException("A página está indisponível ou exige acesso.")
                    val type = connection.getHeaderField("Content-Type").orEmpty()
                    val mime = type.substringBefore(';').trim().lowercase()
                    val length = connection.getHeaderField("Content-Length")?.toLongOrNull()
                    if (mime in personalAudioTypes) {
                        if (length != null && length > MAX_PERSONAL_BYTES)
                            throw PersonalSourceException("O arquivo ultrapassa o limite de 200 MiB.")
                        val item = offeredAttachment(current, mime, connection.getHeaderField("Content-Disposition").orEmpty(), length)
                            ?: throw PersonalSourceException(UNSUPPORTED_PAGE)
                        return@withTimeoutOrNull listOf(item)
                    }
                    val playlist = mime in audioPlaylistTypes || (mime in setOf("text/plain", "application/octet-stream", "") &&
                        current.path.endsWith(".m3u", ignoreCase = true))
                    if (!playlist && mime !in pageTypes) throw PersonalSourceException(UNSUPPORTED_PAGE)
                    if (length != null && length > MAX_PAGE_BYTES) throw PersonalSourceException(PAGE_TOO_LARGE)
                    val body = connection.readPage(checkAccess)
                    if (length != null && length != body.size.toLong()) throw IOException()
                    coroutineContext.ensureActive()
                    checkAccess()
                    return@withTimeoutOrNull if (playlist) extractPlaylistAudio(current, body) else extractPageAudio(current, body, type)
                } finally {
                    connection.disconnect()
                }
            }
            throw PersonalSourceException(UNSUPPORTED_PAGE)
        } ?: throw PersonalSourceException("A página demorou para responder. Tente novamente.")
    } catch (e: CancellationException) {
        throw e
    } catch (e: PersonalSourceException) {
        throw e
    } catch (_: Exception) {
        coroutineContext.ensureActive()
        // Library and platform exceptions may contain a URL with private query parameters.
        throw PersonalSourceException("Não foi possível ler a página. Confira o link e a conexão.")
    }
}
