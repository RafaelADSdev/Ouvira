package app.ouvira

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Install real historical DDL before Room ever opens the file. Never use destructive fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LibraryUpgradeTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun firstPilot() = exercise(1)
    @Test fun withListening() = exercise(2)
    @Test fun withSessions() = exercise(3)
    @Test fun withTrackEdits() = exercise(4)
    @Test fun withOfflineQueue() = exercise(5)
    @Test fun withPersonalDownloads() = exercise(6)
    @Test fun currentWithPlaylistDownloads() = exercise(7)

    private fun exercise(version: Int) = runBlocking(Dispatchers.IO) {
        val file = "upgrade-fixture-$version.db"
        val schema = JSONObject(File("schemas/app.ouvira.LibraryDb/$version.json").readText()).getJSONObject("database")
        val oldTables = schema.getJSONArray("entities")
        val ids = listOf("a", "b", "a")
        val stored = ids.joinToString("\n")
        val offline = oldTables.toString().contains("localOnlyIds")
        val edited = oldTables.toString().contains("originalTitle")
        context.openOrCreateDatabase(file, Context.MODE_PRIVATE, null).use { db ->
            for (index in 0 until oldTables.length()) {
                val table = oldTables.getJSONObject(index)
                fun execute(sql: String) = db.execSQL(sql.replace("\${TABLE_NAME}", table.getString("tableName")))
                execute(table.getString("createSql"))
                val indices = table.optJSONArray("indices") ?: continue
                for (i in 0 until indices.length()) execute(indices.getJSONObject(i).getString("createSql"))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO sources VALUES ('src','Faixas','',0)")
            for (id in listOf("a","b")) db.execSQL("""
                INSERT INTO songs (id,source,title,artist,album,folder,fileName,mime,duration,art,lyrics,
                    local,remote,revision,bytes,added,favorite,count,played,savedRevision,trashed,managed,hidden,checksum)
                VALUES (?, 'src', ?, 'Lia', '', '', ?, 'audio/mpeg', 80000, '', '', ?, '', '', 900, 1, 1, 3, 9, '', 0, 0, 0, -1)
            """, arrayOf(id,id,"$id.mp3","content://fixture/$id"))
            if (edited) db.execSQL("UPDATE songs SET originalTitle='Brisa' WHERE id='a'")
            db.execSQL("INSERT INTO mix VALUES ('Manhã',?)",arrayOf(stored))
            db.execSQL("INSERT INTO checkpoint (key,ids,current,position,shuffle,repeat) VALUES (1,?,2,34567,1,2)",arrayOf(stored))
            if (offline) db.execSQL("UPDATE checkpoint SET localOnlyIds='a'")
            db.execSQL("INSERT INTO transfers VALUES ('b','',123)")
            if (version >= 2) db.execSQL("INSERT INTO listening (song,day,hour,ms) VALUES ('a',2,8,42000)")
            if (version >= 3) db.execSQL("INSERT INTO saved_sessions (id,name,savedAt,key,ids,current,position,shuffle,repeat) VALUES ('s','Viagem',7,1,?,1,111,0,0)",arrayOf(stored))
            db.version = version
        }
        // The second open also checks the identity hash written by the migration.
        repeat(2) {
            val db = Room.databaseBuilder(context, LibraryDb::class.java, file).build()
            try {
                val dao = db.dao()
                val song = requireNotNull(dao.find("a"))
                assertTrue(song.favorite && song.offline)
                assertEquals(if (edited) "Brisa" else null, song.originalTitle)
                assertEquals("content://fixture/a", song.local)
                assertEquals("Faixas",dao.sources().first().single().name)
                assertEquals(ids, dao.mix("Manhã")?.ids)
                assertEquals(Checkpoint(ids=ids,current=2,position=34567,shuffle=true,repeat=2,
                    localOnlyIds=if(offline) listOf("a") else emptyList()), dao.checkpoint())
                assertEquals(Transfer("b","",123), dao.next())
                assertTrue(dao.personalQueue().first().isEmpty())
                assertEquals(if (version >= 2) 42000L else 0L, dao.listening().first().sumOf { it.ms })
                val sessions = dao.sessions().first()
                if (version >= 3) assertEquals(ids,sessions.single().queue.ids) else assertTrue(sessions.isEmpty())
            } finally { db.close() }
        }
    }
}
