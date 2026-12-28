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

    @Test fun upgradeFromPilotRetainsQueuePlaylistsAndHistory()=runBlocking(Dispatchers.IO) {
        val name="profile-migration.db"
        app.deleteDatabase(name)
        val schema=JSONObject(File("schemas/app.ouvira.LibraryDb/2.json").readText())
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
            old.execSQL("INSERT INTO checkpoint VALUES (1,?,2,135000,1,1)",arrayOf("a\nb\na"))
            old.execSQL("INSERT INTO listening VALUES ('a',1,20,12345)")
            old.version=2
        }
        val db=Room.databaseBuilder(app,LibraryDb::class.java,name).build()
        try {
            val dao=db.dao()
            assertEquals(queue,dao.checkpoint())
            assertEquals(queue.ids,dao.mix("Viagem")!!.ids)
            assertEquals(12345L,dao.listening().first().single().ms)
            assertTrue(dao.sessions().first().isEmpty())
            val session=SavedSession("road","Viagem",22L,queue)
            dao.saveSession(session)
            assertEquals(session,dao.sessions().first().single())
            dao.forgetSession(session.id)
            assertTrue(dao.sessions().first().isEmpty())
            assertEquals(queue,dao.checkpoint())
        } finally {db.close();app.deleteDatabase(name)}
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
