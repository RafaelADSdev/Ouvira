package app.ouvira

import android.app.*
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.provider.DocumentsContract as Docs
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class DownloadSpaceException : IOException("Espaço insuficiente após a reserva.")

// For on-device trees, recheck during the copy in case another app consumes space.
// Other providers can report only their own write errors.
internal class DownloadSpace(app:Ouvira,tree:Uri,owner:ProfileLibrary=app.profiles.active) {
    private val root=app.storageVolumeRoot(tree) ?: if(tree.authority=="com.android.externalstorage.documents") {
        throw IOException("O volume de destino está indisponível.")
    } else null
    private val preferences=StoragePreferences(app,owner)
    fun requireRoom(bytes:Long) {
        val folder=root ?: return
        requireDownloadSpace(StatFs(folder.path).availableBytes,preferences.reserve(),bytes)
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
    val o=readOptionsFor(owner.id)
    if(o.target.isBlank()){ notices.emit("Escolha uma pasta de destino em Downloads."); return 0 }
    val index=personalIndex()
    val ids=index.downloadIds(songs,manual).filter { id->index.byId[id]?.let { permits(it,true) }==true }
    if(ids.isEmpty()) return 0
    return transferChanges.withLock {
        if(profiles.active!==owner) return@withLock 0
        withContext(NonCancellable) {
            val dao=owner.db.dao()
            // Another source may hold the same recording. Its row also counts as a decision.
            val decided=if(manual) emptySet<String>() else dao.allJobs().mapTo(HashSet()) { index.byId[it.id]?.id ?: it.id }
            val changed=dao.requestJobs(ids.filter { it !in decided },manual)
            // Without new rows, only make sure that a worker exists instead of growing the chain.
            startTransfers(owner.id,o.wifi,if(changed>0) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP)
            changed
        }
    }
}

private const val TRANSFER_PROFILE = "profile"

fun Ouvira.transfers(wifi:Boolean,replace:Boolean=false)=
    startProfileTransfers(profiles.active.id,wifi,replace)

internal fun Ouvira.startProfileTransfers(profileId:String,wifi:Boolean,replace:Boolean)=
    startTransfers(profileId,wifi,if(replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE)

private fun Ouvira.startTransfers(profileId:String,wifi:Boolean,policy:ExistingWorkPolicy){
    val req=OneTimeWorkRequestBuilder<TransferWorker>().setConstraints(Constraints.Builder()
        .setRequiresStorageNotLow(true).setRequiredNetworkType(if(wifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()).setInputData(workDataOf(TRANSFER_PROFILE to profileId))
        .setBackoffCriteria(BackoffPolicy.LINEAR,30,TimeUnit.SECONDS).build()
    WorkManager.getInstance(this).enqueueUniqueWork("downloads:$profileId",policy,req)
}

private class DownloadDestinationChanged : IOException()

class TransferWorker(c:Context,p:WorkerParameters):CoroutineWorker(c,p){
    private val app=applicationContext as Ouvira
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
        val owner=app.profiles.active
        val scheduledProfile=inputData.getString(TRANSFER_PROFILE)
        if(scheduledProfile==null){
            // Work queued by earlier releases had no owner. Reschedule using current settings.
            app.startTransfers(owner.id,app.readOptionsFor(owner.id).wifi,ExistingWorkPolicy.KEEP)
            return@withContext Result.success()
        }
        if(scheduledProfile!=owner.id) return@withContext Result.success()
        val dao=owner.db.dao()
        try {
            var clearedTarget: String? = null
            while(isActive && app.profiles.active===owner){
                val target=app.readOptionsFor(owner.id).target
                if(target.isBlank()) break
                if(clearedTarget!=target){
                    clearPartials(Uri.parse(target),owner)
                    clearedTarget=target
                }
                ensureActive()
                if(app.profiles.active!==owner) break
                val job=dao.next() ?: break
                try {
                    var retry=false
                    val finished=transferRuns.run(owner.id,job.id,{ dao.requested(job.id)!=0 }) {
                        retry=attempt(owner,job.id,target)
                    }
                    if(finished && retry) return@withContext Result.retry()
                } finally { app.progress.value=null }
            }
            Result.success()
        } finally { app.progress.value=null }
    } }

    private suspend fun attempt(owner:ProfileLibrary,id:String,target:String):Boolean {
        val dao=owner.db.dao()
        val song=transferChanges.withLock {
            dao.pendingDownload(id).also { if(it==null) dao.discardJob(id) }
        } ?: return false
        try {
            checkAttempt(owner,song,target)
            // Android may refuse a foreground start, in which case ordinary work can continue.
            try { setForeground(foreground(song.title)) }
            catch(_:IllegalStateException) { currentCoroutineContext().ensureActive() }
            download(owner,song,target)
        } catch(e:Exception){
            transferChanges.withLock {
                currentCoroutineContext().ensureActive()
                if(app.profiles.active!==owner || dao.requested(id)==0) return false
                if(e is DownloadDestinationChanged || app.readOptionsFor(owner.id).target!=target) return false
                // A disconnected transfer stays pending for WorkManager to retry.
                if(e is IOException && e !is DownloadSpaceException && !app.online()) return true
                dao.failed(id,when {
                    e is DownloadSpaceException -> "Espaço insuficiente após a reserva. Confira Armazenamento e nuvens."
                    !app.permits(song,true) -> "Download bloqueado para este perfil."
                    e is SecurityException -> "Autorize novamente a pasta."
                    else -> "Confira o acesso, a conexão e o espaço livre."
                })
            }
        }
        return false
    }

    // Profile work is serialized, so these names are leftovers after an interrupted process.
    private suspend fun clearPartials(tree:Uri,owner:ProfileLibrary) {
        try {
            for(child in children(tree)) {
                currentCoroutineContext().ensureActive()
                if(app.profiles.active!==owner) return
                if(child.mime!=null && child.mime!=Docs.Document.MIME_TYPE_DIR && isOwnPartial(child.name,owner.id)) {
                    deleteTemporary(Docs.buildDocumentUriUsingTree(tree,child.id))
                }
            }
        } catch(e:CancellationException){ throw e }
        catch(_:Exception){ /* The actual download reports an inaccessible destination. */ }
    }

    private fun deleteTemporary(uri:Uri) {
        runCatching { Docs.deleteDocument(cr,uri) }
    }

    private data class Child(val id:String,val name:String,val mime:String?)

    private suspend fun children(tree:Uri):List<Child> {
        val uri=Docs.buildChildDocumentsUriUsingTree(tree,Docs.getTreeDocumentId(tree))
        val columns=arrayOf(Docs.Document.COLUMN_DOCUMENT_ID,Docs.Document.COLUMN_DISPLAY_NAME,Docs.Document.COLUMN_MIME_TYPE)
        val coroutine=currentCoroutineContext()
        return requireNotNull(cr.query(uri,columns,null,null,null)).use { cursor ->
            buildList {
                while(cursor.moveToNext()) {
                    coroutine.ensureActive()
                    add(Child(cursor.getString(0),cursor.getString(1).orEmpty(),cursor.getString(2)))
                }
            }
        }
    }

    private suspend fun checkAttempt(owner:ProfileLibrary,s:Song,target:String) {
        currentCoroutineContext().ensureActive()
        check(app.profiles.active===owner && app.permits(s,true))
        if(app.readOptionsFor(owner.id).target!=target) throw DownloadDestinationChanged()
        check(owner.db.dao().requested(s.id)!=0)
        currentCoroutineContext().ensureActive()
    }

    private suspend fun download(owner:ProfileLibrary,s:Song,target:String) {
        val tree=Uri.parse(target)
        val space=DownloadSpace(app,tree,owner)
        space.requireRoom(s.bytes)
        val name=safeName(s.fileName)
        checkAttempt(owner,s,target)
        val partial=Docs.createDocument(cr,treeRoot(tree),"application/octet-stream",partialFileName(owner.id)) ?: throw IOException()
        var work=partial
        var committed=false
        val dao=owner.db.dao()
        try {
            var last=SystemClock.elapsedRealtime()-350
            val revision=s.revision.takeIf { s.source.startsWith("drive:") && !s.remote.startsWith("content:") }
            checkAttempt(owner,s,target)
            val contents=app.drive.read(s) { input ->
                checkAttempt(owner,s,target)
                requireNotNull(cr.openOutputStream(partial,"w")).use { output ->
                    copyTransfer(input,output,s.bytes,revision,space::requireRoom) { written ->
                        val now=SystemClock.elapsedRealtime()
                        if(now-last>=350){
                            checkAttempt(owner,s,target)
                            last=now
                            app.progress.value=s.id to if(s.bytes>0) (100.0*written/s.bytes).toInt() else -1
                        }
                    }
                }
            }
            space.requireRoom(0)
            checkAttempt(owner,s,target)
            requireNotNull(cr.openInputStream(partial)).use { verifyTransfer(it,contents) }
            val names=children(tree).mapTo(HashSet()) { it.name.lowercase() }
            val unique=generateSequence(0){it+1}.map { i ->
                if(i==0) name else name.substringBeforeLast('.')+" ($i)"+name.lastIndexOf('.').let { if(it>0) name.substring(it) else "" }
            }.first { it.lowercase() !in names }
            checkAttempt(owner,s,target)
            space.requireRoom(0)
            currentCoroutineContext().ensureActive()
            work=Docs.renameDocument(cr,partial,unique) ?: throw IOException()
            val updated=transferChanges.withLock {
                checkAttempt(owner,s,target)
                space.requireRoom(0)
                val attempt=currentCoroutineContext()
                // Preserve the file if Room committed before cancellation became visible.
                withContext(NonCancellable) {
                    val saved=dao.commitDownload(s.id,work.toString(),s.revision,contents.crc) {
                        attempt.isActive && app.profiles.active===owner && it.remote==s.remote && app.permits(it,true)
                    } ?: throw IOException("O download mudou antes de terminar.")
                    committed=true
                    saved
                }
            }
            currentCoroutineContext().ensureActive()
            if(app.profiles.active!==owner) return
            val metadata=owner.files.metadata(updated)
            owner.db.withTransaction {
                val row=dao.find(updated.id)
                if(row!=null && row.local==updated.local && row.revision==updated.revision) {
                    dao.merge(row.copy(title=metadata.title,artist=metadata.artist,album=metadata.album,
                        art=metadata.art,duration=metadata.duration))
                }
            }
        } finally {
            if(!committed) deleteTemporary(work)
        }
    }
}
