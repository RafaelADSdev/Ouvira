package app.ouvira

import android.content.Context
import androidx.annotation.Keep
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.*
import com.google.android.gms.cast.framework.*
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.net.Inet4Address

@Keep
class OuviraCastOptions : OptionsProvider {
    override fun getCastOptions(context: Context) = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setEnableReconnectionService(false)
        .setResumeSavedSession(false)
        .setStopReceiverApplicationWhenEndingSession(false)
        .setCastMediaOptions(com.google.android.gms.cast.framework.media.CastMediaOptions.Builder().setMediaSessionEnabled(false).build())
        .build()
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider> = emptyList()
}

private class CastSend(val song: Song, val stream: CastStream, val remote: RemoteMediaClient) {
    var accepted by mutableStateOf(false)
    val ownsMedia get() = remote.mediaInfo?.contentId == stream.url
    fun close() {
        stream.close()
        runCatching { if (ownsMedia) remote.stop() }
    }
}

private fun castRequest(stream: CastStream, song: Song, start: Long): MediaLoadRequestData {
    // The receiver does not need local tags, account names or artwork paths.
    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
        putString(MediaMetadata.KEY_TITLE, "Ouvira")
    }
    val info = MediaInfo.Builder(stream.url)
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setContentType(checkNotNull(castMime(song)))
        .setMetadata(metadata)
        .apply { if (song.duration > 0) setStreamDuration(song.duration) }
        .build()
    return MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true)
        .setCurrentTime(start.coerceAtLeast(0)).build()
}

@Composable internal fun CastScreen(vm: LibraryModel) {
    val app = vm.app
    val profile = remember(vm) { app.profiles.active }
    val library by profile.library.collectAsStateWithLifecycle()
    val song = library.byId[vm.current]
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var context by remember { mutableStateOf<CastContext?>(null) }
    var receiver by remember { mutableStateOf<CastSession?>(null) }
    var sending by remember { mutableStateOf<CastSend?>(null) }
    var confirmation by remember { mutableStateOf<Song?>(null) }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var visible by remember { mutableStateOf(true) }
    var generation by remember { mutableIntStateOf(0) }
    val unavailable = isTelevision() || FamilyGate.isProtected(app,profile.id)

    fun finish(text: String) {
        generation++
        sending?.close()
        sending = null
        busy = false
        playing = false
        position = 0
        notice = text
    }

    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view,sending) {
        val previous = view.keepScreenOn
        if (sending != null) view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                visible = false
                confirmation = null
                finish("Transmissão encerrada ao sair da tela.")
            } else if (event == Lifecycle.Event.ON_START) visible = true
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            visible = false
            finish("")
        }
    }
    LaunchedEffect(attempt, unavailable) {
        if (unavailable) return@LaunchedEffect
        notice = ""
        try {
            context = CastContext.getSharedInstance(app, Dispatchers.IO.asExecutor()).await()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice = "Google Cast indisponível. Confira o Google Play Services e a conexão Wi-Fi." }
    }
    LaunchedEffect(context, visible) {
        val manager = context?.sessionManager ?: return@LaunchedEffect
        while (visible && isActive) {
            receiver = manager.currentCastSession?.takeIf { it.isConnected }
            val active = sending
            if (active != null) {
                val remote = active.remote
                val now = profile.library.value.byId[active.song.id]
                if (receiver?.remoteMediaClient !== remote || !active.stream.active ||
                    now == null || now.local != active.song.local || !app.canCast(profile, now)) {
                    finish("A conexão ou o acesso à faixa mudou. Transmissão encerrada.")
                } else if (active.accepted) {
                    if (!active.ownsMedia || remote.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_IDLE) {
                        finish("Transmissão encerrada.")
                    } else {
                        playing = remote.isPlaying
                        position = remote.approximateStreamPosition.coerceAtLeast(0)
                    }
                }
            }
            delay(750)
        }
    }
    fun start(selected: Song) {
        val session = receiver ?: return
        val ip = session.castDevice?.inetAddress as? Inet4Address
        val remote = session.remoteMediaClient
        if (ip == null || !homeIPv4(ip) || remote == null) {
            notice = "Escolha um receptor na mesma rede Wi-Fi privada."
            return
        }
        val ticket = ++generation
        busy = true
        notice = "Preparando a transmissão…"
        scope.launch {
            var opened: CastStream? = null
            try {
                withContext(Dispatchers.IO) { opened = app.openCastStream(profile,selected,ip) }
                val stream = checkNotNull(opened)
                if (!visible || generation != ticket) return@launch
                check(vm.isCurrent(selected.id) && receiver === session && session.isConnected && app.canCast(profile,selected))
                val active = CastSend(selected,stream,remote)
                sending = active
                remote.load(castRequest(stream,selected,vm.controller?.currentPosition ?: 0)).setResultCallback { result ->
                    if (sending !== active) {
                        active.close()
                    } else if (!result.status.isSuccess) {
                        finish("O receptor recusou a faixa. Confira o formato e a rede local.")
                    } else {
                        active.accepted = true
                        if (vm.isCurrent(selected.id)) vm.controller?.pause()
                        notice = ""
                        busy = false
                    }
                }
                opened = null
                delay(20000)
                if (sending === active && !active.accepted) finish("O receptor não respondeu a tempo.")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (ticket == generation) finish("Não foi possível transmitir. Verifique a cópia no aparelho e a rede Wi-Fi do receptor.")
            } finally { opened?.close() }
        }
    }

    Column {
        Top("Transmitir com Google Cast", vm::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)
            .padding(bottom=LocalPlayerInset.current+24.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) content@{
            if (unavailable) {
                Text("Use um celular com Google Play Services e um perfil sem controle parental para transmitir.")
                return@content
            }
            Text("Receptor", style=MaterialTheme.typography.titleLarge)
            if (context != null) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    AndroidView(factory={ ctx ->
                        MediaRouteButton(android.view.ContextThemeWrapper(ctx,R.style.CastDialogTheme)).apply {
                            contentDescription = "Escolher receptor Google Cast"
                            CastButtonFactory.setUpMediaRouteButton(app, this)
                        }
                    },modifier=Modifier.size(56.dp))
                    Text(receiver?.castDevice?.friendlyName ?: "Escolha um aparelho na mesma rede Wi-Fi.")
                }
            } else if (notice.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
            else TextButton(onClick={attempt++}) { Text("Tentar novamente") }
            if (notice.isNotEmpty()) Text(notice,color=muted)
            HorizontalDivider()
            val active = sending
            val selected = active?.song ?: song
            Text(selected?.title ?: "Escolha uma música na biblioteca",style=MaterialTheme.typography.titleLarge)
            if (selected != null) Text(selected.artist,color=muted)
            if (active == null) {
                Text("Transmita a faixa atual a partir do ponto em que está. Use uma cópia no aparelho e mantenha esta tela aberta.", color=muted)
                val eligible = song != null && app.canCast(profile,song)
                if (song != null && !eligible) Text("Escolha uma faixa local autorizada em formato compatível.")
                Button(onClick={confirmation=song},enabled=receiver!=null && eligible && !busy) { Text("Transmitir faixa") }
            } else {
                if (active.accepted) {
                    Text(millisText(position) + if (active.song.duration>0) " / "+millisText(active.song.duration) else "")
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        TextButton(onClick={ if(active.ownsMedia) active.remote.seek(MediaSeekOptions.Builder()
                            .setPosition((position-15000).coerceAtLeast(0)).build()) }) { Text("−15 s") }
                        Button(onClick={ if(active.ownsMedia) { if(playing) active.remote.pause() else active.remote.play() } }) {
                            Text(if(playing) "Pausar" else "Reproduzir")
                        }
                        TextButton(onClick={ if(active.ownsMedia) active.remote.seek(MediaSeekOptions.Builder()
                            .setPosition((position+15000).coerceAtMost(active.song.duration.takeIf { it>0 } ?: Long.MAX_VALUE)).build()) }) { Text("+15 s") }
                    }
                }
                OutlinedButton(onClick={ finish("Transmissão encerrada.") }) { Text("Encerrar transmissão") }
            }
        }
    }
    confirmation?.let { selected ->
        AlertDialog(onDismissRequest={confirmation=null},title={Text("Transmitir esta faixa?")},
            text={Text("O receptor poderá ler o áudio de “${selected.title}” por uma conexão local sem criptografia. Use uma rede de confiança e músicas autorizadas. O acesso termina ao sair desta tela ou após duas horas.")},
            confirmButton={ TextButton(onClick={confirmation=null; start(selected)}) { Text("Transmitir") } },
            dismissButton={ TextButton(onClick={confirmation=null}) { Text("Cancelar") } })
    }
}
