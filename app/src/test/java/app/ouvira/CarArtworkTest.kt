@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.graphics.*
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaConstants.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarArtworkTest {
    private val app get()=ApplicationProvider.getApplicationContext<Ouvira>()

    private fun draw(item:MediaItem,size:Int):Bitmap {
        val uri=requireNotNull(item.mediaMetadata.artworkUri)
        assertEquals("android.resource",uri.scheme)
        assertEquals(app.packageName,uri.authority)
        assertNull(item.mediaMetadata.artworkData)
        val id=app.resources.getIdentifier(uri.lastPathSegment,"drawable",app.packageName)
        val drawable=requireNotNull(app.getDrawable(id))
        val image=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        drawable.setBounds(0,0,size,size)
        drawable.draw(Canvas(image))
        return image
    }

    @Test fun allRootTabOptionsAreLegibleMonochromeVectors() {
        for(tab in Shortcut.entries) {
            val icon=draw(app.carTab(tab),24)
            val pixels=IntArray(24*24)
            icon.getPixels(pixels,0,24,0,0,24,24)
            val visible=pixels.filter { Color.alpha(it)>128 }
            assertTrue(tab.label,visible.size in 60..380)
            assertTrue(tab.label,visible.all { Color.red(it)>250 && Color.green(it)>250 && Color.blue(it)>250 })
        }
    }

    @Test fun homeAndLibraryUseDistinctInsetArtwork()=runBlocking(Dispatchers.IO) {
        val song=Song("demo","phone","Demo","Artista","Álbum","Pasta","demo.mp3","audio/mpeg",local="content://test/demo")
        app.dao.save(Checkpoint(ids=listOf(song.id),current=0,position=0,shuffle=false,repeat=0))
        val car=CarLibrary(app,listOf(song))
        val shortcuts=car.children("HOME").filter { it.mediaMetadata.isBrowsable==true }
        val menu=car.children("LIBRARY")
        assertEquals(listOf("SONGS","LISTS","FAVORITES","queue"),shortcuts.map { it.mediaId })
        assertEquals(4,shortcuts.map { it.mediaMetadata.artworkUri }.distinct().size)
        assertEquals(8,menu.map { it.mediaMetadata.artworkUri }.distinct().size)
        for(entry in shortcuts+menu) {
            val style=entry.mediaMetadata.extras!!.getInt(EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM)
            assertEquals(EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,style)
            val icon=draw(entry,80)
            assertEquals(0,Color.alpha(icon.getPixel(0,0)))
            val pixels=IntArray(80*80)
            icon.getPixels(pixels,0,80,0,0,80,80)
            val glyph=pixels.indices.filter { i ->
                val c=pixels[i]
                Color.alpha(c)>200 && Color.red(c)>190 && Color.green(c)>190 && Color.blue(c)>190
            }
            assertTrue(entry.mediaId,glyph.size in 160..1450)
            assertTrue(entry.mediaId,glyph.all { it%80 in 15..64 && it/80 in 15..64 })
        }
        preview(shortcuts,menu)
    }

    // Contact sheet from the very same Android resources served to the car.
    private fun preview(shortcuts:List<MediaItem>,menu:List<MediaItem>) {
        val image=Bitmap.createBitmap(1000,1012,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        canvas.drawColor(Color.rgb(22,22,31))
        val text=Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface=Typeface.create(app.resources.getFont(R.font.manrope),650,false)
            color=Color.WHITE
            textAlign=Paint.Align.CENTER
            textSize=26f
        }
        fun label(title:String,y:Float) {
            text.textAlign=Paint.Align.LEFT
            text.color=Color.rgb(188,168,255)
            canvas.drawText(title,66f,y,text)
            text.color=Color.WHITE
            text.textAlign=Paint.Align.CENTER
        }
        fun row(items:List<MediaItem>,y:Float,size:Int) {
            items.forEachIndexed { i,item ->
                val center=158f+228*i
                canvas.drawBitmap(draw(item,size),center-size/2,y,null)
                canvas.drawText(item.mediaMetadata.title.toString(),center,y+size+30,text)
            }
        }
        row(Shortcut.entries.take(4).map { app.carTab(it) },32f,44)
        label("Acesso rápido",177f)
        row(shortcuts,194f,184)
        label("Biblioteca",484f)
        row(menu.take(4),500f,184)
        row(menu.drop(4),750f,184)
        val out=File("build/reports/android-auto/atalhos.png")
        requireNotNull(out.parentFile).mkdirs()
        out.outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
        image.recycle()
    }
}
