package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.IOException

/** Song search on the public YouTube Music site, without an account. */
internal class YouTubeMusicPages(
    private val checkAccess: () -> Unit,
    private val read: (String) -> List<InfoItem> = ::readMusicSearch
) : OnlineCatalogAdapter {
    override val service = OnlineService.YOUTUBE_MUSIC
    override val capabilities = setOf(CatalogCapability.SEARCH)

    override suspend fun search(terms: String): List<OnlineRecording> = withContext(Dispatchers.IO) {
        val valid = musicSearchTerms(terms) ?: throw CatalogIssue("Confira os termos da pesquisa.")
        checkAccess()
        val items = try {
            read(valid)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ReCaptchaException) {
            throw CatalogIssue("O YouTube Music limitou as consultas. Tente mais tarde.")
        } catch (_: IOException) {
            throw CatalogIssue("Não foi possível consultar o YouTube Music. Confira a conexão.")
        } catch (_: Exception) {
            throw CatalogIssue("Não foi possível ler a busca do YouTube Music. Tente abrir no serviço.")
        }
        ensureActive()
        checkAccess()
        items.filterIsInstance<StreamInfoItem>().mapNotNull(::musicRecording).distinctBy { it.id }.take(20)
    }
}

private fun readMusicSearch(terms: String): List<InfoItem> {
    NewPipe.init(VideoDownloader)
    val search = ServiceList.YouTube.getSearchExtractor(terms, listOf(YoutubeSearchQueryHandlerFactory.MUSIC_SONGS), "")
    search.fetchPage()
    return search.initialPage.items
}

private fun musicRecording(item: StreamInfoItem): OnlineRecording? {
    val id = musicPage(item.url)?.publicYouTubeVideo()?.url?.substringAfter("watch?v=") ?: return null
    val title = item.name.orEmpty().trim().ifEmpty { return null }
    return OnlineRecording(
        service = OnlineService.YOUTUBE_MUSIC, id = id, title = title.take(240),
        artist = item.uploaderName.orEmpty().trim().take(160), durationMs = item.duration.coerceIn(0, 86_400) * 1000,
        pageUrl = "https://${OnlineService.YOUTUBE_MUSIC.host}/watch?v=$id"
    )
}
