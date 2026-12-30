package app.ouvira

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Audio.Media
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import java.io.IOException

internal val deviceMusic = Source("device:music", "Music")
internal val audioPermission get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

internal fun Context.canReadAudio() = checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED

internal fun ContentResolver.musicChanges() = callbackFlow {
    val observer = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    // Providers may notify either the merged external collection or its physical volume.
    registerContentObserver(Media.EXTERNAL_CONTENT_URI, true, observer)
    try {
        if (Build.VERSION.SDK_INT >= 29) {
            registerContentObserver(Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), true, observer)
        }
        trySend(Unit)
        awaitClose()
    } finally {
        unregisterContentObserver(observer)
    }
}.conflate()

@Suppress("DEPRECATION")
internal suspend fun ContentResolver.musicRows(): List<Song> {
    val modern = Build.VERSION.SDK_INT >= 29
    val collection = if (modern) Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else Media.EXTERNAL_CONTENT_URI
    val path = if (modern) Media.RELATIVE_PATH else Media.DATA
    val root = if (modern) "" else Environment.getExternalStorageDirectory().absolutePath + "/"
    val music = Environment.DIRECTORY_MUSIC
    val fields = mutableListOf(Media._ID, Media.DISPLAY_NAME, Media.MIME_TYPE, path, Media.SIZE,
        Media.DATE_MODIFIED, Media.TITLE, Media.ARTIST, Media.ALBUM, Media.DURATION)
    if (modern) fields.add(Media.IS_PENDING)
    if (Build.VERSION.SDK_INT >= 30) fields.add(Media.IS_TRASHED)
    val cursor = query(collection, fields.toTypedArray(), "$path LIKE ?", arrayOf("$root$music/%"), null)
        ?: throw IOException("O Android não retornou a lista de músicas.")
    return cursor.use { c ->
        val result = ArrayList<Song>()
        while (c.moveToNext()) {
            currentCoroutineContext().ensureActive()
            if (modern && c.getInt(10) != 0 || Build.VERSION.SDK_INT >= 30 && c.getInt(11) != 0) continue
            val name = c.getString(1) ?: continue
            val mime = c.getString(2).orEmpty()
            val location = c.getString(3) ?: continue
            if (!location.startsWith(root) || !audio(name, mime) || name.startsWith('.') || c.getLong(4) <= 0) continue
            val folder = location.removePrefix(root).substringBeforeLast('/', "")
            if (!folder.substringBefore('/').equals(music, true) || folder.split('/').any { it.startsWith('.') }) continue
            val key = c.getLong(0)
            val title = metadataKnown(c.getString(6).orEmpty()).ifEmpty { name.substringBeforeLast('.') }
            val artist = metadataKnown(c.getString(7).orEmpty()).ifEmpty { "Artista desconhecido" }
            val album = metadataKnown(c.getString(8).orEmpty()).ifEmpty { "Sem álbum" }
            val size = c.getLong(4)
            result.add(Song("media:$key", deviceMusic.id, title, artist, album, folder, name, mime,
                duration = c.getLong(9), local = ContentUris.withAppendedId(collection, key).toString(),
                revision = "$size-${c.getLong(5)}", bytes = size))
        }
        if (c.extras.getBoolean(android.provider.DocumentsContract.EXTRA_LOADING, false)) throw IOException()
        result
    }
}
