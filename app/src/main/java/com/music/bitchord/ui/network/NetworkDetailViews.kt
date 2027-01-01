package com.music.bitchord.ui.network

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromePlaylist
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.ui.components.CoverPlaceholder
import com.music.bitchord.ui.components.MessageState
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.ROW_DIVIDER_INSET
import com.music.bitchord.ui.components.thumbnailBorder
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

// Building a queue computes an authenticated cover URL for each track. Keep it
// off the render thread and cancel pending work when the displayed list changes.
@Composable
private fun rememberDetailPlayback(
    tracks: List<NavidromeTrack>,
    play: (List<Song>, Int, Boolean) -> Unit,
): (Int, Boolean) -> Unit = key(tracks) {
    val scope = rememberCoroutineScope()
    val currentPlay by rememberUpdatedState(play)
    var pending by remember { mutableStateOf<Job?>(null) }
    val start: (Int, Boolean) -> Unit = { index, shuffle ->
        pending?.cancel()
        pending = scope.launch {
            val songs = withContext(Dispatchers.Default) { tracks.map { it.toBitChordSong() } }
            currentPlay(songs, index, shuffle)
        }
    }
    start
}

@Composable
internal fun PlaylistDetailView(
    playlist: NavidromePlaylist,
    contentPadding: PaddingValues,
    currentMediaId: String?,
    onBack: () -> Unit,
    onPlayTracks: (List<Song>, Int, Boolean) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    onAddToPlaylist: (NavidromeTrack) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loadedTracks by remember(playlist.id) {
        mutableStateOf(playlist.songIds.mapNotNull { NavidromeIndex.trackById(it) })
    }
    var loading by remember(playlist.id) { mutableStateOf(true) }
    var usedCachedFallback by remember(playlist.id) { mutableStateOf(false) }

    var menuExpanded by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    LaunchedEffect(playlist.id) {
        loading = true
        val fetched = NavidromeIndex.getPlaylistTracks(playlist.id)
        fetched.fold(
            onSuccess = { remoteTracks ->
                if (remoteTracks.isNotEmpty() || playlist.songIds.isEmpty()) {
                    loadedTracks = remoteTracks
                    usedCachedFallback = false
                } else {
                    loadedTracks = playlist.songIds.mapNotNull { NavidromeIndex.trackById(it) }
                    usedCachedFallback = loadedTracks.isNotEmpty()
                }
            },
            onFailure = {
                loadedTracks = playlist.songIds.mapNotNull { NavidromeIndex.trackById(it) }
                usedCachedFallback = true
            },
        )
        loading = false
    }

    val startPlayback = rememberDetailPlayback(loadedTracks, onPlayTracks)
    val artUrl = remember(playlist.coverArtId) {
        NavidromeIndex.coverArtUrl(playlist.coverArtId, CARD_ART_PX)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item(key = "playlist-detail-header") {
            DetailTopBar(
                label = if (playlist.isSmart) "Smart Playlist" else "Playlist",
                onBack = onBack,
                actions = {
                    if (!playlist.isSmart) {
                        Box {
                            IconButton(onClick = { menuExpanded = true }) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = "Playlist options",
                                    tint = MaterialTheme.colorScheme.onBackground,
                                )
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Rename Playlist") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = SfIcons.Pencil,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        showRenameDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Delete Playlist",
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = SfIcons.Trash,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        showDeleteDialog = true
                                    },
                                )
                            }
                        }
                    }
                },
            )

            DetailHeroHeader(
                title = playlist.name,
                subtitle = formatPlaylistSummary(
                    playlist.copy(
                        songCount = if (loadedTracks.isNotEmpty()) loadedTracks.size else playlist.songCount,
                        durationSec = if (loadedTracks.isNotEmpty()) {
                            loadedTracks.sumOf { it.durationSec }
                        } else {
                            playlist.durationSec
                        },
                    ),
                ),
                artUrl = artUrl,
                placeholderIcon = Icons.AutoMirrored.Rounded.QueueMusic,
                isSmartBadge = playlist.isSmart,
                circularArt = false,
                notice = "Showing cached tracks while offline".takeIf { usedCachedFallback },
                hasTracks = loadedTracks.isNotEmpty(),
                onPlay = { startPlayback(0, false) },
                onShuffle = { startPlayback(0, true) },
            )
        }

        if (loading && loadedTracks.isEmpty()) {
            item(key = "playlist-loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                }
            }
        } else if (loadedTracks.isEmpty()) {
            item(key = "playlist-empty") {
                MessageState("This playlist has no tracks yet.")
            }
        } else {
            itemsIndexed(
                items = loadedTracks,
                key = { index, track -> "pl-${playlist.id}-${track.id}-$index" },
            ) { index, track ->
                val isCurrent = currentMediaId != null && currentMediaId == NavidromeIndex.trackKey(track.id)
                NavidromeTrackRow(
                    track = track,
                    isCurrent = isCurrent,
                    onClick = { startPlayback(index, false) },
                    onPlayNext = { onPlayNext(track.toBitChordSong()) },
                    onAddToQueue = { onAddToQueue(track.toBitChordSong()) },
                    onAddToPlaylist = { onAddToPlaylist(track) },
                    onRemoveFromPlaylist = if (playlist.isSmart) {
                        null
                    } else {
                        {
                            scope.launch {
                                NavidromeIndex.removeTrackFromPlaylist(playlist.id, index).fold(
                                    onSuccess = {
                                        loadedTracks = loadedTracks.filterIndexed { i, _ -> i != index }
                                        Toast.makeText(
                                            context,
                                            "Removed from ${playlist.name}",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    },
                                    onFailure = { err ->
                                        Toast.makeText(
                                            context,
                                            err.message ?: "Could not remove track",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    },
                                )
                            }
                        }
                    },
                )
                if (index < loadedTracks.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                    )
                }
            }
        }
    }

    if (showRenameDialog) {
        NetworkTextDialog(
            title = "Rename Playlist",
            subtitle = "Update this playlist name on your Navidrome server.",
            initialValue = playlist.name,
            placeholder = "Playlist name",
            confirmLabel = "Save",
            onDismiss = { showRenameDialog = false },
            onConfirm = { newName ->
                NavidromeIndex.renamePlaylist(playlist.id, newName)
            },
        )
    }

    if (showDeleteDialog) {
        DeletePlaylistDialog(
            playlistName = playlist.name,
            onDismiss = { showDeleteDialog = false },
            onConfirmDelete = {
                NavidromeIndex.deletePlaylist(playlist.id).onSuccess {
                    onBack()
                }
            },
        )
    }
}

@Composable
internal fun AlbumDetailView(
    album: NavidromeAlbumGroup,
    contentPadding: PaddingValues,
    currentMediaId: String?,
    onBack: () -> Unit,
    onPlayTracks: (List<Song>, Int, Boolean) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    onAddToPlaylist: (NavidromeTrack) -> Unit,
    modifier: Modifier = Modifier,
) {
    val startPlayback = rememberDetailPlayback(album.tracks, onPlayTracks)
    val artUrl = remember(album.coverArtId) {
        NavidromeIndex.coverArtUrl(album.coverArtId, CARD_ART_PX)
    }
    val subtitle = remember(album.artist, album.tracks) {
        buildList {
            add(album.artist)
            add(formatSongCount(album.tracks.size))
            val dur = formatTotalDuration(album.totalDurationSec)
            if (dur.isNotEmpty()) add(dur)
        }.joinToString(" · ")
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item(key = "album-detail-header") {
            DetailTopBar(label = "Album", onBack = onBack)
            DetailHeroHeader(
                title = album.title,
                subtitle = subtitle,
                artUrl = artUrl,
                placeholderIcon = Icons.Rounded.Album,
                isSmartBadge = false,
                circularArt = false,
                notice = null,
                hasTracks = album.tracks.isNotEmpty(),
                onPlay = { startPlayback(0, false) },
                onShuffle = { startPlayback(0, true) },
            )
        }

        itemsIndexed(
            items = album.tracks,
            key = { index, track -> "alb-${album.key}-${track.id}-$index" },
        ) { index, track ->
            val isCurrent = currentMediaId != null && currentMediaId == NavidromeIndex.trackKey(track.id)
            NavidromeTrackRow(
                track = track,
                isCurrent = isCurrent,
                trackNumber = index + 1,
                onClick = { startPlayback(index, false) },
                onPlayNext = { onPlayNext(track.toBitChordSong()) },
                onAddToQueue = { onAddToQueue(track.toBitChordSong()) },
                onAddToPlaylist = { onAddToPlaylist(track) },
            )
            if (index < album.tracks.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = PAGE_GUTTER + 44.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                )
            }
        }
    }
}

@Composable
internal fun ArtistDetailView(
    artist: NavidromeArtistGroup,
    contentPadding: PaddingValues,
    currentMediaId: String?,
    onBack: () -> Unit,
    onPlayTracks: (List<Song>, Int, Boolean) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    onAddToPlaylist: (NavidromeTrack) -> Unit,
    modifier: Modifier = Modifier,
) {
    val startPlayback = rememberDetailPlayback(artist.tracks, onPlayTracks)
    val artUrl = remember(artist.coverArtId) {
        NavidromeIndex.coverArtUrl(artist.coverArtId, CARD_ART_PX)
    }
    val subtitle = remember(artist.albumCount, artist.tracks) {
        buildList {
            add(formatAlbumCount(artist.albumCount))
            add(formatSongCount(artist.tracks.size))
            val dur = formatTotalDuration(artist.totalDurationSec)
            if (dur.isNotEmpty()) add(dur)
        }.joinToString(" · ")
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item(key = "artist-detail-header") {
            DetailTopBar(label = "Artist", onBack = onBack)
            DetailHeroHeader(
                title = artist.name,
                subtitle = subtitle,
                artUrl = artUrl,
                placeholderIcon = Icons.Rounded.Person,
                isSmartBadge = false,
                circularArt = true,
                notice = null,
                hasTracks = artist.tracks.isNotEmpty(),
                onPlay = { startPlayback(0, false) },
                onShuffle = { startPlayback(0, true) },
            )
        }

        itemsIndexed(
            items = artist.tracks,
            key = { index, track -> "art-${artist.key}-${track.id}-$index" },
        ) { index, track ->
            val isCurrent = currentMediaId != null && currentMediaId == NavidromeIndex.trackKey(track.id)
            NavidromeTrackRow(
                track = track,
                isCurrent = isCurrent,
                onClick = { startPlayback(index, false) },
                onPlayNext = { onPlayNext(track.toBitChordSong()) },
                onAddToQueue = { onAddToQueue(track.toBitChordSong()) },
                onAddToPlaylist = { onAddToPlaylist(track) },
            )
            if (index < artist.tracks.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                )
            }
        }
    }
}

@Composable
private fun DetailTopBar(
    label: String,
    onBack: () -> Unit,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = SfIcons.ArrowBack,
                contentDescription = "Back",
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.size(21.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
private fun DetailHeroHeader(
    title: String,
    subtitle: String,
    artUrl: String?,
    placeholderIcon: ImageVector,
    isSmartBadge: Boolean,
    circularArt: Boolean,
    notice: String?,
    hasTracks: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
) {
    val artShape = if (circularArt) CircleShape else RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER)
            .padding(top = 6.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(188.dp)
                .clip(artShape)
                .thumbnailBorder(artShape),
        ) {
            CoverPlaceholder(
                icon = placeholderIcon,
                modifier = Modifier.matchParentSize(),
                iconFraction = 0.38f,
            )
            if (artUrl != null) {
                AsyncImage(
                    model = artUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isSmartBadge) {
            Spacer(Modifier.height(6.dp))
            SmartPlaylistBadge()
        }
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (notice != null) {
            Spacer(Modifier.height(10.dp))
            val amber = statusOfflineColor()
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(amber.copy(alpha = 0.14f))
                    .border(0.5.dp, amber.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(amber),
                )
                Text(
                    text = notice,
                    style = MaterialTheme.typography.labelMedium,
                    color = amber,
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        PlayShuffleActions(
            enabled = hasTracks,
            onPlay = onPlay,
            onShuffle = onShuffle,
        )
    }
}

@Composable
internal fun SmartPlaylistBadge(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = SfIcons.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(11.dp),
        )
        Text(
            text = "Smart",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.W600),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
    }
}
