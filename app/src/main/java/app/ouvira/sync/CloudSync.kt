package app.ouvira

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.security.MessageDigest

// commit() is checked for failure before sending a new operation or discarding the link.
@android.annotation.SuppressLint("UseKtx")
internal class CloudBinding(context:Context,origin:String,userId:String,localId:String) {
    private val prefs=context.getSharedPreferences("ouvira_links",Context.MODE_PRIVATE)
    private val scope=MessageDigest.getInstance("SHA-256")
        .digest("$origin|$userId|$localId".toByteArray()).joinToString(""){"%02x".format(it)}
    fun current():CloudLink? {
        val profile=prefs.getString(scope,null) ?: return null
        return CloudLink(profile,requireNotNull(prefs.getString("$scope.device",null)))
    }
    suspend fun bind(api:CloudRpc,profile:String?,name:String,label:String):CloudLink {
        val key="$scope.register."+(profile ?: "new")
        val device=prefs.getString(key,null) ?: syncId().also { check(prefs.edit().putString(key,it).commit()) }
        val link=api.register(profile,name,device,label)
        check(prefs.edit().putString(scope,link.profile).putString("$scope.device",device).remove(key).commit())
        return link
    }
    fun clear(){check(prefs.edit().remove(scope).remove("$scope.device").commit())}
    fun ledger(context:Context,link:CloudLink)=CloudLedger(context,"$scope/${link.profile}/${link.device}")
}

internal data class CloudEdit(val id:String,val base:Long,val body:QueueEnvelope?,
                              val op:String=syncId(),val conflict:Boolean=false) {
    init {id.syncUuid();op.syncUuid();require(base>=0 && (body!=null || base>0))}
}

internal data class CloudView(val documents:List<CloudDoc>,val pending:List<CloudEdit>)

// A single SQLite transaction commits every page and its watermark. User/device
// scoping is separate from the media database, which remains fully usable offline.
internal class CloudLedger(context:Context,private val scope:String):
    SQLiteOpenHelper(context,"ouvira-sync.db",null,1) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE watermarks(scope TEXT PRIMARY KEY, seq INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE docs(scope TEXT, id TEXT, version INTEGER, seq INTEGER, body TEXT, PRIMARY KEY(scope,id))")
        db.execSQL("CREATE TABLE edits(scope TEXT, id TEXT, base INTEGER, body TEXT, op TEXT, conflict INTEGER, PRIMARY KEY(scope,id))")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=error("Versão do histórico incompatível")
    fun cursor()=readableDatabase.rawQuery("SELECT seq FROM watermarks WHERE scope=?",arrayOf(scope))
        .use { if(it.moveToFirst())it.getLong(0) else 0L }

    fun view():CloudView {
        val docs=readableDatabase.rawQuery("SELECT id,version,seq,body FROM docs WHERE scope=? AND body IS NOT NULL ORDER BY seq DESC",arrayOf(scope))
            .use { c->buildList {
                while(c.moveToNext())add(CloudDoc(c.getString(0),c.getLong(1),c.getLong(2),QueueEnvelope.parse(JSONObject(c.getString(3)))))
            }}
        val pending=readableDatabase.rawQuery("SELECT id,base,body,op,conflict FROM edits WHERE scope=? ORDER BY rowid",arrayOf(scope))
            .use { c->buildList {
                while(c.moveToNext())add(CloudEdit(c.getString(0),c.getLong(1),
                    if(c.isNull(2))null else QueueEnvelope.parse(JSONObject(c.getString(2))),c.getString(3),c.getInt(4)!=0))
            }}
        return CloudView(docs,pending)
    }
    fun enqueue(edit:CloudEdit) {
        writableDatabase.execSQL("INSERT INTO edits VALUES(?,?,?,?,?,0)",
            arrayOf<Any?>(scope,edit.id,edit.base,edit.body?.json()?.toString(),edit.op))
    }
    private fun store(db:SQLiteDatabase,d:CloudDoc) {
        // SQLite on Android 8 predates UPSERT. Do not regress a newer local version
        // when retrying the receipt of a request whose response was lost.
        val old=db.rawQuery("SELECT version FROM docs WHERE scope=? AND id=?",arrayOf(scope,d.id))
            .use { if(it.moveToFirst())it.getLong(0) else 0L }
        if(old<d.version) db.execSQL("INSERT OR REPLACE INTO docs VALUES(?,?,?,?,?)",
            arrayOf<Any?>(scope,d.id,d.version,d.seq,d.body?.json()?.toString()))
    }
    fun page(rows:List<CloudDoc>,seq:Long)=writableDatabase.transaction {
        rows.forEach { store(this,it) }
        execSQL("INSERT OR REPLACE INTO watermarks VALUES(?,?)",arrayOf<Any>(scope,seq))
    }
    fun receipt(edit:CloudEdit,doc:CloudDoc?,conflict:Boolean)=writableDatabase.transaction {
        if(doc!=null)store(this,doc)
        if(conflict)execSQL("UPDATE edits SET conflict=1 WHERE scope=? AND op=?",arrayOf(scope,edit.op))
        else delete("edits","scope=? AND op=?",arrayOf(scope,edit.op))
        Unit
    }
    fun resolve(edit:CloudEdit,keepBoth:Boolean)=writableDatabase.transaction {
        check((!keepBoth || edit.conflict) && delete("edits","scope=? AND op=?",arrayOf(scope,edit.op))==1)
        if(keepBoth)enqueue(CloudEdit(syncId(),0,requireNotNull(edit.body)))
    }
    fun forget()=writableDatabase.transaction {
        for(table in listOf("docs","edits","watermarks"))delete(table,"scope=?",arrayOf(scope))
    }
}

internal class CloudSync(private val ledger:CloudLedger,private val link:CloudLink,private val api:CloudRpc) {
    companion object { private val lock=Mutex() }
    suspend fun exchange()=lock.withLock {
        for(edit in ledger.view().pending.filterNot { it.conflict }) {
            val result=api.call("push",link.params().put("p_id",edit.id).put("p_op",edit.op)
                .put("p_base",edit.base).put("p_deleted",edit.body==null).put("p_body",edit.body?.json() ?: JSONObject.NULL))
            val conflict=when(result.getString("status")){
                "applied"->false
                "conflict"->true
                else->error("Recibo desconhecido")
            }
            check(result.has("document"))
            val doc=result.optJSONObject("document")?.let(CloudDoc::parse)
            check(if(doc==null) conflict && result.isNull("document") else doc.id==edit.id)
            if(!conflict)check(doc!=null && doc.version==edit.base+1 && doc.body==edit.body)
            ledger.receipt(edit,doc,conflict)
        }
        pullPages()
    }
    suspend fun receive()=lock.withLock { pullPages() }
    private suspend fun pullPages() {
        repeat(100) {
            val before=ledger.cursor()
            val reply=api.call("pull",link.params().put("p_after",before))
            val next=reply.number("cursor",before)
            val more=reply.get("more") as Boolean
            val docs=reply.getJSONArray("documents")
            val rows=List(docs.length()){CloudDoc.parse(docs.getJSONObject(it))}
            var seen=before
            for(row in rows) {
                check(row.seq>seen && row.seq<=next)
                seen=row.seq
            }
            check(next==seen && (!more || next>before))
            ledger.page(rows,next)
            if(!more)return
        }
        throw CloudFailure("Há mais alterações. Sincronize novamente para continuar.")
    }
}
