package app.ouvira

import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Each profile already owns its database. The counter invalidates writes pending during a reset. */
internal class ListeningPrivacy(private val owner:ProfileLibrary,app:Ouvira) {
    private val prefs=app.getSharedPreferences("ouvira_listening",0)
    private val lock=Mutex()
    @Volatile var enabled=prefs.getBoolean(owner.id,true)
        private set
    @Volatile var generation=0L
        private set
    suspend fun save(rows:List<Listening>,expected:Long)=lock.withLock {
        if(enabled && expected==generation)owner.db.dao().record(rows)
    }
    suspend fun enable(value:Boolean):Unit=withContext(Dispatchers.IO) {
        lock.withLock {
            check(prefs.edit().putBoolean(owner.id,value).commit())
            enabled=value
            generation++
        }
    }
    suspend fun clear()=lock.withLock {
        generation++
        owner.db.dao().clearListening()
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
