package app.ouvira

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val RECOGNITION_SAMPLE_RATE = 11_025
internal const val RECOGNITION_REFERENCE_SECONDS = 120
private const val RECORDING_SECONDS = 10
private const val RECORDING_TIMEOUT_NANOS = 15_000_000_000L

internal enum class RecognitionPcmEncoding(val bytes: Int) {
    UNSIGNED_8(1), SIGNED_16(2), SIGNED_24(3), SIGNED_32(4), FLOAT_32(4);

    fun read(pcm: ByteBuffer): Double = when (this) {
        UNSIGNED_8 -> ((pcm.get().toInt() and 0xff) - 128) / 128.0
        SIGNED_16 -> pcm.short / 32768.0
        SIGNED_24 -> {
            val low = pcm.get().toInt() and 0xff
            val middle = pcm.get().toInt() and 0xff
            val high = pcm.get().toInt()
            (low or (middle shl 8) or (high shl 16)) / 8388608.0
        }
        SIGNED_32 -> pcm.int / 2147483648.0
        FLOAT_32 -> pcm.float.toDouble().let { if (it.isFinite()) it.coerceIn(-1.0, 1.0) else 0.0 }
    }
}

internal class RecognitionPcm(sampleRate: Int, maxSeconds: Int) {
    private val sourceRate = sampleRate.also { require(it > 0) }
    private val samples = FloatArray(RECOGNITION_SAMPLE_RATE * maxSeconds)
    private var remaining = sourceRate
    private var weightedSum = 0.0
    var size: Int = 0
        private set
    val full: Boolean get() = size == samples.size

    fun append(bytes: ByteBuffer, channels: Int, encoding: RecognitionPcmEncoding) {
        val pcm = bytes.order(ByteOrder.LITTLE_ENDIAN)
        val frameBytes = channels * encoding.bytes
        if (pcm.remaining() % frameBytes != 0) throw IOException("Quadro PCM incompleto")

        while (pcm.hasRemaining() && !full) {
            var sum = 0.0
            repeat(channels) { sum += encoding.read(pcm) }
            appendSample(sum / channels)
        }
    }

    fun append(samples: ShortArray, count: Int) {
        for (index in 0 until count) {
            if (full) break
            appendSample(samples[index] / 32768.0)
        }
    }

    // Each input sample contributes its overlap with the current output interval.
    // Integer interval lengths preserve phase across buffers without rounding drift.
    private fun appendSample(mono: Double) {
        var available = RECOGNITION_SAMPLE_RATE
        while (available > 0 && !full) {
            val overlap = minOf(remaining, available)
            weightedSum += mono * overlap
            remaining -= overlap
            available -= overlap
            if (remaining == 0) {
                samples[size++] = (weightedSum / sourceRate).toFloat()
                weightedSum = 0.0
                remaining = sourceRate
            }
        }
    }

    fun result(): FloatArray = if (full) samples else samples.copyOf(size)
}

internal interface RecognitionRecording : AutoCloseable {
    val sampleRate: Int
    fun start()
    fun read(buffer: ShortArray): Int
}

internal suspend fun captureRecognitionPcm(recording: RecognitionRecording, onSeconds: (Int) -> Unit): FloatArray =
    captureRecognitionPcm(recording, checkAccess = {}, onSeconds = { onSeconds(it) })

internal suspend fun captureRecognitionPcm(
    recording: RecognitionRecording,
    checkAccess: () -> Unit,
    onSeconds: suspend (Int) -> Unit,
): FloatArray {
    val context = currentCoroutineContext()
    val result = recording.use {
        context.ensureActive()
        checkAccess()
        val pcm = RecognitionPcm(recording.sampleRate, RECORDING_SECONDS)
        val buffer = ShortArray((recording.sampleRate / 50).coerceAtLeast(1))
        var reported = 0
        onSeconds(reported)
        context.ensureActive()
        checkAccess()
        recording.start()

        val started = System.nanoTime()
        while (!pcm.full) {
            context.ensureActive()
            checkAccess()
            if (System.nanoTime() - started >= RECORDING_TIMEOUT_NANOS) {
                throw IOException("Tempo de captura excedido")
            }
            val count = recording.read(buffer)
            if (count !in 0..buffer.size) throw IOException("Falha na leitura do microfone ($count)")
            if (count == 0) {
                delay(10)
                continue
            }
            pcm.append(buffer, count)
            val seconds = pcm.size / RECOGNITION_SAMPLE_RATE
            if (seconds > reported && seconds < RECORDING_SECONDS) {
                context.ensureActive()
                reported = seconds
                onSeconds(reported)
            }
        }
        pcm.result()
    }
    try {
        context.ensureActive()
        checkAccess()
        onSeconds(RECORDING_SECONDS)
        context.ensureActive()
        checkAccess()
        return result
    } catch (e: Throwable) {
        result.fill(0f)
        throw e
    }
}
