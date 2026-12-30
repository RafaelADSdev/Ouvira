package app.ouvira

import android.content.res.Configuration
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ouvira.tvui.TvHome

@Composable internal fun isTelevision()=
    (LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK)==Configuration.UI_MODE_TYPE_TELEVISION

@Composable internal fun TelevisionLibrary(vm:LibraryModel,rows:List<Song>) {
    val actions=LocalActions.current
    val profiles=vm.app.profiles
    val owner=profiles.active.id
    val revision by FamilyGate.revision(vm.app).collectAsStateWithLifecycle()
    val restricted=remember(owner,revision) {FamilyGate.isProtected(vm.app,owner)}
    val name=remember(owner) {profiles.list()[owner].orEmpty()}
    TvHome(
        songs=rows,
        currentId=rows.find {vm.isCurrent(it.id)}?.id,
        playing=vm.playing,
        profileName=name,
        restricted=restricted,
        covered=vm.full,
        onTop=vm.stack.lastOrNull()=="home",
        go=vm::go,
        play=vm::play,
        previous={vm.controller?.seekToPrevious()},
        toggle=vm::toggle,
        next={vm.controller?.seekToNextMediaItem()},
        openPlayer={vm.full=true},
        chooseFiles=actions.docs,
    )
}

@Composable
internal fun Modifier.smartListFocus(): Modifier {
    var focused by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.primary
    return onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(2.dp, color, RoundedCornerShape(12.dp)) else Modifier)
}
