package app.ouvira

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal fun trackCountLabel(count: Int) = if (count == 1) "1 faixa" else "$count faixas"

@Composable
internal fun StorageHeading(text: String, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Label(text, 18, weight = FontWeight.ExtraBold, lines = 3,
            modifier = Modifier.weight(1f).semantics { heading() })
        action()
    }
}

@Composable
internal fun StorageNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = muted)
}

@Composable
internal fun StorageGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
internal fun StorageDivider() {
    HorizontalDivider(Modifier.padding(start = 66.dp, end = 16.dp), color = muted.copy(alpha = .14f))
}

@Composable
internal fun StorageChevron() {
    Icon(I.ChevronRight, null, Modifier.size(22.dp), tint = muted)
}

@Composable
internal fun StorageRow(
    icon: ImageVector,
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    accent: Color = lilac,
    warning: String? = null,
    trailing: @Composable () -> Unit = { StorageChevron() },
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.border(2.dp, lilac, RoundedCornerShape(16.dp)) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 72.dp).padding(start = 14.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(40.dp).background(accent.copy(alpha = .13f), RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(23.dp), tint = accent)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label(title, 16, weight = FontWeight.Bold, lines = Int.MAX_VALUE)
            Label(detail, 13, muted, lines = Int.MAX_VALUE)
            if (warning != null) Label(warning, 13, MaterialTheme.colorScheme.error, lines = Int.MAX_VALUE)
        }
        trailing()
    }
}
