package com.music.bitchord.ui.network

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.music.bitchord.data.model.CARD_ART_PX
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.navidrome.NavidromeConfig
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromePlaylist
import com.music.bitchord.data.navidrome.NavidromeProbe
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.ui.components.CoverPlaceholder
import com.music.bitchord.ui.components.LIBRARY_GRID_SPACING
import com.music.bitchord.ui.components.MessageState
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.PillSegmentedControl
import com.music.bitchord.ui.components.ROW_DIVIDER_INSET
import com.music.bitchord.ui.components.SearchField
import com.music.bitchord.ui.components.continuous
import com.music.bitchord.ui.components.thumbnailBorder
import com.music.bitchord.ui.icons.BitChordIcons
import com.music.bitchord.ui.icons.SfIcons
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch

private enum class NetworkTab(val label: String) {
    PLAYLISTS("Playlists"),
    SONGS("Songs"),
    ALBUMS("Albums"),
    ARTISTS("Artists"),
}

private sealed interface NetworkDetail {
    data class Playlist(val id: String) : NetworkDetail
    data class Album(val key: String) : NetworkDetail
    data class Artist(val key: String) : NetworkDetail
}

/**
 * Dedicated Network tab backed by the user's Navidrome server and local cached
 * index. Works offline for browsing, instant local search, and playlist views.
 */
@Composable
fun NetworkScreen(
    contentPadding: PaddingValues,
    hazeState: HazeState,
    currentMediaId: String?,
    onPlayTracks: (tracks: List<Song>, startIndex: Int, shuffle: Boolean) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()

    val serverUrl by NavidromeConfig.serverUrl.collectAsStateWithLifecycle()
    val username by NavidromeConfig.username.collectAsStateWithLifecycle()
    val enabled by NavidromeConfig.enabled.collectAsStateWithLifecycle()
    val probe by NavidromeProbe.status.collectAsStateWithLifecycle()
    val tracks by NavidromeIndex.tracks.collectAsStateWithLifecycle()
    val playlists by NavidromeIndex.playlists.collectAsStateWithLifecycle()
    val syncing by NavidromeIndex.syncing.collectAsStateWithLifecycle()
    val lastError by NavidromeIndex.lastError.collectAsStateWithLifecycle()

    val configured = remember(serverUrl, username, enabled, probe) { NavidromeConfig.isConfigured() }

    var selectedTab by rememberSaveable { mutableStateOf(NetworkTab.PLAYLISTS) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var activeDetail by remember { mutableStateOf<NetworkDetail?>(null) }

    var showSettingsSheet by remember { mutableStateOf(false) }
    var createPlaylistSeedIds by remember { mutableStateOf<List<String>?>(null) }
    var playlistPickerTrack by remember { mutableStateOf<NavidromeTrack?>(null) }

    val albums = remember(tracks) { groupTracksByAlbum(tracks) }
    val artists = remember(tracks) { groupTracksByArtist(tracks) }

    val filteredPlaylists = remember(playlists, searchQuery) {
        if (searchQuery.isBlank()) {
            playlists
        } else {
            val q = searchQuery.trim()
            playlists.filter { it.name.contains(q, ignoreCase = true) }
        }
    }
    val filteredTracks = remember(tracks, searchQuery) {
        if (searchQuery.isBlank()) {
            tracks
        } else {
            val q = searchQuery.trim()
            tracks.filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.artist.contains(q, ignoreCase = true) ||
                    it.album.contains(q, ignoreCase = true)
            }
        }
    }
    val filteredTrackSongs = remember(filteredTracks) {
        filteredTracks.map { it.toBitChordSong() }
    }
    val filteredAlbums = remember(albums, searchQuery) {
        if (searchQuery.isBlank()) {
            albums
        } else {
            val q = searchQuery.trim()
            albums.filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.artist.contains(q, ignoreCase = true)
            }
        }
    }
    val filteredArtists = remember(artists, searchQuery) {
        if (searchQuery.isBlank()) {
            artists
        } else {
            val q = searchQuery.trim()
            artists.filter { it.name.contains(q, ignoreCase = true) }
        }
    }

    val triggerSync: () -> Unit = {
        if (configured && !syncing) {
            scope.launch {
                NavidromeProbe.checkNow(force = true)
                NavidromeIndex.syncNow()
            }
        }
    }

    val detail = activeDetail
    val resolvedPlaylist = (detail as? NetworkDetail.Playlist)?.let { target ->
        playlists.firstOrNull { it.id == target.id }
    }
    val resolvedAlbum = (detail as? NetworkDetail.Album)?.let { target ->
        albums.firstOrNull { it.key == target.key }
    }
    val resolvedArtist = (detail as? NetworkDetail.Artist)?.let { target ->
        artists.firstOrNull { it.key == target.key }
    }
    val detailMissing = detail != null &&
        resolvedPlaylist == null &&
        resolvedAlbum == null &&
        resolvedArtist == null

    LaunchedEffect(detailMissing) {
        if (detailMissing) activeDetail = null
    }

    BackHandler(enabled = detail != null && !detailMissing) {
        activeDetail = null
    }

    when {
        resolvedPlaylist != null -> {
            PlaylistDetailView(
                playlist = resolvedPlaylist,
                contentPadding = contentPadding,
                currentMediaId = currentMediaId,
                onBack = { activeDetail = null },
                onPlayTracks = onPlayTracks,
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onAddToPlaylist = { playlistPickerTrack = it },
                modifier = modifier,
            )
        }

        resolvedAlbum != null -> {
            AlbumDetailView(
                album = resolvedAlbum,
                contentPadding = contentPadding,
                currentMediaId = currentMediaId,
                onBack = { activeDetail = null },
                onPlayTracks = onPlayTracks,
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onAddToPlaylist = { playlistPickerTrack = it },
                modifier = modifier,
            )
        }

        resolvedArtist != null -> {
            ArtistDetailView(
                artist = resolvedArtist,
                contentPadding = contentPadding,
                currentMediaId = currentMediaId,
                onBack = { activeDetail = null },
                onPlayTracks = onPlayTracks,
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onAddToPlaylist = { playlistPickerTrack = it },
                modifier = modifier,
            )
        }

        else -> {
            val (dotColor, statusLabel) = statusPillLabel(configured, enabled, probe)
            LazyColumn(
                modifier = modifier.fillMaxSize(),
                contentPadding = contentPadding,
            ) {
                item(key = "network-header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 8.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "Network",
                                style = MaterialTheme.typography.displayLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                            )
                            Spacer(Modifier.height(6.dp))
                            NetworkStatusPill(
                                dotColor = dotColor,
                                label = statusLabel,
                                onClick = { showSettingsSheet = true },
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        HeaderCircleButton(
                            icon = SfIcons.Cached,
                            contentDescription = "Sync Navidrome",
                            enabled = configured && !syncing,
                            loading = syncing,
                            onClick = triggerSync,
                        )
                        Spacer(Modifier.width(8.dp))
                        HeaderCircleButton(
                            icon = SfIcons.Settings,
                            contentDescription = "Navidrome Settings",
                            enabled = true,
                            loading = false,
                            onClick = { showSettingsSheet = true },
                        )
                    }
                }

                if (!configured && tracks.isEmpty() && playlists.isEmpty()) {
                    item(key = "network-unconfigured") {
                        UnconfiguredCard(
                            onConnectClick = { showSettingsSheet = true },
                            modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                        )
                    }
                } else {
                    if (configured && (probe.state == ProbeState.OFFLINE || !lastError.isNullOrBlank())) {
                        item(key = "network-status-banner") {
                            val amber = statusOfflineColor()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER)
                                    .padding(bottom = 12.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(amber.copy(alpha = 0.12f))
                                    .border(0.5.dp, amber.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(amber),
                                )
                                Spacer(Modifier.width(9.dp))
                                Text(
                                    text = lastError?.takeIf { it.isNotBlank() }
                                        ?: "Server unreachable. Showing cached library.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = amber,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Retry",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.W700),
                                    color = amber,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = !syncing, onClick = triggerSync)
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    item(key = "network-search") {
                        SearchField(
                            query = searchQuery,
                            onQueryChange = { searchQuery = it },
                            onSubmit = {},
                            placeholder = "Search songs, albums, artists, playlists",
                            modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                        )
                        Spacer(Modifier.height(12.dp))
                    }

                    item(key = "network-segments") {
                        PillSegmentedControl(
                            options = NetworkTab.entries.map { it.label },
                            selectedIndex = NetworkTab.entries.indexOf(selectedTab),
                            onSelect = { selectedTab = NetworkTab.entries[it] },
                            modifier = Modifier
                                .padding(horizontal = PAGE_GUTTER)
                                .padding(bottom = 14.dp),
                        )
                    }

                    when (selectedTab) {
                        NetworkTab.PLAYLISTS -> {
                            if (searchQuery.isBlank()) {
                                item(key = "network-new-playlist") {
                                    NewNavidromePlaylistRow(
                                        onClick = { createPlaylistSeedIds = emptyList() },
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                                        thickness = 0.5.dp,
                                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                    )
                                }
                            }
                            if (filteredPlaylists.isEmpty()) {
                                item(key = "network-playlists-empty") {
                                    MessageState(
                                        message = if (searchQuery.isNotBlank()) {
                                            "No playlists match \"$searchQuery\""
                                        } else if (syncing) {
                                            "Syncing playlists from Navidrome…"
                                        } else {
                                            "No playlists cached yet."
                                        },
                                    )
                                }
                            } else {
                                itemsIndexed(
                                    items = filteredPlaylists,
                                    key = { _, pl -> "pl-${pl.id}" },
                                ) { index, playlist ->
                                    NavidromePlaylistRow(
                                        playlist = playlist,
                                        onClick = { activeDetail = NetworkDetail.Playlist(playlist.id) },
                                    )
                                    if (index < filteredPlaylists.lastIndex) {
                                        HorizontalDivider(
                                            modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                                            thickness = 0.5.dp,
                                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                        )
                                    }
                                }
                            }
                        }

                        NetworkTab.SONGS -> {
                            if (filteredTracks.isEmpty()) {
                                item(key = "network-songs-empty") {
                                    MessageState(
                                        message = if (searchQuery.isNotBlank()) {
                                            "No songs match \"$searchQuery\""
                                        } else if (syncing) {
                                            "Syncing songs from Navidrome…"
                                        } else {
                                            "No songs cached yet."
                                        },
                                    )
                                }
                            } else {
                                item(key = "network-songs-actions") {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = PAGE_GUTTER)
                                            .padding(bottom = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        PlayShuffleActions(
                                            enabled = filteredTrackSongs.isNotEmpty(),
                                            playLabel = "Play All",
                                            shuffleLabel = "Shuffle All",
                                            onPlay = { onPlayTracks(filteredTrackSongs, 0, false) },
                                            onShuffle = { onPlayTracks(filteredTrackSongs, 0, true) },
                                        )
                                        Text(
                                            text = formatSongCount(filteredTracks.size),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                itemsIndexed(
                                    items = filteredTracks,
                                    key = { index, track -> "trk-${track.id}-$index" },
                                ) { index, track ->
                                    val isCurrent = currentMediaId != null &&
                                        currentMediaId == NavidromeIndex.trackKey(track.id)
                                    val song = filteredTrackSongs[index]
                                    NavidromeTrackRow(
                                        track = track,
                                        isCurrent = isCurrent,
                                        onClick = { onPlayTracks(filteredTrackSongs, index, false) },
                                        onPlayNext = { onPlayNext(song) },
                                        onAddToQueue = { onAddToQueue(song) },
                                        onAddToPlaylist = { playlistPickerTrack = track },
                                    )
                                    if (index < filteredTracks.lastIndex) {
                                        HorizontalDivider(
                                            modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                                            thickness = 0.5.dp,
                                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                        )
                                    }
                                }
                            }
                        }

                        NetworkTab.ALBUMS -> {
                            if (filteredAlbums.isEmpty()) {
                                item(key = "network-albums-empty") {
                                    MessageState(
                                        message = if (searchQuery.isNotBlank()) {
                                            "No albums match \"$searchQuery\""
                                        } else if (syncing) {
                                            "Syncing albums from Navidrome…"
                                        } else {
                                            "No albums cached yet."
                                        },
                                    )
                                }
                            } else {
                                val rows = filteredAlbums.chunked(2)
                                items(
                                    items = rows,
                                    key = { row -> "alb-row-${row.first().key}" },
                                ) { row ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = PAGE_GUTTER)
                                            .padding(bottom = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(LIBRARY_GRID_SPACING),
                                    ) {
                                        row.forEach { album ->
                                            Box(Modifier.weight(1f)) {
                                                NavidromeAlbumCard(
                                                    album = album,
                                                    onClick = { activeDetail = NetworkDetail.Album(album.key) },
                                                )
                                            }
                                        }
                                        if (row.size == 1) {
                                            Spacer(Modifier.weight(1f))
                                        }
                                    }
                                }
                            }
                        }

                        NetworkTab.ARTISTS -> {
                            if (filteredArtists.isEmpty()) {
                                item(key = "network-artists-empty") {
                                    MessageState(
                                        message = if (searchQuery.isNotBlank()) {
                                            "No artists match \"$searchQuery\""
                                        } else if (syncing) {
                                            "Syncing artists from Navidrome…"
                                        } else {
                                            "No artists cached yet."
                                        },
                                    )
                                }
                            } else {
                                itemsIndexed(
                                    items = filteredArtists,
                                    key = { _, artist -> "artist-${artist.key}" },
                                ) { index, artist ->
                                    NavidromeArtistRow(
                                        artist = artist,
                                        onClick = { activeDetail = NetworkDetail.Artist(artist.key) },
                                    )
                                    if (index < filteredArtists.lastIndex) {
                                        HorizontalDivider(
                                            modifier = Modifier.padding(start = ROW_DIVIDER_INSET),
                                            thickness = 0.5.dp,
                                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSettingsSheet) {
        NavidromeSettingsSheet(
            hazeState = hazeState,
            onDismiss = { showSettingsSheet = false },
        )
    }

    createPlaylistSeedIds?.let { seedIds ->
        NetworkTextDialog(
            title = "New Playlist",
            subtitle = if (seedIds.isEmpty()) {
                "Create a playlist on your Navidrome server."
            } else {
                "Create a playlist and add the selected song."
            },
            initialValue = "",
            placeholder = "Playlist name",
            confirmLabel = "Create",
            onDismiss = { createPlaylistSeedIds = null },
            onConfirm = { name ->
                NavidromeIndex.createPlaylist(name, seedIds).map { }
            },
        )
    }

    playlistPickerTrack?.let { track ->
        AddToNavidromePlaylistSheet(
            track = track,
            playlists = playlists,
            onDismiss = { playlistPickerTrack = null },
            onCreateWithTrack = { createPlaylistSeedIds = listOf(track.id) },
        )
    }
}

@Composable
private fun HeaderCircleButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    loading: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), CircleShape)
            .alpha(if (enabled || loading) 1f else 0.45f)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onBackground,
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun UnconfiguredCard(
    onConnectClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(22.dp).continuous()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), shape)
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(18.dp).continuous())
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SfIcons.Dns,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(30.dp),
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(
            text = "Connect Your Navidrome Server",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Browse your lossless library, smart playlists, and albums offline, with instant local matching and automatic YouTube fallback when away.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(22.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.primary)
                .clickable(onClick = onConnectClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Connect Server",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        }
    }
}

@Composable
private fun NewNavidromePlaylistRow(onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = BitChordIcons.Plus,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(14.dp))
        Text(
            text = "New Playlist",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun NavidromePlaylistRow(
    playlist: NavidromePlaylist,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val artUrl = remember(playlist.coverArtId) {
        NavidromeIndex.coverArtUrl(playlist.coverArtId, ROW_ART_PX)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = PAGE_GUTTER, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(shape)
                .thumbnailBorder(shape),
        ) {
            CoverPlaceholder(
                icon = Icons.AutoMirrored.Rounded.QueueMusic,
                modifier = Modifier.matchParentSize(),
                iconFraction = 0.46f,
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
        Spacer(Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (playlist.isSmart) {
                    SmartPlaylistBadge()
                }
            }
            Text(
                text = formatPlaylistSummary(playlist),
                style = MaterialTheme.typography.bodyMedium,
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
private fun NavidromeAlbumCard(
    album: NavidromeAlbumGroup,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val artUrl = remember(album.coverArtId) {
        NavidromeIndex.coverArtUrl(album.coverArtId, CARD_ART_PX)
    }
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
                .thumbnailBorder(shape),
        ) {
            CoverPlaceholder(
                icon = Icons.Rounded.Album,
                modifier = Modifier.matchParentSize(),
                iconFraction = 0.36f,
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
        Spacer(Modifier.height(8.dp))
        Text(
            text = album.title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "${album.artist} · ${formatSongCount(album.tracks.size)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun NavidromeArtistRow(
    artist: NavidromeArtistGroup,
    onClick: () -> Unit,
) {
    val artUrl = remember(artist.coverArtId) {
        NavidromeIndex.coverArtUrl(artist.coverArtId, ROW_ART_PX)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = PAGE_GUTTER, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .thumbnailBorder(CircleShape),
        ) {
            CoverPlaceholder(
                icon = Icons.Rounded.Person,
                modifier = Modifier.matchParentSize(),
                iconFraction = 0.5f,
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
        Spacer(Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = artist.name,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${formatAlbumCount(artist.albumCount)} · ${formatSongCount(artist.tracks.size)}",
                style = MaterialTheme.typography.bodyMedium,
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
