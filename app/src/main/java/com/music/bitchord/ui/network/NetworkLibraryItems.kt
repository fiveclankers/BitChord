package com.music.bitchord.ui.network

import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.R
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.settings.LibraryViewType
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.PillSegmentedControl
import com.music.bitchord.ui.components.SearchPlayingBars
import com.music.bitchord.ui.components.continuous
import com.music.bitchord.ui.icons.BitChordIcons
import com.music.bitchord.ui.icons.SfIcons
import java.util.Locale

@Composable
internal fun NetworkHeaderCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    loading: Boolean = false,
    statusDotColor: Color? = null,
) {
    Box(modifier = Modifier.size(38.dp)) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), CircleShape)
                .alpha(if (enabled || loading) 1f else 0.45f)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(17.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (statusDotColor != null && !loading) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.background)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(statusDotColor),
            )
        }
    }
}

@Composable
internal fun NetworkUtilityBar(
    countLabel: String,
    viewType: LibraryViewType,
    showPlayActions: Boolean,
    playEnabled: Boolean,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
    onToggleViewType: () -> Unit,
    onOpenLayoutOptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER)
            .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = countLabel,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (showPlayActions) {
            UtilityActionCircle(
                icon = BitChordIcons.Play,
                contentDescription = stringResource(R.string.network_layout_play_all),
                containerColor = MaterialTheme.colorScheme.primary.copy(alpha = if (playEnabled) 1f else 0.35f),
                contentColor = MaterialTheme.colorScheme.onPrimary,
                borderColor = null,
                enabled = playEnabled,
                onClick = onPlayAll,
            )
            UtilityActionCircle(
                icon = BitChordIcons.Shuffle,
                contentDescription = stringResource(R.string.network_layout_shuffle_all),
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onBackground.copy(alpha = if (playEnabled) 1f else 0.4f),
                borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                enabled = playEnabled,
                onClick = onShuffleAll,
            )
        }
        val isGrid = viewType == LibraryViewType.GRID
        UtilityActionCircle(
            icon = if (isGrid) BitChordIcons.ListView else BitChordIcons.GridView,
            contentDescription = stringResource(
                if (isGrid) R.string.switch_to_list_view else R.string.switch_to_grid_view,
            ),
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onBackground,
            borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
            enabled = true,
            onClick = onToggleViewType,
        )
        UtilityActionCircle(
            icon = SfIcons.Sliders,
            contentDescription = stringResource(R.string.network_layout_options),
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onBackground,
            borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
            enabled = true,
            onClick = onOpenLayoutOptions,
        )
    }
}

@Composable
private fun UtilityActionCircle(
    icon: ImageVector,
    contentDescription: String,
    containerColor: Color,
    contentColor: Color,
    borderColor: Color?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(containerColor)
            .then(
                if (borderColor != null) {
                    Modifier.border(0.5.dp, borderColor, CircleShape)
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = contentColor,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
internal fun NetworkRowDivider(cardSize: NetworkCardSize) {
    val gap = if (cardSize == NetworkCardSize.COMPACT) 12.dp else 14.dp
    HorizontalDivider(
        modifier = Modifier.padding(start = PAGE_GUTTER + cardSize.rowArtSize + gap),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
    )
}

@Composable
private fun NetworkArtworkTile(
    artUrl: String?,
    placeholderIcon: ImageVector,
    shape: Shape,
    borderColor: Color,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    overlay: (@Composable BoxScope.() -> Unit)? = null,
) {
    Box(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, borderColor, shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = placeholderIcon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
            modifier = Modifier.size(iconSize),
        )
        if (artUrl != null) {
            AsyncImage(
                model = artUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
        }
        overlay?.invoke(this)
    }
}

@Composable
private fun NetworkTrackContextMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
) {
    if (!expanded) return
    DropdownMenu(
        expanded = true,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.play_next)) },
            leadingIcon = {
                Icon(
                    imageVector = SfIcons.PlayNext,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                )
            },
            onClick = {
                onDismiss()
                onPlayNext()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.add_to_queue)) },
            leadingIcon = {
                Icon(
                    imageVector = SfIcons.PlayLast,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                )
            },
            onClick = {
                onDismiss()
                onAddToQueue()
            },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.network_layout_add_to_navidrome_playlist)) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            },
            onClick = {
                onDismiss()
                onAddToPlaylist()
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NetworkTrackListRow(
    item: IndexedNetworkTrack,
    isCurrent: Boolean,
    cardSize: NetworkCardSize,
    showQualityBadges: Boolean,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val thumbShape = remember(cardSize) { RoundedCornerShape(cardSize.rowCornerRadius) }
    val artUrl = remember(item.track.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.track.coverArtId, ROW_ART_PX)
    }
    val rowTint = if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent
    val titleColor = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground
    val gap = if (cardSize == NetworkCardSize.COMPACT) 12.dp else 14.dp
    val showBadgeRow = showQualityBadges && item.qualityTag.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowTint)
            .combinedClickable(
                onClick = onClick,
                onLongClick = { menuExpanded = true },
            )
            .padding(
                start = PAGE_GUTTER,
                end = 6.dp,
                top = cardSize.rowVerticalPadding,
                bottom = cardSize.rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.Rounded.MusicNote,
            shape = thumbShape,
            borderColor = borderColor,
            iconSize = cardSize.rowArtSize * 0.44f,
            modifier = Modifier.size(cardSize.rowArtSize),
            overlay = if (isCurrent) {
                { SearchPlayingBars(Modifier.align(Alignment.Center)) }
            } else {
                null
            },
        )
        Spacer(Modifier.width(gap))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.titleDisplay,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.byline,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (showBadgeRow) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 1.dp),
                ) {
                    Text(
                        text = item.qualityTag,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.W600),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    if (item.durationLabel.isNotEmpty()) {
                        Text(
                            text = item.durationLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (!showBadgeRow && item.durationLabel.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Text(
                text = item.durationLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(38.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.network_layout_more_options),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(19.dp),
                )
            }
            NetworkTrackContextMenu(
                expanded = menuExpanded,
                onDismiss = { menuExpanded = false },
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onAddToPlaylist = onAddToPlaylist,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun NetworkTrackGridCard(
    item: IndexedNetworkTrack,
    isCurrent: Boolean,
    cardSize: NetworkCardSize,
    showQualityBadges: Boolean,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.cardCornerRadius) }
    val artUrl = remember(item.track.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.track.coverArtId, CARD_ART_PX)
    }
    val titleColor = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground
    val compact = cardSize == NetworkCardSize.COMPACT

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = { menuExpanded = true },
            )
            .padding(2.dp),
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.Rounded.MusicNote,
            shape = shape,
            borderColor = borderColor,
            iconSize = if (compact) 28.dp else 36.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            overlay = if (isCurrent) {
                { SearchPlayingBars(Modifier.align(Alignment.Center)) }
            } else {
                null
            },
        )
        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.titleDisplay,
                    style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.artistDisplay,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showQualityBadges && !compact && item.qualityTag.isNotEmpty()) {
                    Text(
                        text = item.qualityTag,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.network_layout_more_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
                NetworkTrackContextMenu(
                    expanded = menuExpanded,
                    onDismiss = { menuExpanded = false },
                    onPlayNext = onPlayNext,
                    onAddToQueue = onAddToQueue,
                    onAddToPlaylist = onAddToPlaylist,
                )
            }
        }
    }
}

@Composable
internal fun NetworkAlbumListRow(
    item: IndexedNetworkAlbum,
    cardSize: NetworkCardSize,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.rowCornerRadius) }
    val artUrl = remember(item.group.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.group.coverArtId, ROW_ART_PX)
    }
    val gap = if (cardSize == NetworkCardSize.COMPACT) 12.dp else 14.dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(
                horizontal = PAGE_GUTTER,
                vertical = cardSize.rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.Rounded.Album,
            shape = shape,
            borderColor = borderColor,
            iconSize = cardSize.rowArtSize * 0.44f,
            modifier = Modifier.size(cardSize.rowArtSize),
        )
        Spacer(Modifier.width(gap))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.group.title,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.subtitle,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = BitChordIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
internal fun NetworkAlbumGridCard(
    item: IndexedNetworkAlbum,
    cardSize: NetworkCardSize,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.cardCornerRadius) }
    val artUrl = remember(item.group.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.group.coverArtId, CARD_ART_PX)
    }
    val compact = cardSize == NetworkCardSize.COMPACT

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(2.dp),
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.Rounded.Album,
            shape = shape,
            borderColor = borderColor,
            iconSize = if (compact) 28.dp else 38.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
        )
        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
        Text(
            text = item.group.title,
            style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (compact) item.group.artist else item.subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun NetworkArtistListRow(
    item: IndexedNetworkArtist,
    cardSize: NetworkCardSize,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val artUrl = remember(item.group.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.group.coverArtId, ROW_ART_PX)
    }
    val gap = if (cardSize == NetworkCardSize.COMPACT) 12.dp else 14.dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(
                horizontal = PAGE_GUTTER,
                vertical = cardSize.rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.Rounded.Person,
            shape = CircleShape,
            borderColor = borderColor,
            iconSize = cardSize.rowArtSize * 0.48f,
            modifier = Modifier.size(cardSize.rowArtSize),
        )
        Spacer(Modifier.width(gap))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.group.name,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
                } else {
                    MaterialTheme.typography.titleMedium
                },
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.subtitle,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = BitChordIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
internal fun NetworkArtistGridCard(
    item: IndexedNetworkArtist,
    cardSize: NetworkCardSize,
    columns: Int,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.cardCornerRadius) }
    val artUrl = remember(item.group.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.group.coverArtId, CARD_ART_PX)
    }
    val compact = cardSize == NetworkCardSize.COMPACT
    val avatarFraction = if (columns == 1) 0.64f else 0.88f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.Rounded.Person,
            shape = CircleShape,
            borderColor = borderColor,
            iconSize = if (compact) 28.dp else 40.dp,
            modifier = Modifier
                .fillMaxWidth(avatarFraction)
                .aspectRatio(1f),
        )
        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
        Text(
            text = item.group.name,
            style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Text(
            text = if (compact) formatSongCount(item.group.tracks.size) else item.subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun NetworkNewPlaylistListRow(
    cardSize: NetworkCardSize,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.rowCornerRadius) }
    val gap = if (cardSize == NetworkCardSize.COMPACT) 12.dp else 14.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(
                horizontal = PAGE_GUTTER,
                vertical = cardSize.rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(cardSize.rowArtSize)
                .clip(shape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = BitChordIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(if (cardSize == NetworkCardSize.COMPACT) 20.dp else 22.dp),
            )
        }
        Spacer(Modifier.width(gap))
        Text(
            text = stringResource(R.string.new_playlist),
            style = if (cardSize == NetworkCardSize.COMPACT) {
                MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
            } else {
                MaterialTheme.typography.titleMedium
            },
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun NetworkNewPlaylistGridCard(
    cardSize: NetworkCardSize,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.cardCornerRadius) }
    val compact = cardSize == NetworkCardSize.COMPACT
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(2.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                .border(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = BitChordIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(if (compact) 28.dp else 36.dp),
            )
        }
        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
        Text(
            text = stringResource(R.string.new_playlist),
            style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(R.string.network_server),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun NetworkPlaylistListRow(
    item: IndexedNetworkPlaylist,
    cardSize: NetworkCardSize,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.rowCornerRadius) }
    val artUrl = remember(item.playlist.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.playlist.coverArtId, ROW_ART_PX)
    }
    val gap = if (cardSize == NetworkCardSize.COMPACT) 12.dp else 14.dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(
                horizontal = PAGE_GUTTER,
                vertical = cardSize.rowVerticalPadding,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.AutoMirrored.Rounded.QueueMusic,
            shape = shape,
            borderColor = borderColor,
            iconSize = cardSize.rowArtSize * 0.46f,
            modifier = Modifier.size(cardSize.rowArtSize),
        )
        Spacer(Modifier.width(gap))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = item.playlist.name,
                    style = if (cardSize == NetworkCardSize.COMPACT) {
                        MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
                    } else {
                        MaterialTheme.typography.titleMedium
                    },
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.playlist.isSmart) {
                    SmartPlaylistBadge()
                }
            }
            Text(
                text = item.summary,
                style = if (cardSize == NetworkCardSize.COMPACT) {
                    MaterialTheme.typography.bodySmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = BitChordIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
internal fun NetworkPlaylistGridCard(
    item: IndexedNetworkPlaylist,
    cardSize: NetworkCardSize,
    credentialRevision: Long,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val shape = remember(cardSize) { RoundedCornerShape(cardSize.cardCornerRadius) }
    val artUrl = remember(item.playlist.coverArtId, credentialRevision) {
        NetworkCoverArtCache.urlFor(item.playlist.coverArtId, CARD_ART_PX)
    }
    val compact = cardSize == NetworkCardSize.COMPACT

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(2.dp),
    ) {
        NetworkArtworkTile(
            artUrl = artUrl,
            placeholderIcon = Icons.AutoMirrored.Rounded.QueueMusic,
            shape = shape,
            borderColor = borderColor,
            iconSize = if (compact) 28.dp else 38.dp,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            overlay = if (item.playlist.isSmart) {
                {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp),
                    ) {
                        SmartPlaylistBadge()
                    }
                }
            } else {
                null
            },
        )
        Spacer(Modifier.height(if (compact) 6.dp else 8.dp))
        Text(
            text = item.playlist.name,
            style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (compact) formatSongCount(item.playlist.songCount) else item.summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NetworkLayoutSheet(
    activeTab: NetworkTab,
    layoutState: NetworkLayoutState,
    onSelectViewType: (LibraryViewType) -> Unit,
    onSelectCardSize: (NetworkCardSize) -> Unit,
    onToggleQualityBadges: (Boolean) -> Unit,
    onResetDefaults: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val cardShape = RoundedCornerShape(14.dp).continuous()
    val viewOptions = listOf(LibraryViewType.LIST, LibraryViewType.GRID)
    val viewLabels = listOf(
        stringResource(R.string.network_layout_view_list),
        stringResource(R.string.network_layout_view_grid),
    )
    val sizeOptions = NetworkCardSize.entries
    val sizeLabels = sizeOptions.map { stringResource(it.labelRes()) }
    val activeViewType = layoutState.viewTypeFor(activeTab)
    val tabLabel = stringResource(activeTab.labelRes())

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.statusBarsPadding(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp).continuous(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 38.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PAGE_GUTTER)
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.network_layout_options),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = SfIcons.Close,
                        contentDescription = stringResource(R.string.close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            LayoutSectionLabel(stringResource(R.string.network_layout_section_view))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), cardShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.network_layout_view_for_tab, tabLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PillSegmentedControl(
                    options = viewLabels,
                    selectedIndex = viewOptions.indexOf(activeViewType).coerceAtLeast(0),
                    onSelect = { onSelectViewType(viewOptions[it]) },
                )
            }

            Spacer(Modifier.height(18.dp))

            LayoutSectionLabel(stringResource(R.string.network_layout_section_size))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), cardShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PillSegmentedControl(
                    options = sizeLabels,
                    selectedIndex = sizeOptions.indexOf(layoutState.cardSize).coerceAtLeast(0),
                    onSelect = { onSelectCardSize(sizeOptions[it]) },
                )
                Text(
                    text = stringResource(layoutState.cardSize.hintRes()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(18.dp))

            LayoutSectionLabel(stringResource(R.string.network_layout_section_details))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), cardShape),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleQualityBadges(!layoutState.showQualityBadges) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.network_layout_show_quality_badges),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.network_layout_show_quality_badges_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    IosSwitch(
                        checked = layoutState.showQualityBadges,
                        onCheckedChange = onToggleQualityBadges,
                    )
                }
            }

            if (!layoutState.isDefaultDisplay) {
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    TextButton(onClick = onResetDefaults) {
                        Text(text = stringResource(R.string.network_layout_reset))
                    }
                }
            }
        }
    }
}

@Composable
private fun LayoutSectionLabel(text: String) {
    Text(
        text = text.uppercase(Locale.ROOT),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, bottom = 8.dp),
    )
}

@StringRes
internal fun NetworkTab.labelRes(): Int = when (this) {
    NetworkTab.SONGS -> R.string.songs
    NetworkTab.ALBUMS -> R.string.albums
    NetworkTab.ARTISTS -> R.string.artists
    NetworkTab.PLAYLISTS -> R.string.playlists
}

@StringRes
internal fun NetworkCardSize.labelRes(): Int = when (this) {
    NetworkCardSize.COMPACT -> R.string.network_layout_size_compact
    NetworkCardSize.MEDIUM -> R.string.network_layout_size_medium
    NetworkCardSize.LARGE -> R.string.network_layout_size_large
}

@StringRes
internal fun NetworkCardSize.hintRes(): Int = when (this) {
    NetworkCardSize.COMPACT -> R.string.network_layout_size_compact_hint
    NetworkCardSize.MEDIUM -> R.string.network_layout_size_medium_hint
    NetworkCardSize.LARGE -> R.string.network_layout_size_large_hint
}
