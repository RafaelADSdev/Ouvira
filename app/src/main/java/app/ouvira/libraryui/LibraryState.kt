package app.ouvira.libraryui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.ouvira.Content
import app.ouvira.Label
import app.ouvira.lilac
import app.ouvira.muted
import app.ouvira.tray
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun collectLibraryContent(flow: StateFlow<Content>): State<Content> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // StateFlow already checks equality before emitting. Use identity here to avoid
    // comparing long lists again on the UI thread.
    val content = remember(flow) { mutableStateOf(flow.value, referentialEqualityPolicy()) }
    LaunchedEffect(flow, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            flow.collect { content.value = it }
        }
    }
    return content
}

@Composable
internal fun LibraryNotice(
    icon: ImageVector,
    title: String,
    detail: String = "",
    announce: Boolean = false,
    action: @Composable ColumnScope.() -> Unit = {}
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(Modifier.size(50.dp).background(tray, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(25.dp), tint = lilac)
        }
        Column(
            Modifier.widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Label(title, 18, weight = FontWeight.Bold, modifier = Modifier.semantics {
                heading()
                if (announce) liveRegion = LiveRegionMode.Polite
            },
                lines = 3, align = TextAlign.Center)
            if (detail.isNotBlank()) Label(detail, 14, muted, lines = 4, align = TextAlign.Center)
        }
        action()
    }
}
