package app.ouvira

import android.app.*
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract as Docs
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class DownloadSpaceException : IOException("Espaço insuficiente após a reserva.")

// For on-device trees, recheck during the copy in case another app consumes space.
// Other providers can report only their own write errors.
internal class DownloadSpace(app:Ouvira,tree:Uri) {
    private val root=app.storageVolumeRoot(tree)
    private val preferences=StoragePreferences(app,app.profiles.active)
    fun requireRoom(bytes:Long) {
        val folder=root ?: return
        val free=android.os.StatFs(folder.path).availableBytes
        if(free-preferences.reserve().coerceAtLeast(0)<bytes.coerceAtLeast(0))throw DownloadSpaceException()
    }
}

fun Ouvira.scheduleSync() {
    val periodic=PeriodicWorkRequestBuilder<SyncWorker>(6,TimeUnit.HOURS)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true).build()).build()
    WorkManager.getInstance(this).enqueueUniquePeriodicWork("sync",ExistingPeriodicWorkPolicy.KEEP,periodic)
}
class SyncWorker(c:Context,p:WorkerParameters):CoroutineWorker(c,p) {
    override suspend fun doWork():Result {
        val app=applicationContext as Ouvira
        return try {
            app.profiles.work.withLock {
                if(app.dao.sources().first().isNotEmpty()) app.files.sync()
            }
            Result.success()
        } catch(e:CancellationException){throw e} catch(_:Exception){ Result.failure() }
    }
}
suspend fun Ouvira.queue(songs:List<Song>, manual:Boolean=false):Int {
    if(songs.isEmpty()) return 0
    val owner=profiles.active
    val o=readOptions()
    if(o.target.isBlank()){ notices.emit("Escolha uma pasta de destino em Downloads."); return 0 }
    val index=personalIndex()
    val ids=index.downloadIds(songs,manual).filter { id->index.byId[id]?.let { permits(it,true) }==true }
    if(ids.isEmpty() || profiles.active!==owner) return 0
    val dao=owner.db.dao()
    // Another source may hold the same recording. Its row also counts as a decision.
    val decided=if(manual) emptySet<String>() else dao.allJobs().mapTo(HashSet()) { index.byId[it.id]?.id ?: it.id }
    val changed=dao.requestJobs(ids.filter { it !in decided },manual)
    // Without new rows, only make sure that a worker exists instead of growing the chain.
    startTransfers(o.wifi,if(changed>0) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP)
    return changed
}
fun Ouvira.transfers(wifi:Boolean,replace:Boolean=false)=
    startTransfers(wifi,if(replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE)
private fun Ouvira.startTransfers(wifi:Boolean,policy:ExistingWorkPolicy){
    val req=OneTimeWorkRequestBuilder<TransferWorker>().setConstraints(Constraints.Builder()
        .setRequiresStorageNotLow(true).setRequiredNetworkType(if(wifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()).setBackoffCriteria(BackoffPolicy.LINEAR,30,TimeUnit.SECONDS).build()
    WorkManager.getInstance(this).enqueueUniqueWork("downloads",policy,req)
}
class TransferWorker(c:Context,p:WorkerParameters):CoroutineWorker(c,p){
    private val app=applicationContext as Ouvira
    private val dao get()=app.dao
    private val cr=app.contentResolver
    private fun foreground(title:String):ForegroundInfo {
        val channel="offline"
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel,"Downloads",NotificationManager.IMPORTANCE_LOW))
        val n=NotificationCompat.Builder(app,channel).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Ouvira • Baixando músicas").setContentText(title).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(app,2,android.content.Intent(app,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE))
            .build()
        return if(Build.VERSION.SDK_INT>=29) ForegroundInfo(42,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(42,n)
    }
    override suspend fun doWork()=app.profiles.work.withLock { withContext(Dispatchers.IO){
        try {
            val profile=app.profiles.active.id
            clearPartials()
            while(isActive){
                val job=dao.next() ?: break
                val song=dao.pendingDownload(job.id)
                if(song==null){ dao.discardJob(job.id); continue }
                if(!app.permits(song,true)){ dao.failed(job.id,"Download bloqueado para este perfil."); continue }
                try {
                    // Android may refuse a foreground start from the background. The download
                    // can still run as regular work, which the system limits and reschedules.
                    try { setForeground(foreground(song.title)) }
                    catch(_:IllegalStateException) { ensureActive() }
                    transferRuns.run(profile,song.id,{ dao.requested(song.id)!=0 }) { download(song) }
                } catch(e:CancellationException){ throw e }
                catch(e:Exception){
                    // A dropped connection is not a failure of this file. Keep it pending.
                    if(e is IOException && !app.online()) return@withContext Result.retry()
                    dao.failed(job.id, when {
                        e is DownloadSpaceException -> "Espaço insuficiente após a reserva. Confira Armazenamento e nuvens."
                        e is SecurityException -> "Autorize novamente a pasta."
                        !app.permits(song,true) -> "Download bloqueado para este perfil."
                        else -> "Confira o acesso, a conexão e o espaço livre."
                    })
                } finally { app.progress.value=null }
            }
            Result.success()
        } finally { app.progress.value=null }
    } }
    // finally blocks do not run when the process dies. Remove only the leftovers whose
    // generated name matches a row of this profile.
    private suspend fun clearPartials() {
        val target=app.readOptions().target
        if(target.isBlank()) return
        val owners=dao.allJobs().mapTo(HashSet()) { shortId(it.id) }
        if(owners.isEmpty()) return
        runCatching {
            val tree=Uri.parse(target)
            children(tree).filter { isOwnPartial(it.second,owners) }.forEach { (id,_) ->
                runCatching { Docs.deleteDocument(cr,Docs.buildDocumentUriUsingTree(tree,id)) }
            }
        }
    }
    private fun children(tree:Uri):List<Pair<String,String>> {
        val uri=Docs.buildChildDocumentsUriUsingTree(tree,Docs.getTreeDocumentId(tree))
        return requireNotNull(cr.query(uri,arrayOf(Docs.Document.COLUMN_DOCUMENT_ID,Docs.Document.COLUMN_DISPLAY_NAME),null,null,null)).use {
            buildList { while(it.moveToNext()) add(it.getString(0) to it.getString(1).orEmpty()) }
        }
    }
    private suspend fun download(s:Song) {
        val target=app.readOptions().target
        check(target.isNotBlank())
        val tree=Uri.parse(target)
        val root=treeRoot(tree)
        val space=DownloadSpace(app,tree)
        space.requireRoom(s.bytes)
        val name=safeName(s.fileName)
        val partial=Docs.createDocument(cr,root,"application/octet-stream",partialFileName(s.id)) ?: throw IOException()
        var work=partial
        var committed=false
        try {
            val checksum=java.util.zip.CRC32()
            var written=0L
            var last=0L
            app.drive.read(s) { input ->
                requireNotNull(cr.openOutputStream(work,"w")).buffered().use { output ->
                    val buffer=ByteArray(65536)
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val n=input.read(buffer)
                        if(n<0) break
                        if(written%STORAGE_MIB<n)space.requireRoom(maxOf(n.toLong(),s.bytes-written))
                        output.write(buffer,0,n)
                        checksum.update(buffer,0,n)
                        written+=n
                        if(System.currentTimeMillis()-last>350){
                            last=System.currentTimeMillis()
                            if(dao.requested(s.id)==0) throw IOException()
                            app.progress.value=s.id to if(s.bytes>0) (written*100/s.bytes).toInt() else -1
                        }
                    }
                }
            }
            check(written>0 && (s.bytes<0 || written==s.bytes) && dao.requested(s.id)!=0)
            space.requireRoom(0)
            check(app.readOptions().target==target)
            // Verify before giving the file its final name.
            val length=cr.openAssetFileDescriptor(work,"r")?.use { it.length } ?: throw IOException()
            check(length<0 || length==written)
            check(app.files.fileChecksum(work)==checksum.value)
            val names=children(tree).mapTo(HashSet()) { it.second.lowercase() }
            val unique=generateSequence(0){it+1}.map { i ->
                if(i==0) name else name.substringBeforeLast('.')+" ($i)"+name.lastIndexOf('.').let { if(it>0) name.substring(it) else "" }
            }.first { it.lowercase() !in names }
            work=Docs.renameDocument(cr,partial,unique) ?: throw IOException()
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val updated=dao.commitDownload(s.id,work.toString(),s.revision,checksum.value) { app.permits(it,true) }
                    ?: throw IOException("O download mudou antes de terminar.")
                committed=true
                dao.merge(app.files.metadata(updated))
            }
        } finally {
            if(!committed) runCatching { Docs.deleteDocument(cr,work) }
        }
    }
}
