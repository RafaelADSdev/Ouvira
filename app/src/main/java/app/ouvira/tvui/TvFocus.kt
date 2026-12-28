package app.ouvira.tvui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.ouvira.ink
import app.ouvira.lilac
import app.ouvira.muted

/** False while something covers the screen, so the remote cannot reach what is behind it. */
internal val LocalTvFocusable = compositionLocalOf { true }

/** Remembers which control the remote was on, also across navigation. */
@Stable
internal class TvFocus(private val saved: MutableState<String>) {
    val requester = FocusRequester()
    // Every control keeps the same modifier chain: adding one would recreate its focus node.
    private val spare = FocusRequester()
    var request by mutableIntStateOf(0)
        private set
    var key: String
        get() = saved.value
        set(value) { saved.value = value }

    fun move(target: String) {
        key = target
        request++
    }

    fun anchor(active: Boolean, target: FocusRequester = requester): FocusRequester =
        if (active) target else spare

    suspend fun restore() {
        withFrameNanos {}
        runCatching { requester.requestFocus() }
    }
}

internal fun Modifier.tvSlot(focus: TvFocus, id: String): Modifier =
    focusRequester(focus.anchor(id == focus.key)).onFocusChanged { if (it.isFocused) focus.key = id }

@Composable
internal fun rememberTvFocus(initial: String): TvFocus {
    val saved = rememberSaveable { mutableStateOf(initial) }
    return remember(saved) { TvFocus(saved) }
}

/** A control with a focus state that reads from the sofa, without changing the layout. */
@Composable
internal fun TvSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    idle: Color = Color.Transparent,
    shape: Shape = RoundedCornerShape(12.dp),
    alignment: Alignment = Alignment.CenterStart,
    content: @Composable (foreground: Color, quiet: Color) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val focusable = LocalTvFocusable.current
    val fill = when {
        focused -> lilac
        active -> MaterialTheme.colorScheme.secondaryContainer
        else -> idle
    }
    val foreground = if (focused) MaterialTheme.colorScheme.onPrimary else ink
    val quiet = if (focused) MaterialTheme.colorScheme.onPrimary else muted
    Box(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .focusProperties { canFocus = focusable }
            .semantics { if (active) selected = true }
            .background(fill, shape)
            .border(2.dp, if (focused) ink else Color.Transparent, shape)
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = alignment,
    ) {
        CompositionLocalProvider(LocalContentColor provides foreground) { content(foreground, quiet) }
    }
}
