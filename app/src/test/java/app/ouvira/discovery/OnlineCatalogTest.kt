package app.ouvira

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URI

internal class OnlineCatalogTest {
    private val access = MusicSearchAccess("profile-one", revision = 3, isProtected = false)

    private val trackYtMusic = OnlineRecording(
        service = OnlineService.YOUTUBE_MUSIC,
        id = "ytm-mar-de-vidro",
        title = "Mar de vidro",
        artist = "Lina Mar",
        album = "Horizonte",
        durationMs = 240_000L,
        pageUrl = "https://music.youtube.com/watch?v=marDeVidro1",
    )

    private val unavailableLiveYtMusic = OnlineRecording(
        service = OnlineService.YOUTUBE_MUSIC,
        id = "ytm-mar-ao-vivo",
        title = "Mar de vidro (ao vivo)",
        artist = "Lina Mar",
        durationMs = 282_000L,
        pageUrl = "https://music.youtube.com/watch?v=marAoVivo99",
        availability = RecordingAvailability.UNAVAILABLE,
        unavailableReason = "A gravação ao vivo não tem download liberado no YouTube Music.",
    )

    private val trackSpotifySameName = OnlineRecording(
        service = OnlineService.SPOTIFY,
        id = "sp-mar-ao-vivo",
        title = "Mar de vidro (ao vivo)",
        artist = "Lina Mar",
        durationMs = 282_000L,
        pageUrl = "https://open.spotify.com/track/1234567890123456789012",
    )

    private val allCapabilities = setOf(
        CatalogCapability.SEARCH,
        CatalogCapability.IDENTIFY_LINK,
        CatalogCapability.LIST_FORMATS,
        CatalogCapability.EXPORT_AUDIO,
    )

    // Test-only fake adapter. Never shipped in app/src/main.
    private class FakeCatalogAdapter(
        override val service: OnlineService,
        override val capabilities: Set<CatalogCapability>,
        private val recordings: List<OnlineRecording> = emptyList(),
        private val links: Map<String, OnlineLinkMatch> = emptyMap(),
        private val formatsById: Map<String, List<OnlineAudioFormat>> = emptyMap(),
        private val resolvedByKey: Map<Pair<String, Int>, OnlineResolvedAudio> = emptyMap(),
        private val onSearch: (suspend () -> Unit)? = null,
        private val onIdentify: (suspend () -> Unit)? = null,
        private val onFormats: (suspend () -> Unit)? = null,
        private val onResolve: (suspend () -> Unit)? = null,
    ) : OnlineCatalogAdapter {
        var searchCalls = 0
        var identifyCalls = 0
        var formatCalls = 0
        var resolveCalls = 0
        val receivedQueries = mutableListOf<String>()
        val receivedPages = mutableListOf<MusicPage>()

        override suspend fun search(terms: String): List<OnlineRecording> {
            searchCalls++
            receivedQueries += terms
            onSearch?.invoke()
            val folded = terms.folded()
            return recordings.filter { "${it.title} ${it.artist} ${it.album}".folded().contains(folded) }
        }

        override suspend fun identifyLink(page: MusicPage): OnlineLinkMatch {
            identifyCalls++
            receivedPages += page
            onIdentify?.invoke()
            return links[page.url] ?: OnlineLinkMatch.Unavailable("Gravação não encontrada no ${service.label}.")
        }

        override suspend fun listFormats(recordingId: String): List<OnlineAudioFormat> {
            formatCalls++
            onFormats?.invoke()
            return formatsById[recordingId].orEmpty()
        }

        override suspend fun resolveAudio(recordingId: String, format: OnlineAudioFormat): OnlineResolvedAudio? {
            resolveCalls++
            onResolve?.invoke()
            return resolvedByKey[recordingId to format.bitrateKbps]
        }
    }

    @Test
    fun productionCatalogEnablesNoExternalServicesAndStillAllowsDirectAuthorizedHttpsFiles() = runBlocking {
        val coordinator = productionOnlineCatalog()
        assertFalse(coordinator.hasAnyEnabledService)

        for (service in OnlineService.entries) {
            assertTrue(coordinator.capabilitiesFor(service).isEmpty())
            assertFalse(coordinator.canSearch(service))
            assertFalse(coordinator.canIdentifyLink(service))
            assertFalse(coordinator.canExport(service))

            val search = coordinator.search(service, "Lina Mar", access) { access }
            assertTrue(search is OnlineSearchOutcome.ServiceNotEnabled)
            assertEquals(service, (search as OnlineSearchOutcome.ServiceNotEnabled).service)

            val recording = trackYtMusic.copy(service = service)
            assertTrue(coordinator.listFormats(recording, access) { access } is OnlineFormatsOutcome.ServiceNotEnabled)
            assertTrue(
                coordinator.prepareConfirmation(
                    recording,
                    OnlineAudioFormat.Mp3(192),
                    OnlineEntry.SEARCH,
                    access,
                ) { access } is OnlineResolutionOutcome.ServiceNotEnabled
            )
        }

        val pageOutcome = coordinator.inspectLink(
            "https://open.spotify.com/track/1234567890123456789012",
            OnlineEntry.PASTED_LINK,
            access,
        ) { access }
        assertTrue(pageOutcome is OnlineLinkOutcome.ServiceNotEnabled)
        assertEquals(OnlineService.SPOTIFY, (pageOutcome as OnlineLinkOutcome.ServiceNotEnabled).service)

        val direct = coordinator.inspectLink(
            "https://files.example.invalid/propria/mar-de-vidro.flac",
            OnlineEntry.PASTED_LINK,
            access,
        ) { access }
        assertTrue(direct is OnlineLinkOutcome.DirectAudio)
        val delivered = mutableListOf<URI>()
        assertTrue((direct as OnlineLinkOutcome.DirectAudio).confirmation.confirm(access, delivered::add))
        assertEquals(listOf(URI("https://files.example.invalid/propria/mar-de-vidro.flac")), delivered)

        val url = "https://studio.example.invalid/album"
        val page = coordinator.inspectLink("Anotação privada\n$url", OnlineEntry.PASTED_LINK, access) { access }
        assertEquals(url, (page as OnlineLinkOutcome.DownloadPage).url.toString())
        assertTrue(coordinator.inspectLink(url, OnlineEntry.PASTED_LINK, access) {
            access.copy(revision = access.revision + 1)
        } is OnlineLinkOutcome.AccessChanged)
    }

    @Test
    fun allThreeEntriesPreserveOriginAndConvergeToTheSameDownloadConfirmation() = runBlocking {
        val targetFormat = OnlineAudioFormat.Mp3(192, estimatedBytes = 5_760_000L)
        val expectedUrl = "https://cdn.example.invalid/ytm/mar-de-vidro-192.mp3"
        val ytMusic = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE_MUSIC,
            capabilities = allCapabilities,
            recordings = listOf(trackYtMusic),
            links = mapOf(
                "https://music.youtube.com/watch?v=marDeVidro1" to OnlineLinkMatch.Track(trackYtMusic),
            ),
            formatsById = mapOf(
                trackYtMusic.id to listOf(
                    OnlineAudioFormat.Original("M4A", 5_280_000L),
                    OnlineAudioFormat.Mp3(128, 3_840_000L),
                    targetFormat,
                    OnlineAudioFormat.Mp3(256, 7_680_000L),
                    OnlineAudioFormat.Mp3(320, 9_600_000L),
                ),
            ),
            resolvedByKey = mapOf(
                (trackYtMusic.id to 192) to OnlineResolvedAudio(
                    service = OnlineService.YOUTUBE_MUSIC,
                    recordingId = trackYtMusic.id,
                    format = targetFormat,
                    audioUrl = expectedUrl,
                ),
            ),
        )
        val spotify = FakeCatalogAdapter(
            service = OnlineService.SPOTIFY,
            capabilities = allCapabilities,
            recordings = listOf(trackSpotifySameName),
        )
        val coordinator = OnlineCatalogCoordinator(listOf(ytMusic, spotify))

        // 1) Pesquisa dentro do Ouvira
        val searchOutcome = coordinator.search(OnlineService.YOUTUBE_MUSIC, "Mar de vidro", access) { access }
        val foundBySearch = (searchOutcome as OnlineSearchOutcome.Results).items.single()
        val readyFromSearch = (
            coordinator.prepareConfirmation(foundBySearch, targetFormat, OnlineEntry.SEARCH, access) { access }
                as OnlineResolutionOutcome.Ready
            ).confirmation

        // 2) Link colado
        val pastedOutcome = coordinator.inspectLink(
            "https://music.youtube.com/watch?v=marDeVidro1",
            OnlineEntry.PASTED_LINK,
            access,
        ) { access } as OnlineLinkOutcome.RecordingFound
        val readyFromPaste = (
            coordinator.prepareConfirmation(pastedOutcome.recording, targetFormat, OnlineEntry.PASTED_LINK, access) { access }
                as OnlineResolutionOutcome.Ready
            ).confirmation

        // 3) Compartilhamento pelo Android (texto extra da pessoa nunca é enviado ao provedor)
        val sharedOutcome = coordinator.inspectLink(
            "Escuta essa música https://music.youtube.com/watch?v=marDeVidro1!",
            OnlineEntry.SHARED_LINK,
            access,
        ) { access } as OnlineLinkOutcome.RecordingFound
        val readyFromShare = (
            coordinator.prepareConfirmation(sharedOutcome.recording, targetFormat, OnlineEntry.SHARED_LINK, access) { access }
                as OnlineResolutionOutcome.Ready
            ).confirmation

        assertEquals(
            listOf("https://music.youtube.com/watch?v=marDeVidro1", "https://music.youtube.com/watch?v=marDeVidro1"),
            ytMusic.receivedPages.map { it.url },
        )

        val entries = listOf(readyFromSearch, readyFromPaste, readyFromShare)
        assertEquals(listOf(OnlineEntry.SEARCH, OnlineEntry.PASTED_LINK, OnlineEntry.SHARED_LINK), entries.map { it.entry })

        val handoffs = mutableListOf<String>()
        for (confirmation in entries) {
            assertEquals(OnlineService.YOUTUBE_MUSIC, confirmation.service)
            assertEquals(trackYtMusic.id, confirmation.recording.id)
            assertEquals(targetFormat, confirmation.format)
            assertEquals(URI(expectedUrl), confirmation.audioUrl)
            assertTrue(confirmation.confirm(access) { url -> handoffs += url.toString() })
            assertFalse(confirmation.confirm(access) { error("Single-use confirmation fired twice") })
        }
        assertEquals(listOf(expectedUrl, expectedUrl, expectedUrl), handoffs)

        // Spotify nunca foi consultado em nenhum dos três caminhos.
        assertEquals(0, spotify.searchCalls)
        assertEquals(0, spotify.identifyCalls)
        assertEquals(0, spotify.formatCalls)
        assertEquals(0, spotify.resolveCalls)
    }

    @Test
    fun availableFormatsHonorOriginAndRejectUnsupportedOrUnauthorizedVariants() = runBlocking {
        for (invalidRate in listOf(0, 64, 96, 160, 512)) {
            val failed = runCatching { OnlineAudioFormat.Mp3(invalidRate) }.isFailure
            assertTrue("Rate $invalidRate should be rejected", failed)
        }

        val ytMusic = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE_MUSIC,
            capabilities = allCapabilities,
            recordings = listOf(trackYtMusic),
            formatsById = mapOf(
                trackYtMusic.id to listOf(
                    OnlineAudioFormat.Mp3(256),
                    OnlineAudioFormat.Original("M4A"),
                    OnlineAudioFormat.Mp3(128),
                    OnlineAudioFormat.Mp3(256), // duplicado deve ser normalizado
                ),
            ),
            resolvedByKey = mapOf(
                (trackYtMusic.id to 0) to OnlineResolvedAudio(
                    OnlineService.YOUTUBE_MUSIC,
                    trackYtMusic.id,
                    OnlineAudioFormat.Original("M4A"),
                    "https://cdn.example.invalid/ytm/mar-de-vidro.m4a",
                ),
                (trackYtMusic.id to 256) to OnlineResolvedAudio(
                    OnlineService.YOUTUBE_MUSIC,
                    trackYtMusic.id,
                    OnlineAudioFormat.Mp3(256),
                    "https://cdn.example.invalid/ytm/mar-de-vidro-256.mp3",
                ),
            ),
        )
        val coordinator = OnlineCatalogCoordinator(listOf(ytMusic))

        val listed = coordinator.listFormats(trackYtMusic, access) { access } as OnlineFormatsOutcome.Available
        assertEquals(listOf(0, 128, 256), listed.formats.map { it.bitrateKbps })
        assertTrue(listed.canExport)

        // Formato 320 kbps não oferecido pela origem: rejeitado sem chamar resolveAudio.
        val unavailable320 = coordinator.prepareConfirmation(
            trackYtMusic,
            OnlineAudioFormat.Mp3(320),
            OnlineEntry.SEARCH,
            access,
        ) { access }
        assertTrue(unavailable320 is OnlineResolutionOutcome.Unavailable)
        assertEquals(0, ytMusic.resolveCalls)

        // Original funciona sem recodificação.
        val originalReady = coordinator.prepareConfirmation(
            trackYtMusic,
            OnlineAudioFormat.Original("M4A"),
            OnlineEntry.SEARCH,
            access,
        ) { access } as OnlineResolutionOutcome.Ready
        assertEquals(URI("https://cdn.example.invalid/ytm/mar-de-vidro.m4a"), originalReady.confirmation.audioUrl)
        assertEquals(0, originalReady.confirmation.format.bitrateKbps)
    }

    @Test
    fun unavailableItemsCollectionsAndCrossOriginResponsesNeverFallbackToAnotherService() = runBlocking {
        val ytMusic = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE_MUSIC,
            capabilities = allCapabilities,
            recordings = listOf(unavailableLiveYtMusic, trackSpotifySameName), // segundo item tenta burlar origem
            links = mapOf(
                "https://music.youtube.com/watch?v=marAoVivo99" to OnlineLinkMatch.Track(unavailableLiveYtMusic),
                "https://music.youtube.com/playlist?list=PLviagem" to OnlineLinkMatch.Collection(
                    OnlineItemKind.PLAYLIST,
                    "Viagem",
                ),
                "https://music.youtube.com/watch?v=spoofedOrigin" to OnlineLinkMatch.Track(trackSpotifySameName),
            ),
        )
        val spotify = FakeCatalogAdapter(
            service = OnlineService.SPOTIFY,
            capabilities = allCapabilities,
            recordings = listOf(trackSpotifySameName),
            formatsById = mapOf(trackSpotifySameName.id to listOf(OnlineAudioFormat.Mp3(320))),
            resolvedByKey = mapOf(
                (trackSpotifySameName.id to 320) to OnlineResolvedAudio(
                    OnlineService.SPOTIFY,
                    trackSpotifySameName.id,
                    OnlineAudioFormat.Mp3(320),
                    "https://cdn.example.invalid/sp/mar-ao-vivo.mp3",
                ),
            ),
        )
        val coordinator = OnlineCatalogCoordinator(listOf(ytMusic, spotify))

        // Busca no YouTube Music descarta item que alega origem Spotify e preserva item indisponível do próprio serviço.
        val searched = coordinator.search(OnlineService.YOUTUBE_MUSIC, "Mar de vidro", access) { access }
            as OnlineSearchOutcome.Results
        assertEquals(listOf(unavailableLiveYtMusic.id), searched.items.map { it.id })

        // Tentar baixar a faixa indisponível explica o motivo e não recorre ao Spotify.
        val unavailableFormats = coordinator.listFormats(unavailableLiveYtMusic, access) { access }
        assertTrue(unavailableFormats is OnlineFormatsOutcome.Unavailable)
        assertTrue((unavailableFormats as OnlineFormatsOutcome.Unavailable).message.contains("YouTube Music"))

        val unavailableResolve = coordinator.prepareConfirmation(
            unavailableLiveYtMusic,
            OnlineAudioFormat.Mp3(320),
            OnlineEntry.SEARCH,
            access,
        ) { access }
        assertTrue(unavailableResolve is OnlineResolutionOutcome.Unavailable)

        // Link de gravação indisponível no YouTube Music nunca procura no Spotify.
        val unavailableLink = coordinator.inspectLink(
            "https://music.youtube.com/watch?v=marAoVivo99",
            OnlineEntry.SHARED_LINK,
            access,
        ) { access }
        assertTrue(unavailableLink is OnlineLinkOutcome.Unavailable)

        // Playlist não é convertida automaticamente em música única.
        val playlistOutcome = coordinator.inspectLink(
            "https://music.youtube.com/playlist?list=PLviagem",
            OnlineEntry.PASTED_LINK,
            access,
        ) { access }
        assertTrue(playlistOutcome is OnlineLinkOutcome.NotSingleTrack)
        assertEquals(OnlineItemKind.PLAYLIST, (playlistOutcome as OnlineLinkOutcome.NotSingleTrack).kind)

        // Resposta adulterada indicando outro serviço é recusada.
        val spoofed = coordinator.inspectLink(
            "https://music.youtube.com/watch?v=spoofedOrigin",
            OnlineEntry.PASTED_LINK,
            access,
        ) { access }
        assertTrue(spoofed is OnlineLinkOutcome.Unavailable)

        assertEquals(0, spotify.searchCalls)
        assertEquals(0, spotify.identifyCalls)
        assertEquals(0, spotify.formatCalls)
        assertEquals(0, spotify.resolveCalls)
    }

    @Test
    fun invalidResolvedAudioUrlsAndCrossServiceExportsAreRejected() = runBlocking {
        val badUrls = listOf(
            "http://cdn.example.invalid/faixa.mp3",
            "https://open.spotify.com/track/faixa.mp3",
            "https://user:pass@cdn.example.invalid/faixa.mp3",
            "https://cdn.example.invalid/faixa.mp3#frag",
            "https://cdn.example.invalid/stream.m3u8",
        )
        for (badUrl in badUrls) {
            val adapter = FakeCatalogAdapter(
                service = OnlineService.YOUTUBE_MUSIC,
                capabilities = allCapabilities,
                formatsById = mapOf(trackYtMusic.id to listOf(OnlineAudioFormat.Mp3(192))),
                resolvedByKey = mapOf(
                    (trackYtMusic.id to 192) to OnlineResolvedAudio(
                        OnlineService.YOUTUBE_MUSIC,
                        trackYtMusic.id,
                        OnlineAudioFormat.Mp3(192),
                        badUrl,
                    ),
                ),
            )
            val coordinator = OnlineCatalogCoordinator(listOf(adapter))
            val outcome = coordinator.prepareConfirmation(
                trackYtMusic,
                OnlineAudioFormat.Mp3(192),
                OnlineEntry.SEARCH,
                access,
            ) { access }
            assertTrue("URL $badUrl must be rejected", outcome is OnlineResolutionOutcome.Unavailable)
        }

        val mismatchedService = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE_MUSIC,
            capabilities = allCapabilities,
            formatsById = mapOf(trackYtMusic.id to listOf(OnlineAudioFormat.Mp3(192))),
            resolvedByKey = mapOf(
                (trackYtMusic.id to 192) to OnlineResolvedAudio(
                    OnlineService.SPOTIFY,
                    trackYtMusic.id,
                    OnlineAudioFormat.Mp3(192),
                    "https://cdn.example.invalid/ok.mp3",
                ),
            ),
        )
        val mismatchOutcome = OnlineCatalogCoordinator(listOf(mismatchedService)).prepareConfirmation(
            trackYtMusic,
            OnlineAudioFormat.Mp3(192),
            OnlineEntry.SEARCH,
            access,
        ) { access }
        assertTrue(mismatchOutcome is OnlineResolutionOutcome.Unavailable)
    }

    @Test
    fun capabilitiesAreStrictlySeparated() = runBlocking {
        val searchAndFormatsOnly = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE,
            capabilities = setOf(CatalogCapability.SEARCH, CatalogCapability.LIST_FORMATS),
            recordings = listOf(trackYtMusic.copy(service = OnlineService.YOUTUBE)),
            formatsById = mapOf(trackYtMusic.id to listOf(OnlineAudioFormat.Mp3(192))),
            resolvedByKey = mapOf(
                (trackYtMusic.id to 192) to OnlineResolvedAudio(
                    OnlineService.YOUTUBE,
                    trackYtMusic.id,
                    OnlineAudioFormat.Mp3(192),
                    "https://cdn.example.invalid/yt/audio.mp3",
                ),
            ),
        )
        val coordinator = OnlineCatalogCoordinator(listOf(searchAndFormatsOnly))
        val trackYt = trackYtMusic.copy(service = OnlineService.YOUTUBE)

        assertTrue(coordinator.search(OnlineService.YOUTUBE, "Mar de vidro", access) { access } is OnlineSearchOutcome.Results)
        val formats = coordinator.listFormats(trackYt, access) { access } as OnlineFormatsOutcome.Available
        assertFalse(formats.canExport)

        // Sem IDENTIFY_LINK, links não consultam o adaptador.
        val linkOutcome = coordinator.inspectLink(
            "https://www.youtube.com/watch?v=marDeVidro1",
            OnlineEntry.PASTED_LINK,
            access,
        ) { access }
        assertTrue(linkOutcome is OnlineLinkOutcome.ServiceNotEnabled)
        assertEquals(0, searchAndFormatsOnly.identifyCalls)

        // Sem EXPORT_AUDIO, não resolve áudio nem cria confirmação.
        val exportOutcome = coordinator.prepareConfirmation(
            trackYt,
            OnlineAudioFormat.Mp3(192),
            OnlineEntry.SEARCH,
            access,
        ) { access }
        assertTrue(exportOutcome is OnlineResolutionOutcome.ServiceNotEnabled)
        assertEquals(0, searchAndFormatsOnly.resolveCalls)
    }

    @Test
    fun protectedProfilesAndMidFlightProfileChangesBlockAndDiscardResponses() = runBlocking {
        val protectedAccess = access.copy(isProtected = true)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val adapter = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE_MUSIC,
            capabilities = allCapabilities,
            recordings = listOf(trackYtMusic),
            links = mapOf("https://music.youtube.com/watch?v=marDeVidro1" to OnlineLinkMatch.Track(trackYtMusic)),
            formatsById = mapOf(trackYtMusic.id to listOf(OnlineAudioFormat.Mp3(192))),
            resolvedByKey = mapOf(
                (trackYtMusic.id to 192) to OnlineResolvedAudio(
                    OnlineService.YOUTUBE_MUSIC,
                    trackYtMusic.id,
                    OnlineAudioFormat.Mp3(192),
                    "https://cdn.example.invalid/ytm/mar.mp3",
                ),
            ),
            onSearch = {
                started.complete(Unit)
                release.await()
            },
        )
        val coordinator = OnlineCatalogCoordinator(listOf(adapter))

        // Perfil protegido não consulta adaptador, não abre link direto e não prepara revisão externa.
        assertTrue(coordinator.search(OnlineService.YOUTUBE_MUSIC, "Mar de vidro", protectedAccess) { protectedAccess } is OnlineSearchOutcome.AccessDenied)
        assertTrue(coordinator.inspectLink("https://files.example.invalid/a.mp3", OnlineEntry.PASTED_LINK, protectedAccess) { protectedAccess } is OnlineLinkOutcome.AccessDenied)
        assertTrue(coordinator.inspectLink("https://files.example.invalid/album", OnlineEntry.PASTED_LINK, protectedAccess) { protectedAccess } is OnlineLinkOutcome.AccessDenied)
        assertTrue(coordinator.inspectLink("https://music.youtube.com/watch?v=marDeVidro1", OnlineEntry.SHARED_LINK, protectedAccess) { protectedAccess } is OnlineLinkOutcome.AccessDenied)
        assertTrue(coordinator.listFormats(trackYtMusic, protectedAccess) { protectedAccess } is OnlineFormatsOutcome.AccessDenied)
        assertTrue(
            coordinator.prepareConfirmation(trackYtMusic, OnlineAudioFormat.Mp3(192), OnlineEntry.SEARCH, protectedAccess) { protectedAccess }
                is OnlineResolutionOutcome.AccessDenied
        )
        assertNull(OnlineExternalReview.prepare(OnlineService.YOUTUBE_MUSIC, "Mar de vidro", protectedAccess))
        assertEquals(0, adapter.searchCalls)
        assertEquals(0, adapter.identifyCalls)
        assertEquals(0, adapter.formatCalls)
        assertEquals(0, adapter.resolveCalls)

        // Troca de perfil durante busca, identificação de link e resolução descarta todas as respostas.
        var live: MusicSearchAccess? = access
        val pendingSearch = async {
            coordinator.search(OnlineService.YOUTUBE_MUSIC, "Mar de vidro", access) { live }
        }
        started.await()
        live = access.copy(profile = "profile-two", isProtected = true)
        release.complete(Unit)
        assertEquals(OnlineSearchOutcome.AccessChanged, pendingSearch.await())

        val identifyStarted = CompletableDeferred<Unit>()
        val identifyRelease = CompletableDeferred<Unit>()
        val resolveStarted = CompletableDeferred<Unit>()
        val resolveRelease = CompletableDeferred<Unit>()
        val slowAdapter = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE_MUSIC,
            capabilities = allCapabilities,
            links = mapOf("https://music.youtube.com/watch?v=marDeVidro1" to OnlineLinkMatch.Track(trackYtMusic)),
            formatsById = mapOf(trackYtMusic.id to listOf(OnlineAudioFormat.Mp3(192))),
            resolvedByKey = mapOf(
                (trackYtMusic.id to 192) to OnlineResolvedAudio(
                    OnlineService.YOUTUBE_MUSIC,
                    trackYtMusic.id,
                    OnlineAudioFormat.Mp3(192),
                    "https://cdn.example.invalid/ytm/mar.mp3",
                ),
            ),
            onIdentify = {
                identifyStarted.complete(Unit)
                identifyRelease.await()
            },
            onResolve = {
                resolveStarted.complete(Unit)
                resolveRelease.await()
            },
        )
        val slowCoordinator = OnlineCatalogCoordinator(listOf(slowAdapter))

        live = access
        val pendingIdentify = async {
            slowCoordinator.inspectLink("https://music.youtube.com/watch?v=marDeVidro1", OnlineEntry.SHARED_LINK, access) { live }
        }
        identifyStarted.await()
        live = access.copy(profile = "profile-two")
        identifyRelease.complete(Unit)
        assertEquals(OnlineLinkOutcome.AccessChanged, pendingIdentify.await())

        live = access
        val pendingResolve = async {
            slowCoordinator.prepareConfirmation(trackYtMusic, OnlineAudioFormat.Mp3(192), OnlineEntry.PASTED_LINK, access) { live }
        }
        resolveStarted.await()
        live = access.copy(isProtected = true)
        resolveRelease.complete(Unit)
        assertEquals(OnlineResolutionOutcome.AccessChanged, pendingResolve.await())

        // Link direto também perde validade se o perfil mudar antes da confirmação.
        val direct = coordinator.inspectLink("https://files.example.invalid/a.mp3", OnlineEntry.PASTED_LINK, access) { access }
            as OnlineLinkOutcome.DirectAudio
        assertFalse(direct.confirmation.confirm(access.copy(profile = "profile-two")) { error("Direct handoff leaked") })

        // Confirmação já pronta perde validade se o perfil ou a revisão familiar mudar antes do toque final.
        val ready = (
            coordinator.prepareConfirmation(trackYtMusic, OnlineAudioFormat.Mp3(192), OnlineEntry.SEARCH, access) { access }
                as OnlineResolutionOutcome.Ready
            ).confirmation
        assertFalse(ready.confirm(access.copy(profile = "profile-two")) { error("Handoff leaked to another profile") })
        assertFalse(ready.confirm(access) { error("Revoked confirmation reused") })

        val readyRevision = (
            coordinator.prepareConfirmation(trackYtMusic, OnlineAudioFormat.Mp3(192), OnlineEntry.PASTED_LINK, access) { access }
                as OnlineResolutionOutcome.Ready
            ).confirmation
        assertFalse(readyRevision.confirm(access.copy(revision = 4)) { error("Handoff survived family revision change") })
    }

    @Test
    fun privateInputsOfflineStateAndExternalSearchReviewPreserveProtections() = runBlocking {
        var online = true
        val adapter = FakeCatalogAdapter(
            service = OnlineService.YOUTUBE,
            capabilities = allCapabilities,
            recordings = listOf(trackYtMusic.copy(service = OnlineService.YOUTUBE)),
            onIdentify = { throw IOException("Sem rede") },
        )
        val coordinator = OnlineCatalogCoordinator(listOf(adapter)) { online }

        // Entradas privadas/links/tokens são bloqueadas antes de alcançar qualquer adaptador.
        for (bad in listOf("https://example.invalid/a.mp3", "/storage/emulated/0/Music", "access_token=segredo", "   ")) {
            val outcome = coordinator.search(OnlineService.YOUTUBE, bad, access) { access }
            assertTrue("Input $bad must be rejected", outcome is OnlineSearchOutcome.InvalidTerms)
            assertNull(OnlineExternalReview.prepare(OnlineService.YOUTUBE, bad, access))
        }
        assertEquals(0, adapter.searchCalls)

        // Sem conexão, informa offline sem chamar o adaptador.
        online = false
        assertTrue(coordinator.search(OnlineService.YOUTUBE, "Lina Mar", access) { access } is OnlineSearchOutcome.Offline)
        assertEquals(0, adapter.searchCalls)

        // Falha de rede durante identificação vira Offline.
        online = true
        val ioOutcome = coordinator.inspectLink(
            "https://www.youtube.com/watch?v=marDeVidro1",
            OnlineEntry.SHARED_LINK,
            access,
        ) { access }
        assertTrue(ioOutcome is OnlineLinkOutcome.Offline)

        // Fluxo externo com revisão gera URLs oficiais HTTPS para os três serviços e respeita cancelamento.
        val expectedExternal = mapOf(
            OnlineService.YOUTUBE_MUSIC to "https://music.youtube.com/search?q=Lina%20Mar",
            OnlineService.YOUTUBE to "https://www.youtube.com/results?search_query=Lina%20Mar",
            OnlineService.SPOTIFY to "https://open.spotify.com/search/Lina%20Mar",
        )
        for ((service, expected) in expectedExternal) {
            val review = requireNotNull(OnlineExternalReview.prepare(service, "  Lina Mar  ", access))
            val opened = mutableListOf<String>()
            assertTrue(review.confirm(access, opened::add))
            assertFalse(review.confirm(access, opened::add))
            assertEquals(listOf(expected), opened)
            assertNotNull(URI(expected).host)
        }

        val canceled = requireNotNull(OnlineExternalReview.prepare(OnlineService.YOUTUBE, "Lina Mar", access))
        canceled.cancel()
        assertFalse(canceled.confirm(access) { error("Canceled review opened") })
    }
}
