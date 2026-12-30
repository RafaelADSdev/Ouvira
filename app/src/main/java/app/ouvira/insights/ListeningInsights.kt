package app.ouvira

import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Each profile already owns its database. The counter invalidates writes pending during a reset. */
internal class ListeningPrivacy(private val owner:ProfileLibrary,app:Ouvira) {
    private val prefs=app.getSharedPreferences("ouvira_listening",0)
    private val lock=Mutex()
    private val revision=MutableStateFlow(0L)
    private var active:ListeningSegment?=null
    @Volatile var enabled=prefs.getBoolean(owner.id,true)
        private set
    @Volatile var generation=0L
        private set
    // Read both sides of the last checkpoint together. A Room emission alone could
    // count the last ten seconds twice, or drop them until the query completes.
    fun snapshots()=revision.map {
        lock.withLock { ListeningSnapshot(owner.db.dao().listening().first(),active) }
    }
    private fun publish(segment:ListeningSegment?) {
        active=segment
        revision.value++
    }
    internal suspend fun <T> mergeBackup(expected:Long,merge:suspend ()->T):T=lock.withLock {
        check(enabled && generation==expected)
        merge().also { revision.value++ }
    }
    suspend fun save(rows:List<Listening>,expected:Long,next:ListeningSegment?=null)=lock.withLock {
        if(enabled && expected==generation) {
            try {
                if(rows.isNotEmpty())owner.db.dao().record(rows)
            } finally {
                publish(next)
            }
        }
    }
    suspend fun enable(value:Boolean):Unit=withContext(Dispatchers.IO) {
        lock.withLock {
            if(value==enabled) return@withLock
            val last=active?.rows(android.os.SystemClock.elapsedRealtime(),System.currentTimeMillis(),
                java.time.ZoneId.systemDefault()).orEmpty()
            check(prefs.edit().putBoolean(owner.id,value).commit())
            enabled=value
            generation++
            try {
                if(!value && last.isNotEmpty())owner.db.dao().record(last)
            } finally {
                publish(null)
            }
        }
    }
    suspend fun clear()=lock.withLock {
        generation++
        try { owner.db.dao().clearListening() } finally { publish(null) }
    }
}

@Composable internal fun ParentArea(vm:LibraryModel,content:@Composable ()->Unit) {
    val profile=vm.app.profiles.active.id
    var unlocked by remember(profile) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { unlocked=false }
    if(!FamilyGate.isProtected(vm.app,profile) || unlocked)content()
    else ParentPinDialog(vm.app,vm::back,{unlocked=true})
}

internal data class ListeningInsight(val summary:String,val song:Song?,val reason:String)

internal fun listeningInsight(report:Report,catalog:Collection<Song>,online:Boolean):ListeningInsight? {
    val leader=report.artists.firstOrNull() ?: return null
    val total=report.tracks.sumOf { it.ms }
    if(total<=0L)return null
    val heard=report.tracks.mapTo(hashSetOf()) { it.song.id }
    val more=catalog.asSequence().filter { it.id !in heard && !it.hidden && !it.trashed &&
        (online || it.offline) && it.artist.isNotBlank() && it.artist==leader.song.artist }
        .minWithOrNull(compareBy<Song> { it.played }.thenBy { it.title }.thenBy { it.id })
    val summary="${leader.name} teve ${leader.ms*100/total}% do tempo entre as faixas disponíveis. " +
        "Média de ${durationLabel(report.total/report.activeDays.coerceAtLeast(1))} por dia de escuta."
    if(more!=null)return ListeningInsight(summary,more,"Do artista que você mais ouviu, fora do seu ranking neste período.")
    val again=report.tracks.firstOrNull { online || it.song.offline }?.song
    return ListeningInsight(summary,again,if(again==null)"" else "Entre as mais ouvidas que você pode tocar agora.")
}
