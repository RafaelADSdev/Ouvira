package app.ouvira

import app.ouvira.access.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

// Apply source rules before grouping. A blocked local copy must not become
// the offline representative of a permitted remote recording.
internal fun AccessState.permits(profile:String,s:Song,now:Long,download:Boolean=false):Boolean {
    if(!damaged && blocks.isEmpty()) return true
    fun allows(action:AccessAction)=decide(AccessRequest(profile,action,source=s.source,track=s.id),now).allowed
    return allows(AccessAction.VIEW) && allows(AccessAction.LISTEN) && (!download || allows(AccessAction.OFFLINE))
}

internal fun Ouvira.permits(song:Song,download:Boolean=false):Boolean {
    val profile=profiles.active.id
    val now=System.currentTimeMillis()
    return AccessStore.get(this).state.value.permits(profile,song,now,download) &&
        FamilyGate.allows(this,profile,song,now)
}

private fun Ouvira.visibleIndex(access:AccessState,rows:List<Song>,profile:String):LibraryIndex {
    val now=System.currentTimeMillis()
    if(!FamilyGate.isProtected(this,profile))return access.personalIndex(rows,profile,now)
    return LibraryIndex(rows.filter { access.permits(profile,it,now) && FamilyGate.allows(this,profile,it,now) })
}

internal fun AccessState.personalIndex(rows:List<Song>,profile:String,now:Long)=
    LibraryIndex(if(!damaged && blocks.isEmpty()) rows else rows.filter { permits(profile,it,now) })

internal suspend fun Ouvira.personalIndex()=withContext(Dispatchers.Default) {
    val owner=profiles.active
    val rows=owner.db.dao().visibleRows()
    visibleIndex(AccessStore.get(this@personalIndex).state.value,rows,owner.id)
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun Ouvira.personalIndexFlow(rows:Flow<List<Song>>,profile:String):Flow<LibraryIndex> {
    val rules=AccessStore.get(this).state.transformLatest { state->
        do {
            val now=System.currentTimeMillis()
            emit(state)
            val boundary=state.blocks.asSequence().flatMap { sequenceOf(it.from,it.until) }
                .filterNotNull().filter { it>now }.minOrNull() ?: break
            delay((boundary-System.currentTimeMillis()).coerceAtLeast(1))
        } while(true)
    }
    val family=FamilyGate.revision(this).transformLatest {
        do {
            emit(Unit)
            if(!FamilyGate.isProtected(this@personalIndexFlow,profile) ||
                FamilyGate.store(this@personalIndexFlow).rules(profile).windows.isEmpty())break
            delay(60000L - Math.floorMod(System.currentTimeMillis(),60000L))
        } while(true)
    }
    return combine(rows,rules,family) { records,policy,_->visibleIndex(policy,records,profile) }
}
