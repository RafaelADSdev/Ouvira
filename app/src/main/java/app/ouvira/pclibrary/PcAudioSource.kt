@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory

private const val PC_SCHEME = "ouvira-pc"

/** The URI holds only the track id. Address and token stay inside [PcClient]. */
internal fun pcTrackUri(id: String): Uri = Uri.Builder().scheme(PC_SCHEME).authority("track").appendPath(id).build()

/** Reads straight from the paired PC. No cache sits on top of it. */
internal class PcAudioSource(private val client: PcClient) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var audio: PcAudio? = null
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri.scheme != PC_SCHEME) throw PcFailure(PcFault.PROTOCOL)
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val next = try {
            client.audio(dataSpec.uri.lastPathSegment.orEmpty(), dataSpec.position, dataSpec.length)
        } catch (_: IllegalArgumentException) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        audio = next
        started = true
        transferStarted(dataSpec)
        return next.length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = audio?.read(buffer, offset, length) ?: return C.RESULT_END_OF_INPUT
        if (count < 0) return C.RESULT_END_OF_INPUT
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try { audio?.close() } finally {
            audio = null
            if (started) { started = false; transferEnded() }
        }
    }
}

/** Progressive only: a reply can never be read as a manifest that points somewhere else. */
internal fun pcMediaSources(client: PcClient): ProgressiveMediaSource.Factory =
    ProgressiveMediaSource.Factory(DataSource.Factory { PcAudioSource(client) },
        DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
        .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val fault = loadErrorInfo.exception.pcFailure()?.fault
                return if (fault == null || fault == PcFault.UNREACHABLE) super.getRetryDelayMsFor(loadErrorInfo)
                else C.TIME_UNSET
            }
        })
