@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.media3.common.MediaMetadata
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoverTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val song=Song("doc:drive","manual","Show","Artista desconhecido","Sem álbum",
        "Arquivos escolhidos","Show.mp3","audio/mpeg",remote="content://google/show",favorite=true)
    private fun picture()=ByteArrayOutputStream().also {
        Bitmap.createBitmap(1200,600,Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG,100,it)
    }.toByteArray()

    @Test fun remoteTrackGetsEmbeddedCoverAndArtist()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        val frame=androidx.media3.extractor.metadata.id3.ApicFrame("image/png","front",3,picture())
        app.files.playbackMetadata(song.id,MediaMetadata.Builder().setArtist("Bell Marques")
            .populateFromMetadata(androidx.media3.common.Metadata(frame)).build())
        val updated=app.dao.find(song.id)!!
        assertEquals("Bell Marques",updated.artist)
        assertTrue(updated.favorite)
        assertEquals("",updated.local)
        val image=BitmapFactory.decodeFile(updated.art)
        assertNotNull(image)
        assertTrue(image.width in 1..1024)
    }

    @Test fun chosenImageSurvivesPlaybackAndRescan()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        val file=java.io.File(app.cacheDir,"chosen.png").apply { writeBytes(picture()) }
        app.files.chooseCover(song.id,android.net.Uri.fromFile(file))
        val path=app.dao.find(song.id)!!.art
        file.delete()
        app.files.playbackMetadata(song.id,MediaMetadata.Builder().setArtworkData(picture(),3).build())
        app.dao.merge(song.copy(art="automatic.jpg"))
        assertEquals(path,app.dao.find(song.id)!!.art)
        assertNotNull(BitmapFactory.decodeFile(path))
    }

    @Test fun restoreReusesEmbeddedArtworkAndNeverDeletesChosenOriginal()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        app.files.playbackMetadata(song.id,MediaMetadata.Builder().setArtworkData(picture(),3).build())
        val embedded=app.dao.find(song.id)!!.art
        val file=java.io.File(app.cacheDir,"picked.png").apply { writeBytes(picture()) }
        app.files.chooseCover(song.id,android.net.Uri.fromFile(file))
        val custom=app.dao.find(song.id)!!
        assertFalse(app.files.restoreCover(song.id,"wrong"))
        assertTrue(app.files.restoreCover(song.id,custom.art))
        assertEquals(embedded,app.dao.find(song.id)!!.art)
        assertTrue(file.isFile)
        assertFalse(java.io.File(custom.art).exists())
        app.dao.merge(custom)
        assertEquals(embedded,app.dao.find(song.id)!!.art)
    }

    @Test fun editedTagsSurviveScansAndPlaybackAndRejectStaleChanges()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        val owner=app.profiles.active
        val tags=LocalTags("  Na estrada ","Lia","Dia")
        assertFalse(app.changeTags(owner,song,tags.copy(title=" ")))
        assertFalse(app.changeTags(owner,song,tags.copy(album="a".repeat(201))))
        assertTrue(app.changeTags(owner,song,tags))
        assertFalse(app.changeTags(owner,song,tags.copy(artist="Outra")))
        app.dao.merge(song.copy(lyrics="letra"))
        app.dao.updateTags(song.id,song.revision,"","Show","Drive","Disco","embedded.jpg")
        val after=app.dao.find(song.id)!!
        assertEquals("Na estrada",after.title)
        assertEquals("Lia",after.artist)
        assertEquals("Dia",after.album)
        assertEquals("embedded.jpg",after.art)
        assertEquals(song.title,after.originalTitle)
        assertTrue(app.changeTags(owner,after,tags.copy(title="Caminho")))
        app.dao.merge(song.copy(title="Outra versão",revision="2"))
        val changed=app.dao.find(song.id)!!
        assertEquals("Caminho",changed.title)
        assertTrue(app.changeTags(owner,changed,null))
        val restored=app.dao.find(song.id)!!
        assertEquals("Outra versão",restored.title)
        assertNull(restored.originalTitle)
        assertTrue(restored.favorite)
        app.dao.save(restored.copy(hidden=true))
        assertFalse(app.changeTags(owner,restored,tags))
    }

    @Test fun videoThumbnailBecomesASquareCoverWithoutBlackBars()=runBlocking(Dispatchers.IO) {
        val local=song.copy(id="doc:youtube",remote="",revision="7-1")
        app.dao.save(local)
        // A 4:3 thumbnail of a wide video: black bars above and below a blue picture.
        val thumb=Bitmap.createBitmap(640,480,Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.BLACK)
            for(y in 60 until 420) for(x in 0 until 640) setPixel(x,y,android.graphics.Color.BLUE)
        }
        val file=java.io.File(app.cacheDir,"cover.img").apply {
            outputStream().use { thumb.compress(Bitmap.CompressFormat.PNG,100,it) }
        }
        val path=requireNotNull(app.files.sideCover(local,file))
        val image=BitmapFactory.decodeFile(path)
        assertEquals(image.width,image.height)
        assertEquals(360,image.width)
        for((x,y) in listOf(0 to 0,359 to 0,0 to 359,359 to 359))
            assertTrue(android.graphics.Color.blue(image.getPixel(x,y))>200)
        app.dao.merge(local.copy(art=path))
        val picked=java.io.File(app.cacheDir,"picked-yt.png").apply { writeBytes(picture()) }
        app.files.chooseCover(local.id,android.net.Uri.fromFile(picked))
        assertTrue(app.files.restoreCover(local.id,app.dao.find(local.id)!!.art))
        assertEquals(path,app.dao.find(local.id)!!.art)
        assertNull(app.files.sideCover(local.copy(revision="8-2"),java.io.File(app.cacheDir,"missing.img")))
    }

    @Test fun missingOrInvalidPictureLeavesFallback()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        app.files.playbackMetadata(song.id,MediaMetadata.EMPTY)
        app.files.playbackMetadata(song.id,MediaMetadata.Builder().setArtworkData(byteArrayOf(1,2),3).build())
        assertEquals(song,app.dao.find(song.id))
    }
}
