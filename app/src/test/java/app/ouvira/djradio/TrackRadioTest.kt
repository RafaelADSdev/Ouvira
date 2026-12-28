package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class TrackRadioTest {
    private val now = 1_760_000_000_000L
    private val day = 86_400_000L

    private fun song(
        id: String, artist: String = "Artista $id", album: String = "Álbum $id", folder: String = "Pasta $id",
        title: String = "Faixa $id", offline: Boolean = true, favorite: Boolean = false, count: Int = 0,
        played: Long = 0, duration: Long = 200_000, hidden: Boolean = false, trashed: Boolean = false,
        checksum: Long = -1, bytes: Long = -1
    ) = Song(id, "local:demo", title, artist, album, folder, "$id.mp3", "audio/mpeg", duration = duration,
        local = if (offline) "content://local/$id" else "", remote = if (offline) "" else "remote-$id",
        added = now, favorite = favorite, count = count, played = played, hidden = hidden, trashed = trashed,
        checksum = checksum, bytes = bytes)

    private val seed = song("seed", "Ana Luz", "Maré", "MPB")

    private fun ctx(
        max: Int = 25, random: Long = 7, offline: Boolean = false, excluded: Set<String> = emptySet(),
        recent: List<String> = emptyList(), hour: Int = 21
    ) = DjContext("local", now, hour, offlineOnly = offline, recentIds = recent, excludedIds = excluded,
        maxItems = max, randomSeed = random)

    private fun radio(
        songs: List<Song>, from: Song = seed, ctx: DjContext = ctx(), listening: List<Listening> = emptyList(),
        boosted: Set<String> = emptySet(), history: Boolean = false, discovery: Int = 50
    ) = TrackRadio.picks(songs, from, ctx, listening, boosted, history, discovery)

    private fun List<DjPick>.ids() = map { it.song.id }

    private val library = listOf(seed) + (1..6).map { song("ana$it", "Ana Luz", if (it < 4) "Maré" else "Sal", "MPB") } +
        (1..30).map { song("x$it", "Outro ${it % 10}") }

    // Privacidade

    @Test fun withoutConsentHistoryChangesNothing() {
        val rows = library.flatMap { s -> (1L..3L).map { Listening(s.id, it, 21, 60_000) } }
        val heard = library.mapIndexed { i, s -> s.copy(count = i * 3, played = now - i * day) }
        val clean = radio(library)
        val dirty = radio(heard, heard.first(), ctx(recent = library.map { it.id }), rows)
        assertEquals(clean.map { Triple(it.song.id, it.reason, it.score) },
            dirty.map { Triple(it.song.id, it.reason, it.score) })
        assertTrue(dirty.none { "ouvi" in it.reason || "escuta" in it.reason })
    }

    @Test fun consentedListeningCreatesAnExplainedRelation() {
        val songs = listOf(seed, song("junto"), song("umaVez"), song("pulada"))
        val rows = (1L..3L).flatMap { listOf(Listening("seed", it, 20, 90_000), Listening("junto", it, 20, 90_000),
            Listening("pulada", it, 20, 2_000)) } + Listening("umaVez", 1, 20, 90_000)
        val result = radio(songs, listening = rows, history = true, discovery = 0)
        assertEquals(listOf("junto"), result.ids())
        assertTrue(result.single().reason.startsWith("Você já ouviu as duas"))
        assertTrue(radio(songs, listening = rows, discovery = 0).isEmpty())
    }

    @Test fun consentedHistoryAvoidsRecentAndDiscoveryPrefersUnheard() {
        val songs = listOf(seed) + listOf("a", "b", "c").map { song(it, "Ana Luz") }
        val recent = radio(songs, ctx = ctx(recent = listOf("a")), history = true, discovery = 0)
        assertEquals("a", recent.last().song.id)
        val heard = songs.map { if (it.id == "b") it.copy(count = 50, played = now - 40 * day) else it }
        assertEquals("b", radio(heard, history = true, discovery = 0).first().song.id)
        assertEquals("b", radio(heard, history = true, discovery = 100).last().song.id)
    }

    // Bloqueios

    @Test fun neverReturnsSeedDuplicatesOrBlockedSongs() {
        val songs = library + library + listOf(
            song("oculta", "Ana Luz", hidden = true), song("lixo", "Ana Luz", trashed = true),
            song("restrita", "Ana Luz"), song("ana1", "Ana Luz", "Maré", "MPB", hidden = true))
        val blocked = setOf("oculta", "lixo", "restrita", "ana1", "seed")
        for (level in listOf(0, 50, 100)) {
            val ids = radio(songs, ctx = ctx(max = 500, excluded = setOf("restrita")),
                boosted = blocked, discovery = level).ids()
            assertTrue(ids.isNotEmpty())
            assertEquals(ids.distinct(), ids)
            assertTrue(ids.none { it in blocked })
        }
    }

    @Test fun copiesOfTheSeedOfRestrictedSongsAndOfOtherPicksAreDropped() {
        val songs = listOf(seed,
            song("copiaSemente", "ANA LUZ", "Coletânea", title = "faixa SEED", duration = 201_000),
            song("restrita", "Ana Luz", title = "Proibida"),
            song("copiaRestrita", "Ana Luz", title = "Proibida", duration = 0, album = "Sem álbum"),
            song("nuvem", "Ana Luz", title = "Brisa", offline = false),
            song("baixada", "Ana Luz", title = "Brisa"),
            song("aoVivo", "Ana Luz", title = "Brisa", duration = 290_000),
            song("arq1", "Artista desconhecido", folder = "MPB", checksum = 9, bytes = 100),
            song("arq2", "Artista desconhecido", folder = "MPB", checksum = 9, bytes = 100))
        val ids = radio(songs, ctx = ctx(excluded = setOf("restrita")), discovery = 100).ids().toSet()
        assertEquals(setOf("baixada", "aoVivo", "arq1"), ids)
    }

    @Test fun offlineOnlyReturnsOnlyDownloadedSongs() {
        val songs = listOf(seed.copy(local = "", remote = "r"), song("nuvem", "Ana Luz", offline = false), song("local", "Ana Luz"))
        assertEquals(listOf("local"), radio(songs, songs.first(), ctx(offline = true)).ids())
        assertEquals(setOf("local", "nuvem"), radio(songs, songs.first()).ids().toSet())
    }

    // Qualidade

    @Test fun zeroDiscoveryReturnsOnlyRelatedSongs() {
        val result = radio(library, discovery = 0)
        assertEquals((1..6).map { "ana$it" }.toSet(), result.ids().toSet())
        assertTrue(result.all { "Mesmo artista" in it.reason })
    }

    @Test fun unknownMetadataIsNotARelation() {
        val origin = song("seed", "Artista desconhecido", "Sem álbum", "")
        val songs = listOf(origin, song("a", "Artista desconhecido", "Sem álbum", ""),
            song("b", "Google Drive", "Unknown album", ""), song("c", "", "", ""))
        assertTrue(radio(songs, origin, discovery = 0).isEmpty())
        val explored = radio(songs, origin, discovery = 100)
        assertEquals(3, explored.size)
        assertTrue(explored.all { it.reason == "Descoberta: sem relação identificada nos metadados" })
    }

    @Test fun genericAlbumAndDominantFolderAreNotRelations() {
        val origin = song("seed", "Ana Luz", "Ao vivo", "Músicas")
        val songs = listOf(origin, song("a", album = "Ao vivo"), song("b", folder = "Músicas"), song("c", folder = "Músicas"))
        assertTrue(radio(songs, origin, discovery = 0).isEmpty())
    }

    @Test fun smallFolderAndCreditsAreExplained() {
        val songs = listOf(seed, song("pasta", folder = "MPB"), song("feat", "Beto Mar feat. Ana Luz"),
            song("titulo", "Clara Sol", title = "Sol (part. Ana Luz & Davi)"), song("x"), song("y"))
        val reasons = radio(songs, discovery = 0).associate { it.song.id to it.reason }
        assertEquals(mapOf("pasta" to "Da mesma pasta da faixa inicial", "feat" to "Artista em comum nos créditos",
            "titulo" to "Artista em comum nos créditos"), reasons)
    }

    @Test fun explanationsNeverClaimAudioSimilarity() {
        val forbidden = listOf("som", "soa", "áudio", "ritmo", "bpm", "gênero", "parecid")
        val rows = library.flatMap { s -> (1L..3L).map { Listening(s.id, it, 21, 60_000) } }
        for (history in listOf(false, true)) for (pick in radio(library, listening = rows, history = history, discovery = 100)) {
            assertTrue(pick.reason.isNotBlank())
            assertTrue(pick.reason, forbidden.none { it in pick.reason.lowercase().split(' ') })
        }
    }

    @Test fun explicitFeedbackRaisesAndExplainsTheSong() {
        val songs = listOf(seed) + (1..8).map { song("a$it", "Ana Luz") }
        val first = radio(songs, boosted = setOf("a8"), discovery = 0).first()
        assertEquals("a8", first.song.id)
        assertTrue("você pediu mais desta" in first.reason)
    }

    // Diversidade e descoberta

    @Test fun artistsDoNotRepeatInSequenceWhileThereAreAlternatives() {
        val songs = listOf(seed) + (1..10).map { song("ana$it", "Ana Luz") } +
            (1..10).map { song("p$it", "Vizinho $it", folder = "MPB") } + (1..40).map { song("x$it") }
        val picks = radio(songs, ctx = ctx(max = 16), discovery = 0)
        assertEquals(16, picks.size)
        picks.zipWithNext().forEach { (a, b) -> assertNotEquals(a.song.artist, b.song.artist) }
    }

    @Test fun discoveryAddsOtherArtistsWithoutLosingTheSeed() {
        val songs = listOf(seed) + (1..30).map { song("ana$it", "Ana Luz") } + (1..40).map { song("x$it") }
        val far = listOf(0, 25, 50, 75, 100).map { level ->
            val picks = radio(songs, ctx = ctx(max = 20), discovery = level)
            assertEquals(20, picks.size)
            picks.count { it.reason.startsWith("Descoberta") }
        }
        assertEquals(listOf(0, 2, 5, 7, 10), far)
    }

    // Limites

    @Test fun respectsLimitsAndClampsDiscovery() {
        assertTrue(radio(library, ctx = ctx(max = 0)).isEmpty())
        assertTrue(radio(library, ctx = ctx(max = -3)).isEmpty())
        assertTrue(radio(emptyList()).isEmpty())
        assertTrue(radio(listOf(seed)).isEmpty())
        assertEquals(1, radio(library, ctx = ctx(max = 1)).size)
        assertEquals(36, radio(library, ctx = ctx(max = Int.MAX_VALUE), discovery = 100).size)
        assertEquals(radio(library, discovery = 0), radio(library, discovery = -40))
        assertEquals(radio(library, discovery = 100), radio(library, discovery = 900))
    }

    @Test fun randomSeedIsReproducibleAndInputOrderDoesNotMatter() {
        val first = radio(library, ctx = ctx(random = 11))
        assertEquals(first, radio(library.reversed(), ctx = ctx(random = 11)))
        assertTrue((12L..16L).any { radio(library, ctx = ctx(random = it)).ids() != first.ids() })
    }
}
