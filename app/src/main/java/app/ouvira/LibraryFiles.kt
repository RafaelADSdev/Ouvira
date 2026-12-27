package app.ouvira

import android.content.ContentResolver
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.UUID

private val formats=setOf("mp3","m4a","aac","ogg","opus","flac","wav","wma","weba","amr","aiff","mka")
fun audio(name:String,mime:String)=mime.startsWith("audio/") || name.substringAfterLast('.').lowercase() in formats
fun shortId(str:String)=UUID.nameUUIDFromBytes(str.toByteArray()).toString()
fun ContentResolver.retain(uri:Uri,write:Boolean=false) {
    takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or
        if(write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
}
fun treeRoot(uri:Uri)=Docs.buildDocumentUriUsingTree(uri,Docs.getTreeDocumentId(uri))
fun ContentResolver.label(uri:Uri):String = query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)
    ?.use { if(it.moveToFirst()) it.getString(0) else null } ?: "Músicas"

class LibraryFiles(private val app:Ouvira) {
    private val cr=app.contentResolver
    private val dao=app.dao
    val status=MutableStateFlow("")
    private val lock=Mutex()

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
                        if(s.driveId.isEmpty()) local(s) else cloud(s)
                    } catch(e:CancellationException){ throw e }
                    catch(e:Exception) { errors.add(s.name) }
                }
                // Never detach a managed copy on transient errors or a revoked permission.
                val offline=dao.catalog().filter { it.cloud && it.offline }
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

    private suspend fun local(s:Source) {
        val tree=Uri.parse(s.id)
        val known=dao.from(s.id).associateBy { it.id }
        val downloaded=dao.catalog().filter { it.cloud && it.offline }.map { it.local }.toSet()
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
            val projection=arrayOf(Doc.COLUMN_DOCUMENT_ID,Doc.COLUMN_DISPLAY_NAME,Doc.COLUMN_MIME_TYPE,Doc.COLUMN_SIZE,Doc.COLUMN_LAST_MODIFIED)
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
                        audio(name,mime) && uri !in downloaded -> {
                            val id="local:${tree.authority}:$key"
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
                if(item==old && item.lyrics==lyric) continue
                val updated=if(old?.revision==item.revision) item else metadata(item)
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
            for(f in app.drive.list(email,id)){
                if(f.folder) { todo.add(f.id to "$path/${f.name}"); continue }
                if(!audio(f.name,f.mime)) continue
                val key="g:$email:${f.id}"
                seen.add(key)
                val prev=dao.find(key)
                val song=if(prev!=null && prev.revision==f.version && prev.fileName==f.name)
                    prev.copy(source=s.id,folder=path,fileName=f.name,trashed=false,hidden=false)
                else Song(key,s.id,f.name.substringBeforeLast('.'),"Google Drive","Sem álbum",path,f.name,
                    f.mime,remote=f.id,revision=f.version,bytes=f.size)
                if(song!=prev) dao.merge(song)
            }
            status.value="${seen.size} faixas • ${s.name}"
        }
        val options=app.readOptions()
        val rows=dao.from(s.id)
        for(song in rows.filter { it.id !in seen && !it.trashed }) {
            // A missing listing, revoked consent or 404 is never proof of deletion.
            if(runCatching { app.drive.trashed(email,song.remote) }.getOrNull()==true) {
                val old=dao.find(song.id) ?: continue
                if(shouldDelete(options.delete,true,old.managed)) removeCopy(old)
                val now=dao.find(song.id) ?: continue
                dao.merge(now.copy(trashed=true,hidden=!now.offline))
            }
        }
        if(s.auto && options.target.isNotEmpty()) app.queue(rows.filter { it.id in seen && !it.fresh })
    }
    fun metadata(s:Song):Song {
        val r=MediaMetadataRetriever()
        return try {
            r.setDataSource(app,Uri.parse(s.local))
            fun field(key:Int)=r.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }
            val art=r.embeddedPicture?.let { data ->
                val out=File(app.covers,shortId(s.id+s.revision)+".jpg")
                if(!out.exists()){
                    val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                    BitmapFactory.decodeByteArray(data,0,data.size,opts)
                    while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize>1024) opts.inSampleSize*=2
                    opts.inJustDecodeBounds=false
                    BitmapFactory.decodeByteArray(data,0,data.size,opts)?.let { b ->
                        out.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG,88,it) }
                        b.recycle()
                    }
                }
                out.takeIf { it.isFile }?.absolutePath
            }
            s.copy(title=field(7) ?: s.title,artist=field(2) ?: s.artist,album=field(1) ?: s.album,
                duration=field(9)?.toLongOrNull() ?: 0,art=art.orEmpty())
        } catch(_:Exception) { s } finally { runCatching { r.release() } }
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
