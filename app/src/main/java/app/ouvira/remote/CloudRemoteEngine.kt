package app.ouvira

import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

internal interface CloudRemotePlayback {
    fun snapshot(): CloudPlaybackState
    fun execute(command: CloudRemoteCommand): CloudCommandOutcome
}

internal class LibraryModelPlayback(private val vm: LibraryModel) : CloudRemotePlayback {
    override fun snapshot(): CloudPlaybackState {
        val c = vm.controller
        val song = vm.library.value.byId[vm.current]
        val queueSize = c?.mediaItemCount ?: vm.queue.size
        val rawIndex = c?.currentMediaItemIndex ?: vm.index
        val playing = vm.playing
        val pos = c?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val dur = c?.duration?.takeIf { it > 0L } ?: song?.duration?.coerceAtLeast(0L) ?: 0L
        val volPct = c?.volume?.let { (it * 100f).roundToInt().coerceIn(0, 100) } ?: 100
        val status = when {
            playing -> "playing"
            song != null || queueSize > 0 -> "paused"
            else -> "idle"
        }
        return CloudPlaybackState.sanitized(
            playing = playing,
            playbackStatus = status,
            title = song?.title.orEmpty(),
            artist = song?.artist.orEmpty(),
            album = song?.album.orEmpty(),
            positionMs = pos,
            durationMs = dur,
            volumePct = volPct,
            shuffle = c?.shuffleModeEnabled ?: vm.shuffle,
            repeat = c?.repeatMode ?: vm.repeat,
            queueSize = queueSize,
            currentIndex = if (queueSize > 0) rawIndex else -1
        )
    }

    override fun execute(command: CloudRemoteCommand): CloudCommandOutcome {
        val c = vm.controller ?: return CloudCommandOutcome("rejected", "Player ainda não conectado.")
        if (FamilyGate.isProtected(vm.app, vm.app.profiles.active.id)) {
            val target = when (command.type) {
                "next" -> c.nextMediaItemIndex
                "previous" -> c.previousMediaItemIndex.takeIf { it >= 0 } ?: c.currentMediaItemIndex
                "play", "toggle" -> if (c.playbackState == Player.STATE_ENDED) 0 else c.currentMediaItemIndex
                "seek" -> c.currentMediaItemIndex
                else -> null
            }
            if (target != null && !(command.type == "toggle" && c.isPlaying)) {
                val song = if (target in 0 until c.mediaItemCount) vm.library.value.byId[c.getMediaItemAt(target).mediaId] else null
                if (song == null || !vm.app.permits(song)) return CloudCommandOutcome("rejected", "Faixa indisponível para este perfil.")
            }
        }
        return when (command.type) {
            "play" -> {
                if (c.mediaItemCount == 0) {
                    CloudCommandOutcome("rejected", "Fila vazia neste aparelho.")
                } else {
                    if (c.playbackState == Player.STATE_ENDED) c.seekToDefaultPosition(0)
                    c.prepare()
                    c.play()
                    CloudCommandOutcome("executed", "Reprodução iniciada.")
                }
            }
            "pause" -> {
                c.pause()
                CloudCommandOutcome("executed", "Reprodução pausada.")
            }
            "toggle" -> {
                if (c.mediaItemCount == 0) {
                    CloudCommandOutcome("rejected", "Fila vazia neste aparelho.")
                } else {
                    vm.toggle()
                    CloudCommandOutcome("executed", if (vm.playing) "Pausado." else "Tocando.")
                }
            }
            "next" -> {
                if (c.mediaItemCount == 0) {
                    CloudCommandOutcome("rejected", "Fila vazia.")
                } else {
                    c.seekToNextMediaItem()
                    CloudCommandOutcome("executed", "Próxima faixa.")
                }
            }
            "previous" -> {
                if (c.mediaItemCount == 0) {
                    CloudCommandOutcome("rejected", "Fila vazia.")
                } else {
                    c.seekToPrevious()
                    CloudCommandOutcome("executed", "Faixa anterior.")
                }
            }
            "seek" -> {
                val targetMs = command.payload.number("positionMs", 0L, 604_800_000L)
                c.seekTo(targetMs)
                CloudCommandOutcome("executed", "Posição ajustada para ${millisText(targetMs)}.")
            }
            "set_volume" -> {
                val pct = command.payload.number("volumePct", 0L, 100L).toInt()
                if (pct / 100f > FamilyGate.volumeLimit(vm.app, vm.app.profiles.active.id))
                    return CloudCommandOutcome("rejected", "Acima do limite de volume deste perfil.")
                c.volume = (pct / 100f).coerceIn(0f, 1f)
                CloudCommandOutcome("executed", "Volume em $pct%.")
            }
            "set_shuffle" -> {
                val enabled = command.payload.get("enabled") as Boolean
                c.shuffleModeEnabled = enabled
                CloudCommandOutcome("executed", if (enabled) "Aleatório ligado." else "Aleatório desligado.")
            }
            "set_repeat" -> {
                val mode = command.payload.number("mode", 0L, 2L).toInt()
                c.repeatMode = mode
                val label = when (mode) {
                    1 -> "Repetir 1 faixa"
                    2 -> "Repetir fila"
                    else -> "Repetição desligada"
                }
                CloudCommandOutcome("executed", label)
            }
            else -> CloudCommandOutcome("rejected", "Comando não suportado.")
        }
    }
}

internal data class CloudSentRecord(
    val id: String,
    val target: String,
    val spec: CloudCommandSpec,
    val status: String,
    val message: String,
    val deduplicated: Boolean = false,
    val retryable: Boolean = false
)

internal data class CloudReceivedRecord(
    val id: String,
    val type: String,
    val status: String,
    val message: String
)

internal data class CloudPollSummary(
    val enabled: Boolean,
    val processed: List<CloudReceivedRecord>
)

internal class CloudRemoteEngine(
    private val api: CloudRemoteApi,
    private val playback: CloudRemotePlayback,
    private val platform: String = "android",
    private val presenceTtlSec: Int = CLOUD_PRESENCE_TTL_SEC,
    private val commandTtlSec: Int = CLOUD_COMMAND_TTL_SEC
) {
    private val processedIds = LinkedHashSet<String>()

    suspend fun setHostEnabled(enabled: Boolean): CloudPresenceReply {
        val state = if (enabled) playback.snapshot() else null
        return api.presence(enabled, platform, state, presenceTtlSec)
    }

    suspend fun heartbeat(): CloudPresenceReply =
        api.presence(true, platform, playback.snapshot(), presenceTtlSec)

    suspend fun refreshDevices(): CloudDevicesReply = api.devices()

    suspend fun sendCommand(
        targetDeviceId: String,
        spec: CloudCommandSpec,
        commandId: String = syncId()
    ): CloudSendReply = api.send(targetDeviceId, spec, commandId, commandTtlSec)

    suspend fun checkCommand(commandId: String): CloudRemoteCommand = api.status(commandId)

    suspend fun revokeDevice(targetDeviceId: String): CloudRevokeReply = api.revoke(targetDeviceId)

    suspend fun pollAndExecute(limit: Int = 10): CloudPollSummary {
        val polled = api.poll(limit)
        if (!polled.enabled) return CloudPollSummary(false, emptyList())
        val serverMs = parseIsoUtcMillis(polled.serverNow)
        val records = mutableListOf<CloudReceivedRecord>()
        for (cmd in polled.commands) {
            if (!rememberProcessed(cmd.id)) continue
            val expMs = parseIsoUtcMillis(cmd.expiresAt)
            val outcome = if (expMs > 0L && serverMs > 0L && expMs <= serverMs) {
                CloudCommandOutcome("expired", "Comando expirado antes da execução.")
            } else {
                try {
                    playback.execute(cmd)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    CloudCommandOutcome("rejected", "Não foi possível executar o comando neste aparelho.")
                }
            }
            val acked = api.ack(cmd.id, outcome, playback.snapshot())
            records += CloudReceivedRecord(
                id = acked.command.id,
                type = acked.command.type,
                status = acked.command.status,
                message = acked.command.message.ifBlank { outcome.cleanMessage }
            )
        }
        return CloudPollSummary(true, records)
    }

    private fun rememberProcessed(id: String): Boolean {
        if (!processedIds.add(id)) return false
        if (processedIds.size > 300) {
            val oldest = processedIds.iterator().next()
            processedIds.remove(oldest)
        }
        return true
    }
}
