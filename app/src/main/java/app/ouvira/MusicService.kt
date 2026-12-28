@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.Equalizer
import android.net.Uri
import androidx.glance.appwidget.updateAll
import androidx.media3.common.*
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

// Each slide requests a fresh clip even when consecutive slides use the same song.
class Excerpt(val song:Song)
class PlaybackState {
    val excerpt=MutableStateFlow<Excerpt?>(null)
    val timer=MutableStateFlow(0L)
    val bands=MutableStateFlow<List<Int>>(emptyList())
    val range=MutableStateFlow(-1500..1500)
    internal val levelTags=MutableStateFlow(LevelTags())
    internal var loadNamedQueue: ((Checkpoint?, NamedQueue, List<MediaItem>) -> Unit)? = null
    val notice=MutableStateFlow("")
    val current=MutableStateFlow("")
    val playing=MutableStateFlow(false)
}

class MusicService:MediaLibraryService(),Player.Listener {
    private val app get()=application as Ouvira
    private val profile by lazy { app.profiles.active }
    private val state get()=profile.playback
    private val owner=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private lateinit var main:ExoPlayer
    private lateinit var library:MediaLibrarySession
    private lateinit var catalog:MediaCatalog
    private lateinit var cache:SimpleCache
    private lateinit var factory:DataSource.Factory
    private var eq:Equalizer?=null
    private var ready=false
    private var waiting=false
    private val recover=mutableListOf<String>()
    private var counted:String?=null
    private var overlap:ExoPlayer?=null
    private var overlapId=""
    private var lastSave=0L
    private var meter=ListeningMeter()
    private var measuredGeneration=-1L
    private var requestedVolume=1f
    private val cappedVolume get()=minOf(requestedVolume,FamilyGate.volumeLimit(app,profile.id))
    private val output by lazy { PlayerOutput(this) }
    private var lastRouteRead=0L
    private var overlapTags=LevelTags()
    private var excerptTags=LevelTags()
    private var blend=0f
    private fun applyVolume() {
        val level=cappedVolume
        val mode=profile.sound.state.value.mode
        val lead=mixLevel(level,state.levelTags.value.gain(mode),1f-blend)
        if(main.volume!=lead)main.volume=lead
        overlap?.let {
            val next=mixLevel(level,overlapTags.gain(mode),blend)
            if(it.volume!=next)it.volume=next
        }
        excerptPlayer?.let {
            val excerpt=mixLevel(level,excerptTags.gain(mode))
            if(it.volume!=excerpt)it.volume=excerpt
        }
    }
    private fun canResume():Boolean {
        if(!FamilyGate.isProtected(app,profile.id))return true
        val song=app.library.value.byId[current] ?: return false
        return app.permits(song)
    }
    private var excerptPlayer:ExoPlayer?=null
    private fun measure(id:String,force:Boolean=true){
        val privacy=profile.privacy
        val generation=privacy.generation
        if(measuredGeneration!=generation) { meter=ListeningMeter();measuredGeneration=generation }
        val rows=meter.update(if(privacy.enabled)id else "",android.os.SystemClock.elapsedRealtime(),System.currentTimeMillis(),
            java.time.ZoneId.systemDefault(),force)
        if(rows.isNotEmpty()) app.scope.launch {
            try {
                privacy.save(rows,generation)
                catalog.refresh(library,CarChange.LISTENING)
            }
            catch(e:android.database.sqlite.SQLiteException){ app.notices.tryEmit("Não foi possível salvar a escuta.") }
        }
    }
    private var widgetJob:Job?=null
    private var tracks=emptyMap<String,Song>()
    private val current get()=main.currentMediaItem?.mediaId.orEmpty()
    private val checkpoints=kotlinx.coroutines.channels.Channel<Checkpoint>(kotlinx.coroutines.channels.Channel.CONFLATED)

    override fun onCreate(){
        super.onCreate()
        app.profiles.playerRunning.value=true
        cache=SimpleCache(File(cacheDir,profile.prefix+"stream"),LeastRecentlyUsedCacheEvictor(160L*1024*1024),StandaloneDatabaseProvider(this))
        val net=ResolvingDataSource.Factory(DefaultHttpDataSource.Factory()) { spec ->
            try {
                val email=spec.key?.substringAfter("g:")?.substringBefore(':') ?: throw IOException()
                val token=runBlocking { app.drive.token(email) }
                spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $token"))
            } catch(e:Exception) { throw IOException("Drive precisa de autorização.",e) }
        }
        val cached=CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(net)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val defaults=DefaultDataSource.Factory(this,cached)
        factory=ResolvingDataSource.Factory(defaults) { spec ->
            val requested=spec.uri.lastPathSegment ?: throw IOException()
            val id=app.library.value.byId[requested]?.id ?: requested
            val song=runBlocking { app.dao.find(id) } ?: throw IOException()
            if(!app.permits(song))throw IOException("Acesso revogado")
            val local=app.travelPlaybackUri(spec.uri,song)
            when {
                local!=null -> spec.withUri(local)
                song.offline && app.files.readable(song.local) -> spec.withUri(Uri.parse(song.local))
                song.hidden || song.trashed || !song.cloud -> throw IOException("Arquivo indisponível")
                song.remote.startsWith("content:") -> spec.withUri(Uri.parse(song.remote))
                song.email()!=runBlocking { app.readOptions().driveAccount } -> throw IOException("Drive desconectado.")
                else -> spec.buildUpon().setUri(app.drive.url(song.remote)).setKey(song.id+"#"+song.revision).build()
            }
        }
        main=newPlayer(true)
        applyVolume()
        main.addListener(this)
        val forwarding=object:ForwardingPlayer(main){
            override fun pause(){ cancelWait(); super.pause() }
            override fun stop(){ cancelWait(); super.stop() }
            override fun setPlayWhenReady(value:Boolean){ if(!value) cancelWait();if(!value || canResume())super.setPlayWhenReady(value) }
            override fun getVolume()=cappedVolume
            override fun setVolume(volume:Float){ if(volume.isFinite()){requestedVolume=volume.coerceIn(0f,1f);applyVolume()} }
            override fun play(){ waiting=false; if(canResume())super.play() }
        }
        val activity=PendingIntent.getActivity(this,1,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        catalog=MediaCatalog(app,owner)
        library=MediaLibrarySession.Builder(this,forwarding,catalog).setSessionActivity(activity)
            .setSessionExtras(android.os.Bundle().apply {
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV,true)
                putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT,true)
            }).build()
        // The in-process player can acknowledge the new timeline synchronously.
        // A controller's optimistic timeline is not proof that a queue was accepted.
        state.loadNamedQueue={ previous,target,items ->
            val actual=main.captureQueue()
            if(app.profiles.active!==profile || app.profiles.work.isLocked ||
                actual?.ids!=previous?.ids || actual?.current!=previous?.current ||
                actual?.localOnlyIds!=previous?.localOnlyIds)
                throw MultiQueueRefusal("A reprodução mudou. Confira a fila e tente de novo.")
            forwarding.pause()
            endFade()
            forwarding.setMediaItems(items,target.queue.current,target.queue.position)
            forwarding.repeatMode=target.queue.repeat
            forwarding.shuffleModeEnabled=target.queue.shuffle
            forwarding.prepare()
            check(main.mediaItemCount==items.size && main.currentMediaItemIndex==target.queue.current &&
                main.currentMediaItem?.requestMetadata?.extras?.getString(MULTI_QUEUE_OWNER)==target.id)
        }
        profile.finalWrites=app.scope.launch {
            var previous:Checkpoint?=null
            for(q in checkpoints) {
                profile.db.dao().save(q)
                val old=previous
                if(old==null || old.current!=q.current || old.ids!=q.ids)
                    catalog.refresh(library,CarChange.QUEUE)
                previous=q
            }
        }
        owner.launch {
            val q=app.dao.checkpoint()
            if(q!=null && main.mediaItemCount==0){
                val restored=restoreQueue(app,q,app.library.first { it!==app.loadingLibrary })
                if(main.mediaItemCount==0 && restored.mediaItems.isNotEmpty()){
                    main.setMediaItems(restored.mediaItems,restored.startIndex,restored.startPositionMs)
                    main.repeatMode=q.repeat
                    main.shuffleModeEnabled=q.shuffle
                }
            }
            ready=true
            widget()
            while(isActive) {
                tick()
                delay(if(main.isPlaying && app.options.value.fade>0) 80L else 600L)
            }
        }
        owner.launch { app.library.collect { index ->
            if(index===app.loadingLibrary) return@collect
            val oldArt=tracks[current]?.art
            tracks=index.byId
            if(current.isNotEmpty() && current !in tracks) { cancelWait(); main.pause(); endFade() }
            if(overlapId !in tracks && overlap!=null)endFade()
            for(i in main.mediaItemCount-1 downTo 0) {
                if(main.getMediaItemAt(i).mediaId !in tracks) main.removeMediaItem(i)
            }
            if(oldArt!=tracks[current]?.art) widget()
            catalog.refresh(library,CarChange.TRACKS)
        }}
        owner.launch { app.dao.lists().distinctUntilChanged().drop(1).collect { catalog.refresh(library,CarChange.PLAYLISTS) } }
        owner.launch { app.options.map { it.car }.distinctUntilChanged().drop(1).collect { catalog.refresh(library,CarChange.TABS) } }
        owner.launch { app.options.collect { applyEq(); widget() } }
        owner.launch { profile.sound.state.collect { applyEq(); applyVolume() } }
        owner.launch {
            state.excerpt.collectLatest { request ->
                val song=request?.song ?: return@collectLatest
                if(!app.permits(song))return@collectLatest
                main.pause()
                val player=newPlayer(false)
                excerptTags=LevelTags()
                excerptPlayer=player
                player.volume=cappedVolume
                try {
                    player.setAudioAttributes(AudioAttributes.DEFAULT,true)
                    player.setHandleAudioBecomingNoisy(true)
                    player.addListener(object:Player.Listener {
                        override fun onTracksChanged(tracks:Tracks) {
                            if(player===excerptPlayer) { excerptTags=readLevelTags(tracks);applyVolume() }
                        }
                        override fun onPlayerError(error:PlaybackException){
                            app.notices.tryEmit("Trecho indisponível. Confira o arquivo ou a conexão.")
                        }
                    })
                    player.setMediaItem(song.item(app),minOf(30000L,song.duration.coerceAtLeast(0)/3))
                    player.prepare()
                    player.play()
                    delay(8000)
                } finally {
                    player.release()
                    excerptPlayer=null
                }
            }
        }
    }
    private fun newPlayer(primary:Boolean)=(if(primary) ExoPlayer.Builder(this,output) else ExoPlayer.Builder(this))
        .setMediaSourceFactory(DefaultMediaSourceFactory(factory)).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT,primary)
            setHandleAudioBecomingNoisy(primary)
            if(primary) setWakeMode(C.WAKE_MODE_NETWORK)
            else if(main.audioSessionId>0) setAudioSessionId(main.audioSessionId)
        }

    // Media3 binds a platform MediaBrowser with an anonymous placeholder first.
    // The actual caller is verified in MediaCatalog.onConnect, before it can browse.
    override fun onGetSession(controllerInfo:MediaSession.ControllerInfo):MediaLibrarySession = library

    private fun cancelWait(){ waiting=false; state.notice.value="" }
    private fun snapshot() {
        if(!ready) return
        val ids=List(main.mediaItemCount){main.getMediaItemAt(it).mediaId}
        checkpoints.trySend(Checkpoint(ids=ids,current=main.currentMediaItemIndex.coerceAtLeast(0),
            position=main.currentPosition.coerceAtLeast(0),shuffle=main.shuffleModeEnabled,repeat=main.repeatMode,
            localOnlyIds=main.localQueueIds()))
        lastSave=System.currentTimeMillis()
    }
    private fun widget(){
        state.current.value=current
        state.playing.value=main.isPlaying
        widgetJob?.cancel()
        widgetJob=owner.launch { delay(160); OuviraWidget().updateAll(app) }
    }
    override fun onEvents(player:Player,events:Player.Events){
        if(events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION,Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_IS_PLAYING_CHANGED,Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_REPEAT_MODE_CHANGED,Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
            snapshot();widget()
        }
    }
    override fun onAudioSessionIdChanged(audioSessionId:Int){
        releaseEq()
        if(audioSessionId<=0) return
        runCatching {
            val effect=Equalizer(0,audioSessionId)
            eq=effect
            state.bands.value=List(effect.numberOfBands.toInt()) { effect.getCenterFreq(it.toShort())/1000 }
            state.range.value=effect.bandLevelRange.let { it[0].toInt()..it[1].toInt() }
            applyEq()
        }.onFailure { releaseEq() }
    }
    private fun applyEq(){
        val effect=eq ?: return
        runCatching {
            val levels=profile.sound.state.value.options(app.options.value).eqLevels(state.bands.value,state.range.value)
            levels.forEachIndexed { i,level-> effect.setBandLevel(i.toShort(),level.toShort()) }
            effect.enabled=levels.any { it!=0 }
        }.onFailure { releaseEq() }
    }
    private fun releaseEq(){ runCatching {eq?.release()}; eq=null; state.bands.value=emptyList() }
    override fun onIsPlayingChanged(isPlaying:Boolean) {
        measure(if(isPlaying) current else "")
        if(!isPlaying){ endFade(); return }
        excerptPlayer?.pause()
        state.excerpt.value=null
        cancelWait()
        if(counted!=current && current.isNotBlank()){
            val id=current
            counted=id
            val travel=main.currentMediaItem?.travelOwner!=null
            owner.launch {
                app.dao.played(id,System.currentTimeMillis())
                val song=app.dao.find(id) ?: return@launch
                val o=app.readOptions()
                if(!travel && o.onPlay && o.target.isNotBlank() && song.cloud && !song.fresh) app.queue(listOf(song))
            }
        }
    }
    override fun onTracksChanged(tracks:Tracks) {
        state.levelTags.value=readLevelTags(tracks)
        applyVolume()
        val id=current
        if(id.isBlank()) return
        // Read the selected stream directly. The queue already contains placeholder labels.
        for(group in tracks.groups) {
            if(group.type!=C.TRACK_TYPE_AUDIO) continue
            for(i in 0 until group.length) {
                if(!group.isTrackSelected(i)) continue
                val tags=group.getTrackFormat(i).metadata ?: continue
                owner.launch(Dispatchers.IO) {
                    try {
                        app.files.playbackMetadata(id,MediaMetadata.Builder().populateFromMetadata(tags).build())
                    } catch(e:CancellationException) { throw e }
                    catch(_:Exception) { android.util.Log.w("Ouvira","Metadados de áudio indisponíveis") }
                }
                return
            }
        }
    }
    override fun onMediaItemTransition(item:MediaItem?,reason:Int){
        if(item!=null && main.playWhenReady && !canResume())main.pause()
        measure(if(main.isPlaying) current else "")
        counted=null
        if(reason==Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            recover.clear()
            cancelWait()
        }
        val preview=overlap
        val elapsed=if(preview!=null && reason==Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && overlapId==current)
            preview.currentPosition else 0L
        // A prepared overlap may have its tags before Media3 reports the new main tracks.
        state.levelTags.value=when {
            elapsed>0 -> overlapTags
            // A repeat can keep the same track selection without another onTracksChanged.
            reason==Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> state.levelTags.value
            else -> readLevelTags(main.currentTracks)
        }
        endFade()
        if(elapsed>0) main.seekTo(elapsed)
        if(main.isPlaying) onIsPlayingChanged(true)
    }
    override fun onPositionDiscontinuity(oldPosition:Player.PositionInfo,newPosition:Player.PositionInfo,reason:Int){
        if(reason==Player.DISCONTINUITY_REASON_SEEK) { endFade(); cancelWait() }
    }
    override fun onPlayerError(error:PlaybackException) {
        val id=current
        val wanted=main.playWhenReady
        owner.launch {
            yield()
            if(current!=id || main.playerError==null) return@launch
            if(main.currentMediaItem?.travelOwner!=null) {
                main.pause()
                state.notice.value="Cópia local indisponível. Atualize o Modo Viagem."
                app.notices.emit(state.notice.value)
                return@launch
            }
            val song=app.dao.find(id)
            if(song==null || !song.cloud || app.online() || !wanted) {
                main.pause()
                state.notice.value=if(song?.cloud==true) "Confira a conexão e o acesso ao Drive." else "Confira o acesso ao arquivo."
                app.notices.emit(state.notice.value)
                return@launch
            }
            val rule=app.readOptions().offline
            val order=mutableListOf<Int>()
            val timeline=main.currentTimeline
            var idx=main.currentMediaItemIndex
            while(idx in 0 until timeline.windowCount && order.size<timeline.windowCount) {
                order.add(idx)
                idx=timeline.getNextWindowIndex(idx,if(main.repeatMode==Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF,main.shuffleModeEnabled)
            }
            val candidates=order.associateWith { main.getMediaItemAt(it).mediaId }
            val available=withContext(Dispatchers.IO) {
                val catalog=app.personalIndex().byId
                val valid=mutableSetOf<Int>()
                for((i,key) in candidates) {
                    val row=catalog[key] ?: continue
                    if(i!=order.first() && row.offline && app.files.readable(row.local)) { valid.add(i);break }
                    if(rule==OfflineRule.WAIT) break
                }
                valid
            }
            if(current!=id || !main.playWhenReady || main.playerError==null) return@launch
            val decision=offlineChoice(order,rule){ it in available }
            if(rule==OfflineRule.RECOVER) recover.addAll(decision.pending.map { main.getMediaItemAt(it).mediaId })
            if(decision.next!=null){
                main.seekToDefaultPosition(decision.next); main.prepare(); main.play()
            } else {
                main.pause()
                waiting=rule!=OfflineRule.SKIP
                state.notice.value=if(waiting) "Aguardando conexão" else "Sem faixas disponíveis offline"
                app.notices.emit(state.notice.value)
            }
        }
    }
    private fun tick(){
        val elapsed=android.os.SystemClock.elapsedRealtime()
        if(main.isPlaying && elapsed-lastRouteRead>=500) {
            lastRouteRead=elapsed
            profile.sound.route(output.current())
        }
        applyVolume()
        if(FamilyGate.isProtected(app,profile.id)) {
            if(current.isNotEmpty() && !canResume()) { cancelWait(); main.pause(); endFade() }
            if(overlap!=null && tracks[overlapId]?.let { app.permits(it) }!=true)endFade()
            state.excerpt.value?.let { if(!app.permits(it.song)) excerptPlayer?.pause() }
        }
        val now=System.currentTimeMillis()
        if(state.timer.value in 1..now){
            state.timer.value=0;cancelWait(); main.pause();endFade()
        }
        if((waiting || (recover.isNotEmpty() && main.isPlaying)) && app.online()){
            if(waiting) {
                cancelWait();recover.remove(current);main.prepare();main.play()
            }
            val pending=recover.distinct().filter { it!=current }.mapNotNull { tracks[it] }
            recover.clear()
            if(pending.isNotEmpty()) {
                val index=main.currentMediaItemIndex
                // Play missed items after this one, then continue at the next original track.
                main.addMediaItems(index+1,pending.map { it.item(app) })
            }
        }
        if(!main.isPlaying) return
        measure(current,false)
        if(now-lastSave>5000) snapshot()
        val duration=app.options.value.fade*1000L
        val left=main.duration-main.currentPosition
        if(duration==0L || main.repeatMode==Player.REPEAT_MODE_ONE || main.nextMediaItemIndex<0 ||
            main.duration<duration*2 || left !in 1..duration+2500) { endFade(); return }
        val item=main.getMediaItemAt(main.nextMediaItemIndex)
        if(FamilyGate.isProtected(app,profile.id) && tracks[item.mediaId]?.let { app.permits(it) }!=true) { endFade();return }
        if(overlapId!=item.mediaId) {
            endFade()
            overlapId=item.mediaId
            val next=newPlayer(false)
            overlap=next
            next.volume=0f
            next.addListener(object:Player.Listener {
                override fun onTracksChanged(tracks:Tracks) {
                    if(next===overlap) { overlapTags=readLevelTags(tracks);applyVolume() }
                }
            })
            next.setMediaItem(item)
            next.prepare()
        }
        val preview=overlap ?: return
        if(left<=duration && preview.playbackState==Player.STATE_READY && preview.duration>duration){
            if(!preview.playWhenReady) preview.play()
            val ratio=(preview.currentPosition.toFloat()/duration).coerceIn(0f,1f)
            blend=ratio
            applyVolume()
        } else if(preview.playWhenReady) endFade()
    }
    private fun endFade(){
        overlap?.release();overlap=null;overlapId="";overlapTags=LevelTags()
        blend=0f
        applyVolume()
    }
    override fun onDestroy(){
        measure("")
        state.excerpt.value=null
        state.loadNamedQueue=null
        snapshot();checkpoints.close();owner.cancel();endFade();releaseEq()
        main.removeListener(this);library.release();catalog.release();main.release();cache.release()
        state.playing.value=false
        state.levelTags.value=LevelTags()
        profile.sound.route(null)
        app.scope.launch { OuviraWidget().updateAll(app) }
        super.onDestroy()
        app.profiles.playerRunning.value=false
    }
}
