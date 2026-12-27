@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class MediaCatalogTest {
    @Test fun libraryExposesShortcutsAndSearchWithoutStartingAudio(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val service=Robolectric.buildService(MusicService::class.java).create()
        try {
            val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName,123,android.os.Process.myUid(),1,1,true,android.os.Bundle.EMPTY,false)
            val session=requireNotNull(service.get().onGetSession(client))
            val callbacks=MediaCatalog(app,app.scope)
            val track=Song("track","phone","Em órbita","Nilo","Viagem","Faixas","a.mp3","audio/mpeg",local="content://test/song")
            runBlocking(Dispatchers.IO){ app.dao.save(track) }
            val tabs=callbacks.onGetChildren(session,client,"root",0,4,null).get(10,TimeUnit.SECONDS)
            assertEquals(listOf("HOME","LISTS","LIBRARY","OFFLINE"), tabs.value!!.map { it.mediaId })
            val offline=callbacks.onGetChildren(session,client,"OFFLINE",0,20,null).get(10,TimeUnit.SECONDS)
            assertEquals("track",offline.value!!.single().mediaId)
            for(query in listOf("orbita","Nilo","viagem")){
                val matches=callbacks.onGetSearchResult(session,client,query,0,10,null).get(10,TimeUnit.SECONDS)
                assertEquals("track",matches.value!!.single().mediaId)
            }
            assertFalse(session.player.playWhenReady)
        } finally { service.destroy() }
    }
}
