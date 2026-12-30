package app.ouvira

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileBackupTest {
    private val local = Song("local-hidden-id","source","Aurora","Luz","Sol","secret-path","a.wav",
        "audio/wav", duration = 10000, favorite = true, count = 3, played = 84000)
    private val sound = PortableSound(LevelMode.TRACK, listOf(OutputTuning(EqPreset.ROCK, listOf(50), LevelMode.ALBUM), null, null))
    private val options = Options(skin = Skin.AMOLED, start = Section.LIKES, target = "content://secret-path",
        driveAccount = "name@example.test", fade = 8, eq = listOf(20,-10), delete = DeleteRule.REMOVE)
    private fun sample() = ProfileBackup(prepareLibraryBackup(LibraryIndex(listOf(local)), emptyList(),
        emptyList()).backup, options, sound, null)

    @Test fun onlyPortableFieldsLeaveTheDevice() {
        val bytes = sample().encode()
        val text = GZIPInputStream(bytes.inputStream()).use { it.readBytes().decodeToString() }
        for (value in listOf(local.id,local.folder,options.driveAccount,options.target)) assertFalse(text.contains(value))
        val read = ProfileBackup.decode(bytes)
        assertEquals(portableOptions(options), read.options)
        assertEquals(sound,read.sound)
        assertNull(read.history)
        val other = Options(target = "new-path", driveAccount = "different", wifi = false, delete = DeleteRule.ASK)
        val merged = portableOptions(read.options,other)
        assertEquals("new-path",merged.target)
        assertEquals("different",merged.driveAccount)
        assertEquals(DeleteRule.ASK,merged.delete)
        assertFalse(merged.wifi)
        assertEquals(Skin.AMOLED,merged.skin)
        assertEquals(8,merged.fade)
    }

    @Test fun rejectsCorruptOrOversizedFilesAndUnknownOptions() {
        val bytes = sample().encode()
        assertThrows(Exception::class.java) { ProfileBackup.decode(bytes.copyOf(bytes.size-5)) }
        assertThrows(Exception::class.java) { ProfileBackup.decode(ByteArray(DRIVE_BACKUP_LIMIT+1)) }
        assertThrows(Exception::class.java) { ProfileBackup.decode(sample().copy(options=Options(fade=130)).encode()) }
    }

    @Test fun djVotesUseBackupPositionsAndOmitUnavailableTracks() {
        val dj = PortableDj.capture(LibraryIndex(listOf(local)),
            DjTaste(boosted=setOf(local.id),hidden=setOf("hidden-track"),discovery=73))
        val data = ProfileBackup.decode(sample().copy(dj=dj).encode())
        assertEquals(PortableDj(73,listOf(0),emptyList()),data.dj)
        assertThrows(Exception::class.java) {
            ProfileBackup.decode(sample().copy(dj=dj.copy(hide=listOf(0))).encode())
        }
    }

    @Test fun restoresOnlyMatchedSongsAndNeverDoublesHistory() = runBlocking(Dispatchers.IO) {
        val app = ApplicationProvider.getApplicationContext<Ouvira>()
        val dao = app.dao
        app.db.clearAllTables()
        val profile = app.profiles.active
        val store = LibraryBackupStore(app,profile)
        dao.save(local)
        dao.record(listOf(Listening(local.id,20000,12,5000)))
        dao.save(Checkpoint(ids=listOf(local.id,local.id), current=1, position=800L, shuffle=false, repeat=0))
        assertNull(store.googleBackup(false).history)
        val data = ProfileBackup.decode(store.googleBackup(true).encode())
        app.db.clearAllTables()
        val replacement = local.copy(id="new",count=0,played=0,favorite=false)
        dao.save(replacement)
        repeat(2) {
            val preview = store.preview(data.library)
            val result = profile.privacy.mergeBackup(profile.privacy.generation) { store.restore(preview,data.history) }
            assertTrue(result is LibraryBackupRestore.Applied)
        }
        assertTrue(dao.find("new")!!.favorite)
        assertEquals(3,dao.find("new")!!.count)
        assertEquals(listOf(Listening("new",20000,12,5000)),dao.listening().first())
        assertEquals(listOf("new","new"),dao.sessions().first().single().queue.ids)
        assertNull(dao.checkpoint())
    }

    @Test fun driveUsesOnlyAppDataAndRefusesRedirects() {
        val bytes = sample().encode()
        val opened = mutableListOf<Fake>()
        val drive = GoogleBackupDrive("test") { url ->
            val reply = when {
                url.path.endsWith("/about") -> """{"user":{"emailAddress":"a@example.test"}}""".encodeToByteArray()
                url.path.startsWith("/upload/") -> """{"id":"abc","size":"${bytes.size}"}""".encodeToByteArray()
                url.path.endsWith("/files") -> """{"files":[{"id":"abc","createdTime":"2026-12-01T10:30:00Z"}]}""".encodeToByteArray()
                else -> bytes
            }
            Fake(url,200,reply).also { opened.add(it) }
        }
        assertEquals("a@example.test",drive.account())
        drive.upload(bytes)
        assertTrue(opened.last().output.toString("ISO-8859-1").contains("appDataFolder"))
        val file = drive.list().single()
        assertTrue(opened.last().url.query.contains("spaces=appDataFolder"))
        assertEquals(sample().library,drive.download(file).library)
        assertTrue(opened.all { it.url.host == "www.googleapis.com" && !it.instanceFollowRedirects && it.closed })
        assertThrows(Exception::class.java) { drive.download(file.copy(id="../invalid")) }
        val redirected = GoogleBackupDrive("test") { Fake(it,302,bytes) }
        assertThrows(LibraryBackupException::class.java) { redirected.list() }
    }

    private class Fake(url:URL,val status:Int,val body:ByteArray):HttpsURLConnection(url) {
        var closed=false
        val output=ByteArrayOutputStream()
        override fun connect()=error("offline")
        override fun disconnect(){ closed=true }
        override fun usingProxy()=false
        override fun getResponseCode()=status
        override fun getCipherSuite()=""
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate>?=null
        override fun getInputStream()=body.inputStream()
        override fun getOutputStream()=output
    }
}
