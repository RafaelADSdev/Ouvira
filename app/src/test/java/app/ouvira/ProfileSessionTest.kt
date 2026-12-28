package app.ouvira

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class ProfileSessionTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val queue=Checkpoint(ids=listOf("a","b","a"),current=2,position=135000L,shuffle=true,repeat=1)

    @Test fun upgradeFromPilotRetainsQueuePlaylistsAndHistory() = verifyUpgrade(2)
    @Test fun upgradeFrom026KeepsSessionsAndSupportsOfflineQueues() = verifyUpgrade(3)

    @Test fun upgradeFrom040KeepsSessionsAndOriginalTags() = verifyUpgrade(4)

    private fun verifyUpgrade(version:Int)=runBlocking(Dispatchers.IO) {
        val name="profile-migration.db"
        app.deleteDatabase(name)
        val schema=JSONObject(File("schemas/app.ouvira.LibraryDb/$version.json").readText())
            .getJSONObject("database").getJSONArray("entities")
        app.openOrCreateDatabase(name,0,null).use { old->
            repeat(schema.length()){i->
                val entity=schema.getJSONObject(i)
                fun create(obj:JSONObject) {
                    old.execSQL(obj.getString("createSql").replace("\${TABLE_NAME}",entity.getString("tableName")))
                }
                create(entity)
                entity.optJSONArray("indices")?.let { indices->repeat(indices.length()){create(indices.getJSONObject(it))} }
            }
            old.execSQL("INSERT INTO mix VALUES ('Viagem',?)",arrayOf("a\nb\na"))
            old.execSQL("INSERT INTO checkpoint (key,ids,current,position,shuffle,repeat) VALUES (1,?,2,135000,1,1)",arrayOf("a\nb\na"))
            old.execSQL("INSERT INTO listening VALUES ('a',1,20,12345)")
            if(version>=3)old.execSQL("INSERT INTO saved_sessions (id,name,savedAt,key,ids,current,position,shuffle,repeat) VALUES ('saved','Anterior',1,1,?,2,135000,1,1)",arrayOf("a\nb\na"))
            if(version==4) old.execSQL("""INSERT INTO songs VALUES
                ('a','manual','Sol','Lia','Dia','','Sol.mp3','audio/mpeg',3000,'','','','','',-1,1,1,7,1,'',0,0,0,-1)""")
            old.version=version
        }
        val db=Room.databaseBuilder(app,LibraryDb::class.java,name).build()
        try {
            val dao=db.dao()
            assertEquals(queue,dao.checkpoint())
            if(version==4) {
                val before=dao.find("a")!!
                assertTrue(before.favorite)
                assertNull(before.originalTitle)
                assertEquals(1,dao.editTags("a","Luz","Lia","Dia"))
                assertEquals("Sol",dao.find("a")!!.originalTitle)
                assertEquals(1,dao.resetTags("a"))
                assertEquals(before,dao.find("a"))
            }
            assertEquals(queue.ids,dao.mix("Viagem")!!.ids)
            assertEquals(12345L,dao.listening().first().single().ms)
            if(version>=3) {
                assertEquals(queue,dao.sessions().first().single().queue)
                dao.forgetSession("saved")
                val travel=queue.copy(localOnlyIds=listOf("a"))
                dao.save(travel)
                assertEquals(travel,dao.checkpoint())
                dao.save(queue)
            }
            assertTrue(dao.sessions().first().isEmpty())
            val session=SavedSession("road","Viagem",22L,queue)
            dao.saveSession(session)
            assertEquals(session,dao.sessions().first().single())
            dao.forgetSession(session.id)
            assertTrue(dao.sessions().first().isEmpty())
            assertEquals(queue,dao.checkpoint())
        } finally {db.close();app.deleteDatabase(name)}
    }

    @Test fun travelPlaybackNeverReplacesMissingFileWithDrive()=runBlocking(Dispatchers.IO) {
        val profile=app.profiles.active
        val copy=File.createTempFile("travel",".test",app.cacheDir)
        try {
            copy.writeText("local")
            val song=Song("test","manual","Teste","Banda","Álbum","Pasta","a.mp3","audio/mpeg",
                local=android.net.Uri.fromFile(copy).toString(),remote="cloud")
            app.dao.save(song)
            val tagged=travelRequest(song,profile)
            val item=app.travelPlayback(listOf(tagged))!!.single()
            assertEquals(profile.id,item.travelOwner)
            val restored=restoreQueue(app,queue.copy(ids=listOf(song.id),current=0,localOnlyIds=listOf(song.id)))
            val uri=restored.mediaItems.single().localConfiguration!!.uri
            assertEquals(song.local,app.travelPlaybackUri(uri,song).toString())
            assertNull(app.travelPlaybackUri(song.item(app).localConfiguration!!.uri,song))
            assertTrue(copy.delete())
            assertTrue(app.travelPlayback(listOf(tagged))!!.isEmpty())
            assertThrows(java.io.IOException::class.java){ app.travelPlaybackUri(uri,song) }
            Unit
        } finally {copy.delete()}
    }

    @Test fun profileSwitchPreservesIndependentLibrariesAndSettings()=runBlocking(Dispatchers.IO) {
        val profiles=app.profiles
        val first=profiles.active.id
        val other=profiles.create("Estudo")
        app.dao.saveSession(SavedSession("id","Minha fila",10,queue))
        app.dao.save(Mix("Favoritas",queue.ids))
        app.dao.record(listOf(Listening("a",0,10,600)))
        app.setDriveAccount("primary@example.invalid")
        profiles.activate(other).close()
        assertTrue(app.dao.sessions().first().isEmpty())
        assertNull(app.dao.mix("Favoritas"))
        assertTrue(app.dao.listening().first().isEmpty())
        assertEquals("",app.readOptions().driveAccount)
        app.dao.save(Mix("Favoritas",listOf("b")))
        profiles.activate(first).close()
        assertEquals("primary@example.invalid",app.readOptions().driveAccount)
        assertEquals(queue.ids,app.dao.mix("Favoritas")!!.ids)
        assertEquals(queue,app.dao.sessions().first().single().queue)
    }
}
