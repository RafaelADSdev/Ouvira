package app.ouvira

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import java.io.IOException

internal const val TRAVEL_OFFLINE_ONLY = "app.ouvira.travel.offline"

internal fun travelRequest(song: Song, profile: ProfileLibrary): MediaItem = MediaItem.Builder()
    .setMediaId(song.id)
    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setExtras(Bundle().apply {
        putString(TRAVEL_OFFLINE_ONLY, profile.id)
    }).build())
    .build()

internal val MediaItem.travelOwner: String?
    get() = requestMetadata.extras?.getString(TRAVEL_OFFLINE_ONLY)
        ?: localConfiguration?.uri?.getQueryParameter(TRAVEL_OFFLINE_ONLY)

internal fun Song.travelItem(app: Ouvira, profile: ProfileLibrary): MediaItem =
    item(app).buildUpon().setRequestMetadata(travelRequest(this, profile).requestMetadata)
        .setUri(Uri.Builder().scheme("ouvira").authority("track")
            .appendPath(id).appendQueryParameter(TRAVEL_OFFLINE_ONLY, profile.id).build()).build()

internal fun Checkpoint.localIds(index: LibraryIndex) =
    localOnlyIds.mapTo(HashSet()) { index.byId[it]?.id ?: it }

// The session uses this before expanding or remapping a normal media request.
internal suspend fun Ouvira.travelPlayback(requests: List<MediaItem>): List<MediaItem>? {
    if (requests.none { it.travelOwner != null }) return null
    val profile = profiles.active
    val index = personalIndex()
    return requests.mapNotNull { request ->
        val song = index.byId[request.mediaId] ?: return@mapNotNull null
        if (profiles.active !== profile || !permits(song)) return@mapNotNull null
        if (request.travelOwner == null) return@mapNotNull song.item(this)
        if (request.travelOwner != profile.id || profile.travelLocal(song) == null) return@mapNotNull null
        song.travelItem(this, profile)
    }
}

// The data source resolver calls this for tagged requests before considering remote sources.
internal fun Ouvira.travelPlaybackUri(request: Uri, song: Song): Uri? {
    val requestedProfile = request.getQueryParameter(TRAVEL_OFFLINE_ONLY) ?: return null
    val profile = profiles.active
    if (requestedProfile != profile.id || !permits(song)) throw IOException("Faixa offline indisponível.")
    return profile.travelLocal(song)?.let(Uri::parse) ?: throw IOException("Faixa offline indisponível.")
}
