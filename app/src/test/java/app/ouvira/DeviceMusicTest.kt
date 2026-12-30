package app.ouvira

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore.Audio.Media
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class DeviceMusicTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()
    private val source=Source("device:music","Music")
    private val name="Lia - Estrada (Legendado).mp3"

    @Test fun oneRecordingThroughMediaStoreAndTwoPickersKeepsEditsAndArtwork() {
        val media=Song("media:9",source.id,"Estrada","Lia","Disco","Music",name,"audio/mpeg",
            local="content://media/external_primary/audio/media/9",art="cover.jpg",added=10)
        val doc=media.copy(id="doc:7",source="manual",title="Título escolhido",originalTitle="Estrada",
            local="content://com.android.externalstorage.documents/document/primary%3AMusic%2F"+Uri.encode(name),
            art="",added=15,favorite=true)
        val picked=doc.copy(id="doc:8",originalTitle=null,local="content://com.android.providers.media.documents/document/audio%3A9")
        val other=media.copy(id="media:10",folder="Music/Banda",local="content://media/external_primary/audio/media/10")
        val index=LibraryIndex(listOf(media,doc,picked,other))
        assertEquals(2,index.songs.size)
        assertEquals(listOf(doc.id,other.id),index.playlistIds(listOf(doc.id,media.id,picked.id,other.id)))
        val merged=index.byId.getValue(media.id)
        assertEquals("Título escolhido",merged.title)
        assertEquals("cover.jpg",merged.art)
        assertTrue(merged.favorite)
    }

    @Test fun repairsOldLibraryWithoutOverwritingManualEdits()=runBlocking(Dispatchers.IO) {
        val old=Song("doc:1","manual","Legendado)","Artista desconhecido","Sem álbum",
            "Arquivos escolhidos",name,"audio/mpeg",local="content://missing/1",duration=215000,favorite=true)
        app.dao.save(old)
        val edited=old.copy(id="doc:2",originalTitle="Outro")
        app.dao.save(edited)
        app.files.repairLocalTitles()
        assertEquals(old.copy(title="Estrada",artist="Lia"),app.dao.find(old.id))
        assertEquals(edited,app.dao.find(edited.id))
    }

    @Test fun repairsPreviouslyImportedTrackEvenWithoutReadableTags() {
        val old=Song("doc:1","manual","Legendado)","Artista desconhecido","Sem álbum",
            "Arquivos escolhidos",name,"audio/mpeg",local="content://missing/1",duration=215000)
        assertEquals(old.copy(title="Estrada",artist="Lia"),app.files.metadata(old))
    }

    @Test fun embeddedTagsOverrideTheDownloadNameAndSupportAlbumArtist() {
        val uri=Uri.parse("content://media/external_primary/audio/media/18")
        val source=DataSource.toDataSource(app,uri)
        val item=Song("media:18",deviceMusic.id,"Legendado)","Artista desconhecido","Sem álbum",
            "Music",name,"audio/mpeg",local=uri.toString())
        ShadowMediaMetadataRetriever.addMetadata(source,MediaMetadataRetriever.METADATA_KEY_TITLE,"Noite")
        ShadowMediaMetadataRetriever.addMetadata(source,MediaMetadataRetriever.METADATA_KEY_ARTIST,"<unknown>")
        ShadowMediaMetadataRetriever.addMetadata(source,MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,"Banda")
        ShadowMediaMetadataRetriever.addMetadata(source,MediaMetadataRetriever.METADATA_KEY_ALBUM,"Ao vivo")
        val expected=item.copy(title="Noite",artist="Banda",album="Ao vivo")
        assertEquals(expected,app.files.metadata(item))
        ShadowMediaMetadataRetriever.addMetadata(source,MediaMetadataRetriever.METADATA_KEY_ARTIST,"Convidada")
        assertEquals(expected.copy(artist="Convidada"),app.files.metadata(item))
    }

    @Test fun receivesAnotherScanWhenADownloadIsPublished()=runBlocking {
        val resolver=app.contentResolver
        var changes=0
        withTimeout(4000) {
            resolver.musicChanges().take(2).collect {
                if(++changes==1) resolver.notifyChange(Uri.withAppendedPath(Media.EXTERNAL_CONTENT_URI,"42"),null)
            }
        }
        assertEquals(2,changes)
    }

    @Test @Config(sdk=[28,34])
    fun discoversMusicAndSubfoldersWithoutImportingOtherAudio()=runBlocking(Dispatchers.IO) {
        val modern=android.os.Build.VERSION.SDK_INT>=29
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED)
        assertEquals(if(modern) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE,audioPermission)
        shadowOf(app).grantPermissions(audioPermission)
        val provider=object:ContentProvider() {
            var present=true
            override fun onCreate()=true
            override fun getType(uri:Uri)="audio/mpeg"
            override fun insert(uri:Uri,values:ContentValues?)=null
            override fun update(uri:Uri,values:ContentValues?,s:String?,a:Array<out String>?)=0
            override fun delete(uri:Uri,s:String?,a:Array<out String>?)=0
            override fun query(uri:Uri,p:Array<out String>?,s:String?,a:Array<out String>?,o:String?)=
                MatrixCursor(requireNotNull(p)).apply {
                    if(present) listOf("Music/","Music/Banda/","Music2/","Recordings/","Music/","Music/").forEachIndexed { i,path ->
                        if(!modern && i>=4) return@forEachIndexed
                        addRow(columnNames.map { when(it) {
                            Media._ID -> i+1
                            Media.RELATIVE_PATH -> path
                            Media.DATA -> android.os.Environment.getExternalStorageDirectory().absolutePath+"/"+path+name
                            Media.DISPLAY_NAME -> name
                            Media.MIME_TYPE -> "audio/mpeg"
                            Media.TITLE -> "Legendado)"
                            Media.ARTIST -> "<unknown>"
                            Media.SIZE -> 1500000
                            Media.DATE_MODIFIED -> 1234
                            Media.DURATION -> 215000
                            Media.IS_PENDING -> if(i==4) 1 else 0
                            Media.IS_TRASHED -> if(i==5) 1 else 0
                            else -> null
                        } })
                    }
                }
        }
        provider.attachInfo(app,ProviderInfo().apply { authority="media" })
        ShadowContentResolver.registerProviderInternal("media",provider)
        app.dao.save(source)
        app.files.sync(source)
        val songs=app.dao.visibleRows()
        assertEquals(setOf("Music","Music/Banda"),songs.map { it.folder }.toSet())
        assertEquals(2,songs.size)
        val track=songs.first()
        assertEquals("Lia",track.artist)
        assertEquals("Estrada",track.title)
        assertEquals(215000L,track.duration)
        app.dao.like(track.id)
        app.files.sync(source)
        assertTrue(app.dao.find(track.id)!!.favorite)
        provider.present=false
        shadowOf(app).denyPermissions(audioPermission)
        app.files.sync(source)
        assertEquals(2,app.dao.visibleRows().size)
        shadowOf(app).grantPermissions(audioPermission)
        app.files.sync(source)
        assertTrue(app.dao.visibleRows().isEmpty())
        provider.present=true
        app.files.sync(source)
        assertTrue(app.dao.visibleRows().first { it.id==track.id }.favorite)
    }
}
