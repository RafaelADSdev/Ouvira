package app.ouvira

import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.DocumentsContract as Docs
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.zip.CRC32
import javax.net.ssl.HttpsURLConnection

private val audioTypes=mapOf("audio/mpeg" to "mp3","audio/mp4" to "m4a","audio/x-m4a" to "m4a",
    "audio/ogg" to "ogg","audio/flac" to "flac","audio/x-flac" to "flac","audio/wav" to "wav",
    "audio/x-wav" to "wav","audio/aac" to "aac","audio/opus" to "opus")
private const val MAX_BYTES=200L*1024*1024

internal fun audioLink(text:String):URI? = runCatching {
    val url=URI(text.trim())
    require(musicPage(text)==null && url.scheme.equals("https",true) && !url.host.isNullOrEmpty() &&
        url.userInfo==null && url.fragment==null && url.port in listOf(-1,443) &&
        url.path.substringAfterLast('.',"").lowercase() in audioTypes.values)
    url
}.getOrNull()

internal fun LibraryModel.acceptSharedLink(intent:Intent) {
    if(intent.action!=Intent.ACTION_SEND || intent.type!="text/plain")return
    val text=intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    musicPage(text)?.let {
        sharedMusicPage=it
        go("discover")
        return
    }
    val url=audioLink(text)
    if(url==null) {
        task { delay(500); message("Escolha um link de serviço musical ou um arquivo de áudio HTTPS.") }
        return
    }
    linkDraft=url.toString()
    go("downloads")
}

@Composable internal fun DirectImport(vm:LibraryModel,options:Options) {
    if(vm.linkDraft==null)return
    val text=vm.linkDraft.orEmpty()
    val url=audioLink(text)
    val choose=LocalActions.current.target
    if(vm.selectingTarget && options.target.isBlank()) {
        TextButton(onClick={vm.selectingTarget=false}){Text("Voltar ao link de áudio")}
        return
    }
    androidx.activity.compose.BackHandler { vm.linkDraft=null }
    Column(Modifier.fillMaxWidth().padding(horizontal=20.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Label("Importar áudio por link",18)
        Text("Use um link direto HTTPS de um arquivo próprio ou autorizado de até 200 MiB. Mantenha o aplicativo aberto.")
        OutlinedTextField(text,{vm.linkDraft=it.take(4096)},modifier=Modifier.fillMaxWidth(),
            label={Text("Link do arquivo")},maxLines=3,isError=text.isNotBlank() && url==null)
        if(url!=null) Text("Origem • "+url.host)
        if(options.target.isNotBlank())Text("Pasta • "+Uri.parse(options.target).lastPathSegment.orEmpty().substringAfter(':'))
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
            TextButton(onClick={vm.linkDraft=null}){Text("Cancelar")}
            if(options.target.isBlank())TextButton(onClick={vm.selectingTarget=true;choose()}){Text("Escolher pasta")}
            else TextButton(enabled=url!=null && !vm.importingAudio,onClick={
                val source=url ?: return@TextButton
                vm.linkDraft=null
                vm.importingAudio=true
                vm.directPercent=-1
                val owner=vm.app.profiles.active
                vm.directJob=vm.task {
                    try {
                        vm.app.importPersonalAudio(source,options,owner) { vm.directPercent=it }
                        vm.message("Arquivo verificado e adicionado à biblioteca.")
                    } catch(e:CancellationException){throw e}
                    catch(_:DownloadSpaceException){vm.message("Espaço insuficiente após a reserva. Confira Armazenamento e nuvens.")}
                    catch(_:Exception){vm.message("Confira o link, a rede permitida e o espaço na pasta.")}
                    finally {vm.importingAudio=false; vm.directJob=null}
                }
            }){Text("Baixar")}
        }
    }
}

// Only user-confirmed direct files. Never send OAuth headers or persist signed links.
private suspend fun Ouvira.importPersonalAudio(url:URI,options:Options,owner:ProfileLibrary,report:(Int)->Unit)=profiles.work.withLock {
    check(profiles.active===owner && readOptions().target==options.target)
    withContext(Dispatchers.IO) {
        val network=getSystemService(ConnectivityManager::class.java)
        fun checkNetwork() {
            if(options.wifi && network.isActiveNetworkMetered)throw IOException()
        }
        checkNetwork()
        val connection=url.toURL().openConnection() as HttpsURLConnection
        val tmp=File.createTempFile("audio-", ".part",cacheDir)
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=15000
            connection.readTimeout=20000
            connection.useCaches=false
            connection.setRequestProperty("Accept-Encoding","identity")
            check(connection.responseCode==200)
            val mime=connection.contentType?.substringBefore(';')?.trim()?.lowercase() ?: error("tipo")
            val extension=audioTypes[mime] ?: error("tipo")
            val expected=connection.contentLengthLong
            check(expected<0 || expected in 1..MAX_BYTES)
            val checksum=CRC32()
            connection.inputStream.use { input ->
                tmp.outputStream().use { output->
                    val bytes=ByteArray(65536)
                    var size=0L
                    var percent=-1
                    while(true){
                        ensureActive()
                        val n=input.read(bytes)
                        if(n<0)break
                        size+=n
                        check(size<=MAX_BYTES)
                        if(size%1048576<n)checkNetwork()
                        output.write(bytes,0,n)
                        checksum.update(bytes,0,n)
                        if(expected>0 && (size*100/expected).toInt()!=percent){
                            check(size<=expected)
                            percent=(size*100/expected).toInt()
                            withContext(Dispatchers.Main){ report(percent) }
                        }
                    }
                    check(size>0 && (expected<0 || size==expected))
                }
            }
            withContext(Dispatchers.Main){ report(100) }
            val meta=MediaMetadataRetriever()
            try {
                meta.setDataSource(tmp.path)
                check(meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)=="yes")
                check(meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)!="yes")
            } finally { meta.release() }
            val name=safeName(url.path.substringAfterLast('/').substringBeforeLast('.')).take(100)+"."+extension
            ensureActive()
            check(readOptions().target==options.target)
            val space=DownloadSpace(this@importPersonalAudio,Uri.parse(options.target))
            space.requireRoom(tmp.length())
            val dest=Docs.createDocument(contentResolver,treeRoot(Uri.parse(options.target)),mime,name) ?: throw IOException()
            var saved=false
            try {
                tmp.inputStream().use { input->
                    requireNotNull(contentResolver.openOutputStream(dest,"w")).use { output ->
                        val buffer=ByteArray(65536)
                        while(true) {
                            ensureActive()
                            val count=input.read(buffer)
                            if(count<0)break
                            output.write(buffer,0,count)
                        }
                    }
                }
                space.requireRoom(0)
                check(files.fileChecksum(dest)==checksum.value)
                val actual=contentResolver.label(dest)
                val song=Song("doc:$dest","manual",actual.substringBeforeLast('.'),"Artista desconhecido","Sem álbum",
                    "Arquivos escolhidos",actual,mime,local=dest.toString(),bytes=tmp.length())
                ensureActive()
                dao.save(Source("manual","Arquivos escolhidos"))
                withContext(NonCancellable) {
                    dao.merge(files.metadata(song))
                    saved=true
                }
            } finally { if(!saved)runCatching {Docs.deleteDocument(contentResolver,dest)} }
        } finally { connection.disconnect();tmp.delete() }
    }
}
