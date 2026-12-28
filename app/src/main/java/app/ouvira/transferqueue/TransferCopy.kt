package app.ouvira

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32

private const val COPY_BUFFER_BYTES = 64 * 1024
private val driveChecksum = Regex("[0-9a-fA-F]{32}")

internal fun requireDownloadSpace(free: Long, reserve: Long, bytes: Long) {
    val reserved = reserve.coerceAtLeast(0)
    if (free < reserved || bytes.coerceAtLeast(0) > free - reserved) throw DownloadSpaceException()
}

internal data class TransferContents(val length: Long, val crc: Long)

internal suspend fun copyTransfer(
    input: InputStream,
    output: OutputStream,
    expectedBytes: Long,
    driveRevision: String?,
    requireRoom: (Long) -> Unit,
    progress: suspend (Long) -> Unit
): TransferContents {
    // Drive uses a numeric version when it cannot provide the file's MD5.
    val md5 = if (driveRevision != null && driveChecksum.matches(driveRevision)) MessageDigest.getInstance("MD5") else null
    val crc = CRC32()
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var written = 0L
    val coroutine = currentCoroutineContext()
    while (true) {
        coroutine.ensureActive()
        val count = input.read(buffer)
        coroutine.ensureActive()
        if (count < 0) break
        if (count == 0 || (expectedBytes >= 0 && count > expectedBytes - written)) {
            throw IOException("Tamanho inesperado no download.")
        }
        val remaining = if (expectedBytes < 0) count.toLong() else expectedBytes - written
        requireRoom(remaining)
        coroutine.ensureActive()
        output.write(buffer, 0, count)
        crc.update(buffer, 0, count)
        md5?.update(buffer, 0, count)
        written += count
        progress(written)
    }
    if (written == 0L || (expectedBytes >= 0 && written != expectedBytes)) {
        throw IOException("Download incompleto.")
    }
    if (md5 != null && !md5.digest().joinToString("") { "%02x".format(it) }.equals(driveRevision, ignoreCase = true)) {
        throw IOException("O conteúdo do Drive mudou durante o download.")
    }
    return TransferContents(written, crc.value)
}

internal suspend fun verifyTransfer(input: InputStream, expected: TransferContents) {
    val crc = CRC32()
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var remaining = expected.length
    val coroutine = currentCoroutineContext()
    while (true) {
        coroutine.ensureActive()
        val count = input.read(buffer)
        coroutine.ensureActive()
        if (count < 0) break
        if (count == 0 || count > remaining) throw IOException("Tamanho inválido na cópia.")
        remaining -= count
        crc.update(buffer, 0, count)
    }
    if (remaining != 0L || crc.value != expected.crc) throw IOException("Falha ao conferir a cópia.")
}
