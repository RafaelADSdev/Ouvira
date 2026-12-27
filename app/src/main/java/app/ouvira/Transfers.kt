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
import java.io.IOException
import java.util.concurrent.TimeUnit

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
            if(app.dao.sources().first().isNotEmpty()) app.files.sync()
            Result.success()
        } catch(e:CancellationException){throw e} catch(_:Exception){ Result.failure() }
    }
}
suspend fun Ouvira.queue(songs:List<Song>, manual:Boolean=false) {
    val o=readOptions()
    if(o.target.isBlank()){ notices.emit("Escolha uma pasta de destino em Downloads."); return }
    val ids=songs.filter { needsDownload(it.cloud,it.fresh,!manual,false,manual) && !it.trashed }.map{it.id}.distinct()
    if(ids.isEmpty()) return
    dao.enqueue(ids.map { Transfer(it) })
    transfers(o.wifi)
}
fun Ouvira.transfers(wifi:Boolean,replace:Boolean=false){
    val req=OneTimeWorkRequestBuilder<TransferWorker>().setConstraints(Constraints.Builder()
        .setRequiresStorageNotLow(true).setRequiredNetworkType(if(wifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()).build()
    WorkManager.getInstance(this).enqueueUniqueWork("downloads",
        if(replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,req)
}
class TransferWorker(c:Context,p:WorkerParameters):CoroutineWorker(c,p){
    private val app=applicationContext as Ouvira
    private val dao=app.dao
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
    override suspend fun doWork()=withContext(Dispatchers.IO){
        try {
            while(isActive){
                val job=dao.next() ?: break
                val song=dao.find(job.id)
                if(song==null || song.fresh || song.trashed || song.hidden){ dao.cancel(job.id); continue }
                try {
                    setForeground(foreground(song.title))
                    download(song)
                    dao.cancel(job.id)
                } catch(e:CancellationException){ throw e }
                catch(e:Exception){
                    dao.failed(job.id, if(e is SecurityException) "Autorize novamente a pasta." else "Confira o acesso, a conexão e o espaço livre.")
                }
            }
            Result.success()
        } finally { app.progress.value=null }
    }
    private suspend fun download(s:Song) {
        val target=app.readOptions().target
        check(target.isNotBlank())
        val tree=Uri.parse(target)
        val root=treeRoot(tree)
        val name=safeName(s.fileName)
        val partial=Docs.createDocument(cr,root,"application/octet-stream",".ouvira-${shortId(s.id)}-${System.nanoTime()}.part") ?: throw IOException()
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
            check(app.readOptions().target==target)
            val children=Docs.buildChildDocumentsUriUsingTree(tree,Docs.getTreeDocumentId(tree))
            val names=mutableSetOf<String>()
            requireNotNull(cr.query(children,arrayOf(Docs.Document.COLUMN_DISPLAY_NAME),null,null,null)).use {
                while(it.moveToNext()) names.add(it.getString(0).lowercase())
            }
            val unique=generateSequence(0){it+1}.map { i ->
                if(i==0) name else name.substringBeforeLast('.')+" ($i)"+name.lastIndexOf('.').let { if(it>0) name.substring(it) else "" }
            }.first { it.lowercase() !in names }
            work=Docs.renameDocument(cr,partial,unique) ?: throw IOException()
            val length=cr.openAssetFileDescriptor(work,"r")?.use { it.length } ?: throw IOException()
            check(length<0 || length==written)
            check(app.files.fileChecksum(work)==checksum.value)
            val current=requireNotNull(dao.find(s.id))
            check(current.revision==s.revision && !current.trashed && dao.requested(s.id)!=0)
            withContext(NonCancellable) {
                dao.copyAt(s.id,work.toString(),s.revision,true,checksum.value)
                committed=true
                dao.hideDuplicate(work.toString())
                val updated=requireNotNull(dao.find(s.id))
                dao.merge(app.files.metadata(updated))
            }
        } finally {
            if(!committed) runCatching { Docs.deleteDocument(cr,work) }
        }
    }
}
