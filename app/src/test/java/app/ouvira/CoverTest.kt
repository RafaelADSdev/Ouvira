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

    @Test fun missingOrInvalidPictureLeavesFallback()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        app.files.playbackMetadata(song.id,MediaMetadata.EMPTY)
        app.files.playbackMetadata(song.id,MediaMetadata.Builder().setArtworkData(byteArrayOf(1,2),3).build())
        assertEquals(song,app.dao.find(song.id))
    }
}
