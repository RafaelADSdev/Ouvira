package app.ouvira

import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal val AccountOk = Color(0xff7fd6a0)

/** Cartão base das telas de conta: superfície elevada, cantos amplos e espaçamento uniforme. */
@Composable
internal fun AccountCard(
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    padding: PaddingValues = PaddingValues(20.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val surface = MaterialTheme.colorScheme.surfaceContainer
    val fill = if (highlight) Brush.verticalGradient(listOf(lilac.copy(alpha = .18f), surface))
        else Brush.verticalGradient(listOf(surface, surface))
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(fill).padding(padding),
        verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
}

@Composable
internal fun IconBadge(icon: ImageVector, tint: Color = lilac, size: Int = 44) {
    Box(Modifier.size(size.dp).background(tint.copy(alpha = .16f), CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = tint, modifier = Modifier.size((size * .5f).dp))
    }
}

@Composable
internal fun CardHeader(
    icon: ImageVector,
    title: String,
    summary: String = "",
    tint: Color = lilac,
    badge: Int = 44,
    trailing: @Composable () -> Unit = {},
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        IconBadge(icon, tint, badge)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label(title, 18, weight = FontWeight.ExtraBold, lines = 2)
            if (summary.isNotBlank()) Label(summary, 13, muted, lines = 3)
        }
        trailing()
    }
}

@Composable
internal fun StatusPill(text: String, color: Color) {
    Row(Modifier.clip(CircleShape).background(color.copy(alpha = .14f)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Spacer(Modifier.width(6.dp))
        Label(text, 12, color, FontWeight.Bold)
    }
}

/** Nota discreta dentro de um cartão (avisos, resultados de ações). */
@Composable
internal fun CardNote(text: String, icon: ImageVector = I.Info) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, tint = lilac, modifier = Modifier.size(18.dp))
        Label(text, 13, muted, lines = 6, modifier = Modifier.weight(1f))
    }
}

/** Linha navegável usada nas listas dentro de cartões. */
@Composable
internal fun CardLink(icon: ImageVector, title: String, summary: String, enabled: Boolean = true, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(enabled = enabled, onClick = click)
        .alpha(if (enabled) 1f else .45f).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        IconBadge(icon, size = 38)
        Column(Modifier.weight(1f)) {
            Label(title, 15, weight = FontWeight.SemiBold)
            Label(summary, 12, muted, lines = 2)
        }
        Icon(I.ChevronRight, null, tint = muted)
    }
}
