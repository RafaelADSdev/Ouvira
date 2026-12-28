package app.ouvira

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudRemoteTest {
    private class FakePlayback(
        var state: CloudPlaybackState = CloudPlaybackState.sanitized(
            playing = false,
            playbackStatus = "paused",
            title = "Aurora em Lilás",
            artist = "Ouvira",
            album = "Piloto",
            positionMs = 5000L,
            durationMs = 180_000L,
            volumePct = 80,
            shuffle = false,
            repeat = 0,
            queueSize = 3,
            currentIndex = 0
        )
    ) : CloudRemotePlayback {
        val executed = mutableListOf<CloudRemoteCommand>()
        override fun snapshot(): CloudPlaybackState = state
        override fun execute(command: CloudRemoteCommand): CloudCommandOutcome {
            executed += command
            return when (command.type) {
                "play" -> {
                    state = state.copy(playing = true, playbackStatus = "playing")
                    CloudCommandOutcome("executed", "Tocando")
                }
                "set_volume" -> {
                    val pct = command.payload.getInt("volumePct")
                    state = state.copy(volumePct = pct)
                    CloudCommandOutcome("executed", "Volume $pct%")
                }
                "set_repeat" -> {
                    val mode = command.payload.getInt("mode")
                    state = state.copy(repeat = mode)
                    CloudCommandOutcome("executed", "Repetição $mode")
                }
                else -> CloudCommandOutcome("executed", "Ok")
            }
        }
    }

    @Test
    fun sanitizationBlocksPathsEmailsUrisAndTokensWhileKeepingNormalTitles() {
        assertEquals("AC/DC · 50/50", sanitizeCloudRemoteText("AC/DC · 50/50"))
        assertEquals("", sanitizeCloudRemoteText("ana@exemplo.com"))
        assertEquals("", sanitizeCloudRemoteText("https://drive.google.com/file/d/1"))
        assertEquals("", sanitizeCloudRemoteText("/storage/emulated/0/Music/a.mp3"))
        assertEquals("", sanitizeCloudRemoteText("C:\\Musicas\\a.mp3"))
        assertEquals("", sanitizeCloudRemoteText("Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.assinatura"))
        assertEquals("", sanitizeCloudRemoteText("sb_secret_chave_vazamento"))

        val clean = CloudPlaybackState.sanitized(
            playing = true,
            playbackStatus = "playing",
            title = "Re: Stacks",
            artist = "https://vaza.example/x",
            album = "Álbum",
            positionMs = 12_000L,
            durationMs = 200_000L,
            volumePct = 150,
            shuffle = true,
            repeat = 2,
            queueSize = 0,
            currentIndex = 0
        )
        assertEquals("", clean.artist)
        assertEquals(100, clean.volumePct)
        assertEquals(-1, clean.currentIndex)
        assertEquals(clean, CloudPlaybackState.parse(clean.json()))
    }

    @Test
    fun commandSpecsEnforceExactPayloads() {
        assertEquals("{}", CloudCommandSpec.next().payload.toString())
        assertEquals(45_000L, CloudCommandSpec.seek(45_000L).payload.getLong("positionMs"))
        assertEquals(65, CloudCommandSpec.setVolume(65).payload.getInt("volumePct"))
        assertEquals(true, CloudCommandSpec.setShuffle(true).payload.getBoolean("enabled"))
        assertEquals(2, CloudCommandSpec.setRepeat(2).payload.getInt("mode"))

        assertThrows(IllegalArgumentException::class.java) {
            CloudCommandSpec("play", JSONObject().put("extra", true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CloudCommandSpec("set_volume", JSONObject().put("volume", 0.5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CloudCommandSpec("set_repeat", JSONObject().put("mode", 3))
        }
    }

    @Test
    fun pollExecutesValidCommandsOnceRejectsExpiredAndSendsUpdatedStateAck() = runBlocking {
        val playback = FakePlayback()
        val senderId = syncId()
        val selfId = syncId()
        val validCmdId = syncId()
        val expiredCmdId = syncId()
        val acks = mutableListOf<JSONObject>()

        val rpc = CloudRpc { method, body ->
            when (method) {
                "connect_poll" -> JSONObject()
                    .put("enabled", true)
                    .put("serverNow", "2026-12-28T16:30:00.000Z")
                    .put(
                        "commands",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("id", validCmdId)
                                    .put("sender", senderId)
                                    .put("target", selfId)
                                    .put("type", "set_volume")
                                    .put("payload", JSONObject().put("volumePct", 42))
                                    .put("status", "pending")
                                    .put("message", "")
                                    .put("createdAt", "2026-12-28T16:29:50.000Z")
                                    .put("expiresAt", "2026-12-28T16:30:20.000Z")
                                    .put("ackedAt", JSONObject.NULL)
                            )
                            .put(
                                JSONObject()
                                    .put("id", expiredCmdId)
                                    .put("sender", senderId)
                                    .put("target", selfId)
                                    .put("type", "play")
                                    .put("payload", JSONObject())
                                    .put("status", "pending")
                                    .put("message", "")
                                    .put("createdAt", "2026-12-28T16:29:00.000Z")
                                    .put("expiresAt", "2026-12-28T16:29:59.000Z")
                                    .put("ackedAt", JSONObject.NULL)
                            )
                    )
                "connect_ack" -> {
                    acks += body
                    JSONObject()
                        .put("alreadyFinalized", false)
                        .put("serverNow", "2026-12-28T16:30:01.000Z")
                        .put(
                            "command",
                            JSONObject()
                                .put("id", body.getString("p_command"))
                                .put("sender", senderId)
                                .put("target", selfId)
                                .put("type", if (body.getString("p_command") == validCmdId) "set_volume" else "play")
                                .put(
                                    "payload",
                                    if (body.getString("p_command") == validCmdId) JSONObject().put("volumePct", 42) else JSONObject()
                                )
                                .put("status", body.getString("p_status"))
                                .put("message", body.getString("p_message"))
                                .put("createdAt", "2026-12-28T16:29:50.000Z")
                                .put("expiresAt", "2026-12-28T16:30:20.000Z")
                                .put("ackedAt", "2026-12-28T16:30:01.000Z")
                        )
                }
                else -> error("RPC inesperado: $method")
            }
        }

        val engine = CloudRemoteEngine(CloudRemoteApi(rpc), playback, platform = "android")
        val first = engine.pollAndExecute()
        assertTrue(first.enabled)
        assertEquals(2, first.processed.size)
        assertEquals(1, playback.executed.size) // expirado não foi executado!
        assertEquals(42, playback.state.volumePct)
        assertEquals("executed", acks[0].getString("p_status"))
        assertEquals(42, acks[0].getJSONObject("p_state").getInt("volumePct"))
        assertEquals("expired", acks[1].getString("p_status"))

        // Segundo poll com os mesmos IDs é deduplicado localmente sem reexecução.
        val second = engine.pollAndExecute()
        assertTrue(second.processed.isEmpty())
        assertEquals(1, playback.executed.size)
    }

    @Test
    fun optInSendIdempotencyRevocationAndCancellationPropagateCleanly() = runBlocking {
        val playback = FakePlayback()
        val selfId = syncId()
        val targetId = syncId()
        val cmdId = syncId()
        var sendCalls = 0
        var lastPresenceEnabled: Boolean? = null

        val rpc = CloudRpc { method, body ->
            when (method) {
                "connect_presence" -> {
                    lastPresenceEnabled = body.getBoolean("p_enabled")
                    JSONObject()
                        .put("enabled", body.getBoolean("p_enabled"))
                        .put("device", selfId)
                        .put("expiresAt", if (body.getBoolean("p_enabled")) "2026-12-28T16:31:00.000Z" else JSONObject.NULL)
                        .put("serverNow", "2026-12-28T16:30:00.000Z")
                }
                "connect_send" -> {
                    sendCalls += 1
                    assertEquals(cmdId, body.getString("p_command"))
                    JSONObject()
                        .put("deduplicated", sendCalls > 1)
                        .put("serverNow", "2026-12-28T16:30:00.000Z")
                        .put(
                            "command",
                            JSONObject()
                                .put("id", cmdId)
                                .put("sender", selfId)
                                .put("target", targetId)
                                .put("type", body.getString("p_type"))
                                .put("payload", body.getJSONObject("p_payload"))
                                .put("status", "pending")
                                .put("message", "")
                                .put("createdAt", "2026-12-28T16:30:00.000Z")
                                .put("expiresAt", "2026-12-28T16:30:30.000Z")
                                .put("ackedAt", JSONObject.NULL)
                        )
                }
                "connect_revoke" -> JSONObject()
                    .put("revoked", true)
                    .put("target", body.getString("p_target"))
                    .put("selfRevoked", body.getString("p_target") == selfId)
                    .put("serverNow", "2026-12-28T16:30:05.000Z")
                else -> error("RPC inesperado: $method")
            }
        }

        val engine = CloudRemoteEngine(CloudRemoteApi(rpc), playback, platform = "android")
        assertTrue(engine.setHostEnabled(true).enabled)
        assertEquals(true, lastPresenceEnabled)
        assertFalse(engine.setHostEnabled(false).enabled)
        assertEquals(false, lastPresenceEnabled)

        val first = engine.sendCommand(targetId, CloudCommandSpec.next(), cmdId)
        val retry = engine.sendCommand(targetId, CloudCommandSpec.next(), cmdId)
        assertFalse(first.deduplicated)
        assertTrue(retry.deduplicated)

        val rev = engine.revokeDevice(targetId)
        assertTrue(rev.revoked)
        assertFalse(rev.selfRevoked)

        // CancellationException nunca deve ser engolida pelo motor.
        val cancellingEngine = CloudRemoteEngine(
            CloudRemoteApi { _, _ -> throw CancellationException("cancelado") },
            playback
        )
        var cancelled = false
        try {
            cancellingEngine.refreshDevices()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
