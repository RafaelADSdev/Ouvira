package app.ouvira

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val Section.symbol get() = when (this) {
    Section.SONGS -> I.MusicNote
    Section.ALBUMS -> I.Album
    Section.ARTISTS -> I.Person
    Section.FOLDERS -> I.Folder
    Section.LISTS -> Icons.AutoMirrored.Rounded.QueueMusic
    Section.LIKES -> I.Favorite
    Section.RECENT -> I.History
    Section.SAVED -> I.OfflinePin
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryCategories(current: Section, onSelect: (Section) -> Unit, onRefresh: () -> Unit) {
    var show by rememberSaveable { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        val textWidth = maxWidth / LocalDensity.current.fontScale
        if (textWidth < 245.dp) {
            Surface(onClick = { show = true }, shape = RoundedCornerShape(16.dp),
                color = lilac.copy(alpha = .10f)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Label("Categorias", 12, lilac, FontWeight.Bold)
                        Label(current.title, 20, weight = FontWeight.ExtraBold, lines = 2,
                            modifier = Modifier.semantics { heading() })
                    }
                    Icon(I.ExpandMore, null, tint = lilac)
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Label(current.title, if (textWidth < 300.dp) 22 else 27,
                    weight = FontWeight.ExtraBold, lines = 2,
                    modifier = Modifier.weight(1f).semantics { heading() })
                Surface(onClick = { show = true }, shape = CircleShape, color = lilac.copy(alpha = .10f)) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(I.GridView, null, Modifier.size(18.dp), tint = lilac)
                        Label("Categorias", 14, lilac, FontWeight.Bold)
                    }
                }
            }
        }
    }
    if (show) ModalBottomSheet(
        onDismissRequest = { show = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer
    ) {
        CategoryChoices(current, onSelect = {
            show = false
            if (it != current) onSelect(it)
        }, onRefresh = {
            show = false
            onRefresh()
        })
    }
}

@Composable
internal fun CategoryChoices(current: Section, onSelect: (Section) -> Unit, onRefresh: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        val columns = when {
            maxWidth >= 600.dp && LocalDensity.current.fontScale <= 1.15f -> 4
            maxWidth / LocalDensity.current.fontScale >= 258.dp -> 2
            else -> 1
        }
        Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup().padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Label("Ver biblioteca por", 21, weight = FontWeight.ExtraBold,
                modifier = Modifier.padding(bottom = 8.dp).semantics { heading() })
            Section.entries.chunked(columns).forEach { categories ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    categories.forEach { section ->
                        val active = current == section
                        Row(Modifier.weight(1f).fillMaxHeight().heightIn(min = 56.dp).clip(RoundedCornerShape(16.dp))
                            .background(if (active) lilac.copy(alpha = .15f) else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .selectable(active, role = Role.RadioButton) { onSelect(section) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(if (active) I.CheckCircle else section.symbol, null,
                                Modifier.size(21.dp), tint = if (active) lilac else muted)
                            Label(section.title, 15, if (active) lilac else ink, FontWeight.Bold, Modifier.weight(1f), lines = 2)
                        }
                    }
                }
            }
            TextButton(onClick = onRefresh, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(I.Refresh, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Label("Atualizar biblioteca", 14, lilac, FontWeight.Bold, lines = 2)
            }
        }
    }
}
