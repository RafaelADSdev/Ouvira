package app.ouvira

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.MediaFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersonalEncodingTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("ouvira-personal-encoding-").toFile()
        ShadowMediaExtractor.reset()
        ShadowMediaCodec.clearCodecs()
    }

    @After
    fun tearDown() {
        ShadowMediaExtractor.reset()
        ShadowMediaCodec.clearCodecs()
        tempDir.deleteRecursively()
    }

    @Test
    fun availableRatesAreVerifiedSubsetOfSupportedBitrates() {
        val rates = availableMp3Rates()
        assertEquals(listOf(128, 192, 256, 320), rates)
        assertTrue(rates.all { it in setOf(128, 192, 256, 320) })

        assertEquals(emptyList<Int>(), probeAvailableMp3Rates { false })
        assertEquals(emptyList<Int>(), probeAvailableMp3Rates { error("encoder ausente") })
        assertEquals(listOf(128, 256), probeAvailableMp3Rates { it == 128 || it == 256 })
    }

    @Test
    fun encodesAllBitratesWithDistinctRealSizesAndMonotonicProgress() = runBlocking {
        val input = File(tempDir, "calibration-stereo.wav")
        writeSyntheticPcm16Wave(
            target = input,
            sampleRate = 44_100,
            channels = 2,
            durationSeconds = 0.65
        )

        val sizes = mutableMapOf<Int, Long>()
        for (bitrate in listOf(128, 192, 256, 320)) {
            val output = File(tempDir, "encoded-$bitrate.mp3")
            val progress = mutableListOf<Int>()
            encodePersonalMp3(input, output, bitrate) { percent ->
                progress.add(percent)
            }

            assertTrue(output.isFile && output.length() > 0L)
            assertNoStagingLeftovers()
            assertEquals(0, progress.first())
            assertEquals(100, progress.last())
            assertTrue(progress.all { it in 0..100 })
            assertEquals(progress.sorted(), progress)
            assertEquals(progress.distinct(), progress)

            val inspection = inspectPersonalMp3(output)
            assertEquals(2, inspection.channels)
            assertEquals(44_100, inspection.sampleRate)
            assertEquals(bitrate, inspection.headerBitrateKbps)
            assertTrue(abs(inspection.effectiveBitrateKbps - bitrate.toDouble()) <= 3.0)
            assertTrue(inspection.peakAmplitude > 0.08)
            assertTrue(inspection.rmsAmplitude > 0.03)
            sizes[bitrate] = output.length()
        }

        assertTrue(sizes.getValue(128) < sizes.getValue(192))
        assertTrue(sizes.getValue(192) < sizes.getValue(256))
        assertTrue(sizes.getValue(256) < sizes.getValue(320))
    }

    @Test
    fun supportsMono24BitLowSampleRateAndStereoFloat32Inputs() = runBlocking {
        val monoInput = File(tempDir, "mono-24bit-22k.wav")
        writeSyntheticPcm24Wave(
            target = monoInput,
            sampleRate = 22_050,
            channels = 1,
            durationSeconds = 0.55
        )
        val monoOut = File(tempDir, "mono-192.mp3")
        encodePersonalMp3(monoInput, monoOut, 192) {}

        val monoInfo = inspectPersonalMp3(monoOut)
        assertEquals(1, monoInfo.channels)
        assertEquals(32_000, monoInfo.sampleRate)
        assertEquals(192, monoInfo.headerBitrateKbps)
        assertTrue(monoInfo.peakAmplitude > 0.08)
        assertTrue(monoInfo.rmsAmplitude > 0.03)

        val floatInput = File(tempDir, "stereo-float-48k.wav")
        writeSyntheticFloat32Wave(
            target = floatInput,
            sampleRate = 48_000,
            channels = 2,
            durationSeconds = 0.50
        )
        val floatOut = File(tempDir, "float-256.mp3")
        encodePersonalMp3(floatInput, floatOut, 256) {}

        val floatInfo = inspectPersonalMp3(floatOut)
        assertEquals(2, floatInfo.channels)
        assertEquals(48_000, floatInfo.sampleRate)
        assertEquals(256, floatInfo.headerBitrateKbps)
        assertTrue(floatInfo.peakAmplitude > 0.08)
        assertTrue(floatInfo.rmsAmplitude > 0.03)
        assertNoStagingLeftovers()
    }

    @Test
    fun decodesCompressedAudioViaMediaExtractorAndMediaCodec() = runBlocking {
        val compressedInput = File(tempDir, "synthetic.flac")
        val frameCount = 48_000 / 2 // 0.5s at 48 kHz
        // Synthetic 1-byte-per-frame compressed test payload expanded by ShadowMediaCodec into stereo PCM16-LE.
        val encodedPayload = ByteArray(frameCount) { index ->
            val signal = diagnosticSample(index, 48_000, 523.0, 911.0)
            (signal * 100.0).roundToInt().coerceIn(-120, 120).toByte()
        }
        compressedInput.writeBytes(encodedPayload)

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, 48_000, 2).apply {
            setLong(MediaFormat.KEY_DURATION, 500_000L)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }
        ShadowMediaExtractor.addTrack(
            DataSource.toDataSource(compressedInput.path),
            format,
            encodedPayload
        )
        ShadowMediaCodec.addDecoder(
            MediaFormat.MIMETYPE_AUDIO_FLAC,
            ShadowMediaCodec.CodecConfig(4_096, 32_768) { inBuf, outBuf ->
                outBuf.order(ByteOrder.LITTLE_ENDIAN)
                while (inBuf.hasRemaining()) {
                    val code = inBuf.get().toInt()
                    val left = (code * 220).coerceIn(-32_768, 32_767).toShort()
                    val right = (-code * 190).coerceIn(-32_768, 32_767).toShort()
                    outBuf.putShort(left)
                    outBuf.putShort(right)
                }
            }
        )

        val output = File(tempDir, "from-mediacodec.mp3")
        val progress = mutableListOf<Int>()
        encodePersonalMp3(compressedInput, output, 192) { progress.add(it) }

        val info = inspectPersonalMp3(output)
        assertEquals(2, info.channels)
        assertEquals(48_000, info.sampleRate)
        assertEquals(192, info.headerBitrateKbps)
        assertTrue(info.peakAmplitude > 0.08)
        assertEquals(0, progress.first())
        assertEquals(100, progress.last())
        assertNoStagingLeftovers()
    }

    @SuppressLint("InlinedApi")
    @Test
    fun decodesRaw24BitTrackAcrossExtractorChunkBoundariesAndRejectsVideoContainers() = runBlocking {
        val rawInput = File(tempDir, "raw-container.bin")
        val frames = 44_100 / 2
        val rawPcm24Stereo = ByteArray(frames * 6)
        for (i in 0 until frames) {
            val left = (diagnosticSample(i, 44_100, 431.0, 877.0) * 6_000_000.0).roundToInt()
            val right = (diagnosticSample(i, 44_100, 613.0, 997.0) * 5_500_000.0).roundToInt()
            val base = i * 6
            writeInt24Le(rawPcm24Stereo, base, left)
            writeInt24Le(rawPcm24Stereo, base + 3, right)
        }
        rawInput.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))

        val rawFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, 44_100, 2).apply {
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_24BIT_PACKED)
            setLong(MediaFormat.KEY_DURATION, 500_000L)
        }
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(rawInput.path), rawFormat, rawPcm24Stereo)

        val rawOut = File(tempDir, "from-raw24.mp3")
        encodePersonalMp3(rawInput, rawOut, 128) {}
        val rawInfo = inspectPersonalMp3(rawOut)
        assertEquals(2, rawInfo.channels)
        assertEquals(44_100, rawInfo.sampleRate)
        assertEquals(128, rawInfo.headerBitrateKbps)
        assertTrue(rawInfo.peakAmplitude > 0.08)

        val videoFile = File(tempDir, "clip.mp4").apply { writeBytes(ByteArray(64) { 7 }) }
        val videoDataSource = DataSource.toDataSource(videoFile.path)
        ShadowMediaExtractor.addTrack(
            videoDataSource,
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 640, 360),
            ByteArray(32)
        )
        ShadowMediaExtractor.addTrack(
            videoDataSource,
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44_100, 2),
            ByteArray(32)
        )
        val rejectedOut = File(tempDir, "video-rejected.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking { encodePersonalMp3(videoFile, rejectedOut, 192) {} }
        }
        assertFalse(rejectedOut.exists())
        assertNoStagingLeftovers()
    }

    @Test
    fun rejectsSilenceCorruptInputsUnsupportedBitratesAndSameFileOverwrite() {
        val silentWav = File(tempDir, "silent.wav")
        writeSyntheticPcm16Wave(
            target = silentWav,
            sampleRate = 44_100,
            channels = 2,
            durationSeconds = 0.50,
            amplitude = 0.0
        )
        val silentOut = File(tempDir, "silent.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking { encodePersonalMp3(silentWav, silentOut, 128) {} }
        }
        assertFalse(silentOut.exists())

        val validWav = File(tempDir, "valid.wav")
        writeSyntheticPcm16Wave(validWav, 44_100, 1, 0.40)
        val originalLength = validWav.length()

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { encodePersonalMp3(validWav, File(tempDir, "bad-rate.mp3"), 160) {} }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { encodePersonalMp3(validWav, File(tempDir, "zero-rate.mp3"), 0) {} }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { encodePersonalMp3(validWav, validWav, 128) {} }
        }
        assertTrue(validWav.isFile && validWav.length() == originalLength)

        val previous = File(tempDir, "previous.mp3").apply { writeText("previous") }
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking { encodePersonalMp3(validWav, previous, 128) {} }
        }
        assertEquals("previous", previous.readText())

        val garbage = File(tempDir, "garbage.bin").apply { writeBytes("not-an-audio-file".toByteArray()) }
        val garbageOut = File(tempDir, "garbage.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking { encodePersonalMp3(garbage, garbageOut, 128) {} }
        }
        assertFalse(garbageOut.exists())

        val truncatedWav = File(tempDir, "truncated.wav").apply {
            writeBytes(validWav.readBytes().copyOf(validWav.length().toInt() - 200))
        }
        val truncatedOut = File(tempDir, "truncated.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking { encodePersonalMp3(truncatedWav, truncatedOut, 128) {} }
        }
        assertFalse(truncatedOut.exists())
        assertNoStagingLeftovers()
    }

    @Test
    fun rejectsRenamedNonMp3WrongBitrateOrSilentEncoderOutputsWithoutPublishing() {
        val pcmBytes = syntheticStereoPcm16Bytes(sampleRate = 44_100, frames = 22_050)
        val source = PcmDecodeSource { sink ->
            sink.onFormat(44_100, 2, 0.50)
            sink.onPcmBytes(pcmBytes, 0, pcmBytes.size, PcmSampleEncoding.SIGNED_16_LE, 0.5)
        }

        // 1. Dishonest sink writing raw bytes pretending to be an MP3 file.
        val fakeOut = File(tempDir, "fake-renamed.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking {
                encodePersonalPcmToMp3(
                    source = source,
                    output = fakeOut,
                    bitrate = 256,
                    progress = {},
                    availableBytes = { Long.MAX_VALUE },
                    sinkFactory = Pcm16Mp3SinkFactory { out, _, _, _ ->
                        object : Pcm16Mp3Sink {
                            override fun write(pcm: ByteArray, offset: Int, length: Int) =
                                out.write(pcm, offset, length)
                            override fun close() = out.flush()
                        }
                    }
                )
            }
        }
        assertFalse(fakeOut.exists())

        // 2. Dishonest sink encoding 128 kbps when 320 kbps was requested.
        val wrongRateOut = File(tempDir, "wrong-rate.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking {
                encodePersonalPcmToMp3(
                    source = source,
                    output = wrongRateOut,
                    bitrate = 320,
                    progress = {},
                    availableBytes = { Long.MAX_VALUE },
                    sinkFactory = Pcm16Mp3SinkFactory { out, sr, ch, _ ->
                        val real128 = PersonalMp3Encoder(out, sr, ch, 128)
                        object : Pcm16Mp3Sink {
                            override fun write(pcm: ByteArray, offset: Int, length: Int) =
                                real128.write(pcm, offset, length)
                            override fun close() = real128.close()
                        }
                    }
                )
            }
        }
        assertFalse(wrongRateOut.exists())

        // 3. Broken sink emitting valid MP3 frames containing digital silence.
        val silentMp3Out = File(tempDir, "silent-encoded.mp3")
        assertThrows(PersonalEncodingException::class.java) {
            runBlocking {
                encodePersonalPcmToMp3(
                    source = source,
                    output = silentMp3Out,
                    bitrate = 192,
                    progress = {},
                    availableBytes = { Long.MAX_VALUE },
                    sinkFactory = Pcm16Mp3SinkFactory { out, sr, ch, rate ->
                        val encoder = PersonalMp3Encoder(out, sr, ch, rate)
                        object : Pcm16Mp3Sink {
                            override fun write(pcm: ByteArray, offset: Int, length: Int) =
                                encoder.write(ByteArray(length), 0, length)
                            override fun close() = encoder.close()
                        }
                    }
                )
            }
        }
        assertFalse(silentMp3Out.exists())
        assertNoStagingLeftovers()
    }

    @Test
    fun cancellationAndSpaceExhaustionCleanUpAllTemporaryAndOutputFiles() {
        val input = File(tempDir, "cancel-source.wav")
        writeSyntheticPcm16Wave(input, 44_100, 2, 1.50)

        val canceledMidway = File(tempDir, "canceled-midway.mp3").apply { writeBytes(byteArrayOf(9, 9)) }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                encodePersonalMp3(input, canceledMidway, 192) { percent ->
                    if (percent >= 20) currentCoroutineContext().cancel(CancellationException("Cancelado pelo usuário"))
                }
            }
        }
        // Cancellation must remove the staging file, never someone else's previous output.
        org.junit.Assert.assertArrayEquals(byteArrayOf(9, 9), canceledMidway.readBytes())
        assertNoStagingLeftovers()

        val canceledAtCommit = File(tempDir, "canceled-100.mp3")
        assertThrows(CancellationException::class.java) {
            runBlocking {
                encodePersonalMp3(input, canceledAtCommit, 128) { percent ->
                    if (percent == 100) throw CancellationException("Pedido pausado na conclusão")
                }
            }
        }
        assertFalse(canceledAtCommit.exists())
        assertNoStagingLeftovers()

        val pcmBytes = syntheticStereoPcm16Bytes(sampleRate = 44_100, frames = 44_100)
        val noSpaceOut = File(tempDir, "no-space.mp3")
        assertThrows(DownloadSpaceException::class.java) {
            runBlocking {
                encodePersonalPcmToMp3(
                    source = PcmDecodeSource { sink ->
                        sink.onFormat(44_100, 2, 1.0)
                        sink.onPcmBytes(pcmBytes, 0, pcmBytes.size, PcmSampleEncoding.SIGNED_16_LE, 1.0)
                    },
                    output = noSpaceOut,
                    bitrate = 256,
                    progress = {},
                    availableBytes = { 4_096L }
                )
            }
        }
        assertFalse(noSpaceOut.exists())
        assertNoStagingLeftovers()
    }

    private fun assertNoStagingLeftovers() {
        val leftovers = tempDir.listFiles().orEmpty().filter {
            it.name.startsWith(".ouvira-encode-") || it.name.endsWith(".part")
        }
        assertTrue("Arquivos temporários remanescentes: $leftovers", leftovers.isEmpty())
    }

    private fun diagnosticSample(index: Int, sampleRate: Int, f1: Double, f2: Double): Double {
        val t = index.toDouble() / sampleRate.toDouble()
        return 0.42 * sin(2.0 * PI * f1 * t) + 0.23 * sin(2.0 * PI * f2 * t)
    }

    private fun syntheticStereoPcm16Bytes(sampleRate: Int, frames: Int): ByteArray {
        val data = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val l = (diagnosticSample(i, sampleRate, 431.0, 977.0) * 32_767.0).roundToInt().coerceIn(-32_768, 32_767)
            val r = (diagnosticSample(i, sampleRate, 613.0, 1_103.0) * 32_767.0).roundToInt().coerceIn(-32_768, 32_767)
            val base = i * 4
            data[base] = (l and 0xFF).toByte()
            data[base + 1] = ((l ushr 8) and 0xFF).toByte()
            data[base + 2] = (r and 0xFF).toByte()
            data[base + 3] = ((r ushr 8) and 0xFF).toByte()
        }
        return data
    }

    private fun writeSyntheticPcm16Wave(
        target: File,
        sampleRate: Int,
        channels: Int,
        durationSeconds: Double,
        amplitude: Double = 1.0
    ) {
        val frames = (sampleRate * durationSeconds).toInt()
        val pcm = ByteArray(frames * channels * 2)
        var offset = 0
        for (i in 0 until frames) {
            val l = (diagnosticSample(i, sampleRate, 431.0, 977.0) * amplitude * 30_000.0)
                .roundToInt().coerceIn(-32_768, 32_767)
            pcm[offset++] = (l and 0xFF).toByte()
            pcm[offset++] = ((l ushr 8) and 0xFF).toByte()
            if (channels == 2) {
                val r = (diagnosticSample(i, sampleRate, 613.0, 1_153.0) * amplitude * 28_000.0)
                    .roundToInt().coerceIn(-32_768, 32_767)
                pcm[offset++] = (r and 0xFF).toByte()
                pcm[offset++] = ((r ushr 8) and 0xFF).toByte()
            }
        }
        writeRiffWave(target, formatTag = 1, sampleRate = sampleRate, channels = channels, bitsPerSample = 16, pcmData = pcm)
    }

    private fun writeSyntheticPcm24Wave(
        target: File,
        sampleRate: Int,
        channels: Int,
        durationSeconds: Double
    ) {
        val frames = (sampleRate * durationSeconds).toInt()
        val pcm = ByteArray(frames * channels * 3)
        var offset = 0
        for (i in 0 until frames) {
            val l = (diagnosticSample(i, sampleRate, 479.0, 1_009.0) * 7_500_000.0)
                .roundToInt().coerceIn(-8_388_608, 8_388_607)
            writeInt24Le(pcm, offset, l)
            offset += 3
            if (channels == 2) {
                val r = (diagnosticSample(i, sampleRate, 577.0, 1_201.0) * 7_000_000.0)
                    .roundToInt().coerceIn(-8_388_608, 8_388_607)
                writeInt24Le(pcm, offset, r)
                offset += 3
            }
        }
        writeRiffWave(target, formatTag = 1, sampleRate = sampleRate, channels = channels, bitsPerSample = 24, pcmData = pcm)
    }

    private fun writeSyntheticFloat32Wave(
        target: File,
        sampleRate: Int,
        channels: Int,
        durationSeconds: Double
    ) {
        val frames = (sampleRate * durationSeconds).toInt()
        val buf = ByteBuffer.allocate(frames * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val l = if (i == 10) Float.NaN else if (i == 20) 2.5f
            else diagnosticSample(i, sampleRate, 449.0, 953.0).toFloat()
            buf.putFloat(l)
            if (channels == 2) {
                val r = diagnosticSample(i, sampleRate, 641.0, 1_129.0).toFloat()
                buf.putFloat(r)
            }
        }
        writeRiffWave(
            target,
            formatTag = 3,
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = 32,
            pcmData = buf.array()
        )
    }

    private fun writeInt24Le(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    }

    private fun writeRiffWave(
        target: File,
        formatTag: Int,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        pcmData: ByteArray
    ) {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val out = ByteArrayOutputStream(44 + pcmData.size)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcmData.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(formatTag.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }
        out.write(header.array())
        out.write(pcmData)
        target.writeBytes(out.toByteArray())
    }
}
