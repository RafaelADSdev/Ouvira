package app.ouvira

import androidx.media3.common.MediaItem

// Resolve every occurrence against one profile. Only app-generated playback
// URIs may reach the local service, including the offline-only restriction.
internal suspend fun Ouvira.resolveNamedQueue(target: NamedQueue): List<MediaItem> {
    val profile = profiles.active
    val (index, states) = multiQueueReview(target.queue)
    val review = reviewStates(states.values)
    if (!review.ready) throw MultiQueueRefusal(review.blockMessage(target.name))
    if (profiles.active !== profile || profiles.work.isLocked)
        throw MultiQueueRefusal("O perfil mudou. Confira a fila e tente de novo.")
    return multiQueueItems(target.queue, index, target.id)
}
