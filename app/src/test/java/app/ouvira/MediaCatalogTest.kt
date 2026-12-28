@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.content.ComponentName
import android.content.Intent
import android.media.browse.MediaBrowser
import android.os.Bundle
import android.os.Looper
import android.service.media.MediaBrowserService
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class MediaCatalogTest {
    private fun song(id:String,title:String=id)=Song(id,"phone",title,"Nilo","Viagem","Faixas",
        "a.mp3","audio/mpeg",local="content://test/song")

    @Test fun accessIsCheckedOnceTheRealControllerIsKnown(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val service=Robolectric.buildService(MusicService::class.java).create()
        try {
            val callbacks=MediaCatalog(app,app.scope)
            fun accepted(pkg:String,verified:Boolean,trusted:Boolean=false):Boolean {
                val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                    pkg,123,53123,0,0,trusted,android.os.Bundle.EMPTY,verified)
                return callbacks.onConnect(service.get().onGetSession(client),client).isAccepted
            }
            assertFalse(accepted("com.example.unknown",true))
            assertFalse(accepted("com.google.android.projection.gearhead",false))
            assertTrue(accepted("com.google.android.projection.gearhead",true))
            assertTrue(accepted("com.android.systemui",true,true))
        } finally { service.destroy() }
    }

    @Test fun androidAutoCanBindThroughThePlatformMediaBrowser(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val service=Robolectric.buildService(MusicService::class.java).create()
        val name=ComponentName(app,MusicService::class.java)
        var problem:String?=null
        var children:List<MediaBrowser.MediaItem>?=null
        val browser=MediaBrowser(app,name,object:MediaBrowser.ConnectionCallback(){
            override fun onConnectionFailed(){ problem="Falha na conexão" }
        },null)
        fun await(done:()->Boolean) {
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
            while(!done() && problem==null && System.nanoTime()<deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertNull(problem)
            assertTrue("O navegador não recebeu uma resposta",done())
        }
        try {
            val binder=service.get().onBind(Intent(MediaBrowserService.SERVICE_INTERFACE).setComponent(name))
            assertNotNull("MediaBrowser do sistema precisa receber o binder",binder)
            shadowOf(app).setComponentNameAndServiceForBindService(name,binder)
            browser.connect()
            await { browser.isConnected }
            fun open(parent:String):List<MediaBrowser.MediaItem> {
                children=null
                browser.subscribe(parent,object:MediaBrowser.SubscriptionCallback(){
                    override fun onChildrenLoaded(id:String,items:MutableList<MediaBrowser.MediaItem>){ children=items }
                    override fun onError(id:String){ problem="Não abriu $id" }
                })
                await { children!=null }
                browser.unsubscribe(parent)
                return children!!
            }
            val tabs=open(browser.root)
            assertEquals(listOf("Início","Playlists","Biblioteca","Offline"),tabs.map { it.description.title.toString() })
            assertTrue(tabs.all { it.isBrowsable && !it.isPlayable && it.description.iconUri?.scheme=="android.resource" })
            assertTrue(browser.extras!!.getBoolean("android.media.browse.SEARCH_SUPPORTED"))
            assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                browser.extras!!.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE))
            runBlocking(Dispatchers.IO){
                val art=java.io.File(app.covers,"artist.jpg").apply { writeBytes(byteArrayOf(1,2,3)) }
                app.dao.save(song("a","Primeira").copy(art=art.absolutePath))
                app.dao.save(song("b","Segunda"))
                app.dao.save(Mix("Estrada",listOf("b","a")))
                val saved=app.dao.find("a")!!
                assertEquals("content://app.ouvira.covers/art/artist.jpg",saved.coverUri(app).toString())
                assertNull(saved.copy(art=java.io.File(app.cacheDir,"replay/a.jpg").path).coverUri(app))
            }
            val mix=open(tabs[1].mediaId!!).first { it.description.title=="Estrada" }
            assertEquals("content",mix.description.iconUri!!.scheme)
            assertEquals("2 músicas",mix.description.subtitle)
            assertEquals("Suas playlists",mix.description.extras!!.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE))
            val choices=open(mix.mediaId!!)
            assertEquals(listOf("Tocar tudo","Segunda","Primeira"),choices.map { it.description.title.toString() })
            assertTrue(choices.all { it.isPlayable && !it.isBrowsable })
            val songs=open(tabs[2].mediaId!!).first { it.description.title=="Músicas" }
            assertEquals("Primeira",open(songs.mediaId!!)[1].description.title)
            val local=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName,123,android.os.Process.myUid(),1,1,true,Bundle.EMPTY,true)
            // Android's system session manager is a no-op in Robolectric. Feed the
            // IDs returned by the platform browser through the Media3 controller.
            val session=service.get().onGetSession(local)
            val future=androidx.media3.session.MediaController.Builder(app,session.token).buildAsync()
            await { future.isDone }
            val controller=future.get()
            try {
                controller.setMediaItem(MediaItem.Builder().setMediaId(choices[2].mediaId!!).build())
                val player=session.player
                await { player.mediaItemCount==2 && controller.mediaItemCount==2 }
                assertEquals("a",player.currentMediaItem?.mediaId)
                assertEquals("b",player.getMediaItemAt(0).mediaId)
                controller.seekToPreviousMediaItem()
                await { player.currentMediaItem?.mediaId=="b" }
                controller.seekToNextMediaItem()
                await { player.currentMediaItem?.mediaId=="a" }
                assertFalse(player.playWhenReady)
            } finally { controller.release() }
        } finally { browser.disconnect();service.destroy() }
    }

    @Test fun pickingInAnotherPlaylistOverridesTheOldQueueEvenForTheSameSong(){
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val service=Robolectric.buildService(MusicService::class.java).create()
        try {
            val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "com.google.android.projection.gearhead",123,53123,0,0,true,Bundle.EMPTY,true)
            val session=service.get().onGetSession(client)
            val catalog=MediaCatalog(app,app.scope)
            val cloud="g:listener@example.invalid:track/2"
            runBlocking(Dispatchers.IO) {
                app.dao.save(song("a","Azul"))
                app.dao.save(song("c","Céu"))
                app.dao.save(song(cloud,"Brisa").copy(remote="track/2"))
                app.dao.save(song("removed").copy(hidden=true))
                app.dao.save(Mix("Forró / São João",listOf("c","removed",cloud,"missing","a")))
                app.dao.save(Checkpoint(ids=listOf("a",cloud),current=1,position=45678,shuffle=false,repeat=0))
            }
            fun open(id:String)=catalog.onGetChildren(session,client,id,0,Int.MAX_VALUE,null).get(10,TimeUnit.SECONDS).value!!
            fun choose(item:MediaItem)=catalog.onSetMediaItems(session,client,
                listOf(MediaItem.Builder().setMediaId(item.mediaId).build()),C.INDEX_UNSET,C.TIME_UNSET).get(10,TimeUnit.SECONDS)
            val mix=open("LISTS").first { it.mediaMetadata.title=="Forró / São João" }
            val choices=open(mix.mediaId)
            assertEquals(listOf("Tocar tudo","Céu","Brisa","Azul"),choices.map { it.mediaMetadata.title.toString() })
            assertFalse(choices[2].mediaId.contains("@"))
            val selected=choose(choices[2])
            assertEquals(listOf("c",cloud,"a"),selected.mediaItems.map { it.mediaId })
            assertEquals(1,selected.startIndex)
            assertEquals(0L,selected.startPositionMs)
            assertEquals(0,choose(choices.first()).startIndex)
            assertEquals(1,catalog.onAddMediaItems(session,client,listOf(choices[2])).get().size)
            val resume=choose(open("HOME").first())
            assertEquals(listOf("a",cloud),resume.mediaItems.map { it.mediaId })
            assertEquals(45678L,resume.startPositionMs)
            val search=catalog.onGetSearchResult(session,client,"brisa",0,10,null).get().value!!.single()
            assertEquals(listOf(cloud),choose(search).mediaItems.map { it.mediaId })
            val request=MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setSearchQuery("playlist forro / sao joao").build()).build()
            val voice=catalog.onSetMediaItems(session,client,listOf(request),C.INDEX_UNSET,C.TIME_UNSET).get()
            assertEquals(listOf("c",cloud,"a"),voice.mediaItems.map { it.mediaId })
            val hints=LibraryParams.Builder().setExtras(Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT,2)
            }).build()
            val root=catalog.onGetLibraryRoot(session,client,hints).get().value!!
            assertEquals(listOf("HOME","LISTS"),open(root.mediaId).map { it.mediaId })
        } finally { service.destroy() }
    }

    @Test fun allTracksRemainReachableAndTheQueueCrossesSectionBoundaries()=runBlocking(Dispatchers.IO) {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val songs=List(5000){song(it.toString().padStart(4,'0'))}
        val catalog=CarLibrary(app,songs)
        val sections=catalog.children("SONGS").drop(1)
        assertTrue(sections.size in 2..80)
        val firstBlock=catalog.children(sections.first().mediaId)
        val last=catalog.children(sections.last().mediaId).last()
        assertEquals("4999",last.mediaMetadata.title)
        val selection=catalog.select(firstBlock.last(),true)
        assertEquals(5000,selection.songs.size)
        assertEquals(firstBlock.size-1,selection.index)
        assertEquals("4999",catalog.select(last,true).songs.last().id)
    }

    @Test fun libraryGroupsKeepTheirOwnQueuesAndRespectEdits()=runBlocking(Dispatchers.IO) {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val songs=listOf(song("c","Céu").copy(favorite=true,played=100),
            song("b","Brisa").copy(folder="Festa / Verão",local="",remote="drive"),
            song("a","Azul").copy(folder="Festa / Verão",artist="Ana",album="Rios",played=200))
        val library=CarLibrary(app,songs)
        fun ids(s:Selection)=s.songs.map { it.id }
        suspend fun select(parent:String,title:String)=library.select(
            library.children(parent).first { it.mediaMetadata.title==title },true)
        suspend fun group(parent:String,name:String)=library.children(parent).first { it.mediaMetadata.title==name }.mediaId
        assertEquals(listOf("a","b"),ids(select(group("FOLDERS","Festa / Verão"),"Brisa")))
        assertEquals(listOf("b","c"),ids(select(group("artists","Nilo"),"Céu")))
        assertEquals(listOf("a"),ids(select(group("albums","Rios"),"Azul")))
        assertEquals(listOf("c"),ids(select("FAVORITES","Céu")))
        assertEquals(listOf("a","c"),ids(select("OFFLINE","Tocar tudo")))
        assertEquals(listOf("a","c"),ids(select("RECENT","Tocar tudo")))
        for(track in songs) app.dao.save(track)
        app.dao.record(listOf(Listening("c",java.time.LocalDate.now().toEpochDay(),12,60000)))
        assertEquals(listOf("c"),ids(select("annual","Céu")))
        app.dao.save(Mix("Estrada",listOf("c","b","a")))
        val parent=group("LISTS","Estrada")
        val pick=library.children(parent).first { it.mediaMetadata.title=="Brisa" }
        app.dao.save(Mix("Estrada",listOf("b","a")))
        assertEquals(0,library.select(pick,true).index)
        app.dao.deleteMix("Estrada")
        assertTrue(library.select(pick,true).songs.isEmpty())
    }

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
            assertEquals(track.title,offline.value!!.single().mediaMetadata.title)
            for(query in listOf("orbita","Nilo","viagem")){
                val matches=callbacks.onGetSearchResult(session,client,query,0,10,null).get(10,TimeUnit.SECONDS)
                assertEquals(track.title,matches.value!!.single().mediaMetadata.title)
            }
            assertFalse(session.player.playWhenReady)
        } finally { service.destroy() }
    }
}
