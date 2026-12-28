package app.ouvira

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import app.ouvira.access.AccessAction
import app.ouvira.access.AccessGate
import java.net.Inet4Address

internal fun sameCastNetwork(local: Inet4Address, receiver: Inet4Address, prefix: Int): Boolean {
    if (prefix !in 1..30 || !homeIPv4(local) || !homeIPv4(receiver) || local == receiver) return false
    val mask = -1 shl (32-prefix)
    fun asInt(address: Inet4Address) = java.nio.ByteBuffer.wrap(address.address).int
    val host = asInt(receiver) and mask.inv()
    return host != 0 && host != mask.inv() && ((asInt(local) xor asInt(receiver)) and mask) == 0
}

internal fun castMime(song: Song): String? = when (song.mime.lowercase()) {
    "audio/mp3", "audio/mpeg" -> "audio/mpeg"
    "audio/m4a", "audio/x-m4a", "audio/mp4" -> "audio/mp4"
    "audio/flac", "audio/x-flac" -> "audio/flac"
    "audio/ogg", "audio/wav", "audio/aac" -> song.mime.lowercase()
    else -> null
}

internal fun Ouvira.canCast(profile: ProfileLibrary, song: Song) =
    profiles.active === profile && !profiles.work.isLocked &&
        !FamilyGate.isProtected(this, profile.id) && !song.hidden && !song.trashed &&
        song.fresh && castMime(song) != null && permits(song) &&
        AccessGate.check(this, AccessAction.EXPORT, song.source, song.id).allowed

// A Cast receiver fetches the media itself. Share a single seekable local descriptor,
// never a Drive URL, a cloud document or a URI chosen by a network client.
internal fun Ouvira.openCastStream(profile: ProfileLibrary, song: Song, receiver: Inet4Address): CastStream {
    check(canCast(profile, song))
    val uri = Uri.parse(checkNotNull(profile.travelLocal(song)))
    val manager = getSystemService(ConnectivityManager::class.java)
    val wifi = checkNotNull(manager.activeNetwork)
    check(manager.getNetworkCapabilities(wifi)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
    val links = checkNotNull(manager.getLinkProperties(wifi))
    val bind = links.linkAddresses.firstNotNullOfOrNull { link ->
        val address = link.address as? Inet4Address ?: return@firstNotNullOfOrNull null
        address.takeIf { homeIPv4(it) && receiver != it && link.prefixLength in 1..30 &&
            sameCastNetwork(it, receiver, link.prefixLength) }
    }
    checkNotNull(bind)
    val length = checkNotNull(contentResolver.openAssetFileDescriptor(uri, "r")).use { asset ->
        val size = asset.length
        check(size > 0)
        asset.createInputStream().use { it.channel.position(asset.startOffset) }
        size
    }
    return CastStream(bind, receiver, checkNotNull(castMime(song)), length, allowed = {
        profiles.active === profile && !profiles.work.isLocked &&
            profile.library.value.byId[song.id]?.let { it.local == song.local && it.fresh && !it.hidden && !it.trashed } == true
    }) { offset ->
        check(canCast(profile, song) && manager.activeNetwork == wifi)
        val asset = checkNotNull(contentResolver.openAssetFileDescriptor(uri, "r"))
        try {
            check(asset.length == length)
            asset.createInputStream().apply { channel.position(asset.startOffset + offset) }
        } catch (e: Exception) {
            asset.close()
            throw e
        }
    }
}
