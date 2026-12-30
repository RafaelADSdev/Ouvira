package app.ouvira

import androidx.room.Room
import app.ouvira.access.AccessState
import app.ouvira.access.SourceBlock
import app.ouvira.access.AccessAction
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class LibraryIndexTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val account="one@example.invalid"
    private val digest="0123456789abcdef0123456789abcdef"
    private val cloud=Song("g:$account:a","drive:$account:folder","Show","Google Drive",
        "Sem álbum","Música","Show.mp3","audio/mpeg",remote="a",bytes=1200,revision=digest,added=1)
    private val downloaded=cloud.copy(id="g:$account:b",remote="b",added=2,managed=true,
        local="content://files/tree/root%3AMusic/document/root%3AMusic%2FShow.mp3",
        savedRevision=digest,duration=25000,checksum=42)

    @Test fun accessIsCheckedBeforeDeduplicationAndAgainForDownloads() {
        val local=downloaded.copy(source="drive:$account:blocked")
        val rows=listOf(cloud,local)
        val state=AccessState(blocks=listOf(
            SourceBlock("b",local.source,profile="guest",until=20),
            SourceBlock("d",cloud.source,profile="guest",action=AccessAction.OFFLINE)
        ))
        val guest=state.personalIndex(rows,"guest",10)
        assertEquals(cloud.id,guest.songs.single().id)
        assertNull(guest.byId[local.id])
        assertFalse(state.permits("guest",cloud,10,true))
        assertTrue(state.permits("guest",cloud,10))
        assertEquals(local.id,state.personalIndex(rows,"local",10).songs.single().id)
        assertEquals(local.id,state.personalIndex(rows,"guest",20).songs.single().id)
    }

    @Test fun onlyConfirmedCopiesOfTheSameAccountAreCombined() {
        val variants=listOf(
            cloud.copy(id="other-owner",source="drive:two@example.invalid:folder"),
            cloud.copy(id="other-length",remote="len",bytes=1201),
            cloud.copy(id="other-take",remote="take",revision="a".repeat(32)),
            cloud.copy(id="v1",remote="first",revision="1"),
            cloud.copy(id="v2",remote="second",revision="1"),
            cloud.copy(id="unknown",remote="unknown",bytes=-1),
            downloaded.copy(id="stale",remote="old",savedRevision="old",local="content://files/old")
        )
        val index=LibraryIndex(variants+cloud+downloaded)
        assertEquals(variants.map { it.id }+downloaded.id,index.songs.map { it.id })
        assertEquals(downloaded.local,index.byId.getValue(cloud.id).local)
        assertEquals(downloaded.id,LibraryIndex(listOf(downloaded,cloud)).songs.single().id)
        assertEquals(2,LibraryIndex(listOf(cloud,downloaded.copy(bytes=-1))).songs.size)
    }

    @Test fun oneFileReachedByParentTreeAndDocumentPickerKeepsItsDownload() {
        fun local(id:String,uri:String)=cloud.copy(id=id,source="manual",remote="",local=uri)
        val direct=local("direct","content://files/document/root%3AMusic%2FShow.mp3")
        val parent=local("parent","content://files/tree/root/document/root%3AMusic%2FShow.mp3")
        val other=local("other","content://other/document/root%3AMusic%2FShow.mp3")
        val index=LibraryIndex(listOf(direct,parent,other,downloaded))
        assertEquals(setOf(downloaded.id,other.id),index.songs.map { it.id }.toSet())
        assertEquals(downloaded.local,index.byId.getValue(parent.id).local)
        assertEquals(downloaded.id,index.byId.getValue(direct.id).id)
    }

    @Test fun existingPlaylistsFavoritesHistoryAndSavedPositionResolveToTheDownload()=runBlocking(Dispatchers.IO) {
        val dao=app.dao
        dao.save(cloud.copy(favorite=true,art="/covers/custom-a.jpg",count=3,played=99))
        dao.save(downloaded.copy(count=2))
        val other=cloud.copy(id="other",remote="other",revision="e".repeat(32),title="Outra")
        dao.save(other)
        val ids=listOf(other.id,downloaded.id,cloud.id)
        val q=Checkpoint(ids=ids,current=2,position=12100,shuffle=true,repeat=0)
        dao.save(q)
        dao.save(Mix("Viagem",ids))
        val library=dao.library()
        val shown=library.byId.getValue(cloud.id)
        assertEquals(downloaded.id,shown.id)
        assertTrue(shown.favorite)
        assertEquals(5,shown.count)
        assertEquals(99L,shown.played)
        assertEquals("/covers/custom-a.jpg",shown.art)
        val data=listOf(Listening(cloud.id,1,6,4000),Listening(downloaded.id,1,7,6000))
        assertEquals(10000L,report(data,library.byId,PeriodFilter.ALL,LocalDate.now()).tracks.single().ms)
        val times=data.map { TrackTime(it.song,it.ms) }+TrackTime(other.id,7000)
        assertEquals(listOf(downloaded.id,other.id),library.annualTop(times))
        val restored=restoreQueue(app,q)
        assertEquals(listOf(other.id,downloaded.id),restored.mediaItems.map { it.mediaId })
        assertEquals(1,restored.startIndex)
        assertEquals(q.position,restored.startPositionMs)
        val car=CarLibrary(app,library)
        val listId="list/"+shortId("Viagem")
        val picked=car.children(listId).single { it.mediaMetadata.title=="Show" }
        assertEquals(listOf(other.id,downloaded.id),car.select(picked,true).songs.map { it.id })
        assertEquals(1,car.search("Show").size)
        val resume=car.children("HOME").first()
        assertEquals(library.resume(q),car.select(resume,true))
        dao.save(Mix("Outra lista",listOf(cloud.id)))
        dao.edit("Outra lista") { it+other.id }
        assertEquals(listOf(cloud.id,other.id),dao.mix("Outra lista")!!.ids)
        assertEquals(listOf(downloaded.id,other.id),library.ids(dao.mix("Outra lista")!!.ids))
        dao.edit("Viagem") { it-downloaded.id }
        assertEquals(listOf(other.id),dao.mix("Viagem")!!.ids)
        dao.like(downloaded.id)
        assertFalse(dao.library().byId.getValue(cloud.id).favorite)
        assertEquals(42L,dao.find(downloaded.id)!!.checksum)
        assertEquals(3,dao.from(cloud.source).size)
    }

    @Test fun androidAutoSelectsSecondOccurrenceOfRestoredSong()=runBlocking(Dispatchers.IO) {
        val b=cloud.copy(id="b",title="Outra",remote="b",revision="b".repeat(32))
        app.dao.save(cloud)
        app.dao.save(b)
        app.dao.save(Mix("Estrada",listOf(cloud.id,b.id,cloud.id)))
        val car=CarLibrary(app,app.dao.library())
        val picks=car.children("list/"+shortId("Estrada")).filter { it.mediaId.startsWith("pick/") }
        assertEquals(3,picks.map { it.mediaId }.distinct().size)
        assertEquals(2,car.select(car.item(picks.last().mediaId)!!,true).index)
    }

    @Test fun restoredPlaylistsKeepRepeatedOccurrencesAndDeduplicateSourceAliases() {
        val index=LibraryIndex(listOf(cloud,downloaded))
        val stored=listOf(cloud.id,downloaded.id,"other",cloud.id)
        assertEquals(listOf(downloaded.id,"other",downloaded.id),index.playlistIds(stored))
        assertEquals(stored+"added",index.edit(stored){it+"added"})
        assertEquals(stored,index.edit(stored){it+cloud.id})
        assertEquals(listOf("added"),index.edit(emptyList()){listOf("added","added")})
        assertEquals(listOf(downloaded.id,downloaded.id),index.playlistIds(index.edit(stored){it-"other"}))
    }

    @Test fun batchAppendKeepsExistingOrderAndSkipsAliasesAndUnavailableTracks()=runBlocking(Dispatchers.IO) {
        val dao=app.dao
        val first=cloud.copy(id="first",title="Primeira",revision="a".repeat(32))
        val second=cloud.copy(id="second",title="Segunda",revision="b".repeat(32))
        listOf(cloud,downloaded,first,second).forEach { dao.save(it) }
        val stored=listOf(cloud.id,cloud.id)
        dao.save(Mix("Seleção",stored))

        val picked=listOf(second.id,downloaded.id,first.id,second.id,"gone")
        assertEquals(2,dao.appendToMix("Seleção",picked))
        assertEquals(stored+listOf(second.id,first.id),dao.mix("Seleção")!!.ids)
        assertEquals(0,dao.appendToMix("Seleção",picked))

        dao.save(Mix("Outra seleção"))
        assertEquals(1,dao.appendToMix("Outra seleção",listOf(cloud.id,downloaded.id)))
        assertEquals(listOf(cloud.id),dao.mix("Outra seleção")!!.ids)

        dao.deleteMix("Seleção")
        assertNull(dao.appendToMix("Seleção",picked))
        assertNull(dao.mix("Seleção"))
    }

    @Test fun sameIdAddedTwiceIntentionallyCanStillRepeat() {
        val q=Checkpoint(ids=listOf("gone",cloud.id,downloaded.id,cloud.id),current=3,
            position=13000,shuffle=false,repeat=0)
        val queue=LibraryIndex(listOf(cloud,downloaded)).resume(q)
        assertEquals(listOf(downloaded.id,downloaded.id),queue.songs.map { it.id })
        assertEquals(1,queue.index)
        assertEquals(q.position,queue.position)
    }

    @Test fun reopeningAnExistingLibraryNeedsNoRescanOrRedownload()=runBlocking(Dispatchers.IO) {
        val name="offline-copies.db"
        fun open()=Room.databaseBuilder(app,LibraryDb::class.java,name).build()
        val ids=List(133) { "g:$account:online-$it" }
        val copies=List(133) { "g:$account:download-$it" }
        val saved=Checkpoint(ids=ids+copies,current=99,position=123456,shuffle=false,repeat=0)
        app.deleteDatabase(name)
        try {
            val old=open()
            try {
                old.withTransaction {
                    ids.forEachIndexed { i,id ->
                        val version=i.toString(16).padStart(32,'0')
                        val row=cloud.copy(id=id,remote="online-$i",revision=version,title="Show $i")
                        old.dao().save(row)
                        val copy=row.copy(id=copies[i],remote="download-$i")
                        old.dao().save(copy)
                        old.dao().copyAt(copy.id,"content://files/$i",version,true,i.toLong())
                    }
                    old.dao().save(saved)
                    old.dao().save(Mix("Viagem",ids))
                }
            } finally { old.close() }
            val db=open()
            try {
                val dao=db.dao()
                val library=dao.library()
                assertEquals(266,dao.visibleRows().size)
                assertEquals(133,library.songs.size)
                assertTrue(library.songs.all { it.fresh })
                assertEquals(copies,library.ids(dao.mix("Viagem")!!.ids))
                val resumed=library.resume(dao.checkpoint()!!)
                assertEquals(copies,resumed.songs.map { it.id })
                assertEquals(99,resumed.index)
                assertEquals(saved.position,resumed.position)
                assertTrue(library.downloadIds(dao.visibleRows(),true).isEmpty())
                assertEquals(133,dao.downloads().size)
            } finally { db.close() }
        } finally { app.deleteDatabase(name) }
    }

    @Test fun automaticManualAndAlreadyPendingDownloadsReuseTheSavedFile()=runBlocking(Dispatchers.IO) {
        val dao=app.dao
        val second=downloaded.copy(local="",savedRevision="",managed=false)
        dao.save(cloud)
        dao.save(second)
        val requests=listOf(second,cloud)
        assertEquals(listOf(cloud.id),dao.library().downloadIds(requests,true))
        assertNotNull(dao.pendingDownload(cloud.id))
        dao.copyAt(second.id,downloaded.local,digest,true,42)
        assertTrue(dao.library().downloadIds(requests,false).isEmpty())
        assertTrue(dao.library().downloadIds(requests,true).isEmpty())
        assertNull(dao.pendingDownload(cloud.id))
        dao.copyAt(second.id,"","",false)
        assertNotNull(dao.pendingDownload(cloud.id))
        assertEquals(1,dao.catalog().size)
    }
}
