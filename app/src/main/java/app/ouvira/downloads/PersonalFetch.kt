package app.ouvira

import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

internal data class FetchedAudio(val file: File, val mime: String, val extension: String)

internal class PersonalSourceException(message: String) : IOException(message)

internal const val MAX_PERSONAL_BYTES = 200L * 1024 * 1024
private const val NETWORK_CHECK_BYTES = 1024 * 1024L
private const val INVALID_RESPONSE = "A origem não entregou um arquivo de áudio válido."
private const val NETWORK_ERROR = "A conexão com a origem foi interrompida."
private const val STORAGE_ERROR = "Não foi possível gravar o arquivo temporário."
private const val SPACE_ERROR = "Não há espaço para baixar este arquivo."
private const val LIMIT_ERROR = "O arquivo ultrapassa o limite de 200 MiB."

internal val personalAudioTypes = mapOf(
    "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/x-m4a" to "m4a",
    "audio/mp3" to "mp3", "audio/m4a" to "m4a",
    "audio/ogg" to "ogg", "audio/flac" to "flac", "audio/x-flac" to "flac",
    "audio/wav" to "wav", "audio/x-wav" to "wav", "audio/aac" to "aac", "audio/opus" to "opus"
)
private val strongTag = Regex("\"[!#-~\\u0080-\\u00FF]*\"")
private val byteRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
private val decimalLength = Regex("[0-9]+")

internal fun Ouvira.checkDownloadNetwork(wifiOnly: Boolean) {
    val connectivity = getSystemService(ConnectivityManager::class.java)
    val capabilities = connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
    if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true ||
        (wifiOnly && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    ) throw IOException("Aguardando uma rede permitida.")
}

internal suspend fun Ouvira.fetchPersonalAudio(
    url: URI,
    folder: File,
    wifiOnly: Boolean,
    progress: suspend (Int) -> Unit
): FetchedAudio = withContext(Dispatchers.IO) {
    fetchPersonalAudio(
        url, folder, progress,
        open = { publicDownloadConnection(url) },
        checkNetwork = { checkDownloadNetwork(wifiOnly) },
        verifyAudio = ::hasAudioWithoutVideo
    )
}

internal suspend fun fetchPersonalAudio(
    url: URI,
    folder: File,
    progress: suspend (Int) -> Unit,
    open: () -> HttpURLConnection,
    checkNetwork: () -> Unit,
    verifyAudio: (File) -> Boolean,
    availableBytes: () -> Long = { folder.usableSpace }
): FetchedAudio {
    if (personalUrl(url.toString()) == null) {
        throw PersonalSourceException("Use um link direto HTTPS para o arquivo de áudio.")
    }
    if (!folder.isDirectory && !folder.mkdirs()) throw PersonalSourceException(STORAGE_ERROR)
    val file = File(folder, "audio.part")
    val state = File(folder, "resume.bin")
    val partial = PartialAudio.read(file, state)

    suspend fun request(resume: PartialAudio?): FetchedAudio? {
        coroutineContext.ensureActive()
        checkNetwork()
        val connection = personalNetworkCall(open)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.useCaches = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (resume != null) connection.setRequestProperty("Range", "bytes=${resume.size}-")
            val status = personalNetworkCall { connection.responseCode }
            coroutineContext.ensureActive()
            if (status == 408 || status == 425 || status == 429 || status in 500..599) {
                throw IOException(NETWORK_ERROR)
            }
            if (resume != null && status == 416) return null
            if (status != 200 && (status != 206 || resume == null)) {
                throw PersonalSourceException("A origem não disponibilizou um arquivo direto de áudio.")
            }

            val mime = connection.getHeaderField("Content-Type")
                ?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val extension = personalAudioTypes[mime]
            val etag = connection.getHeaderField("ETag")?.takeIf(strongTag::matches)
            val fingerprint = etag?.let { sourceFingerprint(url, it, mime) }
            val rawLength = connection.getHeaderField("Content-Length")
            val length = rawLength?.takeIf(decimalLength::matches)?.toLongOrNull()
            val encoding = connection.getHeaderField("Content-Encoding")
            val range = connection.getHeaderField("Content-Range")
            val identity = encoding == null || encoding.equals("identity", ignoreCase = true)

            val confirmed = resume?.takeIf { status == 206 }
            if (confirmed != null && (extension == null || !identity || fingerprint == null ||
                    !confirmed.fingerprint.contentEquals(fingerprint) || !confirmed.matchesRange(range) ||
                    (rawLength != null && length != confirmed.total - confirmed.size))
            ) return null
            if (extension == null || !identity || (rawLength != null && (length == null || length <= 0)) ||
                (confirmed == null && range != null)
            ) throw PersonalSourceException(INVALID_RESPONSE)

            val size = confirmed?.size ?: 0L
            val total = confirmed?.total ?: length
            if (total != null && total > MAX_PERSONAL_BYTES) throw PersonalSourceException(LIMIT_ERROR)
            if (confirmed == null) {
                // Invalidate the previous version before writing any bytes of this response.
                clearPartial(file, state)
                if (total != null && fingerprint != null) {
                    val record = ByteBuffer.allocate(40).putLong(total).put(fingerprint).array()
                    personalStorageCall { state.writeBytes(record) }
                }
            }
            if (availableBytes() < (total?.minus(size) ?: 1L)) throw PersonalSourceException(SPACE_ERROR)
            checkNetwork()
            copyPersonalAudio(connection, file, size, total, progress, checkNetwork, availableBytes)
            coroutineContext.ensureActive()
            if (!verifyAudio(file)) throw PersonalSourceException(INVALID_RESPONSE)
            coroutineContext.ensureActive()
            checkNetwork()
            if (state.exists() && !state.delete()) throw PersonalSourceException(STORAGE_ERROR)
            progress(100)
            coroutineContext.ensureActive()
            return FetchedAudio(file, mime, extension)
        } finally {
            connection.disconnect()
        }
    }

    try {
        val result = request(partial)
        if (result != null) return result
        clearPartial(file, state)
        return checkNotNull(request(null))
    } catch (failure: PersonalSourceException) {
        file.delete()
        state.delete()
        throw failure
    } catch (failure: IOException) {
        coroutineContext.ensureActive()
        throw failure
    }
}

private data class PartialAudio(val size: Long, val total: Long, val fingerprint: ByteArray) {
    fun matchesRange(header: String?): Boolean {
        val range = header?.let(byteRange::matchEntire) ?: return false
        val (start, end, fullSize) = range.destructured
        return start.toLongOrNull() == size && end.toLongOrNull() == total - 1 &&
            fullSize.toLongOrNull() == total
    }

    companion object {
        fun read(file: File, state: File): PartialAudio? {
            val size = file.length()
            if (size <= 0 || state.length() != 40L) return null
            val record = ByteBuffer.wrap(personalStorageCall { state.readBytes() })
            val total = record.long
            if (total !in 1..MAX_PERSONAL_BYTES || size >= total) return null
            val fingerprint = ByteArray(32)
            record.get(fingerprint)
            return PartialAudio(size, total, fingerprint)
        }
    }
}

// Range is confirmed by the response ETag, without storing the opaque server value for If-Range.
private fun sourceFingerprint(url: URI, tag: String, mime: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest("$url\u0000$tag\u0000$mime".toByteArray(Charsets.UTF_8))

private suspend fun copyPersonalAudio(
    connection: HttpURLConnection,
    file: File,
    start: Long,
    total: Long?,
    progress: suspend (Int) -> Unit,
    checkNetwork: () -> Unit,
    availableBytes: () -> Long
) {
    fun percent(bytes: Long) = total?.let { (bytes * 100 / it).toInt().coerceAtMost(99) } ?: -1
    var size = start
    var reported = percent(size)
    var nextNetworkCheck = size + NETWORK_CHECK_BYTES
    progress(reported)
    coroutineContext.ensureActive()
    // The platform stream can include connection details in exceptions. Sanitize before handing off.
    val input = personalNetworkCall { connection.inputStream }
    try {
        personalStorageCall { FileOutputStream(file, start > 0) }.use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val count = personalNetworkCall { input.read(buffer) }
                coroutineContext.ensureActive()
                if (count < 0) break
                val received = size + count
                if (received > MAX_PERSONAL_BYTES) throw PersonalSourceException(LIMIT_ERROR)
                if (total != null && received > total) throw PersonalSourceException(INVALID_RESPONSE)
                if (received >= nextNetworkCheck) {
                    checkNetwork()
                    nextNetworkCheck = received + NETWORK_CHECK_BYTES
                }
                if (total == null && availableBytes() < count) throw PersonalSourceException(SPACE_ERROR)
                personalStorageCall { output.write(buffer, 0, count) }
                size = received
                val current = percent(size)
                if (reported != current) {
                    reported = current
                    progress(current)
                }
            }
        }
    } finally {
        // The reads above establish completeness. Closing must not leak transport details.
        try {
            input.close()
        } catch (_: IOException) {
        }
    }
    if (total != null && size != total) throw IOException(NETWORK_ERROR)
    if (size == 0L) throw PersonalSourceException(INVALID_RESPONSE)
}

private fun clearPartial(file: File, state: File) {
    if ((state.exists() && !state.delete()) || (file.exists() && !file.delete())) {
        throw PersonalSourceException(STORAGE_ERROR)
    }
}

private inline fun <T> personalNetworkCall(block: () -> T): T {
    try {
        return block()
    } catch (failure: PersonalSourceException) {
        // Local validation errors are permanent. Never schedule a network retry for a rejected host.
        throw failure
    } catch (_: IOException) {
        throw IOException(NETWORK_ERROR)
    }
}

private inline fun <T> personalStorageCall(block: () -> T): T {
    try {
        return block()
    } catch (_: IOException) {
        throw PersonalSourceException(STORAGE_ERROR)
    }
}

internal fun hasAudioWithoutVideo(file: File): Boolean {
    return try {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes" &&
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes"
        } finally {
            retriever.release()
        }
    } catch (_: RuntimeException) {
        false
    } catch (_: IOException) {
        false
    }
}
