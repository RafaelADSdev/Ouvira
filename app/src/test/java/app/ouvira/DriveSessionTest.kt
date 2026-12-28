package app.ouvira

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class DriveSessionTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val first="one@example.invalid"
    private val second="two@example.invalid"
    private val calls=mutableListOf<Pair<Uri,String>>()
    private var status=200
    private val drive by lazy { Drive(app) { url->Reply(url) } }
    private val files by lazy { LibraryFiles(app,drive) }

    // The DataStore delegate outlives individual Robolectric activities.
    @org.junit.Before
    @org.junit.After
    fun resetSandbox()=runBlocking(Dispatchers.IO) {
        app.setDriveAccount("")
        app.db.clearAllTables()
    }

    // Only the wire responses are simulated. The real account store, pagination,
    // directory traversal and Room updates run against the test application.
    private inner class Reply(url:URL):HttpURLConnection(url) {
        override fun connect()=Unit
        override fun disconnect()=Unit
        override fun usingProxy()=false
        override fun getResponseCode():Int {
            assertEquals("www.googleapis.com",url.host)
            assertEquals("https",url.protocol)
            assertFalse(instanceFollowRedirects)
            calls.add(Uri.parse(url.toString()) to getRequestProperty("Authorization"))
            return status
        }
        override fun getInputStream():java.io.InputStream {
            val (uri,bearer)=calls.last()
            val owner=when(bearer){
                "Bearer first"->first
                "Bearer second"->second
                "Bearer missing"->""
                else->error("Unexpected authorization")
            }
            val q=uri.getQueryParameter("q").orEmpty()
            val response=when {
                uri.path=="/drive/v3/about"->"""{"user":{"emailAddress":"$owner"}}"""
                uri.getQueryParameter("pageToken")=="next+token/="->"""{"files":[
                    {"name":"Outros","mimeType":"application/vnd.google-apps.folder","id":"other"}]}"""
                q.startsWith("'root'")->"""{"nextPageToken":"next+token/=","files":[
                    {"name":"Músicas","mimeType":"application/vnd.google-apps.folder","id":"songs"},
                    {"name":"Ignore.mp3","mimeType":"audio/mpeg","id":"ignore"}]}"""
                q.startsWith("'songs'")->"""{"files":[
                    {"name":"Show","mimeType":"application/vnd.google-apps.folder","id":"sub"},
                    {"name":"Faixa.mp3","mimeType":"audio/mpeg","id":"same","size":"123"},
                    {"name":"Restrita.mp3","mimeType":"audio/mpeg","id":"blocked","capabilities":{"canDownload":false}}]}"""
                q.startsWith("'sub'")->"""{"files":[
                    {"name":"Ao vivo.flac","mimeType":"audio/flac","id":"live"}]}"""
                q.startsWith("'copies'")->"""{"files":[
                    {"name":"Show.mp3","mimeType":"audio/mpeg","id":"original","size":"123","md5Checksum":"0123456789abcdef0123456789abcdef"},
                    {"name":"Show.mp3","mimeType":"audio/mpeg","id":"copy","size":"123","md5Checksum":"0123456789abcdef0123456789abcdef"},
                    {"name":"Show.mp3","mimeType":"audio/mpeg","id":"other","size":"123","md5Checksum":"fedcba9876543210fedcba9876543210"}]}"""
                else->error("Unexpected Drive request")
            }
            return response.byteInputStream()
        }
    }

    @Test fun onlyRequestsReadAccessAndDoesNotPreselectAnOwner() {
        val request=drive.request()
        assertNull(request.account)
        assertEquals(listOf("https://www.googleapis.com/auth/drive.readonly"),
            request.requestedScopes.map { it.scopeUri })
        assertEquals(second,drive.request(second).account?.name)
    }

    @Test fun folderPickerPaginatesAndIndexesChosenTree()=runBlocking(Dispatchers.IO) {
        assertEquals(first,drive.connect("first"))
        assertEquals(listOf("songs","other"),drive.list(first,"root",true).map { it.id })
        assertTrue(calls[1].first.getQueryParameter("q")!!.contains("application/vnd.google-apps.folder"))
        files.addDriveFolder(first,"songs","Músicas")
        assertEquals(setOf("Músicas","Músicas/Show"),app.dao.catalog().map { it.folder }.toSet())
        assertEquals(2,app.dao.catalog().size)
        assertEquals(123L,app.dao.find("g:$first:same")!!.bytes)
        assertTrue(calls.all { it.second=="Bearer first" })
    }

    @Test fun noAccountChangeOrCrossAccountRequestsWhileConnected()=runBlocking(Dispatchers.IO) {
        drive.connect("first")
        assertTrue(runCatching { drive.connect("second") }.exceptionOrNull() is IOException)
        assertEquals(first,app.readOptions().driveAccount)
        val before=calls.size
        assertTrue(runCatching { drive.list(second,"root") }.exceptionOrNull() is IOException)
        assertTrue(runCatching { files.addDriveFolder(second,"songs","Músicas") }.exceptionOrNull() is IOException)
        assertEquals(before,calls.size)
        assertTrue(app.dao.sources().first().isEmpty())
        assertEquals("first",drive.token(first))
    }

    @Test fun syncingAgainKeepsOneDownloadedRecordingAndTheDifferentTake()=runBlocking(Dispatchers.IO) {
        drive.connect("first")
        files.addDriveFolder(first,"copies","Música")
        val original=app.dao.find("g:$first:original")!!
        app.dao.copyAt(original.id,"content://offline/show",original.revision,true,42)
        files.sync()
        val library=app.dao.catalog()
        assertEquals(setOf(original.id,"g:$first:other"),library.map {it.id}.toSet())
        assertEquals("content://offline/show",library.single { it.offline }.local)
        assertEquals(3,app.dao.from(original.source).size)
        assertTrue(calls.none { it.first.getQueryParameter("alt")=="media" })
    }

    @Test fun disconnectPreservesOfflineCopiesButDoesNotReuseOldFolders()=runBlocking(Dispatchers.IO) {
        drive.connect("first")
        files.addDriveFolder(first,"songs","Músicas")
        app.dao.copyAt("g:$first:live","content://local/copy","v1",true,123)
        app.dao.enqueue(listOf(Transfer("g:$first:same")))
        files.disconnectDrive()
        assertEquals("",app.readOptions().driveAccount)
        assertTrue(app.dao.transfers().first().isEmpty())
        assertTrue(app.dao.sources().first().isEmpty())
        assertEquals("content://local/copy",app.dao.catalog().single().local)
        drive.connect("second")
        assertTrue(runCatching { drive.token(first) }.exceptionOrNull() is IOException)
        files.addDriveFolder(second,"songs","Músicas")
        assertTrue(app.dao.find("g:$first:same")!!.hidden)
        assertFalse(app.dao.find("g:$second:same")!!.hidden)
        assertEquals("drive:$second:songs",app.dao.sources().first().single().id)
        assertEquals("Bearer second",calls.last().second)
    }

    @Test fun incompleteConsentDoesNotBindAccount()=runBlocking(Dispatchers.IO) {
        assertTrue(runCatching { drive.connect(null) }.exceptionOrNull() is IOException)
        assertTrue(calls.isEmpty())
        assertTrue(runCatching { drive.connect("missing") }.exceptionOrNull() is IOException)
        assertEquals("",app.readOptions().driveAccount)
    }

    @Test fun deniedAccessPreservesExistingLibrary()=runBlocking(Dispatchers.IO) {
        drive.connect("first")
        files.addDriveFolder(first,"songs","Músicas")
        val before=app.dao.catalog()
        status=403
        val failure=runCatching { drive.list(first,"root",true) }.exceptionOrNull()
        assertEquals(403,(failure as DriveAccessError).status)
        assertTrue(runCatching { files.sync() }.exceptionOrNull() is IOException)
        assertEquals(before,app.dao.catalog())
    }
}
