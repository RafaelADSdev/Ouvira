package app.ouvira

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import java.io.File
import android.graphics.BitmapFactory
import androidx.palette.graphics.Palette
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.graphics.luminance
import androidx.media3.common.Player
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable fun MiniPlayer(vm:LibraryModel,s:Song,art:Modifier,backdrop:androidx.compose.ui.graphics.layer.GraphicsLayer){
    val foreground=if(base.luminance()>.5f) Color(0xff101014) else Color.White
    Box(Modifier.padding(horizontal=9.dp,vertical=playerGap).fillMaxWidth()
        .shadow(9.dp,CircleShape,ambientColor=Color.Black.copy(.28f),spotColor=Color.Black.copy(.36f))
        .clip(CircleShape).semantics {
            customActions=listOf(CustomAccessibilityAction("Anterior"){vm.controller?.seekToPrevious();true})
        }.clickable(onClickLabel="Abrir player") { vm.full=true }.pointerInput(vm){
            var move=Offset.Zero
            detectDragGestures(onDragStart={move=Offset.Zero},onDragEnd={
                if(-move.y>30.dp.toPx() && -move.y>kotlin.math.abs(move.x))vm.full=true
                else if(move.x>46.dp.toPx())vm.controller?.seekToPrevious()
                else if(move.x< -46.dp.toPx())vm.controller?.seekToNextMediaItem()
            }){_,delta->move+=delta}
        }){
        PlayerGlass(backdrop)
        Row(Modifier.fillMaxWidth().heightIn(min=56.dp).padding(start=18.dp,end=9.dp,top=4.dp,bottom=4.dp),
            verticalAlignment=Alignment.CenterVertically){
            Cover(s,art.size(36.dp),8)
            Column(Modifier.weight(1f).padding(start=10.dp,end=4.dp)) {
                Label(s.title,16,foreground,FontWeight.Bold)
                Label(s.artist,14,foreground.copy(alpha=.72f),FontWeight.Medium)
            }
            Action(if(vm.playing) I.Pause else I.PlayArrow,if(vm.playing)"Pausar" else "Reproduzir",foreground,36){vm.toggle()}
            Action(I.FastForward,"Próxima",foreground,34){vm.controller?.seekToNextMediaItem()}
        }
    }
}
@Composable private fun PlaybackProgress(vm:LibraryModel,s:Song){
    var position by remember(s.id){mutableLongStateOf(0L)}
    var length by remember(s.id,s.duration){mutableLongStateOf(s.duration)}
    var scrubbing by remember(s.id){mutableStateOf<Float?>(null)}
    LaunchedEffect(s.id,vm.controller,vm.playing){
        while(isActive){
            vm.controller?.let {
                position=it.currentPosition.coerceAtLeast(0)
                if(it.duration>0)length=it.duration
            }
            delay(if(vm.playing)250 else 800)
        }
    }
    PlaybackProgressBar(
        positionMs = position,
        durationMs = length,
        scrubbing = scrubbing,
        onScrub = { scrubbing = it },
        onScrubFinished = { targetMs ->
            vm.controller?.seekTo(targetMs)
            scrubbing = null
        }
    )
}

@Composable internal fun PlaybackProgressBar(
    positionMs: Long,
    durationMs: Long,
    scrubbing: Float? = null,
    onScrub: (Float) -> Unit = {},
    onScrubFinished: (Long) -> Unit = {}
) {
    val fraction = scrubbing ?: (positionMs.toFloat() / maxOf(1L, durationMs)).coerceIn(0f, 1f)
    val shownPosition = (fraction * durationMs).toLong()
    val elapsedText = millisText(shownPosition)
    val totalText = if (durationMs > 0) millisText(durationMs) else "–:––"
    Column {
        Slider(
            value = fraction,
            onValueChange = onScrub,
            enabled = durationMs > 0,
            onValueChangeFinished = { onScrubFinished((fraction * durationMs).toLong()) },
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Posição da música"
                stateDescription = if (durationMs > 0) "$elapsedText de $totalText" else elapsedText
            }
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Label(elapsedText, 13, muted)
            Label(totalText, 13, muted)
        }
    }
}

@Composable private fun PlayerActions(
    playing: Boolean,
    shuffle: Boolean,
    repeat: Int,
    compact: Boolean,
    requestPlayFocus: Boolean,
    onShuffle: () -> Unit,
    onPrevious: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onRepeat: () -> Unit
) {
    val tv = isTelevision()
    val playFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    if (tv && requestPlayFocus) LaunchedEffect(playFocus) { playFocus.requestFocus() }
    val playSize = if (compact) 58.dp else 72.dp
    val playIconSize = if (compact) 32.dp else 38.dp
    val skipSize = if (compact) 32 else 36
    Row(
        Modifier.fillMaxWidth().padding(vertical = if (compact) 6.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        IconButton(
            onClick = onShuffle,
            modifier = Modifier.semantics {
                stateDescription = if (shuffle) "Ativado" else "Desativado"
            }
        ) {
            Icon(I.Shuffle, "Aleatório", tint = if (shuffle) lilac else muted, modifier = Modifier.size(22.dp))
        }
        Action(I.SkipPrevious, "Anterior", size = skipSize, click = onPrevious)
        Box(
            Modifier.size(playSize)
                .then(if (tv) Modifier.focusRequester(playFocus).onFocusChanged { focused = it.isFocused } else Modifier)
                .then(if (tv && focused) Modifier.border(4.dp, ink, CircleShape) else Modifier)
                .background(lilac, CircleShape)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onToggle),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                if (playing) I.Pause else I.PlayArrow,
                if (playing) "Pausar" else "Reproduzir",
                Modifier.size(playIconSize),
                tint = MaterialTheme.colorScheme.onPrimary
            )
        }
        Action(I.SkipNext, "Próxima", size = skipSize, click = onNext)
        IconButton(
            onClick = onRepeat,
            modifier = Modifier.semantics {
                stateDescription = when (repeat) {
                    1 -> "Repetir esta música"
                    2 -> "Repetir fila"
                    else -> "Desativada"
                }
            }
        ) {
            Icon(
                if (repeat == 1) I.RepeatOne else I.Repeat,
                "Repetição",
                tint = if (repeat == 0) muted else lilac,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

private data class PlayerToolItem(
    val key: String,
    val icon: ImageVector,
    val title: String,
    val detail: String?,
    val stateDetail: String,
    val active: Boolean
)

internal fun playerToolColumns(availableWidth: Dp, fontScale: Float): Int {
    val scale = fontScale.coerceAtLeast(1f)
    val minCellWidth = 136f * scale
    return if (availableWidth.value >= minCellWidth * 2f + 8f) 2 else 1
}

internal fun formatTimerClock(timerMillis: Long, locale: Locale): String? =
    if (timerMillis > 0L) SimpleDateFormat("HH:mm", locale).format(Date(timerMillis)) else null

@Composable internal fun PlayerToolsBar(
    hasLyrics: Boolean,
    queueCount: Int,
    equalizerLabel: String?,
    timerLabel: String?,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val items = listOf(
        PlayerToolItem(
            key = "lyrics",
            icon = I.Lyrics,
            title = "Letra",
            detail = null,
            stateDetail = if (hasLyrics) "Letra sincronizada disponível" else "Escolher arquivo de letra",
            active = false
        ),
        PlayerToolItem(
            key = "queue",
            icon = I.QueueMusic,
            title = "Fila",
            detail = null,
            stateDetail = when (queueCount) {
                0 -> "Fila vazia"
                1 -> "1 música na fila"
                else -> "$queueCount músicas na fila"
            },
            active = false
        ),
        PlayerToolItem(
            key = "eq",
            icon = I.Tune,
            title = "Equalizador",
            detail = equalizerLabel,
            stateDetail = equalizerLabel ?: EqPreset.FLAT.label,
            active = equalizerLabel != null
        ),
        PlayerToolItem(
            key = "timer",
            icon = I.Timer,
            title = "Temporizador",
            detail = timerLabel?.let { "Até $it" },
            stateDetail = if (timerLabel != null) "Ativo, para às $timerLabel" else "Desativado",
            active = timerLabel != null
        )
    )
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = playerToolColumns(maxWidth, fontScale)
        val compact = maxWidth < 316.dp
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (columns == 2) {
                items.chunked(2).forEach { pair ->
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEach { item ->
                            PlayerToolButton(
                                item = item,
                                compact = compact,
                                onClick = { onOpen(item.key) },
                                modifier = Modifier.weight(1f).fillMaxHeight()
                            )
                        }
                    }
                }
            } else {
                items.forEach { item ->
                    PlayerToolButton(
                        item = item,
                        compact = false,
                        onClick = { onOpen(item.key) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable private fun PlayerToolButton(
    item: PlayerToolItem,
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tv = isTelevision()
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    val active = item.active
    Surface(
        onClick = onClick,
        modifier = modifier
            .then(if (tv) Modifier.onFocusChanged { focused = it.isFocused } else Modifier)
            .semantics { stateDescription = item.stateDetail },
        shape = shape,
        color = if (active) tray else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (tv && focused) 3.dp else 1.dp,
            color = when {
                tv && focused -> ink
                active -> lilac.copy(alpha = 0.45f)
                else -> muted.copy(alpha = 0.18f)
            }
        )
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
        ) {
            Icon(
                item.icon,
                contentDescription = null,
                modifier = Modifier.size(if (compact) 18.dp else 20.dp),
                tint = if (active) lilac else ink.copy(alpha = 0.82f)
            )
            Column(Modifier.weight(1f)) {
                Label(
                    text = item.title,
                    modifier = Modifier.fillMaxWidth(),
                    size = if (compact) 13 else 14,
                    color = if (active) lilac else ink,
                    weight = FontWeight.Bold,
                    lines = 2
                )
                if (item.detail != null) {
                    Label(
                        text = item.detail,
                        size = if (compact) 11 else 12,
                        color = lilac,
                        weight = FontWeight.SemiBold,
                        lines = 1
                    )
                }
            }
        }
    }
}

@Composable private fun PlayerTopBar(onClose: () -> Unit, onMore: () -> Unit, compact: Boolean) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (compact) 48.dp else 56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Action(I.KeyboardArrowDown, "Recolher", size = 30, click = onClose)
        Label(
            "Tocando agora",
            16,
            weight = FontWeight.Bold,
            modifier = Modifier.weight(1f).semantics { heading() },
            lines = 2,
            align = TextAlign.Center
        )
        Action(I.MoreVert, "Opções da música", click = onMore)
    }
}

@Composable private fun TrackHeader(
    song: Song,
    titleSize: Int,
    largeText: Boolean,
    onFavorite: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label(song.title, titleSize, weight = FontWeight.ExtraBold, lines = if (largeText) 3 else 2)
            Label(song.artist, if (largeText) 16 else 17, muted, lines = if (largeText) 2 else 1)
        }
        Action(
            if (song.favorite) I.Favorite else I.FavoriteBorder,
            if (song.favorite) "Remover das favoritas" else "Favoritar",
            if (song.favorite) lilac else muted,
            28,
            onFavorite
        )
    }
}

@Composable private fun PlayerCover(song: Song, modifier: Modifier, radius: Int) {
    Cover(
        song = song,
        mod = modifier.shadow(
            elevation = 14.dp,
            shape = RoundedCornerShape(radius.dp),
            ambientColor = Color.Black.copy(alpha = 0.24f),
            spotColor = Color.Black.copy(alpha = 0.34f)
        ),
        rounded = radius
    )
}

@Composable private fun PlayerNotice(notice: String) {
    Label(
        text = notice,
        size = 13,
        color = lilac,
        weight = FontWeight.SemiBold,
        lines = 3,
        modifier = Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }
    )
}

@Composable internal fun PlayerContent(
    song: Song,
    playing: Boolean,
    shuffle: Boolean,
    repeat: Int,
    queueCount: Int,
    notice: String,
    equalizerLabel: String?,
    timerLabel: String?,
    active: Boolean,
    onClose: () -> Unit,
    onMore: () -> Unit,
    onFavorite: () -> Unit,
    onShuffle: () -> Unit,
    onPrevious: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onRepeat: () -> Unit,
    onOpenTool: (String) -> Unit,
    progress: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    art: Modifier = Modifier
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
        val isLandscape = maxWidth >= 520.dp && maxWidth > maxHeight
        val compactWidth = maxWidth < 350.dp
        val largeText = LocalDensity.current.fontScale >= 1.3f
        val horizontalPadding = if (compactWidth) 16.dp else 20.dp

        if (isLandscape) {
            Column(
                Modifier
                    .widthIn(max = 920.dp)
                    .fillMaxSize()
                    .padding(horizontal = horizontalPadding)
            ) {
                PlayerTopBar(onClose = onClose, onMore = onMore, compact = true)
                BoxWithConstraints(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(bottom = 12.dp)
                ) {
                    val paneHeight = maxHeight
                    val gap = if (maxWidth >= 700.dp) 24.dp else 18.dp
                    val coverSize = minOf(
                        (paneHeight - 16.dp).coerceAtLeast(136.dp),
                        maxWidth * 0.38f,
                        340.dp
                    )
                    val controlsCompact = paneHeight < 380.dp || (maxWidth - coverSize - gap) < 340.dp
                    Row(
                        Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.width(coverSize).fillMaxHeight(),
                            contentAlignment = Alignment.Center
                        ) {
                            PlayerCover(song = song, modifier = art.size(coverSize), radius = 22)
                        }
                        Column(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = paneHeight)
                                    .padding(vertical = 4.dp),
                                verticalArrangement = Arrangement.Center
                            ) {
                                TrackHeader(
                                    song = song,
                                    titleSize = 22,
                                    largeText = largeText,
                                    onFavorite = onFavorite
                                )
                                if (notice.isNotEmpty()) PlayerNotice(notice)
                                Spacer(Modifier.height(4.dp))
                                progress()
                                PlayerActions(
                                    playing = playing,
                                    shuffle = shuffle,
                                    repeat = repeat,
                                    compact = controlsCompact,
                                    requestPlayFocus = active,
                                    onShuffle = onShuffle,
                                    onPrevious = onPrevious,
                                    onToggle = onToggle,
                                    onNext = onNext,
                                    onRepeat = onRepeat
                                )
                                PlayerToolsBar(
                                    hasLyrics = song.lyrics.isNotEmpty(),
                                    queueCount = queueCount,
                                    equalizerLabel = equalizerLabel,
                                    timerLabel = timerLabel,
                                    onOpen = onOpenTool,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        } else {
            val contentWidth = (minOf(maxWidth, 550.dp) - horizontalPadding * 2).coerceAtLeast(200.dp)
            val coverSize = minOf(
                contentWidth - if (compactWidth) 16.dp else 24.dp,
                (maxHeight - 432.dp).coerceAtLeast(if (compactWidth) 168.dp else 184.dp),
                if (largeText) 220.dp else 380.dp
            )
            Column(
                Modifier
                    .widthIn(max = 550.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .padding(horizontal = horizontalPadding)
                    .padding(bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                PlayerTopBar(onClose = onClose, onMore = onMore, compact = false)
                PlayerCover(
                    song = song,
                    modifier = Modifier.padding(vertical = 8.dp).then(art).size(coverSize),
                    radius = 24
                )
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TrackHeader(
                        song = song,
                        titleSize = if (compactWidth) 23 else 26,
                        largeText = largeText,
                        onFavorite = onFavorite,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    if (notice.isNotEmpty()) PlayerNotice(notice)
                    progress()
                    PlayerActions(
                        playing = playing,
                        shuffle = shuffle,
                        repeat = repeat,
                        compact = compactWidth,
                        requestPlayFocus = active,
                        onShuffle = onShuffle,
                        onPrevious = onPrevious,
                        onToggle = onToggle,
                        onNext = onNext,
                        onRepeat = onRepeat
                    )
                }
                PlayerToolsBar(
                    hasLyrics = song.lyrics.isNotEmpty(),
                    queueCount = queueCount,
                    equalizerLabel = equalizerLabel,
                    timerLabel = timerLabel,
                    onOpen = onOpenTool,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable fun PlayerScreen(vm:LibraryModel,s:Song,o:Options,art:Modifier) {
    val haptic=LocalHapticFeedback.current
    val accent=lilac
    val hint by produceState(accent,s.art,o.dynamic,accent) {
        value=if(s.art.isEmpty() || !o.dynamic) accent else withContext(Dispatchers.IO){
            val bitmap=BitmapFactory.decodeFile(s.art,BitmapFactory.Options().apply {inSampleSize=4})
            if(bitmap==null)accent else try{Color(Palette.from(bitmap).generate().getVibrantColor(accent.toArgb()))}
            finally{bitmap.recycle()}
        }
    }
    val tint by animateColorAsState(if(o.dynamic)lerp(base,hint,if(base.luminance()>.6f).20f else .32f) else base,tween(520),label="Cor da capa")
    val notice by vm.app.playback.notice.collectAsStateWithLifecycle()
    val timer by vm.app.playback.timer.collectAsStateWithLifecycle()
    val owner = vm.app.profiles.active
    val soundState by owner.sound.state.collectAsStateWithLifecycle()
    val effectiveOptions = soundState.options(o)
    val equalizerLabel = effectiveOptions.eqPreset.takeIf { it != EqPreset.FLAT }?.label
    val locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT
    val timerLabel = remember(timer, locale) { formatTimerClock(timer, locale) }

    PlayerContent(
        song = s,
        playing = vm.playing,
        shuffle = vm.shuffle,
        repeat = vm.repeat,
        queueCount = vm.queue.size,
        notice = notice,
        equalizerLabel = equalizerLabel,
        timerLabel = timerLabel,
        active = vm.full,
        art = art,
        onClose = { vm.full = false },
        onMore = { vm.panel = Panel("song", s.id) },
        onFavorite = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            vm.task { vm.dao.like(s.id) }
        },
        onShuffle = { vm.controller?.shuffleModeEnabled = !vm.shuffle },
        onPrevious = { vm.controller?.seekToPrevious() },
        onToggle = { vm.toggle() },
        onNext = { vm.controller?.seekToNextMediaItem() },
        onRepeat = { vm.controller?.repeatMode = when (vm.repeat) { 0 -> 2; 2 -> 1; else -> 0 } },
        onOpenTool = { vm.show(it) },
        progress = { PlaybackProgress(vm, s) },
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(tint, base, base)))
            .systemBarsPadding()
            .pointerInput(Unit) {
                var dist = Offset.Zero
                detectDragGestures(
                    onDragStart = { dist = Offset.Zero },
                    onDragEnd = {
                        if (dist.y > 76.dp.toPx() && dist.y > kotlin.math.abs(dist.x)) vm.full = false
                        else if (dist.x > 68.dp.toPx()) vm.controller?.seekToPrevious()
                        else if (dist.x < -68.dp.toPx()) vm.controller?.seekToNextMediaItem()
                    }
                ) { _, delta -> dist += delta }
            }
    )
}
