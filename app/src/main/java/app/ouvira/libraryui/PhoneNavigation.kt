package app.ouvira

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private enum class PhoneItem(val route: String, val title: String, val description: String, val icon: ImageVector) {
    LIBRARY("home", "Biblioteca", "Biblioteca", I.LibraryMusic),
    DJ("dj", "DJ", "Ouvira DJ", I.GraphicEq),
    DOWNLOADS("downloads", "Downloads", "Downloads", I.Download),
    MORE("menu", "Mais", "Mais opções", I.GridView)
}

// Only primary pages participate. A link opened inside a detail page keeps its own back path.
internal fun phoneDestination(stack: List<String>): String? = when {
    stack.size == 1 && stack.first() == "home" -> "home"
    stack.size == 2 && stack.first() == "home" -> stack.last().takeIf { it == "dj" || it == "downloads" }
    else -> null
}

internal fun LibraryModel.selectPhoneDestination(route: String) {
    val current = phoneDestination(stack) ?: return
    if (route == "menu") return show("menu")
    if (route == current) {
        if (route == "home") selection = null
        return
    }
    if (current != "home") back()
    if (route != "home") go(route)
}

@Composable
internal fun PhoneNavigation(current: String, modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    Column(modifier.fillMaxWidth().background(base)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth / LocalDensity.current.fontScale < 302.dp
            Row(Modifier.fillMaxWidth().selectableGroup().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                for (item in PhoneItem.entries) {
                    val selected = current == item.route
                    val click = { onSelect(item.route) }
                    val action = if (item == PhoneItem.MORE) Modifier.clickable(role = Role.Button, onClick = click)
                        else Modifier.selectable(selected, role = Role.Tab, onClick = click)
                    Column(Modifier.weight(1f).then(action).heightIn(min = 54.dp)
                        .semantics { contentDescription = item.description },
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Box(Modifier.size(54.dp, 30.dp).background(
                            if (selected) lilac.copy(alpha = .14f) else Color.Transparent, CircleShape),
                            contentAlignment = Alignment.Center) {
                            Icon(item.icon, null, Modifier.size(23.dp), tint = if (selected) lilac else muted)
                        }
                        val title = when {
                            compact && item == PhoneItem.LIBRARY -> "Início"
                            compact && item == PhoneItem.DOWNLOADS -> "Baixar"
                            else -> item.title
                        }
                        Label(title, 12, if (selected) lilac else muted,
                            if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                            modifier = Modifier.padding(top = 2.dp).clearAndSetSemantics {})
                    }
                }
            }
        }
    }
}
