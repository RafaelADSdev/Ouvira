package app.ouvira.access

import org.junit.Assert.*
import org.junit.Test
import app.ouvira.access.PartyChange.*

class PartyRulesTest {
    private var serial = 0
    private val all: (PartyItem) -> Boolean = { true }
    private fun party(settings: PartySettings = PartySettings()) =
        Party("p", "g", "host", 1000, settings, people = setOf("ana", "bia", "caio"))
    private fun Party.send(by: String, change: PartyChange, now: Long = 1, epoch: Long = this.epoch, access: (PartyItem) -> Boolean = all) =
        apply(PartyCommand("c${serial++}", by, epoch, now + 10, change), now, access)
    private fun Party.ok(by: String, change: PartyChange, now: Long = 1): Party = send(by, change, now).also { assertNull(it.refusal) }.party

    @Test fun repeatedVoteCountsOnceAndOldResendDoesNotUndoTheChange() {
        val p = party(PartySettings(PartyMode.DEMOCRATIC)).ok("ana", Request("1", "s", "a"), 1).ok("bia", Request("2", "s", "b"), 2)
        val command = PartyCommand("voto", "caio", 1, 100, Vote("2", 5))
        val voted = p.apply(command, 3, all).party
        assertTrue(voted.apply(command, 4, all).repeated)
        assertTrue(voted.send("caio", Vote("2", 5)).repeated)
        assertEquals(1, voted.score("2"))
        assertEquals(listOf("2", "1"), voted.upcoming().map { it.id })
        val withdrawn = voted.ok("caio", Vote("2", 6, up = false))
        assertTrue(withdrawn.send("caio", Vote("2", 5)).repeated)
        assertEquals(0, withdrawn.score("2"))
        assertEquals("empate fica com o mais antigo", listOf("1", "2"), withdrawn.upcoming().map { it.id })
    }

    @Test fun lateVoteForPlayedItemIsRefused() {
        val p = party(PartySettings(skipVotes = 2)).ok("ana", Request("1", "s", "a")).ok("bia", Request("2", "s", "b")).ok("host", Next(null))
        assertEquals("1", p.current)
        assertEquals(PartyRefusal.GONE, p.send("bia", Vote("1", 1)).refusal)
        val skipped = p.ok("ana", VoteSkip("1", 1)).also { assertEquals("1", it.current) }.ok("bia", VoteSkip("1", 1))
        assertEquals("2", skipped.current)
        assertEquals(PartyRefusal.GONE, skipped.send("caio", VoteSkip("1", 1)).refusal)
        assertTrue(skipped.skips.isEmpty())
    }

    @Test fun twoDjsAdvancingAtOnceSkipOnlyOneTrack() {
        var p = party()
        for (i in 1..3) p = p.ok("host", Request("$i", "s", "t$i"))
        p = p.ok("host", SetDj("ana", setOf(PartyControl.SKIP))).ok("host", SetDj("bia", setOf(PartyControl.SKIP))).ok("ana", Next(null))
        p = p.ok("ana", Next("1"))
        assertEquals(PartyRefusal.GONE, p.send("bia", Next("1")).refusal)
        assertEquals("2", p.current)
        assertEquals(PartyRefusal.NO_CONTROL, p.send("ana", Pause(true)).refusal)
        assertEquals(PartyRefusal.NO_CONTROL, p.ok("host", SetDj("ana", emptySet())).send("ana", Next("2")).refusal)
    }

    @Test fun takeoverInvalidatesTheOldHostButKeepsGuestVotes() {
        val p = party().ok("ana", Request("1", "s", "a")).ok("host", SetBackup("bia"))
        assertEquals(PartyRefusal.NO_CONTROL, p.send("ana", TakeOver).refusal)
        val taken = p.ok("bia", TakeOver)
        assertEquals("bia", taken.host)
        assertEquals(PartyRefusal.OLD_HOST, taken.send("host", End, epoch = 1).refusal)
        assertEquals(PartyRefusal.NO_CONTROL, taken.send("host", End).refusal)
        assertNull(taken.send("caio", Vote("1", 1), epoch = 1).refusal)
    }

    @Test fun jukeboxAlternatesPeopleAndLimitsRequests() {
        var p = party(PartySettings(PartyMode.JUKEBOX, perPerson = 2))
        p = p.ok("ana", Request("a1", "s", "1"), 1).ok("ana", Request("a2", "s", "2"), 2).ok("bia", Request("b1", "s", "3"), 3)
        assertEquals(PartyRefusal.LIMIT, p.send("ana", Request("a3", "s", "4")).refusal)
        assertEquals(listOf("a1", "b1", "a2"), p.upcoming().map { it.id })
        p = p.ok("host", Next(null), 4)
        assertEquals(listOf("b1", "a2"), p.upcoming().map { it.id })
    }

    @Test fun approvalRemovalAndEntryAreEnforced() {
        val p = party(PartySettings(PartyMode.DJ)).ok("ana", Request("1", "s", "a"))
        assertTrue(p.upcoming().isEmpty())
        assertEquals(PartyRefusal.NO_CONTROL, p.send("bia", Decide("1", true)).refusal)
        assertEquals(1, p.ok("host", Decide("1", true)).upcoming().size)
        val kicked = p.ok("host", Kick("ana"))
        assertEquals(PartyRefusal.NOT_IN, kicked.send("ana", Vote("1", 1)).refusal)
        assertEquals(PartyRefusal.NOT_IN, kicked.send("ana", Join("ana")).refusal)
        assertEquals(PartyRefusal.CLOSED, p.ok("host", SetOpen(false)).send("davi", Join("davi")).refusal)
        assertEquals(PartyRefusal.NOT_IN, p.send("davi", Join("eva")).refusal)
    }

    @Test fun accessIsCheckedOnRequestAndAgainBeforePlaying() {
        val now = 1L
        var access = AccessState().createGroup("host", "Festa", null, now, "g").share("host", "g", "s", now)
        val gate: (PartyItem) -> Boolean = { access.decide(AccessRequest("host", AccessAction.LISTEN, "g", it.source, it.track), now).allowed }
        assertEquals(PartyRefusal.NO_ACCESS, party().send("ana", Request("x", "outra", "a"), access = gate).refusal)
        val p = party().send("ana", Request("1", "s", "a"), access = gate).party.send("bia", Request("2", "s", "b"), access = gate).party
        access = access.addRule("host", Rule("r", "g", AccessAction.LISTEN, Effect.DENY, track = "a"), now)
        val next = p.send("host", Next(null), access = gate).party
        assertEquals("2", next.current)
        assertEquals(PartyItemStatus.REJECTED, next.items.first { it.id == "1" }.status)
    }

    @Test fun expiryEndAndRepetitionGap() {
        val p = party(PartySettings(repeatGap = 100)).ok("ana", Request("1", "s", "a")).ok("host", Next(null), 5)
        assertEquals(PartyRefusal.REPEATED, p.send("bia", Request("2", "s", "a"), 50).refusal)
        assertNull(p.send("bia", Request("2", "s", "a"), 105).refusal)
        assertEquals(PartyRefusal.EXPIRED, p.apply(PartyCommand("old", "host", 1, 20, Pause(true)), 20, all).refusal)
        assertEquals(PartyRefusal.ENDED, p.send("ana", Vote("1", 1), 1000).refusal)
        assertEquals(PartyRefusal.ENDED, p.ok("host", End).send("ana", Join("ana")).refusal)
    }
}
