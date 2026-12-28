package app.ouvira

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal fun remoteOrigin(raw:String):String?=runCatching {
    val uri=URI(raw.trim())
    require(uri.scheme.equals("https",true) && uri.host!=null && uri.userInfo==null &&
        uri.port!=0 && uri.port<=65535 && uri.path in listOf("","/") && uri.query==null && uri.fragment==null)
    "https://"+uri.rawAuthority
}.getOrNull()

internal fun remoteCommand(target:String,type:String,now:Long)=JSONObject()
    .put("commandId","cmd_"+UUID.randomUUID()).put("targetSessionId",target).put("type",type)
    .put("ttlMs",15000).put("issuedAt",now).put("payload",JSONObject())

private class PairExpired:Exception()
private class RemoteControl(private val origin:String) {
    private var token=""
    private var target=""
    private suspend fun request(path:String,body:JSONObject?=null)=withContext(Dispatchers.IO) {
        val con=URI("$origin/api/v1/$path").toURL().openConnection() as HttpsURLConnection
        try {
            con.connectTimeout=6000
            con.readTimeout=8000
            con.useCaches=false
            con.instanceFollowRedirects=false
            if(token.isNotBlank())con.setRequestProperty("Authorization","Bearer $token")
            if(body!=null) {
                con.requestMethod="POST"
                con.doOutput=true
                con.setRequestProperty("Content-Type","application/json")
                con.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            if(con.responseCode in listOf(401,403)) throw PairExpired()
            check(con.responseCode in 200..299)
            val bytes=con.inputStream.use { input->
                val out=java.io.ByteArrayOutputStream()
                val buf=ByteArray(8192)
                while(true) {
                    val n=input.read(buf)
                    if(n<0) break
                    check(out.size()+n<=2*1024*1024)
                    out.write(buf,0,n)
                }
                out.toByteArray()
            }
            JSONObject(String(bytes,Charsets.UTF_8)).also { check(it.getBoolean("ok")) }
        } finally { con.disconnect() }
    }
    suspend fun pair(code:String):JSONObject {
        val reply=request("pairings/claim",JSONObject().put("code",code.trim())
            .put("controllerName","Ouvira Android").put("controllerPlatform","android"))
        val session=reply.getJSONObject("targetSession")
        target=session.getString("sessionId")
        token=reply.getString("controlToken")
        check(token.isNotBlank() && target.isNotBlank())
        return session
    }
    suspend fun refresh()=request("remote/session").getJSONObject("session").also { check(it.getString("sessionId")==target) }
    suspend fun send(type:String) {
        request("commands",remoteCommand(target,type,System.currentTimeMillis()))
    }
}

@Composable internal fun ConnectScreen(vm:LibraryModel) {
    var address by remember {mutableStateOf("https://")}
    var code by remember {mutableStateOf("")}
    var remote by remember {mutableStateOf<RemoteControl?>(null)}
    var session by remember {mutableStateOf<JSONObject?>(null)}
    var busy by remember {mutableStateOf(false)}
    var notice by remember {mutableStateOf("")}
    val scope=rememberCoroutineScope()
    fun disconnect(){remote=null;session=null;code=""}
    fun runRequest(block:suspend ()->Unit){
        if(busy)return
        busy=true
        scope.launch {
            try {block();notice=""}
            catch(e:CancellationException){throw e}
            catch(_:PairExpired){disconnect();notice="Pareamento inválido ou encerrado. Gere outro código."}
            catch(_:Exception){notice=if(remote==null)"Confira o endereço HTTPS, o certificado e o código." else "Sem resposta. Confira o aparelho antes de repetir o comando."}
            finally {busy=false}
        }
    }
    LaunchedEffect(remote) {
        val client=remote ?: return@LaunchedEffect
        while(isActive){ delay(5000); if(!busy)runRequest {session=client.refresh()} }
    }
    Column {
        Top("Ouvira Connect",vm::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal=20.dp)
            .padding(bottom=LocalPlayerInset.current+24.dp).imePadding(),verticalArrangement=Arrangement.spacedBy(12.dp)){
            val client=remote
            if(client==null){
                Column(Modifier.fillMaxWidth()) {
                    if(!isTelevision()) ItemRow(I.Cast,"Google Cast","Transmitir a faixa atual para uma TV ou caixa de som"){vm.go("cast")}
                    ItemRow(I.Computer,"Biblioteca do PC","Ouvir arquivos do Windows pela rede local"){vm.go("pcLibrary")}
                    ItemRow(I.People,"Seleção para amigos","Enviar ou abrir uma lista de músicas"){vm.go("friends")}
                    ItemRow(I.Devices,"Controle pela conta","Comandos remotos entre aparelhos vinculados"){vm.go("cloudRemote")}
                }
                HorizontalDivider()
                Text("Controlar outro aparelho",style=MaterialTheme.typography.titleLarge)
                Text("No computador, inicie a ponte HTTPS do Ouvira e gere um código no player Web ou Windows. Use apenas um servidor de confiança.",color=muted)
                OutlinedTextField(address,{address=it.take(300)},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text("Endereço HTTPS da ponte")})
                OutlinedTextField(code,{code=it.take(24)},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,label={Text("Código de pareamento")})
                val origin=remoteOrigin(address)
                Button(enabled=!busy && origin!=null && code.isNotBlank(),onClick={ runRequest {
                    val next=RemoteControl(requireNotNull(origin))
                    session=next.pair(code);code="";remote=next
                } }){Text("Conectar")}
            } else {
                val state=session?.optJSONObject("state")
                val song=state?.optJSONArray("queue")?.optJSONObject(state.optInt("currentIndex",-1))
                Text(session?.optString("deviceName").orEmpty(),color=lilac)
                Text(song?.optString("title") ?: "Fila vazia",style=MaterialTheme.typography.headlineSmall)
                Text(song?.optString("artist").orEmpty(),color=muted)
                if(state?.optString("playbackStatus")=="awaiting_interaction")Text("Libere o áudio na aba do computador.")
                fun command(type:String)=runRequest {client.send(type);delay(400);session=client.refresh()}
                Row {
                    Action(I.SkipPrevious,"Anterior"){command("previous")}
                    val playing=state?.optBoolean("playing")==true
                    Action(if(playing)I.Pause else I.PlayArrow,if(playing)"Pausar" else "Reproduzir",lilac,32){command(if(playing)"pause" else "play")}
                    Action(I.SkipNext,"Próxima"){command("next")}
                }
                OutlinedButton(enabled=!busy,onClick={disconnect();notice=""}){Text("Sair do controle")}
                Text("Ao sair desta tela, o celular esquece o acesso. Para revogá-lo, use a lista de controles no computador.",color=muted)
            }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(notice.isNotBlank())Text(notice,color=MaterialTheme.colorScheme.error)
        }
    }
}
