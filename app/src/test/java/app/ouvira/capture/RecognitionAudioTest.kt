package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class RecognitionAudioTest {
    @Test
    fun mixesStereoAndKeepsResamplingPhaseAcrossBuffers() {
        val pcm = RecognitionPcm(48_000, 1)
        val whole = RecognitionPcm(48_000, 1)
        val frames = ShortArray(4_800 * 2) { if (it % 2 == 0) 24_576 else -8_192 }
        for (start in frames.indices step 14) {
            pcm.append(pcm16(frames.copyOfRange(start, minOf(start + 14, frames.size))), 2, RecognitionPcmEncoding.SIGNED_16)
        }
        whole.append(pcm16(frames), 2, RecognitionPcmEncoding.SIGNED_16)

        assertEquals(1_102, pcm.size)
        assertArrayEquals(FloatArray(1_102) { 0.25f }, pcm.result(), 0f)
        assertArrayEquals(whole.result(), pcm.result(), 0f)
    }

    @Test
    fun upsamplingUsesTheExactOutputLengthAndDownsamplingAveragesOverlaps() {
        val up = RecognitionPcm(8_000, 1)
        up.append(ShortArray(8_000) { 16_384 }, 8_000)
        assertTrue(up.full)
        assertArrayEquals(FloatArray(11_025) { 0.5f }, up.result(), 0f)

        val down = RecognitionPcm(22_050, 1)
        down.append(shortArrayOf(16_384, -16_384, 24_576, 8_192), 4)
        assertArrayEquals(floatArrayOf(0f, 0.5f), down.result(), 0f)
    }

    @Test
    fun stopsAtFirst120Seconds() {
        val pcm = RecognitionPcm(RECOGNITION_SAMPLE_RATE, RECOGNITION_REFERENCE_SECONDS)
        val second = ShortArray(RECOGNITION_SAMPLE_RATE) { 8_192 }
        repeat(RECOGNITION_REFERENCE_SECONDS - 1) { pcm.append(second, second.size) }
        assertFalse(pcm.full)

        pcm.append(second, second.size)
        pcm.append(shortArrayOf(-8_192), 1)
        assertTrue(pcm.full)
        assertEquals(1_323_000, pcm.size)
        assertEquals(0.25f, pcm.result().last(), 0f)
    }

    @Test
    fun normalizesWavPcmEncodingsAndSanitizesFloat() {
        assertPcm(RecognitionPcmEncoding.UNSIGNED_8, byteArrayOf(0, 128.toByte(), 192.toByte()), -1f, 0f, 0.5f)
        assertPcm(RecognitionPcmEncoding.SIGNED_16, byteArrayOf(0, -128, 0, 64), -1f, 0.5f)
        assertPcm(RecognitionPcmEncoding.SIGNED_24, byteArrayOf(0, 0, -128, 0, 0, 64), -1f, 0.5f)
        assertPcm(RecognitionPcmEncoding.SIGNED_32, byteArrayOf(0, 0, 0, -128, 0, 0, 0, 64), -1f, 0.5f)
        val floats = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(-3f).putFloat(0.5f).putFloat(2f).putFloat(Float.NaN).putFloat(Float.POSITIVE_INFINITY)
        assertPcm(RecognitionPcmEncoding.FLOAT_32, floats.array(), -1f, 0.5f, 1f, 0f, 0f)
    }

    @Test
    fun rejectsIncompletePcmFrames() {
        val pcm = RecognitionPcm(RECOGNITION_SAMPLE_RATE, 1)
        assertThrows(IOException::class.java) {
            pcm.append(ByteBuffer.wrap(byteArrayOf(0, 0, 0)), 2, RecognitionPcmEncoding.SIGNED_16)
        }
        assertEquals(0, pcm.size)
    }

    @Test
    fun microphoneCapturesTenSecondsAndClosesBeforeReportingCompletion() = runBlocking {
        val recording = FakeRecognitionRecording { buffer ->
            buffer.fill(16_384)
            buffer.size - 1
        }
        val progress = mutableListOf<Int>()
        val result = captureRecognitionPcm(recording) { seconds ->
            if (seconds == 10) assertEquals(1, recording.closes)
            progress.add(seconds)
        }

        assertArrayEquals(FloatArray(110_250) { 0.5f }, result, 0f)
        assertEquals((0..10).toList(), progress)
        assertEquals(1, recording.closes)
    }

    @Test
    fun cancellationClosesTheMicrophoneWhileWaitingForSamples() = runBlocking {
        val recording = FakeRecognitionRecording { 0 }
        val progress = mutableListOf<Int>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            captureRecognitionPcm(recording, progress::add)
        }
        assertTrue(recording.started)

        job.cancelAndJoin()

        assertEquals(listOf(0), progress)
        assertEquals(1, recording.closes)
    }

    @Test
    fun hidingTheScreenBeforeStartingClosesTheRecorderWithoutReading() {
        var visible = true
        val recording = FakeRecognitionRecording { error("A captura não deveria ler amostras") }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                captureRecognitionPcm(recording, checkAccess = {
                    if (!visible) throw CancellationException()
                }) { visible = false }
            }
        }
        assertFalse(recording.started)
        assertEquals(1, recording.closes)
    }

    @Test
    fun revokingPermissionAfterStartClosesTheMicrophoneBeforeTheNextRead() {
        var granted = true
        var reads = 0
        val recording = FakeRecognitionRecording { buffer ->
            reads++
            granted = false
            buffer.size
        }
        val progress = mutableListOf<Int>()
        assertThrows(SecurityException::class.java) {
            runBlocking {
                captureRecognitionPcm(recording, checkAccess = {
                    if (!granted) throw SecurityException()
                }) { progress.add(it) }
            }
        }
        assertTrue(recording.started)
        assertEquals(1, reads)
        assertEquals(listOf(0), progress)
        assertEquals(1, recording.closes)
    }

    @Test
    fun hidingTheScreenDuringCaptureEndsProgressWithoutReturningSamples() {
        var visible = true
        val recording = FakeRecognitionRecording { buffer -> buffer.size }
        val progress = mutableListOf<Int>()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                captureRecognitionPcm(recording, checkAccess = {
                    if (!visible) throw CancellationException()
                }) { seconds ->
                    progress.add(seconds)
                    if (seconds == 1) visible = false
                }
            }
        }
        assertEquals(listOf(0, 1), progress)
        assertEquals(1, recording.closes)
    }

    @Test
    fun readFailureClosesTheMicrophoneAndPropagatesAnError() {
        val recording = FakeRecognitionRecording { -6 }
        val error = assertThrows(IOException::class.java) {
            runBlocking { captureRecognitionPcm(recording) {} }
        }

        assertTrue(error.message.orEmpty().contains("-6"))
        assertEquals(1, recording.closes)
    }

    @Test
    fun callbackFailureClosesTheMicrophoneWithoutStartingIt() {
        val recording = FakeRecognitionRecording { error("A captura não deveria ler amostras") }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { captureRecognitionPcm(recording) { error("Progresso indisponível") } }
        }

        assertEquals("Progresso indisponível", error.message)
        assertFalse(recording.started)
        assertEquals(1, recording.closes)
    }

    private fun assertPcm(encoding: RecognitionPcmEncoding, bytes: ByteArray, vararg expected: Float) {
        val pcm = RecognitionPcm(RECOGNITION_SAMPLE_RATE, 1)
        pcm.append(ByteBuffer.wrap(bytes), 1, encoding)
        assertArrayEquals(expected, pcm.result(), 0f)
    }

    private fun pcm16(samples: ShortArray): ByteBuffer =
        ByteBuffer.allocate(samples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (sample in samples) putShort(sample)
            flip()
        }

    private class FakeRecognitionRecording(private val readSamples: (ShortArray) -> Int) : RecognitionRecording {
        override val sampleRate = 44_100
        var started = false
            private set
        var closes = 0
            private set

        override fun start() { started = true }
        override fun read(buffer: ShortArray): Int = readSamples(buffer)
        override fun close() { closes++ }
    }
}
