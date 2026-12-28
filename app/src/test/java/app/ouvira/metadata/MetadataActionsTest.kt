package app.ouvira

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MetadataActionsTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val song=Song("doc:cover","manual","Show","Artista desconhecido","Sem álbum",
        "Arquivos escolhidos","Show.mp3","audio/mpeg",remote="content://google/show")
    private fun picture()=ByteArrayOutputStream().also {
        Bitmap.createBitmap(500,500,Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG,100,it)
    }.toByteArray()

    @Test fun reviewedCoverIsReversibleAndStaleReviewsAreRejected()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        val owner=app.profiles.active
        assertTrue(app.applyMetadataCover(owner,song,picture()))
        val saved=app.dao.find(song.id)!!
        assertTrue(File(saved.art).name.startsWith("custom-"))
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("capa-") })
        assertFalse(app.applyMetadataCover(owner,song,picture()))
        assertEquals(saved.art,app.dao.find(song.id)!!.art)
        assertTrue(owner.files.restoreCover(song.id,saved.art))
        assertEquals("",app.dao.find(song.id)!!.art)
        assertFalse(app.applyMetadataCover(owner,song.copy(revision="antiga"),picture()))
    }

    @Test fun hiddenTracksAndOtherProfilesAreUnavailable()=runBlocking(Dispatchers.IO) {
        app.dao.save(song)
        val owner=app.profiles.active
        assertNotNull(app.metadataRow(owner,song.id,external=true))
        assertNull(app.metadataRow(ProfileLibrary(app,"outro"),song.id,external=false))
        app.dao.save(song.copy(hidden=true))
        assertNull(app.metadataRow(owner,song.id,external=false))
        assertFalse(app.applyMetadataCover(owner,song,picture()))
    }

    @Test fun protectedProfileNeverReachesExternalServices()=runBlocking(Dispatchers.IO) {
        val family=FamilyGate.store(app)
        assertEquals(FamilyPinOutcome.ACCEPTED,family.enroll(FAMILY_PRINCIPAL,"726405".toCharArray()).outcome)
        val child=app.profiles.create("Bia")
        app.profiles.activate(child).close()
        app.dao.save(song)
        val owner=app.profiles.active
        assertNotNull(app.metadataRow(owner,song.id,external=true))
        val editor=family.verify(child,"726405".toCharArray(),forEditing=true).editor!!
        assertTrue(family.update(editor) { it.copy(enabled=true).decide(song.id,FamilyDecision.ALLOW) })
        assertNull(app.metadataRow(owner,song.id,external=true))
        assertNotNull(app.metadataRow(owner,song.id,external=false))
        assertFalse(app.applyMetadataCover(owner,song,picture()))
        assertEquals("",app.dao.find(song.id)!!.art)
    }
}
