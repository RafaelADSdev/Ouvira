package app.ouvira.songactions

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ouvira.Cover
import app.ouvira.I
import app.ouvira.Label
import app.ouvira.Song
import app.ouvira.ink
import app.ouvira.isTelevision
import app.ouvira.lilac
import app.ouvira.manrope
import app.ouvira.millisText
import app.ouvira.muted
import app.ouvira.tray

internal enum class SongActionId {
    PLAY_NEXT,
    ADD_TO_PLAYLIST,
    TOGGLE_FAVORITE,
    TRACK_RADIO,
    ADD_TO_QUEUE_END,
    LYRICS,
    TIMER,
    EDIT_INFO,
    COVER,
    DOWNLOAD,
    REMOVE_FROM_PLAYLIST,
    REMOVE_DOWNLOAD,
}

internal data class SongActionItem(
    val id: SongActionId,
    val label: String,
    val icon: ImageVector,
    val active: Boolean = false,
    val destructive: Boolean = false,
)

internal data class SongActionSection(
    val title: String,
    val items: List<SongActionItem>,
    val destructive: Boolean = false,
)

internal data class SongActionsModel(
    val quickActions: List<SongActionItem>,
    val sections: List<SongActionSection>,
    val removals: SongActionSection?,
)

internal fun buildSongActions(
    song: Song,
    isCurrent: Boolean,
    canEditCover: Boolean,
    playlistName: String?,
): SongActionsModel {
    val quickActions = listOf(
        SongActionItem(SongActionId.PLAY_NEXT, "Tocar a seguir", I.QueueMusic),
        SongActionItem(SongActionId.ADD_TO_PLAYLIST, "Adicionar à playlist", I.PlaylistAdd),
        SongActionItem(
            id = SongActionId.TOGGLE_FAVORITE,
            label = if (song.favorite) "Remover das favoritas" else "Favoritar",
            icon = if (song.favorite) I.Favorite else I.FavoriteBorder,
            active = song.favorite,
        ),
        SongActionItem(SongActionId.TRACK_RADIO, "Rádio da faixa", I.Radio),
    )

    val playback = buildList {
        add(SongActionItem(SongActionId.ADD_TO_QUEUE_END, "Adicionar ao fim da fila", I.AddToQueue))
        if (isCurrent) {
            add(SongActionItem(SongActionId.LYRICS, "Letra sincronizada", I.Lyrics))
            add(SongActionItem(SongActionId.TIMER, "Temporizador", I.Timer))
        }
    }

    val trackAndFile = buildList {
        add(SongActionItem(SongActionId.EDIT_INFO, "Editar informações", I.Edit))
        if (canEditCover) {
            add(
                SongActionItem(
                    id = SongActionId.COVER,
                    label = if (song.art.isBlank()) "Escolher capa" else "Trocar capa",
                    icon = I.Image,
                )
            )
        }
        if (song.cloud && !song.offline) {
            add(SongActionItem(SongActionId.DOWNLOAD, "Baixar no celular", I.Download))
        }
    }

    val removalsList = buildList {
        if (playlistName != null) {
            add(
                SongActionItem(
                    id = SongActionId.REMOVE_FROM_PLAYLIST,
                    label = "Remover de $playlistName",
                    icon = I.RemoveCircleOutline,
                    destructive = true,
                )
            )
        }
        if (song.managed && song.offline) {
            add(
                SongActionItem(
                    id = SongActionId.REMOVE_DOWNLOAD,
                    label = "Remover download",
                    icon = I.DeleteOutline,
                    destructive = true,
                )
            )
        }
    }

    return SongActionsModel(
        quickActions = quickActions,
        sections = listOf(
            SongActionSection("Reprodução", playback),
            SongActionSection("Faixa e arquivo", trackAndFile),
        ).filter { it.items.isNotEmpty() },
        removals = removalsList.takeIf { it.isNotEmpty() }?.let {
            SongActionSection("Remover", it, destructive = true)
        },
    )
}

internal fun songMenuSubtitle(song: Song): String = buildList {
    if (song.artist.isNotBlank()) add(song.artist.trim())
    if (song.album.isNotBlank() && song.album != song.artist) add(song.album.trim())
    if (song.duration > 0L) add(millisText(song.duration))
}.joinToString(" • ")

internal fun songSourceLabel(song: Song): String? = when {
    song.cloud && song.offline -> "Drive • Offline"
    song.cloud -> "Drive"
    song.offline -> "Celular"
    else -> null
}

@Composable
internal fun SongActionsSheet(
    song: Song,
    isCurrent: Boolean,
    canEditCover: Boolean,
    playlistName: String?,
    onAction: (SongActionId) -> Unit,
) {
    val model = remember(song, isCurrent, canEditCover, playlistName) {
        buildSongActions(song, isCurrent, canEditCover, playlistName)
    }
    val subtitle = remember(song.artist, song.album, song.duration) { songMenuSubtitle(song) }
    val sourceLabel = remember(song.cloud, song.offline) { songSourceLabel(song) }
    val isTv = isTelevision()

    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = if (isTv) 600.dp else 560.dp)
                .fillMaxWidth()
                .padding(horizontal = if (isTv) 24.dp else 16.dp)
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SongHeader(song, subtitle, sourceLabel)

            QuickActionsGrid(
                items = model.quickActions,
                isTv = isTv,
                onAction = onAction,
            )

            model.sections.forEach { section ->
                ActionGroupCard(section = section, isTv = isTv, onAction = onAction)
            }

            model.removals?.let { removals ->
                HorizontalDivider(
                    modifier = Modifier.padding(top = 2.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                )
                ActionGroupCard(section = removals, isTv = isTv, onAction = onAction)
            }
        }
    }
}

@Composable
private fun SongHeader(song: Song, subtitle: String, sourceLabel: String?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Cover(song, Modifier.size(48.dp), rounded = 12)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Label(
                text = song.title,
                size = 18,
                weight = FontWeight.ExtraBold,
                lines = 2,
                modifier = Modifier.semantics { heading() },
            )
            if (subtitle.isNotBlank()) {
                Label(text = subtitle, size = 13, color = muted, lines = 2)
            }
            if (sourceLabel != null) {
                Label(text = sourceLabel, size = 12, color = lilac, weight = FontWeight.SemiBold, lines = 1)
            }
        }
    }
}

@Composable
private fun QuickActionsGrid(
    items: List<SongActionItem>,
    isTv: Boolean,
    onAction: (SongActionId) -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = when {
            maxWidth >= 500.dp && fontScale <= 1.25f -> 4
            maxWidth < 250.dp || (maxWidth < 310.dp && fontScale >= 1.6f) -> 1
            else -> 2
        }
        val maxLines = if (fontScale >= 1.35f) 3 else 2
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.chunked(columns).forEach { rowItems ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowItems.forEach { item ->
                        QuickActionTile(
                            item = item,
                            compactRow = columns == 1,
                            maxLines = maxLines,
                            isTv = isTv,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            onClick = { onAction(item.id) },
                        )
                    }
                    repeat(columns - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickActionTile(
    item: SongActionItem,
    compactRow: Boolean,
    maxLines: Int,
    isTv: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val background = when {
        focused -> lilac
        item.active -> tray
        else -> scheme.surfaceContainerHigh
    }
    val contentColor = when {
        focused -> scheme.onPrimary
        item.active -> lilac
        else -> ink
    }
    val iconColor = when {
        focused -> scheme.onPrimary
        else -> lilac
    }
    val border = if (focused) {
        BorderStroke(2.dp, ink)
    } else if (item.active) {
        BorderStroke(1.dp, lilac.copy(alpha = 0.4f))
    } else {
        null
    }

    Surface(
        onClick = onClick,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .heightIn(min = if (compactRow) 52.dp else 68.dp),
        shape = RoundedCornerShape(16.dp),
        color = background,
        border = border,
    ) {
        if (compactRow) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(item.icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(22.dp))
                Text(
                    text = item.label,
                    color = contentColor,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = manrope,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 10.dp, vertical = if (isTv) 12.dp else 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            ) {
                Icon(item.icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(22.dp))
                Text(
                    text = item.label,
                    color = contentColor,
                    fontSize = 13.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = manrope,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ActionGroupCard(
    section: SongActionSection,
    isTv: Boolean,
    onAction: (SongActionId) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val titleColor = if (section.destructive) scheme.error else lilac
    val cardColor = if (section.destructive) {
        scheme.errorContainer.copy(alpha = 0.45f)
    } else {
        scheme.surfaceContainerHigh
    }
    val dividerColor = if (section.destructive) {
        scheme.error.copy(alpha = 0.2f)
    } else {
        scheme.outlineVariant.copy(alpha = 0.55f)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Label(
            text = section.title,
            size = 13,
            color = titleColor,
            weight = FontWeight.Bold,
            lines = 2,
            modifier = Modifier
                .padding(horizontal = 6.dp)
                .semantics { heading() },
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = cardColor,
        ) {
            Column(Modifier.fillMaxWidth()) {
                section.items.forEachIndexed { index, item ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 52.dp, end = 16.dp),
                            color = dividerColor,
                        )
                    }
                    GroupedActionRow(
                        item = item,
                        isTv = isTv,
                        onClick = { onAction(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupedActionRow(
    item: SongActionItem,
    isTv: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val background = when {
        focused && item.destructive -> scheme.error
        focused -> lilac
        else -> Color.Transparent
    }
    val contentColor = when {
        focused && item.destructive -> scheme.onError
        focused -> scheme.onPrimary
        item.destructive -> scheme.error
        else -> ink
    }
    val iconColor = when {
        focused && item.destructive -> scheme.onError
        focused -> scheme.onPrimary
        item.destructive -> scheme.error
        else -> muted
    }
    val border = if (focused) {
        BorderStroke(2.dp, ink)
    } else {
        null
    }

    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .heightIn(min = if (isTv) 54.dp else 50.dp),
        shape = RoundedCornerShape(18.dp),
        color = background,
        border = border,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(item.icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(22.dp))
            Text(
                text = item.label,
                color = contentColor,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = manrope,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
