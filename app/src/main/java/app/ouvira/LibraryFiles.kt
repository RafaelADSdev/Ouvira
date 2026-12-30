@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.room.withTransaction
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val formats=setOf("mp3","m4a","aac","ogg","opus","flac","wav","wma","weba","amr","aiff","mka")
fun audio(name:String,mime:String)=mime.startsWith("audio/") || name.substringAfterLast('.').lowercase() in formats
fun shortId(str:String)=UUID.nameUUIDFromBytes(str.toByteArray()).toString()
fun ContentResolver.retain(uri:Uri,write:Boolean=false) {
    takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or
        if(write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
}
fun treeRoot(uri:Uri)=Docs.buildDocumentUriUsingTree(uri,Docs.getTreeDocumentId(uri))
fun ContentResolver.label(uri:Uri):String = query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null)
    ?.use { if(it.moveToFirst()) it.getString(0) else null } ?: "Músicas"

class LibraryFiles(private val app:Ouvira,private val drive:Drive=app.drive) {
    private val cr=app.contentResolver
    private val owner=app.profiles.active
    private val dao=owner.db.dao()
    private val covers get()=owner.coverDirectory.apply { mkdirs() }
    val status=MutableStateFlow("")
    private val lock=Mutex()
    private val coverSlots=Semaphore(2)
    private val loadingCovers=ConcurrentHashMap.newKeySet<Pair<String,String>>()
    private val coverRetryAt=LruCache<Pair<String,String>,Long>(2048)

    suspend fun addDriveFolder(email:String,folder:String,name:String) {
        val source=lock.withLock {
            if(email.isBlank() || email!=app.readOptions().driveAccount)
                throw IOException("A conta do Drive mudou. Abra a pasta novamente.")
            require(folder.isNotBlank() && folder!="root")
            val id="drive:$email:$folder"
            dao.sources().first().firstOrNull { it.id==id }
                ?: Source(id,name,folder).also { dao.save(it) }
        }
        sync(source)
    }

    // Wait for any current scan before removing its sources. Local copies stay available.
    suspend fun disconnectDrive()=lock.withLock {
        dao.sources().first().filter { it.driveId.isNotBlank() }.forEach { dao.forget(it.id) }
        app.setDriveAccount("")
        drive.clear()
    }

    suspend fun addTree(uri:Uri)=withContext(Dispatchers.IO) {
        cr.retain(uri)
        val s=Source(uri.toString(),cr.label(treeRoot(uri)))
        if(dao.sources().first().none { it.id==s.id }) dao.save(s)
        sync(s)
    }
    suspend fun addDocs(uris:List<Uri>)=withContext(Dispatchers.IO) {
        val s=Source("manual","Arquivos escolhidos")
        dao.save(s)
        for (uri in uris) {
            cr.retain(uri)
            val name=cr.label(uri)
            val mime=cr.getType(uri) ?: "audio/*"
            if(!audio(name,mime)) continue
            val remote=uri.authority?.contains("google") == true
            val item=Song("doc:$uri",s.id,name.substringBeforeLast('.'),"Artista desconhecido","Sem álbum",s.name,name,mime,
                local=if(remote) "" else uri.toString(),remote=if(remote) uri.toString() else "")
            dao.merge(if(remote) item else metadata(item))
        }
    }
    suspend fun sync(only:Source?=null)=withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val sources=dao.sources().first()
                val errors=mutableListOf<String>()
                for(s in sources.filter { (only==null || only.id==it.id) && it.id!="manual" }) {
                    status.value="Procurando em ${s.name}…"
                    try {
                        when {
                            s.id==deviceMusic.id -> scanMusic()
                            s.driveId.isEmpty() -> local(s)
                            else -> cloud(s)
                        }
                    } catch(e:CancellationException){ throw e }
                    catch(e:Exception) { errors.add(s.name) }
                }
                // Never detach a managed copy on transient errors or a revoked permission.
                val offline=if(only?.id==deviceMusic.id) emptyList() else dao.downloads()
                for(s in offline) {
                    if(!readable(s.local)) {
                        if(!cr.persistedUriPermissions.any { it.isReadPermission && s.local.startsWith(it.uri.toString()+"/") }) continue
                        val missing=runCatching {
                            cr.query(Uri.parse(s.local),arrayOf(Doc.COLUMN_DOCUMENT_ID),null,null,null)?.use {
                                it.count==0 && !it.extras.getBoolean(Docs.EXTRA_LOADING,false)
                            }
                        }.getOrNull()
                        if(missing==true) dao.copyAt(s.id,"","",false)
                    }
                }
                if(errors.isNotEmpty()) throw IOException("Verifique o acesso a ${errors.joinToString()}.")
            } finally { status.value="" }
        }
    }
    fun readable(uri:String)=runCatching { cr.openAssetFileDescriptor(Uri.parse(uri),"r")?.use { true } == true }.getOrDefault(false)

    internal suspend fun forgetSource(id:String)=withContext(Dispatchers.IO) {
        lock.withLock {
            val sources=dao.sources().first()
            val alternatives=localSafSources(sources).filter { it.id!=id }
            // A tree and a subfolder can share the same document ID. Keep its stable
            // row and replace only the grant used for I/O when one root is removed.
            val retained=if(alternatives.isEmpty() || !isLocalSafSource(Source(id,""))) emptyList()
                else dao.from(id).filterNot { it.hidden }.mapNotNull { song ->
                    alternativeGrant(song,alternatives,::readable)
                }
            owner.db.withTransaction {
                for(song in retained) dao.merge(song)
                dao.forget(id)
            }
        }
    }

    // Repair records from earlier releases even if a SAF file has not changed since import.
    internal suspend fun repairLocalTitles()=withContext(Dispatchers.IO) {
        val prefs=app.getSharedPreferences("library_repairs",android.content.Context.MODE_PRIVATE)
        val key=owner.prefix+"local_identity_v1"
        if(prefs.getBoolean(key,false)) return@withContext
        lock.withLock {
            for(row in dao.visibleRows()) {
                currentCoroutineContext().ensureActive()
                if(row.cloud || !row.offline || row.originalTitle!=null || row.source==deviceMusic.id) continue
                val fixed=row.withLocalIdentity()
                if(fixed!=row) dao.updateTags(row.id,row.revision,row.art,fixed.title,fixed.artist,row.album,row.art)
            }
            prefs.edit().putBoolean(key,true).apply()
        }
    }

    private suspend fun scanMusic() {
        if(owner!==app.profiles.active || FamilyGate.isProtected(app,owner.id) || !app.canReadAudio()) return
        val rows=cr.musicRows()
        val known=dao.from(deviceMusic.id).associateBy { it.id }.toMutableMap()
        val changes=ArrayList<Song>(50)
        suspend fun flush() {
            if(changes.isEmpty()) return
            owner.db.withTransaction { changes.forEach { dao.merge(it) } }
            changes.clear()
        }
        for(row in rows) {
            currentCoroutineContext().ensureActive()
            val old=known.remove(row.id)
            if(old!=null && !old.hidden && old.revision==row.revision && old.fileName==row.fileName &&
                old.local==row.local && old.folder==row.folder) continue
            changes.add(metadata(row).copy(lyrics=old?.lyrics.orEmpty()))
            if(changes.size==50) flush()
        }
        flush()
        // A missing volume or revoked permission is not a deletion.
        if(!app.canReadAudio() || android.os.Environment.getExternalStorageState() !in
            setOf(android.os.Environment.MEDIA_MOUNTED,android.os.Environment.MEDIA_MOUNTED_READ_ONLY)) return
        for(old in known.values) if(!old.hidden) changes.add(old.copy(hidden=true))
        flush()
    }

    private suspend fun local(s:Source) {
        val tree=Uri.parse(s.id)
        val known=dao.from(s.id).associateBy { it.id }
        val downloaded=dao.downloads().map { documentKey(it.local) }.toSet()
        val seen=hashSetOf<String>()
        val todo=ArrayDeque<Pair<String,String>>()
        todo.add(Docs.getTreeDocumentId(tree) to s.name)
        val visited=hashSetOf<String>()
        while(todo.isNotEmpty()){
            currentCoroutineContext().ensureActive()
            val (dir,path)=todo.removeFirst()
            if(!visited.add(dir)) continue
            val docs=Docs.buildChildDocumentsUriUsingTree(tree,dir)
            val songs=mutableListOf<Song>()
            val lrc=mutableMapOf<String,String>()
            val projection=arrayOf(Doc.COLUMN_DOCUMENT_ID,Doc.COLUMN_DISPLAY_NAME,Doc.COLUMN_MIME_TYPE,Doc.COLUMN_SIZE,Doc.COLUMN_LAST_MODIFIED,Doc.COLUMN_FLAGS)
            val cursor=cr.query(docs,projection,null,null,null) ?: throw IOException()
            cursor.use { c ->
                while(c.moveToNext()) {
                    val key=c.getString(0)
                    val name=c.getString(1) ?: continue
                    val mime=c.getString(2).orEmpty()
                    val uri=Docs.buildDocumentUriUsingTree(tree,key).toString()
                    val title=name.substringBeforeLast('.')
                    when {
                        mime==Doc.MIME_TYPE_DIR -> todo.add(key to "$path/$name")
                        name.endsWith(".lrc",true) -> lrc[title.lowercase()]=uri
                        audio(name,mime) && (android.os.Build.VERSION.SDK_INT<29 || (c.getInt(5) and Doc.FLAG_PARTIAL)==0) &&
                                isFinishedAudioFile(name,if(c.isNull(3)) 1L else c.getLong(3)) -> {
                            val id="local:${tree.authority}:$key"
                            // Keep links from existing playlists. New downloads already
                            // have a Drive row and need no second entry from the tree.
                            if(downloaded.isNotEmpty() && id !in known && documentKey(uri) in downloaded) continue
                            seen.add(id)
                            val rev="${c.getLong(3)}-${c.getLong(4)}"
                            val prev=known[id]
                            songs.add(if(prev!=null && rev==prev.revision && prev.fileName==name)
                                prev.copy(folder=path,hidden=false,local=uri) else
                                Song(id,s.id,title,"Artista desconhecido","Sem álbum",path,name,mime,
                                    local=uri,revision=rev,bytes=c.getLong(3)))
                        }
                    }
                }
                if(c.extras.getBoolean(Docs.EXTRA_LOADING,false)) throw IOException()
            }
            for(item in songs) {
                currentCoroutineContext().ensureActive()
                val old=known[item.id]
                val lyric=lrc[item.fileName.substringBeforeLast('.').lowercase()] ?: old?.lyrics.orEmpty()
                // Earlier imports discarded all tags when the embedded picture failed to decode.
                val retry=item.art.isEmpty() && item.duration==0L && item.artist=="Artista desconhecido"
                if(item==old && item.lyrics==lyric && !retry) continue
                val updated=if(old?.revision==item.revision && !retry) item else metadata(item)
                if(updated==old && updated.lyrics==lyric) continue
                dao.merge(updated.copy(lyrics=lyric))
                if(seen.size%25==0) status.value="${seen.size} faixas • ${s.name}"
            }
        }
        for(song in known.values) if(song.id !in seen && !song.hidden) dao.merge(song.copy(hidden=true))
    }

    private suspend fun cloud(s:Source) {
        val email=s.id.substringAfter("drive:").substringBefore(':')
        val todo=ArrayDeque<Pair<String,String>>()
        todo.add(s.driveId to s.name)
        val seen=mutableSetOf<String>()
        val visited=mutableSetOf<String>()
        while(todo.isNotEmpty()){
            currentCoroutineContext().ensureActive()
            val (id,path)=todo.removeFirst()
            if(!visited.add(id)) continue
            for(f in drive.list(email,id)){
                if(f.folder) { todo.add(f.id to "$path/${f.name}"); continue }
                if(!audio(f.name,f.mime)) continue
                val key="g:$email:${f.id}"
                seen.add(key)
                val prev=dao.find(key)
                val song=if(prev!=null && prev.revision==f.version && prev.fileName==f.name)
                    prev.copy(source=s.id,folder=path,fileName=f.name,bytes=f.size.takeIf { it>0 } ?: prev.bytes,
                        trashed=false,hidden=false)
                else Song(key,s.id,f.name.substringBeforeLast('.'),"Google Drive","Sem álbum",path,f.name,
                    f.mime,remote=f.id,revision=f.version,bytes=f.size)
                if(song!=prev) dao.merge(song)
            }
            status.value="${seen.size} arquivos verificados • ${s.name}"
        }
        val options=app.readOptions()
        val rows=dao.from(s.id)
        for(song in rows.filter { it.id !in seen && !it.trashed }) {
            // A missing listing, revoked consent or 404 is never proof of deletion.
            if(runCatching { drive.trashed(email,song.remote) }.getOrNull()==true) {
                val old=dao.find(song.id) ?: continue
                if(shouldDelete(options.delete,true,old.managed)) removeCopy(old)
                val now=dao.find(song.id) ?: continue
                dao.merge(now.copy(trashed=true,hidden=!now.offline))
            }
        }
        if(s.auto && options.target.isNotEmpty()) app.queue(rows.filter { it.id in seen && !it.fresh })
    }
    private fun writeCover(name:String,square:Boolean=false,decode:(BitmapFactory.Options)->Bitmap?):String? {
        val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        decode(opts)
        if(opts.outWidth<=0 || opts.outHeight<=0) return null
        opts.inSampleSize=1
        while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize>1024) opts.inSampleSize*=2
        opts.inJustDecodeBounds=false
        val decoded=decode(opts) ?: return null
        val image=if(square) squareCover(decoded) else decoded
        val dest=File(covers,"$name.jpg")
        val temp=File(covers,"${UUID.randomUUID()}.tmp")
        return try {
            val ok=temp.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG,88,it) }
            if(ok && temp.renameTo(dest)) dest.absolutePath else null
        } finally { image.recycle();temp.delete() }
    }

    // A video thumbnail is wide and may carry black bars. Keep the centre of the picture.
    private fun squareCover(image:Bitmap):Bitmap {
        val pixels=IntArray(image.width*image.height)
        image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
        val rows=pictureRows(pixels,image.width,image.height)
        val side=minOf(image.width,rows.last-rows.first+1)
        if(side<=0 || side==image.width && side==image.height) return image
        val top=rows.first+(rows.last-rows.first+1-side)/2
        val crop=Bitmap.createBitmap(image,(image.width-side)/2,top,side,side)
        if(crop!==image) image.recycle()
        return crop
    }

    /**
     * A cover delivered beside the file, such as the thumbnail of a downloaded video. It is saved
     * under the embedded cover name, so a custom cover can still be restored to it.
     */
    internal fun sideCover(s:Song,file:File):String? = runCatching {
        val name=shortId(s.id+s.revision)
        File(covers,"$name.jpg").takeIf { it.length()>0 }?.absolutePath
            ?: writeCover(name,square=true) { BitmapFactory.decodeFile(file.path,it) }
    }.getOrNull()

    private fun embeddedCover(s:Song,data:ByteArray):String? {
        val name=shortId(s.id+s.revision)
        val existing=File(covers,"$name.jpg")
        if(existing.length()>0) return existing.absolutePath
        return writeCover(name) { BitmapFactory.decodeByteArray(data,0,data.size,it) }
    }

    // Read the same embedded artwork as playback, using only the covers of composed rows.
    internal suspend fun loadEmbeddedCover(id:String,revision:String)=withContext(Dispatchers.IO) {
        val key=id to revision
        if((coverRetryAt.get(key) ?: 0)>SystemClock.elapsedRealtime() || !loadingCovers.add(key))
            return@withContext
        try {
            coverSlots.withPermit {
                val song=dao.find(id) ?: return@withPermit
                if(song.hidden || song.revision!=revision || song.art.isNotEmpty()) return@withPermit
                val complete=try {
                    withTimeoutOrNull(12000) {
                        readArtwork(song)?.let { picture ->
                            embeddedCover(song,picture)?.let { dao.fillCover(id,revision,it) }
                        }
                        true
                    } ?: false
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) { false }
                coverRetryAt.put(key,if(complete) Long.MAX_VALUE else SystemClock.elapsedRealtime()+30000)
            }
        } finally { loadingCovers.remove(key) }
    }

    private suspend fun readArtwork(song:Song):ByteArray? {
        val http=DefaultHttpDataSource.Factory().setConnectTimeoutMs(5000).setReadTimeoutMs(5000)
        val uri=when {
            song.fresh && readable(song.local) -> song.local
            !song.cloud || song.trashed -> return null
            song.remote.startsWith("content:") -> song.remote
            else -> {
                http.setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${drive.token(song.email())}"))
                drive.url(song.remote)
            }
        }
        val source=DefaultDataSource.Factory(app,http)
        var remaining=2*1024*1024
        val bounded=DataSource.Factory {
            val upstream=source.createDataSource()
            object:DataSource by upstream {
                override fun read(buffer:ByteArray,offset:Int,length:Int):Int {
                    if(length==0) return 0
                    if(remaining==0) throw IOException("Limite de leitura da capa")
                    val result=upstream.read(buffer,offset,minOf(length,remaining))
                    if(result>0) remaining-=result
                    return result
                }
            }
        }
        val extractors=DefaultExtractorsFactory().setMp4ExtractorFlags(Mp4Extractor.FLAG_OMIT_TRACK_SAMPLE_TABLE)
        val factory=DefaultMediaSourceFactory(bounded,extractors)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        MetadataRetriever.Builder(app,MediaItem.fromUri(uri)).setMediaSourceFactory(factory).build().use { reader ->
            val groups=reader.retrieveTrackGroups().await()
            for(i in 0 until groups.length) {
                val group=groups[i]
                if(group.type!=C.TRACK_TYPE_AUDIO) continue
                for(j in 0 until group.length) {
                    val tags=group.getFormat(j).metadata ?: continue
                    val artwork=MediaMetadata.Builder().populateFromMetadata(tags).build().artworkData
                    if(artwork!=null) return artwork
                }
            }
        }
        return null
    }

    suspend fun chooseCover(id:String,uri:Uri)=withContext(Dispatchers.IO) {
        val old=editable(id)
        val path=writeCover("custom-${UUID.randomUUID()}") { opts->
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it,null,opts) }
        } ?: throw IOException("Não foi possível ler essa imagem. Escolha outra capa.")
        if(!commitCover(old,path)) {
            File(path).delete()
            throw IOException("A faixa mudou. Selecione a capa novamente.")
        }
    }

    private suspend fun editable(id:String):Song {
        val row=dao.find(id)
        if(row==null || row.hidden || row.trashed || owner!==app.profiles.active || !app.permits(row))
            throw IOException("Faixa indisponível neste perfil.")
        return row
    }

    private suspend fun commitCover(old:Song,path:String):Boolean {
        if(owner!==app.profiles.active || !app.permits(old) ||
            dao.replaceCover(old.id,old.art,old.revision,path)!=1) return false
        val previous=File(old.art)
        if(previous.parentFile==covers && previous.name.startsWith("custom-")) previous.delete()
        return true
    }

    internal suspend fun restoreCover(id:String,expected:String)=withContext(Dispatchers.IO) {
        val old=editable(id)
        if(old.art!=expected || !File(expected).name.startsWith("custom-")) return@withContext false
        val embedded=File(covers,shortId(id+old.revision)+".jpg")
        val path=when {
            embedded.length()>0 -> embedded.absolutePath
            old.fresh -> runCatching { metadata(old.copy(art="")).art }.getOrDefault("")
            else -> ""
        }
        if(!commitCover(old,path)) return@withContext false
        coverRetryAt.remove(id to old.revision)
        true
    }

    internal suspend fun playbackMetadata(id:String, tags:MediaMetadata) {
        val s=dao.find(id) ?: return
        fun CharSequence?.field(fallback:String)=this?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        val title=if(s.title==s.fileName.substringBeforeLast('.')) tags.title.field(s.title) else s.title
        val artist=if(s.artist=="Artista desconhecido" || s.artist=="Google Drive")
            (tags.artist ?: tags.albumArtist).field(s.artist) else s.artist
        val album=if(s.album=="Sem álbum") tags.albumTitle.field(s.album) else s.album
        val art=if(s.art.isNotBlank() && File(s.art).length()>0) s.art
            else tags.artworkData?.let { embeddedCover(s,it) } ?: s.art
        val updated=s.copy(title=title,artist=artist,album=album,art=art)
        val fixed=if(s.cloud || s.originalTitle!=null) updated else updated.withLocalIdentity()
        if(fixed!=s) dao.updateTags(s.id,s.revision,s.art,fixed.title,fixed.artist,fixed.album,art)
    }

    fun metadata(s:Song):Song {
        val uri=Uri.parse(s.local)
        val r=MediaMetadataRetriever()
        val tagged=try {
            r.setDataSource(app,uri)
            fun field(key:Int)=runCatching { metadataKnown(r.extractMetadata(key).orEmpty()) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
            // Malformed images must not discard the text tags or duration.
            val art=runCatching { r.embeddedPicture?.let { embeddedCover(s,it) } }.getOrNull()
            s.copy(title=field(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: s.title,
                artist=field(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: metadataKnown(s.artist).ifEmpty {
                    field(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST) ?: s.artist },
                album=field(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: s.album,
                duration=field(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it>0 } ?: s.duration,
                art=art ?: s.art)
        } catch(_:Exception) { s } finally { runCatching { r.release() } }
        val fixed=if(s.cloud || s.originalTitle!=null) tagged else tagged.withLocalIdentity()
        if(fixed.cloud || fixed.art.isNotEmpty()) return fixed
        val thumbnail=localAudioArtwork(cr,uri) ?: return fixed
        val path=runCatching { embeddedCover(fixed,thumbnail) }.getOrNull() ?: return fixed
        return fixed.copy(art=path)
    }
    suspend fun fileChecksum(uri:Uri):Long {
        val sum=java.util.zip.CRC32()
        requireNotNull(cr.openInputStream(uri)).use { input ->
            val buffer=ByteArray(65536)
            while(true) {
                currentCoroutineContext().ensureActive()
                val len=input.read(buffer)
                if(len<0) break
                sum.update(buffer,0,len)
            }
        }
        return sum.value
    }

    suspend fun removeCopy(s:Song)=withContext(Dispatchers.IO) {
        require(s.cloud && s.managed && s.local.isNotEmpty())
        val row=dao.find(s.id) ?: return@withContext
        if(row.local!=s.local || !row.managed) return@withContext
        if(row.checksum<0 || fileChecksum(Uri.parse(row.local))!=row.checksum)
            throw IOException("O arquivo foi modificado. A cópia foi preservada.")
        if(Docs.deleteDocument(cr,Uri.parse(s.local))) {
            dao.copyAt(s.id,"","",false)
            if(row.trashed) dao.merge(row.copy(hidden=true))
        }
    }
}
