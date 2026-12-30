package app.ouvira

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import java.io.ByteArrayOutputStream

private const val MAX_THUMBNAIL_PX = 512
private const val MAX_ARTWORK_BYTES = 512 * 1024
private const val JPEG_QUALITY = 88

// Local-only fallback for MediaStore audio tracks without embedded artwork tags.
// Uses ContentResolver.loadThumbnail (API 29+) on verified MediaStore audio item URIs:
// no network access, no photo permissions, bounded size, and no generic fallback icons.
internal fun localAudioArtwork(resolver: ContentResolver, uri: Uri): ByteArray? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    if (!isMediaStoreAudioUri(uri)) return null
    return try {
        val bitmap = resolver.loadThumbnail(uri, Size(MAX_THUMBNAIL_PX, MAX_THUMBNAIL_PX), null)
        encodeThumbnail(bitmap)
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

internal fun isMediaStoreAudioUri(uri: Uri): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
    if (uri.authority != MediaStore.AUTHORITY) return false
    if (uri.encodedQuery != null || uri.encodedFragment != null) return false
    val segments = uri.pathSegments
    if (segments.size != 4) return false
    val volume = segments[0]
    if (volume.isEmpty() || !volume[0].isLetterOrDigit() ||
        !volume.all { it.isLetterOrDigit() || it == '_' || it == '-' }
    ) return false
    if (segments[1] != "audio" || segments[2] != "media") return false
    val id = segments[3]
    return id.isNotEmpty() && id.all { it.isDigit() } && (id.toLongOrNull() ?: 0L) > 0L
}

private fun encodeThumbnail(raw: Bitmap): ByteArray? {
    var bitmap = raw
    try {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        if (bitmap.config == Bitmap.Config.HARDWARE) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            bitmap.recycle()
            bitmap = copy
        }
        val maxSide = maxOf(bitmap.width, bitmap.height)
        if (maxSide > MAX_THUMBNAIL_PX) {
            val width = (bitmap.width.toLong() * MAX_THUMBNAIL_PX / maxSide).toInt().coerceAtLeast(1)
            val height = (bitmap.height.toLong() * MAX_THUMBNAIL_PX / maxSide).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return null
        val bytes = out.toByteArray()
        return bytes.takeIf { it.isNotEmpty() && it.size <= MAX_ARTWORK_BYTES }
    } finally {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}
