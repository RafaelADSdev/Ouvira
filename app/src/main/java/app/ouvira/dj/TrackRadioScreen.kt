package app.ouvira

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import java.time.LocalTime

@Composable internal fun TrackRadioScreen(vm:LibraryModel) {
    val profile=remember(vm){vm.app.profiles.active}
    val prefs=remember(profile){DjPreferences(vm.app,profile)}
    val store=remember(profile){DjStore(vm.app)}
    val index by vm.library.collectAsStateWithLifecycle()
    val taste=rememberTaste(prefs,profile,index)
    val listening by remember(vm,taste.history) {
        if(taste.history) vm.dao.listening() else flowOf(emptyList<Listening>())
    }.collectAsStateWithLifecycle(emptyList())
    var search by remember { mutableStateOf("") }
    var change by remember { mutableStateOf(false) }
    var offline by remember(profile) { mutableStateOf(store.offlineOnly(profile.id)) }
    var round by remember { mutableLongStateOf(0L) }
    val seed=vm.radioSource?.let(index.byId::get)
    val choosing=change || seed==null
    val onlyLocal=offline || !vm.app.online()
    val list=rememberLazyListState()
    LaunchedEffect(seed?.id,choosing){list.scrollToItem(0)}
    if(vm.app.profiles.active!==profile)return
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(end=6.dp),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.weight(1f)){Top("Rádio da faixa",vm::back)}
            Action(I.Tune,"Ajustar DJ"){vm.go("djPreferences")}
        }
        if(choosing) {
            androidx.activity.compose.BackHandler(enabled=change && seed!=null){change=false}
            OutlinedTextField(search,{search=it},singleLine=true,
                label={Text("Escolher música ou artista")},leadingIcon={Icon(I.Search,null)},
                modifier=Modifier.fillMaxWidth().padding(horizontal=20.dp))
            val results=remember(search,index) {
                val words=search.folded().split(' ').filter(String::isNotBlank)
                index.songs.filter { s -> !s.hidden && !s.trashed && words.all { it in s.searchText } }
            }
            LazyColumn(contentPadding=PaddingValues(bottom=LocalPlayerInset.current+20.dp)) {
                if(results.isEmpty())item { Label("Nenhuma faixa encontrada",14,muted,modifier=Modifier.padding(20.dp)) }
                items(results,key={it.id}) { song ->
                    Row(Modifier.fillMaxWidth().clickable {
                        vm.radioSource=song.id
                        change=false
                        search=""
                    }.padding(horizontal=20.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                        Cover(song,Modifier.size(46.dp),rounded=12)
                        Column(Modifier.weight(1f).padding(start=14.dp)){
                            Label(song.title,16,weight=FontWeight.Bold)
                            Label(song.artist,13,muted)
                        }
                    }
                }
            }
            return@Column
        }
        val ctx=remember(profile,round,taste,onlyLocal,seed.id) {
            DjContext(profileId=profile.id,nowMillis=System.currentTimeMillis(),hour=LocalTime.now().hour,
                offlineOnly=onlyLocal,excludedIds=taste.hidden,useHistory=taste.history,boostedIds=taste.boosted,
                recentIds=if(taste.history)store.shuffleMemory(profile.id) else emptyList(),randomSeed=round)
        }
        // A new profile, catalog or vote must invalidate the old result before the next frame.
        var result by remember(index,seed,ctx,listening,taste.discovery){mutableStateOf<List<DjPick>?>(null)}
        LaunchedEffect(index,seed,ctx,listening,taste.discovery) {
            val songs=index.songs
            val history=listening
            val generated=withContext(Dispatchers.Default) {
                TrackRadio.picks(songs,seed,ctx,history,ctx.boostedIds,ctx.useHistory,taste.discovery)
            }
            result=if(!onlyLocal) generated else withContext(Dispatchers.IO) {
                generated.filter { profile.travelLocal(it.song)!=null }
            }
        }
        val picks=result
        LazyColumn(state=list,contentPadding=PaddingValues(bottom=LocalPlayerInset.current+20.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal=20.dp),verticalAlignment=Alignment.CenterVertically) {
                    Cover(seed,Modifier.size(68.dp),rounded=16)
                    Column(Modifier.weight(1f).padding(horizontal=12.dp)) {
                        Label(seed.title,18,weight=FontWeight.ExtraBold,lines=2)
                        Label(seed.artist,14,muted)
                    }
                    Action(I.SwapHoriz,"Trocar música"){change=true}
                }
                DiscoveryChoices(taste.discovery,prefs::discovery)
                Row(Modifier.padding(horizontal=20.dp),verticalAlignment=Alignment.CenterVertically) {
                    FilterChip(onlyLocal,{offline=!offline;store.setOfflineOnly(profile.id,offline)},
                        {Text("Só offline")},enabled=vm.app.online())
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick={round++}){Text("Nova seleção")}
                }
            }
            if(picks==null)item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(20.dp)) }
            else if(picks.isEmpty())item {
                Label(when {
                    onlyLocal -> "Sem outras músicas disponíveis offline. Confira os downloads ou escolha outra faixa."
                    taste.discovery==0 -> "Nenhuma faixa próxima. Selecione Equilíbrio ou Explorar para ampliar a busca."
                    else -> "Sem outras faixas disponíveis. Escolha outra música ou confira suas preferências."
                },15,muted,modifier=Modifier.padding(20.dp),lines=5)
            } else {
                item {
                    Button(onClick={vm.playDj(picks,0,onlyLocal)},
                        modifier=Modifier.fillMaxWidth().padding(horizontal=20.dp)) {
                        Icon(I.PlayArrow,null)
                        Text("Tocar rádio · "+numberSongs(picks.size))
                    }
                }
                itemsIndexed(picks,key={_,pick->pick.song.id}) { i,pick ->
                    Box(Modifier.padding(horizontal=16.dp)) {
                        DjPickRow(pick,vm.isCurrent(pick.song.id),vm.playing,
                            onPlay={vm.playDj(picks,i,onlyLocal)},
                            feedback={DjFeedback(pick.song,prefs,taste,index)},
                            onMore={vm.panel=Panel("song",pick.song.id)})
                    }
                }
            }
        }
    }
}
