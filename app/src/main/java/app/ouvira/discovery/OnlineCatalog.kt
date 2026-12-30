package app.ouvira

import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

internal enum class OnlineService(
    val id: String,
    val label: String,
    val host: String,
    val externalService: MusicSearchService?,
    private val externalPath: String? = null,
) {
    YOUTUBE_MUSIC("youtube_music", "YouTube Music", "music.youtube.com", MusicSearchService.YOUTUBE_MUSIC),
    YOUTUBE("youtube", "YouTube", "www.youtube.com", null, "/results?search_query="),
    SPOTIFY("spotify", "Spotify", "open.spotify.com", MusicSearchService.SPOTIFY);

    fun externalSearchUrl(terms: String): String {
        externalService?.let { return it.url(terms) }
        val encoded = URLEncoder.encode(terms, "UTF-8").replace("+", "%20").replace("*", "%2A")
        return "https://$host${requireNotNull(externalPath)}$encoded"
    }

    companion object {
        fun fromMusicPage(page: MusicPage): OnlineService? =
            entries.firstOrNull { it.label.equals(page.service, ignoreCase = true) }
    }
}

internal enum class CatalogCapability {
    SEARCH,
    IDENTIFY_LINK,
    LIST_FORMATS,
    EXPORT_AUDIO,
}

internal enum class OnlineEntry(val label: String) {
    SEARCH("Pesquisa"),
    PASTED_LINK("Link colado"),
    SHARED_LINK("Compartilhamento"),
}

internal enum class OnlineItemKind(val label: String) {
    TRACK("Música"),
    PLAYLIST("Playlist"),
    ALBUM("Álbum"),
    OTHER("Coleção"),
}

internal data class CatalogLink(val kind: OnlineItemKind, val page: MusicPage)

// A path can identify the type of a link, never the availability or rights of a recording.
// Pass only the service and item identifier to a catalog. Shared URLs often include extra data.
internal fun MusicPage.catalogLink(): CatalogLink? {
    val source = OnlineService.fromMusicPage(this) ?: return null
    val uri = URI(url)
    val path = uri.rawPath.trimEnd('/')
    fun link(kind: OnlineItemKind, route: String) =
        CatalogLink(kind, MusicPage(service, "https://${source.host}$route"))
    if (source == OnlineService.SPOTIFY) {
        if (!uri.host.equals("open.spotify.com", true)) return null
        val match = Regex("""/(?:intl-[A-Za-z-]+/)?(track|album|playlist)/([A-Za-z0-9]{22})""")
            .matchEntire(path) ?: return null
        val (type, id) = match.destructured
        val kind = when (type) {
            "album" -> OnlineItemKind.ALBUM
            "playlist" -> OnlineItemKind.PLAYLIST
            else -> OnlineItemKind.TRACK
        }
        return link(kind, "/$type/$id")
    }
    fun parameter(name: String) = uri.rawQuery.orEmpty().split('&')
        .singleOrNull { it.startsWith("$name=") }?.substringAfter('=')
    val short = uri.host.equals("youtu.be", true)
    if (!short && path == "/playlist") {
        val id = parameter("list")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,256}")) } ?: return null
        return link(OnlineItemKind.PLAYLIST, "/playlist?list=$id")
    }
    // A watch URL can also carry a list parameter. Its primary target is still the video.
    val video = when {
        short -> path.removePrefix("/")
        path == "/watch" -> parameter("v")
        source == OnlineService.YOUTUBE && path.startsWith("/shorts/") -> path.removePrefix("/shorts/")
        else -> null
    } ?: return null
    if (!video.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
    return link(OnlineItemKind.TRACK, "/watch?v=$video")
}

internal enum class RecordingAvailability {
    AVAILABLE,
    UNAVAILABLE,
}

internal sealed class OnlineAudioFormat {
    abstract val bitrateKbps: Int
    abstract val label: String
    abstract val estimatedBytes: Long?

    fun sameVariant(other: OnlineAudioFormat): Boolean =
        this::class == other::class && bitrateKbps == other.bitrateKbps

    data class Original(
        val codecLabel: String = "",
        override val estimatedBytes: Long? = null,
    ) : OnlineAudioFormat() {
        override val bitrateKbps: Int = 0
        override val label: String = if (codecLabel.isBlank()) "Original" else "Original · $codecLabel"
    }

    data class Mp3(
        override val bitrateKbps: Int,
        override val estimatedBytes: Long? = null,
    ) : OnlineAudioFormat() {
        init {
            require(bitrateKbps in SUPPORTED_MP3_RATES) {
                "Taxa MP3 fora das opções permitidas: $bitrateKbps"
            }
        }

        override val label: String = "MP3 $bitrateKbps kbps"
    }

    companion object {
        val SUPPORTED_MP3_RATES = setOf(128, 192, 256, 320)
    }
}

internal data class OnlineRecording(
    val service: OnlineService,
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val artworkUrl: String? = null,
    val pageUrl: String? = null,
    val availability: RecordingAvailability = RecordingAvailability.AVAILABLE,
    val unavailableReason: String = "",
)

internal sealed interface OnlineLinkMatch {
    data class Track(val recording: OnlineRecording) : OnlineLinkMatch
    data class Collection(val kind: OnlineItemKind, val title: String = "") : OnlineLinkMatch
    data class Unavailable(val reason: String) : OnlineLinkMatch
}

internal data class OnlineResolvedAudio(
    val service: OnlineService,
    val recordingId: String,
    val format: OnlineAudioFormat,
    val audioUrl: String,
)

/**
 * Authorized catalog contract for a single service.
 * Each capability is granted independently; none implies the others.
 */
internal interface OnlineCatalogAdapter {
    val service: OnlineService
    val capabilities: Set<CatalogCapability>

    suspend fun search(terms: String): List<OnlineRecording> = emptyList()

    suspend fun identifyLink(page: MusicPage): OnlineLinkMatch =
        OnlineLinkMatch.Unavailable("A identificação de links no ${service.label} ainda não está habilitada.")

    suspend fun listFormats(recordingId: String): List<OnlineAudioFormat> = emptyList()

    suspend fun resolveAudio(recordingId: String, format: OnlineAudioFormat): OnlineResolvedAudio? = null
}

internal class OnlineExternalReview private constructor(
    val service: OnlineService,
    val terms: String,
    private val reviewedAccess: MusicSearchAccess,
) {
    private var pending = true

    fun cancel() {
        pending = false
    }

    fun confirm(access: MusicSearchAccess?, open: (String) -> Unit): Boolean {
        val allowed = pending && !reviewedAccess.isProtected && access == reviewedAccess
        pending = false
        if (!allowed) return false
        open(service.externalSearchUrl(terms))
        return true
    }

    companion object {
        fun prepare(service: OnlineService, input: String, access: MusicSearchAccess?): OnlineExternalReview? {
            if (access == null || access.isProtected) return null
            val terms = musicSearchTerms(input) ?: return null
            return OnlineExternalReview(service, terms, access)
        }
    }
}

internal class DirectAudioConfirmation internal constructor(
    val entry: OnlineEntry,
    val audioUrl: URI,
    private val authorizedAccess: MusicSearchAccess,
) {
    private var pending = true

    fun cancel() {
        pending = false
    }

    fun confirm(liveAccess: MusicSearchAccess?, openDownload: (URI) -> Unit): Boolean {
        val allowed = pending && !authorizedAccess.isProtected && liveAccess == authorizedAccess
        pending = false
        if (!allowed) return false
        val validated = audioLink(audioUrl.toString()) ?: return false
        openDownload(validated)
        return true
    }
}

internal class OnlineDownloadConfirmation internal constructor(
    val entry: OnlineEntry,
    val service: OnlineService,
    val recording: OnlineRecording,
    val format: OnlineAudioFormat,
    val audioUrl: URI,
    private val authorizedAccess: MusicSearchAccess,
) {
    private var pending = true

    fun validFor(access: MusicSearchAccess) = !access.isProtected && access == authorizedAccess

    fun cancel() {
        pending = false
    }

    fun confirm(liveAccess: MusicSearchAccess?, openDownload: (URI) -> Unit): Boolean {
        val allowed = pending && !authorizedAccess.isProtected && liveAccess == authorizedAccess
        pending = false
        if (!allowed) return false
        val validated = audioLink(audioUrl.toString()) ?: return false
        openDownload(validated)
        return true
    }
}

internal sealed interface OnlineSearchOutcome {
    data class Results(
        val service: OnlineService,
        val terms: String,
        val items: List<OnlineRecording>,
    ) : OnlineSearchOutcome

    data class Empty(val service: OnlineService, val terms: String) : OnlineSearchOutcome
    data class ServiceNotEnabled(val service: OnlineService, val message: String) : OnlineSearchOutcome
    data class InvalidTerms(val message: String) : OnlineSearchOutcome
    data class Offline(val service: OnlineService, val message: String) : OnlineSearchOutcome
    data class AccessDenied(val message: String) : OnlineSearchOutcome
    data object AccessChanged : OnlineSearchOutcome
    data class Unavailable(val service: OnlineService, val message: String) : OnlineSearchOutcome
}

internal sealed interface OnlineLinkOutcome {
    data class DirectAudio(val confirmation: DirectAudioConfirmation) : OnlineLinkOutcome
    class DownloadPage(val url: URI) : OnlineLinkOutcome
    data class RecordingFound(
        val entry: OnlineEntry,
        val page: MusicPage,
        val recording: OnlineRecording,
    ) : OnlineLinkOutcome

    data class NotSingleTrack(
        val page: MusicPage,
        val kind: OnlineItemKind,
        val title: String,
        val message: String,
    ) : OnlineLinkOutcome

    data class ServiceNotEnabled(
        val page: MusicPage,
        val service: OnlineService?,
        val message: String,
    ) : OnlineLinkOutcome

    data class Unavailable(
        val page: MusicPage,
        val service: OnlineService?,
        val message: String,
    ) : OnlineLinkOutcome

    data class Offline(val page: MusicPage, val service: OnlineService, val message: String) : OnlineLinkOutcome
    data class AccessDenied(val message: String) : OnlineLinkOutcome
    data object AccessChanged : OnlineLinkOutcome
    data class Invalid(val message: String) : OnlineLinkOutcome
}

internal sealed interface OnlineFormatsOutcome {
    data class Available(
        val service: OnlineService,
        val recording: OnlineRecording,
        val formats: List<OnlineAudioFormat>,
        val canExport: Boolean,
    ) : OnlineFormatsOutcome

    data class ServiceNotEnabled(val service: OnlineService, val message: String) : OnlineFormatsOutcome
    data class Unavailable(val service: OnlineService, val message: String) : OnlineFormatsOutcome
    data class Offline(val service: OnlineService, val message: String) : OnlineFormatsOutcome
    data class AccessDenied(val message: String) : OnlineFormatsOutcome
    data object AccessChanged : OnlineFormatsOutcome
}

internal sealed interface OnlineResolutionOutcome {
    data class Ready(val confirmation: OnlineDownloadConfirmation) : OnlineResolutionOutcome
    data class ServiceNotEnabled(val service: OnlineService, val message: String) : OnlineResolutionOutcome
    data class Unavailable(val service: OnlineService, val message: String) : OnlineResolutionOutcome
    data class Offline(val service: OnlineService, val message: String) : OnlineResolutionOutcome
    data class AccessDenied(val message: String) : OnlineResolutionOutcome
    data object AccessChanged : OnlineResolutionOutcome
}

internal class OnlineCatalogCoordinator(
    adapters: List<OnlineCatalogAdapter>,
    private val isOnline: () -> Boolean = { true },
) {
    private val byService: Map<OnlineService, OnlineCatalogAdapter>

    init {
        val map = LinkedHashMap<OnlineService, OnlineCatalogAdapter>()
        for (adapter in adapters) {
            require(map.put(adapter.service, adapter) == null) {
                "Adaptador duplicado para ${adapter.service.label}"
            }
        }
        byService = map
    }

    val hasAnyEnabledService: Boolean
        get() = byService.values.any { it.capabilities.isNotEmpty() }

    fun capabilitiesFor(service: OnlineService): Set<CatalogCapability> =
        byService[service]?.capabilities.orEmpty()

    fun canSearch(service: OnlineService): Boolean =
        CatalogCapability.SEARCH in capabilitiesFor(service)

    fun canIdentifyLink(service: OnlineService): Boolean =
        CatalogCapability.IDENTIFY_LINK in capabilitiesFor(service)

    fun canExport(service: OnlineService): Boolean =
        CatalogCapability.EXPORT_AUDIO in capabilitiesFor(service)

    fun canOfferDownload(recording: OnlineRecording): Boolean =
        recording.availability == RecordingAvailability.AVAILABLE &&
            canExport(recording.service) && CatalogCapability.LIST_FORMATS in capabilitiesFor(recording.service)

    suspend fun search(
        service: OnlineService,
        input: String,
        access: MusicSearchAccess?,
        liveAccess: () -> MusicSearchAccess?,
    ): OnlineSearchOutcome {
        if (access == null || access.isProtected) {
            return OnlineSearchOutcome.AccessDenied("A busca online está indisponível neste perfil.")
        }
        if (liveAccess() != access) return OnlineSearchOutcome.AccessChanged
        val terms = musicSearchTerms(input) ?: return OnlineSearchOutcome.InvalidTerms(
            if (input.length > MUSIC_SEARCH_LIMIT) "Use até $MUSIC_SEARCH_LIMIT caracteres."
            else "Use apenas título, artista ou álbum, sem links, arquivos ou dados privados."
        )
        val adapter = byService[service]
        if (adapter == null || CatalogCapability.SEARCH !in adapter.capabilities) {
            return OnlineSearchOutcome.ServiceNotEnabled(
                service,
                "A busca integrada do ${service.label} ainda não está habilitada no Ouvira."
            )
        }
        if (!isOnline()) {
            return OnlineSearchOutcome.Offline(service, "Sem conexão para pesquisar no ${service.label}.")
        }
        val raw = try {
            adapter.search(terms)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogIssue) {
            if (!stillAuthorized(access, liveAccess)) return OnlineSearchOutcome.AccessChanged
            return OnlineSearchOutcome.Unavailable(service, e.explanation)
        } catch (_: IOException) {
            return OnlineSearchOutcome.Offline(service, "Sem conexão para pesquisar no ${service.label}.")
        } catch (_: Exception) {
            return OnlineSearchOutcome.Unavailable(service, "Não foi possível consultar o ${service.label} agora.")
        }
        if (!stillAuthorized(access, liveAccess)) return OnlineSearchOutcome.AccessChanged
        val items = raw.filter { it.service == service && it.id.isNotBlank() && it.title.isNotBlank() }
            .distinctBy { it.id }
        return if (items.isEmpty()) OnlineSearchOutcome.Empty(service, terms)
        else OnlineSearchOutcome.Results(service, terms, items)
    }

    suspend fun inspectLink(
        text: String,
        entry: OnlineEntry,
        access: MusicSearchAccess?,
        liveAccess: () -> MusicSearchAccess?,
    ): OnlineLinkOutcome {
        if (access == null || access.isProtected) {
            return OnlineLinkOutcome.AccessDenied("Links e downloads estão indisponíveis neste perfil.")
        }
        if (liveAccess() != access) return OnlineLinkOutcome.AccessChanged
        sharedAudioLink(text)?.let { url ->
            return OnlineLinkOutcome.DirectAudio(DirectAudioConfirmation(entry, url, access))
        }
        sharedDownloadPage(text)?.let { return OnlineLinkOutcome.DownloadPage(it) }
        val page = musicPage(text) ?: return OnlineLinkOutcome.Invalid(
            "Use um link HTTPS de serviço, página ou arquivo de áudio próprio ou autorizado."
        )
        return inspectMusicPage(page, entry, access, liveAccess)
    }

    suspend fun inspectMusicPage(
        page: MusicPage,
        entry: OnlineEntry,
        access: MusicSearchAccess?,
        liveAccess: () -> MusicSearchAccess?,
    ): OnlineLinkOutcome {
        if (access == null || access.isProtected) {
            return OnlineLinkOutcome.AccessDenied("Links e downloads estão indisponíveis neste perfil.")
        }
        if (liveAccess() != access) return OnlineLinkOutcome.AccessChanged
        val validated = musicPage(page.url)?.takeIf { it.service == page.service }
            ?: return OnlineLinkOutcome.Invalid("Não foi possível validar o endereço do serviço musical.")
        val link = validated.catalogLink()
        val canonical = link?.page ?: validated
        if (link != null && link.kind != OnlineItemKind.TRACK) {
            val message = when (link.kind) {
                OnlineItemKind.ALBUM -> "Este link abre um álbum. Para escolher uma música, compartilhe o link da faixa."
                else -> "Este link abre uma playlist. Compartilhe uma faixa ou importe a lista exportada."
            }
            return OnlineLinkOutcome.NotSingleTrack(canonical, link.kind, "", message)
        }
        val service = OnlineService.fromMusicPage(canonical)
            ?: return OnlineLinkOutcome.ServiceNotEnabled(
                canonical,
                null,
                "O download integrado do ${canonical.service} ainda não está disponível no Ouvira."
            )
        val adapter = byService[service]
        if (adapter == null || CatalogCapability.IDENTIFY_LINK !in adapter.capabilities) {
            return OnlineLinkOutcome.ServiceNotEnabled(
                canonical,
                service,
                "O download integrado do ${service.label} ainda não está habilitado no Ouvira."
            )
        }
        if (!isOnline()) {
            return OnlineLinkOutcome.Offline(canonical, service, "Sem conexão para conferir o link no ${service.label}.")
        }
        val match = try {
            adapter.identifyLink(canonical)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogIssue) {
            if (!stillAuthorized(access, liveAccess)) return OnlineLinkOutcome.AccessChanged
            return OnlineLinkOutcome.Unavailable(canonical, service, e.explanation)
        } catch (_: IOException) {
            return OnlineLinkOutcome.Offline(canonical, service, "Sem conexão para conferir o link no ${service.label}.")
        } catch (_: Exception) {
            return OnlineLinkOutcome.Unavailable(
                canonical,
                service,
                "Não foi possível conferir este link no ${service.label}."
            )
        }
        if (!stillAuthorized(access, liveAccess)) return OnlineLinkOutcome.AccessChanged
        return when (match) {
            is OnlineLinkMatch.Track -> {
                val recording = match.recording
                if (recording.service != service || recording.id.isBlank() || recording.title.isBlank()) {
                    OnlineLinkOutcome.Unavailable(
                        canonical,
                        service,
                        "Não foi possível confirmar esta gravação no ${service.label}."
                    )
                } else if (recording.availability != RecordingAvailability.AVAILABLE) {
                    OnlineLinkOutcome.Unavailable(
                        canonical,
                        service,
                        recording.unavailableReason.ifBlank {
                            "Esta gravação não está disponível para download no ${service.label}."
                        }
                    )
                } else {
                    OnlineLinkOutcome.RecordingFound(entry, canonical, recording)
                }
            }

            is OnlineLinkMatch.Collection -> {
                val titleNote = if (match.title.isNotBlank()) " (${match.title})" else ""
                OnlineLinkOutcome.NotSingleTrack(
                    canonical,
                    match.kind,
                    match.title,
                    "Este link do ${service.label} aponta para ${match.kind.label.lowercase()}$titleNote, não para uma música individual."
                )
            }

            is OnlineLinkMatch.Unavailable -> {
                OnlineLinkOutcome.Unavailable(
                    canonical,
                    service,
                    match.reason.ifBlank { "Esta gravação não está disponível no ${service.label}." }
                )
            }
        }
    }

    suspend fun listFormats(
        recording: OnlineRecording,
        access: MusicSearchAccess?,
        liveAccess: () -> MusicSearchAccess?,
    ): OnlineFormatsOutcome {
        if (access == null || access.isProtected) {
            return OnlineFormatsOutcome.AccessDenied("Downloads estão indisponíveis neste perfil.")
        }
        if (liveAccess() != access) return OnlineFormatsOutcome.AccessChanged
        if (recording.availability != RecordingAvailability.AVAILABLE) {
            return OnlineFormatsOutcome.Unavailable(
                recording.service,
                recording.unavailableReason.ifBlank {
                    "Esta gravação não está disponível para download no ${recording.service.label}."
                }
            )
        }
        val adapter = byService[recording.service]
        if (adapter == null || CatalogCapability.LIST_FORMATS !in adapter.capabilities) {
            return OnlineFormatsOutcome.ServiceNotEnabled(
                recording.service,
                "Os formatos de download do ${recording.service.label} ainda não estão habilitados."
            )
        }
        if (!isOnline()) {
            return OnlineFormatsOutcome.Offline(
                recording.service,
                "Sem conexão para consultar os formatos no ${recording.service.label}."
            )
        }
        val raw = try {
            adapter.listFormats(recording.id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return OnlineFormatsOutcome.Offline(
                recording.service,
                "Sem conexão para consultar os formatos no ${recording.service.label}."
            )
        } catch (_: Exception) {
            return OnlineFormatsOutcome.Unavailable(
                recording.service,
                "Não foi possível consultar os formatos no ${recording.service.label}."
            )
        }
        if (!stillAuthorized(access, liveAccess)) return OnlineFormatsOutcome.AccessChanged
        val formats = sanitizeFormats(raw)
        if (formats.isEmpty()) {
            return OnlineFormatsOutcome.Unavailable(
                recording.service,
                "Nenhum formato liberado para esta gravação no ${recording.service.label}."
            )
        }
        return OnlineFormatsOutcome.Available(
            recording.service,
            recording,
            formats,
            canExport = CatalogCapability.EXPORT_AUDIO in adapter.capabilities,
        )
    }

    suspend fun prepareConfirmation(
        recording: OnlineRecording,
        format: OnlineAudioFormat,
        entry: OnlineEntry,
        access: MusicSearchAccess?,
        liveAccess: () -> MusicSearchAccess?,
    ): OnlineResolutionOutcome {
        if (access == null || access.isProtected) {
            return OnlineResolutionOutcome.AccessDenied("Downloads estão indisponíveis neste perfil.")
        }
        if (liveAccess() != access) return OnlineResolutionOutcome.AccessChanged
        if (recording.availability != RecordingAvailability.AVAILABLE) {
            return OnlineResolutionOutcome.Unavailable(
                recording.service,
                recording.unavailableReason.ifBlank {
                    "Esta gravação não está disponível para download no ${recording.service.label}."
                }
            )
        }
        val adapter = byService[recording.service]
        if (adapter == null ||
            CatalogCapability.LIST_FORMATS !in adapter.capabilities ||
            CatalogCapability.EXPORT_AUDIO !in adapter.capabilities
        ) {
            return OnlineResolutionOutcome.ServiceNotEnabled(
                recording.service,
                "O download autorizado do ${recording.service.label} ainda não está habilitado."
            )
        }
        if (!isOnline()) {
            return OnlineResolutionOutcome.Offline(
                recording.service,
                "Sem conexão para preparar o download no ${recording.service.label}."
            )
        }
        val allowedFormats = try {
            sanitizeFormats(adapter.listFormats(recording.id))
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return OnlineResolutionOutcome.Offline(
                recording.service,
                "Sem conexão para confirmar os formatos no ${recording.service.label}."
            )
        } catch (_: Exception) {
            return OnlineResolutionOutcome.Unavailable(
                recording.service,
                "Não foi possível confirmar os formatos no ${recording.service.label}."
            )
        }
        if (!stillAuthorized(access, liveAccess)) return OnlineResolutionOutcome.AccessChanged
        if (allowedFormats.none { it.sameVariant(format) }) {
            return OnlineResolutionOutcome.Unavailable(
                recording.service,
                "O formato ${format.label} não está disponível para esta gravação no ${recording.service.label}."
            )
        }
        val resolved = try {
            adapter.resolveAudio(recording.id, format)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return OnlineResolutionOutcome.Offline(
                recording.service,
                "Sem conexão para obter o arquivo autorizado do ${recording.service.label}."
            )
        } catch (_: Exception) {
            return OnlineResolutionOutcome.Unavailable(
                recording.service,
                "Não foi possível preparar o arquivo no ${recording.service.label}."
            )
        }
        if (!stillAuthorized(access, liveAccess)) return OnlineResolutionOutcome.AccessChanged
        if (resolved == null ||
            resolved.service != recording.service ||
            resolved.recordingId != recording.id ||
            !resolved.format.sameVariant(format)
        ) {
            return OnlineResolutionOutcome.Unavailable(
                recording.service,
                "A resposta do ${recording.service.label} não corresponde à gravação solicitada."
            )
        }
        val validatedUri = audioLink(resolved.audioUrl) ?: return OnlineResolutionOutcome.Unavailable(
            recording.service,
            "O endereço de áudio retornado pelo ${recording.service.label} não passou na validação HTTPS."
        )
        return OnlineResolutionOutcome.Ready(
            OnlineDownloadConfirmation(entry, recording.service, recording, resolved.format, validatedUri, access)
        )
    }

    private fun stillAuthorized(access: MusicSearchAccess, liveAccess: () -> MusicSearchAccess?): Boolean {
        val current = liveAccess() ?: return false
        return !current.isProtected && current == access
    }

    private fun sanitizeFormats(raw: List<OnlineAudioFormat>): List<OnlineAudioFormat> {
        val seen = mutableListOf<OnlineAudioFormat>()
        for (item in raw) {
            if (seen.none { it.sameVariant(item) }) seen.add(item)
        }
        return seen.sortedWith(compareBy<OnlineAudioFormat> { it !is OnlineAudioFormat.Original }.thenBy { it.bitrateKbps })
    }
}

/** An explicitly connected session takes precedence over anonymous search for that service. */
internal fun productionOnlineCatalog(
    isOnline: () -> Boolean = { true },
    connected: List<OnlineCatalogAdapter> = emptyList(),
    publicSearch: YouTubePages? = null,
    musicSearch: YouTubeMusicPages? = null,
): OnlineCatalogCoordinator {
    val adapters = if (publicSearch != null && connected.none { it.service == publicSearch.service })
        connected + publicSearch else connected
    return OnlineCatalogCoordinator(adapters + listOfNotNull(musicSearch), isOnline)
}
