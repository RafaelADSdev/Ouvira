package app.ouvira.access

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AccessStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("ouvira_access", Context.MODE_PRIVATE)
    private val now = 1000L
    @Before fun clear() { prefs.edit().clear().commit(); context.getSharedPreferences("ouvira_profiles", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun everyFieldSurvivesARestart() {
        val request = AccessRequest("p", AccessAction.OFFLINE, "g", "s", "t", "l")
        val full = AccessState(
            listOf(Group("g", "Família \"A\""), Group("h", "Filhos", "g")), listOf(Membership("g", "p", Role.OWNER), Membership("h", "p", Role.GUEST, 5)),
            listOf(Share("a", "g", "s", "t", "l", true, 9), Share("b", "g", "s")),
            listOf(Rule("r", "g", AccessAction.EXPORT, Effect.APPROVAL, "p", "l", "t", "s", false, 1, 2), Rule("q", "g", AccessAction.VIEW, Effect.DENY)),
            listOf(RuleException("e", "r", "g", "p", "t", AccessAction.EXPORT, 7)),
            listOf(SourceBlock("b", "s", "g", "p", AccessAction.LISTEN, 1, 2), SourceBlock("c", "s")),
            listOf(Approval("x", request, 1, ApprovalStatus.APPROVED, "p", 8)),
            listOf(Invite("i", "hash", "g", Role.MEMBER, "p", 9, 2, setOf("z"), true)),
            listOf(CopyTerm("k", "g", CopyKind.EVENT, 9, 3, "p", "l", "t", false)), listOf(AuditEntry(1, "p", null, "teste")))
        AccessStore(prefs).update { full }
        assertEquals(full, AccessStore(prefs).state.value)
    }

    @Test fun refusedChangeSavesNothing() {
        val store = AccessStore(prefs)
        store.update { createGroup("local", "Casa", null, now, "g") }
        val saved = prefs.getString("state", null)
        assertThrows(AccessRefused::class.java) { store.update { setMember("bia", "g", "bia", Role.ADMIN, null, now) } }
        assertEquals(saved, prefs.getString("state", null))
    }

    @Test fun damagedOrNewerDataBlocksInsteadOfLosingRules() {
        for (raw in listOf("{", """{"format":2}""", encodeAccess(AccessState(rules = listOf(Rule("r", "g", AccessAction.VIEW, Effect.DENY)))).replace("DENY", "OUTRO"))) {
            prefs.edit().clear().putString("state", raw).commit()
            val store = AccessStore(prefs)
            assertTrue(store.state.value.damaged)
            val child = AccessRequest("filho", AccessAction.LISTEN, source = "s", track = "t")
            assertEquals(AccessReason.DAMAGED, store.state.value.decide(child, now).reason)
            assertTrue(store.state.value.decide(child.copy(profile = PRINCIPAL), now).allowed)
            assertThrows(AccessRefused::class.java) { store.update { createGroup("local", "Casa", null, now) } }
            assertEquals(raw, prefs.getString("state", null))
            store.startOver()
            assertEquals(raw, prefs.getString("state_damaged", null))
            assertFalse(AccessStore(prefs).state.value.damaged)
        }
    }

    @Test fun profilesAreReadWithDefaultsAndNeverWritten() {
        assertEquals(ProfileList("local", mapOf("local" to "Principal")), Profiles.read(context))
        val profiles = context.getSharedPreferences("ouvira_profiles", Context.MODE_PRIVATE)
        assertTrue(profiles.all.isEmpty())
        profiles.edit().putString("active", "f").putString("profiles", """{"local":"Principal","f":"Filho"}""").commit()
        assertEquals("Filho", Profiles.read(context).run { name(active) })
    }

    @Test fun gateUsesTheActiveProfile() {
        val store = AccessStore.get(context)
        store.update { AccessState(blocks = listOf(SourceBlock("b", "s", profile = "f"))) }
        try {
            assertTrue(AccessGate.check(context, AccessAction.LISTEN, "s", "t").allowed)
            context.getSharedPreferences("ouvira_profiles", Context.MODE_PRIVATE).edit().putString("active", "f").commit()
            assertEquals(AccessReason.SOURCE, AccessGate.check(context, AccessAction.LISTEN, "s", "t").reason)
            assertTrue(AccessGate.check(context, AccessAction.LISTEN, "outra", "t").allowed)
        } finally { store.update { AccessState() } }
    }
}
