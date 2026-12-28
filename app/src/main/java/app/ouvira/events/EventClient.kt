package app.ouvira

import org.json.JSONObject
import kotlin.math.abs

internal fun interface EventRpc {
    suspend fun call(method: String, body: JSONObject): JSONObject
}

internal class EventApi(private val rpc: EventRpc) {
    private suspend fun call(verb: String, body: JSONObject = JSONObject()): JSONObject =
        rpc.call("event_$verb", body)

    suspend fun list(): List<EventSummary> = EventJson.parseList(call("list"))

    suspend fun create(
        name: String,
        durationMinutes: Int = 240,
        approval: Boolean = false,
        perPerson: Int = 3,
        inviteMinutes: Int = 120,
        maxUses: Int = 10
    ): EventSnapshot {
        val safeName = eventSafeText(name, 80, required = true)
        require(durationMinutes in 5..1440) { "Duração da sala inválida (5 a 1440 min)." }
        require(perPerson in 1..20) { "Limite de pedidos inválido (1 a 20)." }
        require(inviteMinutes in 1..1440) { "Validade do convite inválida." }
        require(maxUses in 1..100) { "Limite de usos inválido (1 a 100)." }
        val body = JSONObject()
            .put("p_name", safeName)
            .put("p_duration_minutes", durationMinutes)
            .put("p_approval", approval)
            .put("p_per_person", perPerson)
            .put("p_invite_minutes", inviteMinutes)
            .put("p_max_uses", maxUses)
        return EventJson.parseSnapshot(call("create", body))
    }

    suspend fun invite(eventId: String, expiresMinutes: Int = 60, maxUses: Int = 5): EventInvite {
        eventId.syncUuid()
        require(expiresMinutes in 1..1440) { "Validade do convite inválida." }
        require(maxUses in 1..100) { "Limite de usos inválido." }
        val reply = call(
            "invite",
            JSONObject()
                .put("p_event", eventId)
                .put("p_expires_minutes", expiresMinutes)
                .put("p_max_uses", maxUses)
        )
        return EventJson.parseInvite(reply.getJSONObject("invite"))
    }

    suspend fun revokeInvite(eventId: String, inviteId: String): Boolean {
        eventId.syncUuid()
        inviteId.syncUuid()
        return call(
            "revoke_invite",
            JSONObject().put("p_event", eventId).put("p_invite", inviteId)
        ).getBoolean("revoked")
    }

    suspend fun join(rawCode: String): EventSnapshot {
        val code = eventNormalizeCode(rawCode)
        return EventJson.parseSnapshot(call("join", JSONObject().put("p_code", code)))
    }

    suspend fun get(eventId: String): EventSnapshot {
        eventId.syncUuid()
        return EventJson.parseSnapshot(call("get", JSONObject().put("p_event", eventId)))
    }

    suspend fun request(eventId: String, itemId: String, track: EventTrackPayload): EventSnapshot {
        eventId.syncUuid()
        itemId.syncUuid()
        // Somente metadados sanitizados. Nunca enviar Song.id, origem, caminho, URI ou áudio.
        val body = JSONObject()
            .put("p_event", eventId)
            .put("p_item", itemId)
            .put("p_title", track.title.trim())
            .put("p_artist", track.artist)
            .put("p_album", track.album)
            .put("p_duration_ms", track.durationMs)
        return EventJson.parseSnapshot(call("request", body))
    }

    suspend fun vote(eventId: String, itemId: String, seq: Long, up: Boolean): EventSnapshot {
        eventId.syncUuid()
        itemId.syncUuid()
        require(seq > 0L) { "Sequência de voto inválida." }
        val body = JSONObject()
            .put("p_event", eventId)
            .put("p_item", itemId)
            .put("p_seq", seq)
            .put("p_up", up)
        return EventJson.parseSnapshot(call("vote", body))
    }

    suspend fun review(eventId: String, itemId: String, accept: Boolean): EventSnapshot {
        eventId.syncUuid()
        itemId.syncUuid()
        return EventJson.parseSnapshot(
            call(
                "review",
                JSONObject()
                    .put("p_event", eventId)
                    .put("p_item", itemId)
                    .put("p_accept", accept)
            )
        )
    }

    suspend fun advance(eventId: String, seenItemId: String?): EventSnapshot {
        eventId.syncUuid()
        seenItemId?.syncUuid()
        return EventJson.parseSnapshot(
            call(
                "advance",
                JSONObject()
                    .put("p_event", eventId)
                    .put("p_seen", seenItemId ?: JSONObject.NULL)
            )
        )
    }

    suspend fun playback(eventId: String, state: EventPlaybackState, positionMs: Long): EventSnapshot {
        eventId.syncUuid()
        require(positionMs in 0L..EVENT_MAX_TIME_MS) { "Posição inválida." }
        return EventJson.parseSnapshot(
            call(
                "playback",
                JSONObject()
                    .put("p_event", eventId)
                    .put("p_state", state.name)
                    .put("p_position_ms", positionMs)
            )
        )
    }

    suspend fun settings(
        eventId: String,
        open: Boolean? = null,
        approval: Boolean? = null,
        perPerson: Int? = null
    ): EventSnapshot {
        eventId.syncUuid()
        if (perPerson != null) require(perPerson in 1..20) { "Limite de pedidos inválido." }
        val body = JSONObject().put("p_event", eventId)
        open?.let { body.put("p_open", it) }
        approval?.let { body.put("p_approval", it) }
        perPerson?.let { body.put("p_per_person", it) }
        return EventJson.parseSnapshot(call("settings", body))
    }

    suspend fun removeMember(eventId: String, targetProfile: String): Boolean {
        eventId.syncUuid()
        targetProfile.syncUuid()
        return call(
            "remove_member",
            JSONObject().put("p_event", eventId).put("p_target", targetProfile)
        ).getBoolean("removed")
    }

    suspend fun end(eventId: String): EventSnapshot {
        eventId.syncUuid()
        return EventJson.parseSnapshot(call("end", JSONObject().put("p_event", eventId)))
    }
}

internal sealed interface CollectiveDirective {
    data object Idle : CollectiveDirective
    data class Stop(val reason: String) : CollectiveDirective
    data class PauseAt(val song: Song, val positionMs: Long, val reason: String) : CollectiveDirective
    data class PlayAt(val song: Song, val positionMs: Long, val needsLoad: Boolean, val needsSeek: Boolean) : CollectiveDirective
    data class Unavailable(val reason: String) : CollectiveDirective
}

/**
 * Decide a ação local de reprodução coletiva sem nunca enviar áudio nem alterar a fila pessoal sem consentimento.
 * A sincronização é aproximada e só usa músicas locais/autorizadas com correspondência inequívoca.
 */
internal object EventPlaybackSync {
    const val DRIFT_THRESHOLD_MS = 2_500L

    fun decide(
        following: Boolean,
        snapshot: EventSnapshot,
        elapsedSinceFetchMs: Long,
        index: LibraryIndex,
        currentSongId: String,
        localPositionMs: Long,
        authorized: (Song) -> Boolean,
        availableNow: (Song) -> Boolean
    ): CollectiveDirective {
        if (!following) return CollectiveDirective.Idle
        if (!snapshot.event.live) return CollectiveDirective.Stop("A festa terminou. Escuta coletiva encerrada.")
        val item = snapshot.currentItem ?: return CollectiveDirective.Idle
        if (snapshot.event.playbackState == EventPlaybackState.STOPPED) {
            return CollectiveDirective.Stop("Reprodução coletiva parada pelo anfitrião.")
        }
        val matched = matchEventTrack(item, index, authorized)
            ?: return CollectiveDirective.Unavailable(
                "“${item.title}” não tem correspondência única e autorizada neste aparelho."
            )
        if (!availableNow(matched)) {
            return CollectiveDirective.Unavailable(
                "“${matched.title}” precisa de internet ou cópia offline para tocar aqui."
            )
        }
        val targetPos = estimatedPositionMs(snapshot.event, item.durationMs, elapsedSinceFetchMs)
        return when (snapshot.event.playbackState) {
            EventPlaybackState.PAUSED -> CollectiveDirective.PauseAt(
                matched,
                targetPos,
                "Pausado pelo anfitrião."
            )
            EventPlaybackState.PLAYING -> {
                val sameSong = currentSongId == matched.id
                val drift = abs(localPositionMs - targetPos)
                CollectiveDirective.PlayAt(
                    song = matched,
                    positionMs = targetPos,
                    needsLoad = !sameSong,
                    needsSeek = !sameSong || drift > DRIFT_THRESHOLD_MS
                )
            }
            EventPlaybackState.STOPPED -> CollectiveDirective.Stop("Reprodução coletiva parada.")
        }
    }
}
