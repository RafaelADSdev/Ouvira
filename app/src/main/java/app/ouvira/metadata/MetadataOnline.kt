package app.ouvira

import android.graphics.BitmapFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

internal const val METADATA_AGENT="Ouvira/${BuildConfig.VERSION_NAME} (https://github.com/RafaelADSdev/Ouvira)"
internal const val METADATA_JSON_LIMIT=2*1024*1024
internal const val METADATA_IMAGE_LIMIT=4*1024*1024
private const val METADATA_IMAGE_SIDE=2048
private const val METADATA_BLOCKED="A consulta foi interrompida porque o perfil ou o acesso à faixa mudou."

/** The message is written for the screen and never carries an address or a search term. */
internal class MetadataFailure(message:String):IOException(message)

internal data class MetadataRelease(val id:String,val title:String,val date:String,val status:String)
internal data class MetadataCandidate(val id:String,val title:String,val artist:String,
    val releases:List<MetadataRelease>,val score:Int)

/** MusicBrainz accepts one call per second from each client. All screens share one gate. */
internal class MetadataRateGate(private val now:()->Long,private val pause:suspend (Long)->Unit,
    private val interval:Long=1100) {
    private val lock=Mutex()
    private var last:Long?=null
    suspend fun pass():Unit=lock.withLock {
        last?.let { val wait=it+interval-now(); if(wait>0) pause(wait) }
        last=now()
    }
    companion object {
        val shared=MetadataRateGate({ System.nanoTime()/1_000_000 },{ delay(it) })
    }
}

private class MetadataBody(val type:String,val bytes:ByteArray)

private val metadataUuid=Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val metadataItem=Regex("mbid-${metadataUuid.pattern}")

/** Both calls run only after an explicit gesture. Nothing is retried. */
internal class MetadataOnline(
    private val open:(URL)->HttpURLConnection={ it.openConnection() as HttpsURLConnection },
    private val gate:MetadataRateGate=MetadataRateGate.shared
) {
    suspend fun search(terms:MetadataTerms,allowed:suspend ()->Boolean):List<MetadataCandidate> {
        terms.problem()?.let { throw MetadataFailure(it) }
        val clean=terms.trimmed()
        val url=URL("https://musicbrainz.org/ws/2/recording/?query="+
            URLEncoder.encode(metadataQuery(clean),"UTF-8")+"&fmt=json&limit=8")
        gate.pass()
        val body=fetch("MusicBrainz",url,"application/json",METADATA_JSON_LIMIT,0,
            "Nenhum resultado encontrado.",allowed)
        return withContext(Dispatchers.Default) {
            parseMetadataSearch(body.bytes.toString(Charsets.UTF_8),clean.album)
        }
    }

    suspend fun cover(release:String,allowed:suspend ()->Boolean):ByteArray {
        if(!metadataUuid.matches(release)) throw MetadataFailure("Lançamento inválido.")
        val body=fetch("Cover Art Archive",URL("https://coverartarchive.org/release/$release/front-500"),
            "image/jpeg, image/png",METADATA_IMAGE_LIMIT,5,"Este lançamento não tem capa no acervo.",allowed)
        if(!withContext(Dispatchers.Default) { metadataImage(body.type,body.bytes) })
            throw MetadataFailure("O acervo não devolveu uma imagem JPEG ou PNG válida.")
        return body.bytes
    }

    private suspend fun fetch(service:String,start:URL,accept:String,limit:Int,hops:Int,missing:String,
        allowed:suspend ()->Boolean):MetadataBody = withContext(Dispatchers.IO) {
        var url=start
        val deadline=System.nanoTime()+30_000_000_000L
        try {
            repeat(hops+1) {
                // Checked before every hop, after any wait at the rate gate.
                if(!allowed()) throw MetadataFailure(METADATA_BLOCKED)
                ensureActive()
                val connection=open(url)
                try {
                    connection.instanceFollowRedirects=false
                    connection.connectTimeout=10000
                    connection.readTimeout=10000
                    connection.useCaches=false
                    connection.requestMethod="GET"
                    connection.setRequestProperty("User-Agent",METADATA_AGENT)
                    connection.setRequestProperty("Accept",accept)
                    when(val status=connection.responseCode) {
                        200 -> {
                            if(connection.contentLengthLong>limit) throw MetadataFailure("Resposta grande demais.")
                            val output=ByteArrayOutputStream()
                            connection.inputStream.use { input ->
                                val buffer=ByteArray(16384)
                                while(true) {
                                    ensureActive()
                                    if(System.nanoTime()>deadline) throw MetadataFailure("$service demorou demais.")
                                    val length=input.read(buffer)
                                    if(length<0) break
                                    if(output.size()+length>limit) throw MetadataFailure("Resposta grande demais.")
                                    output.write(buffer,0,length)
                                }
                            }
                            // Access can end while the answer is on its way.
                            if(!allowed()) throw MetadataFailure(METADATA_BLOCKED)
                            return@withContext MetadataBody(connection.contentType.orEmpty(),output.toByteArray())
                        }
                        301,302,303,307,308 -> {
                            if(hops==0) throw MetadataFailure("$service tentou redirecionar a consulta.")
                            url=connection.getHeaderField("Location")?.let { metadataArchiveUrl(url,it) }
                                ?: throw MetadataFailure("A capa apontou para fora do acervo.")
                        }
                        404 -> throw MetadataFailure(missing)
                        429,503 -> throw MetadataFailure("$service pediu uma pausa. Tente novamente mais tarde.")
                        else -> throw MetadataFailure("$service respondeu com erro $status.")
                    }
                } finally { connection.disconnect() }
            }
            throw MetadataFailure("A capa redirecionou vezes demais.")
        } catch(e:MetadataFailure) { throw e }
        catch(_:IOException) { throw MetadataFailure("Não foi possível acessar $service. Confira a conexão.") }
    }
}

internal fun metadataQuery(terms:MetadataTerms):String {
    fun phrase(value:String)="\""+value.replace("\\","\\\\").replace("\"","\\\"")+"\""
    return listOf("recording" to terms.title,"artist" to terms.artist,"release" to terms.album)
        .filter { it.second.isNotBlank() }.joinToString(" AND ") { it.first+":"+phrase(it.second) }
}

/**
 * Redirect target limited to the Cover Art Archive: its own release pages and its items at
 * archive.org. A plain HTTP location is upgraded, so no request ever leaves without TLS.
 */
internal fun metadataArchiveUrl(base:URL,location:String):URL? = try {
    val target=URI(base.toString()).resolve(URI(location))
    val scheme=target.scheme?.lowercase()
    val host=target.host?.lowercase()
    val path=target.path.orEmpty()
    val inside=when {
        host==null -> false
        host=="coverartarchive.org" -> path.startsWith("/release/")
        host=="archive.org" || host.endsWith(".archive.org") ->
            metadataItem.containsMatchIn(path+"?"+target.query.orEmpty())
        else -> false
    }
    val port=if(scheme=="http") 80 else 443
    if(!inside || scheme!="https" && scheme!="http" || target.rawUserInfo!=null ||
        target.port!=-1 && target.port!=port || path.split('/').any { it==".." }) null
    else URL("https://"+host+target.rawPath+target.rawQuery?.let { "?$it" }.orEmpty())
} catch(_:Exception) { null }

internal fun metadataImage(type:String,bytes:ByteArray):Boolean {
    fun starts(vararg magic:Int)=bytes.size>magic.size && magic.indices.all { bytes[it]==magic[it].toByte() }
    val known=when(type.substringBefore(';').trim().lowercase()) {
        "image/jpeg" -> starts(0xff,0xd8,0xff)
        "image/png" -> starts(0x89,0x50,0x4e,0x47,0x0d,0x0a,0x1a,0x0a)
        else -> false
    }
    if(!known) return false
    val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
    return bounds.outWidth in 1..METADATA_IMAGE_SIDE && bounds.outHeight in 1..METADATA_IMAGE_SIDE
}

private fun metadataClean(value:String)=value.filterNot { it.isISOControl() }.trim().take(200).trim()
private fun JSONObject.string(key:String)=if(isNull(key)) "" else optString(key)

internal fun parseMetadataSearch(body:String,album:String):List<MetadataCandidate> = try {
    val rows=JSONObject(body).getJSONArray("recordings")
    val wanted=album.folded()
    (0 until minOf(rows.length(),8)).mapNotNull { i ->
        val row=rows.optJSONObject(i) ?: return@mapNotNull null
        val id=row.string("id")
        val title=metadataClean(row.string("title"))
        if(!metadataUuid.matches(id) || title.isEmpty()) return@mapNotNull null
        val credits=row.optJSONArray("artist-credit")
        val artist=buildString {
            if(credits!=null) for(j in 0 until minOf(credits.length(),20)) {
                val credit=credits.optJSONObject(j) ?: continue
                append(credit.string("name").ifEmpty { credit.optJSONObject("artist")?.string("name").orEmpty() })
                append(credit.string("joinphrase"))
            }
        }
        val listed=row.optJSONArray("releases")
        val releases=if(listed==null) emptyList() else (0 until listed.length()).mapNotNull { j ->
            val release=listed.optJSONObject(j) ?: return@mapNotNull null
            val releaseId=release.string("id")
            val name=metadataClean(release.string("title"))
            if(!metadataUuid.matches(releaseId) || name.isEmpty()) null
            else MetadataRelease(releaseId,name,metadataClean(release.string("date")),metadataClean(release.string("status")))
        }.sortedWith(compareBy<MetadataRelease> { wanted.isEmpty() || it.title.folded()!=wanted }
            .thenBy { it.status!="Official" }.thenBy { it.date.ifEmpty { "9999" } })
            .distinctBy { it.title.folded() }.take(3)
        MetadataCandidate(id,title,metadataClean(artist),releases,row.optInt("score").coerceIn(0,100))
    }
} catch(_:JSONException) { throw MetadataFailure("O MusicBrainz enviou uma resposta inválida.") }
