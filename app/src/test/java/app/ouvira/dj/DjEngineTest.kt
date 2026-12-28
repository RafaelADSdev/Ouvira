package app.ouvira

import org.junit.Assert.*
import org.junit.Test

class DjEngineTest {
    private val dayMs = 86_400_000L
    private val now = 1_760_000_000_000L

    private fun song(
        id: String,
        title: String = "Faixa $id",
        artist: String = "Artista $id",
        album: String = "Álbum $id",
        folder: String = "Geral",
        offline: Boolean = true,
        cloud: Boolean = false,
        favorite: Boolean = false,
        count: Int = 0,
        playedDaysAgo: Int? = null,
        addedDaysAgo: Int = 2,
        duration: Long = 200_000L,
        hidden: Boolean = false,
        trashed: Boolean = false
    ) = Song(
        id = id,
        source = if (cloud) "drive:demo" else "local:demo",
        title = title,
        artist = artist,
        album = album,
        folder = folder,
        fileName = "$id.mp3",
        mime = "audio/mpeg",
        duration = duration,
        local = if (offline) "content://local/$id" else "",
        remote = if (cloud) "remote-$id" else "",
        added = now - addedDaysAgo * dayMs,
        favorite = favorite,
        count = count,
        played = playedDaysAgo?.let { now - it * dayMs } ?: 0L,
        hidden = hidden,
        trashed = trashed
    )

    private val catalog = listOf(
        song("s1", "Horizonte", "Ana Luz", "Maré", "MPB", offline = true, favorite = true, count = 12, playedDaysAgo = 25),
        song("s2", "Vento Sul", "Ana Luz", "Maré", "MPB", offline = false, cloud = true, favorite = true, count = 8, playedDaysAgo = 15),
        song("s3", "Noite Clara", "Beto Mar", "Prisma", "Eletrônica", offline = true, count = 6, playedDaysAgo = 1),
        song("s4", "Madrugada", "Clara Sol", "Ecos", "MPB", offline = true, count = 10, playedDaysAgo = 40),
        song("s5", "Chuva Fina", "Davi Rio", "Estação", "Jazz", offline = false, cloud = true, count = 4, playedDaysAgo = 30),
        song("s6", "Aurora", "Eva Paz", "Alvorada", "Folk", offline = true, count = 0, addedDaysAgo = 45),
        song("s7", "Caminhos", "Beto Mar", "Prisma", "Eletrônica", offline = true, count = 3, playedDaysAgo = 12),
        song("s8", "Brisa", "Ana Luz", "Silêncio", "MPB", offline = true, count = 2, playedDaysAgo = 18),
        song("s9", "Oculta", "Fantasma", "X", hidden = true),
        song("s10", "Lixeira", "Fantasma", "Y", trashed = true)
    )

    @Test
    fun filterPlayableRemovesHiddenTrashedDuplicatesExcludedAndCloudWhenOffline() {
        val withDup = catalog + catalog.first()
        val offline = DjEngine.filterPlayable(withDup, offlineOnly = true, excludedIds = setOf("s6"))
        val ids = offline.map { it.id }

        assertEquals(ids.distinct(), ids)
        assertFalse("s9" in ids)
        assertFalse("s10" in ids)
        assertFalse("s6" in ids)
        assertFalse("s2" in ids)
        assertFalse("s5" in ids)
        assertTrue("s1" in ids)
        assertTrue("s3" in ids)
    }

    @Test
    fun dayPhaseMapsHoursCorrectly() {
        assertEquals(DayPhase.DAWN, dayPhase(0))
        assertEquals(DayPhase.DAWN, dayPhase(5))
        assertEquals(DayPhase.MORNING, dayPhase(6))
        assertEquals(DayPhase.MORNING, dayPhase(11))
        assertEquals(DayPhase.AFTERNOON, dayPhase(12))
        assertEquals(DayPhase.AFTERNOON, dayPhase(17))
        assertEquals(DayPhase.NIGHT, dayPhase(18))
        assertEquals(DayPhase.NIGHT, dayPhase(23))
    }

    @Test
    fun momentMixPrioritizesListeningPhaseAndRespectsOfflineFilter() {
        val listening = listOf(
            Listening("s3", 100L, 21, 600_000L),
            Listening("s4", 100L, 22, 300_000L),
            Listening("s2", 100L, 21, 900_000L) // cloud-only
        )
        val onlineMix = DjEngine.momentMix(
            songs = catalog,
            listening = listening,
            ctx = DjContext(profileId = "local", nowMillis = now, hour = 21, offlineOnly = false)
        )
        assertEquals("Mix da noite", onlineMix.title)
        assertTrue(onlineMix.picks.isNotEmpty())
        assertTrue(onlineMix.picks.all { it.reason.isNotBlank() })
        assertEquals("s2", onlineMix.picks.first().song.id)
        assertTrue(onlineMix.picks.first().reason.contains("horário"))

        val offlineMix = DjEngine.momentMix(
            songs = catalog,
            listening = listening,
            ctx = DjContext(profileId = "local", nowMillis = now, hour = 21, offlineOnly = true)
        )
        assertTrue(offlineMix.songs.all { it.offline })
        assertEquals("s3", offlineMix.picks.first().song.id)
    }

    @Test
    fun momentMixWorksWithoutListeningHistory() {
        val selection = DjEngine.momentMix(
            songs = catalog,
            listening = emptyList(),
            ctx = DjContext(profileId = "local", nowMillis = now, hour = 9, offlineOnly = true)
        )
        assertEquals("Mix da manhã", selection.title)
        assertTrue(selection.picks.isNotEmpty())
        assertTrue(selection.songs.all { it.offline })
        assertTrue(selection.picks.all { it.reason.isNotBlank() })
    }

    @Test
    fun rediscoveriesPreferIdlePlayedTracksAndDescribeDays() {
        val selection = DjEngine.rediscoveries(
            songs = catalog,
            ctx = DjContext(profileId = "local", nowMillis = now, hour = 15, offlineOnly = true),
            minIdleDays = 7
        )
        assertEquals("Redescobertas", selection.title)
        assertTrue(selection.songs.all { it.offline })
        val topIds = selection.songs.take(3).map { it.id }
        assertTrue("s1" in topIds || "s4" in topIds)
        assertNotEquals("s3", selection.songs.first().id) // tocada há 1 dia
        val favPick = selection.picks.first { it.song.id == "s1" }
        assertTrue(favPick.reason.contains("Favorita"))
        assertTrue(favPick.reason.contains("25 dias"))
    }

    @Test
    fun radioByArtistAndAlbumStartsWithSeedAndAddsRelatedTracks() {
        val seeds = DjEngine.radioSeeds(catalog, offlineOnly = true)
        assertTrue(seeds.any { it is RadioSeed.Artist && it.name == "Ana Luz" })
        assertTrue(seeds.any { it is RadioSeed.Album && it.title == "Prisma" && it.artist == "Beto Mar" })

        val artistRadio = DjEngine.radio(
            songs = catalog,
            seed = RadioSeed.Artist("Ana Luz"),
            ctx = DjContext(profileId = "local", nowMillis = now, hour = 14, offlineOnly = true)
        )
        assertEquals("Rádio de Ana Luz", artistRadio.title)
        assertEquals(artistRadio.songs.map { it.id }.distinct(), artistRadio.songs.map { it.id })
        assertTrue(artistRadio.songs.all { it.offline })
        assertTrue(artistRadio.songs.take(2).all { it.artist == "Ana Luz" })
        assertTrue(artistRadio.picks.size > 2) // inclui relacionadas
        assertTrue(artistRadio.picks.all { it.reason.isNotBlank() })

        val albumRadio = DjEngine.radio(
            songs = catalog,
            seed = RadioSeed.Album("Prisma", "Beto Mar"),
            ctx = DjContext(profileId = "local", nowMillis = now, hour = 14, offlineOnly = true)
        )
        assertEquals("Rádio · Prisma", albumRadio.title)
        assertTrue(albumRadio.songs.take(2).all { it.album == "Prisma" })
        assertTrue(albumRadio.songs.all { it.offline })
    }

    @Test
    fun smartShuffleRespectsMemoryAvoidsClusteringAndResetsWhenExhausted() {
        val offlinePool = DjEngine.filterPlayable(catalog, offlineOnly = true)
        val firstRun = DjEngine.smartShuffle(
            songs = catalog,
            ctx = DjContext(
                profileId = "local",
                nowMillis = now,
                hour = 10,
                offlineOnly = true,
                recentIds = emptyList(),
                randomSeed = 42L
            )
        )
        val sameSeed = DjEngine.smartShuffle(
            songs = catalog,
            ctx = DjContext(
                profileId = "local",
                nowMillis = now,
                hour = 10,
                offlineOnly = true,
                recentIds = emptyList(),
                randomSeed = 42L
            )
        )
        assertEquals(firstRun.songs.map { it.id }, sameSeed.songs.map { it.id })
        assertFalse(firstRun.memoryReset)
        // Verifica que há variedade consecutiva de artistas quando há alternativas
        val consecutiveSameArtist = firstRun.songs.zipWithNext().count { (a, b) -> a.artist == b.artist }
        assertEquals(0, consecutiveSameArtist)

        val recent = listOf("s1", "s3", "s4")
        val withMemory = DjEngine.smartShuffle(
            songs = catalog,
            ctx = DjContext(
                profileId = "local",
                nowMillis = now,
                hour = 10,
                offlineOnly = true,
                recentIds = recent,
                randomSeed = 42L
            )
        )
        // Inéditas vêm antes das que já estão na memória
        val freshCount = offlinePool.count { it.id !in recent }
        assertTrue(withMemory.songs.take(freshCount).none { it.id in recent })

        val exhausted = DjEngine.smartShuffle(
            songs = catalog,
            ctx = DjContext(
                profileId = "local",
                nowMillis = now,
                hour = 10,
                offlineOnly = true,
                recentIds = offlinePool.map { it.id },
                randomSeed = 42L
            )
        )
        assertTrue(exhausted.memoryReset)
        assertEquals(offlinePool.size, exhausted.songs.size)
    }

    @Test
    fun nextMemoryDeduplicatesAndCapsSize() {
        val next = DjEngine.nextMemory(
            previous = listOf("a", "b", "c", "d"),
            played = listOf("c", "e", "e"),
            maxSize = 4
        )
        assertEquals(listOf("c", "e", "a", "b"), next)
    }

    @Test
    fun lyricOffsetMatchesParseLyricsConvention() {
        val parsed = parseLyrics("[00:05.00]Linha 1\n[00:10.00]Linha 2")
        val earlier = applyLyricOffset(parsed, 500L)
        assertEquals(listOf(4_500L, 9_500L), earlier.map { it.time })
        assertEquals(0, activeLyricIndex(parsed, 4_500L, 500L))
        assertEquals(-1, activeLyricIndex(parsed, 4_499L, 500L))

        val later = applyLyricOffset(parsed, -1_000L)
        assertEquals(listOf(6_000L, 11_000L), later.map { it.time })
        assertEquals(-1, activeLyricIndex(parsed, 5_500L, -1_000L))
        assertEquals(0, activeLyricIndex(parsed, 6_000L, -1_000L))

        val clampedEarly = applyLyricOffset(parsed, 99_999L)
        assertEquals(listOf(0L, 0L), clampedEarly.map { it.time })
        assertEquals(LYRICS_OFFSET_MAX_MS, clampLyricOffset(99_999L))
        assertEquals(LYRICS_OFFSET_MIN_MS, clampLyricOffset(-99_999L))
        assertEquals("0,00 s", formatLyricOffset(0L))
        assertEquals("+0,50 s", formatLyricOffset(500L))
        assertEquals("-1,25 s", formatLyricOffset(-1_250L))
    }
}
