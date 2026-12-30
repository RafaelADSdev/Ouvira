package app.ouvira

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import de.sciss.jump3r.mp3.MP3Data
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal val PERSONAL_MP3_RATES = listOf(128, 192, 256, 320)

private const val MAX_PERSONAL_ENCODE_INPUT_BYTES = 200L * 1024 * 1024
private const val MAX_DECODED_SECONDS = 4L * 3_600L
private const val MIN_INPUT_DURATION_SECONDS = 0.02
private const val STREAM_BUFFER_BYTES = 32 * 1024
private const val MAX_RAW_EXTRACTOR_BYTES = 1024 * 1024
private const val PCM_CHUNK_FRAMES = 1_152 * 2
private const val SPACE_CHECK_INTERVAL_BYTES = 256 * 1024L
private const val SPACE_SAFETY_MARGIN_BYTES = 32 * 1024L
private const val CODEC_WAIT_MICROS = 10_000L
private const val CODEC_STALL_NANOS = 10_000_000_000L

private const val MIN_INPUT_PEAK = 1e-4
private const val MIN_INPUT_RMS = 1e-5
private const val MIN_OUTPUT_PEAK = 1e-4
private const val MIN_OUTPUT_RMS = 1e-5
private const val MAX_BITRATE_REL_TOLERANCE = 0.10
private const val MAX_DURATION_SHORTFALL_SECONDS = 0.06
private const val MAX_DURATION_EXCESS_SECONDS = 0.35

private val MPEG1_LAYER3_BITRATES = intArrayOf(
    0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
)
private val MPEG2_LAYER3_BITRATES = intArrayOf(
    0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
)
private val MPEG1_SAMPLE_RATES = intArrayOf(44_100, 48_000, 32_000, 0)
private val MPEG2_SAMPLE_RATES = intArrayOf(22_050, 24_000, 16_000, 0)
private val MPEG25_SAMPLE_RATES = intArrayOf(11_025, 12_000, 8_000, 0)

private val EXTENSIBLE_SUBFORMAT_TAIL = byteArrayOf(
    0x00, 0x00, 0x10, 0x00,
    0x80.toByte(), 0x00, 0x00, 0xAA.toByte(),
    0x00, 0x38, 0x9B.toByte(), 0x71
)

internal class PersonalEncodingException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

internal enum class PcmSampleEncoding(val bytesPerSample: Int) {
    UNSIGNED_8(1),
    SIGNED_16_LE(2),
    SIGNED_24_LE(3),
    SIGNED_32_LE(4),
    FLOAT_32_LE(4),
    FLOAT_64_LE(8);

    fun readNormalized(bytes: ByteArray, offset: Int): Double = when (this) {
        UNSIGNED_8 -> ((bytes[offset].toInt() and 0xFF) - 128) / 128.0
        SIGNED_16_LE -> {
            val s = (bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)
            s / 32_768.0
        }
        SIGNED_24_LE -> {
            val s = (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                (bytes[offset + 2].toInt() shl 16)
            s / 8_388_608.0
        }
        SIGNED_32_LE -> {
            val s = readInt32Le(bytes, offset)
            s / 2_147_483_648.0
        }
        FLOAT_32_LE -> {
            val value = Float.fromBits(readInt32Le(bytes, offset)).toDouble()
            if (value.isFinite()) value.coerceIn(-1.0, 1.0) else 0.0
        }
        FLOAT_64_LE -> {
            val low = readInt32Le(bytes, offset).toLong() and 0xFFFF_FFFFL
            val high = readInt32Le(bytes, offset + 4).toLong() shl 32
            val value = Double.fromBits(low or high)
            if (value.isFinite()) value.coerceIn(-1.0, 1.0) else 0.0
        }
    }
}

internal interface PcmChunkSink {
    suspend fun onFormat(sampleRate: Int, channels: Int, estimatedDurationSeconds: Double?)
    suspend fun onPcmBytes(bytes: ByteArray, offset: Int, length: Int, encoding: PcmSampleEncoding, progressFraction: Double?)
    suspend fun onPcmBuffer(buffer: ByteBuffer, encoding: PcmSampleEncoding, progressFraction: Double?)
}

internal fun interface PcmDecodeSource {
    suspend fun decode(sink: PcmChunkSink)
}

internal interface Pcm16Mp3Sink : Closeable {
    fun write(pcm: ByteArray, offset: Int, length: Int)
}

internal fun interface Pcm16Mp3SinkFactory {
    fun create(output: OutputStream, sampleRate: Int, channels: Int, bitrateKbps: Int): Pcm16Mp3Sink
}

internal data class PersonalMp3Inspection(
    val frameCount: Int,
    val totalFrameBytes: Long,
    val sampleRate: Int,
    val channels: Int,
    val samplesPerFrame: Int,
    val headerBitrateKbps: Int,
    val effectiveBitrateKbps: Double,
    val durationSeconds: Double,
    val decodedSamplesPerChannel: Long,
    val peakAmplitude: Double,
    val rmsAmplitude: Double
)

private val defaultMp3SinkFactory = Pcm16Mp3SinkFactory { output, sampleRate, channels, bitrateKbps ->
    val delegate = PersonalMp3Encoder(output, sampleRate, channels, bitrateKbps)
    object : Pcm16Mp3Sink {
        override fun write(pcm: ByteArray, offset: Int, length: Int) = delegate.write(pcm, offset, length)
        override fun close() = delegate.close()
    }
}

private val verifiedMp3Rates: List<Int> by lazy {
    probeAvailableMp3Rates(::canInitializeMp3Rate)
}

/**
 * Lists the MP3 target bitrates (in kbps) verified as operational in this installation.
 * Android does not natively guarantee an MP3 encoder; each rate is probed against
 * [PersonalMp3Encoder] so unavailable rates are never advertised.
 */
internal fun availableMp3Rates(): List<Int> = verifiedMp3Rates

internal fun probeAvailableMp3Rates(supportsRate: (Int) -> Boolean): List<Int> =
    PERSONAL_MP3_RATES.filter { rate ->
        try {
            supportsRate(rate)
        } catch (_: Throwable) {
            false
        }
    }

private fun canInitializeMp3Rate(bitrateKbps: Int): Boolean {
    if (bitrateKbps !in PERSONAL_MP3_RATES) return false
    return try {
        val probeOut = ByteArrayOutputStream(2_048)
        val probePcm = ByteArray(1_152 * 4)
        for (frame in 0 until 1_152) {
            val sample = if ((frame / 16) % 2 == 0) 8_192 else -8_192
            val low = (sample and 0xFF).toByte()
            val high = ((sample ushr 8) and 0xFF).toByte()
            val base = frame * 4
            probePcm[base] = low
            probePcm[base + 1] = high
            probePcm[base + 2] = low
            probePcm[base + 3] = high
        }
        PersonalMp3Encoder(probeOut, 44_100, 2, bitrateKbps).use { encoder ->
            encoder.write(probePcm, 0, probePcm.size)
        }
        probeOut.size() > 0
    } catch (_: Throwable) {
        false
    }
}

/**
 * Decodes an authorized local audio [input] file to interleaved signed 16-bit little-endian PCM
 * via [MediaExtractor]/[MediaCodec] (with streaming RIFF/WAVE support) and encodes a verified MP3
 * at [bitrate] kbps into [output] using [PersonalMp3Encoder].
 */
internal suspend fun encodePersonalMp3(
    input: File,
    output: File,
    bitrate: Int,
    progress: suspend (Int) -> Unit
) {
    currentCoroutineContext().ensureActive()
    require(bitrate in PERSONAL_MP3_RATES) { "Taxa MP3 inválida: $bitrate kbps." }
    if (bitrate !in availableMp3Rates()) {
        throw PersonalEncodingException("Codificador MP3 indisponível para $bitrate kbps.")
    }
    val inputCanonical = runCatching { input.canonicalFile }.getOrElse { input.absoluteFile.normalize() }
    val outputCanonical = runCatching { output.canonicalFile }.getOrElse { output.absoluteFile.normalize() }
    require(inputCanonical != outputCanonical) { "O arquivo de saída deve ser diferente da origem." }

    withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!input.isFile) {
            throw PersonalEncodingException("Arquivo de entrada inexistente ou inacessível.")
        }
        val length = input.length()
        if (length <= 0L) {
            throw PersonalEncodingException("Arquivo de áudio vazio.")
        }
        if (length > MAX_PERSONAL_ENCODE_INPUT_BYTES) {
            throw PersonalEncodingException("O arquivo ultrapassa o limite de 200 MiB para conversão.")
        }

        val source = selectDecodeSource(input)
        val parent = output.absoluteFile.parentFile
            ?: throw PersonalEncodingException("Pasta de destino inválida para conversão.")
        encodePersonalPcmToMp3(
            source = source,
            output = output,
            bitrate = bitrate,
            progress = progress,
            availableBytes = { parent.usableSpace },
            sinkFactory = defaultMp3SinkFactory
        )
    }
}

internal suspend fun encodePersonalPcmToMp3(
    source: PcmDecodeSource,
    output: File,
    bitrate: Int,
    progress: suspend (Int) -> Unit,
    availableBytes: () -> Long,
    sinkFactory: Pcm16Mp3SinkFactory = defaultMp3SinkFactory
) {
    val context = currentCoroutineContext()
    context.ensureActive()
    require(bitrate in PERSONAL_MP3_RATES) { "Taxa MP3 inválida: $bitrate kbps." }

    val parent = output.absoluteFile.parentFile
        ?: throw PersonalEncodingException("Pasta de destino inválida.")
    if (!parent.isDirectory && !parent.mkdirs()) {
        throw PersonalEncodingException("Não foi possível preparar a pasta temporária.")
    }

    val staging = try {
        File.createTempFile(".ouvira-encode-", ".mp3.part", parent)
    } catch (e: IOException) {
        throw PersonalEncodingException("Não foi possível criar o arquivo temporário de conversão.", e)
    }

    var moved = false
    var committed = false
    try {
        var lastReported = -1
        suspend fun reportPercent(value: Int) {
            context.ensureActive()
            val bounded = value.coerceIn(0, 99)
            if (bounded > lastReported) {
                lastReported = bounded
                progress(bounded)
                context.ensureActive()
            }
        }

        reportPercent(0)

        val summary = BufferedOutputStream(FileOutputStream(staging), STREAM_BUFFER_BYTES).use { rawOut ->
            val guardedOut = GuardedStagingOutputStream(rawOut, availableBytes)
            val pipeline = StreamingPcm16ToMp3Pipeline(
                bitrateKbps = bitrate,
                output = guardedOut,
                availableBytes = availableBytes,
                sinkFactory = sinkFactory,
                onProgress = ::reportPercent
            )
            pipeline.use { activePipeline ->
                source.decode(activePipeline)
                context.ensureActive()
                activePipeline.finish()
            }
        }

        reportPercent(99)
        context.ensureActive()

        val inspection = verifyEncodedMp3(
            file = staging,
            expectedBitrateKbps = bitrate,
            expectedChannels = summary.channels,
            sourceSampleRate = summary.sourceSampleRate,
            expectedDurationSeconds = summary.inputDurationSeconds
        )
        if (inspection.frameCount < 2) {
            throw PersonalEncodingException("Saída MP3 incompleta.")
        }

        context.ensureActive()
        Files.move(staging.toPath(), output.toPath())
        moved = true
        progress(100)
        context.ensureActive()
        committed = true
    } catch (e: CancellationException) {
        throw e
    } catch (e: SecurityException) {
        throw e
    } catch (e: DownloadSpaceException) {
        throw e
    } catch (e: PersonalEncodingException) {
        throw e
    } catch (e: IOException) {
        throw PersonalEncodingException("Falha ao converter o áudio para MP3.", e)
    } catch (e: RuntimeException) {
        throw PersonalEncodingException("Erro durante a codificação MP3.", e)
    } finally {
        withContext(NonCancellable) {
            runCatching { if (staging.exists()) staging.delete() }
            if (moved && !committed) {
                runCatching { if (output.exists()) output.delete() }
            }
        }
    }
}

private class GuardedStagingOutputStream(
    private val delegate: OutputStream,
    private val availableBytes: () -> Long
) : OutputStream() {
    var bytesWritten = 0L
        private set
    var aborted = false
    private var nextSpaceCheckAt = 0L
    private val single = ByteArray(1)

    override fun write(b: Int) {
        single[0] = b.toByte()
        write(single, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (aborted || len == 0) return
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        if (bytesWritten + len >= nextSpaceCheckAt) {
            if (availableBytes() < len.toLong() + SPACE_SAFETY_MARGIN_BYTES) {
                throw DownloadSpaceException()
            }
            nextSpaceCheckAt = bytesWritten + len + SPACE_CHECK_INTERVAL_BYTES
        }
        delegate.write(b, off, len)
        bytesWritten += len.toLong()
    }

    override fun flush() {
        if (!aborted) delegate.flush()
    }
}

private data class EncodedStreamSummary(
    val sourceSampleRate: Int,
    val channels: Int,
    val inputFrames: Long,
    val bytesWritten: Long,
    val inputDurationSeconds: Double
)

private class StreamingPcm16ToMp3Pipeline(
    private val bitrateKbps: Int,
    private val output: GuardedStagingOutputStream,
    private val availableBytes: () -> Long,
    private val sinkFactory: Pcm16Mp3SinkFactory,
    private val onProgress: suspend (Int) -> Unit
) : PcmChunkSink, AutoCloseable {
    private var formatInitialized = false
    private var sourceSampleRate = 0
    private var channels = 0
    private var maxInputFrames = 0L

    private var encoder: Pcm16Mp3Sink? = null
    private var encoderFinished = false

    private val pcm16Chunk = ByteArray(PCM_CHUNK_FRAMES * 4)
    private var pcm16BufferedBytes = 0
    private val carryBytes = ByteArray(16)
    private var carryLength = 0
    private var carryEncoding: PcmSampleEncoding? = null
    private var scratchBufferBytes = ByteArray(0)

    private var inputFrames = 0L
    private var inputPeak = 0.0
    private var inputSumSquares = 0.0
    private var inputSampleCount = 0L

    override suspend fun onFormat(sampleRate: Int, channels: Int, estimatedDurationSeconds: Double?) {
        currentCoroutineContext().ensureActive()
        if (formatInitialized) {
            if (sampleRate != sourceSampleRate || channels != this.channels) {
                throw PersonalEncodingException("O formato PCM mudou durante a decodificação.")
            }
            return
        }
        if (channels !in 1..2) {
            throw PersonalEncodingException("Somente áudio mono ou estéreo é suportado ($channels canais).")
        }
        if (sampleRate !in 8_000..192_000) {
            throw PersonalEncodingException("Taxa de amostragem não suportada: $sampleRate Hz.")
        }
        if (estimatedDurationSeconds != null && estimatedDurationSeconds > MAX_DECODED_SECONDS) {
            throw PersonalEncodingException("A duração do áudio excede o limite suportado.")
        }
        if (estimatedDurationSeconds != null && estimatedDurationSeconds > 0.0) {
            val estimatedBytes = ceil(estimatedDurationSeconds * (bitrateKbps * 1_000.0 / 8.0) * 1.05).toLong() +
                SPACE_SAFETY_MARGIN_BYTES
            if (availableBytes() < estimatedBytes) {
                throw DownloadSpaceException()
            }
        } else if (availableBytes() < SPACE_SAFETY_MARGIN_BYTES) {
            throw DownloadSpaceException()
        }

        sourceSampleRate = sampleRate
        this.channels = channels
        maxInputFrames = MAX_DECODED_SECONDS * sampleRate.toLong()
        encoder = sinkFactory.create(output, sampleRate, channels, bitrateKbps)
        formatInitialized = true
    }

    override suspend fun onPcmBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        encoding: PcmSampleEncoding,
        progressFraction: Double?
    ) {
        currentCoroutineContext().ensureActive()
        check(formatInitialized) { "Formato PCM não inicializado." }
        if (length == 0) return
        if (length < 0 || offset < 0 || offset + length > bytes.size) {
            throw PersonalEncodingException("Bloco PCM inválido.")
        }
        if (carryEncoding != null && carryEncoding != encoding) {
            throw PersonalEncodingException("Codificação PCM mudou durante a leitura.")
        }
        carryEncoding = encoding

        val frameBytes = channels * encoding.bytesPerSample
        var cursor = offset
        var remaining = length

        if (carryLength > 0) {
            val needed = frameBytes - carryLength
            if (remaining < needed) {
                System.arraycopy(bytes, cursor, carryBytes, carryLength, remaining)
                carryLength += remaining
                return
            }
            System.arraycopy(bytes, cursor, carryBytes, carryLength, needed)
            cursor += needed
            remaining -= needed
            carryLength = 0
            consumeAlignedFrame(carryBytes, 0, encoding)
        }

        val alignedBytes = remaining - (remaining % frameBytes)
        val alignedEnd = cursor + alignedBytes
        while (cursor < alignedEnd) {
            consumeAlignedFrame(bytes, cursor, encoding)
            cursor += frameBytes
        }

        val leftover = remaining - alignedBytes
        if (leftover > 0) {
            System.arraycopy(bytes, cursor, carryBytes, 0, leftover)
            carryLength = leftover
        }

        flushPcm16IfNeeded(force = false)
        reportFraction(progressFraction)
    }

    override suspend fun onPcmBuffer(
        buffer: ByteBuffer,
        encoding: PcmSampleEncoding,
        progressFraction: Double?
    ) {
        currentCoroutineContext().ensureActive()
        check(formatInitialized) { "Formato PCM não inicializado." }
        val slice = buffer.slice()
        val remaining = slice.remaining()
        if (remaining == 0) return
        if (slice.hasArray()) {
            onPcmBytes(
                bytes = slice.array(),
                offset = slice.arrayOffset() + slice.position(),
                length = remaining,
                encoding = encoding,
                progressFraction = progressFraction
            )
            return
        }
        val chunkCapacity = minOf(remaining, STREAM_BUFFER_BYTES)
        if (scratchBufferBytes.size < chunkCapacity) {
            scratchBufferBytes = ByteArray(chunkCapacity)
        }
        while (slice.hasRemaining()) {
            currentCoroutineContext().ensureActive()
            val count = minOf(slice.remaining(), scratchBufferBytes.size)
            slice.get(scratchBufferBytes, 0, count)
            val fraction = if (!slice.hasRemaining()) progressFraction else null
            onPcmBytes(scratchBufferBytes, 0, count, encoding, fraction)
        }
    }

    suspend fun finish(): EncodedStreamSummary {
        currentCoroutineContext().ensureActive()
        if (carryLength != 0) {
            throw PersonalEncodingException("Quadro PCM incompleto no fim do fluxo.")
        }
        if (!formatInitialized || inputFrames <= 0L) {
            throw PersonalEncodingException("O arquivo não contém amostras de áudio válidas.")
        }
        val durationSeconds = inputFrames.toDouble() / sourceSampleRate.toDouble()
        if (durationSeconds < MIN_INPUT_DURATION_SECONDS) {
            throw PersonalEncodingException("O áudio é curto demais para conversão.")
        }
        val inputRms = sqrt(inputSumSquares / inputSampleCount.coerceAtLeast(1L).toDouble())
        if (inputPeak < MIN_INPUT_PEAK || inputRms < MIN_INPUT_RMS) {
            throw PersonalEncodingException("O áudio de entrada está em silêncio.")
        }

        flushPcm16IfNeeded(force = true)

        val activeEncoder = requireNotNull(encoder)
        encoderFinished = true
        activeEncoder.close()
        output.flush()
        if (output.bytesWritten <= 0L) {
            throw PersonalEncodingException("Nenhum dado MP3 foi gerado.")
        }

        return EncodedStreamSummary(
            sourceSampleRate = sourceSampleRate,
            channels = channels,
            inputFrames = inputFrames,
            bytesWritten = output.bytesWritten,
            inputDurationSeconds = durationSeconds
        )
    }

    private fun consumeAlignedFrame(bytes: ByteArray, offset: Int, encoding: PcmSampleEncoding) {
        val left = encoding.readNormalized(bytes, offset)
        val right = if (channels == 2) {
            encoding.readNormalized(bytes, offset + encoding.bytesPerSample)
        } else {
            left
        }

        inputFrames++
        if (inputFrames > maxInputFrames) {
            throw PersonalEncodingException("A duração decodificada excede o limite suportado.")
        }

        val absLeft = abs(left)
        if (absLeft > inputPeak) inputPeak = absLeft
        inputSumSquares += left * left
        inputSampleCount++
        writePcm16Sample(left)

        if (channels == 2) {
            val absRight = abs(right)
            if (absRight > inputPeak) inputPeak = absRight
            inputSumSquares += right * right
            inputSampleCount++
            writePcm16Sample(right)
        }

        if (pcm16BufferedBytes + 4 > pcm16Chunk.size) {
            val activeEncoder = requireNotNull(encoder)
            val count = pcm16BufferedBytes
            pcm16BufferedBytes = 0
            activeEncoder.write(pcm16Chunk, 0, count)
        }
    }

    private fun writePcm16Sample(normalized: Double) {
        val pcm16 = (normalized * 32_768.0).roundToInt().coerceIn(-32_768, 32_767)
        pcm16Chunk[pcm16BufferedBytes++] = (pcm16 and 0xFF).toByte()
        pcm16Chunk[pcm16BufferedBytes++] = ((pcm16 ushr 8) and 0xFF).toByte()
    }

    private suspend fun flushPcm16IfNeeded(force: Boolean) {
        if (pcm16BufferedBytes == 0) return
        if (!force && pcm16BufferedBytes < pcm16Chunk.size - (channels * 2)) return
        currentCoroutineContext().ensureActive()
        val count = pcm16BufferedBytes
        pcm16BufferedBytes = 0
        requireNotNull(encoder).write(pcm16Chunk, 0, count)
    }

    private suspend fun reportFraction(fraction: Double?) {
        if (fraction != null && fraction.isFinite()) {
            val percent = (fraction.coerceIn(0.0, 1.0) * 98.0).toInt()
            onProgress(percent)
        }
    }

    override fun close() {
        val active = encoder
        encoder = null
        if (active != null && !encoderFinished) {
            output.aborted = true
            runCatching { active.close() }
        }
    }
}

private fun selectDecodeSource(input: File): PcmDecodeSource {
    parseWaveFileHeader(input)?.let { waveHeader ->
        return PcmDecodeSource { sink -> streamWavePcm(input, waveHeader, sink) }
    }
    return PcmDecodeSource { sink -> decodeWithMediaExtractor(input, sink) }
}

private data class WaveHeader(
    val sampleRate: Int,
    val channels: Int,
    val encoding: PcmSampleEncoding,
    val dataOffset: Long,
    val dataLength: Long
)

/**
 * Inspects [file] for an uncompressed RIFF/WAVE header. Returns null if the file is not RIFF/WAVE
 * or uses a compressed WAV format tag that requires [MediaExtractor]/[MediaCodec].
 * Throws [PersonalEncodingException] immediately for corrupt/truncated WAV headers or unsupported
 * channel counts.
 */
private fun parseWaveFileHeader(file: File): WaveHeader? {
    val totalLength = file.length()
    if (totalLength < 12L) return null
    FileInputStream(file).use { raw ->
        val header = ByteArray(12)
        if (readAtMost(raw, header, 12) < 12) return null
        if (!matchesAscii(header, 0, "RIFF") || !matchesAscii(header, 8, "WAVE")) {
            return null
        }

        var offset = 12L
        var fmtFound = false
        var channels = 0
        var sampleRate = 0
        var encoding: PcmSampleEncoding? = null
        var nonPcmWaveFormat = false

        val chunkHeader = ByteArray(8)
        while (offset + 8L <= totalLength) {
            readExact(raw, chunkHeader, 8)
            val chunkSize = readInt32Le(chunkHeader, 4).toLong() and 0xFFFF_FFFFL
            offset += 8L

            if (matchesAscii(chunkHeader, 0, "fmt ")) {
                if (chunkSize < 16L || offset + chunkSize > totalLength) {
                    throw PersonalEncodingException("Cabeçalho WAV inválido ou truncado.")
                }
                val fmtBytes = ByteArray(chunkSize.coerceAtMost(64L).toInt())
                readExact(raw, fmtBytes, fmtBytes.size)
                val extra = chunkSize - fmtBytes.size
                if (extra > 0L) skipExact(raw, extra)

                val formatTag = readUint16Le(fmtBytes, 0)
                channels = readUint16Le(fmtBytes, 2)
                if (channels !in 1..2) {
                    throw PersonalEncodingException("Somente áudio mono ou estéreo é suportado ($channels canais).")
                }
                sampleRate = readInt32Le(fmtBytes, 4)
                if (sampleRate !in 8_000..192_000) {
                    throw PersonalEncodingException("Taxa de amostragem WAV inválida: $sampleRate Hz.")
                }
                val bitsPerSample = readUint16Le(fmtBytes, 14)
                val resolvedTag = if (formatTag == 0xFFFE) {
                    if (fmtBytes.size < 40 || !matchesExtensibleGuidTail(fmtBytes, 28)) -1
                    else readUint16Le(fmtBytes, 24)
                } else {
                    formatTag
                }
                encoding = when (resolvedTag) {
                    1 -> when (bitsPerSample) {
                        8 -> PcmSampleEncoding.UNSIGNED_8
                        16 -> PcmSampleEncoding.SIGNED_16_LE
                        24 -> PcmSampleEncoding.SIGNED_24_LE
                        32 -> PcmSampleEncoding.SIGNED_32_LE
                        else -> throw PersonalEncodingException("Profundidade PCM WAV não suportada: $bitsPerSample bits.")
                    }
                    3 -> when (bitsPerSample) {
                        32 -> PcmSampleEncoding.FLOAT_32_LE
                        64 -> PcmSampleEncoding.FLOAT_64_LE
                        else -> throw PersonalEncodingException("Profundidade float WAV não suportada: $bitsPerSample bits.")
                    }
                    else -> {
                        nonPcmWaveFormat = true
                        null
                    }
                }
                fmtFound = true
                offset += chunkSize
                if (chunkSize % 2L == 1L && offset < totalLength) {
                    skipExact(raw, 1L)
                    offset += 1L
                }
            } else if (matchesAscii(chunkHeader, 0, "data")) {
                if (!fmtFound) {
                    throw PersonalEncodingException("Arquivo WAV sem bloco de formato antes dos dados.")
                }
                if (nonPcmWaveFormat) return null
                val resolvedEncoding = encoding
                    ?: throw PersonalEncodingException("Codificação WAV não suportada.")
                if (chunkSize <= 0L || offset + chunkSize > totalLength) {
                    throw PersonalEncodingException("Arquivo WAV truncado ou sem dados de áudio.")
                }
                val frameBytes = channels * resolvedEncoding.bytesPerSample
                if (chunkSize % frameBytes != 0L) {
                    throw PersonalEncodingException("Bloco de dados WAV com quadro PCM truncado.")
                }
                return WaveHeader(
                    sampleRate = sampleRate,
                    channels = channels,
                    encoding = resolvedEncoding,
                    dataOffset = offset,
                    dataLength = chunkSize
                )
            } else {
                val padded = chunkSize + (chunkSize % 2L)
                val toSkip = if (offset + padded <= totalLength) padded else chunkSize
                if (offset + toSkip > totalLength) {
                    throw PersonalEncodingException("Bloco RIFF truncado no arquivo WAV.")
                }
                skipExact(raw, toSkip)
                offset += toSkip
            }
        }
        throw PersonalEncodingException("Arquivo WAV sem bloco de áudio válido.")
    }
}

private suspend fun streamWavePcm(file: File, header: WaveHeader, sink: PcmChunkSink) {
    val context = currentCoroutineContext()
    val frameBytes = header.channels * header.encoding.bytesPerSample
    val totalFrames = header.dataLength / frameBytes.toLong()
    val durationSeconds = totalFrames.toDouble() / header.sampleRate.toDouble()
    sink.onFormat(header.sampleRate, header.channels, durationSeconds)

    BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { input ->
        skipExact(input, header.dataOffset)
        val buffer = ByteArray((STREAM_BUFFER_BYTES / frameBytes).coerceAtLeast(1) * frameBytes)
        var remaining = header.dataLength
        var consumed = 0L

        while (remaining > 0L) {
            context.ensureActive()
            val maxToRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, maxToRead)
            if (read < 0) {
                throw PersonalEncodingException("Fim inesperado ao ler dados PCM do WAV.")
            }
            remaining -= read.toLong()
            consumed += read.toLong()
            sink.onPcmBytes(
                bytes = buffer,
                offset = 0,
                length = read,
                encoding = header.encoding,
                progressFraction = consumed.toDouble() / header.dataLength.toDouble()
            )
        }
    }
}

private suspend fun decodeWithMediaExtractor(file: File, sink: PcmChunkSink) {
    currentCoroutineContext().ensureActive()
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.path)
        val count = extractor.trackCount

        var audioTrack = -1
        for (index in 0 until count) {
            val trackFormat = extractor.getTrackFormat(index)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("video/")) {
                throw PersonalEncodingException("Arquivos com faixa de vídeo não são permitidos.")
            }
            if (audioTrack < 0 && mime.startsWith("audio/")) {
                audioTrack = index
            }
        }
        if (audioTrack < 0) {
            throw PersonalEncodingException("O arquivo não contém faixa de áudio.")
        }

        val format = extractor.getTrackFormat(audioTrack)
        extractor.selectTrack(audioTrack)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0L }
        } else {
            null
        }
        val mime = format.getString(MediaFormat.KEY_MIME)
            ?: throw PersonalEncodingException("Tipo MIME de áudio ausente.")

        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            decodeRawExtractorTrack(extractor, format, durationUs, sink)
        } else {
            decodeCompressedExtractorTrack(extractor, format, mime, durationUs, sink)
        }
    } finally {
        runCatching { extractor.release() }
    }
}

private suspend fun decodeRawExtractorTrack(
    extractor: MediaExtractor,
    format: MediaFormat,
    durationUs: Long?,
    sink: PcmChunkSink
) {
    val context = currentCoroutineContext()
    val layout = PlatformPcmLayout.from(format)
    sink.onFormat(layout.sampleRate, layout.channels, durationUs?.let { it / 1_000_000.0 })

    var buffer = ByteBuffer.allocateDirect(
        if (Build.VERSION.SDK_INT >= 28) STREAM_BUFFER_BYTES else MAX_RAW_EXTRACTOR_BYTES
    )
    while (extractor.sampleTrackIndex >= 0) {
        context.ensureActive()
        rejectEncryptedSample(extractor.sampleFlags)
        if (Build.VERSION.SDK_INT >= 28) {
            val sampleSize = extractor.sampleSize
            if (sampleSize > MAX_RAW_EXTRACTOR_BYTES) {
                throw PersonalEncodingException("Bloco PCM excede o limite de memória.")
            }
            if (sampleSize > buffer.capacity()) {
                buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
            }
        }
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) break
        if (size > buffer.capacity()) {
            throw PersonalEncodingException("Bloco PCM excede a capacidade do buffer.")
        }
        buffer.position(0).limit(size)
        val sampleTime = extractor.sampleTime
        val fraction = if (durationUs != null && sampleTime >= 0L) {
            (sampleTime.toDouble() / durationUs.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }
        sink.onPcmBuffer(buffer, layout.encoding, fraction)
        extractor.advance()
    }
}

private suspend fun decodeCompressedExtractorTrack(
    extractor: MediaExtractor,
    inputFormat: MediaFormat,
    mime: String,
    durationUs: Long?,
    sink: PcmChunkSink
) {
    val context = currentCoroutineContext()
    val codec = try {
        MediaCodec.createDecoderByType(mime)
    } catch (e: Exception) {
        throw PersonalEncodingException("Decodificador indisponível para $mime.", e)
    }
    var started = false
    try {
        codec.configure(inputFormat, null, null, 0)
        codec.start()
        started = true

        val info = MediaCodec.BufferInfo()
        var layout: PlatformPcmLayout? = null
        var inputEnded = false
        var outputEnded = false
        var lastActivity = System.nanoTime()
        val durationSeconds = durationUs?.let { it / 1_000_000.0 }

        while (!outputEnded) {
            context.ensureActive()
            if (!inputEnded) {
                val inputIndex = codec.dequeueInputBuffer(0L)
                if (inputIndex >= 0) {
                    inputEnded = queueExtractorSample(extractor, codec, inputIndex)
                    lastActivity = System.nanoTime()
                }
            }

            val outputIndex = codec.dequeueOutputBuffer(info, CODEC_WAIT_MICROS)
            when {
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val updated = PlatformPcmLayout.from(codec.outputFormat)
                    if (layout != null && (layout.sampleRate != updated.sampleRate || layout.channels != updated.channels)) {
                        throw PersonalEncodingException("Parâmetros de áudio mudaram durante a decodificação.")
                    }
                    layout = updated
                    sink.onFormat(updated.sampleRate, updated.channels, durationSeconds)
                    lastActivity = System.nanoTime()
                }
                outputIndex >= 0 -> {
                    try {
                        if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val activeLayout = layout ?: PlatformPcmLayout.from(codec.outputFormat).also {
                                layout = it
                                sink.onFormat(it.sampleRate, it.channels, durationSeconds)
                            }
                            val outBuffer = codec.getOutputBuffer(outputIndex)
                                ?: throw PersonalEncodingException("Buffer PCM do decodificador indisponível.")
                            outBuffer.clear()
                            outBuffer.position(info.offset).limit(info.offset + info.size)
                            val fraction = if (durationUs != null && info.presentationTimeUs >= 0L) {
                                (info.presentationTimeUs.toDouble() / durationUs.toDouble()).coerceIn(0.0, 1.0)
                            } else {
                                null
                            }
                            sink.onPcmBuffer(outBuffer, activeLayout.encoding, fraction)
                        }
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputEnded = true
                    }
                    lastActivity = System.nanoTime()
                }
                System.nanoTime() - lastActivity >= CODEC_STALL_NANOS -> {
                    throw PersonalEncodingException("O decodificador de áudio parou de responder.")
                }
            }
        }
    } finally {
        if (started) runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

private fun queueExtractorSample(extractor: MediaExtractor, codec: MediaCodec, inputIndex: Int): Boolean {
    val flags = extractor.sampleFlags
    rejectEncryptedSample(flags)
    val inputBuffer = codec.getInputBuffer(inputIndex)
        ?: throw PersonalEncodingException("Buffer de entrada do decodificador indisponível.")
    inputBuffer.clear()
    val size = extractor.readSampleData(inputBuffer, 0)
    if (size < 0) {
        codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return true
    }
    val codecFlags = if (flags >= 0 && (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
        MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
    } else {
        0
    }
    codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime.coerceAtLeast(0L), codecFlags)
    extractor.advance()
    return false
}

private fun rejectEncryptedSample(sampleFlags: Int) {
    if (sampleFlags >= 0 && (sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
        throw PersonalEncodingException("Áudio protegido não pode ser convertido.")
    }
}

private class PlatformPcmLayout(
    val sampleRate: Int,
    val channels: Int,
    val encoding: PcmSampleEncoding
) {
    companion object {
        @SuppressLint("InlinedApi")
        fun from(format: MediaFormat): PlatformPcmLayout {
            if (!format.containsKey(MediaFormat.KEY_SAMPLE_RATE) || !format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                throw PersonalEncodingException("Formato PCM sem taxa de amostragem ou canais.")
            }
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (sampleRate !in 8_000..192_000) {
                throw PersonalEncodingException("Taxa de amostragem não suportada: $sampleRate Hz.")
            }
            if (channels !in 1..2) {
                throw PersonalEncodingException("Somente áudio mono ou estéreo é suportado ($channels canais).")
            }
            val rawEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            val encoding = when (rawEncoding) {
                AudioFormat.ENCODING_PCM_8BIT -> PcmSampleEncoding.UNSIGNED_8
                AudioFormat.ENCODING_PCM_16BIT -> PcmSampleEncoding.SIGNED_16_LE
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> PcmSampleEncoding.SIGNED_24_LE
                AudioFormat.ENCODING_PCM_32BIT -> PcmSampleEncoding.SIGNED_32_LE
                AudioFormat.ENCODING_PCM_FLOAT -> PcmSampleEncoding.FLOAT_32_LE
                else -> throw PersonalEncodingException("Codificação PCM não suportada ($rawEncoding).")
            }
            return PlatformPcmLayout(sampleRate, channels, encoding)
        }
    }
}

private data class MpegFrameHeader(
    val versionId: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitrateKbps: Int,
    val samplesPerFrame: Int,
    val frameBytes: Int
)

private data class ScannedMpegStream(
    val firstFrameOffset: Long,
    val endOffset: Long,
    val frameCount: Int,
    val audioFrameCount: Int,
    val totalFrameBytes: Long,
    val audioFrameBytes: Long,
    val sampleRate: Int,
    val channels: Int,
    val samplesPerFrame: Int,
    val weightedBitrateKbps: Int,
    val effectiveBitrateKbps: Double,
    val durationSeconds: Double
)

private fun parseMpegLayer3Header(b0: Int, b1: Int, b2: Int, b3: Int): MpegFrameHeader? {
    if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
    val versionId = (b1 ushr 3) and 0x03
    if (versionId == 1) return null
    val layerBits = (b1 ushr 1) and 0x03
    if (layerBits != 1) return null // Layer III only

    val bitrateIndex = (b2 ushr 4) and 0x0F
    if (bitrateIndex == 0 || bitrateIndex == 15) return null
    val srIndex = (b2 ushr 2) and 0x03
    if (srIndex == 3) return null
    val padding = (b2 ushr 1) and 0x01
    val channelMode = (b3 ushr 6) and 0x03
    val channels = if (channelMode == 3) 1 else 2

    val bitrateKbps: Int
    val sampleRate: Int
    val samplesPerFrame: Int
    val frameBytes: Int
    if (versionId == 3) {
        bitrateKbps = MPEG1_LAYER3_BITRATES[bitrateIndex]
        sampleRate = MPEG1_SAMPLE_RATES[srIndex]
        samplesPerFrame = 1_152
        frameBytes = (144 * bitrateKbps * 1_000) / sampleRate + padding
    } else {
        bitrateKbps = MPEG2_LAYER3_BITRATES[bitrateIndex]
        sampleRate = if (versionId == 2) MPEG2_SAMPLE_RATES[srIndex] else MPEG25_SAMPLE_RATES[srIndex]
        samplesPerFrame = 576
        frameBytes = (72 * bitrateKbps * 1_000) / sampleRate + padding
    }
    if (bitrateKbps <= 0 || sampleRate <= 0 || frameBytes < 24) return null
    return MpegFrameHeader(versionId, sampleRate, channels, bitrateKbps, samplesPerFrame, frameBytes)
}

private fun isXingOrInfoFrame(frame: ByteArray, header: MpegFrameHeader): Boolean {
    val sideInfoOffset = if (header.versionId == 3) {
        if (header.channels == 1) 4 + 17 else 4 + 32
    } else {
        if (header.channels == 1) 4 + 9 else 4 + 17
    }
    if (sideInfoOffset + 4 > header.frameBytes || sideInfoOffset + 4 > frame.size) return false
    return matchesAscii(frame, sideInfoOffset, "Xing") || matchesAscii(frame, sideInfoOffset, "Info")
}

private fun scanMpegLayer3Frames(file: File, allowTags: Boolean): ScannedMpegStream? {
    val fileLength = file.length()
    if (fileLength < 48L) return null

    var effectiveEnd = fileLength
    if (allowTags && fileLength >= 128L) {
        FileInputStream(file).use { tailIn ->
            skipExact(tailIn, fileLength - 128L)
            val tag = ByteArray(3)
            if (readAtMost(tailIn, tag, 3) == 3 && matchesAscii(tag, 0, "TAG")) {
                effectiveEnd = fileLength - 128L
            }
        }
    }

    BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { input ->
        var offset = 0L
        val head = ByteArray(10)
        if (allowTags && effectiveEnd >= 10L) {
            input.mark(16)
            val read = readAtMost(input, head, 10)
            input.reset()
            if (read == 10 && matchesAscii(head, 0, "ID3") &&
                (head[6].toInt() and 0x80) == 0 &&
                (head[7].toInt() and 0x80) == 0 &&
                (head[8].toInt() and 0x80) == 0 &&
                (head[9].toInt() and 0x80) == 0
            ) {
                val id3Size = ((head[6].toInt() and 0x7F) shl 21) or
                    ((head[7].toInt() and 0x7F) shl 14) or
                    ((head[8].toInt() and 0x7F) shl 7) or
                    (head[9].toInt() and 0x7F)
                val footer = if ((head[5].toInt() and 0x10) != 0) 10L else 0L
                val skipBytes = 10L + id3Size.toLong() + footer
                if (skipBytes >= effectiveEnd) return null
                skipExact(input, skipBytes)
                offset = skipBytes
            }
        }

        val startOffset = offset
        var frameCount = 0
        var audioFrameCount = 0
        var totalFrameBytes = 0L
        var audioFrameBytes = 0L
        var bitrateSum = 0L
        var expectedSampleRate = 0
        var expectedChannels = 0
        var expectedSamplesPerFrame = 0
        val hdr = ByteArray(4)
        var firstFrameScratch = ByteArray(64)

        while (offset < effectiveEnd) {
            if (offset + 4L > effectiveEnd) return null
            readExact(input, hdr, 4)
            val parsed = parseMpegLayer3Header(
                hdr[0].toInt() and 0xFF,
                hdr[1].toInt() and 0xFF,
                hdr[2].toInt() and 0xFF,
                hdr[3].toInt() and 0xFF
            ) ?: return null

            if (frameCount == 0) {
                expectedSampleRate = parsed.sampleRate
                expectedChannels = parsed.channels
                expectedSamplesPerFrame = parsed.samplesPerFrame
            } else if (parsed.sampleRate != expectedSampleRate ||
                parsed.channels != expectedChannels ||
                parsed.samplesPerFrame != expectedSamplesPerFrame
            ) {
                return null
            }

            if (offset + parsed.frameBytes.toLong() > effectiveEnd) {
                return null
            }

            var metadataFrame = false
            if (frameCount == 0) {
                if (firstFrameScratch.size < parsed.frameBytes) {
                    firstFrameScratch = ByteArray(parsed.frameBytes)
                }
                System.arraycopy(hdr, 0, firstFrameScratch, 0, 4)
                readExact(input, firstFrameScratch, parsed.frameBytes - 4, startOffset = 4)
                metadataFrame = isXingOrInfoFrame(firstFrameScratch, parsed)
            } else {
                skipExact(input, (parsed.frameBytes - 4).toLong())
            }

            offset += parsed.frameBytes.toLong()
            totalFrameBytes += parsed.frameBytes.toLong()
            frameCount++
            if (!metadataFrame) {
                audioFrameCount++
                audioFrameBytes += parsed.frameBytes.toLong()
                bitrateSum += parsed.bitrateKbps.toLong()
            }
        }

        if (audioFrameCount < 2 || offset != effectiveEnd) return null
        val durationSeconds = (audioFrameCount.toDouble() * expectedSamplesPerFrame.toDouble()) /
            expectedSampleRate.toDouble()
        if (durationSeconds <= 0.0) return null
        val effectiveBitrateKbps = (audioFrameBytes.toDouble() * 8.0) / (durationSeconds * 1_000.0)
        val meanHeaderKbps = ((bitrateSum + audioFrameCount / 2) / audioFrameCount).toInt()

        return ScannedMpegStream(
            firstFrameOffset = startOffset,
            endOffset = effectiveEnd,
            frameCount = frameCount,
            audioFrameCount = audioFrameCount,
            totalFrameBytes = totalFrameBytes,
            audioFrameBytes = audioFrameBytes,
            sampleRate = expectedSampleRate,
            channels = expectedChannels,
            samplesPerFrame = expectedSamplesPerFrame,
            weightedBitrateKbps = meanHeaderKbps,
            effectiveBitrateKbps = effectiveBitrateKbps,
            durationSeconds = durationSeconds
        )
    }
}


/**
 * Inspects an MP3 file completely: walks 100% of its frames to confirm contiguous Layer III
 * headers, consistent sample rate and channel mode, duration, and real bitrate, and decodes the
 * audio bitstream back to PCM via [MPGLib] to confirm playable, non-silent audio.
 */
internal suspend fun inspectPersonalMp3(file: File): PersonalMp3Inspection {
    val context = currentCoroutineContext()
    context.ensureActive()
    if (!file.isFile || file.length() <= 0L) {
        throw PersonalEncodingException("Arquivo MP3 de saída ausente ou vazio.")
    }
    val scanned = scanMpegLayer3Frames(file, allowTags = true)
        ?: throw PersonalEncodingException("Arquivo de saída não é um fluxo MP3 válido.")

    val mpg = MPGLib()
    val intf = Interface()
    val common = Common()
    val vbr = VBRTag()
    mpg.setModules(intf, common)
    intf.setModules(vbr, common)

    val hip = mpg.hip_decode_init()
        ?: throw PersonalEncodingException("Falha ao iniciar verificação de decodificação MP3.")
    var decodedSamplesPerChannel = 0L
    var peak = 0.0
    var sumSquares = 0.0
    var totalChannelSamples = 0L
    try {
        val pcmLeft = ShortArray(1_152)
        val pcmRight = ShortArray(1_152)
        val empty = ByteArray(0)
        val mp3Data = MP3Data()
        var frameBuffer = ByteArray(1_536)

        fun accumulateSamples(samples: Int, channels: Int) {
            decodedSamplesPerChannel += samples.toLong()
            for (i in 0 until samples) {
                val left = pcmLeft[i] / 32_768.0
                val absLeft = abs(left)
                if (absLeft > peak) peak = absLeft
                sumSquares += left * left
                totalChannelSamples++
                if (channels == 2) {
                    val right = pcmRight[i] / 32_768.0
                    val absRight = abs(right)
                    if (absRight > peak) peak = absRight
                    sumSquares += right * right
                    totalChannelSamples++
                }
            }
        }

        BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { input ->
            skipExact(input, scanned.firstFrameOffset)
            var offset = scanned.firstFrameOffset
            while (offset < scanned.endOffset) {
                context.ensureActive()
                readExact(input, frameBuffer, 4)
                val header = parseMpegLayer3Header(
                    frameBuffer[0].toInt() and 0xFF,
                    frameBuffer[1].toInt() and 0xFF,
                    frameBuffer[2].toInt() and 0xFF,
                    frameBuffer[3].toInt() and 0xFF
                ) ?: throw PersonalEncodingException("Cabeçalho MP3 corrompido na verificação.")
                if (header.frameBytes > frameBuffer.size) {
                    frameBuffer = frameBuffer.copyOf(header.frameBytes)
                }
                readExact(input, frameBuffer, header.frameBytes - 4, startOffset = 4)
                offset += header.frameBytes.toLong()

                var decoded = mpg.hip_decode1_headers(hip, frameBuffer, header.frameBytes, pcmLeft, pcmRight, mp3Data)
                if (decoded < 0) {
                    throw PersonalEncodingException("Saída MP3 inválida ao decodificar amostras.")
                }
                while (decoded > 0) {
                    accumulateSamples(decoded, scanned.channels)
                    decoded = mpg.hip_decode1_headers(hip, empty, 0, pcmLeft, pcmRight, mp3Data)
                    if (decoded < 0) {
                        throw PersonalEncodingException("Saída MP3 corrompida na síntese PCM.")
                    }
                }
            }
        }
    } finally {
        runCatching { mpg.hip_decode_exit(hip) }
    }

    if (decodedSamplesPerChannel <= 0L || totalChannelSamples <= 0L) {
        throw PersonalEncodingException("A saída MP3 não produziu amostras PCM decodificáveis.")
    }
    val rms = sqrt(sumSquares / totalChannelSamples.toDouble())
    return PersonalMp3Inspection(
        frameCount = scanned.audioFrameCount,
        totalFrameBytes = scanned.audioFrameBytes,
        sampleRate = scanned.sampleRate,
        channels = scanned.channels,
        samplesPerFrame = scanned.samplesPerFrame,
        headerBitrateKbps = scanned.weightedBitrateKbps,
        effectiveBitrateKbps = scanned.effectiveBitrateKbps,
        durationSeconds = scanned.durationSeconds,
        decodedSamplesPerChannel = decodedSamplesPerChannel,
        peakAmplitude = peak,
        rmsAmplitude = rms
    )
}

private suspend fun verifyEncodedMp3(
    file: File,
    expectedBitrateKbps: Int,
    expectedChannels: Int,
    sourceSampleRate: Int,
    expectedDurationSeconds: Double
): PersonalMp3Inspection {
    val inspection = inspectPersonalMp3(file)
    if (inspection.channels != expectedChannels) {
        throw PersonalEncodingException(
            "Canais na saída MP3 (${inspection.channels}) diferem do esperado ($expectedChannels)."
        )
    }
    if (inspection.sampleRate !in setOf(32_000, 44_100, 48_000) ||
        (sourceSampleRate in setOf(32_000, 44_100, 48_000) && inspection.sampleRate != sourceSampleRate)
    ) {
        throw PersonalEncodingException(
            "Taxa de amostragem na saída MP3 (${inspection.sampleRate} Hz) incompatível com $sourceSampleRate Hz."
        )
    }
    val maxBitrateDrift = expectedBitrateKbps * MAX_BITRATE_REL_TOLERANCE
    if (abs(inspection.headerBitrateKbps - expectedBitrateKbps) > maxBitrateDrift ||
        abs(inspection.effectiveBitrateKbps - expectedBitrateKbps.toDouble()) > maxBitrateDrift
    ) {
        throw PersonalEncodingException(
            "Taxa real do MP3 (${inspection.headerBitrateKbps} kbps) difere da solicitada ($expectedBitrateKbps kbps)."
        )
    }
    if (inspection.durationSeconds < expectedDurationSeconds - MAX_DURATION_SHORTFALL_SECONDS ||
        inspection.durationSeconds > expectedDurationSeconds + MAX_DURATION_EXCESS_SECONDS
    ) {
        throw PersonalEncodingException("Duração da saída MP3 inconsistente com o áudio de origem.")
    }
    if (inspection.peakAmplitude < MIN_OUTPUT_PEAK || inspection.rmsAmplitude < MIN_OUTPUT_RMS) {
        throw PersonalEncodingException("A saída MP3 resultante está em silêncio.")
    }
    checkPlatformRetrieverSanity(file)
    return inspection
}

private fun checkPlatformRetrieverSanity(file: File) {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.path)
        val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
        val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
        if (hasVideo == "yes" || (hasAudio != null && hasAudio != "yes")) {
            throw PersonalEncodingException("O Android rejeitou o arquivo MP3 gerado.")
        }
    } finally {
        runCatching { retriever.release() }
    }
}

private fun matchesAscii(bytes: ByteArray, offset: Int, ascii: String): Boolean {
    if (offset + ascii.length > bytes.size) return false
    for (i in ascii.indices) {
        if ((bytes[offset + i].toInt() and 0xFF) != ascii[i].code) return false
    }
    return true
}

private fun matchesExtensibleGuidTail(bytes: ByteArray, offset: Int): Boolean {
    if (offset + EXTENSIBLE_SUBFORMAT_TAIL.size > bytes.size) return false
    for (i in EXTENSIBLE_SUBFORMAT_TAIL.indices) {
        if (bytes[offset + i] != EXTENSIBLE_SUBFORMAT_TAIL[i]) return false
    }
    return true
}

private fun readUint16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readInt32Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun readAtMost(input: InputStream, target: ByteArray, length: Int, startOffset: Int = 0): Int {
    var total = 0
    while (total < length) {
        val count = input.read(target, startOffset + total, length - total)
        if (count < 0) break
        total += count
    }
    return total
}

private fun readExact(input: InputStream, target: ByteArray, length: Int, startOffset: Int = 0) {
    if (readAtMost(input, target, length, startOffset) != length) {
        throw EOFException("Leitura incompleta do fluxo de áudio.")
    }
}

private fun skipExact(input: InputStream, bytes: Long) {
    var remaining = bytes
    var scratch: ByteArray? = null
    while (remaining > 0L) {
        val skipped = input.skip(remaining)
        if (skipped > 0L) {
            remaining -= skipped
        } else {
            val buf = scratch ?: ByteArray(minOf(remaining, 4_096L).toInt()).also { scratch = it }
            val count = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
            if (count < 0) throw EOFException("Fim inesperado ao avançar no arquivo de áudio.")
            remaining -= count.toLong()
        }
    }
}
