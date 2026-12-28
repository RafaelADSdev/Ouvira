package app.ouvira

import androidx.media3.common.MediaItem
import androidx.media3.common.Player

/** One occurrence in the playback order. The same song can be queued more than once. */
internal data class QueueSpot(val index:Int,val id:String)

/** [skipped] only has tracks that were really passed over to reach [next]. */
internal data class FallbackPlan(val next:Int?,val skipped:List<String>)

/** The current track and everything after it, honoring shuffle and repeat all. */
internal fun Player.upcomingSpots():List<QueueSpot> {
    val timeline=currentTimeline
    val repeat=if(repeatMode==Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
    val spots=mutableListOf<QueueSpot>()
    var index=currentMediaItemIndex
    while(index in 0 until timeline.windowCount && spots.size<timeline.windowCount) {
        spots.add(QueueSpot(index,getMediaItemAt(index).mediaId))
        index=timeline.getNextWindowIndex(index,repeat,shuffleModeEnabled)
    }
    return spots
}

/** Checking files suspends, and the queue can be edited meanwhile. Indexes are only
 * returned if they still describe the live queue. Null means the error no longer applies. */
internal suspend fun Player.planFallback(rule:OfflineRule,relevant:()->Boolean,
                                         available:suspend (List<QueueSpot>)->Set<Int>):FallbackPlan? {
    while(relevant()) {
        val spots=upcomingSpots()
        val playable=available(spots)
        if(!relevant()) return null
        if(spots!=upcomingSpots()) continue
        val choice=offlineChoice(spots.map { it.index },rule) { it in playable }
        // While waiting on the current track nothing was skipped. The rest of the
        // queue is still ahead and must not be inserted a second time.
        val skipped=if(choice.next==null) emptyList() else {
            val ids=spots.associate { it.index to it.id }
            choice.pending.mapNotNull(ids::get)
        }
        return FallbackPlan(choice.next,skipped)
    }
    return null
}

/** A finished queue reports the end of its last track. Restoring that position would
 * finish again without a sound, so it resumes from the start of the track. */
internal fun resumePosition(playbackState:Int,position:Long) =
    if(playbackState==Player.STATE_ENDED) 0L else position.coerceAtLeast(0)

/** System resumption can fill the player before the service does, and it carries no
 * modes. Apply the saved ones only if that same queue is loaded. */
internal fun Player.restoreModes(saved:Checkpoint,restored:List<MediaItem>):Boolean {
    if(restored.isEmpty() || mediaItemCount!=restored.size ||
        restored.indices.any { getMediaItemAt(it).mediaId!=restored[it].mediaId }) return false
    repeatMode=saved.repeat
    shuffleModeEnabled=saved.shuffle
    return true
}

/** Unavailable tracks leave the queue, so the requested row can move. Returns null if the
 * requested track itself is gone. Without a valid row, playback starts at the first track. */
internal fun <T> selectRequested(groups:List<List<T>>,startIndex:Int):Pair<List<T>,Int>? {
    val rows=groups.flatten()
    if(rows.isEmpty()) return null
    if(startIndex<0) return rows to 0
    val requested=startIndex.coerceAtMost(groups.lastIndex)
    if(groups[requested].isEmpty()) return null
    return rows to groups.take(requested).sumOf { it.size }
}
