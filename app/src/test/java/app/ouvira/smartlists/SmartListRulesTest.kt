package app.ouvira

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartListRulesTest {
    private val today = 20_000L

    private fun track(id: String, title: String = "Coração", drive: Boolean = true) = Song(
        id, if (drive) "drive:ouvinte@example.test:root" else "folder",
        title, "João", "Álbum da praça", "Verão", "$id.mp3", "audio/mpeg",
        duration = 185_000L, remote = if (drive) "drive-$id" else "",
        added = 1, favorite = true
    )

    @Test fun combinesNormalizedTextAvailabilityOriginAndDurationBeforeApplyingLimit() {
        val rules = SmartListRules(artist = " JOAO ", album = "album", query = "praca verao", favorites = true,
            offline = true, origin = SmartListOrigin.DRIVE, minMinutes = 3, maxMinutes = 4, limit = 1)
        val tracks = listOf(
            track("hidden").copy(hidden = true), track("trashed").copy(trashed = true),
            track("blocked"), track("0-provider"), track("local-only", drive = false), track("long").copy(duration = 300_000),
            track("unknown").copy(duration = 0), track("other-artist").copy(artist = "Lucas"),
            track("not-favorite").copy(favorite = false), track("a"), track("b")
        )
        val checked = ArrayList<String>()
        val results = evaluateSmartList(rules, tracks.shuffled(), today,
            permitted = { it.id != "blocked" }, local = {
                checked.add(it.id)
                it.id != "0-provider"
            })
        assertEquals(listOf("a"), results.map(Song::id))
        assertEquals(listOf("0-provider", "a"), checked)
        val unbounded = evaluateSmartList(SmartListRules(origin = SmartListOrigin.DEVICE), tracks, today,
            permitted = { true }, local = { error("A regra offline está desabilitada") })
        assertEquals(listOf("local-only"), unbounded.map(Song::id))
    }

    @Test fun ordersDeterministicallyAndPlacesUnknownDurationLast() {
        val tracks = listOf(track("0", "Água").copy(duration = 0), track("b", "Água"), track("a", "Agua"))
        val byTitle = evaluateSmartList(SmartListRules(), tracks, today, permitted = { true }, local = { false })
        val byDuration = evaluateSmartList(SmartListRules(order = SmartListOrder.SHORTEST), tracks, today,
            permitted = { true }, local = { false })
        assertEquals(listOf("0", "a", "b"), byTitle.map(Song::id))
        assertEquals(listOf("a", "b", "0"), byDuration.map(Song::id))
        assertFalse(SmartListRules(minMinutes = 5, maxMinutes = 4).isValid())
        assertFalse(SmartListRules(limit = SMART_LIST_TRACK_LIMIT + 1).isValid())
    }

    @Test fun historyFeaturesFailClosedAndUseMeasuredBucketsInsteadOfLegacyCounts() {
        val prior = track("prior").copy(count = 300, played = 999)
        val index = LibraryIndex(listOf(prior, track("recent"), track("old"), track("frequent"), track("future")))
        val history = smartListHistory(index, listOf(
            Listening("recent", today - 29, 0, 2_000),
            Listening("old", today - 30, 23, 1_000),
            Listening("frequent", today, 0, 600_000),
            Listening("future", today + 1, 0, 900_000),
            Listening("blocked", today, 0, 1_000)
        ), today)
        val recentRules = SmartListRules(recent = true, littleListening = true, order = SmartListOrder.RECENT)
        val historyRules = SmartListRules(littleListening = true, order = SmartListOrder.LEAST_PLAYED)
        fun evaluate(rules: SmartListRules, buckets: Map<String, SmartListListening>?) =
            evaluateSmartList(rules, index.songs, today, buckets, permitted = { true }, local = { false }).map(Song::id)
        assertTrue(evaluate(recentRules, null).isEmpty())
        assertTrue(evaluate(SmartListRules(order = SmartListOrder.RECENT), null).isEmpty())
        assertEquals(listOf("recent"), evaluate(recentRules, history))
        assertEquals(listOf("future", "prior", "old", "recent"), evaluate(historyRules, history))
        assertFalse("blocked" in history)
    }

    @Test fun historyAggregatesOnlyAliasesInThePermittedIndex() {
        val first = track("a")
        val second = track("b").copy(remote = first.remote)
        val history = listOf(Listening("a", today - 1, 0, 3_000), Listening("b", today, 0, 4_000))
        assertEquals(mapOf("a" to SmartListListening(today, 7_000)),
            smartListHistory(LibraryIndex(listOf(first, second)), history, today))
        assertEquals(mapOf("a" to SmartListListening(today - 1, 3_000)),
            smartListHistory(LibraryIndex(listOf(first)), history, today))
    }

    @Test fun ordinaryCopyFindsAFreeNameEvenWithCaseAndAccentDifferences() {
        assertEquals("Viagem", smartListCopyName("Viagem", emptyList()))
        assertEquals("Álbuns (3)", smartListCopyName("Álbuns", listOf("ALBUNS", "Álbuns (2)", "Álbuns (4)")))
    }
}
