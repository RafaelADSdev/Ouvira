package app.ouvira

import android.accounts.Account
import android.net.Uri
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class DriveEntry(val id:String,val name:String,val mime:String,val version:String,val size:Long) {
    val folder get()=mime=="application/vnd.google-apps.folder"
}

internal class DriveAccessError(val status:Int):IOException(when(status) {
    401 -> "A autorização do Drive expirou. Reconecte sua conta Google."
    403 -> "O Google recusou o acesso (403). Confira a conta do piloto e a permissão de leitura."
    404 -> "Pasta indisponível (404). Confira se ela ainda está acessível nesta conta."
    429 -> "O Drive recebeu muitos pedidos. Tente de novo em alguns minutos."
    else -> "Drive indisponível (HTTP $status). Tente novamente."
})

class Drive internal constructor(private val app:Ouvira,
    private val open:(URL)->HttpURLConnection={ it.openConnection() as HttpURLConnection }) {
    private val api="https://www.googleapis.com/drive/v3"
    private val scope=Scope("https://www.googleapis.com/auth/drive.readonly")
    @Volatile private var auth:Pair<String,String>?=null
    @Volatile private var expires=0L

    fun request(email:String="")=AuthorizationRequest.builder().setRequestedScopes(listOf(scope)).apply {
        if(email.isNotEmpty()) setAccount(Account(email,"com.google"))
    }.build()
    private fun connection(path:String,token:String):HttpURLConnection {
        val c=open(URL(api+path))
        c.instanceFollowRedirects=false
        c.setRequestProperty("Authorization","Bearer $token")
        c.connectTimeout=15000
        c.readTimeout=30000
        try {
            val code=c.responseCode
            if(code==401) {
                if(auth?.second==token) clear()
                // Invalidate only the rejected token, leaving other Google apps signed in.
                runCatching { Identity.getAuthorizationClient(app).clearToken(
                    ClearTokenRequest.builder().setToken(token).build()) }
            }
            if(code!=200) throw DriveAccessError(code)
            return c
        } catch(e:Exception) {
            c.disconnect()
            throw e
        }
    }
    private fun json(path:String,token:String):JSONObject {
        val c=connection(path,token)
        return try { c.inputStream.bufferedReader().use { JSONObject(it.readText()) } }
        finally { c.disconnect() }
    }
    private fun account(token:String):String =
        json("/about?fields=user(emailAddress)",token).optJSONObject("user")
            ?.optString("emailAddress")?.trim()?.takeIf { it.contains('@') }
            ?: throw IOException("O Drive não identificou a conta. Autorize a leitura novamente.")

    suspend fun connect(accessToken:String?):String=withContext(Dispatchers.IO) {
        val token=accessToken?.takeIf { it.isNotBlank() } ?: throw IOException("Autorize a leitura no Google.")
        val email=account(token)
        currentCoroutineContext().ensureActive()
        app.setDriveAccount(email)
        auth=email to token
        expires=System.currentTimeMillis()+2700000
        email
    }
    fun clear() { auth=null; expires=0 }
    suspend fun token(email:String):String {
        if(email.isEmpty() || email!=app.readOptions().driveAccount) throw IOException("Reconecte o Drive.")
        auth?.let { if(it.first==email && System.currentTimeMillis()<expires) return it.second }
        val res=Identity.getAuthorizationClient(app).authorize(request(email)).await()
        val token=res.accessToken ?: throw IOException("Reconecte o Drive em Configurações.")
        if(account(token)!=email || app.readOptions().driveAccount!=email)
            throw IOException("Conta do Drive diferente.")
        auth=email to token
        expires=System.currentTimeMillis()+2700000
        return token
    }
    suspend fun list(email:String,folder:String,foldersOnly:Boolean=false)=withContext(Dispatchers.IO) {
        val files=mutableListOf<DriveEntry>()
        val query=Uri.encode("'$folder' in parents and trashed=false"+if(foldersOnly)" and mimeType='application/vnd.google-apps.folder'" else "")
        var page=""
        do {
            val data=json("/files?q=$query&orderBy=name_natural&pageSize=500&fields=nextPageToken,files(id,name,mimeType,size,md5Checksum,version,capabilities(canDownload))$page",token(email))
            currentCoroutineContext().ensureActive()
            if(email!=app.readOptions().driveAccount) throw IOException("A conta do Drive mudou. Abra a pasta novamente.")
            val rows=data.getJSONArray("files")
            for(i in 0 until rows.length()){
                val row=rows.getJSONObject(i)
                val f=DriveEntry(row.getString("id"),row.getString("name"),row.getString("mimeType"),
                    row.optString("md5Checksum",row.optString("version")),row.optLong("size",-1))
                if(f.folder || (!foldersOnly && row.optJSONObject("capabilities")?.optBoolean("canDownload",true)!=false)) files.add(f)
            }
            page=data.optString("nextPageToken").let { if(it.isBlank()) "" else "&pageToken="+Uri.encode(it) }
        } while(page.isNotEmpty())
        files
    }
    suspend fun trashed(email:String,id:String)=json("/files/${Uri.encode(id)}?fields=trashed",token(email)).optBoolean("trashed",false)
    fun url(id:String)="$api/files/${Uri.encode(id)}?alt=media"
    suspend fun <T> read(s:Song,block:suspend (java.io.InputStream)->T):T {
        if (s.remote.startsWith("content:")) return requireNotNull(app.contentResolver.openInputStream(Uri.parse(s.remote))).use { block(it) }
        val c=connection("/files/${Uri.encode(s.remote)}?alt=media",token(s.email()))
        return try { c.inputStream.use { block(it) } } finally { c.disconnect() }
    }
}
fun Song.email()=source.substringAfter("drive:").substringBefore(':')
