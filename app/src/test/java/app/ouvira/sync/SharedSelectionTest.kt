package app.ouvira

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class SharedSelectionTest {
    private val song=Song("private-id","private-account","Um","Teste","Disco","secret-folder","file","audio/mpeg",95000)
    private val b=song.copy(id="b",title="Dois")
    private val index=LibraryIndex(listOf(song,b))
    private val selected=SharedSelection.from("Viagem",listOf(song.id,b.id,song.id),index){true}

    @Test fun preservesOccurrencesWithoutFileReferences() {
        val body=selected.body()
        assertFalse(body.toString().contains("private"))
        assertFalse(body.toString().contains("secret"))
        val decoded=SharedSelection.parse(JSONObject().put("body",body).put("name",selected.name).put("id",selected.id))
        assertEquals(selected,decoded)
        assertEquals(listOf(song,b,song),decoded.match(index))
        assertNull(decoded.match(LibraryIndex(listOf(song)))[1])
        body.getJSONArray("items").getJSONObject(0).put("url","path")
        assertTrue(runCatching{SharedSelection.parse(JSONObject().put("body",body).put("name",selected.name).put("id",selected.id))}.isFailure)
    }
    @Test fun refusesBlockedTracksAndSensitiveLabels() {
        assertTrue(runCatching{SharedSelection.from("Grupo",listOf("b"),index){false}}.isFailure)
        assertTrue(runCatching{selected.copy(name="a@example.com")}.isFailure)
        assertTrue(runCatching{selected.copy(tracks=List(501){selected.tracks.first()})}.isFailure)
        assertTrue(runCatching{selected.tracks.first().copy(title="content://private")}.isFailure)
    }
    @Test fun sendsIdenticalMetadataOnRetryAndRequiresLiveLink()=runBlocking {
        val link=CloudLink(syncId(),syncId())
        val group=syncId()
        val out=mutableListOf<String>()
        var live=true
        val rpc=CloudRpc { method,args ->
            check(method=="share_publish" && args.getString("p_group")==group && args.getString("p_device")==link.device)
            out+=args.toString()
            JSONObject().put("id",args.getString("p_id"))
        }
        val client=SharedGroup(LinkedCloud(link){if(live)rpc else null},group)
        repeat(2){client.publish(selected)}
        assertEquals(out.first(),out.last())
        live=false
        assertTrue(runCatching{client.publish(selected)}.exceptionOrNull() is CloudFailure)
        assertEquals(2,out.size)
    }
}
