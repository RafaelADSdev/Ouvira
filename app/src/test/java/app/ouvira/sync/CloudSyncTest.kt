package app.ouvira

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class CloudSyncTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val link=CloudLink(syncId(),syncId())
    private val queue=QueueEnvelope("Fila",listOf(QueuePart(syncId(),"Teste","A","B",900)),0,100,false,0)
    private val id=syncId()
    private fun doc(body:QueueEnvelope?,version:Int=1,seq:Int=version)=JSONObject().put("id",id)
        .put("seq",seq).put("version",version).put("deleted",body==null).put("body",body?.json() ?: JSONObject.NULL)
    private fun page(cursor:Int,vararg rows:JSONObject,more:Boolean=false)=JSONObject().put("cursor",cursor)
        .put("more",more).put("documents",JSONArray().apply {rows.forEach{put(it)}})

    @Test fun retryAfterLostResponseAndRestartUsesOriginalOperation()=runBlocking {
        val scope=syncId()
        val edit=CloudEdit(id,0,queue)
        val calls=mutableListOf<String>()
        val api=CloudRpc { request,p->
            if(request=="push"){
                calls+=p.getString("p_op")
                if(calls.size==1)throw IOException()
                JSONObject().put("status","applied").put("document",doc(queue,1,5))
            } else {
                assertEquals(0,p.getLong("p_after"))
                page(5,doc(queue,1,5))
            }
        }
        CloudLedger(app,scope).use { db->
            db.enqueue(edit)
            assertTrue(runCatching {CloudSync(db,link,api).exchange()}.isFailure)
        }
        CloudLedger(app,syncId()).use {assertTrue(it.view().pending.isEmpty())}
        CloudLedger(app,scope).use { db->
            CloudSync(db,link,api).exchange()
            assertEquals(listOf(edit.op,edit.op),calls)
            assertEquals(queue,db.view().documents.single().body)
            assertTrue(db.view().pending.isEmpty())
        }
    }
    @Test fun competingVersionCanBeCopiedWithoutOverwriting()=runBlocking {
        CloudLedger(app,syncId()).use { db->
            db.enqueue(CloudEdit(id,1,queue))
            val other=queue.copy(name="Outra")
            CloudSync(db,link,CloudRpc {method,_->
                if(method=="push")JSONObject().put("status","conflict").put("document",doc(other,2))
                else page(2,doc(other,2))
            }).exchange()
            val row=db.view().pending.single()
            assertTrue(row.conflict)
            assertEquals(other,db.view().documents.single().body)
            db.resolve(row,true)
            val copy=db.view().pending.single()
            assertNotEquals(id,copy.id)
            assertFalse(copy.conflict)
            assertEquals(0L,copy.base)
            assertEquals(queue,copy.body)
        }
    }
    @Test fun incompletePageDoesNotAdvanceCursorOrDeleteData()=runBlocking {
        CloudLedger(app,syncId()).use { db->
            val api=CloudRpc { _,p->
                when(p.getInt("p_after")){
                    0 -> page(1,doc(queue),more=true)
                    else -> page(3,doc(null,2),doc(queue,3).put("body",JSONObject()))
                }
            }
            assertTrue(runCatching{CloudSync(db,link,api).exchange()}.isFailure)
            assertEquals(1L,db.cursor())
            assertEquals(queue,db.view().documents.single().body)
            CloudSync(db,link,CloudRpc {_,_->page(2,doc(null,2))}).exchange()
            assertTrue(db.view().documents.isEmpty())
        }
    }
    @Test fun accountProfileAndOriginAreAllScoped()=runBlocking {
        val account=syncId()
        val local=syncId()
        val endpoint="https://one.test"
        val binding=CloudBinding(app,endpoint,account,local)
        val api=CloudRpc { _,args-> JSONObject().put("profile",JSONObject().put("id",link.profile).put("name","Principal"))
            .put("device",args.getString("p_device")) }
        val owner=binding.bind(api,null,"Principal","Celular")
        assertEquals(owner,binding.current())
        assertNull(CloudBinding(app,endpoint,syncId(),local).current())
        assertNull(CloudBinding(app,endpoint,account,syncId()).current())
        assertNull(CloudBinding(app,"https://two.test",account,local).current())
        binding.clear()
        assertNull(binding.current())
    }
}
