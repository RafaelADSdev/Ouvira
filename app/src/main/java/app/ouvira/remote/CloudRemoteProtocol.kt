package app.ouvira

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal const val CLOUD_CONNECT_PROTOCOL = "ouvira-cloud-connect/1"
internal const val CLOUD_PRESENCE_TTL_SEC = 45
internal const val CLOUD_COMMAND_TTL_SEC = 30

private const val MAX_REMOTE_MS = 604_800_000L
private const val MAX_REMOTE_TEXT = 200
private const val MAX_ACK_MESSAGE = 160

private val validPlatforms = setOf("android", "web", "windows", "tv")
private val validPlaybackStatuses = setOf("idle", "playing", "paused", "awaiting_interaction", "unavailable")
private val validCommandTypes = setOf(
    "play", "pause", "toggle", "next", "previous",
    "seek", "set_volume", "set_shuffle", "set_repeat"
)
private val validAckStatuses = setOf("executed", "awaiting_interaction", "rejected", "expired")

private val forbiddenRemoteText = Regex(
    """(?i)(?:[\p{C}]|[^\s@]+@[^\s@]+\.[^\s@]+|[a-z][a-z0-9+.-]*://|\b(?:content|file|mailto|magnet|blob|urn|spotify):\S|\bdata:[a-z]+/|\bwww\.\S|\b[a-z0-9-]+\.(?:com|net|org|app|io|gl|be|br|ly|co)(?::[0-9]+)?/\S|\b[a-z]:[\\/]|\\\\\S|(?:^|[\s"'(])~?/(?:storage|sdcard|emulated|data|mnt|media|home|users|volumes|private|system|root|var|tmp|etc)(?:/|$)|(?:^|[\s"'(])~/|[\\/][^\\/]*\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff?|alac|lrc|m3u8?)\s*$|eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}|\bbearer\s+\S|\bsb_secret_\S)"""
)

internal fun sanitizeCloudRemoteText(raw: String, maxLen: Int = MAX_REMOTE_TEXT): String {
    val clean = raw.replace(Regex("""[\p{C}]+"""), " ").replace(Regex("""\s+"""), " ").trim()
    if (clean.isEmpty() || forbiddenRemoteText.containsMatchIn(clean)) return ""
    return clean.take(maxLen).trim()
}

internal fun parseIsoUtcMillis(iso: String?): Long =
    if (iso.isNullOrBlank()) 0L else runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)

internal data class CloudPlaybackState(
    val playing: Boolean = false,
    val playbackStatus: String = "idle",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volumePct: Int = 100,
    val shuffle: Boolean = false,
    val repeat: Int = 0,
    val queueSize: Int = 0,
    val currentIndex: Int = -1
) {
    init {
        require(playbackStatus in validPlaybackStatuses)
        require(title.length <= MAX_REMOTE_TEXT && !forbiddenRemoteText.containsMatchIn(title))
        require(artist.length <= MAX_REMOTE_TEXT && !forbiddenRemoteText.containsMatchIn(artist))
        require(album.length <= MAX_REMOTE_TEXT && !forbiddenRemoteText.containsMatchIn(album))
        require(positionMs in 0L..MAX_REMOTE_MS && durationMs in 0L..MAX_REMOTE_MS)
        require(volumePct in 0..100 && repeat in 0..2 && queueSize in 0..5000)
        require(currentIndex == -1 || (queueSize > 0 && currentIndex in 0 until queueSize))
    }

    fun json(): JSONObject = JSONObject()
        .put("playing", playing)
        .put("playbackStatus", playbackStatus)
        .put("title", title)
        .put("artist", artist)
        .put("album", album)
        .put("positionMs", positionMs)
        .put("durationMs", durationMs)
        .put("volumePct", volumePct)
        .put("shuffle", shuffle)
        .put("repeat", repeat)
        .put("queueSize", queueSize)
        .put("currentIndex", currentIndex)

    companion object {
        private val exactKeys = setOf(
            "playing", "playbackStatus", "title", "artist", "album",
            "positionMs", "durationMs", "volumePct", "shuffle", "repeat",
            "queueSize", "currentIndex"
        )

        fun sanitized(
            playing: Boolean,
            playbackStatus: String,
            title: String,
            artist: String,
            album: String,
            positionMs: Long,
            durationMs: Long,
            volumePct: Int,
            shuffle: Boolean,
            repeat: Int,
            queueSize: Int,
            currentIndex: Int
        ): CloudPlaybackState {
            val safeQueue = queueSize.coerceIn(0, 5000)
            val safeIndex = if (safeQueue == 0 || currentIndex !in 0 until safeQueue) -1 else currentIndex
            val safeStatus = if (playbackStatus in validPlaybackStatuses) playbackStatus else if (playing) "playing" else "idle"
            return CloudPlaybackState(
                playing = playing,
                playbackStatus = safeStatus,
                title = sanitizeCloudRemoteText(title, MAX_REMOTE_TEXT),
                artist = sanitizeCloudRemoteText(artist, MAX_REMOTE_TEXT),
                album = sanitizeCloudRemoteText(album, MAX_REMOTE_TEXT),
                positionMs = positionMs.coerceIn(0L, MAX_REMOTE_MS),
                durationMs = durationMs.coerceIn(0L, MAX_REMOTE_MS),
                volumePct = volumePct.coerceIn(0, 100),
                shuffle = shuffle,
                repeat = repeat.coerceIn(0, 2),
                queueSize = safeQueue,
                currentIndex = safeIndex
            )
        }

        fun parse(obj: JSONObject): CloudPlaybackState {
            require(obj.keys().asSequence().toSet() == exactKeys)
            val idxRaw = obj.get("currentIndex")
            require(idxRaw is Int || idxRaw is Long)
            val idx = (idxRaw as Number).toInt()
            return CloudPlaybackState(
                playing = obj.get("playing") as Boolean,
                playbackStatus = obj.getString("playbackStatus"),
                title = obj.getString("title"),
                artist = obj.getString("artist"),
                album = obj.getString("album"),
                positionMs = obj.number("positionMs", 0L, MAX_REMOTE_MS),
                durationMs = obj.number("durationMs", 0L, MAX_REMOTE_MS),
                volumePct = obj.number("volumePct", 0L, 100L).toInt(),
                shuffle = obj.get("shuffle") as Boolean,
                repeat = obj.number("repeat", 0L, 2L).toInt(),
                queueSize = obj.number("queueSize", 0L, 5000L).toInt(),
                currentIndex = idx
            )
        }
    }
}

internal data class CloudCommandSpec(val type: String, val payload: JSONObject = JSONObject()) {
    init {
        require(type in validCommandTypes)
        val keys = payload.keys().asSequence().toSet()
        when (type) {
            "play", "pause", "toggle", "next", "previous" -> require(keys.isEmpty())
            "seek" -> {
                require(keys == setOf("positionMs"))
                payload.number("positionMs", 0L, MAX_REMOTE_MS)
            }
            "set_volume" -> {
                require(keys == setOf("volumePct"))
                payload.number("volumePct", 0L, 100L)
            }
            "set_shuffle" -> {
                require(keys == setOf("enabled"))
                require(payload.get("enabled") is Boolean)
            }
            "set_repeat" -> {
                require(keys == setOf("mode"))
                payload.number("mode", 0L, 2L)
            }
        }
    }

    companion object {
        fun play() = CloudCommandSpec("play")
        fun pause() = CloudCommandSpec("pause")
        fun toggle() = CloudCommandSpec("toggle")
        fun next() = CloudCommandSpec("next")
        fun previous() = CloudCommandSpec("previous")
        fun seek(positionMs: Long) = CloudCommandSpec(
            "seek",
            JSONObject().put("positionMs", positionMs.coerceIn(0L, MAX_REMOTE_MS))
        )
        fun setVolume(volumePct: Int) = CloudCommandSpec(
            "set_volume",
            JSONObject().put("volumePct", volumePct.coerceIn(0, 100))
        )
        fun setShuffle(enabled: Boolean) = CloudCommandSpec(
            "set_shuffle",
            JSONObject().put("enabled", enabled)
        )
        fun setRepeat(mode: Int) = CloudCommandSpec(
            "set_repeat",
            JSONObject().put("mode", mode.coerceIn(0, 2))
        )
    }
}

internal data class CloudRemoteDevice(
    val id: String,
    val label: String,
    val revoked: Boolean,
    val self: Boolean,
    val platform: String?,
    val online: Boolean,
    val acceptCommands: Boolean,
    val updatedAt: String?,
    val expiresAt: String?,
    val state: CloudPlaybackState?
) {
    companion object {
        fun parse(obj: JSONObject): CloudRemoteDevice {
            val plat = if (obj.isNull("platform")) null else obj.optString("platform").takeIf { it.isNotBlank() }
            val stateObj = if (obj.isNull("state")) null else obj.optJSONObject("state")
            val parsedState = stateObj?.let { runCatching { CloudPlaybackState.parse(it) }.getOrNull() }
            return CloudRemoteDevice(
                id = obj.getString("id").syncUuid(),
                label = obj.getString("label"),
                revoked = obj.get("revoked") as Boolean,
                self = obj.get("self") as Boolean,
                platform = plat,
                online = obj.get("online") as Boolean,
                acceptCommands = obj.get("acceptCommands") as Boolean,
                updatedAt = if (obj.isNull("updatedAt")) null else obj.optString("updatedAt").takeIf { it.isNotBlank() },
                expiresAt = if (obj.isNull("expiresAt")) null else obj.optString("expiresAt").takeIf { it.isNotBlank() },
                state = parsedState
            )
        }
    }
}

internal data class CloudRemoteCommand(
    val id: String,
    val sender: String,
    val target: String,
    val type: String,
    val payload: JSONObject,
    val status: String,
    val message: String,
    val createdAt: String?,
    val expiresAt: String?,
    val ackedAt: String?
) {
    companion object {
        fun parse(obj: JSONObject): CloudRemoteCommand {
            val type = obj.getString("type")
            val payload = obj.optJSONObject("payload") ?: JSONObject()
            CloudCommandSpec(type, payload)
            return CloudRemoteCommand(
                id = obj.getString("id").syncUuid(),
                sender = obj.getString("sender").syncUuid(),
                target = obj.getString("target").syncUuid(),
                type = type,
                payload = payload,
                status = obj.getString("status"),
                message = obj.optString("message", ""),
                createdAt = if (obj.isNull("createdAt")) null else obj.optString("createdAt").takeIf { it.isNotBlank() },
                expiresAt = if (obj.isNull("expiresAt")) null else obj.optString("expiresAt").takeIf { it.isNotBlank() },
                ackedAt = if (obj.isNull("ackedAt")) null else obj.optString("ackedAt").takeIf { it.isNotBlank() }
            )
        }
    }
}

internal data class CloudCommandOutcome(val status: String, val message: String) {
    val cleanStatus: String get() = if (status in validAckStatuses) status else "rejected"
    val cleanMessage: String get() = sanitizeCloudRemoteText(message, MAX_ACK_MESSAGE)
}

internal data class CloudPresenceReply(
    val enabled: Boolean,
    val expiresAt: String?,
    val serverNow: String?
)

internal data class CloudDevicesReply(
    val serverNow: String?,
    val devices: List<CloudRemoteDevice>
)

internal data class CloudSendReply(
    val deduplicated: Boolean,
    val serverNow: String?,
    val command: CloudRemoteCommand
)

internal data class CloudPollReply(
    val enabled: Boolean,
    val serverNow: String?,
    val commands: List<CloudRemoteCommand>
)

internal data class CloudAckReply(
    val alreadyFinalized: Boolean,
    val serverNow: String?,
    val command: CloudRemoteCommand
)

internal data class CloudRevokeReply(
    val revoked: Boolean,
    val target: String,
    val selfRevoked: Boolean,
    val serverNow: String?
)

internal class CloudRemoteApi(private val rpc: CloudRpc) {
    suspend fun presence(
        enabled: Boolean,
        platform: String,
        state: CloudPlaybackState?,
        ttlSec: Int = CLOUD_PRESENCE_TTL_SEC
    ): CloudPresenceReply {
        require(platform in validPlatforms)
        require(ttlSec in 1..120)
        val body = JSONObject()
            .put("p_enabled", enabled)
            .put("p_platform", platform)
            .put("p_state", if (enabled && state != null) state.json() else JSONObject.NULL)
            .put("p_ttl_sec", ttlSec)
        val res = rpc.call("connect_presence", body)
        return CloudPresenceReply(
            enabled = res.get("enabled") as Boolean,
            expiresAt = if (res.isNull("expiresAt")) null else res.optString("expiresAt").takeIf { it.isNotBlank() },
            serverNow = if (res.isNull("serverNow")) null else res.optString("serverNow").takeIf { it.isNotBlank() }
        )
    }

    suspend fun devices(): CloudDevicesReply {
        val res = rpc.call("connect_devices", JSONObject())
        val rows: JSONArray = res.getJSONArray("devices")
        val list = List(rows.length()) { i -> CloudRemoteDevice.parse(rows.getJSONObject(i)) }
        return CloudDevicesReply(
            serverNow = if (res.isNull("serverNow")) null else res.optString("serverNow").takeIf { it.isNotBlank() },
            devices = list
        )
    }

    suspend fun send(
        targetDeviceId: String,
        spec: CloudCommandSpec,
        commandId: String = syncId(),
        ttlSec: Int = CLOUD_COMMAND_TTL_SEC
    ): CloudSendReply {
        targetDeviceId.syncUuid()
        commandId.syncUuid()
        require(ttlSec in 1..60)
        val body = JSONObject()
            .put("p_target", targetDeviceId)
            .put("p_command", commandId)
            .put("p_type", spec.type)
            .put("p_payload", spec.payload)
            .put("p_ttl_sec", ttlSec)
        val res = rpc.call("connect_send", body)
        return CloudSendReply(
            deduplicated = res.get("deduplicated") as Boolean,
            serverNow = if (res.isNull("serverNow")) null else res.optString("serverNow").takeIf { it.isNotBlank() },
            command = CloudRemoteCommand.parse(res.getJSONObject("command"))
        )
    }

    suspend fun poll(limit: Int = 10): CloudPollReply {
        require(limit in 1..20)
        val res = rpc.call("connect_poll", JSONObject().put("p_limit", limit))
        val rows = res.getJSONArray("commands")
        val list = List(rows.length()) { i -> CloudRemoteCommand.parse(rows.getJSONObject(i)) }
        return CloudPollReply(
            enabled = res.get("enabled") as Boolean,
            serverNow = if (res.isNull("serverNow")) null else res.optString("serverNow").takeIf { it.isNotBlank() },
            commands = list
        )
    }

    suspend fun ack(
        commandId: String,
        outcome: CloudCommandOutcome,
        state: CloudPlaybackState?
    ): CloudAckReply {
        commandId.syncUuid()
        val body = JSONObject()
            .put("p_command", commandId)
            .put("p_status", outcome.cleanStatus)
            .put("p_message", outcome.cleanMessage)
            .put("p_state", state?.json() ?: JSONObject.NULL)
        val res = rpc.call("connect_ack", body)
        return CloudAckReply(
            alreadyFinalized = res.get("alreadyFinalized") as Boolean,
            serverNow = if (res.isNull("serverNow")) null else res.optString("serverNow").takeIf { it.isNotBlank() },
            command = CloudRemoteCommand.parse(res.getJSONObject("command"))
        )
    }

    suspend fun status(commandId: String): CloudRemoteCommand {
        commandId.syncUuid()
        val res = rpc.call("connect_status", JSONObject().put("p_command", commandId))
        return CloudRemoteCommand.parse(res.getJSONObject("command"))
    }

    suspend fun revoke(targetDeviceId: String): CloudRevokeReply {
        targetDeviceId.syncUuid()
        val res = rpc.call("connect_revoke", JSONObject().put("p_target", targetDeviceId))
        return CloudRevokeReply(
            revoked = res.get("revoked") as Boolean,
            target = res.getString("target").syncUuid(),
            selfRevoked = res.get("selfRevoked") as Boolean,
            serverNow = if (res.isNull("serverNow")) null else res.optString("serverNow").takeIf { it.isNotBlank() }
        )
    }
}
