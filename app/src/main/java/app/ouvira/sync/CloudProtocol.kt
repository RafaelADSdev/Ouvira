package app.ouvira

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal class CloudFailure(val explanation:String):IOException(explanation)
internal fun interface CloudRpc {
    suspend fun call(method:String,body:JSONObject):JSONObject
}

// The caller owns credential refresh. Never forward a token on a redirect, or
// echo an error body that could contain private metadata.
internal class CloudHttp(private val origin:String, private val key:String, private val token:String):CloudRpc {
    override suspend fun call(method:String,body:JSONObject)=withContext(Dispatchers.IO) {
        require(linkedMethod.matches(method) || method in setOf("profiles","register","devices","revoke","pull","push"))
        val url=URL("$origin/rest/v1/rpc/ouvira_$method")
        require(url.protocol=="https" && url.userInfo==null && url.host.isNotBlank() && token.isNotBlank() && key.isNotBlank())
        val connection=url.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=10000
            connection.readTimeout=15000
            connection.useCaches=false
            connection.requestMethod="POST"
            connection.doOutput=true
            connection.setRequestProperty("apikey",key)
            connection.setRequestProperty("Authorization","Bearer $token")
            connection.setRequestProperty("Content-Type","application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            when(connection.responseCode) {
                401 -> throw CloudFailure("Sessão expirada. Entre novamente na Conta Ouvira.")
                403 -> throw CloudFailure("Acesso recusado. Confira a conta e os aparelhos vinculados.")
                429 -> throw CloudFailure("Limite de solicitações atingido. Tente novamente mais tarde.")
                in 200..299 -> Unit
                else -> throw CloudFailure("O servidor recusou a solicitação. Confira os dados e as permissões.")
            }
            connection.inputStream.use { input->
                val out=ByteArrayOutputStream()
                val buffer=ByteArray(16384)
                while(true) {
                    ensureActive()
                    val n=input.read(buffer)
                    if(n<0)break
                    if(out.size()+n>16*1024*1024)throw CloudFailure("Resposta grande demais. Reduza o lote no servidor.")
                    out.write(buffer,0,n)
                }
                JSONObject(out.toString("UTF-8"))
            }
        } finally { connection.disconnect() }
    }
}

internal data class CloudProfile(val id:String,val name:String)
internal data class CloudDevice(val id:String,val label:String,val revoked:Boolean)
internal data class CloudDoc(val id:String,val version:Long,val seq:Long,val body:QueueEnvelope?) {
    companion object {
        fun parse(row:JSONObject):CloudDoc {
            val deleted=row.get("deleted") as Boolean
            require(row.has("body") && row.isNull("body")==deleted)
            return CloudDoc(row.getString("id").syncUuid(),row.number("version",1),row.number("seq",1),
                if(deleted)null else QueueEnvelope.parse(row.getJSONObject("body")))
        }
    }
}

private fun JSONObject.profile()=CloudProfile(getString("id").syncUuid(),getString("name"))
internal suspend fun CloudRpc.profiles():List<CloudProfile> {
    val rows=call("profiles",JSONObject()).getJSONArray("profiles")
    return List(rows.length()){rows.getJSONObject(it).profile()}
}

internal data class CloudLink(val profile:String,val device:String) {
    init {profile.syncUuid();device.syncUuid()}
    fun params()=JSONObject().put("p_profile",profile).put("p_device",device)
    suspend fun devices(api:CloudRpc):List<CloudDevice> {
        val rows=api.call("devices",JSONObject().put("p_profile",profile)).getJSONArray("devices")
        return List(rows.length()){
            val d=rows.getJSONObject(it)
            CloudDevice(d.getString("id").syncUuid(),d.getString("label"),d.get("revoked") as Boolean)
        }
    }
    suspend fun revoke(api:CloudRpc,id:String) {
        check(api.call("revoke",params().put("p_device",id.syncUuid())).getBoolean("revoked"))
    }
}

internal suspend fun CloudRpc.register(profile:String?,name:String,device:String,label:String):CloudLink {
    val reply=call("register",JSONObject().put("p_name",safeLabel(name,40)).put("p_profile",profile ?: JSONObject.NULL)
        .put("p_device",device.syncUuid()).put("p_label",safeLabel(label,40)))
    val row=reply.getJSONObject("profile").profile()
    check((profile==null || profile==row.id) && reply.getString("device")==device)
    return CloudLink(row.id,device)
}
