package app.ouvira

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

class PersonalFetchTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aPrivateDestinationFailsWithoutOpeningAConnectionOrRetrying() = runBlocking {
        val url = URI("https://127.0.0.1/fixture.mp3")
        val failure = expectFailure<PersonalSourceException> {
            fetchPersonalAudio(url,temporary.newFolder(),{}, { publicDownloadConnection(url) }, {}, { true })
        }
        assertTrue(failure.message.orEmpty().contains("site público"))
    }

    @Test fun savesOriginalBytesAndFinishesProgressAfterVerification() = runBlocking {
        val response = Response(body = "abcdef", type = "Audio/MPEG; name=test")
        val progress = mutableListOf<Int>()
        val result = fetch(temporary.newFolder(), response, progress = { progress.add(it) }, verify = {
            assertEquals(listOf(0, 99), progress)
            it.readText() == "abcdef"
        })
        assertEquals("audio/mpeg", result.mime)
        assertEquals("mp3", result.extension)
        assertArrayEquals("abcdef".toByteArray(), result.file.readBytes())
        assertEquals(listOf(0, 99, 100), progress)
        assertEquals("identity", response.getRequestProperty("Accept-Encoding"))
        assertNull(response.getRequestProperty("Authorization"))
        assertFalse(response.instanceFollowRedirects)
        assertFalse(response.useCaches)
        assertTrue(response.disconnected)
    }

    @Test fun reportsUnknownLengthAndRejectsAnEmptyBody() = runBlocking {
        val progress = mutableListOf<Int>()
        val result = fetch(temporary.newFolder(), Response(body = "stream", length = null),
            progress = { progress.add(it) })
        assertEquals("stream", result.file.readText())
        assertEquals(listOf(-1, 100), progress)
        expectFailure<PersonalSourceException> {
            fetch(temporary.newFolder(), Response(body = "", length = null))
        }
        Unit
    }

    @Test fun resumesOnlyBytesConfirmedByStrongTagAndRange() = runBlocking {
        val folder = temporary.newFolder()
        val interruption = expectFailure<IOException> {
            fetch(folder, Response(body = "abc", length = "6", tag = secretTag, failAtEnd = true))
        }
        assertFalse(interruption is PersonalSourceException)
        assertFalse(interruption.message.orEmpty().contains(secret))
        assertNull(interruption.cause)
        assertEquals("abc", File(folder, "audio.part").readText())
        val state = File(folder, "resume.bin")
        assertEquals(40L, state.length())
        assertFalse(state.readBytes().toString(Charsets.ISO_8859_1).contains(secret))

        val resumed = Response(206, "def", tag = secretTag, range = "bytes 3-5/6")
        val progress = mutableListOf<Int>()
        val result = fetch(folder, resumed, progress = { progress.add(it) })
        assertEquals("bytes=3-", resumed.getRequestProperty("Range"))
        assertEquals("abcdef", result.file.readText())
        assertEquals(listOf(50, 99, 100), progress)
        assertFalse(state.exists())
    }

    @Test fun restartsWhenRangeCannotBeVerified() = runBlocking {
        val unverifiable = listOf(
            Response(206, "def", tag = "\"changed\"", range = "bytes 3-5/6"),
            Response(206, "def", tag = "W/$secretTag", range = "bytes 3-5/6"),
            Response(206, "def", range = "bytes 3-5/6"),
            Response(206, "def", tag = secretTag, range = "bytes 2-4/6"),
            Response(206, "def", tag = secretTag, range = "bytes 3-5/7"),
            Response(206, "def", tag = secretTag, range = "bytes 3-5/6", length = "4"),
            Response(206, "def", tag = secretTag, range = "bytes 3-5/6", encoding = "gzip"),
            Response(416)
        )
        for (unverified in unverifiable) {
            val folder = temporary.newFolder()
            expectFailure<IOException> { fetch(folder, Response(body = "abc", length = "6", tag = secretTag)) }
            val replacement = Response(body = "xyzw")
            val result = fetch(folder, unverified, replacement)
            assertEquals("bytes=3-", unverified.getRequestProperty("Range"))
            assertFalse(unverified.bodyOpened)
            assertNull(replacement.getRequestProperty("Range"))
            assertEquals("xyzw", result.file.readText())
            assertTrue(unverified.disconnected && replacement.disconnected)
        }
    }

    @Test fun fullResponseReplacesPartialAndWeakTagDoesNotEnableResume() = runBlocking {
        for (tag in listOf(secretTag, "W/$secretTag")) {
            val folder = temporary.newFolder()
            expectFailure<IOException> { fetch(folder, Response(body = "abc", length = "6", tag = tag)) }
            val full = Response(body = "xyzw")
            val result = fetch(folder, full)
            assertEquals(if (tag == secretTag) "bytes=3-" else null, full.getRequestProperty("Range"))
            assertEquals("xyzw", result.file.readText())
        }
    }

    @Test fun anIdenticalTagFromAnotherUrlCannotConfirmPreviousBytes() = runBlocking {
        val folder = temporary.newFolder()
        expectFailure<IOException> { fetch(folder, Response(body = "abc", length = "6", tag = secretTag)) }
        val other = URI("https://example.invalid/different.mp3")
        val wrongResource = Response(206, "def", tag = secretTag, range = "bytes 3-5/6")
        val result = fetch(folder, wrongResource, Response(body = "xyzw"), url = other)
        assertFalse(wrongResource.bodyOpened)
        assertEquals("xyzw", result.file.readText())
    }

    @Test fun rejectsRedirectsAuthAndUnsupportedResponsesBeforeOpeningBody() = runBlocking {
        val responses = listOf(
            Response(302), Response(401), Response(403), Response(206),
            Response(body = "page", type = "text/html"),
            Response(body = "compressed", encoding = "gzip"),
            Response(body = "file", length = "invalid"),
            Response(body = "file", length = "+4"),
            Response(body = "file", length = (200L * 1024 * 1024 + 1).toString())
        )
        for (response in responses) {
            expectFailure<PersonalSourceException> { fetch(temporary.newFolder(), response) }
            assertFalse(response.bodyOpened)
            assertTrue(response.disconnected)
        }
        for (invalidUrl in listOf("http://example.invalid/song.mp3", "https://user:password@example.invalid/a.mp3")) {
            expectFailure<PersonalSourceException> { fetch(temporary.newFolder(), url = URI(invalidUrl)) }
        }
    }

    @Test fun rejectsOverflowMediaWithoutAudioAndInsufficientSpace() = runBlocking {
        val responses = listOf(
            Response(body = "overflow", length = "4"),
            Response(body = "not audio"),
            Response(body = "video with audio")
        )
        for (response in responses) {
            val folder = temporary.newFolder()
            val progress = mutableListOf<Int>()
            expectFailure<PersonalSourceException> {
                fetch(folder, response, progress = { progress.add(it) }, verify = { false })
            }
            assertFalse(progress.contains(100))
            assertTrue(folder.listFiles().orEmpty().isEmpty())
        }
        for (length in listOf("5", null)) {
            val folder = temporary.newFolder()
            val response = Response(body = "audio", length = length)
            expectFailure<PersonalSourceException> { fetch(folder, response, space = { 3L }) }
            assertEquals(length == null, response.bodyOpened)
            assertTrue(folder.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun retryableStatusesAndDisallowedNetworkThrowIOException() = runBlocking {
        for (status in listOf(408, 429, 503)) {
            val error = expectFailure<IOException> { fetch(temporary.newFolder(), Response(status)) }
            assertFalse(error is PersonalSourceException)
        }
        val folder = temporary.newFolder()
        val response = Response(body = "audio")
        expectFailure<IOException> {
            fetch(folder, response, checkNetwork = { throw IOException("Aguardando uma rede permitida.") })
        }
        assertFalse(response.disconnected)
        assertFalse(response.bodyOpened)
        assertTrue(folder.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellationClosesConnectionAndKeepsOnlyVerifiablyResumableProgress() = runBlocking {
        val folder = temporary.newFolder()
        val first = Response(body = "abc", length = "6", tag = secretTag)
        val job = launch {
            fetch(folder, first, progress = { if (it > 0) currentCoroutineContext().cancel() })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(first.disconnected)
        val resumed = Response(206, "def", tag = secretTag, range = "bytes 3-5/6")
        assertEquals("abcdef", fetch(folder, resumed).file.readText())
    }

    private suspend fun fetch(
        folder: File,
        vararg responses: Response,
        url: URI = source,
        progress: suspend (Int) -> Unit = {},
        verify: (File) -> Boolean = { true },
        checkNetwork: () -> Unit = {},
        space: () -> Long = { 300L * 1024 * 1024 }
    ): FetchedAudio {
        val iterator = responses.iterator()
        return fetchPersonalAudio(url, folder, progress, { iterator.next() }, checkNetwork, verify, space)
    }

    private suspend inline fun <reified E : Throwable> expectFailure(block: () -> Unit): E {
        try {
            block()
        } catch (error: Throwable) {
            if (error is E) return error
            throw error
        }
        throw AssertionError("Falha esperada: ${E::class.java.simpleName}")
    }

    private class Response(
        private val status: Int = 200,
        body: String = "",
        type: String = "audio/mpeg",
        length: String? = body.length.toString(),
        tag: String? = null,
        range: String? = null,
        encoding: String? = null,
        private val failAtEnd: Boolean = false
    ) : HttpURLConnection(source.toURL()) {
        private val bytes = body.toByteArray()
        private val headers = mapOf(
            "Content-Type" to type, "Content-Length" to length, "ETag" to tag,
            "Content-Range" to range, "Content-Encoding" to encoding
        )
        var disconnected = false
        var bodyOpened = false

        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = headers[name]

        override fun getInputStream(): ByteArrayInputStream {
            bodyOpened = true
            return object : ByteArrayInputStream(bytes) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val read = super.read(buffer, offset, length)
                    if (read < 0 && failAtEnd) throw IOException("Conexão perdida: $source")
                    return read
                }
            }
        }
    }

    private companion object {
        const val secret = "mock-sensitive-value"
        val source = URI("https://example.invalid/audio.mp3?token=$secret")
        const val secretTag = "\"tag-$secret\""
    }
}
