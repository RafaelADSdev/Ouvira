package app.ouvira

import de.sciss.jump3r.mp3.*
import de.sciss.jump3r.mpg.MPGLib
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Interleaved signed PCM16-LE to CBR MP3. The caller owns [output]. */
internal class PersonalMp3Encoder(
    private val output: OutputStream,
    sampleRate: Int,
    private val channels: Int,
    bitrate: Int
) : Closeable {
    init {
        require(channels == 1 || channels == 2)
        require(sampleRate in 8000..192000)
        require(bitrate == 128 || bitrate == 192 || bitrate == 256 || bitrate == 320)
    }

    private val lame = createEncoder()
    private val flags = lame.lame_init().apply {
        num_channels = channels
        mode = if (channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
        in_samplerate = sampleRate
        // Use Jump3r's resampler to stay in MPEG-1, which supports all four bitrates.
        out_samplerate = when {
            sampleRate <= 32000 -> 32000
            sampleRate <= 44100 || sampleRate == 88200 || sampleRate == 176400 -> 44100
            else -> 48000
        }
        VBR = VbrMode.vbr_off
        brate = bitrate
        quality = 2
        // A streaming destination cannot seek back to patch a Xing/Info placeholder.
        bWriteVbrTag = false
        write_id3tag_automatic = false
    }

    init {
        val result = lame.lame_init_params(flags)
        if (result != 0 || flags.brate != bitrate || flags.VBR != VbrMode.vbr_off) {
            lame.lame_close(flags)
            throw IOException("Jump3r: init $result, ${flags.brate} kbps")
        }
    }

    private val frameBytes = channels * 2
    private val block = ByteArray(1152 * frameBytes)
    private val samples = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private val left = IntArray(1152)
    private val right = IntArray(1152)
    // LAME needs 7200 + 1.25 * output samples, at most 4x upsampling here.
    private val mp3 = ByteArray(16384)
    private var buffered = 0
    private var hasInput = false
    private var closed = false

    fun write(pcm: ByteArray, offset: Int, length: Int) {
        check(!closed)
        if (offset < 0 || length < 0 || length > pcm.size - offset) throw IndexOutOfBoundsException()
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val count = minOf(end - pos, block.size - buffered)
            pcm.copyInto(block, buffered, pos, pos + count)
            pos += count
            buffered += count
            if (buffered == block.size) {
                try {
                    encodeBlock()
                } catch (failure: Throwable) {
                    // Do not append a trailer to a failed output when use() calls close().
                    closed = true
                    lame.lame_close(flags)
                    throw failure
                }
            }
        }
    }

    private fun encodeBlock() {
        val count = buffered / frameBytes
        for (i in 0 until count) {
            // lame_encode_buffer_int expects full-scale signed 32-bit samples.
            left[i] = samples.get(i * channels).toInt() shl 16
            if (channels == 2) right[i] = samples.get(i * channels + 1).toInt() shl 16
        }
        emit(lame.lame_encode_buffer_int(flags, left, right, count, mp3, 0, mp3.size))
        buffered = 0
        hasInput = true
    }

    private fun emit(size: Int) {
        if (size < 0) throw IOException("Jump3r: encode $size")
        if (size > 0) output.write(mp3, 0, size)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (buffered % frameBytes != 0) throw EOFException("Incomplete PCM frame")
            if (buffered > 0) encodeBlock()
            if (!hasInput) throw EOFException("Empty PCM stream")
            emit(lame.lame_encode_flush(flags, mp3, 0, mp3.size))
            output.flush()
        } finally {
            lame.lame_close(flags)
        }
    }

    // Wire only the codec modules. Jump3r's LameEncoder adapter requires Java Sound.
    private fun createEncoder(): Lame {
        val lame = Lame()
        val gain = GainAnalysis()
        val bits = BitStream()
        val presets = Presets()
        val quantize = Quantize()
        val quantizePvt = QuantizePVT()
        val reservoir = Reservoir()
        val takehiro = Takehiro()
        val tags = VBRTag()
        val version = Version()
        val id3 = ID3Tag()
        val mpg = MPGLib()
        lame.setModules(gain, bits, presets, quantizePvt, quantize, tags, version, id3, mpg)
        bits.setModules(gain, mpg, version, tags)
        presets.setModules(lame)
        quantize.setModules(bits, reservoir, quantizePvt, takehiro)
        quantizePvt.setModules(takehiro, reservoir, lame.enc.psy)
        reservoir.setModules(bits)
        takehiro.setModules(quantizePvt)
        tags.setModules(lame, bits, version)
        id3.setModules(bits, version)
        return lame
    }
}
