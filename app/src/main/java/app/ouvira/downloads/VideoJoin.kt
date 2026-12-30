package app.ouvira

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

private const val SAMPLE_BYTES = 8 * 1024 * 1024

/** Copies the encoded picture and sound into one MP4, in time order and without a new encoding. */
internal suspend fun joinVideo(picture: File, sound: File, output: File) {
    if (output.exists()) output.delete()
    if (output.absoluteFile.parentFile!!.usableSpace < picture.length() + sound.length())
        throw PersonalSourceException("Não há espaço para montar este vídeo.")
    val sources = listOf(MediaExtractor(), MediaExtractor())
    var muxer: MediaMuxer? = null
    var complete = false
    try {
        val writer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
        val tracks = sources.zip(listOf(picture to "video/", sound to "audio/")) { source, (file, kind) ->
            source.setDataSource(file.path)
            val index = (0 until source.trackCount).first {
                source.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith(kind)
            }
            source.selectTrack(index)
            writer.addTrack(source.getTrackFormat(index))
        }
        writer.start()
        val buffer = ByteBuffer.allocateDirect(SAMPLE_BYTES)
        val info = MediaCodec.BufferInfo()
        val written = intArrayOf(0, 0)
        while (true) {
            coroutineContext.ensureActive()
            val next = sources.indices.filter { sources[it].sampleTime >= 0 }.minByOrNull { sources[it].sampleTime } ?: break
            val source = sources[next]
            val size = source.readSampleData(buffer, 0)
            if (size < 0) break
            val key = source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            info.set(0, size, source.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            writer.writeSampleData(tracks[next], buffer, info)
            written[next]++
            source.advance()
        }
        check(written.all { it > 0 })
        writer.stop()
        complete = true
    } catch (e: RuntimeException) {
        // Cancellation is also a RuntimeException on the JVM.
        coroutineContext.ensureActive()
        throw PersonalSourceException("Este aparelho não conseguiu montar o vídeo. Baixe somente o áudio.")
    } finally {
        sources.forEach { it.release() }
        runCatching { muxer?.release() }
        if (!complete) output.delete()
    }
}
