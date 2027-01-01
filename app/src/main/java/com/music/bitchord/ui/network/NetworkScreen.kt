package com.music.bitchord.ui.network

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.navidrome.NavidromeConfig
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromeProbe
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.data.settings.LibraryViewType
import com.music.bitchord.ui.components.MessageState
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.PillSegmentedControl
import com.music.bitchord.ui.components.SearchField
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.screens.ConnectSettingsRow
import com.music.bitchord.ui.screens.RowDivider
import com.music.bitchord.ui.screens.SettingsGroup
import com.music.bitchord.ui.screens.SettingsRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SEARCH_DEBOUNCE_MS = 120L
private const val SYNC_INDEX_THRESHOLD = 300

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
    listState: LazyListState,
    onConnect: () -> Unit,
    currentMediaId: String?,
    onPlayTracks: (tracks: List<Song>, startIndex: Int, shuffle: Boolean) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    remember(context) { NetworkLayoutStore.ensureInitialized(context) }
    val layoutState by NetworkLayoutStore.state.collectAsStateWithLifecycle()

    val serverUrl by NavidromeConfig.serverUrl.collectAsStateWithLifecycle()
    val username by NavidromeConfig.username.collectAsStateWithLifecycle()
    val enabled by NavidromeConfig.enabled.collectAsStateWithLifecycle()
    val probe by NavidromeProbe.status.collectAsStateWithLifecycle()
    val tracks by NavidromeIndex.tracks.collectAsStateWithLifecycle()
    val playlists by NavidromeIndex.playlists.collectAsStateWithLifecycle()
    val syncing by NavidromeIndex.syncing.collectAsStateWithLifecycle()
    val lastError by NavidromeIndex.lastError.collectAsStateWithLifecycle()
    val lanPeers by LanConnect.peers.collectAsStateWithLifecycle()

    val configured = remember(serverUrl, username, enabled, probe) { NavidromeConfig.isConfigured() }
    val hasLibraryOrConfig = configured || tracks.isNotEmpty() || playlists.isNotEmpty()
    val credentialRevision by NavidromeConfig.credentialRevision.collectAsStateWithLifecycle()

    val selectedTab = layoutState.lastTab
    val activeViewType = layoutState.viewTypeFor(selectedTab)
    val cardSize = layoutState.cardSize
    val showQualityBadges = layoutState.showQualityBadges

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var activeDetail by remember { mutableStateOf<NetworkDetail?>(null) }

    var showSettingsSheet by remember { mutableStateOf(false) }
    var showLayoutSheet by remember { mutableStateOf(false) }
    var createPlaylistSeedIds by remember { mutableStateOf<List<String>?>(null) }
    var playlistPickerTrack by remember { mutableStateOf<NavidromeTrack?>(null) }

    // Seed small libraries synchronously so frame 0 has no loading flash;
    // build large libraries off the main thread to keep scrolling and tab switches fluid.
    var snapshot by remember(serverUrl, username) {
        mutableStateOf(
            if (tracks.size <= SYNC_INDEX_THRESHOLD && playlists.size <= 100) {
                buildNetworkLibrarySnapshot(tracks, playlists)
            } else {
                NetworkLibrarySnapshot.Empty
            },
        )
    }

    LaunchedEffect(serverUrl, username, tracks, playlists) {
        if (snapshot.isReady &&
            snapshot.sourceTracksRef === tracks &&
            snapshot.sourcePlaylistsRef === playlists
        ) {
            return@LaunchedEffect
        }
        snapshot = withContext(Dispatchers.Default) {
            buildNetworkLibrarySnapshot(tracks, playlists)
        }
    }

    var filteredTracks by remember { mutableStateOf<List<IndexedNetworkTrack>>(emptyList()) }
    var filteredAlbums by remember { mutableStateOf<List<IndexedNetworkAlbum>>(emptyList()) }
    var filteredArtists by remember { mutableStateOf<List<IndexedNetworkArtist>>(emptyList()) }
    var filteredPlaylists by remember { mutableStateOf<List<IndexedNetworkPlaylist>>(emptyList()) }
    var filteredTab by remember { mutableStateOf(selectedTab) }
    var filteredQuery by remember { mutableStateOf("") }

    LaunchedEffect(snapshot, selectedTab, searchQuery) {
        val trimmed = searchQuery.trim()
        if (trimmed.isEmpty()) {
            filteredTab = selectedTab
            filteredQuery = ""
            return@LaunchedEffect
        }
        // Debounce only when the user is actively typing on the same tab;
        // switching tabs with an existing query filters immediately.
        if (filteredTab == selectedTab && filteredQuery != trimmed) {
            delay(SEARCH_DEBOUNCE_MS)
        }
        when (selectedTab) {
            NetworkTab.SONGS -> {
                filteredTracks = withContext(Dispatchers.Default) {
                    filterIndexedTracks(snapshot.tracks, trimmed)
                }
            }

            NetworkTab.ALBUMS -> {
                filteredAlbums = withContext(Dispatchers.Default) {
                    filterIndexedAlbums(snapshot.albums, trimmed)
                }
            }

            NetworkTab.ARTISTS -> {
                filteredArtists = withContext(Dispatchers.Default) {
                    filterIndexedArtists(snapshot.artists, trimmed)
                }
            }

            NetworkTab.PLAYLISTS -> {
                filteredPlaylists = withContext(Dispatchers.Default) {
                    filterIndexedPlaylists(snapshot.playlists, trimmed)
                }
            }
        }
        filteredTab = selectedTab
        filteredQuery = trimmed
    }

    val isSearchActive = searchQuery.isNotBlank()
    val searchPendingForTab = isSearchActive &&
        (filteredTab != selectedTab || filteredQuery != searchQuery.trim())

    val displayTracks = if (!isSearchActive) snapshot.tracks else filteredTracks
    val displayAlbums = if (!isSearchActive) snapshot.albums else filteredAlbums
    val displayArtists = if (!isSearchActive) snapshot.artists else filteredArtists
    val displayPlaylists = if (!isSearchActive) snapshot.playlists else filteredPlaylists

    // A later selection always wins, including when it is already cached.
    var cachedQueue by remember(credentialRevision) {
        mutableStateOf<Pair<List<IndexedNetworkTrack>, List<Song>>?>(null)
    }
    var playConversionJob by remember { mutableStateOf<Job?>(null) }
    val launchPlayTracks: (List<IndexedNetworkTrack>, Int, Boolean) -> Unit = { items, index, shuffle ->
        playConversionJob?.cancel()
        val cached = cachedQueue
        val revision = credentialRevision
        if (cached != null && cached.first === items) {
            onPlayTracks(cached.second, index, shuffle)
        } else if (index in items.indices) {
            playConversionJob = scope.launch {
                val songs = withContext(Dispatchers.Default) { items.map { it.toSong() } }
                if (revision == NavidromeConfig.credentialRevision.value) {
                    cachedQueue = items to songs
                    onPlayTracks(songs, index, shuffle)
                }
            }
        }
    }

    // Reset scroll position when actively changing tabs or applying a new search filter,
    // skipping initial composition so returning to Network keeps scroll position intact.
    var initializedScrollObserver by remember { mutableStateOf(false) }
    LaunchedEffect(selectedTab, filteredQuery) {
        if (!initializedScrollObserver) {
            initializedScrollObserver = true
        } else if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
            listState.scrollToItem(0)
        }
    }

    val currentTrackId = remember(currentMediaId) {
        currentMediaId?.let(NavidromeIndex::songIdFromKey)
    }

    val triggerSync: () -> Unit = {
        if (configured && enabled && !syncing) {
            scope.launch {
                NavidromeProbe.checkNow(force = true)
                NavidromeIndex.syncNow()
            }
        }
    }

    val detail = activeDetail
    val resolvedPlaylist = (detail as? NetworkDetail.Playlist)?.let { snapshot.playlistsById[it.id] }
    val resolvedAlbum = (detail as? NetworkDetail.Album)?.let { snapshot.albumsByKey[it.key] }
    val resolvedArtist = (detail as? NetworkDetail.Artist)?.let { snapshot.artistsByKey[it.key] }
    val snapshotMatchesCurrentSource = snapshot.isReady &&
        snapshot.sourceTracksRef === tracks &&
        snapshot.sourcePlaylistsRef === playlists
    val detailMissing = detail != null &&
        snapshotMatchesCurrentSource &&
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
            val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
            val artBorderColor = remember(isDark) {
                if (isDark) Color.White.copy(alpha = 0.15f) else Color.Black.copy(alpha = 0.15f)
            }
            val onlineColor = statusOnlineColor()
            val offlineColor = statusOfflineColor()
            val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
            val serverDotColor = when {
                !configured || !enabled -> mutedColor
                probe.state == ProbeState.ONLINE -> onlineColor
                probe.state == ProbeState.OFFLINE -> offlineColor
                else -> mutedColor
            }
            val tabLabels = NetworkTab.entries.map { stringResource(it.labelRes()) }
            val indexingInitialLibrary = !snapshot.isReady && (tracks.isNotEmpty() || playlists.isNotEmpty())

            val countLabel = networkCountLabel(
                tab = selectedTab,
                visibleCount = when (selectedTab) {
                    NetworkTab.SONGS -> displayTracks.size
                    NetworkTab.ALBUMS -> displayAlbums.size
                    NetworkTab.ARTISTS -> displayArtists.size
                    NetworkTab.PLAYLISTS -> displayPlaylists.size
                },
                totalCount = when (selectedTab) {
                    NetworkTab.SONGS -> snapshot.tracks.size
                    NetworkTab.ALBUMS -> snapshot.albums.size
                    NetworkTab.ARTISTS -> snapshot.artists.size
                    NetworkTab.PLAYLISTS -> snapshot.playlists.size
                },
                isFiltered = isSearchActive && !searchPendingForTab,
            )

            BoxWithConstraints(modifier = modifier.fillMaxSize()) {
                val gridColumns = cardSize.gridColumns(maxWidth)
                val isGrid = activeViewType == LibraryViewType.GRID

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPadding,
                ) {
                    item(key = "network-header", contentType = "header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 8.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.network),
                                style = MaterialTheme.typography.displayLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (hasLibraryOrConfig) {
                                if (configured && enabled) {
                                    NetworkHeaderCircleButton(
                                        icon = SfIcons.Cached,
                                        contentDescription = stringResource(R.string.drive_sync_now),
                                        enabled = !syncing,
                                        loading = syncing,
                                        onClick = triggerSync,
                                    )
                                }
                                NetworkHeaderCircleButton(
                                    icon = Icons.Rounded.Laptop,
                                    contentDescription = stringResource(R.string.connect_to_pc),
                                    statusDotColor = onlineColor.takeIf { lanPeers.isNotEmpty() },
                                    onClick = onConnect,
                                )
                                NetworkHeaderCircleButton(
                                    icon = SfIcons.Settings,
                                    contentDescription = stringResource(R.string.network_layout_server_settings),
                                    statusDotColor = serverDotColor,
                                    onClick = { showSettingsSheet = true },
                                )
                            }
                        }
                    }

                    if (!hasLibraryOrConfig) {
                        item(key = "network-setup-card", contentType = "setup") {
                            SettingsGroup(topSpacing = 4.dp) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.network_setup),
                                        style = MaterialTheme.typography.titleLarge,
                                    )
                                    Text(
                                        text = stringResource(R.string.network_intro),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Button(
                                        onClick = { showSettingsSheet = true },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.network_add_server))
                                    }
                                }
                                RowDivider()
                                ConnectSettingsRow(onClick = onConnect)
                            }
                        }
                    } else {
                        if (configured && enabled && (probe.state == ProbeState.OFFLINE || !lastError.isNullOrBlank())) {
                            item(key = "network-status-banner", contentType = "banner") {
                                NetworkStatusBanner(
                                    accentColor = offlineColor,
                                    message = lastError?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.network_layout_server_offline),
                                    actionLabel = stringResource(R.string.retry),
                                    actionEnabled = !syncing,
                                    onAction = triggerSync,
                                )
                            }
                        } else if (configured && !enabled) {
                            item(key = "network-paused-banner", contentType = "banner") {
                                NetworkStatusBanner(
                                    accentColor = mutedColor,
                                    message = stringResource(R.string.network_layout_server_paused),
                                    actionLabel = stringResource(R.string.settings),
                                    actionEnabled = true,
                                    onAction = { showSettingsSheet = true },
                                )
                            }
                        }

                        item(key = "network-search", contentType = "search") {
                            SearchField(
                                query = searchQuery,
                                onQueryChange = { searchQuery = it },
                                onSubmit = {},
                                placeholder = stringResource(R.string.search_this_list),
                                modifier = Modifier.padding(horizontal = PAGE_GUTTER),
                            )
                            Spacer(Modifier.height(10.dp))
                        }

                        item(key = "network-segments", contentType = "segments") {
                            PillSegmentedControl(
                                options = tabLabels,
                                selectedIndex = NetworkTab.entries.indexOf(selectedTab).coerceAtLeast(0),
                                onSelect = { NetworkLayoutStore.setLastTab(NetworkTab.entries[it]) },
                                modifier = Modifier
                                    .padding(horizontal = PAGE_GUTTER)
                                    .padding(bottom = 10.dp),
                            )
                        }

                        item(key = "network-utility-bar", contentType = "utility") {
                            NetworkUtilityBar(
                                countLabel = countLabel,
                                viewType = activeViewType,
                                showPlayActions = selectedTab == NetworkTab.SONGS && displayTracks.isNotEmpty(),
                                playEnabled = displayTracks.isNotEmpty() && !searchPendingForTab,
                                onPlayAll = { launchPlayTracks(displayTracks, 0, false) },
                                onShuffleAll = { launchPlayTracks(displayTracks, 0, true) },
                                onToggleViewType = { NetworkLayoutStore.toggleViewType(selectedTab) },
                                onOpenLayoutOptions = { showLayoutSheet = true },
                            )
                        }

                        if (indexingInitialLibrary) {
                            item(key = "network-indexing", contentType = "loading") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 48.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(26.dp),
                                        strokeWidth = 2.5.dp,
                                    )
                                }
                            }
                        } else {
                            when (selectedTab) {
                                NetworkTab.SONGS -> {
                                    if (displayTracks.isEmpty() && !searchPendingForTab) {
                                        item(key = "network-songs-empty", contentType = "empty") {
                                            MessageState(
                                                message = when {
                                                    isSearchActive -> stringResource(
                                                        R.string.network_layout_no_songs_match,
                                                        searchQuery.trim(),
                                                    )
                                                    syncing -> stringResource(R.string.network_layout_syncing_songs)
                                                    else -> stringResource(R.string.network_layout_empty_songs)
                                                },
                                            )
                                        }
                                    } else if (isGrid) {
                                        networkGridRows(
                                            items = displayTracks,
                                            columns = gridColumns,
                                            cardSize = cardSize,
                                            keyPrefix = "trk-grid",
                                            contentType = "trk-grid-c$gridColumns",
                                            keyOf = { it.stableKey },
                                        ) { index, item ->
                                            val isCurrent = currentTrackId != null &&
                                                currentTrackId == item.track.id
                                            NetworkTrackGridCard(
                                                item = item,
                                                isCurrent = isCurrent,
                                                cardSize = cardSize,
                                                showQualityBadges = showQualityBadges,
                                                credentialRevision = credentialRevision,
                                                borderColor = artBorderColor,
                                                onClick = { launchPlayTracks(displayTracks, index, false) },
                                                onPlayNext = { onPlayNext(item.toSong()) },
                                                onAddToQueue = { onAddToQueue(item.toSong()) },
                                                onAddToPlaylist = { playlistPickerTrack = item.track },
                                            )
                                        }
                                    } else {
                                        itemsIndexed(
                                            items = displayTracks,
                                            key = { _, item -> item.stableKey },
                                            contentType = { _, _ -> "trk-list" },
                                        ) { index, item ->
                                            val isCurrent = currentTrackId != null &&
                                                currentTrackId == item.track.id
                                            NetworkTrackListRow(
                                                item = item,
                                                isCurrent = isCurrent,
                                                cardSize = cardSize,
                                                showQualityBadges = showQualityBadges,
                                                credentialRevision = credentialRevision,
                                                borderColor = artBorderColor,
                                                onClick = { launchPlayTracks(displayTracks, index, false) },
                                                onPlayNext = { onPlayNext(item.toSong()) },
                                                onAddToQueue = { onAddToQueue(item.toSong()) },
                                                onAddToPlaylist = { playlistPickerTrack = item.track },
                                            )
                                            if (index < displayTracks.lastIndex) {
                                                NetworkRowDivider(cardSize)
                                            }
                                        }
                                    }
                                }

                                NetworkTab.ALBUMS -> {
                                    if (displayAlbums.isEmpty() && !searchPendingForTab) {
                                        item(key = "network-albums-empty", contentType = "empty") {
                                            MessageState(
                                                message = when {
                                                    isSearchActive -> stringResource(
                                                        R.string.network_layout_no_albums_match,
                                                        searchQuery.trim(),
                                                    )
                                                    syncing -> stringResource(R.string.network_layout_syncing_albums)
                                                    else -> stringResource(R.string.network_layout_empty_albums)
                                                },
                                            )
                                        }
                                    } else if (isGrid) {
                                        networkGridRows(
                                            items = displayAlbums,
                                            columns = gridColumns,
                                            cardSize = cardSize,
                                            keyPrefix = "alb-grid",
                                            contentType = "alb-grid-c$gridColumns",
                                            keyOf = { it.stableKey },
                                        ) { _, item ->
                                            NetworkAlbumGridCard(
                                                item = item,
                                                cardSize = cardSize,
                                                credentialRevision = credentialRevision,
                                                borderColor = artBorderColor,
                                                onClick = { activeDetail = NetworkDetail.Album(item.group.key) },
                                            )
                                        }
                                    } else {
                                        itemsIndexed(
                                            items = displayAlbums,
                                            key = { _, item -> item.stableKey },
                                            contentType = { _, _ -> "alb-list" },
                                        ) { index, item ->
                                            NetworkAlbumListRow(
                                                item = item,
                                                cardSize = cardSize,
                                                credentialRevision = credentialRevision,
                                                borderColor = artBorderColor,
                                                onClick = { activeDetail = NetworkDetail.Album(item.group.key) },
                                            )
                                            if (index < displayAlbums.lastIndex) {
                                                NetworkRowDivider(cardSize)
                                            }
                                        }
                                    }
                                }

                                NetworkTab.ARTISTS -> {
                                    if (displayArtists.isEmpty() && !searchPendingForTab) {
                                        item(key = "network-artists-empty", contentType = "empty") {
                                            MessageState(
                                                message = when {
                                                    isSearchActive -> stringResource(
                                                        R.string.network_layout_no_artists_match,
                                                        searchQuery.trim(),
                                                    )
                                                    syncing -> stringResource(R.string.network_layout_syncing_artists)
                                                    else -> stringResource(R.string.network_layout_empty_artists)
                                                },
                                            )
                                        }
                                    } else if (isGrid) {
                                        networkGridRows(
                                            items = displayArtists,
                                            columns = gridColumns,
                                            cardSize = cardSize,
                                            keyPrefix = "art-grid",
                                            contentType = "art-grid-c$gridColumns",
                                            keyOf = { it.stableKey },
                                        ) { _, item ->
                                            NetworkArtistGridCard(
                                                item = item,
                                                cardSize = cardSize,
                                                columns = gridColumns,
                                                credentialRevision = credentialRevision,
                                                borderColor = artBorderColor,
                                                onClick = { activeDetail = NetworkDetail.Artist(item.group.key) },
                                            )
                                        }
                                    } else {
                                        itemsIndexed(
                                            items = displayArtists,
                                            key = { _, item -> item.stableKey },
                                            contentType = { _, _ -> "art-list" },
                                        ) { index, item ->
                                            NetworkArtistListRow(
                                                item = item,
                                                cardSize = cardSize,
                                                credentialRevision = credentialRevision,
                                                borderColor = artBorderColor,
                                                onClick = { activeDetail = NetworkDetail.Artist(item.group.key) },
                                            )
                                            if (index < displayArtists.lastIndex) {
                                                NetworkRowDivider(cardSize)
                                            }
                                        }
                                    }
                                }

                                NetworkTab.PLAYLISTS -> {
                                    if (isGrid) {
                                        val includeCreateCard = !isSearchActive
                                        val totalSlots = displayPlaylists.size + if (includeCreateCard) 1 else 0
                                        if (totalSlots == 0 && !searchPendingForTab) {
                                            item(key = "network-playlists-empty", contentType = "empty") {
                                                MessageState(
                                                    message = stringResource(
                                                        R.string.network_layout_no_playlists_match,
                                                        searchQuery.trim(),
                                                    ),
                                                )
                                            }
                                        } else {
                                            val safeColumns = gridColumns.coerceAtLeast(1)
                                            val rowCount = (totalSlots + safeColumns - 1) / safeColumns
                                            items(
                                                count = rowCount,
                                                key = { rowIndex ->
                                                    val start = rowIndex * safeColumns
                                                    if (includeCreateCard && start == 0) {
                                                        "pl-grid-c$safeColumns:new"
                                                    } else {
                                                        val itemIdx = start - if (includeCreateCard) 1 else 0
                                                        "pl-grid-c$safeColumns:${displayPlaylists[itemIdx].stableKey}"
                                                    }
                                                },
                                                contentType = { "pl-grid-c$safeColumns" },
                                            ) { rowIndex ->
                                                val start = rowIndex * safeColumns
                                                val end = minOf(start + safeColumns, totalSlots)
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = PAGE_GUTTER)
                                                        .padding(bottom = cardSize.gridRowBottomPadding),
                                                    horizontalArrangement = Arrangement.spacedBy(cardSize.gridSpacing),
                                                ) {
                                                    for (slot in start until end) {
                                                        Box(Modifier.weight(1f)) {
                                                            if (includeCreateCard && slot == 0) {
                                                                NetworkNewPlaylistGridCard(
                                                                    cardSize = cardSize,
                                                                    onClick = { createPlaylistSeedIds = emptyList() },
                                                                )
                                                            } else {
                                                                val item = displayPlaylists[
                                                                    slot - if (includeCreateCard) 1 else 0,
                                                                ]
                                                                NetworkPlaylistGridCard(
                                                                    item = item,
                                                                    cardSize = cardSize,
                                                                    credentialRevision = credentialRevision,
                                                                    borderColor = artBorderColor,
                                                                    onClick = {
                                                                        activeDetail = NetworkDetail.Playlist(
                                                                            item.playlist.id,
                                                                        )
                                                                    },
                                                                )
                                                            }
                                                        }
                                                    }
                                                    val missing = safeColumns - (end - start)
                                                    if (missing > 0) {
                                                        repeat(missing) { Spacer(Modifier.weight(1f)) }
                                                    }
                                                }
                                            }
                                            if (displayPlaylists.isEmpty() && !searchPendingForTab) {
                                                item(key = "network-playlists-empty-hint", contentType = "empty") {
                                                    MessageState(
                                                        message = if (syncing) {
                                                            stringResource(R.string.network_layout_syncing_playlists)
                                                        } else {
                                                            stringResource(R.string.network_layout_empty_playlists)
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        if (!isSearchActive) {
                                            item(key = "network-new-playlist", contentType = "pl-new") {
                                                NetworkNewPlaylistListRow(
                                                    cardSize = cardSize,
                                                    onClick = { createPlaylistSeedIds = emptyList() },
                                                )
                                                NetworkRowDivider(cardSize)
                                            }
                                        }
                                        if (displayPlaylists.isEmpty() && !searchPendingForTab) {
                                            item(key = "network-playlists-empty", contentType = "empty") {
                                                MessageState(
                                                    message = when {
                                                        isSearchActive -> stringResource(
                                                            R.string.network_layout_no_playlists_match,
                                                            searchQuery.trim(),
                                                        )
                                                        syncing -> stringResource(R.string.network_layout_syncing_playlists)
                                                        else -> stringResource(R.string.network_layout_empty_playlists)
                                                    },
                                                )
                                            }
                                        } else {
                                            itemsIndexed(
                                                items = displayPlaylists,
                                                key = { _, item -> item.stableKey },
                                                contentType = { _, _ -> "pl-list" },
                                            ) { index, item ->
                                                NetworkPlaylistListRow(
                                                    item = item,
                                                    cardSize = cardSize,
                                                    credentialRevision = credentialRevision,
                                                    borderColor = artBorderColor,
                                                    onClick = {
                                                        activeDetail = NetworkDetail.Playlist(item.playlist.id)
                                                    },
                                                )
                                                if (index < displayPlaylists.lastIndex) {
                                                    NetworkRowDivider(cardSize)
                                                }
                                            }
                                        }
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
            onDismiss = { showSettingsSheet = false },
        )
    }

    if (showLayoutSheet) {
        NetworkLayoutSheet(
            activeTab = selectedTab,
            layoutState = layoutState,
            onSelectViewType = { NetworkLayoutStore.setViewType(selectedTab, it) },
            onSelectCardSize = NetworkLayoutStore::setCardSize,
            onToggleQualityBadges = NetworkLayoutStore::setShowQualityBadges,
            onResetDefaults = NetworkLayoutStore::resetDisplay,
            onDismiss = { showLayoutSheet = false },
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

/**
 * Renders [items] as indexed multi-column rows inside the parent [LazyColumn]
 * without allocating intermediate `chunked()` lists.
 */
private fun <T> LazyListScope.networkGridRows(
    items: List<T>,
    columns: Int,
    cardSize: NetworkCardSize,
    keyPrefix: String,
    contentType: String,
    keyOf: (T) -> String,
    card: @Composable (index: Int, item: T) -> Unit,
) {
    val safeColumns = columns.coerceAtLeast(1)
    val rowCount = (items.size + safeColumns - 1) / safeColumns
    items(
        count = rowCount,
        key = { rowIndex ->
            val start = rowIndex * safeColumns
            "$keyPrefix-c$safeColumns:${keyOf(items[start])}"
        },
        contentType = { contentType },
    ) { rowIndex ->
        val start = rowIndex * safeColumns
        val end = minOf(start + safeColumns, items.size)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PAGE_GUTTER)
                .padding(bottom = cardSize.gridRowBottomPadding),
            horizontalArrangement = Arrangement.spacedBy(cardSize.gridSpacing),
        ) {
            for (index in start until end) {
                Box(Modifier.weight(1f)) {
                    card(index, items[index])
                }
            }
            val missing = safeColumns - (end - start)
            if (missing > 0) {
                repeat(missing) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun NetworkStatusBanner(
    accentColor: Color,
    message: String,
    actionLabel: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER)
            .padding(bottom = 10.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(accentColor.copy(alpha = 0.12f))
            .border(0.5.dp, accentColor.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(accentColor),
        )
        Spacer(Modifier.width(9.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = accentColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = actionLabel,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.W700),
            color = accentColor,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = actionEnabled, onClick = onAction)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun networkCountLabel(
    tab: NetworkTab,
    visibleCount: Int,
    totalCount: Int,
    isFiltered: Boolean,
): String {
    val totalLabel = when (tab) {
        NetworkTab.SONGS -> pluralStringResource(R.plurals.song_count_plural, totalCount, totalCount)
        NetworkTab.ALBUMS -> pluralStringResource(R.plurals.album_count, totalCount, totalCount)
        NetworkTab.ARTISTS -> pluralStringResource(R.plurals.artist_count, totalCount, totalCount)
        NetworkTab.PLAYLISTS -> pluralStringResource(
            R.plurals.network_layout_playlist_count,
            totalCount,
            totalCount,
        )
    }
    return if (isFiltered) {
        stringResource(R.string.network_layout_filtered_count, visibleCount, totalLabel)
    } else {
        totalLabel
    }
}

@Composable
internal fun NetworkServerRow(onClick: () -> Unit) {
    val serverUrl by NavidromeConfig.serverUrl.collectAsStateWithLifecycle()
    val username by NavidromeConfig.username.collectAsStateWithLifecycle()
    val enabled by NavidromeConfig.enabled.collectAsStateWithLifecycle()
    val probe by NavidromeProbe.status.collectAsStateWithLifecycle()
    val tracks by NavidromeIndex.tracks.collectAsStateWithLifecycle()
    val syncing by NavidromeIndex.syncing.collectAsStateWithLifecycle()
    val configured = serverUrl.isNotBlank() && username.isNotBlank() && NavidromeConfig.isConfigured()
    val count = pluralStringResource(R.plurals.song_count_plural, tracks.size, tracks.size)
    SettingsRow(
        icon = SfIcons.Dns,
        title = stringResource(R.string.network_server),
        subtitle = when {
            !configured -> stringResource(R.string.network_setup)
            syncing -> stringResource(R.string.network_syncing)
            else -> "$username · $count"
        },
        trailing = if (configured) {
            {
                val (color, label) = statusPillLabel(configured, enabled, probe)
                NetworkStatusPill(dotColor = color, label = label)
            }
        } else null,
        onClick = onClick,
    )
}
