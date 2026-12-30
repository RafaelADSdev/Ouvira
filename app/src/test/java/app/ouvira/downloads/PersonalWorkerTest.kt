package app.ouvira

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class PersonalQueueTest {
    private fun drain(vararg steps: PersonalStep): Pair<Result, Int> = runBlocking {
        var calls = 0
        drainPersonal({ true }) { steps[calls++] } to calls
    }

    @Test fun continuesThroughSeveralItemsUntilEmpty() {
        assertEquals(Result.success() to 3, drain(PersonalStep.NEXT, PersonalStep.NEXT, PersonalStep.EMPTY))
        assertEquals(Result.retry() to 2, drain(PersonalStep.NEXT, PersonalStep.RETRY))
    }

    @Test fun stopsBeforeTheNextItemWhenTheProfileChanges() = runBlocking {
        var active = true
        var calls = 0
        assertEquals(Result.success(), drainPersonal({ active }) { calls++; active = false; PersonalStep.NEXT })
        assertEquals(1, calls)
    }

    @Test fun stoppingOneItemDoesNotStopTheQueue() = runBlocking {
        var calls = 0
        val result = drainPersonal({ true }) {
            if (calls++ == 0) throw CancellationException("pausado")
            PersonalStep.EMPTY
        }
        assertEquals(Result.success(), result)
        assertEquals(2, calls)
    }

    @Test fun timeoutWaitsInsteadOfRepeatingAtOnce() = runBlocking {
        assertEquals(Result.retry(), drainPersonal({ true }) { withTimeout(1) { awaitCancellation() } })
    }

    @Test fun stoppingTheWorkerEndsTheQueue() = runBlocking {
        var calls = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            drainPersonal({ true }) { calls++; awaitCancellation() }
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, calls)
    }

    @Test fun onlyProgressIsLimited() {
        val item = PersonalNotice("a", "Faixa", "running", 10)
        assertTrue(personalChanged(null, item, 0))
        assertFalse(personalChanged(item, item.copy(progress = 11), 100))
        assertTrue(personalChanged(item, item.copy(progress = 11), 500))
        assertFalse(personalChanged(item, item, 5000))
        assertTrue(personalChanged(item, item.copy(state = "checking"), 0))
        assertTrue(personalChanged(item, item.copy(id = "b"), 0))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalNoticeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val item = PersonalNotice("a", "Mar de vidro", "running", 40)

    private fun Notification.text(key: String) = extras.getCharSequence(key)?.toString()
    private fun Notification.labels() = actions.orEmpty().map { it.title.toString() }
    private fun posted() = shadowOf(manager).allNotifications

    @org.junit.Before fun allowNotifications() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test fun deniedPermissionKeepsNotificationsOff() {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.updatePersonalNotice("local", item.copy(state = "paused"))
        assertTrue(posted().isEmpty())
    }

    @Test fun progressOffersPauseAndCancel() {
        val notification = app.personalNotification("local", item)
        assertEquals("Mar de vidro", notification.text(Notification.EXTRA_TITLE))
        assertEquals("Baixando • 40%", notification.text(Notification.EXTRA_TEXT))
        assertEquals(40, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(listOf("Pausar", "Cancelar"), notification.labels())
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)

        val unknown = app.personalNotification("local", item.copy(progress = -1))
        assertTrue(unknown.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(emptyList<String>(), app.personalNotification("local", null).labels())
    }

    @Test fun eachStateKeepsOnlyItsValidControls() {
        fun labels(state: String) = app.personalNotification("local", item.copy(state = state)).labels()
        assertEquals(listOf("Continuar", "Cancelar"), labels("paused"))
        assertEquals(listOf("Tentar novamente", "Cancelar"), labels("failed"))
        assertEquals(listOf("Pausar", "Cancelar"), labels("waiting"))
        assertEquals(emptyList<String>(), labels("done"))
        assertEquals(emptyList<String>(), labels("canceled"))
    }

    @Test fun linksNeverReachTheNotification() {
        for (link in listOf("https://example.org/a.mp3?token=segredo", "Falha em HTTP://example.org/x", "content://docs/1", "www.example.org/a")) {
            val notification = app.personalNotification("local", PersonalNotice("a", link, "failed", error = link))
            assertEquals("Música", notification.text(Notification.EXTRA_TITLE))
            assertFalse(notification.text(Notification.EXTRA_TEXT).orEmpty().contains("example"))
            assertFalse(notification.text(Notification.EXTRA_TEXT).orEmpty().contains("docs"))
        }
        assertEquals("Sem espaço: libere 20 MB.",
            personalStatus(PersonalNotice("a", "Faixa", "failed", error = "Sem espaço: libere 20 MB.")))
    }

    @Test fun pauseNoticeStaysUntilTheItemContinuesOrIsCanceled() {
        app.updatePersonalNotice("local", item.copy(state = "paused"))
        app.updatePersonalNotice("local", item.copy(id = "b", state = "failed"))
        assertEquals(2, posted().size)
        app.updatePersonalNotice("local", item)
        assertEquals(listOf("Tentar novamente", "Cancelar"), posted().single().labels())
        app.updatePersonalNotice("local", item.copy(id = "b", state = "canceled"))
        assertEquals(0, posted().size)
    }

    @Test fun interruptedItemWaitsAndMissingItemLeaves() {
        app.refreshPersonalNotice("local", "a", item)
        assertEquals("Aguardando para continuar", posted().single().text(Notification.EXTRA_TEXT))
        app.refreshPersonalNotice("local", "a", item.copy(state = "paused"))
        assertEquals("Download pausado", posted().single().text(Notification.EXTRA_TEXT))
        app.refreshPersonalNotice("local", "a", null)
        assertEquals(0, posted().size)
    }

    @Test fun clearingAProfileKeepsTheOthers() {
        app.updatePersonalNotice("local", item.copy(state = "paused"))
        app.updatePersonalNotice("bia", item.copy(state = "paused", title = "Outra"))
        app.clearPersonalNotices("local")
        assertEquals("Outra", posted().single().text(Notification.EXTRA_TITLE))
    }

    @Test fun buttonsIdentifyProfileItemAndCommand() {
        val intent = app.personalIntent("bia", "id/1", TransferCommand.RETRY)
        assertEquals(PersonalRequest("bia", "id/1", TransferCommand.RETRY), personalRequest(intent))
        assertFalse(intent.filterEquals(app.personalIntent("local", "id/1", TransferCommand.RETRY)))
        assertFalse(intent.filterEquals(app.personalIntent("bia", "id/2", TransferCommand.RETRY)))
        assertFalse(intent.filterEquals(app.personalIntent("bia", "id/1", TransferCommand.CANCEL)))
        assertNull(personalRequest(android.content.Intent("app.ouvira.personal.DELETE").setData(intent.data)))
        assertNull(personalRequest(android.content.Intent(intent.action)))
    }

    @Test fun receiverIsPrivate() {
        val info = app.packageManager.getReceiverInfo(
            android.content.ComponentName(app, PersonalReceiver::class.java), 0)
        assertFalse(info.exported)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersonalScheduleTest {
    private val app = ApplicationProvider.getApplicationContext<Ouvira>()
    private val profile = java.util.UUID.randomUUID().toString()
    // These profiles are not active, so an execution could not touch any library.
    private fun works(profile: String): List<WorkInfo> =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork(personalWorkName(profile)).get()

    @org.junit.After fun close() { app.scope.cancel(); app.db.close() }

    @Test fun networkFollowsThePreferenceAndReplaceAppliesAChange() {
        app.schedulePersonal(profile, wifiOnly = true)
        assertEquals(NetworkType.UNMETERED, works(profile).single().constraints.requiredNetworkType)
        app.schedulePersonal(profile, wifiOnly = false, replace = true)
        assertEquals(NetworkType.CONNECTED, works(profile).single().constraints.requiredNetworkType)
    }

    @Test fun newRequestFollowsTheCurrentWork() {
        app.schedulePersonal(profile, wifiOnly = true)
        val first = works(profile).single().id
        app.schedulePersonal(profile, wifiOnly = true)
        assertEquals(2, works(profile).size)
        assertTrue(works(profile).any { it.id == first })
    }

    @Test fun cancelingAffectsOnlyItsProfile() {
        app.schedulePersonal(profile, wifiOnly = true)
        app.schedulePersonal("other-$profile", wifiOnly = true)
        app.cancelPersonalWork(profile)
        assertEquals(WorkInfo.State.CANCELLED, works(profile).single().state)
        assertNotEquals(WorkInfo.State.CANCELLED, works("other-$profile").single().state)
    }
}
