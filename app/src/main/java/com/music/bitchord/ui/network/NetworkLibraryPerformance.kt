package com.music.bitchord.ui.network

import androidx.compose.runtime.Immutable
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.navidrome.NavidromeConfig
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromePlaylist
import com.music.bitchord.data.navidrome.NavidromeTrack
import java.util.Locale

@Immutable
internal data class IndexedNetworkTrack(
    val track: NavidromeTrack,
    val stableKey: String,
    val titleDisplay: String,
    val artistDisplay: String,
    val byline: String,
    val durationLabel: String,
    val qualityTag: String,
    val searchText: String,
)

@Immutable
internal data class IndexedNetworkAlbum(
    val group: NavidromeAlbumGroup,
    val stableKey: String,
    val subtitle: String,
    val searchText: String,
)

@Immutable
internal data class IndexedNetworkArtist(
    val group: NavidromeArtistGroup,
    val stableKey: String,
    val subtitle: String,
    val searchText: String,
)

@Immutable
internal data class IndexedNetworkPlaylist(
    val playlist: NavidromePlaylist,
    val stableKey: String,
    val summary: String,
    val searchText: String,
)

/**
 * Pre-indexed immutable projection of the Navidrome library built off the main
 * thread whenever [NavidromeIndex.tracks] or [NavidromeIndex.playlists] change.
 *
 * Pre-computing album/artist groupings, deduplicated LazyColumn keys, display
 * labels, and lowercased search blobs eliminates per-keystroke and per-scroll
 * allocations on libraries with thousands of tracks.
 */
@Immutable
internal data class NetworkLibrarySnapshot(
    val sourceTracksRef: List<NavidromeTrack>,
    val sourcePlaylistsRef: List<NavidromePlaylist>,
    val tracks: List<IndexedNetworkTrack>,
    val albums: List<IndexedNetworkAlbum>,
    val artists: List<IndexedNetworkArtist>,
    val playlists: List<IndexedNetworkPlaylist>,
    val albumsByKey: Map<String, NavidromeAlbumGroup>,
    val artistsByKey: Map<String, NavidromeArtistGroup>,
    val playlistsById: Map<String, NavidromePlaylist>,
    val isReady: Boolean,
) {
    companion object {
        val Empty = NetworkLibrarySnapshot(
            sourceTracksRef = emptyList(),
            sourcePlaylistsRef = emptyList(),
            tracks = emptyList(),
            albums = emptyList(),
            artists = emptyList(),
            playlists = emptyList(),
            albumsByKey = emptyMap(),
            artistsByKey = emptyMap(),
            playlistsById = emptyMap(),
            isReady = false,
        )
    }
}

/**
 * Bounded LRU cache for signed OpenSubsonic cover-art URLs.
 *
 * `NavidromeClient.coverArtUrl` computes SHA-256, MD5, URI validation, and
 * OkHttp URL serialization on every invocation. Caching the resulting URL per
 * `(coverArtId, sizePx)` while credentials stay unchanged removes crypto and
 * URL-builder overhead from scroll frames and lazy queue conversion.
 */
internal object NetworkCoverArtCache {

    private const val MAX_ENTRIES = 2048

    private data class Key(val coverArtId: String, val sizePx: Int)

    private val lock = Any()
    private var revision = -1L
    private val cache = object : LinkedHashMap<Key, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>?): Boolean =
            size > MAX_ENTRIES
    }

    fun urlFor(coverArtId: String?, sizePx: Int): String? {
        if (coverArtId.isNullOrBlank()) return null
        val current = NavidromeConfig.credentialRevision.value
        val key = Key(coverArtId, sizePx)
        synchronized(lock) {
            if (revision != current) {
                cache.clear()
                revision = current
            }
            val hit = cache[key]
            if (hit != null) {
                return hit.ifEmpty { null }
            }
        }
        val computed = NavidromeIndex.coverArtUrl(coverArtId, sizePx).orEmpty()
        synchronized(lock) {
            if (revision == current && NavidromeConfig.credentialRevision.value == current) {
                cache[key] = computed
            }
        }
        return computed.ifEmpty { null }
    }
}

internal fun IndexedNetworkTrack.toSong(): Song = track.toBitChordSong(durationLabel)

/**
 * Builds [NetworkLibrarySnapshot] in a single background pass. Safe to call on
 * `Dispatchers.Default`.
 */
internal fun buildNetworkLibrarySnapshot(
    tracks: List<NavidromeTrack>,
    playlists: List<NavidromePlaylist>,
): NetworkLibrarySnapshot {
    val trackKeyCounts = HashMap<String, Int>(tracks.size)
    val indexedTracks = ArrayList<IndexedNetworkTrack>(tracks.size)
    for (track in tracks) {
        val baseKey = "trk:${track.id}"
        val count = (trackKeyCounts[baseKey] ?: 0) + 1
        trackKeyCounts[baseKey] = count
        val stableKey = if (count == 1) baseKey else "$baseKey#$count"
        val titleDisplay = track.title.ifBlank { "Untitled" }
        val artistDisplay = track.artist.ifBlank { "Unknown Artist" }
        val byline = formatTrackBylineFast(track.artist, track.album)
        val durationLabel = formatDurationFast(track.durationSec)
        val qualityTag = formatTrackQualityTag(track)
        val searchText = buildSearchBlob(track.title, track.artist, track.album)
        indexedTracks.add(
            IndexedNetworkTrack(
                track = track,
                stableKey = stableKey,
                titleDisplay = titleDisplay,
                artistDisplay = artistDisplay,
                byline = byline,
                durationLabel = durationLabel,
                qualityTag = qualityTag,
                searchText = searchText,
            ),
        )
    }

    val albumGroups = groupTracksByAlbum(tracks)
    val albumsByKey = HashMap<String, NavidromeAlbumGroup>(albumGroups.size)
    val albumKeyCounts = HashMap<String, Int>(albumGroups.size)
    val indexedAlbums = ArrayList<IndexedNetworkAlbum>(albumGroups.size)
    for (album in albumGroups) {
        if (album.key !in albumsByKey) albumsByKey[album.key] = album
        val baseKey = "alb:${album.key}"
        val count = (albumKeyCounts[baseKey] ?: 0) + 1
        albumKeyCounts[baseKey] = count
        val stableKey = if (count == 1) baseKey else "$baseKey#$count"
        indexedAlbums.add(
            IndexedNetworkAlbum(
                group = album,
                stableKey = stableKey,
                subtitle = "${album.artist} · ${formatSongCount(album.tracks.size)}",
                searchText = buildSearchBlob(album.title, album.artist),
            ),
        )
    }

    val artistGroups = groupTracksByArtist(tracks)
    val artistsByKey = HashMap<String, NavidromeArtistGroup>(artistGroups.size)
    val artistKeyCounts = HashMap<String, Int>(artistGroups.size)
    val indexedArtists = ArrayList<IndexedNetworkArtist>(artistGroups.size)
    for (artist in artistGroups) {
        if (artist.key !in artistsByKey) artistsByKey[artist.key] = artist
        val baseKey = "art:${artist.key}"
        val count = (artistKeyCounts[baseKey] ?: 0) + 1
        artistKeyCounts[baseKey] = count
        val stableKey = if (count == 1) baseKey else "$baseKey#$count"
        indexedArtists.add(
            IndexedNetworkArtist(
                group = artist,
                stableKey = stableKey,
                subtitle = "${formatAlbumCount(artist.albumCount)} · ${formatSongCount(artist.tracks.size)}",
                searchText = artist.name.lowercase(Locale.ROOT),
            ),
        )
    }

    val playlistsById = HashMap<String, NavidromePlaylist>(playlists.size)
    val playlistKeyCounts = HashMap<String, Int>(playlists.size)
    val indexedPlaylists = ArrayList<IndexedNetworkPlaylist>(playlists.size)
    for (playlist in playlists) {
        if (playlist.id !in playlistsById) playlistsById[playlist.id] = playlist
        val baseKey = "pl:${playlist.id}"
        val count = (playlistKeyCounts[baseKey] ?: 0) + 1
        playlistKeyCounts[baseKey] = count
        val stableKey = if (count == 1) baseKey else "$baseKey#$count"
        indexedPlaylists.add(
            IndexedNetworkPlaylist(
                playlist = playlist,
                stableKey = stableKey,
                summary = formatPlaylistSummary(playlist),
                searchText = playlist.name.lowercase(Locale.ROOT),
            ),
        )
    }

    return NetworkLibrarySnapshot(
        sourceTracksRef = tracks,
        sourcePlaylistsRef = playlists,
        tracks = indexedTracks,
        albums = indexedAlbums,
        artists = indexedArtists,
        playlists = indexedPlaylists,
        albumsByKey = albumsByKey,
        artistsByKey = artistsByKey,
        playlistsById = playlistsById,
        isReady = true,
    )
}

/**
 * Splits a search query into lowercased non-empty whitespace tokens once.
 */
internal fun tokenizeSearchQuery(query: String): List<String> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return emptyList()
    val lower = trimmed.lowercase(Locale.ROOT)
    val tokens = ArrayList<String>(3)
    var start = 0
    val len = lower.length
    while (start < len) {
        while (start < len && lower[start].isWhitespace()) start++
        if (start >= len) break
        var end = start + 1
        while (end < len && !lower[end].isWhitespace()) end++
        tokens.add(lower.substring(start, end))
        start = end
    }
    return tokens
}

internal fun matchesSearchTokens(searchText: String, tokens: List<String>): Boolean {
    for (i in tokens.indices) {
        if (!searchText.contains(tokens[i])) return false
    }
    return true
}

internal fun filterIndexedTracks(rows: List<IndexedNetworkTrack>, query: String) =
    filterNetworkRows(rows, query) { it.searchText }

internal fun filterIndexedArtists(rows: List<IndexedNetworkArtist>, query: String) =
    filterNetworkRows(rows, query) { it.searchText }

internal fun filterIndexedAlbums(rows: List<IndexedNetworkAlbum>, query: String) =
    filterNetworkRows(rows, query) { it.searchText }

internal fun filterIndexedPlaylists(rows: List<IndexedNetworkPlaylist>, query: String) =
    filterNetworkRows(rows, query) { it.searchText }

private inline fun <T> filterNetworkRows(rows: List<T>, query: String, text: (T) -> String): List<T> {
    val tokens = tokenizeSearchQuery(query)
    if (tokens.isEmpty()) return rows
    return rows.filter { matchesSearchTokens(text(it), tokens) }
}

internal fun formatDurationFast(durationSec: Int): String {
    if (durationSec <= 0) return ""
    val hours = durationSec / 3600
    val minutes = (durationSec % 3600) / 60
    val seconds = durationSec % 60
    val sb = StringBuilder(8)
    if (hours > 0) {
        sb.append(hours).append(':')
        if (minutes < 10) sb.append('0')
        sb.append(minutes).append(':')
    } else {
        sb.append(minutes).append(':')
    }
    if (seconds < 10) sb.append('0')
    sb.append(seconds)
    return sb.toString()
}

internal fun formatTrackBylineFast(artist: String, album: String): String {
    val a = artist.trim()
    val b = album.trim()
    return when {
        a.isNotEmpty() && b.isNotEmpty() -> "$a · $b"
        a.isNotEmpty() -> a
        b.isNotEmpty() -> b
        else -> "Unknown Artist"
    }
}

private fun buildSearchBlob(first: String, second: String, third: String = ""): String {
    val capacity = first.length + second.length + third.length + 2
    val sb = StringBuilder(capacity)
    if (first.isNotEmpty()) sb.append(first)
    if (second.isNotEmpty()) {
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(second)
    }
    if (third.isNotEmpty()) {
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(third)
    }
    return sb.toString().lowercase(Locale.ROOT)
}
