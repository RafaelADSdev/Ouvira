package app.ouvira

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class FamilyIntegrationTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private fun pin()="480926".toCharArray()

    @Test fun familyFilterPrecedesLibraryAndTransfers()=runBlocking(Dispatchers.IO) {
        val profiles=app.profiles
        val store=FamilyGate.store(app)
        assertEquals(FamilyPinOutcome.ACCEPTED,store.enroll("local",pin()).outcome)
        val child=profiles.create("Infantil")
        profiles.activate(child)
        try {
            val editor=store.verify(child,pin(),forEditing=true).editor!!
            val safe=Song("s","home","Sol","Grupo","Dia","","","",local="content://safe")
            val other=safe.copy(id="b",title="Outra")
            app.dao.save(safe)
            app.dao.save(other)
            assertTrue(store.update(editor) {
                FamilyRules(true,FamilyMode.CHILD_LIBRARY,false,35,emptyList()).decide("s",FamilyDecision.ALLOW)
            })
            assertEquals(0.35f,FamilyGate.volumeLimit(app,child),0.001f)
            assertFalse(app.permits(other))
            assertFalse(app.permits(other,true))
            assertTrue(app.permits(safe))
            assertEquals(setOf("s"),app.personalIndex().byId.keys)
            val library=withTimeout(5000) { app.personalIndexFlow(flowOf(listOf(safe,other)),child).first() }
            assertEquals(setOf("s"),library.byId.keys)
            assertTrue(store.update(editor){ it.decide("s",FamilyDecision.BLOCK) })
            assertFalse(app.permits(safe))
            assertTrue(app.personalIndex().songs.isEmpty())
            editor.close()
        } finally {
            profiles.activate("local").close()
        }
        assertFalse(FamilyGate.isProtected(app,"local"))
    }

    @Test fun liveSnapshotIncludesEachCheckpointOnceAndResetsOnClear()=runBlocking(Dispatchers.IO) {
        val privacy=app.profiles.active.privacy
        val generation=privacy.generation
        val live=ListeningSegment("s",1000)
        privacy.save(emptyList(),generation,live)
        suspend fun total(at:Long)=privacy.snapshots().first().rows(at,at,java.time.ZoneOffset.UTC).sumOf { it.ms }
        assertEquals(4000L,total(5000))
        assertTrue(app.dao.listening().first().isEmpty())
        privacy.save(live.rows(11000,11000,java.time.ZoneOffset.UTC),generation,ListeningSegment("s",11000))
        assertEquals(11000L,total(12000))
        privacy.clear()
        privacy.save(emptyList(),generation,live)
        assertEquals(0L,total(13000))
    }

    @Test fun disablingSavesTheVisibleSecondsAndStopsTheLiveClock()=runBlocking(Dispatchers.IO) {
        val privacy=app.profiles.active.privacy
        val start=android.os.SystemClock.elapsedRealtime()-2500L
        val generation=privacy.generation
        privacy.save(emptyList(),generation,ListeningSegment("s",start))
        privacy.enable(false)
        val snapshot=privacy.snapshots().first()
        assertNull(snapshot.active)
        assertTrue(snapshot.saved.sumOf { it.ms }>=2500L)
        privacy.enable(true)
        privacy.save(emptyList(),generation,ListeningSegment("s",start))
        assertEquals(snapshot,privacy.snapshots().first())
    }

    @Test fun clearingDiscardsPendingWritesAndPausingStopsCollection()=runBlocking(Dispatchers.IO) {
        val privacy=app.profiles.active.privacy
        val rows=listOf(Listening("s",101,17,3000))
        val start=privacy.generation
        privacy.save(rows,start)
        assertEquals(3000L,app.dao.listening().first().single().ms)
        privacy.clear()
        privacy.save(rows,start)
        assertTrue(app.dao.listening().first().isEmpty())
        privacy.enable(false)
        privacy.save(rows,privacy.generation)
        assertTrue(app.dao.listening().first().isEmpty())
        privacy.enable(true)
    }
}
