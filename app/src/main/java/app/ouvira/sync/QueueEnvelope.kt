package app.ouvira

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

internal fun syncId()=UUID.randomUUID().toString()
internal fun String.syncUuid()=also { require(UUID.fromString(it).toString()==it) }
private const val MAX_TIME=604_800_000L
private val privateText=Regex("""(?i)(?:[\p{C}\\]|[^\s@]+@[^\s@]+|[a-z][a-z0-9+.-]*://|(?:^|\s)/[^\s]|(?:^|\s)[a-z]:/|(?:file|content|data|mailto):|bearer\s|sb_secret_|\bwww\.|\b(?:spotify|magnet|blob|urn):)""")
internal fun safeLabel(value:String,max:Int=80,blank:Boolean=false):String {
    require((blank || value.isNotBlank()) && value.length<=max && !privateText.containsMatchIn(value))
    return value
}
private fun JSONObject.exact(vararg names:String) { require(keys().asSequence().toSet()==names.toSet()) }
private fun JSONObject.text(field:String)=get(field) as String
internal fun JSONObject.number(field:String,min:Long=0,max:Long=Long.MAX_VALUE):Long {
    val n=get(field)
    require(n is Int || n is Long)
    return (n as Number).toLong().also { require(it in min..max) }
}

internal data class QueuePart(val id:String,val title:String,val artist:String,val album:String,val durationMs:Long) {
    init {
        id.syncUuid()
        safeLabel(title,200)
        safeLabel(artist,200,true)
        safeLabel(album,200,true)
        require(durationMs in 0..MAX_TIME)
    }
    fun json()=JSONObject().put("id",id).put("title",title).put("artist",artist).put("album",album).put("durationMs",durationMs)
}

internal data class QueueEnvelope(val name:String,val items:List<QueuePart>,val current:Int,
                                 val positionMs:Long,val shuffle:Boolean,val repeat:Int) {
    init {
        safeLabel(name)
        require(items.size in 1..500 && items.distinctBy { it.id }.size==items.size)
        require(current in items.indices && positionMs in 0..MAX_TIME && repeat in 0..2)
    }
    fun json()=JSONObject().put("kind","queue").put("name",name)
        .put("items",JSONArray().apply { items.forEach { put(it.json()) } })
        .put("current",current).put("positionMs",positionMs).put("shuffle",shuffle).put("repeat",repeat)

    // Only an unambiguous local recording is eligible for a restored queue.
    fun match(index:LibraryIndex):List<Song?> {
        val titles=index.songs.filterNot { it.trashed || it.hidden }.groupBy { it.title.folded() }
        return items.map { part->
            titles[part.title.folded()].orEmpty().singleOrNull { s->
                (part.artist.isBlank() || s.artist.folded()==part.artist.folded()) &&
                (part.album.isBlank() || s.album.folded()==part.album.folded()) &&
                (part.durationMs==0L || s.duration<=0 || abs(s.duration-part.durationMs)<=2000)
            }
        }
    }
    fun local(index:LibraryIndex):SavedSession {
        val songs=match(index).map { requireNotNull(it) }
        return SavedSession(syncId(),name,System.currentTimeMillis(),Checkpoint(ids=songs.map { it.id },
            current=current,position=positionMs,shuffle=shuffle,repeat=repeat))
    }

    companion object {
        fun from(session:SavedSession,index:LibraryIndex):QueueEnvelope {
            val q=session.queue
            require(q.ids.size in 1..500)
            return QueueEnvelope(session.name,q.ids.map { id->
                val s=requireNotNull(index.byId[id])
                require(!s.trashed && !s.hidden)
                QueuePart(syncId(),s.title,s.artist,s.album,s.duration.coerceAtLeast(0))
            },q.current,q.position,q.shuffle,q.repeat)
        }
        fun parse(body:JSONObject):QueueEnvelope {
            body.exact("kind","name","items","current","positionMs","shuffle","repeat")
            require(body.text("kind")=="queue")
            val rows=body.getJSONArray("items")
            require(rows.length() in 1..500)
            val parts=List(rows.length()) { i->
                val row=rows.getJSONObject(i)
                row.exact("id","title","artist","album","durationMs")
                QueuePart(row.text("id"),row.text("title"),row.text("artist"),row.text("album"),row.number("durationMs"))
            }
            return QueueEnvelope(body.text("name"),parts,body.number("current",0,499).toInt(),
                body.number("positionMs"),body.get("shuffle") as Boolean,body.number("repeat",0,2).toInt())
        }
    }
}
