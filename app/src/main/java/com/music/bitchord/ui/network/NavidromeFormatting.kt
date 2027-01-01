package com.music.bitchord.ui.network

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromePlaylist
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.navidrome.ProbeSnapshot
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.ui.components.CoverPlaceholder
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.SearchPlayingBars
import com.music.bitchord.ui.components.thumbnailBorder
import com.music.bitchord.ui.icons.BitChordIcons
import com.music.bitchord.ui.icons.SfIcons
import java.util.Locale

private val LOSSLESS_SUFFIXES = setOf("flac", "alac", "wav", "aiff", "ape", "wv", "dsf", "dff")
private const val BYTES_PER_KB = 1024.0
private const val BYTES_PER_MB = BYTES_PER_KB * 1024.0
private const val BYTES_PER_GB = BYTES_PER_MB * 1024.0

/**
 * Converts a [NavidromeTrack] into BitChord's [Song] model using the canonical
 * Navidrome track key as `videoId` so playback routing and `currentMediaId`
 * highlighting stay aligned.
 */
fun NavidromeTrack.toBitChordSong(duration: String = formatDurationFast(durationSec)): Song = Song(
    videoId = NavidromeIndex.trackKey(id),
    title = title,
    artist = artist,
    thumbnailUrl = NetworkCoverArtCache.urlFor(coverArtId, 512),
    durationText = duration.ifEmpty { null },
    artistId = artistId,
    artists = if (artist.isNotBlank()) listOf(ArtistRef(name = artist, browseId = artistId)) else emptyList(),
    albumId = albumId,
    albumName = album.ifBlank { null },
    sourceQuality = navidromeSourceQuality(suffix, bitRateKbps),
)

internal fun navidromeSourceQuality(suffix: String, bitRateKbps: Int?): String? = when {
    suffix.lowercase(Locale.ROOT) in LOSSLESS_SUFFIXES -> "LOSSLESS"
    bitRateKbps != null && bitRateKbps >= 256 -> "HIGH"
    else -> null
}

internal fun formatNavidromeDuration(durationSec: Int): String {
    if (durationSec <= 0) return ""
    val hours = durationSec / 3600
    val minutes = (durationSec % 3600) / 60
    val seconds = durationSec % 60
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }
}

internal fun formatTotalDuration(durationSec: Int): String {
    if (durationSec <= 0) return ""
    val hours = durationSec / 3600
    val minutes = (durationSec % 3600) / 60
    return when {
        hours > 0 && minutes > 0 -> "$hours hr $minutes min"
        hours > 0 -> "$hours hr"
        minutes > 0 -> "$minutes min"
        else -> "< 1 min"
    }
}

internal fun formatBytesCompact(bytes: Long): String {
    if (bytes <= 0L) return ""
    return when {
        bytes >= BYTES_PER_GB -> String.format(Locale.ROOT, "%.1f GB", bytes / BYTES_PER_GB)
        bytes >= BYTES_PER_MB -> {
            val mb = bytes / BYTES_PER_MB
            if (mb >= 10.0) "${mb.toInt()} MB" else String.format(Locale.ROOT, "%.1f MB", mb)
        }
        else -> "${(bytes / BYTES_PER_KB).toInt().coerceAtLeast(1)} KB"
    }
}

internal fun formatTrackQualityTag(track: NavidromeTrack): String {
    val formatLabel = buildString {
        val ext = track.suffix.trim().uppercase(Locale.ROOT)
        if (ext.isNotEmpty()) append(ext)
        val br = track.bitRateKbps
        if (br != null && br > 0 && ext.lowercase(Locale.ROOT) !in LOSSLESS_SUFFIXES) {
            if (isNotEmpty()) append(" ")
            append("${br}k")
        }
    }
    val sizeLabel = formatBytesCompact(track.sizeBytes)
    return listOf(formatLabel, sizeLabel).filter { it.isNotEmpty() }.joinToString(" · ")
}

internal fun formatSongCount(count: Int): String = if (count == 1) "1 song" else "$count songs"

internal fun formatAlbumCount(count: Int): String = if (count == 1) "1 album" else "$count albums"

internal fun formatPlaylistSummary(playlist: NavidromePlaylist): String {
    val parts = buildList {
        add(formatSongCount(playlist.songCount))
        val dur = formatTotalDuration(playlist.durationSec)
        if (dur.isNotEmpty()) add(dur)
    }
    return parts.joinToString(" · ")
}

internal fun formatRelativeSyncTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (timestampMs <= 0L) return "Never synced"
    val diffSec = ((nowMs - timestampMs).coerceAtLeast(0L)) / 1000L
    return when {
        diffSec < 60L -> "Just now"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86_400L -> "${diffSec / 3600L}h ago"
        else -> "${diffSec / 86_400L}d ago"
    }
}

internal data class NavidromeAlbumGroup(
    val key: String,
    val title: String,
    val artist: String,
    val coverArtId: String?,
    val tracks: List<NavidromeTrack>,
) {
    val totalDurationSec: Int get() = tracks.sumOf { it.durationSec }
}

internal data class NavidromeArtistGroup(
    val key: String,
    val name: String,
    val coverArtId: String?,
    val albumCount: Int,
    val tracks: List<NavidromeTrack>,
) {
    val totalDurationSec: Int get() = tracks.sumOf { it.durationSec }
}

internal fun groupTracksByAlbum(tracks: List<NavidromeTrack>): List<NavidromeAlbumGroup> {
    if (tracks.isEmpty()) return emptyList()
    return tracks
        .groupBy { track ->
            track.albumId?.takeIf { it.isNotBlank() }
                ?: "${track.album.ifBlank { "Unknown Album" }}::${track.artist.ifBlank { "Unknown Artist" }}".lowercase(Locale.ROOT)
        }
        .map { (key, albumTracks) ->
            val first = albumTracks.first()
            val albumArtists = albumTracks.map { it.artist }.filter { it.isNotBlank() }.distinct()
            val displayArtist = when {
                albumArtists.isEmpty() -> "Unknown Artist"
                albumArtists.size == 1 -> albumArtists.first()
                else -> "Various Artists"
            }
            NavidromeAlbumGroup(
                key = key,
                title = first.album.ifBlank { "Unknown Album" },
                artist = displayArtist,
                coverArtId = albumTracks.firstNotNullOfOrNull { it.coverArtId?.takeIf(String::isNotBlank) },
                tracks = albumTracks,
            )
        }
        .sortedBy { it.title.lowercase(Locale.ROOT) }
}

internal fun groupTracksByArtist(tracks: List<NavidromeTrack>): List<NavidromeArtistGroup> {
    if (tracks.isEmpty()) return emptyList()
    return tracks
        .groupBy { track ->
            track.artistId?.takeIf { it.isNotBlank() }
                ?: track.artist.ifBlank { "Unknown Artist" }.lowercase(Locale.ROOT)
        }
        .map { (key, artistTracks) ->
            val first = artistTracks.first()
            val distinctAlbums = artistTracks
                .map { it.albumId?.takeIf(String::isNotBlank) ?: it.album.lowercase(Locale.ROOT) }
                .filter { it.isNotBlank() }
                .distinct()
                .size
            NavidromeArtistGroup(
                key = key,
                name = first.artist.ifBlank { "Unknown Artist" },
                coverArtId = artistTracks.firstNotNullOfOrNull { it.coverArtId?.takeIf(String::isNotBlank) },
                albumCount = distinctAlbums.coerceAtLeast(1),
                tracks = artistTracks,
            )
        }
        .sortedBy { it.name.lowercase(Locale.ROOT) }
}

@Composable
internal fun statusOnlineColor(): Color {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return if (isDark) Color(0xFF30D158) else Color(0xFF28A745)
}

@Composable
internal fun statusOfflineColor(): Color {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return if (isDark) Color(0xFFFFD60A) else Color(0xFFD97706)
}

@Composable
internal fun statusPillLabel(
    configured: Boolean,
    enabled: Boolean,
    probe: ProbeSnapshot,
): Pair<Color, String> {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    return when {
        !configured -> muted to "Not configured"
        !enabled -> muted to "Paused"
        probe.state == ProbeState.ONLINE -> {
            val latency = probe.latencyMs?.let { " · $it ms" }.orEmpty()
            statusOnlineColor() to "Online$latency"
        }
        probe.state == ProbeState.OFFLINE -> statusOfflineColor() to "Offline · cached"
        else -> muted to "Checking…"
    }
}

@Composable
internal fun NetworkStatusPill(
    dotColor: Color,
    label: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val shape = CircleShape
    Row(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f))
            .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun PlayShuffleActions(
    enabled: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    playLabel: String = "Play",
    shuffleLabel: String = "Shuffle",
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(46.dp)
                .clip(shape)
                .background(
                    MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.35f),
                )
                .clickable(enabled = enabled, onClick = onPlay),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = BitChordIcons.Play,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = playLabel,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimary,
                maxLines = 1,
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .height(46.dp)
                .clip(shape)
                .background(
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 1f else 0.5f),
                )
                .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), shape)
                .clickable(enabled = enabled, onClick = onShuffle),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = BitChordIcons.Shuffle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onBackground.copy(alpha = if (enabled) 1f else 0.45f),
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = shuffleLabel,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = if (enabled) 1f else 0.45f),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun NavidromeTrackRow(
    track: NavidromeTrack,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
    modifier: Modifier = Modifier,
    trackNumber: Int? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val thumbShape = RoundedCornerShape(8.dp)
    val qualityTag = remember(track.suffix, track.bitRateKbps, track.sizeBytes) {
        formatTrackQualityTag(track)
    }
    val durationLabel = remember(track.durationSec) {
        formatNavidromeDuration(track.durationSec)
    }
    val artUrl = remember(track.coverArtId) {
        NavidromeIndex.coverArtUrl(track.coverArtId, ROW_ART_PX)
    }
    val byline = remember(track.artist, track.album) {
        listOf(track.artist, track.album)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
            .ifEmpty { "Unknown Artist" }
    }
    val rowTint = if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent
    val titleColor = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(rowTint)
            .clickable(onClick = onClick)
            .padding(start = PAGE_GUTTER, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (trackNumber != null) {
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .height(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (isCurrent) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = "Now playing",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                } else {
                    Text(
                        text = "$trackNumber",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
        } else {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(thumbShape)
                    .thumbnailBorder(thumbShape),
                contentAlignment = Alignment.Center,
            ) {
                CoverPlaceholder(Icons.Rounded.MusicNote, Modifier.fillMaxSize(), iconFraction = 0.44f)
                if (artUrl != null) {
                    AsyncImage(
                        model = artUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (isCurrent) {
                    SearchPlayingBars(Modifier.align(Alignment.Center))
                }
            }
            Spacer(Modifier.width(14.dp))
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = track.title.ifBlank { "Untitled" },
                style = MaterialTheme.typography.titleMedium,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = byline,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (qualityTag.isNotEmpty() || durationLabel.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 1.dp),
                ) {
                    if (qualityTag.isNotEmpty()) {
                        Text(
                            text = qualityTag,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.W600),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    if (durationLabel.isNotEmpty()) {
                        Text(
                            text = durationLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "More options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                DropdownMenuItem(
                    text = { Text("Play Next") },
                    leadingIcon = {
                        Icon(
                            imageVector = SfIcons.PlayNext,
                            contentDescription = null,
                            modifier = Modifier.size(19.dp),
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onPlayNext()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Add to Queue") },
                    leadingIcon = {
                        Icon(
                            imageVector = SfIcons.PlayLast,
                            contentDescription = null,
                            modifier = Modifier.size(19.dp),
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onAddToQueue()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Add to Navidrome Playlist") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onAddToPlaylist()
                    },
                )
                if (onRemoveFromPlaylist != null) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Remove from Playlist",
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = SfIcons.RemoveFromPlaylist,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(19.dp),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            onRemoveFromPlaylist()
                        },
                    )
                }
            }
        }
    }
}
