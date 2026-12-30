package app.ouvira

import android.provider.DocumentsContract
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

// A document can be reached through several granted trees, or picked directly.
// Preserve the original grant URI for I/O and only use this form for comparison.
internal fun documentKey(value:String):String {
    if(!value.startsWith("content:") || "/document/" !in value) return value
    val uri=value.toUri()
    val provider=uri.authority ?: return value
    return try {
        val id=DocumentsContract.getDocumentId(uri)
        DocumentsContract.buildDocumentUri(provider,id).toString()
    } catch(_:IllegalArgumentException) { value }
}

private val driveDigest=Regex("[0-9a-fA-F]{32}")
private data class Recording(val account:String,val key:String,val size:Long=-1)

private fun Song.cloudKey():Recording {
    if(remote.startsWith("content:")) return Recording("document",documentKey(remote))
    if(!source.startsWith("drive:") || email().isBlank()) return Recording("row",id)
    val account="drive:"+email().lowercase()
    // Drive can return a revision number instead of a content digest. Two unrelated
    // files often have the same revision number. A stale download is also distinct.
    return if(bytes>0 && driveDigest.matches(revision) && (!offline || fresh))
        Recording(account,revision.lowercase(),bytes)
    else Recording(account,remote)
}

private val preferred=compareByDescending<Song> { it.cloud && it.fresh }
    .thenByDescending { it.cloud }.thenBy { it.trashed }.thenByDescending { it.offline }
    .thenByDescending { !it.cloud && it.originalTitle!=null }
    .thenBy { it.added }.thenBy { it.id }

// Only join aliases confirmed by the primary volume path or the exact MediaStore ID.
// Titles, file names alone and file sizes do not uniquely identify a recording.
private fun musicAliases(rows:List<Song>)=buildMap {
    for(song in rows) {
        if(song.source!=deviceMusic.id) continue
        val id=song.local.substringAfterLast('/')
        val path="primary:${song.folder}/${song.fileName}"
        put(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",path).toString(),song.id)
        put(DocumentsContract.buildDocumentUri("com.android.providers.media.documents","audio:$id").toString(),song.id)
        put("content://media/external/audio/media/$id",song.id)
        put(song.local,song.id)
    }
}

private fun List<Song>.representative():Song {
    if(size==1) return first()
    val main=minWith(preferred)
    val art=main.art.takeIf { File(it).name.startsWith("custom-") }
        ?: firstOrNull { File(it.art).name.startsWith("custom-") }?.art
        ?: main.art.ifBlank { firstOrNull { it.art.isNotBlank() }?.art.orEmpty() }
    return main.copy(favorite=any { it.favorite }, count=sumOf { it.count },
        played=maxOf { it.played }, added=minOf { it.added }, art=art,
        duration=main.duration.takeIf { it>0 } ?: maxOf { it.duration },
        lyrics=main.lyrics.ifBlank { firstOrNull { it.lyrics.isNotBlank() }?.lyrics.orEmpty() })
}

/** A read-only projection. The original source rows and URIs remain independent
 * for sync, revocation, file changes and explicit removal of an offline copy. */
internal class LibraryIndex(rows:List<Song>) {
    val songs:List<Song>
    val byId:Map<String,Song>

    init {
        val aliases=musicAliases(rows)
        fun localKey(song:Song):String {
            val key=documentKey(song.local)
            return aliases[key] ?: key
        }
        val downloads=rows.filter { it.cloud && it.managed && it.offline }
            .associate { localKey(it) to it.cloudKey() }
        val groups=rows.groupBy { song ->
            when {
                song.cloud -> song.cloudKey()
                song.offline -> {
                    val key=localKey(song)
                    downloads[key] ?: when {
                        key.startsWith("media:") -> Recording("row",key)
                        key.startsWith("content:") && "/document/" in key -> Recording("local-document",key)
                        else -> Recording("row",song.id)
                    }
                }
                else -> Recording("row",song.id)
            }
        }
        val index=HashMap<String,Song>(rows.size)
        for(group in groups.values) {
            val song=group.representative()
            group.forEach { index[it.id]=song }
        }
        byId=index
        // Preserve the query's title order even if the download has richer tags.
        songs=rows.mapNotNull { row -> index[row.id]?.takeIf { it.id==row.id } }
    }

    private fun canonical(id:String)=byId[id]?.id ?: id
    fun ids(ids:List<String>)=ids.map(::canonical).distinct()

    // Coalesce source aliases at the same occurrence, keeping intentional repeats (A-B-A).
    private fun occurrences(stored:List<String>):Map<Pair<String,Int>,List<String>> {
        val counts=mutableMapOf<String,Int>()
        return stored.groupBy { id->
            val n=counts[id] ?: 0
            counts[id]=n+1
            canonical(id) to n
        }
    }

    fun playlistIds(stored:List<String>)=occurrences(stored).keys.map { it.first }

    fun edit(stored:List<String>,change:(List<String>)->List<String>):List<String> {
        val original=occurrences(stored)
        val counts=mutableMapOf<String,Int>()
        return change(original.keys.map { it.first }).flatMap { id->
            val key=canonical(id)
            val n=counts[key] ?: 0
            counts[key]=n+1
            // A normal edit can add a recording once. It must not erase repeats from a backup.
            original[key to n] ?: if(n==0) listOf(id) else emptyList()
        }
    }

    fun annualTop(times:List<TrackTime>):List<String> {
        val totals=mutableMapOf<String,Long>()
        for(time in times) {
            val id=byId[time.song]?.id ?: continue
            totals[id]=(totals[id] ?: 0L)+time.total
        }
        return totals.entries.sortedWith(compareByDescending<Map.Entry<String,Long>> { it.value }.thenBy { it.key })
            .take(100).map { it.key }
    }

    fun downloadIds(requested:List<Song>,manual:Boolean)=requested.asSequence()
        .mapNotNull { byId[it.id] }
        .filter { !it.trashed && needsDownload(it.cloud,it.fresh,!manual,false,manual) }
        .map { it.id }.distinct().toList()

    // Old saved queues may contain both IDs. Keep intentionally repeated entries
    // of the same ID, as well as the position of the occurrence being played.
    fun resume(saved:Checkpoint):Selection {
        val queue=mutableListOf<Song>()
        val occurrences=mutableMapOf<String,Int>()
        val positions=mutableMapOf<Pair<String,Int>,Int>()
        var current=-1
        saved.ids.forEachIndexed { i,id ->
            val song=byId[id] ?: return@forEachIndexed
            val occurrence=occurrences[id] ?: 0
            occurrences[id]=occurrence+1
            val position=positions.getOrPut(song.id to occurrence) {
                queue.add(song)
                queue.lastIndex
            }
            if(i==saved.current) current=position
        }
        return Selection(queue,current.coerceAtLeast(0),if(current>=0) saved.position else 0)
    }
}

internal suspend fun LibraryDao.library()=withContext(Dispatchers.Default) { LibraryIndex(visibleRows()) }
internal suspend fun LibraryDao.catalog()=library().songs

// Jobs can predate the update or have been enqueued while a copy was in flight.
// Recheck at execution time without rebuilding the entire library for each file.
internal suspend fun LibraryDao.pendingDownload(id:String):Song? {
    val song=find(id) ?: return null
    if(!song.cloud || song.hidden || song.trashed || song.fresh) return null
    val key=song.cloudKey()
    if(key.size>0 && downloadedVersion(song.bytes,song.revision).any { it.cloudKey()==key }) return null
    return song
}
