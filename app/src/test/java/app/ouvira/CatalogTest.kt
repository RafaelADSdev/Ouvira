package app.ouvira

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class CatalogTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private fun track(id:String)=Song(id,"folder","Faixa $id","Artista","Álbum","Pasta","$id.mp3","audio/mpeg",
        local="content://test/$id")
    @Test fun mixedDownloadsAndDuplicateNames() {
        runBlocking(Dispatchers.IO) {
            val a=track("a").copy(remote="drive-a",local="",revision="v1",fileName="mesmo.mp3")
            val b=a.copy(id="b",remote="drive-b")
            val dao=app.dao
            dao.merge(a);dao.merge(b)
            dao.enqueue(listOf(Transfer(a.id),Transfer(a.id),Transfer(b.id)))
            Assert.assertEquals(2,dao.transfers().first().size)
            dao.copyAt(a.id,"content://test/download-a","v1",true,42)
            dao.merge(a.copy(title="Renomeada"))
            Assert.assertTrue(dao.find("a")!!.fresh)
            Assert.assertFalse(dao.find("b")!!.offline)
            dao.merge(a.copy(revision="v2"))
            Assert.assertFalse(dao.find("a")!!.fresh)
            dao.forget("folder")
            Assert.assertEquals(listOf("a"),dao.catalog().map {it.id})
            Assert.assertTrue(dao.transfers().first().isEmpty())
        }
    }
    @Test fun catalogAndQueueSurviveReopen(){
        runBlocking(Dispatchers.IO) {
            fun open()=Room.databaseBuilder(app,LibraryDb::class.java,"library-test.db").build()
            val db=open()
            val q=Checkpoint(ids=listOf("2","1","3"),current=1,position=12345,shuffle=true,repeat=1)
            db.withTransaction {
                repeat(5000){db.dao().save(track(it.toString()))}
                db.dao().save(q)
                db.dao().save(Mix("Viagem",q.ids))
            }
            db.close()
            val restored=open()
            try {
                val rows=restored.dao().catalog()
                Assert.assertEquals(5000,rows.size)
                Assert.assertEquals(1,rows.count { "faixa 4999" in it.searchText })
                Assert.assertEquals(q,restored.dao().checkpoint())
                Assert.assertEquals(q.ids,restored.dao().mix("Viagem")!!.ids)
            } finally { restored.close() }
        }
    }
}
