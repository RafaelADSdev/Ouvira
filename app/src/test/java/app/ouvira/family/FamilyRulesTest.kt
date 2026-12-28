package app.ouvira

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class FamilyRulesTest {
    @Test fun unknownTracksFollowEachModeEvenWithAssistanceEnabled() {
        for (mode in FamilyMode.entries) {
            for (assistance in listOf(false, true)) {
                val policy = FamilyRules(enabled = true, mode = mode, assistance = assistance)
                    .decide("approved", FamilyDecision.ALLOW).decide("blocked", FamilyDecision.BLOCK)
                assertEquals(mode == FamilyMode.ALLOW_UNKNOWN, policy.allows("unknown", 0, true))
                assertTrue(policy.allows("approved", 0, true))
                assertFalse(policy.allows("blocked", 0, true))
                assertFalse(policy.allows("approved", 0, false))
                assertEquals(mode == FamilyMode.ALLOW_UNKNOWN, policy.decide("blocked", null).allows("blocked", 0, true))
            }
        }
    }

    @Test fun scheduleUsesLocalTimeAndAnExclusiveEndAcrossMidnight() {
        val overnight = FamilyWindow(22 * 60, 6 * 60)
        val midday = FamilyWindow(12 * 60, 13 * 60)
        val policy = FamilyRules(enabled = true, windows = listOf(overnight, midday))
            .decide("approved", FamilyDecision.ALLOW)
        assertFalse(policy.allows("approved", 21 * 60 + 59, true))
        assertTrue(policy.allows("approved", 22 * 60, true))
        assertTrue(policy.allows("approved", 0, true))
        assertTrue(policy.allows("approved", 5 * 60 + 59, true))
        assertFalse(policy.allows("approved", 6 * 60, true))
        assertTrue(policy.allows("approved", 12 * 60, true))
        assertFalse(policy.allows("approved", 13 * 60, true))
        val utc = Instant.parse("2026-12-28T01:00:00Z").toEpochMilli()
        assertEquals(22 * 60, familyMinute(utc, ZoneId.of("America/Sao_Paulo")))
    }

    @Test fun disabledPolicyRetainsItsSettingsAndDamagedRulesBlockPlayback() {
        val rules = FamilyRules(volume = 35, windows = listOf(FamilyWindow(60, 120)))
            .decide("track", FamilyDecision.BLOCK)
        assertFalse(rules.isProtected)
        assertTrue(rules.allows("track", 0, true))
        assertEquals(1f, rules.volumeLimit, 0f)
        assertEquals(.35f, rules.copy(enabled = true).volumeLimit, 0f)
        assertEquals(0f, rules.copy(enabled = true, volume = 0).volumeLimit, 0f)
        assertTrue(rules.copy(damaged = true).isProtected)
        assertFalse(rules.copy(damaged = true).allows("track", 0, true))
        assertEquals(0f, rules.copy(damaged = true).volumeLimit, 0f)
    }

    @Test fun timeInputAcceptsValidClockValues() {
        assertEquals(0, parseFamilyTime("00:00"))
        assertEquals(8 * 60 + 5, parseFamilyTime("8:05"))
        assertEquals(1439, parseFamilyTime("23:59"))
        for (invalid in listOf("24:00", "12:60", "13:1", ":30", "12:", "--:--", "12:00:01")) {
            assertNull(parseFamilyTime(invalid))
        }
        assertThrows(IllegalArgumentException::class.java) { FamilyWindow(0, 0) }
        assertThrows(IllegalArgumentException::class.java) { FamilyWindow(-1, 60) }
    }

    @Test fun persistentThrottleUsesMonotonicTimeWithinTheSameBoot() {
        var clock = FamilyClock(100_000, 50_000, 1)
        var attempts = FamilyAttempts()
        repeat(4) { attempts = attempts.reserve(clock); assertEquals(0L, attempts.remaining(clock)) }
        attempts = attempts.reserve(clock)
        assertEquals(30_000L, attempts.remaining(clock))
        assertEquals(30_000L, attempts.remaining(clock.copy(wall = 10_000_000L)))
        clock = clock.copy(wall = 110_000, elapsed = 60_000)
        assertEquals(20_000L, attempts.remaining(clock))
        assertEquals(20_000L, attempts.remaining(clock.copy(elapsed = 0, boot = 2)))
        clock = clock.copy(wall = 130_000, elapsed = 80_000)
        assertEquals(0L, attempts.remaining(clock))
        assertEquals(60_000L, attempts.reserve(clock).remaining(clock))
        repeat(20) { attempts = attempts.reserve(clock) }
        assertEquals(3_600_000L, attempts.remaining(clock))
    }
}
