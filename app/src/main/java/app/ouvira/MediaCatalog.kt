@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.media3.common.*
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.future
import java.io.File

fun Ouvira.online():Boolean {
    val m=getSystemService(ConnectivityManager::class.java)
    return m.getNetworkCapabilities(m.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true
}
fun Song.item(app:Ouvira):MediaItem {
    val meta=MediaMetadata.Builder().setTitle(title).setArtist(artist).setAlbumTitle(album)
        .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
    if(art.isNotBlank()) {
        val image=FileProvider.getUriForFile(app,"app.ouvira.covers",File(art))
        meta.setArtworkUri(image)
    }
    return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta.build())
        .setUri(Uri.Builder().scheme("ouvira").authority("track").appendPath(id).build()).build()
}
private fun dir(id:String,title:String)=MediaItem.Builder().setMediaId(id)
    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setIsBrowsable(true).setIsPlayable(false)
        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()

class MediaCatalog(private val app:Ouvira, private val owner:CoroutineScope):MediaLibrarySession.Callback {
    private val dao=app.dao
    private fun <T> async(action:suspend ()->T)=owner.future(Dispatchers.IO){ action() }
    private suspend fun browse(id:String):List<MediaItem>{
        if(id=="root") return app.readOptions().car.take(4).map { dir(it.name,it.label) }
        if(id=="HOME") return listOf(dir("resume","Continuar"),dir("FAVORITES","Favoritas"),dir("RECENT","Recentes"))
        if(id=="LIBRARY") return listOf(dir("FOLDERS","Pastas"),dir("artists","Artistas"),dir("albums","Álbuns"),dir("all","Músicas"))
        if(id=="LISTS") return listOf(dir("top","Mais ouvidas"),dir("new","Adicionadas recentemente"))+
            dao.lists().first().map { dir("list/"+it.name,it.name) }
        val rows=dao.catalog().sortedBy { it.title.lowercase() }
        val byId=rows.associateBy { it.id }
        fun groups(prefix:String,get:(Song)->String)=rows.map(get).distinct().sorted().map { dir("$prefix/$it",it) }
        val name=id.substringAfter('/')
        val songs=when(id.substringBefore('/')){
            "FOLDERS" -> return groups("folder"){it.folder}
            "artists" -> return groups("artist"){it.artist}
            "albums" -> return groups("album"){it.album}
            "folder" -> rows.filter { it.folder==name }
            "artist" -> rows.filter { it.artist==name }
            "album" -> rows.filter { it.album==name }
            "FAVORITES" -> rows.filter {it.favorite}
            "RECENT" -> rows.filter {it.played>0}.sortedByDescending {it.played}.take(60)
            "OFFLINE" -> rows.filter {it.offline}
            "list" -> dao.mix(name)?.ids.orEmpty().mapNotNull { byId[it] }
            "top" -> rows.filter {it.count>0}.sortedByDescending {it.count}.take(60)
            "new" -> rows.sortedByDescending { it.added }.take(60)
            "resume" -> dao.checkpoint()?.let { q-> q.ids.drop(q.current).mapNotNull { byId[it] } }.orEmpty()
            "all" -> rows
            else -> emptyList()
        }
        return songs.map { it.item(app) }
    }
    private fun page(rows:List<MediaItem>,page:Int,size:Int,params:LibraryParams?):LibraryResult<ImmutableList<MediaItem>> =
        LibraryResult.ofItemList(rows.drop((page.toLong()*size).coerceIn(0,rows.size.toLong()).toInt()).take(size),params)

    override fun onGetLibraryRoot(session:MediaLibrarySession,browser:ControllerInfo,params:LibraryParams?)=
        async { LibraryResult.ofItem(dir("root","Ouvira"),params) }
    override fun onGetChildren(session:MediaLibrarySession,browser:ControllerInfo,parentId:String,page:Int,pageSize:Int,params:LibraryParams?)=
        async { page(browse(parentId),page,pageSize,params) }
    override fun onGetItem(session:MediaLibrarySession,browser:ControllerInfo,mediaId:String)=async {
        val song=dao.find(mediaId)
        LibraryResult.ofItem(song?.item(app) ?: dir(mediaId,mediaId.substringAfter('/')),null)
    }
    private suspend fun search(query:String):List<MediaItem>{
        val q=query.folded()
        return dao.catalog().filter { it.searchText.contains(q) }.sortedBy { if(it.title.folded()==q) 0 else 1 }.map {it.item(app)}
    }
    override fun onSearch(session:MediaLibrarySession,browser:ControllerInfo,query:String,params:LibraryParams?)=async {
        val count=search(query).size
        withContext(Dispatchers.Main){session.notifySearchResultChanged(browser,query,count,params)}
        LibraryResult.ofVoid()
    }
    override fun onGetSearchResult(session:MediaLibrarySession,browser:ControllerInfo,query:String,page:Int,pageSize:Int,params:LibraryParams?)=
        async { page(search(query),page,pageSize,params) }

    private suspend fun resolve(items:List<MediaItem>):List<MediaItem> {
        val rows=dao.catalog().associateBy {it.id}
        return items.flatMap { req->
            val query=req.requestMetadata.searchQuery
            if(query!=null) search(query) else listOfNotNull(rows[req.mediaId]?.item(app))
        }
    }
    override fun onAddMediaItems(mediaSession:MediaSession,controller:ControllerInfo,mediaItems:List<MediaItem>)=
        async { resolve(mediaItems) }
    override fun onSetMediaItems(mediaSession:MediaSession,controller:ControllerInfo,mediaItems:List<MediaItem>,startIndex:Int,startPositionMs:Long)=async {
        var list=resolve(mediaItems)
        var index=startIndex.coerceIn(0,maxOf(0,list.lastIndex))
        var pos=startPositionMs.coerceAtLeast(0)
        if(mediaItems.size==1 && list.size==1 && controller.packageName!=app.packageName) {
            val current=list.first().mediaId
            val q=dao.checkpoint()
            if(q!=null && q.ids.getOrNull(q.current)==current){
                val restored=restoreQueue(app,q)
                list=restored.mediaItems
                index=restored.startIndex
                pos=restored.startPositionMs
            }
        }
        if(list.isEmpty() || (!app.online() && dao.find(list[index].mediaId)?.offline!=true)) {
            app.notices.emit("Faixa indisponível. Confira a conexão.")
            throw IllegalStateException("Música indisponível")
        }
        MediaItemsWithStartPosition(list,index,pos)
    }
    override fun onPlaybackResumption(mediaSession:MediaSession,controller:ControllerInfo,isForPlayback:Boolean)=async {
        restoreQueue(app,dao.checkpoint() ?: throw IllegalStateException("Fila vazia"))
    }
}
suspend fun restoreQueue(app:Ouvira,q:Checkpoint):MediaItemsWithStartPosition {
    val byId=app.dao.catalog().associateBy {it.id}
    val songs=q.ids.mapNotNull { byId[it] }
    val idx=songs.indexOfFirst { it.id==q.ids.getOrNull(q.current) }
    return MediaItemsWithStartPosition(songs.map {it.item(app)},idx.coerceAtLeast(0),if(idx>=0) q.position else 0)
}
