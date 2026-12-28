@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class PlaybackStabilityTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private fun song(id:String)=Song(id,"phone",id,"Nilo","Viagem","Faixas",
        "$id.mp3","audio/mpeg",local="content://test/$id")
    private fun item(id:String)=MediaItem.Builder().setMediaId(id).setUri("ouvira://track/$id").build()

    private fun withPlayer(vararg ids:String,test:suspend (ExoPlayer)->Unit) {
        val player=ExoPlayer.Builder(app).build()
        try {
            player.setMediaItems(ids.map(::item))
            runBlocking { test(player) }
        } finally { player.release() }
    }

    @Test fun aQueueEditedDuringTheOfflineCheckNeverUsesStaleIndexes()=withPlayer("a","b","c","d") { player ->
        var checks=0
        val plan=player.planFallback(OfflineRule.RECOVER,{ true }) { spots ->
            // The first answer points at row 3, which stops existing right after.
            if(checks++==0) player.removeMediaItem(1)
            setOf(spots.first { it.id=="d" }.index)
        }
        assertEquals(2,checks)
        assertEquals("d",player.getMediaItemAt(plan!!.next!!).mediaId)
        assertEquals(listOf("a","c"),plan.skipped)
    }

    @Test fun changingTracksDuringTheOfflineCheckCancelsTheFallback()=withPlayer("a","b","c") { player ->
        val plan=player.planFallback(OfflineRule.SKIP,{ player.currentMediaItem?.mediaId=="a" }) {
            player.seekToDefaultPosition(1)
            setOf(2)
        }
        assertNull(plan)
        assertEquals("b",player.currentMediaItem?.mediaId)
    }

    @Test fun waitingWithNothingOfflineDoesNotDuplicateTheRestOfTheQueue()=withPlayer("a","b","c") { player ->
        for(rule in OfflineRule.entries)
            assertEquals(FallbackPlan(null,emptyList()),player.planFallback(rule,{ true }) { emptySet() })
        // Tracks that were really passed over are still recovered.
        assertEquals(FallbackPlan(2,listOf("a","b")),
            player.planFallback(OfflineRule.RECOVER,{ true }) { setOf(2) })
        assertEquals(FallbackPlan(2,emptyList()),
            player.planFallback(OfflineRule.SKIP,{ true }) { setOf(2) })
    }

    @Test fun repeatAllContinuesFromTheStartOfTheQueue()=withPlayer("a","b","a") { player ->
        player.seekToDefaultPosition(1)
        assertEquals(listOf(1,2),player.upcomingSpots().map { it.index })
        player.repeatMode=Player.REPEAT_MODE_ALL
        assertEquals(listOf(QueueSpot(1,"b"),QueueSpot(2,"a"),QueueSpot(0,"a")),player.upcomingSpots())
    }

    @Test fun aFinishedQueueIsNotSavedAtItsLastInstant() {
        assertEquals(0L,resumePosition(Player.STATE_ENDED,180_000))
        for(state in listOf(Player.STATE_IDLE,Player.STATE_BUFFERING,Player.STATE_READY))
            assertEquals(34_567L,resumePosition(state,34_567))
        assertEquals(0L,resumePosition(Player.STATE_IDLE,-1))
    }

    @Test fun savedModesAreNotAppliedToADifferentQueue()=withPlayer("a","b") { player ->
        val saved=Checkpoint(ids=listOf("b","a"),current=0,position=0,shuffle=true,repeat=Player.REPEAT_MODE_ALL)
        assertFalse(player.restoreModes(saved,listOf(item("b"),item("a"))))
        assertFalse(player.shuffleModeEnabled)
        assertEquals(Player.REPEAT_MODE_OFF,player.repeatMode)
    }

    @Test fun systemResumptionBeforeTheServiceRestoreKeepsShuffleAndRepeat() {
        val app=app
        runBlocking(Dispatchers.IO) {
            app.dao.save(song("a"))
            app.dao.save(song("b"))
            app.dao.save(Checkpoint(ids=listOf("b","a"),current=1,position=34_567,
                shuffle=true,repeat=Player.REPEAT_MODE_ALL))
        }
        val service=Robolectric.buildService(MusicService::class.java).create()
        try {
            val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName,123,android.os.Process.myUid(),1,1,true,Bundle.EMPTY,true)
            val player=service.get().onGetSession(client).player
            // The main looper has not been pumped, so this normally precedes the restore.
            player.setMediaItems(listOf(song("b").item(app),song("a").item(app)),1,34_567)
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6)
            while(!player.shuffleModeEnabled && System.nanoTime()<deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue(player.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_ALL,player.repeatMode)
            assertEquals("a",player.currentMediaItem?.mediaId)
            assertEquals(34_567L,player.currentPosition)
            assertFalse(player.playWhenReady)
        } finally { service.destroy() }
    }

    @Test fun anUnavailableTrackDoesNotShiftTheChosenOne() {
        val app=app
        // Populate before the service subscribes so it cannot see a half-built fixture.
        runBlocking(Dispatchers.IO) { for(id in listOf("a","b","c")) app.dao.save(song(id)) }
        val service=Robolectric.buildService(MusicService::class.java).create()
        val catalog=MediaCatalog(app,app.scope)
        try {
            val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName,123,android.os.Process.myUid(),1,1,true,Bundle.EMPTY,true)
            val session=service.get().onGetSession(client)
            fun choose(index:Int,vararg ids:String)=catalog.onSetMediaItems(session,client,
                ids.map { MediaItem.Builder().setMediaId(it).build() },index,1_200).get(10,TimeUnit.SECONDS)
            val chosen=choose(2,"a","missing","b","c")
            assertEquals(listOf("a","b","c"),chosen.mediaItems.map { it.mediaId })
            assertEquals("b",chosen.mediaItems[chosen.startIndex].mediaId)
            assertEquals(1_200L,chosen.startPositionMs)
            assertEquals(0,choose(C.INDEX_UNSET,"missing","b","c").startIndex)
            // Another song must not start in place of the one that was picked.
            assertThrows(ExecutionException::class.java) { choose(1,"a","missing","c") }
        } finally { catalog.release(); service.destroy() }
    }
}
