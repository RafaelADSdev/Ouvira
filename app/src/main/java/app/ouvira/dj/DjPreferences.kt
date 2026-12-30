package app.ouvira

import android.content.SharedPreferences
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

internal enum class DjVote { MORE, HIDE, CLEAR }

internal data class DjTaste(
    val boosted:Set<String> = emptySet(),
    val hidden:Set<String> = emptySet(),
    val discovery:Int = 50,
    val history:Boolean = true
) {
    fun resolve(index:LibraryIndex, measuring:Boolean):DjTaste {
        fun canonical(ids:Set<String>)=ids.mapNotNullTo(HashSet()) { index.byId[it]?.id }
        val skip=canonical(hidden)
        return copy(boosted=canonical(boosted)-skip,hidden=skip,history=history && measuring)
    }

    fun candidates(songs:List<Song>):List<Song> = songs.mapNotNull {
        when {
            it.id in hidden -> null
            history -> it
            else -> it.copy(played=0,count=0)
        }
    }
}

internal class DjPreferences(private val app:Ouvira, private val profile:ProfileLibrary) {
    val prefs=app.getSharedPreferences("ouvira_dj_taste_"+profile.id,0)
    fun read()=DjTaste(
        prefs.getStringSet("more",emptySet()).orEmpty().toSet(),
        prefs.getStringSet("hide",emptySet()).orEmpty().toSet(),
        prefs.getInt("discovery",50).coerceIn(0,100),
        prefs.getBoolean("history",true)
    )

    // Resolve alternate document IDs before changing a vote on a grouped recording.
    fun vote(song:Song,index:LibraryIndex,vote:DjVote) {
        if(app.profiles.active!==profile || index.byId[song.id]==null)return
        val state=read()
        fun update(ids:Set<String>,choice:DjVote)=ids.filterNotTo(HashSet()) {
            (index.byId[it]?.id ?: it)==song.id
        }.apply { if(vote==choice)add(song.id) }
        prefs.edit().putStringSet("more",update(state.boosted,DjVote.MORE))
            .putStringSet("hide",update(state.hidden,DjVote.HIDE)).apply()
    }

    fun discovery(value:Int) {
        if(app.profiles.active===profile)prefs.edit().putInt("discovery",value.coerceIn(0,100)).apply()
    }

    fun history(enabled:Boolean) {
        if(app.profiles.active!==profile)return
        if(!enabled)DjStore(app).clearShuffleMemory(profile.id)
        prefs.edit().putBoolean("history",enabled).apply()
    }
}

@Composable internal fun rememberTaste(preferences:DjPreferences, profile:ProfileLibrary,index:LibraryIndex):DjTaste {
    var state by remember(preferences){mutableStateOf(preferences.read())}
    DisposableEffect(preferences) {
        val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,_->state=preferences.read() }
        preferences.prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {preferences.prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }
    val enabled=profile.privacy.enabled
    return remember(state,index,enabled){state.resolve(index,enabled)}
}

internal fun LibraryModel.openRadio(id:String?=current.takeIf { it.isNotEmpty() }) {
    radioSource=id
    go("trackRadio")
}

internal suspend fun LibraryModel.saveBeforeDj(next:List<androidx.media3.common.MediaItem>) {
    val previous=controller?.captureQueue() ?: return
    if(previous.ids==next.map { it.mediaId })return
    dao.saveSession(SavedSession(UUID.randomUUID().toString(),"Antes do DJ",System.currentTimeMillis(),previous))
}

internal fun LibraryModel.playDj(picks:List<DjPick>,start:Int,offline:Boolean,rememberCount:Int=1) {
    val profile=app.profiles.active
    val controller=this.controller ?: return message("Conectando ao player…")
    val chosen=picks.getOrNull(start)?.song ?: return
    task {
        val items=withContext(Dispatchers.IO) {
            val index=app.personalIndex()
            val taste=DjPreferences(app,profile).read().resolve(index,profile.privacy.enabled)
            val online=!offline && app.online()
            val account=if(online)app.readOptionsFor(profile.id).driveAccount else ""
            picks.mapNotNull { pick ->
                val song=index.byId[pick.song.id] ?: return@mapNotNull null
                if(song.id in taste.hidden || !app.permits(song))return@mapNotNull null
                if(!profile.djAvailable(song,offline,online,account))return@mapNotNull null
                if(offline || !online)travelRequest(song,profile) else song.item(app)
            }
        }
        if(app.profiles.active!==profile || controller!==this@playDj.controller)return@task
        if(items.size!=picks.size || items[start].mediaId!=chosen.id) {
            message("Uma faixa ficou indisponível. Atualize a seleção.")
            return@task
        }
        saveBeforeDj(items)
        if(app.profiles.active!==profile || controller!==this@playDj.controller)return@task
        controller.shuffleModeEnabled=false
        controller.setMediaItems(items,start,0L)
        controller.prepare()
        controller.play()
        if(profile.privacy.enabled && DjPreferences(app,profile).read().history) {
            DjStore(app).recordShuffleMemory(profile.id,items.drop(start).take(rememberCount).map { it.mediaId })
        }
    }
}

private fun ProfileLibrary.djAvailable(song: Song, localOnly: Boolean, online: Boolean, driveAccount: String): Boolean {
    if (travelLocal(song) != null) return true
    if (localOnly || !online) return false
    return when {
        song.offline && files.readable(song.local) -> true
        song.remote.startsWith("content:") -> files.readable(song.remote)
        else -> song.cloud && song.source.startsWith("drive:") &&
            driveAccount.isNotBlank() && song.email() == driveAccount
    }
}

@Composable internal fun DjPreferencesScreen(vm:LibraryModel) {
    val profile=remember(vm){vm.app.profiles.active}
    val prefs=remember(profile){DjPreferences(vm.app,profile)}
    val index by vm.library.collectAsStateWithLifecycle()
    val state=rememberTaste(prefs,profile,index)
    Column {
        Top("Ajustar DJ",vm::back)
        LazyColumn(contentPadding=PaddingValues(bottom=LocalPlayerInset.current+20.dp)) {
            item {
                ItemRow(I.History,"Usar minha escuta",if(profile.privacy.enabled)
                    "Considerar horários, reproduções e memória do aleatório." else "Ative a medição em Minha escuta para usar o histórico.",
                    tail={Switch(state.history,null,enabled=profile.privacy.enabled)}) {
                    if(profile.privacy.enabled)prefs.history(!state.history) else vm.go("listening")
                }
                DiscoveryChoices(state.discovery,prefs::discovery)
                Label("Preferências deste perfil",17,ink,FontWeight.Bold,Modifier.padding(20.dp))
                Label("Suas escolhas afetam o DJ. As músicas continuam na biblioteca.",14,muted,
                    modifier=Modifier.padding(horizontal=20.dp),lines=3)
            }
            if(state.boosted.isEmpty() && state.hidden.isEmpty())item {
                Label("Toque em Ajustar sugestão em uma faixa do DJ para começar.",14,muted,
                    modifier=Modifier.padding(20.dp),lines=3)
            }
            items((state.hidden+state.boosted).mapNotNull(index.byId::get),key={it.id}) { song ->
                val mutedSong=song.id in state.hidden
                ItemRow(if(mutedSong)I.VisibilityOff else I.ThumbUp,song.title,
                    (if(mutedSong)"Não sugerir" else "Quero mais")+" · "+song.artist,
                    tail={Action(I.Undo,"Desfazer preferência de ${song.title}"){prefs.vote(song,index,DjVote.CLEAR)}}) {
                    prefs.vote(song,index,DjVote.CLEAR)
                }
            }
        }
    }
}

@Composable internal fun DiscoveryChoices(value:Int,change:(Int)->Unit) {
    Column(Modifier.padding(horizontal=20.dp,vertical=6.dp)) {
        Label("Variedade da rádio da faixa",14,muted)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            for((level,label) in listOf(0 to "Próximas",50 to "Equilíbrio",100 to "Explorar"))
                FilterChip(value==level,{change(level)},{Text(label)})
        }
    }
}

@Composable internal fun DjFeedback(song:Song, prefs:DjPreferences, taste:DjTaste, index:LibraryIndex) {
    var open by remember(song.id){mutableStateOf(false)}
    val boosted=song.id in taste.boosted
    Box {
        Action(if(boosted)I.ThumbUp else I.Tune,"Ajustar sugestão de ${song.title}",if(boosted)lilac else muted,20){open=true}
        DropdownMenu(expanded=open,onDismissRequest={open=false}) {
            DropdownMenuItem(text={Text(if(boosted)"Desfazer preferência" else "Quero mais")},onClick={
                prefs.vote(song,index,if(boosted)DjVote.CLEAR else DjVote.MORE)
                open=false
            })
            DropdownMenuItem(text={Text("Não sugerir")},onClick={
                prefs.vote(song,index,DjVote.HIDE)
                open=false
            })
        }
    }
}
