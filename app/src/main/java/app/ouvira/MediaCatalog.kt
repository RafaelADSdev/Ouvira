@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.session.*
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.guava.future
import java.io.File

fun Ouvira.online():Boolean {
    val m=getSystemService(ConnectivityManager::class.java)
    return m.getNetworkCapabilities(m.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true
}

// The "art" path in res/xml/paths.xml contains flat, app-generated JPEG names.
// A stale entry or an unrelated path must not take down a whole browser page.
private fun Ouvira.coverRoot()=Uri.parse("content://$packageName.covers/art")

internal fun Song.coverUri(app:Ouvira):Uri? {
    if(art.isBlank()) return null
    val file=File(art)
    if(file.parentFile!=File(app.filesDir,"covers") || !file.name.endsWith(".jpg")) return null
    return app.coverRoot().buildUpon().appendPath(file.name).build()
}

internal fun Song.metadata(app:Ouvira)=MediaMetadata.Builder().setTitle(title).setArtist(artist)
    .setAlbumTitle(album).setArtworkUri(coverUri(app)).setIsBrowsable(false).setIsPlayable(true)
    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

fun Song.item(app:Ouvira):MediaItem = MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata(app).build())
    .setUri(Uri.Builder().scheme("ouvira").authority("track").appendPath(id).build()).build()

class MediaCatalog(private val app:Ouvira, private val owner:CoroutineScope):MediaLibrarySession.Callback {
    private val dao=app.dao
    private val parents=mutableSetOf<String>()
    private val artRoot=app.coverRoot()
    private var artReader:String?=null

    override fun onConnect(session:MediaSession,controller:ControllerInfo):MediaSession.ConnectionResult {
        val auto=session.isAutoCompanionController(controller) && (controller.isPackageNameVerified ||
            (controller.uid>=0 && app.packageManager.getPackagesForUid(controller.uid)?.contains(controller.packageName)==true))
        if(!auto && controller.uid!=android.os.Process.myUid() && !controller.isTrusted)
            return MediaSession.ConnectionResult.reject()
        if(auto && artReader==null) {
            // Only the covers tree, never audio, exported replay images or Drive credentials.
            try {
                app.grantUriPermission(controller.packageName,artRoot,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                artReader=controller.packageName
            } catch(_:SecurityException) {
                android.util.Log.w("Ouvira","Capas indisponíveis no Android Auto")
            }
        }
        return super.onConnect(session,controller)
    }

    fun release() {
        artReader?.let { app.revokeUriPermission(it,artRoot,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun <T> async(action:suspend ()->T)=owner.future(Dispatchers.IO){ action() }
    private suspend fun catalog()=CarLibrary(app,dao.catalog())
    private fun page(rows:List<MediaItem>,page:Int,size:Int,params:LibraryParams?):LibraryResult<ImmutableList<MediaItem>> =
        LibraryResult.ofItemList(rows.drop((page.toLong()*size).coerceIn(0,rows.size.toLong()).toInt()).take(size),params)

    override fun onGetLibraryRoot(session:MediaLibrarySession,browser:ControllerInfo,params:LibraryParams?):ListenableFuture<LibraryResult<MediaItem>> {
        // The platform browser waits synchronously here. Defer all Room/DataStore reads to getChildren.
        val hints=params?.extras ?: browser.connectionHints
        val max=hints.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT,4).coerceIn(1,4)
        val id=if(max==4) "root" else "root/$max"
        val styles=LibraryParams.Builder().setExtras(carStyles()).build()
        return Futures.immediateFuture(LibraryResult.ofItem(carRoot(id),styles))
    }

    override fun onSubscribe(session:MediaLibrarySession,browser:ControllerInfo,parentId:String,params:LibraryParams?) =
        super.onSubscribe(session,browser,parentId,params).also { parents.add(parentId) }

    fun refresh(session:MediaLibrarySession) {
        parents.removeAll { session.getSubscribedControllers(it).isEmpty() }
        for(parent in parents) session.notifyChildrenChanged(parent,Int.MAX_VALUE,null)
    }

    override fun onGetChildren(session:MediaLibrarySession,browser:ControllerInfo,parentId:String,page:Int,pageSize:Int,params:LibraryParams?)=async {
        val items=if(parentId.substringBefore('/')=="root") {
            val max=parentId.substringAfter('/').toIntOrNull()?.coerceIn(1,4) ?: 4
            app.readOptions().car.take(max).map { app.carTab(it) }
        } else catalog().children(parentId)
        page(items,page,pageSize,params)
    }

    override fun onGetItem(session:MediaLibrarySession,browser:ControllerInfo,mediaId:String)=async {
        val item=when {
            mediaId.substringBefore('/')=="root" -> carRoot(mediaId)
            else -> Shortcut.entries.find { it.name==mediaId }?.let { app.carTab(it) } ?: catalog().item(mediaId)
        }
        if(item!=null) LibraryResult.ofItem(item,null) else LibraryResult.ofError<MediaItem>(SessionError.ERROR_BAD_VALUE)
    }

    override fun onSearch(session:MediaLibrarySession,browser:ControllerInfo,query:String,params:LibraryParams?)=async {
        val count=catalog().search(query).size
        withContext(Dispatchers.Main){session.notifySearchResultChanged(browser,query,count,params)}
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(session:MediaLibrarySession,browser:ControllerInfo,query:String,page:Int,pageSize:Int,params:LibraryParams?)=
        async { page(catalog().search(query),page,pageSize,params) }

    override fun onAddMediaItems(mediaSession:MediaSession,controller:ControllerInfo,mediaItems:List<MediaItem>)=async {
        val library=catalog()
        mediaItems.flatMap { library.select(it,expand=false).songs }.map { it.item(app) }
    }

    override fun onSetMediaItems(mediaSession:MediaSession,controller:ControllerInfo,mediaItems:List<MediaItem>,startIndex:Int,startPositionMs:Long)=async {
        val library=catalog()
        val single=mediaItems.singleOrNull()
        val selection=if(single!=null) library.select(single,expand=true)
            else Selection(mediaItems.flatMap { library.select(it,expand=false).songs },startIndex)
        val songs=selection.songs
        val index=selection.index.coerceIn(0,maxOf(0,songs.lastIndex))
        val selected=songs.getOrNull(index)
        if(selected==null || (!selected.offline && !app.online())) {
            app.notices.emit("Faixa indisponível. Confira a conexão.")
            throw IllegalStateException("Música indisponível")
        }
        // System resumption can also request the original ID. A deliberate choice
        // inside a different playlist must never be replaced by the last queue.
        if(single?.mediaId==selected.id && controller.packageName!=app.packageName) {
            val saved=dao.checkpoint()
            if(saved!=null && saved.ids.getOrNull(saved.current)==selected.id) return@async restoreQueue(app,saved)
        }
        val pos=if(selection.position>0) selection.position else startPositionMs.coerceAtLeast(0)
        MediaItemsWithStartPosition(songs.map {it.item(app)},index,pos)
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
