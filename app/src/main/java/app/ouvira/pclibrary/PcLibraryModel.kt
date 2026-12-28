@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package app.ouvira

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Audio from the PC has no parental review, so protected profiles never reach it. */
internal fun pcLibraryAllowed(owner: String, active: String, protected: Boolean) = owner == active && !protected

/**
 * Holds the session in memory only. It survives a rotation, never a restart.
 * The player here is separate from [MusicService], which keeps the personal queue untouched.
 */
internal class PcLibraryModel(private val vm: LibraryModel) : ViewModel() {
    private val app = vm.app
    private val profile = app.profiles.active.id
    private var client by mutableStateOf<PcClient?>(null)
    private var attempt by mutableStateOf<PcClient?>(null)
    private var player: ExoPlayer? = null
    private var expiry: Job? = null

    var address by mutableStateOf("")
    var fingerprint by mutableStateOf("")
    var code by mutableStateOf("")
    var query by mutableStateOf("")
    var notice by mutableStateOf("")
        private set
    var blocked by mutableStateOf(!allowed())
        private set
    var refreshing by mutableStateOf(false)
        private set
    var tracks by mutableStateOf(emptyList<PcTrack>())
        private set
    var current by mutableStateOf<PcTrack?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var seekable by mutableStateOf(false)
        private set
    var hasPrevious by mutableStateOf(false)
        private set
    var hasNext by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var duration by mutableLongStateOf(0L)
        private set
    val connected get() = client != null
    val connecting get() = attempt != null

    init {
        viewModelScope.launch {
            FamilyGate.revision(app).collect {
                blocked = !allowed()
                if (blocked) disconnect()
                player?.volume = FamilyGate.volumeLimit(app, profile)
            }
        }
    }

    private fun allowed() = app.profiles.active.id.let { pcLibraryAllowed(profile, it, FamilyGate.isProtected(app, it)) }

    private fun checkAccess(): Boolean {
        if (allowed()) return true
        blocked = true
        disconnect()
        return false
    }

    fun connect() {
        if (connected || connecting || !checkAccess()) return
        val endpoint = PcEndpoint.parse(address, fingerprint)
        if (endpoint == null) {
            notice = "Confira o endereço e a impressão digital. Use o link completo mostrado no computador."
            return
        }
        val next = PcClient(endpoint)
        val typed = code
        attempt = next
        code = ""
        notice = ""
        // app.scope outlives this screen, so an access granted too late is still returned to the PC.
        app.scope.launch {
            val reply = withContext(Dispatchers.IO) {
                runCatching { next.pair(typed) to next.tracks() }.onFailure { next.leave() }
            }
            if (attempt !== next) return@launch
            attempt = null
            reply.onSuccess { (seconds, rows) ->
                client = next
                tracks = rows
                address = ""
                fingerprint = ""
                if (!checkAccess()) return@launch
                expiry = viewModelScope.launch {
                    delay(seconds * 1000)
                    disconnect(PcFault.ENDED.message)
                }
            }.onFailure { notice = (it.pcFailure()?.fault ?: PcFault.UNREACHABLE).message }
        }
    }

    fun refresh() {
        val session = client ?: return
        if (refreshing || !checkAccess()) return
        refreshing = true
        viewModelScope.launch {
            val reply = withContext(Dispatchers.IO) { runCatching { session.tracks() } }
            if (client !== session) return@launch
            refreshing = false
            reply.onSuccess { tracks = it; notice = "" }.onFailure(::report)
        }
    }

    fun play(rows: List<PcTrack>, index: Int) {
        val session = client ?: return
        if (index !in rows.indices || !checkAccess()) return
        pausePersonal()
        notice = ""
        val output = player ?: newPlayer(session).also { player = it }
        output.setMediaItems(rows.map { MediaItem.Builder().setMediaId(it.id).setUri(pcTrackUri(it.id)).build() }, index, 0L)
        output.prepare()
        output.play()
    }

    fun toggle() {
        val output = player ?: return
        if (output.playWhenReady && output.playbackState != Player.STATE_ENDED && output.playerError == null) return output.pause()
        if (!checkAccess()) return
        pausePersonal()
        notice = ""
        if (output.playbackState == Player.STATE_ENDED) output.seekToDefaultPosition()
        output.prepare()
        output.play()
    }

    fun previous() { player?.seekToPrevious() }
    fun next() { player?.seekToNextMediaItem() }

    fun seek(target: Long) {
        player?.takeIf { it.isCurrentMediaItemSeekable }?.seekTo(target.coerceIn(0L, duration.coerceAtLeast(0L)))
        tick()
    }

    fun pause() { player?.pause() }

    fun tick() {
        if (player != null && !checkAccess()) return
        player?.let(::update)
    }

    /** Silences first, then returns the access to the PC in the background. */
    fun disconnect(reason: String = "") {
        val sessions = listOfNotNull(client, attempt)
        client = null
        attempt = null
        expiry?.cancel()
        expiry = null
        player?.release()
        player = null
        address = ""; fingerprint = ""; code = ""; query = ""
        tracks = emptyList()
        current = null
        playing = false; buffering = false; seekable = false; refreshing = false
        hasPrevious = false; hasNext = false
        position = 0L; duration = 0L
        notice = reason
        if (sessions.isNotEmpty()) app.scope.launch(Dispatchers.IO) { sessions.forEach { it.leave() } }
    }

    override fun onCleared() = disconnect()

    /** Pausing keeps the queue, the track and the position of the profile. */
    private fun pausePersonal() {
        vm.controller?.pause()
        app.profiles.active.playback.excerpt.value = null
    }

    private fun newPlayer(session: PcClient) = ExoPlayer.Builder(app).setMediaSourceFactory(pcMediaSources(session)).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        setHandleAudioBecomingNoisy(true)
        volume = FamilyGate.volumeLimit(app, profile)
        addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (player === this@PcLibraryModel.player) update(player)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (this@apply === player) report(error)
            }
        })
    }

    private fun report(error: Throwable) {
        val fault = error.pcFailure()?.fault
        if (fault == PcFault.ENDED) disconnect(fault.message)
        else notice = fault?.message ?: "Este aparelho não conseguiu tocar o arquivo. O formato pode não ser compatível."
    }

    private fun update(output: Player) {
        current = output.currentMediaItem?.mediaId?.let { id -> current?.takeIf { it.id == id } ?: tracks.find { it.id == id } }
        playing = output.playWhenReady && output.playbackState != Player.STATE_ENDED && output.playerError == null
        buffering = playing && output.playbackState == Player.STATE_BUFFERING
        seekable = output.isCurrentMediaItemSeekable
        hasPrevious = output.mediaItemCount > 0
        hasNext = output.hasNextMediaItem()
        duration = output.duration.takeIf { it > 0 } ?: current?.durationMs ?: 0L
        position = output.currentPosition.coerceAtLeast(0L)
    }
}
