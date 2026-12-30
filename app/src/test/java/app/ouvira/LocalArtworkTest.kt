package app.ouvira

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.FileNotFoundException
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalArtworkTest {
    private val app get() = ApplicationProvider.getApplicationContext<Ouvira>()
    private val audioUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, 42L)

    @Test fun rejectsUnsuitableUrisWithoutCallingLoadThumbnail() {
        val resolver = FakeResolver(app) { _, _, _ -> sampleBitmap(300, 300) }
        val rejected = listOf(
            Uri.EMPTY,
            Uri.parse("https://example.com/external/audio/media/42"),
            Uri.parse("file:///storage/emulated/0/Music/faixa.mp3"),
            Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMusic%2Ffaixa.mp3"),
            Uri.parse("content://com.android.providers.media.documents/document/audio%3A42"),
            Uri.parse("content://other.provider/external/audio/media/42"),
            Uri.parse("content://media/external/images/media/42"),
            Uri.parse("content://media/external/video/media/42"),
            Uri.parse("content://media/external/file/42"),
            Uri.parse("content://media/external/audio/albums/42"),
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            Uri.parse("content://media/external/audio/media/abc"),
            Uri.parse("content://media/external/audio/media/0"),
            Uri.parse("content://media/external/audio/media/-5"),
            Uri.parse("content://media/external/audio/media/42/extra"),
            Uri.parse("content://media/external/audio/media/42?size=large"),
            Uri.parse("content://media/external/audio/media/42#cover"),
            Uri.parse("content://media/../audio/media/42"),
            Uri.parse("content://0@media/external/audio/media/42"),
        )

        for (uri in rejected) {
            assertFalse("Expected rejected URI: $uri", isMediaStoreAudioUri(uri))
            assertNull("Expected null artwork for URI: $uri", localAudioArtwork(resolver, uri))
        }
        assertEquals(0, resolver.calls)
    }

    @Test fun acceptsValidMediaStoreAudioItemUris() {
        val valid = listOf(
            audioUri,
            ContentUris.withAppendedId(MediaStore.Audio.Media.INTERNAL_CONTENT_URI, 7L),
            ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri("external_primary"), 99L),
            Uri.parse("content://media/1A2B-3C4D/audio/media/123456"),
        )

        for (uri in valid) {
            assertTrue("Expected valid URI: $uri", isMediaStoreAudioUri(uri))
        }
    }

    @Test fun loadsAndEncodesThumbnailWithinBoundedSize() {
        val source = sampleBitmap(300, 300)
        val resolver = FakeResolver(app) { _, _, _ -> source }

        val bytes = requireNotNull(localAudioArtwork(resolver, audioUri))

        assertEquals(1, resolver.calls)
        assertEquals(audioUri, resolver.lastUri)
        assertEquals(Size(512, 512), resolver.lastSize)
        assertNull(resolver.lastSignal)
        assertTrue(source.isRecycled)
        assertTrue(bytes.size in 1..(512 * 1024))
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(300, decoded.width)
            assertEquals(300, decoded.height)
        } finally {
            decoded.recycle()
        }
    }

    @Test fun downscalesOversizedThumbnailPreservingAspectRatio() {
        val source = sampleBitmap(1600, 800)
        val resolver = FakeResolver(app) { _, _, _ -> source }

        val bytes = requireNotNull(localAudioArtwork(resolver, audioUri))

        assertTrue(source.isRecycled)
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(512, decoded.width)
            assertEquals(256, decoded.height)
        } finally {
            decoded.recycle()
        }
    }

    @Test fun returnsNullWithoutGenericFallbackOnLoadFailures() {
        val failures = listOf(
            FileNotFoundException("no thumbnail"),
            IOException("decode failed"),
            SecurityException("denied"),
            IllegalArgumentException("unsupported"),
            RuntimeException("provider error"),
        )

        for (failure in failures) {
            val resolver = FakeResolver(app) { _, _, _ -> throw failure }
            assertNull(
                "Expected null on ${failure.javaClass.simpleName}",
                localAudioArtwork(resolver, audioUri),
            )
            assertEquals(1, resolver.calls)
        }
        assertNull(localAudioArtwork(app.contentResolver, audioUri))
    }

    @Test fun returnsNullWhenReturnedBitmapIsAlreadyRecycled() {
        val recycled = sampleBitmap(128, 128).apply { recycle() }
        val resolver = FakeResolver(app) { _, _, _ -> recycled }

        assertNull(localAudioArtwork(resolver, audioUri))
    }

    @Test @Config(sdk = [28])
    fun skipsThumbnailLookupBelowApi29() {
        val resolver = FakeResolver(app) { _, _, _ -> sampleBitmap(300, 300) }

        assertNull(localAudioArtwork(resolver, audioUri))
        assertEquals(0, resolver.calls)
    }

    private fun sampleBitmap(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
            Canvas(bitmap).drawColor(Color.rgb(92, 66, 168))
        }

    private class FakeResolver(
        context: Context,
        private val loader: (Uri, Size, CancellationSignal?) -> Bitmap,
    ) : ContentResolver(context) {
        var calls = 0
            private set
        var lastUri: Uri? = null
            private set
        var lastSize: Size? = null
            private set
        var lastSignal: CancellationSignal? = null
            private set

        override fun loadThumbnail(uri: Uri, size: Size, signal: CancellationSignal?): Bitmap {
            calls++
            lastUri = uri
            lastSize = size
            lastSignal = signal
            return loader(uri, size, signal)
        }
    }
}
