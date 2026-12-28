@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.content.ComponentName
import android.content.Intent
import android.media.browse.MediaBrowser
import android.os.Bundle
import android.os.Looper
import android.service.media.MediaBrowserService
import androidx.room.withTransaction
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaBrowser as SessionBrowser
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class MediaCatalogTest {
    private fun song(id:String,title:String=id)=Song(id,"phone",title,"Nilo","Viagem","Faixas",
        "a.mp3","audio/mpeg",local="content://test/song")

    @Test fun switchingCarTabsReusesTheLoadedLibrary() {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val reads=AtomicInteger()
        val otherReads=AtomicInteger()
        val dao=object:LibraryDao by app.dao {
            override suspend fun visibleRows():List<Song> {
                reads.incrementAndGet()
                return app.dao.visibleRows()
            }
            override fun lists()=app.dao.lists().also { otherReads.incrementAndGet() }
            override fun annualTimes(first:Long,last:Long)=app.dao.annualTimes(first,last).also { otherReads.incrementAndGet() }
            override suspend fun checkpoint()=app.dao.checkpoint().also { otherReads.incrementAndGet() }
        }
        runBlocking(Dispatchers.IO) {
            app.db.withTransaction {
                repeat(266) { i ->
                    dao.save(song("track-$i","Faixa $i").copy(
                        local=if(i<147) "content://test/$i" else "",
                        remote="audio-$i", played=i.toLong(),count=i%8))
                }
                dao.save(Mix("Estrada",listOf("track-1","track-17")))
            }
        }
        val service=Robolectric.buildService(MusicService::class.java).create()
        val catalog=MediaCatalog(app,app.scope,dao)
        try {
            val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "com.google.android.projection.gearhead",123,53123,0,0,true,Bundle.EMPTY,true)
            val session=service.get().onGetSession(client)
            val tabs=listOf("LIBRARY","OFFLINE","LISTS","HOME")
            fun open(id:String,warm:Boolean=false,page:Int=0,size:Int=Int.MAX_VALUE):List<String> {
                val result=catalog.onGetChildren(session,client,id,page,size,null)
                if(warm) assertTrue("Expected an immediate response for $id",result.isDone)
                return result.get(10,TimeUnit.SECONDS).value!!.map { it.mediaId }
            }
            val expected=tabs.associateWith { open(it) }
            assertTrue(expected.values.all { it.isNotEmpty() })
            reads.set(0)
            otherReads.set(0)
            repeat(4) {
                for(tab in tabs) assertEquals(expected[tab],open(tab,warm=true))
            }
            assertEquals(expected.getValue("OFFLINE").drop(2),open("OFFLINE",true,1,2))
            assertTrue(open("LISTS",true,Int.MAX_VALUE,Int.MAX_VALUE).isEmpty())
            assertEquals("Full catalog scans on repeated tab switches",0,reads.get())
            assertEquals("Redundant playlist and queue reads",0,otherReads.get())
            catalog.refresh(session,CarChange.PLAYLISTS)
            for(tab in tabs-"LISTS") assertEquals(expected[tab],open(tab,warm=true))
            assertEquals(0,otherReads.get())
            assertEquals(expected["LISTS"],open("LISTS"))
            assertTrue(otherReads.get()>0)
        } finally { catalog.release(); service.destroy() }
    }

    @Test fun choosingAPlaylistDoesNotRebuildTheAnnualRanking()=runBlocking(Dispatchers.IO) {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        val annualReads=AtomicInteger()
        val dao=object:LibraryDao by app.dao {
            override fun annualTimes(first:Long,last:Long)=app.dao.annualTimes(first,last).also { annualReads.incrementAndGet() }
        }
        val rows=listOf(song("a","Azul"),song("b","Brisa"))
        dao.save(Mix("Estrada",listOf("a","b")))
        val library=CarLibrary(app,LibraryIndex(rows),dao)
        val playlist=library.children("LISTS").first { it.mediaMetadata.title=="Estrada" }
        annualReads.set(0)
        val second=library.children(playlist.mediaId).last()
        dao.save(Mix("Estrada",listOf("b","a")))
        val chosen=library.select(second,true)
        assertEquals("b",chosen.songs.first().id)
        assertEquals(0,chosen.index)
        assertEquals(2,library.children("new").count { it.mediaId.startsWith("pick/") })
        assertEquals(0,annualReads.get())
        library.children("annual")
        assertEquals(1,annualReads.get())
    }

    @Test fun serviceRestoresTheQueueOnColdStartWithoutStartingPlayback() {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        runBlocking(Dispatchers.IO) {
            app.dao.save(song("a","Azul"))
            app.dao.save(song("b","Brisa"))
            app.dao.save(Checkpoint(ids=listOf("b","a"),current=1,position=34567,shuffle=false,repeat=0))
        }
        val service=Robolectric.buildService(MusicService::class.java).create()
        try {
            val client=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName,123,android.os.Process.myUid(),1,1,true,Bundle.EMPTY,true)
            val player=service.get().onGetSession(client).player
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6)
            while(player.mediaItemCount!=2 && System.nanoTime()<deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertEquals(2,player.mediaItemCount)
            assertEquals("b",player.getMediaItemAt(0).mediaId)
            assertEquals("a",player.currentMediaItem?.mediaId)
            assertEquals(34567L,player.currentPosition)
            assertFalse(player.playWhenReady)
        } finally { service.destroy() }
    }

    @Test fun subscribedTabsSeeEditsWithoutReloadingTheStaticMenu() {
        val app=ApplicationProvider.getApplicationContext<Ouvira>()
        runBlocking(Dispatchers.IO) {
            app.dao.save(song("first","Primeira"))
            app.dao.save(Mix("Viagem",listOf("first")))
        }
        val service=Robolectric.buildService(MusicService::class.java).create()
        val controller=MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            app.packageName,123,android.os.Process.myUid(),1,1,true,Bundle.EMPTY,true)
        val session=service.get().onGetSession(controller)
        val updates=mutableMapOf<String,Int>()
        var started=0
        var finished=0
        val pages=mutableMapOf<String,List<String>>()
        val main=shadowOf(Looper.getMainLooper())
        fun await(description:String,done:()->Boolean) {
            val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(6)
            while(!done() && System.nanoTime()<end) {
                main.idleFor(20,TimeUnit.MILLISECONDS)
                Thread.yield()
            }
            assertTrue("$description, updates=$updates, pages=$pages",done())
        }
        val connection=SessionBrowser.Builder(app,session.token).setListener(object:SessionBrowser.Listener {
            override fun onChildrenChanged(browser:SessionBrowser,parentId:String,itemCount:Int,params:LibraryParams?) {
                started++
                val response=browser.getChildren(parentId,0,100,null)
                response.addListener({
                    finished++
                    updates[parentId]=(updates[parentId] ?: 0)+1
                    pages[parentId]=response.get().value!!.map { it.mediaMetadata.title.toString() }
                },app.mainExecutor)
            }
        }).buildAsync()
        try {
            await("Connected") { connection.isDone && app.library.value.songs.size==1 }
            // Room publishes on a worker. Drain the service's initial index callback
            // on the main looper before subscribing to *subsequent* edits.
            main.idle()
            val browser=connection.get()
            for(parent in listOf("LIBRARY","OFFLINE","LISTS")) browser.subscribe(parent,null)
            await("Initial car pages") { pages.size==3 }
            // Finish the initial 300 ms notification window before measuring the delta.
            main.idleFor(350,TimeUnit.MILLISECONDS)
            main.idle()
            await("Initial browser responses") { finished == started }
            assertTrue("Viagem" in pages.getValue("LISTS"))
            val previous=updates.getValue("OFFLINE")
            runBlocking(Dispatchers.IO) { app.dao.save(Mix("Nova",listOf("first"))) }
            await("New playlist on the connected browser") { "Nova" in pages.getValue("LISTS") }
            assertEquals(previous,updates.getValue("OFFLINE"))
            runBlocking(Dispatchers.IO) {
                app.db.withTransaction {
                    repeat(8) { app.dao.save(song("new-$it","Nova $it")) }
                }
            }
            await("Offline library after sync") { "Nova 7" in pages.getValue("OFFLINE") }
            assertEquals(previous+1,updates.getValue("OFFLINE"))
            assertEquals(1,updates.getValue("LIBRARY"))
        } finally { SessionBrowser.releaseFuture(connection); service.destroy() }
    }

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
            assertEquals("car_tile_songs",songs.description.iconUri?.lastPathSegment)
            assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                songs.description.extras!!.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM))
            assertEquals("Primeira",open(songs.mediaId!!)[1].description.title)
            // The platform MediaBrowser does not relay subscriptions to Media3.
            // Its next request must still see edits made since the page was cached.
            runBlocking(Dispatchers.IO) { app.dao.save(song("b","Segunda editada")) }
            await { app.library.value.byId["b"]?.title=="Segunda editada" }
            assertEquals("Segunda editada",open(songs.mediaId!!).last().description.title)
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
        val songs=List(5000){song(it.toString().padStart(4,'0'))}.toMutableList()
        songs[0]=songs[0].copy(art=java.io.File(app.covers,"first.jpg").absolutePath)
        val catalog=CarLibrary(app,songs)
        val sections=catalog.children("SONGS").drop(1)
        assertTrue(sections.size in 2..80)
        assertEquals(songs[0].coverUri(app),sections.first().mediaMetadata.artworkUri)
        assertEquals("car_tile_songs",sections[1].mediaMetadata.artworkUri?.lastPathSegment)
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
