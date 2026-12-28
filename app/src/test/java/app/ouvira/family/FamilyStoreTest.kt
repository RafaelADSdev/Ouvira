package app.ouvira

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.ouvira.access.AccessStore
import app.ouvira.access.AccessState
import app.ouvira.access.SourceBlock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FamilyStoreTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val files get() = File(context.noBackupFilesDir, "ouvira-family")
    private var active = FAMILY_PRINCIPAL
    private var time = FamilyClock(100_000, 50_000, 1)
    private fun store() = FamilyStore(context, { active }, { time })
    private fun pin() = "726405".toCharArray()

    @Test fun onlyPrincipalCanEnrollAndOnlyTheAuthorizedActiveProfileCanChangeRules() = runBlocking {
        val store = store()
        assertEquals(FamilyPinStatus.MISSING, store.pinStatus())
        active = "bia"
        assertEquals(FamilyPinOutcome.PROFILE_CHANGED, store.enroll(active, pin()).outcome)
        assertEquals(FamilyPinOutcome.UNAVAILABLE, store.verify(active, pin(), forEditing = true).outcome)
        active = FAMILY_PRINCIPAL
        val digits = pin()
        assertEquals(FamilyPinOutcome.ACCEPTED, store.enroll(active, digits).outcome)
        assertTrue(digits.all { it == '\u0000' })
        val auth = File(files, "responsavel.json").readText()
        assertFalse(auth.contains("726405"))
        assertTrue(auth.contains("\"salt\""))
        assertTrue(auth.contains("\"hash\""))
        assertEquals(FamilyPinOutcome.UNAVAILABLE, store.enroll(active, "123456".toCharArray()).outcome)
        assertEquals(FamilyPinOutcome.PROFILE_CHANGED, store.verify(active, pin(), forEditing = true).outcome)

        active = "bia"
        assertFalse(store.update(FamilyEditor(active)) { it.copy(enabled = true) })
        val editor = store.verify(active, pin(), forEditing = true).editor!!
        val policy = FamilyRules(true, FamilyMode.CHILD_LIBRARY, true, 40, listOf(FamilyWindow(1300, 240)))
            .decide("x", FamilyDecision.ALLOW).decide("y", FamilyDecision.BLOCK)
        val before = store.revision.value
        assertTrue(store.update(editor) { policy })
        assertTrue(store.revision.value > before)
        val reopened = store()
        assertEquals(policy, reopened.rules(active))
        assertEquals(FamilyRules(), reopened.rules("outro"))
        assertEquals(FamilyRules(), reopened.rules(FAMILY_PRINCIPAL))
        assertFalse(reopened.update(editor) { it.copy(enabled = false) })
        active = "outro"
        assertFalse(store.update(editor) { it.copy(enabled = false) })
        active = "bia"
        editor.close()
        assertFalse(store.update(editor) { it.copy(enabled = false) })
        val again = reopened.verify(active, pin(), forEditing = true).editor!!
        assertTrue(reopened.update(again) { it.copy(enabled = false) })
        assertEquals(policy.copy(enabled = false), store().rules(active))
    }

    @Test fun failedAttemptsSurviveRestartAndSuccessfulPinResetsThrottle() = runBlocking {
        val initial = store()
        assertEquals(FamilyPinOutcome.ACCEPTED, initial.enroll(active, pin()).outcome)
        active = "bia"
        repeat(4) {
            assertEquals(FamilyPinOutcome.INCORRECT, initial.verify(active, "000000".toCharArray(), false).outcome)
        }
        val locked = initial.verify(active, "000000".toCharArray(), false)
        assertEquals(FamilyPinOutcome.LOCKED, locked.outcome)
        assertEquals(30_000L, locked.waitMs)
        val reopened = store()
        assertEquals(FamilyPinOutcome.LOCKED, reopened.verify(active, pin(), false).outcome)
        time = time.copy(wall = 130_000, elapsed = 80_000)
        assertEquals(FamilyPinOutcome.ACCEPTED, reopened.verify(active, pin(), false).outcome)
        assertEquals(FamilyPinOutcome.INCORRECT, reopened.verify(active, "000000".toCharArray(), false).outcome)
    }

    @Test fun gateChecksEachProfileAndAnApprovalCannotOverrideSourcePermissions() = runBlocking {
        val store = store()
        assertEquals(FamilyPinOutcome.ACCEPTED, store.enroll(active, pin()).outcome)
        active = "bia"
        val editor = store.verify(active, pin(), true).editor!!
        val song = Song("track", "origin", "Faixa", "Artista", "", "", "faixa.mp3", "audio/mpeg")
        assertTrue(store.update(editor) { it.copy(enabled = true, volume = 35).decide(song.id, FamilyDecision.ALLOW) })
        assertTrue(FamilyGate.isProtected(context, active))
        assertFalse(FamilyGate.isProtected(context, FAMILY_PRINCIPAL))
        assertFalse(FamilyGate.isProtected(context, "outro"))
        assertEquals(.35f, FamilyGate.volumeLimit(context, active), 0f)
        val access = AccessStore.get(context)
        val previous = access.state.value
        try {
            assertTrue(FamilyGate.allows(context, active, song, time.wall))
            access.update { AccessState(blocks = listOf(SourceBlock("x", song.source, profile = "bia"))) }
            assertFalse(FamilyGate.allows(context, active, song, time.wall))
        } finally {
            access.update { previous }
        }
    }

    @Test fun damagedFilesDoNotSilentlyRemoveProtectionOrReplaceThePin() = runBlocking {
        assertTrue(files.mkdirs() || files.isDirectory)
        File(files, "perfil-bia.json").writeText("{")
        File(files, "responsavel.json").writeText("{}")
        val store = store()
        assertTrue(store.rules("bia").damaged)
        assertEquals(FamilyPinStatus.UNAVAILABLE, store.pinStatus())
        assertEquals(FamilyPinOutcome.UNAVAILABLE, store.enroll(active, pin()).outcome)
        assertEquals("{}", File(files, "responsavel.json").readText())
    }
}
