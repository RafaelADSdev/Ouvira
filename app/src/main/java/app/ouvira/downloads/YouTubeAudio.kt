package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.coroutineContext

/** The person's choice. The title is only a label until the video is read. */
internal data class YouTubeDraft(val page: MusicPage, val title: String = "")

internal class VideoAudio(val url: URI, val title: String, val version: String)
internal class FetchedVideo(val title: String, val audio: FetchedAudio)

internal fun interface VideoTransport {
    suspend fun fetch(page: MusicPage, folder: File, wifi: Boolean, progress: suspend (Int) -> Unit): FetchedVideo
}

private const val VIDEO_BLOCK = 2 * 1024 * 1024L
private const val MAX_REPLY = 16 * 1024 * 1024
private const val BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
private const val VIDEO_CHANGED = "Não foi possível obter o áudio deste vídeo. Atualize o Ouvira ou tente mais tarde."
private const val VIDEO_NETWORK = "A conexão com o YouTube foi interrompida."
private val blockRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

internal fun youTubeSource(address: String): MusicPage? = musicPage(address)?.publicYouTubeVideo()

/** "Artist - Title" is the file name pattern that the library already reads. */
internal fun videoTitle(title: String, channel: String): String {
    val name = title.trim()
    val author = channel.trim().removeSuffix(" - Topic").removeSuffix("VEVO").trim()
    val full = if (author.isEmpty() || Regex("\\s[-–—]\\s").containsMatchIn(name)) name else "$author - $name"
    return safeName(full).take(100).ifBlank { "Vídeo do YouTube" }
}

// The extractor needs one process-wide client. It has no account or cookies and only reaches YouTube.
private object VideoDownloader : Downloader() {
    override fun execute(request: Request): Response {
        val url = URI(request.url())
        val host = url.host.orEmpty().lowercase()
        if (url.scheme != "https" || listOf("youtube.com", "youtubei.googleapis.com").none { host == it || host.endsWith(".$it") })
            throw IOException(VIDEO_NETWORK)
        val connection = publicDownloadConnection(url)
        try {
            connection.requestMethod = request.httpMethod()
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", BROWSER)
            request.headers().forEach { (name, values) ->
                connection.setRequestProperty(name, values.joinToString(","))
            }
            request.dataToSend()?.let { body ->
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status == 429) throw ReCaptchaException("Limite de consultas", "https://www.youtube.com")
            val bytes = ByteArrayOutputStream()
            (if (status >= 400) connection.errorStream else connection.inputStream)?.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > MAX_REPLY) throw IOException(VIDEO_NETWORK)
                    bytes.write(buffer, 0, count)
                }
            }
            return Response(status, connection.responseMessage, connection.headerFields.filterKeys { it != null },
                bytes.toString("UTF-8"), connection.url.toString())
        } finally {
            connection.disconnect()
        }
    }
}

/** AAC is chosen because every supported Android can play, tag and convert it. Dubbed tracks are skipped. */
internal fun bestVideoAudio(streams: List<AudioStream>): AudioStream? = streams.filter {
    it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.format?.mimeType == "audio/mp4" &&
        (it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL)
}.maxByOrNull { it.averageBitrate }

internal fun readVideoAudio(page: MusicPage, downloader: Downloader = VideoDownloader): VideoAudio {
    val video = page.publicYouTubeVideo() ?: throw PersonalSourceException("Use um link de vídeo do YouTube.")
    try {
        NewPipe.init(downloader)
        val info = ServiceList.YouTube.getStreamExtractor(video.url)
        info.fetchPage()
        if (info.streamType != StreamType.VIDEO_STREAM && info.streamType != StreamType.POST_LIVE_STREAM)
            throw PersonalSourceException("Transmissões ao vivo não podem ser baixadas.")
        val stream = bestVideoAudio(info.audioStreams)
            ?: throw PersonalSourceException("Este vídeo não oferece um áudio compatível.")
        val url = videoFileUrl(stream.content) ?: throw PersonalSourceException(VIDEO_CHANGED)
        val modified = url.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("lmt=") }.orEmpty()
        return VideoAudio(url, videoTitle(info.name, info.uploaderName.orEmpty()),
            "${video.url} ${stream.itag} $modified")
    } catch (e: PersonalSourceException) {
        throw e
    } catch (_: ReCaptchaException) {
        throw PersonalSourceException("O YouTube limitou as consultas desta rede. Tente mais tarde.")
    } catch (_: SignInConfirmNotBotException) {
        throw PersonalSourceException("O YouTube pediu uma verificação para esta rede. Tente mais tarde ou use outra conexão.")
    } catch (_: ContentNotAvailableException) {
        throw PersonalSourceException("Vídeo indisponível, privado, pago ou com restrição de idade ou região.")
    } catch (_: ExtractionException) {
        throw PersonalSourceException(VIDEO_CHANGED)
    } catch (_: IOException) {
        // Transport errors may carry a signed address.
        throw IOException(VIDEO_NETWORK)
    } catch (_: RuntimeException) {
        throw PersonalSourceException(VIDEO_CHANGED)
    } catch (_: LinkageError) {
        // The script engine is not packaged. A video that depends on it cannot be read.
        throw PersonalSourceException(VIDEO_CHANGED)
    }
}

internal fun videoFileUrl(raw: String): URI? = runCatching { URI(raw) }.getOrNull()?.takeIf {
    it.scheme == "https" && it.rawUserInfo == null && it.port in listOf(-1, 443) &&
        it.host.orEmpty().lowercase().endsWith(".googlevideo.com")
}

internal suspend fun Ouvira.fetchYouTubeAudio(
    page: MusicPage, folder: File, wifiOnly: Boolean, progress: suspend (Int) -> Unit
): FetchedVideo = withContext(Dispatchers.IO) {
    checkDownloadNetwork(wifiOnly)
    val video = readVideoAudio(page)
    coroutineContext.ensureActive()
    val file = fetchVideoBlocks(video, folder, progress, { checkDownloadNetwork(wifiOnly) })
    if (!hasAudioWithoutVideo(file)) {
        file.delete()
        throw PersonalSourceException("O YouTube não entregou um áudio válido.")
    }
    progress(100)
    FetchedVideo(video.title, FetchedAudio(file, "audio/mp4", "m4a"))
}

// A single request for the whole file is delivered at playback speed, so ask for consecutive blocks.
// Completed bytes stay in the private folder and a later attempt continues from them.
internal suspend fun fetchVideoBlocks(
    video: VideoAudio, folder: File, progress: suspend (Int) -> Unit, checkNetwork: () -> Unit,
    open: (URI) -> HttpURLConnection = ::publicDownloadConnection,
    availableBytes: () -> Long = { folder.usableSpace }, block: Long = VIDEO_BLOCK
): File {
    if (!folder.isDirectory && !folder.mkdirs()) throw PersonalSourceException("Não foi possível gravar o arquivo temporário.")
    val file = File(folder, "video.part")
    val state = File(folder, "video.txt")
    val saved = if (state.isFile) state.readText().lines() else emptyList()
    var total = saved.getOrNull(1)?.toLongOrNull()?.takeIf { saved[0] == video.version && file.length() in 1..it } ?: -1L
    if (total < 0) {
        state.delete()
        file.delete()
    }
    var size = file.length()
    var reported = -2
    while (total < 0 || size < total) {
        coroutineContext.ensureActive()
        checkNetwork()
        val end = if (total < 0) size + block - 1 else minOf(size + block, total) - 1
        var address = video.url
        var connection = openBlock(address, size, end, open)
        try {
            for (hop in 1..3) {
                if (videoCall { connection.responseCode } !in listOf(301, 302, 303, 307, 308)) break
                address = videoFileUrl(connection.getHeaderField("Location").orEmpty())
                    ?: throw PersonalSourceException(VIDEO_CHANGED)
                connection.disconnect()
                connection = openBlock(address, size, end, open)
            }
            // An expired address answers 403. The next attempt reads the video again.
            if (videoCall { connection.responseCode } != 206) throw IOException(VIDEO_NETWORK)
            val range = blockRange.matchEntire(connection.getHeaderField("Content-Range").orEmpty())
                ?.destructured?.toList()?.map { it.toLongOrNull() ?: -1L }
            if (range == null || range[0] != size || range[1] !in size..end || range[2] <= range[1] ||
                (total >= 0 && range[2] != total) ||
                connection.contentType.orEmpty().substringBefore(';').trim() != "audio/mp4"
            ) throw PersonalSourceException(VIDEO_CHANGED)
            if (total < 0) {
                total = range[2]
                if (total > MAX_PERSONAL_BYTES) throw PersonalSourceException("O áudio ultrapassa o limite de 200 MiB.")
                if (availableBytes() < total) throw PersonalSourceException("Não há espaço para baixar este arquivo.")
                state.writeText(video.version + "\n" + total)
            }
            val expected = range[1] + 1
            videoCall { connection.inputStream }.use { input ->
                FileOutputStream(file, true).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val count = videoCall { input.read(buffer) }
                        if (count < 0) break
                        if (size + count > expected) throw PersonalSourceException(VIDEO_CHANGED)
                        output.write(buffer, 0, count)
                        size += count
                        val percent = (size * 100 / total).toInt().coerceAtMost(99)
                        if (percent != reported) {
                            reported = percent
                            progress(percent)
                        }
                    }
                }
            }
            if (size != expected) throw IOException(VIDEO_NETWORK)
        } finally {
            connection.disconnect()
        }
    }
    return file
}

private fun openBlock(url: URI, start: Long, end: Long, open: (URI) -> HttpURLConnection) =
    videoCall { open(url) }.apply {
        instanceFollowRedirects = false
        connectTimeout = 15_000
        readTimeout = 20_000
        useCaches = false
        setRequestProperty("User-Agent", BROWSER)
        setRequestProperty("Accept-Encoding", "identity")
        setRequestProperty("Range", "bytes=$start-$end")
    }

// Never let a signed address reach a message or a log.
private inline fun <T> videoCall(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: PersonalSourceException) {
    throw e
} catch (_: IOException) {
    throw IOException(VIDEO_NETWORK)
}
