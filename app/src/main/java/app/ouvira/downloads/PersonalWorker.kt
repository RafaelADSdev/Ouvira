package app.ouvira

import android.Manifest
import android.content.pm.PackageManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

private const val PERSONAL_PROFILE = "profile"
internal const val OPEN_PERSONAL_DOWNLOADS = "app.ouvira.OPEN_PERSONAL_DOWNLOADS"
internal const val OPEN_VIDEO_QUEUE = "videoQueue"
private const val PERSONAL_CHANNEL = "personal"
private const val PERSONAL_NOTICE = 44
private const val PERSONAL_ACTION = "app.ouvira.personal."
private const val PERSONAL_SCHEME = "ouvira-personal"
private const val PERSONAL_ATTEMPTS = 5

internal fun personalWorkName(profileId: String) = "personal:$profileId"

/**
 * Makes sure the queue of [profileId] runs. By default it follows any work in progress, so a request
 * saved while the worker is finishing is not lost. Use [replace] after a network preference change,
 * a pause or cancellation of the running item, or to skip a retry delay. It interrupts the current attempt.
 */
internal fun Ouvira.schedulePersonal(profileId: String, wifiOnly: Boolean, replace: Boolean = false) {
    // Lack of space is reported by the item itself, instead of silently holding the queue.
    val request = OneTimeWorkRequestBuilder<PersonalWorker>()
        .setConstraints(Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
        .setInputData(workDataOf(PERSONAL_PROFILE to profileId))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
    WorkManager.getInstance(this).enqueueUniqueWork(personalWorkName(profileId),
        if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, request)
}

/** Stops the worker. Pause and failure notices stay, because they carry the way to continue. */
internal fun Ouvira.cancelPersonalWork(profileId: String) {
    WorkManager.getInstance(this).cancelUniqueWork(personalWorkName(profileId))
}

/** The only fields a notification may use. */
internal data class PersonalNotice(val id: String, val title: String, val state: String,
    val progress: Int = -1, val error: String = "", val video: Boolean = false)

private fun PersonalDownload.notice() = PersonalNotice(id, title, state, progress, error, isVideo)

/** Runs items until the queue is empty, needs a delay or the profile is no longer active. */
internal suspend fun drainPersonal(current: () -> Boolean, next: suspend () -> PersonalStep): ListenableWorker.Result {
    while (current()) {
        currentCoroutineContext().ensureActive()
        val step = try { next() } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            PersonalStep.RETRY
        } catch (_: CancellationException) {
            // A command can stop one item without stopping the worker.
            currentCoroutineContext().ensureActive()
            PersonalStep.NEXT
        }
        when (step) {
            PersonalStep.NEXT -> Unit
            PersonalStep.EMPTY -> break
            PersonalStep.RETRY_SOON -> delay(1_500)
            PersonalStep.RETRY -> return ListenableWorker.Result.retry()
        }
    }
    return ListenableWorker.Result.success()
}

internal class PersonalWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = applicationContext as Ouvira
    private val manager = app.getSystemService(NotificationManager::class.java)
    // One id per execution, so a replaced worker cannot remove the notification of its successor.
    private val notificationId = id.hashCode() or 0x40000000
    private val gate = Mutex()
    private var foreground = false
    private var asked: String? = null
    private var shown: PersonalNotice? = null
    private var shownAt = 0L

    override suspend fun doWork(): Result {
        val profile = inputData.getString(PERSONAL_PROFILE) ?: return Result.failure()
        fun current() = app.profiles.active.id == profile && !FamilyGate.isProtected(app, profile)
        if (!current()) return Result.success()
        return try {
            coroutineScope {
                // Go to the foreground even while waiting for other profile work, before the screen locks.
                // An execution that finds nothing to do ends earlier and shows no notification.
                val waiting = launch {
                    delay(500)
                    gate.withLock { if (asked == null) show(profile, null) }
                }
                try {
                    drainPersonal(::current) {
                        release(profile)
                        app.processNextPersonal(profile) { report(profile, it.notice()) }
                    }
                } finally { waiting.cancel() }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { settle(profile) }
            throw e
        } catch (_: Exception) {
            settle(profile)
            if (runAttemptCount < PERSONAL_ATTEMPTS) Result.retry() else Result.failure()
        } finally { manager.cancel(notificationId) }
    }

    private suspend fun report(profile: String, item: PersonalNotice) = gate.withLock {
        app.updatePersonalNotice(profile, item)
        if (!item.active) {
            // Its controls no longer apply while the next item is prepared.
            if (shown != null) show(profile, null)
            shown = null
            return@withLock
        }
        val now = SystemClock.elapsedRealtime()
        if (personalChanged(shown, item, now - shownAt)) {
            shown = item
            shownAt = now
            show(profile, item)
        }
    }

    /** A command can stop an item without a final report. Show its saved state before the next one. */
    private suspend fun release(profile: String) = gate.withLock {
        if (shown != null) {
            settle(profile)
            shown = null
            show(profile, null)
        }
    }

    /** Call with [gate] held. */
    private suspend fun show(profile: String, item: PersonalNotice?) {
        val notification = app.personalNotification(profile, item)
        val key = item?.id.orEmpty()
        if (!foreground && asked != key) {
            asked = key
            // Android may refuse a foreground start, in which case ordinary work can continue.
            try {
                setForeground(if (Build.VERSION.SDK_INT >= 29)
                    ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else ForegroundInfo(notificationId, notification))
                foreground = true
                return
            } catch (e: CancellationException) { throw e }
            catch (_: IllegalStateException) { currentCoroutineContext().ensureActive() }
        }
        // Updating through the manager avoids another service start while in the background.
        if (Build.VERSION.SDK_INT < 33 || app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) manager.notify(notificationId, notification)
    }

    /** After an interruption, the saved state says whether the item was paused, canceled or just waits. */
    private suspend fun settle(profile: String) {
        val id = shown?.id ?: return
        try {
            val owner = app.profiles.active
            if (owner.id != profile) return
            app.refreshPersonalNotice(profile, id, owner.db.dao().personalById(id)?.notice())
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The next execution reports the item again. */ }
    }
}

private val PersonalNotice.active get() = state in setOf("queued", "running", "converting", "checking")

/** Android discards frequent updates, so only progress is limited. */
internal fun personalChanged(old: PersonalNotice?, new: PersonalNotice, elapsed: Long) =
    old == null || old.id != new.id || old.state != new.state || (old != new && elapsed >= 500)

internal fun personalCommands(state: String): List<TransferCommand> = when (state) {
    "queued", "running", "converting", "checking", "waiting" -> listOf(TransferCommand.PAUSE, TransferCommand.CANCEL)
    "paused" -> listOf(TransferCommand.RESUME, TransferCommand.CANCEL)
    "failed" -> listOf(TransferCommand.RETRY, TransferCommand.CANCEL)
    else -> emptyList()
}

private val address = Regex("""(?i)\b(?:[a-z][a-z0-9+.-]*:/|content:|www\.)\S*""")
private fun safeNotice(value: String, fallback: String) =
    if (value.isBlank() || address.containsMatchIn(value)) fallback else value.trim().take(160)

internal fun personalStatus(item: PersonalNotice) = when (item.state) {
    "queued" -> "Na fila"
    "running" -> if (item.progress in 0..100) "Baixando • ${item.progress}%" else "Baixando"
    "converting" -> if (item.progress in 0..100) "Convertendo • ${item.progress}%" else "Convertendo"
    "checking" -> "Verificando o áudio"
    "waiting" -> safeNotice(item.error, "Aguardando para continuar")
    "paused" -> "Download pausado"
    "failed" -> safeNotice(item.error, "Não foi possível baixar. Abra Downloads para conferir.")
    "done" -> "Disponível na biblioteca"
    else -> ""
}

/** Shows [item], or a neutral preparation message when there is no item to control. */
internal fun Context.personalNotification(profileId: String, item: PersonalNotice?): Notification {
    getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(PERSONAL_CHANNEL, "Novas músicas", NotificationManager.IMPORTANCE_LOW))
    val ongoing = item == null || item.active
    val builder = NotificationCompat.Builder(this, PERSONAL_CHANNEL)
        .setSmallIcon(when (item?.state) {
            "done" -> android.R.drawable.stat_sys_download_done
            "paused" -> android.R.drawable.ic_media_pause
            "failed" -> android.R.drawable.stat_notify_error
            else -> android.R.drawable.stat_sys_download
        })
        .setContentTitle(if (item == null) "Ouvira" else safeNotice(item.title, "Música"))
        .setContentText(if (item == null) "Preparando downloads" else personalStatus(item))
        .setOngoing(ongoing).setAutoCancel(!ongoing).setOnlyAlertOnce(true)
        .setCategory(when {
            ongoing -> NotificationCompat.CATEGORY_PROGRESS
            item?.state == "failed" -> NotificationCompat.CATEGORY_ERROR
            else -> NotificationCompat.CATEGORY_STATUS
        })
        .setContentIntent(PendingIntent.getActivity(this, if (item?.video == true) 4 else 3, Intent(this, MainActivity::class.java)
            .setAction(OPEN_PERSONAL_DOWNLOADS).putExtra(OPEN_VIDEO_QUEUE, item?.video == true),
            PendingIntent.FLAG_IMMUTABLE))
    if (ongoing) {
        val progress = item?.progress ?: -1
        builder.setProgress(100, progress.coerceIn(0, 100), progress !in 0..100)
    }
    if (item != null) personalCommands(item.state).forEach { command ->
        val label = when (command) {
            TransferCommand.PAUSE -> "Pausar"
            TransferCommand.RESUME -> "Continuar"
            TransferCommand.RETRY -> "Tentar novamente"
            TransferCommand.CANCEL -> "Cancelar"
        }
        builder.addAction(0, label, PendingIntent.getBroadcast(this, 0,
            personalIntent(profileId, item.id, command), PendingIntent.FLAG_IMMUTABLE))
    }
    return builder.build()
}

private fun personalTag(profileId: String, id: String) = "personal:$profileId:$id"

/**
 * Notice for an item outside the running work. Paused, failed, waiting and finished items keep one until
 * the user dismisses it or the state changes. Any other state removes it.
 */
internal fun Context.updatePersonalNotice(profileId: String, item: PersonalNotice) {
    val manager = getSystemService(NotificationManager::class.java)
    val tag = personalTag(profileId, item.id)
    if (item.state in setOf("paused", "failed", "waiting", "done") &&
        (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED))
        manager.notify(tag, PERSONAL_NOTICE, personalNotification(profileId, item))
    else manager.cancel(tag, PERSONAL_NOTICE)
}

internal fun Context.updatePersonalNotice(profileId: String, item: PersonalDownload) =
    updatePersonalNotice(profileId, item.notice())

/** Removes one notice, for example when its row is deleted. */
internal fun Context.dismissPersonalNotice(profileId: String, id: String) =
    getSystemService(NotificationManager::class.java).cancel(personalTag(profileId, id), PERSONAL_NOTICE)

/** Removes every notice of a profile, so its titles do not remain after switching to another person. */
internal fun Context.clearPersonalNotices(profileId: String) {
    val manager = getSystemService(NotificationManager::class.java)
    manager.activeNotifications.filter { it.id == PERSONAL_NOTICE && it.tag?.startsWith(personalTag(profileId, "")) == true }
        .forEach { manager.cancel(it.tag, it.id) }
}

/** Keeps visible an unfinished item that no worker is showing now. */
internal fun Context.refreshPersonalNotice(profileId: String, id: String, item: PersonalNotice?) = when {
    item == null -> dismissPersonalNotice(profileId, id)
    item.active -> updatePersonalNotice(profileId, item.copy(state = "waiting", error = ""))
    else -> updatePersonalNotice(profileId, item)
}

// The address distinguishes the pending intents. It holds only local identifiers.
internal fun Context.personalIntent(profileId: String, id: String, command: TransferCommand): Intent =
    Intent(this, PersonalReceiver::class.java).setAction(PERSONAL_ACTION + command.name)
        .setData(Uri.Builder().scheme(PERSONAL_SCHEME).authority("item").appendPath(profileId).appendPath(id).build())

internal data class PersonalRequest(val profile: String, val id: String, val command: TransferCommand)

internal fun personalRequest(intent: Intent): PersonalRequest? {
    val command = TransferCommand.entries.find { PERSONAL_ACTION + it.name == intent.action } ?: return null
    val path = intent.data?.takeIf { it.scheme == PERSONAL_SCHEME }?.pathSegments ?: return null
    return if (path.size == 2) PersonalRequest(path[0], path[1], command) else null
}

/** Private receiver for the notification buttons. The saved row decides whether a command is still valid. */
internal class PersonalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val request = personalRequest(intent) ?: return
        val app = context.applicationContext as Ouvira
        val pending = goAsync()
        val work = app.scope.launch {
            try {
                val (profile, id, command) = request
                if (app.profiles.active.id != profile) {
                    // The item stays in its own profile, where it can be controlled again.
                    app.dismissPersonalNotice(profile, id)
                    return@launch
                }
                app.controlPersonal(profile, id, command)
                val owner = app.profiles.active
                if (owner.id == profile) app.refreshPersonalNotice(profile, id, owner.db.dao().personalById(id)?.notice())
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { app.notices.emit("Não foi possível alterar o download. Confira em Downloads.") }
        }
        app.scope.launch {
            // Android limits the broadcast. The command itself is not interrupted.
            try { withTimeoutOrNull(8000) { work.join() } } finally { pending.finish() }
        }
    }
}
