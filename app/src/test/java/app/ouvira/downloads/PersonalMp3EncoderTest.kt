package app.ouvira

import de.sciss.jump3r.mp3.MP3Data
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.util.Random
import kotlin.math.abs

class PersonalMp3EncoderTest {
    @Test fun encodesEveryRequestedRateAsMpeg1Layer3() {
        val pcm = noise(44100 * 4)
        for (bitrate in listOf(128, 192, 256, 320)) {
            checkFrames(encode(pcm, 44100, 2, bitrate), 44100, 2, bitrate)
        }
    }

    @Test fun resamplesWithoutChangingDurationOrSilentlyReducingBitrate() {
        for ((input, output) in listOf(8000 to 32000, 22050 to 32000, 48000 to 48000,
            88200 to 44100, 192000 to 48000)) {
            checkFrames(encode(noise(input * 2), input, 1, 320), output, 1, 320)
        }
    }

    @Test fun handlesSplitSamplesNonZeroOffsetsAndFinalPartialBlock() {
        val pcm = noise(8197 * 4)
        val output = ByteArrayOutputStream()
        PersonalMp3Encoder(output, 48000, 2, 192).use { encoder ->
            encoder.write(pcm, pcm.size, 0)
            for (offset in pcm.indices step 7) {
                encoder.write(pcm, offset, minOf(7, pcm.size - offset))
            }
            assertTrue(output.size() > 0)
        }
        assertArrayEquals(encode(pcm, 48000, 2, 192), output.toByteArray())
    }

    @Test fun decodedSignalKeepsPcmAmplitudeAndChannelOrder() {
        // Only the high byte of the left channel carries a deterministic test signal.
        val pcm = ByteArray(44100 * 4)
        noise(44100).forEachIndexed { i, value -> pcm[i * 4 + 1] = value }
        val mp3 = encode(pcm, 44100, 2, 256)
        val decoder = MPGLib()
        val common = Common()
        decoder.setModules(Interface().apply { setModules(VBRTag(), common) }, common)
        val state = decoder.hip_decode_init()
        val left = ShortArray(1152)
        val right = ShortArray(1152)
        val info = MP3Data()
        try {
            var leftPeak = 0
            var rightPeak = 0
            repeat(10) { frame ->
                val size = decoder.hip_decode1_headers(state, mp3, if (frame == 0) mp3.size else 0, left, right, info)
                assertTrue(size >= 0)
                for (i in 0 until size) {
                    leftPeak = maxOf(leftPeak, abs(left[i].toInt()))
                    rightPeak = maxOf(rightPeak, abs(right[i].toInt()))
                }
            }
            assertTrue(leftPeak > 10000)
            assertTrue(rightPeak < leftPeak / 10)
        } finally {
            decoder.hip_decode_exit(state)
        }
    }

    @Test fun finalizesOnceAndLeavesCallerStreamOpen() {
        val output = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        val encoder = PersonalMp3Encoder(output, 44100, 1, 128)
        encoder.write(noise(128), 0, 128)
        encoder.close()
        val size = output.size()
        assertTrue(size > 0)
        encoder.close()
        assertEquals(size, output.size())
        assertFalse(output.closed)
        assertThrows(IllegalStateException::class.java) { encoder.write(ByteArray(2), 0, 2) }
    }

    @Test fun rejectsUnsupportedFormatsInvalidRangesAndTruncatedInput() {
        val output = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) { PersonalMp3Encoder(output, 0, 2, 128) }
        assertThrows(IllegalArgumentException::class.java) { PersonalMp3Encoder(output, 44100, 6, 128) }
        assertThrows(IllegalArgumentException::class.java) { PersonalMp3Encoder(output, 44100, 2, 321) }
        for (bytes in 0..3) {
            val encoder = PersonalMp3Encoder(output, 44100, 2, 128)
            val pcm = ByteArray(bytes)
            assertThrows(IndexOutOfBoundsException::class.java) { encoder.write(pcm, 1, Int.MAX_VALUE) }
            encoder.write(pcm, 0, pcm.size)
            assertThrows(EOFException::class.java) { encoder.close() }
            encoder.close()
        }
        assertEquals(0, output.size())
    }

    @Test fun propagatesWriteFailuresWithoutRetryingOnClose() {
        val error = IOException("full")
        val output = object : OutputStream() {
            var attempts = 0
            override fun write(b: Int) { attempts++; throw error }
        }
        val pcm = noise(44100 * 4)
        val encoder = PersonalMp3Encoder(output, 44100, 2, 320)
        assertSame(error, assertThrows(IOException::class.java) { encoder.write(pcm, 0, pcm.size) })
        encoder.close()
        assertEquals(1, output.attempts)
    }

    private fun noise(bytes: Int) = ByteArray(bytes).also { Random(42).nextBytes(it) }

    private fun encode(pcm: ByteArray, rate: Int, channels: Int, bitrate: Int): ByteArray {
        val output = ByteArrayOutputStream()
        PersonalMp3Encoder(output, rate, channels, bitrate).use { it.write(pcm, 0, pcm.size) }
        return output.toByteArray()
    }

    // Walk every frame of a one-second fixture, allowing for encoder delay and padding.
    private fun checkFrames(mp3: ByteArray, rate: Int, channels: Int, bitrate: Int) {
        val index = mapOf(128 to 9, 192 to 11, 256 to 13, 320 to 14).getValue(bitrate)
        var pos = 0
        var frames = 0
        while (pos < mp3.size) {
            assertTrue(pos + 4 <= mp3.size)
            assertEquals(255, mp3[pos].toInt() and 255)
            assertEquals(0xfa, mp3[pos + 1].toInt() and 0xfe)
            val flags = mp3[pos + 2].toInt() and 255
            assertEquals(index, flags shr 4)
            assertEquals(rate, listOf(44100, 48000, 32000, 0)[(flags shr 2) and 3])
            assertEquals(channels == 1, (mp3[pos + 3].toInt() and 0xc0) == 0xc0)
            pos += 144000 * bitrate / rate + ((flags shr 1) and 1)
            frames++
        }
        assertEquals(mp3.size, pos)
        assertTrue(frames * 1152 - rate in 0..2304)
    }
}
