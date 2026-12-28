package app.ouvira

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetFileDescriptor
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.coroutines.resumeWithException

internal object RecognitionAudio {
    private val microphone = Mutex()
    private val localDocuments = setOf(
        "com.android.externalstorage.documents",
        "com.android.providers.media.documents",
        "com.android.providers.downloads.documents",
    )

    suspend fun decode(context: Context, uri: Uri): FloatArray = decode(context, uri, RECOGNITION_REFERENCE_SECONDS)

    suspend fun sample(context: Context, uri: Uri): FloatArray = decode(context, uri, 10)

    private suspend fun decode(context: Context, uri: Uri, seconds: Int): FloatArray = withContext(Dispatchers.IO) {
        requireLocalUri(uri)
        openAudio(context.contentResolver, uri).use { asset ->
            val extractor = MediaExtractor()
            try {
                ensureActive()
                extractor.setDataSource(asset)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: throw IOException("O arquivo não tem faixa de áudio")
                val format = extractor.getTrackFormat(track)
                extractor.selectTrack(track)
                if (format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) {
                    decodeRaw(extractor, format, seconds)
                } else {
                    decodeCompressed(extractor, format, seconds)
                }
            } finally {
                extractor.release()
            }
        }
    }

    suspend fun listen(context: Context, onSeconds: (Int) -> Unit): FloatArray =
        listen(context, isVisible = { true }, onSeconds = { onSeconds(it) })

    suspend fun listen(
        context: Context,
        isVisible: () -> Boolean,
        onSeconds: suspend (Int) -> Unit,
    ): FloatArray = withContext(Dispatchers.IO) {
        fun checkCaptureAccess() {
            if (!isVisible()) throw CancellationException("Tela de reconhecimento ocultada")
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Permissão do microfone necessária")
            }
        }
        checkCaptureAccess()
        if (!microphone.tryLock()) throw IOException("O microfone já está em uso para reconhecimento")
        try {
            captureRecognitionPcm(openRecording(::checkCaptureAccess), ::checkCaptureAccess, onSeconds)
        } finally {
            microphone.unlock()
        }
    }

    private fun requireLocalUri(uri: Uri) {
        val local = when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> uri.authority.isNullOrEmpty() && uri.path?.startsWith('/') == true
            ContentResolver.SCHEME_ANDROID_RESOURCE -> true
            ContentResolver.SCHEME_CONTENT -> when (uri.authority) {
                "media" -> uri.pathSegments.getOrNull(1) == "audio"
                else -> uri.authority in localDocuments
            }
            else -> false
        }
        require(local) { "Escolha uma cópia de áudio armazenada no aparelho" }
    }

    private suspend fun openAudio(resolver: ContentResolver, uri: Uri): AssetFileDescriptor =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { runCatching { signal.cancel() } }
            try {
                signal.throwIfCanceled()
                val asset = resolver.openAssetFileDescriptor(uri, "r", signal)
                    ?: throw IOException("Não foi possível abrir o áudio local")
                continuation.resume(asset) { _, descriptor, _ -> runCatching { descriptor.close() } }
            } catch (failure: Exception) {
                continuation.resumeWithException(failure)
            }
        }

    @SuppressLint("MissingPermission") // The access check runs before opening and starting the recorder.
    private suspend fun openRecording(checkAccess: () -> Unit): RecognitionRecording {
        val context = currentCoroutineContext()
        for (rate in listOf(44_100, 48_000, 16_000, RECOGNITION_SAMPLE_RATE)) {
            context.ensureActive()
            val channels = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minimum = AudioRecord.getMinBufferSize(rate, channels, encoding)
            if (minimum <= 0) continue

            val format = AudioFormat.Builder().setSampleRate(rate).setChannelMask(channels)
                .setEncoding(encoding).build()
            val record = try {
                checkAccess()
                AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(format)
                    .setBufferSizeInBytes(maxOf(minimum, rate / 5)).build()
            } catch (_: UnsupportedOperationException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) return AndroidRecognitionRecording(record)
            record.release()
        }
        throw IOException("Não foi possível preparar o microfone")
    }
}

private class AndroidRecognitionRecording(private val record: AudioRecord) : RecognitionRecording {
    override val sampleRate: Int get() = record.sampleRate

    override fun start() {
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IOException("Não foi possível iniciar a captura")
        }
    }

    override fun read(buffer: ShortArray): Int =
        record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)

    override fun close() {
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } finally {
            record.release()
        }
    }
}

private const val MAX_RAW_BUFFER = 1024 * 1024
private const val CODEC_WAIT_MICROS = 10_000L
private const val CODEC_STALL_NANOS = 10_000_000_000L

private suspend fun decodeRaw(extractor: MediaExtractor, format: MediaFormat, seconds: Int): FloatArray {
    val context = currentCoroutineContext()
    val layout = DecodedPcm(format)
    val pcm = RecognitionPcm(layout.sampleRate, seconds)
    // WAV PCM is exposed as audio/raw by the platform extractor.
    var buffer = ByteBuffer.allocateDirect(if (Build.VERSION.SDK_INT >= 28) 32 * 1024 else MAX_RAW_BUFFER)
    while (!pcm.full && extractor.sampleTrackIndex >= 0) {
        context.ensureActive()
        rejectEncrypted(extractor.sampleFlags)
        if (Build.VERSION.SDK_INT >= 28) {
            val sampleSize = extractor.sampleSize
            if (sampleSize > MAX_RAW_BUFFER) throw IOException("Bloco PCM excede o tamanho suportado")
            if (sampleSize > buffer.capacity()) buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
        }
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) break
        if (size > buffer.capacity()) throw IOException("Bloco PCM excede o tamanho suportado")
        buffer.position(0).limit(size)
        pcm.append(buffer, layout.channels, layout.encoding)
        if (!pcm.full) extractor.advance()
    }
    return pcm.requireSamples()
}

private suspend fun decodeCompressed(extractor: MediaExtractor, input: MediaFormat, seconds: Int): FloatArray {
    val context = currentCoroutineContext()
    val mime = input.getString(MediaFormat.KEY_MIME) ?: throw IOException("Formato de áudio ausente")
    val codec = MediaCodec.createDecoderByType(mime)
    try {
        codec.configure(input, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var layout: DecodedPcm? = null
        var pcm: RecognitionPcm? = null
        var inputEnded = false
        var lastActivity = System.nanoTime()

        while (pcm?.full != true) {
            context.ensureActive()
            if (!inputEnded) {
                val inputIndex = codec.dequeueInputBuffer(0)
                if (inputIndex >= 0) {
                    inputEnded = queueAudio(extractor, codec, inputIndex)
                    lastActivity = System.nanoTime()
                }
            }

            val outputIndex = codec.dequeueOutputBuffer(info, CODEC_WAIT_MICROS)
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val updated = DecodedPcm(codec.outputFormat)
                if (layout != null && pcm != null && layout.sampleRate != updated.sampleRate) {
                    throw IOException("A taxa de amostragem mudou durante a decodificação")
                }
                layout = updated
                lastActivity = System.nanoTime()
            } else if (outputIndex >= 0) {
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val output = layout ?: DecodedPcm(codec.getOutputFormat(outputIndex)).also { layout = it }
                        val destination = pcm ?: RecognitionPcm(output.sampleRate, seconds)
                            .also { pcm = it }
                        val buffer = codec.getOutputBuffer(outputIndex) ?: throw IOException("PCM indisponível")
                        buffer.clear().position(info.offset).limit(info.offset + info.size)
                        destination.append(buffer, output.channels, output.encoding)
                    }
                } finally {
                    codec.releaseOutputBuffer(outputIndex, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                lastActivity = System.nanoTime()
            } else if (System.nanoTime() - lastActivity >= CODEC_STALL_NANOS) {
                throw IOException("O decodificador deixou de responder")
            }
        }
        return pcm?.requireSamples() ?: throw IOException("Áudio sem amostras PCM")
    } finally {
        codec.release()
    }
}

private fun queueAudio(extractor: MediaExtractor, codec: MediaCodec, index: Int): Boolean {
    val flags = extractor.sampleFlags
    rejectEncrypted(flags)
    val buffer = codec.getInputBuffer(index) ?: throw IOException("Entrada do decodificador indisponível")
    buffer.clear()
    val size = extractor.readSampleData(buffer, 0)
    if (size < 0) {
        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        return true
    }

    val codecFlags = if (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
        MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
    } else 0
    codec.queueInputBuffer(index, 0, size, extractor.sampleTime, codecFlags)
    extractor.advance()
    return false
}

private fun rejectEncrypted(flags: Int) {
    if (flags >= 0 && flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) throw IOException("Áudio protegido")
}

private class DecodedPcm(format: MediaFormat) {
    val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

    // Some older extractors supply the encoding integers before they became public API.
    @SuppressLint("InlinedApi")
    val encoding = when (val value = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        format.getInteger(MediaFormat.KEY_PCM_ENCODING)
    } else AudioFormat.ENCODING_PCM_16BIT) {
        AudioFormat.ENCODING_PCM_8BIT -> RecognitionPcmEncoding.UNSIGNED_8
        AudioFormat.ENCODING_PCM_16BIT -> RecognitionPcmEncoding.SIGNED_16
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> RecognitionPcmEncoding.SIGNED_24
        AudioFormat.ENCODING_PCM_32BIT -> RecognitionPcmEncoding.SIGNED_32
        AudioFormat.ENCODING_PCM_FLOAT -> RecognitionPcmEncoding.FLOAT_32
        else -> throw IOException("Codificação PCM não suportada ($value)")
    }

    init {
        if (sampleRate <= 0 || channels !in 1..32) throw IOException("Formato PCM inválido")
    }
}

private fun RecognitionPcm.requireSamples(): FloatArray {
    if (size == 0) throw IOException("Áudio sem amostras PCM")
    return result()
}
