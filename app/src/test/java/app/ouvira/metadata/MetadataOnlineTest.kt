package app.ouvira

import android.app.Application
import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/** Simulated transport. No test reaches a real service. */
internal class MetadataFake(url:URL,private val status:Int,private val body:ByteArray=ByteArray(0),
    private val headers:Map<String,String> = emptyMap()):HttpURLConnection(url) {
    val sent=mutableMapOf<String,String>()
    var closed=false
    override fun getResponseCode()=status
    override fun getInputStream()=ByteArrayInputStream(body)
    override fun getHeaderField(name:String)=headers[name]
    override fun getContentType()=headers["Content-Type"]
    override fun getContentLengthLong()=headers["Content-Length"]?.toLong() ?: -1L
    override fun setRequestProperty(key:String,value:String) { sent[key]=value }
    override fun connect() {}
    override fun disconnect() { closed=true }
    override fun usingProxy()=false
}

internal class MetadataNet(private val answer:(URL)->MetadataFake) {
    val calls=mutableListOf<MetadataFake>()
    val waits=mutableListOf<Long>()
    private var clock=5_000L
    val online=MetadataOnline({ url -> answer(url).also { calls.add(it) } },
        MetadataRateGate({ clock },{ waits.add(it);clock+=it }))
}

internal const val METADATA_TEST_RELEASE="11111111-2222-3333-4444-555555555555"
internal const val METADATA_TEST_RESULT="""{"recordings":[
    {"id":"aaaaaaaa-0000-0000-0000-000000000001","score":"97","title":"Na estrada",
     "artist-credit":[{"name":"Lia","joinphrase":" & "},{"artist":{"name":"Bia"}}],
     "releases":[
       {"id":"99999999-2222-3333-4444-555555555555","title":"Coletânea","status":"Official","date":"1990"},
       {"id":"11111111-2222-3333-4444-555555555555","title":"Dia","status":"Official","date":"2001"}]},
    {"id":"not-an-id","title":"Descartada"}
]}"""

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MetadataOnlineTest {
    private val yes:suspend ()->Boolean={ true }
    private fun json(url:URL,body:String=METADATA_TEST_RESULT)=MetadataFake(url,200,body.toByteArray(),
        mapOf("Content-Type" to "application/json"))
    private fun png(width:Int=40,height:Int=40)=ByteArrayOutputStream().also {
        Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG,100,it)
    }.toByteArray()
    private fun failure(block:suspend ()->Unit):String = try {
        runBlocking { block() }
        fail("Expected a failure");""
    } catch(e:MetadataFailure) { e.message.orEmpty() }

    @Test fun searchSendsOnlyReviewedTermsWithIdentificationAndRateLimit()=runBlocking {
        val net=MetadataNet { json(it) }
        val found=net.online.search(MetadataTerms(" Na \"estrada\" ","Lia","Dia"),yes)
        val call=net.calls.single()
        assertEquals("https",call.getURL().protocol)
        assertEquals("musicbrainz.org",call.getURL().host)
        assertEquals("/ws/2/recording/",call.getURL().path)
        val parts=call.getURL().query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(setOf("query","fmt","limit"),parts.keys)
        assertEquals("recording:\"Na \\\"estrada\\\"\" AND artist:\"Lia\" AND release:\"Dia\"",
            URLDecoder.decode(parts.getValue("query"),"UTF-8"))
        assertEquals("Ouvira/${BuildConfig.VERSION_NAME} (https://github.com/RafaelADSdev/Ouvira)",call.sent["User-Agent"])
        assertEquals(setOf("User-Agent","Accept"),call.sent.keys)
        assertFalse(call.instanceFollowRedirects)
        assertTrue(call.closed)
        val item=found.single()
        assertEquals("Lia & Bia",item.artist)
        assertEquals(97,item.score)
        assertEquals(listOf("Dia","Coletânea"),item.releases.map { it.title })
        assertTrue(net.waits.isEmpty())
        net.online.search(MetadataTerms("Sol"),yes)
        assertEquals(listOf(1100L),net.waits)
    }

    @Test fun errorsAreReportedOnceAndNeverRetried() {
        for(status in listOf(301,404,429,500,503)) {
            val net=MetadataNet { MetadataFake(it,status,headers=mapOf("Location" to "https://example.com/")) }
            failure { net.online.search(MetadataTerms("Sol"),yes) }
            assertEquals(1,net.calls.size)
        }
        var opened=0
        val offline=MetadataOnline({ opened++;throw IOException("sem rede /segredo") },MetadataRateGate({ 0L },{}))
        assertFalse(failure { offline.search(MetadataTerms("Sol"),yes) }.contains("segredo"))
        assertEquals(1,opened)
        failure { MetadataNet { json(it,"<html>") }.online.search(MetadataTerms("Sol"),yes) }
        val large=MetadataNet { MetadataFake(it,200,ByteArray(METADATA_JSON_LIMIT+1)) }
        failure { large.online.search(MetadataTerms("Sol"),yes) }
    }

    @Test fun blockedProfilePrivateTermsAndRevocationStopTheRequest() {
        val net=MetadataNet { json(it) }
        failure { net.online.search(MetadataTerms("Sol")) { false } }
        failure { net.online.search(MetadataTerms("fulano@example.com"),yes) }
        failure { net.online.cover(METADATA_TEST_RELEASE) { false } }
        failure { net.online.cover("../segredo",yes) }
        assertTrue(net.calls.isEmpty())
        var checks=0
        failure { net.online.search(MetadataTerms("Sol")) { ++checks==1 } }
        assertEquals(2,checks)
        assertEquals(1,net.calls.size)
    }

    @Test fun coverFollowsOnlyArchiveRedirectsOverHttps()=runBlocking {
        val image=png()
        val item="mbid-$METADATA_TEST_RELEASE"
        val net=MetadataNet { url -> when(url.host) {
            "coverartarchive.org" -> MetadataFake(url,307,
                headers=mapOf("Location" to "http://archive.org/download/$item/front_thumb500.jpg"))
            "archive.org" -> MetadataFake(url,302,
                headers=mapOf("Location" to "https://ia800.us.archive.org/1/items/$item/front.jpg"))
            else -> MetadataFake(url,200,image,mapOf("Content-Type" to "image/png"))
        } }
        assertArrayEquals(image,net.online.cover(METADATA_TEST_RELEASE,yes))
        assertEquals("https://coverartarchive.org/release/$METADATA_TEST_RELEASE/front-500",
            net.calls.first().getURL().toString())
        assertEquals(listOf("https","https","https"),net.calls.map { it.getURL().protocol })
        assertTrue(net.calls.all { it.sent["User-Agent"]==METADATA_AGENT && !it.instanceFollowRedirects && it.closed })
    }

    @Test fun coverRejectsOutsideTargetsAndUnsafeContent() {
        val item="mbid-$METADATA_TEST_RELEASE"
        val base=URL("https://coverartarchive.org/release/$METADATA_TEST_RELEASE/front-500")
        listOf("https://example.com/$item/a.jpg","https://archive.org.example.com/$item/a.jpg",
            "https://examplearchive.org/$item/a.jpg","https://user@archive.org/download/$item/a.jpg",
            "https://archive.org:8443/download/$item/a.jpg","https://archive.org/details/outro",
            "https://archive.org/download/$item/../a.jpg","https://archive.org/download/$item/%2e%2e/a.jpg",
            "ftp://archive.org/download/$item/a.jpg","file:///sdcard/a.jpg").forEach {
            assertNull(it,metadataArchiveUrl(base,it))
        }
        val outside=MetadataNet { MetadataFake(it,307,headers=mapOf("Location" to "https://example.com/a.jpg")) }
        failure { outside.online.cover(METADATA_TEST_RELEASE,yes) }
        assertEquals(1,outside.calls.size)
        val loop=MetadataNet { MetadataFake(it,302,headers=mapOf("Location" to it.toString())) }
        failure { loop.online.cover(METADATA_TEST_RELEASE,yes) }
        assertEquals(6,loop.calls.size)
        fun rejects(body:ByteArray,type:String,extra:Map<String,String> = emptyMap()) {
            val net=MetadataNet { MetadataFake(it,200,body,mapOf("Content-Type" to type)+extra) }
            failure { net.online.cover(METADATA_TEST_RELEASE,yes) }
        }
        rejects(png(),"text/html")
        rejects(png(),"image/jpeg")
        rejects("<svg/>".toByteArray(),"image/png")
        rejects(png(2100,10),"image/png")
        rejects(png(),"image/png",mapOf("Content-Length" to "${METADATA_IMAGE_LIMIT+1}"))
        rejects(ByteArray(METADATA_IMAGE_LIMIT+1),"image/png")
    }
}
