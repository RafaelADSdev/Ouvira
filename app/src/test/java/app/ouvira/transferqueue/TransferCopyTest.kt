package app.ouvira

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class TransferCopyTest {
    @Test fun unknownSizeStopsBeforeWritingThroughTheReserve() = runBlocking {
        val payload = ByteArray(96 * 1024)
        val output = ByteArrayOutputStream()
        val reserve = 512 * STORAGE_MIB
        val free = reserve + 80 * 1024
        val error = runCatching {
            copyTransfer(payload.inputStream(), output, -1, null, { bytes ->
                requireDownloadSpace(free - output.size(), reserve, bytes)
            }) {}
        }.exceptionOrNull()

        assertTrue(error is DownloadSpaceException)
        assertEquals(64 * 1024, output.size())
    }

    @Test fun knownSizeRejectsShortAndOversizedStreams() = runBlocking {
        val payload = byteArrayOf(1, 2, 3, 4)
        for (expected in listOf(3L, 5L)) {
            val output = ByteArrayOutputStream()
            val error = runCatching {
                copyTransfer(payload.inputStream(), output, expected, null, {}) {}
            }.exceptionOrNull()
            assertTrue(error is IOException)
            if (expected == 3L) assertEquals(0, output.size())
        }
    }

    @Test fun cancellationWhileReadingPreventsTheReturnedChunkFromBeingWritten() = runBlocking {
        val output = ByteArrayOutputStream()
        val copy = launch {
            val writer = currentCoroutineContext().job
            val input = object : InputStream() {
                override fun read(): Int = error("Expected a block read")

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    writer.cancel()
                    buffer[offset] = 1
                    return 1
                }
            }
            copyTransfer(input, output, -1, null, {}) {}
        }
        copy.join()
        assertTrue(copy.isCancelled)
        assertEquals(0, output.size())
    }

    @Test fun sameSizeResponseFromAnotherDriveRevisionIsRejected() = runBlocking {
        val revision = "900150983cd24fb0d6963f7d28e17f72" // MD5 of abc
        val verified = copyTransfer("abc".byteInputStream(), ByteArrayOutputStream(), 3, revision, {}) {}
        verifyTransfer("abc".byteInputStream(), verified)
        assertTrue(runCatching { verifyTransfer("ab".byteInputStream(), verified) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { verifyTransfer("abd".byteInputStream(), verified) }.exceptionOrNull() is IOException)
        assertTrue(runCatching {
            copyTransfer("abd".byteInputStream(), ByteArrayOutputStream(), 3, revision, {}) {}
        }.exceptionOrNull() is IOException)
    }

    @Test fun reserveAllowsExactFitAndRejectsAlreadyLowVolume() {
        requireDownloadSpace(Long.MAX_VALUE, Long.MAX_VALUE, 0)
        requireDownloadSpace(150, 100, 50)
        assertTrue(runCatching { requireDownloadSpace(99, 100, 0) }.exceptionOrNull() is DownloadSpaceException)
        assertTrue(runCatching { requireDownloadSpace(Long.MAX_VALUE, Long.MAX_VALUE, 1) }
            .exceptionOrNull() is DownloadSpaceException)
    }
}
