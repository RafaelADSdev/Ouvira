@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants.*
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

private const val GRID = EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
private const val CATEGORY = EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM
private const val LIST = EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
// Legacy browsers request all children in one Binder transaction. Keep even the
// last track reachable without requiring support for client-side pagination.
private const val BLOCK = 80

internal fun carStyles() = Bundle().apply {
    putInt(EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, GRID)
    putInt(EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, LIST)
}

private fun Ouvira.icon(id:Int):Uri = Uri.Builder().scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
    .authority(packageName).appendPath(resources.getResourceTypeName(id))
    .appendPath(resources.getResourceEntryName(id)).build()

private fun Shortcut.tabIcon() = when(this) {
    Shortcut.HOME -> R.drawable.car_home
    Shortcut.LISTS -> R.drawable.car_playlists
    Shortcut.LIBRARY -> R.drawable.car_library
    Shortcut.OFFLINE -> R.drawable.car_offline
    Shortcut.FOLDERS -> R.drawable.car_folders
    Shortcut.FAVORITES -> R.drawable.car_heart
    Shortcut.RECENT -> R.drawable.car_recent
    Shortcut.SONGS -> R.drawable.car_songs
}

private fun entry(id:String,title:String,art:Uri?,subtitle:String?=null,group:String?=null,
                  style:Int=CATEGORY,playable:Boolean=false,type:Int=MediaMetadata.MEDIA_TYPE_FOLDER_MIXED):MediaItem {
    val extras=Bundle().apply {
        putInt(EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM,style)
        if(group!=null) putString(EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE,group)
    }
    val meta=MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtworkUri(art)
        .setIsBrowsable(!playable).setIsPlayable(playable).setMediaType(type).setExtras(extras)
    if(subtitle!=null) meta.setDisplayTitle(title)
    return MediaItem.Builder().setMediaId(id).setMediaMetadata(meta.build()).build()
}

internal fun carRoot(id:String) = entry(id,"Ouvira",null)
internal fun Ouvira.carTab(tab:Shortcut) = entry(tab.name,tab.label,icon(tab.tabIcon()))

// Root tabs must be tintable. Inside a page, use local artwork with its
// own inset: some head units draw a category icon at the full cover size.
private fun Ouvira.tile(id:String,label:String,art:Int,group:String?=null,
                        type:Int=MediaMetadata.MEDIA_TYPE_FOLDER_MIXED) =
    entry(id,label,icon(art),group=group,style=GRID,type=type)

private fun Ouvira.tile(tab:Shortcut,art:Int,group:String?=null) =
    tile(tab.name,tab.label,art,group)

internal data class Selection(val songs:List<Song>,val index:Int=0,val position:Long=0)

internal fun Ouvira.carMenu() = listOf(
    tile(Shortcut.SONGS,R.drawable.car_tile_songs),
    tile(Shortcut.FAVORITES,R.drawable.car_tile_heart),
    tile("artists","Artistas",R.drawable.car_tile_artists,type=MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS),
    tile("albums","Álbuns",R.drawable.car_tile_albums,type=MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS),
    tile(Shortcut.FOLDERS,R.drawable.car_tile_folders),
    tile(Shortcut.RECENT,R.drawable.car_tile_recent),
    tile(Shortcut.LISTS,R.drawable.car_tile_playlists),
    tile(Shortcut.OFFLINE,R.drawable.car_tile_offline)
)

/** One view per immutable library snapshot. Browsing IDs omit document
 * locations and the user's Drive account. The player still uses the original IDs. */
internal class CarLibrary(private val app:Ouvira,val index:LibraryIndex,private val dao:LibraryDao=app.dao) {
    constructor(app:Ouvira,rows:List<Song>):this(app,LibraryIndex(rows))
    private val rows=index.songs
    private val byId=index.byId
    private val ordered by lazy { rows.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER,Song::title)) }
    private val recent by lazy { ordered.filter { it.played>0 }.sortedByDescending { it.played } }
    private val newest by lazy { ordered.sortedByDescending { it.added }.take(100) }
    private fun songs(ids:List<String>)=index.playlistIds(ids).mapNotNull(byId::get)
    private val shown=ConcurrentHashMap<String,Song>()
    private fun picked(key:String)=shown[key] ?: byId.entries.find { shortId(it.key)==key }?.value
    private fun count(n:Int)=if(n==1) "1 música" else "$n músicas"

    private data class Collection(val id:String,val title:String,val tracks:List<Song>,val icon:Int,
                                  val type:Int,val group:String?=null)
    private fun Collection.card():MediaItem {
        val cover=tracks.firstOrNull { it.art.isNotBlank() }?.coverUri(app)
        return entry(id,title,cover ?: app.icon(icon),count(tracks.size),group,GRID,type=type)
    }

    private fun playlist(id:String,title:String,tracks:List<Song>,group:String="Feitas para você") =
        Collection(id,title,tracks,R.drawable.car_tile_playlists,MediaMetadata.MEDIA_TYPE_PLAYLIST,group)

    private fun Mix.cardId()="list/${shortId(name)}"
    private fun Mix.asPlaylist()=playlist(cardId(),name,songs(ids),"Suas playlists")
    private val mostPlayed by lazy {
        playlist("top","Mais ouvidas",ordered.filter { it.count>0 }.sortedByDescending { it.count }.take(100))
    }
    private val added by lazy { playlist("new","Adicionadas recentemente",newest) }

    private suspend fun annualPlaylist():Collection {
        val first=LocalDate.now().withDayOfYear(1)
        val annual=dao.annualTimes(first.toEpochDay(),first.plusYears(1).toEpochDay()-1).first()
        return playlist("annual","Top 100 do ano",songs(index.annualTop(annual)))
    }

    private suspend fun playlists()=dao.lists().first().map { it.asPlaylist() } +
        listOf(mostPlayed,annualPlaylist(),added)

    private fun groups(parent:String):List<Collection> {
        val (field,icon,type)=when(parent) {
            "artists" -> Triple(Song::artist,R.drawable.car_tile_artists,MediaMetadata.MEDIA_TYPE_ARTIST)
            "albums" -> Triple(Song::album,R.drawable.car_tile_albums,MediaMetadata.MEDIA_TYPE_ALBUM)
            else -> Triple(Song::folder,R.drawable.car_tile_folders,MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
        }
        return ordered.groupBy(field).entries.sortedBy { it.key.lowercase() }.map { (name,tracks) ->
            Collection("$parent/${shortId(name)}",name,tracks,icon,type)
        }
    }

    private suspend fun collection(id:String):Collection? = when {
        // A tap must see the latest order without rebuilding unrelated playlists.
        id.startsWith("list/") -> dao.lists().first().find { it.cardId()==id }?.asPlaylist()
        id=="top" -> mostPlayed
        id=="new" -> added
        id=="annual" -> annualPlaylist()
        id.startsWith("artists/") || id.startsWith("albums/") || id.startsWith("FOLDERS/") ->
            groups(id.substringBefore('/')).find { it.id==id }
        else -> null
    }

    private suspend fun tracks(parent:String):List<Song> = when(parent) {
        "SONGS","all" -> ordered
        "OFFLINE" -> ordered.filter { it.offline }
        "FAVORITES" -> ordered.filter { it.favorite }
        "RECENT" -> recent
        "queue" -> dao.checkpoint()?.let { index.resume(it).songs }.orEmpty()
        else -> collection(parent)?.tracks.orEmpty()
    }

    private fun track(song:Song,parent:String,group:String?=null):MediaItem {
        val extras=Bundle().apply {
            if(group!=null) {
                putString(EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE,group)
                putInt(EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM,GRID)
            }
        }
        val meta=song.metadata(app).setExtras(extras)
        if(song.art.isBlank()) meta.setArtworkUri(app.icon(R.drawable.car_tile_songs))
        val key=shortId(song.id)
        shown[key]=song
        return MediaItem.Builder().setMediaId("pick/$key/$parent").setMediaMetadata(meta.build()).build()
    }

    private suspend fun home() = buildList {
        val saved=dao.checkpoint()
        val current=saved?.ids?.getOrNull(saved.current)?.let(byId::get)
        if(current!=null) add(track(current,"resume","Continuar ouvindo"))
        add(app.tile(Shortcut.SONGS,R.drawable.car_tile_songs,"Acesso rápido"))
        add(app.tile(Shortcut.LISTS,R.drawable.car_tile_playlists,"Acesso rápido"))
        add(app.tile(Shortcut.FAVORITES,R.drawable.car_tile_heart,"Acesso rápido"))
        if(current!=null) add(app.tile("queue","Fila",R.drawable.car_tile_queue,"Acesso rápido"))
        else add(app.tile(Shortcut.OFFLINE,R.drawable.car_tile_offline,"Acesso rápido"))
        val played=recent.filterNot { it.id==current?.id }.take(6)
        if(played.isNotEmpty()) played.forEach { add(track(it,"RECENT","Ouvidas recentemente")) }
        else newest.filterNot { it.id==current?.id }.take(6).forEach { add(track(it,"new","Adicionadas recentemente")) }
    }

    private val menu by lazy { app.carMenu() }

    private fun playAll(id:String,size:Int)=entry("play/$id","Tocar tudo",app.icon(R.drawable.car_play),
        count(size),style=LIST,playable=true,type=MediaMetadata.MEDIA_TYPE_PLAYLIST)

    private fun <T> block(id:String,items:List<T>,offset:Int?,title:(T)->String,render:(T)->MediaItem):List<MediaItem> {
        if(offset==null && items.size>BLOCK) return items.indices.step(BLOCK).map { start ->
            val last=minOf(start+BLOCK,items.size)-1
            val firstTitle=title(items[start]).take(16)
            val lastTitle=title(items[last]).take(16)
            val label=if(firstTitle==lastTitle) firstTitle else "$firstTitle – $lastTitle"
            val cover=when(val first=items[start]) {
                is Song -> first.coverUri(app)
                is Collection -> first.card().mediaMetadata.artworkUri
                else -> null
            }
            entry("section/$start/$id",label,cover ?: app.icon(R.drawable.car_tile_songs),"${start+1} – ${last+1}",style=LIST)
        }
        val start=offset ?: 0
        if(start !in items.indices) return emptyList()
        return items.subList(start,minOf(start+BLOCK,items.size)).map(render)
    }

    suspend fun children(parent:String):List<MediaItem> {
        val split=parent.startsWith("section/")
        val id=if(split) parent.substringAfter('/').substringAfter('/') else parent
        val offset=if(split) parent.substringAfter('/').substringBefore('/').toIntOrNull()?.takeIf { it>=0 }
            ?: return emptyList() else null
        return when(id) {
            "HOME" -> home()
            "LIBRARY" -> menu
            "LISTS" -> block(id,playlists(),offset,Collection::title) { it.card() }
            "FOLDERS","albums","artists" -> block(id,groups(id),offset,Collection::title) { it.card() }
            else -> {
                val songs=tracks(id)
                buildList {
                    if(!split && songs.size>1) add(playAll(id,songs.size))
                    // Distinguish repeated entries even when the playlist spans several pages.
                    val seen=mutableMapOf<String,Int>()
                    if(id.startsWith("list/")) for(i in 0 until minOf(offset ?: 0,songs.size)) {
                        val key=songs[i].id
                        seen[key]=(seen[key] ?: 0)+1
                    }
                    addAll(block(id,songs,offset,Song::title) { song->
                        val n=seen[song.id] ?: 0
                        seen[song.id]=n+1
                        track(song,if(n==0) id else "occ/$n/$id")
                    })
                }
            }
        }
    }

    suspend fun item(id:String):MediaItem? {
        return when(id.substringBefore('/')) {
            "section" -> children(id.substringAfter('/').substringAfter('/')).find { it.mediaId==id }
            "queue" -> app.tile("queue","Fila",R.drawable.car_tile_queue)
            "pick" -> {
                val key=id.substringAfter('/').substringBefore('/')
                picked(key)?.let { track(it,id.substringAfter('/').substringAfter('/')) }
            }
            "play" -> {
                val parent=id.substringAfter('/')
                tracks(parent).takeIf { it.isNotEmpty() }?.let { playAll(parent,it.size) }
            }
            else -> menu.find { it.mediaId==id } ?: collection(id)?.card() ?: byId[id]?.item(app)
        }
    }

    private fun matches(q:String)=ordered.filter { it.searchText.contains(q) }
        .sortedBy { if(it.title.folded()==q) 0 else 1 }

    suspend fun search(query:String):List<MediaItem> {
        val q=query.folded()
        if(q.isBlank()) return emptyList()
        return playlists().filter { it.title.folded().contains(q.removePrefix("playlist ")) }.map { it.card() } +
            matches(q).map { track(it,"single") }
    }

    /** A car sends one ID even when the driver picks a track from a whole playlist.
     * Re-read the parent and match by stable song key, never by a stale row number. */
    suspend fun select(request:MediaItem,expand:Boolean):Selection {
        val id=request.mediaId
        val query=request.requestMetadata.searchQuery?.folded()
        if(query!=null) {
            if(query.isEmpty()) return Selection(ordered)
            val list=playlists().find { it.title.folded()==query.removePrefix("playlist ") }
            return Selection(list?.tracks ?: matches(query))
        }
        if(id.startsWith("play/")) return Selection(tracks(id.substringAfter('/')))
        if(!id.startsWith("pick/")) return Selection(listOfNotNull(byId[id]))
        val key=id.substringAfter('/').substringBefore('/')
        val ref=id.substringAfter('/').substringAfter('/')
        val occurrence=if(ref.startsWith("occ/")) ref.substringAfter('/').substringBefore('/').toIntOrNull()
            ?.takeIf { it>0 } ?: return Selection(emptyList()) else 0
        val parent=if(occurrence>0) ref.substringAfter('/').substringAfter('/') else ref
        val selected=picked(key) ?: return Selection(emptyList())
        if(!expand || parent=="single") return Selection(listOf(selected))
        if(parent=="resume") {
            val saved=dao.checkpoint() ?: return Selection(emptyList())
            val current=saved.ids.getOrNull(saved.current)?.let(byId::get)
            if(current?.id!=selected.id) return Selection(emptyList())
            return index.resume(saved)
        }
        val queue=tracks(parent)
        var remaining=occurrence
        val position=queue.indexOfFirst { it.id==selected.id && remaining--==0 }
        return if(position<0) Selection(emptyList()) else Selection(queue,position)
    }
}
