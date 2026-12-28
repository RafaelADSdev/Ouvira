package app.ouvira

import org.json.JSONArray
import org.json.JSONObject

internal data class SharedHeader(val id:String, val name:String, val count:Int, val mine:Boolean, val canRemove:Boolean)

internal data class SelectionTrack(val title:String, val artist:String, val album:String, val duration:Long) {
    init {
        safeLabel(title,200)
        safeLabel(artist,200,true)
        safeLabel(album,200,true)
        require(duration in 0..604800000)
    }
    fun json() = JSONObject().put("title", title).put("artist", artist).put("album",album).put("durationMs", duration)
}

internal data class SharedSelection(val id:String, val name:String, val tracks:List<SelectionTrack>) {
    init {
        id.syncUuid()
        safeLabel(name,64)
        require(tracks.size in 1..500)
    }
    fun body() = JSONObject().put("items",JSONArray().apply { tracks.forEach { put(it.json()) } })
        .also { require(it.toString().toByteArray().size <= 262144) }

    fun match(index:LibraryIndex):List<Song?> {
        val parts = tracks.mapIndexed { i,t ->
            QueuePart(java.util.UUID(0,i.toLong()).toString(),t.title,t.artist,t.album,t.duration)
        }
        return QueueEnvelope(name,parts,0,0,false,0).match(index)
    }

    companion object {
        fun from(name:String, ids:List<String>, index:LibraryIndex, allowed:(Song)->Boolean):SharedSelection {
            require(ids.size in 1..500)
            return SharedSelection(syncId(),name.trim(),ids.map { id ->
                val s=requireNotNull(index.byId[id])
                require(!s.trashed && !s.hidden && allowed(s))
                SelectionTrack(s.title,s.artist,s.album,s.duration.coerceAtLeast(0))
            }).also { it.body() }
        }
        fun parse(row:JSONObject):SharedSelection {
            val body=row.getJSONObject("body")
            require(body.length()==1)
            val items=body.getJSONArray("items")
            require(items.length() in 1..500)
            return SharedSelection(row.get("id") as String,row.get("name") as String,List(items.length()){i->
                val t=items.getJSONObject(i)
                require(t.length()==4)
                SelectionTrack(t.get("title") as String,t.get("artist") as String,t.get("album") as String,t.number("durationMs"))
            }).also { it.body() }
        }
    }
}

internal class SharedGroup(private val cloud:LinkedCloud, private val group:String) {
    private fun params() = JSONObject().put("p_group",group.syncUuid())
    suspend fun list():List<SharedHeader> {
        val rows=cloud.call("share_list",params()).getJSONArray("items")
        return List(rows.length()) { i ->
            val row=rows.getJSONObject(i)
            SharedHeader(row.getString("id").syncUuid(),safeLabel(row.getString("name"),64),
                row.number("count",1,500).toInt(),row.getBoolean("mine"),row.getBoolean("canRemove"))
        }
    }
    suspend fun get(id:String)=SharedSelection.parse(cloud.call("share_get",params().put("p_id",id.syncUuid())))
        .also { require(it.id==id) }
    suspend fun publish(selection:SharedSelection) {
        val reply=cloud.call("share_publish",params().put("p_id",selection.id).put("p_name",selection.name).put("p_body",selection.body()))
        check(reply.getString("id")==selection.id)
    }
    suspend fun remove(id:String) {
        check(cloud.call("share_remove",params().put("p_id",id.syncUuid())).getBoolean("removed"))
    }
}
