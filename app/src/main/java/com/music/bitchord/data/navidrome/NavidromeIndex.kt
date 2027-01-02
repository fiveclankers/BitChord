package com.music.bitchord.data.navidrome

import android.content.Context
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Local persistent index of the user's Navidrome library and playlists, backed
 * by `navidrome_index.json` in app files storage and a pre-computed
 * [NavidromeMatcher.Index] for sub-millisecond lookups during playback.
 */
object NavidromeIndex {

    private const val TAG = "Navidrome"
    private const val CACHE_FILE_NAME = "navidrome_index.json"
    private const val KEY_PREFIX = "navidrome:"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val syncGeneration = AtomicLong(0L)

    @Volatile
    private var cacheFile: File? = null

    @Volatile
    private var loadedServerKey: String? = null

    @Volatile
    private var trackMap: Map<String, NavidromeTrack> = emptyMap()

    @Volatile
    private var matcherIndex: NavidromeMatcher.Index = NavidromeMatcher.Index.EMPTY

    private val _tracks = MutableStateFlow<List<NavidromeTrack>>(emptyList())
    val tracks: StateFlow<List<NavidromeTrack>> = _tracks.asStateFlow()

    private val _playlists = MutableStateFlow<List<NavidromePlaylist>>(emptyList())
    val playlists: StateFlow<List<NavidromePlaylist>> = _playlists.asStateFlow()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val _lastSyncedMs = MutableStateFlow(0L)
    val lastSyncedMs: StateFlow<Long> = _lastSyncedMs.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Serializable
    private data class PersistedIndex(
        val tracks: List<NavidromeTrack> = emptyList(),
        val playlists: List<NavidromePlaylist> = emptyList(),
        val lastSyncedMs: Long = 0L,
        val serverKey: String = "",
    )

    @Synchronized
    fun init(context: Context) {
        val file = File(context.applicationContext.filesDir, CACHE_FILE_NAME)
        cacheFile = file
        scope.launch {
            loadCache(file)
        }
    }

    suspend fun syncNow(): Result<Unit> = withContext(Dispatchers.Default) { syncLibrary() }

    // UI refreshes and startup use the same worker for building the search index.
    private suspend fun syncLibrary(): Result<Unit> = syncMutex.withLock {
        if (!NavidromeConfig.isConfigured()) {
            val err = IllegalStateException("Navidrome is not configured")
            _lastError.value = err.message
            return@withLock Result.failure(err)
        }
        val url = NavidromeConfig.serverUrl.value
        val user = NavidromeConfig.username.value
        val pass = NavidromeConfig.currentPassword()
        val serverKey = serverKeyOf(url, user)
        if (loadedServerKey != null && loadedServerKey != serverKey) {
            clearCache()
        }

        val generation = syncGeneration.get()
        _syncing.value = true
        try {
            val tracksResult = NavidromeClient.fetchAllTracks(url, user, pass)
            val fetchedTracks = tracksResult.getOrElse { err ->
                _lastError.value = err.message ?: "Track sync failed"
                TrackLog.w(TAG, "sync tracks failed: ${_lastError.value}")
                return@withLock Result.failure(err)
            }
            val playlistsResult = NavidromeClient.fetchPlaylists(url, user, pass)
            val fetchedPlaylists = playlistsResult.getOrElse { err ->
                _lastError.value = err.message ?: "Playlist sync failed"
                TrackLog.w(TAG, "sync playlists failed: ${_lastError.value}")
                return@withLock Result.failure(err)
            }

            val lookup = buildLookup(fetchedTracks)
            // Recheck after indexing, which can take longer than the network request.
            if (generation != syncGeneration.get() ||
                serverKeyOf(NavidromeConfig.serverUrl.value, NavidromeConfig.username.value) != serverKey
            ) {
                return@withLock Result.failure(IllegalStateException("Navidrome server changed during sync"))
            }

            val syncedAt = System.currentTimeMillis()
            val mergedPlaylists = preserveKnownSongIds(fetchedPlaylists, _playlists.value)
            synchronized(this) {
                if (generation != syncGeneration.get()) {
                    return@withLock Result.failure(IllegalStateException("Library was cleared during sync"))
                }
                syncGeneration.incrementAndGet()
                applyLibrary(fetchedTracks, mergedPlaylists, syncedAt, lookup)
                loadedServerKey = serverKey
            }
            _lastError.value = null
            persistCache(fetchedTracks, mergedPlaylists, syncedAt, serverKey)
            Result.success(Unit)
        } finally {
            _syncing.value = false
        }
    }

    fun coverArtUrl(coverArtId: String?, size: Int = 512): String? {
        if (coverArtId.isNullOrBlank()) return null
        return NavidromeClient.coverArtUrl(
            url = NavidromeConfig.serverUrl.value,
            username = NavidromeConfig.username.value,
            password = NavidromeConfig.currentPassword(),
            coverArtId = coverArtId,
            size = size,
        ).ifBlank { null }
    }

    suspend fun getPlaylistTracks(playlistId: String): Result<List<NavidromeTrack>> {
        val result = NavidromeClient.fetchPlaylistTracks(playlistId)
        result.onSuccess { entries ->
            val ids = entries.map { it.id }
            val updated = _playlists.value.map { playlist ->
                if (playlist.id == playlistId) {
                    playlist.copy(
                        songIds = ids,
                        songCount = ids.size,
                        durationSec = entries.sumOf { it.durationSec },
                    )
                } else {
                    playlist
                }
            }
            if (updated != _playlists.value) {
                _playlists.value = updated
                persistCurrentCache()
            }
        }
        return result
    }

    suspend fun createPlaylist(
        name: String,
        songIds: List<String> = emptyList(),
    ): Result<NavidromePlaylist> {
        val result = NavidromeClient.createPlaylist(name, songIds)
        result.onSuccess { created ->
            val next = listOf(created) + _playlists.value.filterNot { it.id == created.id }
            _playlists.value = next
            persistCurrentCache()
        }
        return result
    }

    suspend fun renamePlaylist(playlistId: String, newName: String): Result<Unit> {
        val result = NavidromeClient.renamePlaylist(playlistId, newName)
        result.onSuccess {
            val trimmed = newName.trim()
            _playlists.value = _playlists.value.map { playlist ->
                if (playlist.id == playlistId) playlist.copy(name = trimmed) else playlist
            }
            persistCurrentCache()
        }
        return result
    }

    suspend fun deletePlaylist(playlistId: String): Result<Unit> {
        val result = NavidromeClient.deletePlaylist(playlistId)
        result.onSuccess {
            _playlists.value = _playlists.value.filterNot { it.id == playlistId }
            persistCurrentCache()
        }
        return result
    }

    suspend fun addTracksToPlaylist(playlistId: String, songIds: List<String>): Result<Unit> {
        val cleanIds = songIds.filter { it.isNotBlank() }
        val result = NavidromeClient.addTracksToPlaylist(playlistId, cleanIds)
        result.onSuccess {
            if (cleanIds.isNotEmpty()) {
                val addedDuration = cleanIds.sumOf { trackMap[it]?.durationSec ?: 0 }
                _playlists.value = _playlists.value.map { playlist ->
                    if (playlist.id == playlistId) {
                        val nextIds = if (playlist.songIds.isNotEmpty()) {
                            playlist.songIds + cleanIds
                        } else {
                            emptyList()
                        }
                        playlist.copy(
                            songIds = nextIds,
                            songCount = playlist.songCount + cleanIds.size,
                            durationSec = playlist.durationSec + addedDuration,
                        )
                    } else {
                        playlist
                    }
                }
                persistCurrentCache()
            }
        }
        return result
    }

    suspend fun removeTrackFromPlaylist(playlistId: String, songIndexToRemove: Int): Result<Unit> {
        val result = NavidromeClient.removeTrackFromPlaylist(playlistId, songIndexToRemove)
        result.onSuccess {
            _playlists.value = _playlists.value.map { playlist ->
                if (playlist.id == playlistId) {
                    val removedId = playlist.songIds.getOrNull(songIndexToRemove)
                    val nextIds = if (songIndexToRemove in playlist.songIds.indices) {
                        playlist.songIds.toMutableList().apply { removeAt(songIndexToRemove) }
                    } else {
                        playlist.songIds
                    }
                    val removedDuration = removedId?.let { trackMap[it]?.durationSec } ?: 0
                    playlist.copy(
                        songIds = nextIds,
                        songCount = (playlist.songCount - 1).coerceAtLeast(0),
                        durationSec = (playlist.durationSec - removedDuration).coerceAtLeast(0),
                    )
                } else {
                    playlist
                }
            }
            persistCurrentCache()
        }
        return result
    }

    fun trackById(songId: String): NavidromeTrack? = trackMap[songId]

    fun match(
        title: String,
        artist: String,
        durationSec: Int?,
        isrc: String? = null,
        allowVideoDrift: Boolean = false,
    ): NavidromeMatch? = matcherIndex.findMatch(title, artist, durationSec, isrc, allowVideoDrift)

    @Synchronized
    fun clearCache() {
        syncGeneration.incrementAndGet()
        loadedServerKey = null
        applyLibrary(emptyList(), emptyList(), 0L, Lookup(emptyMap(), NavidromeMatcher.Index.EMPTY))
        _lastError.value = null
        val file = cacheFile
        if (file != null) {
            scope.launch { runCatching { file.delete() } }
        }
    }

    fun trackKey(songId: String): String = "$KEY_PREFIX$songId"

    fun songIdFromKey(key: String): String? =
        key.removePrefix(KEY_PREFIX).takeIf { isNavidromeKey(key) && it.isNotBlank() }

    fun isNavidromeKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    private data class Lookup(
        val byId: Map<String, NavidromeTrack>,
        val matcher: NavidromeMatcher.Index,
    )

    private fun buildLookup(tracks: List<NavidromeTrack>): Lookup =
        Lookup(tracks.associateBy { it.id }, NavidromeMatcher.Index(tracks))

    private fun applyLibrary(
        tracks: List<NavidromeTrack>,
        playlists: List<NavidromePlaylist>,
        syncedMs: Long,
        lookup: Lookup,
    ) {
        trackMap = lookup.byId
        matcherIndex = lookup.matcher
        _tracks.value = tracks
        _playlists.value = playlists
        _lastSyncedMs.value = syncedMs
    }

    private fun preserveKnownSongIds(
        fresh: List<NavidromePlaylist>,
        previous: List<NavidromePlaylist>,
    ): List<NavidromePlaylist> {
        if (previous.isEmpty()) return fresh
        val previousById = previous.associateBy { it.id }
        return fresh.map { playlist ->
            if (playlist.songIds.isNotEmpty()) {
                playlist
            } else {
                val old = previousById[playlist.id]
                if (old != null && old.songIds.size == playlist.songCount) {
                    playlist.copy(songIds = old.songIds)
                } else {
                    playlist
                }
            }
        }
    }

    private suspend fun loadCache(file: File) {
        if (!file.exists()) return
        val generationBefore = syncGeneration.get()
        val persisted = runCatching {
            val raw = file.readText(Charsets.UTF_8)
            json.decodeFromString(PersistedIndex.serializer(), raw)
        }.getOrNull() ?: return
        // Do not apply cache if a live sync completed while reading disk.
        if (syncGeneration.get() != generationBefore) return
        val currentUrl = NavidromeConfig.serverUrl.value
        val currentUser = NavidromeConfig.username.value
        if (currentUrl.isBlank() || currentUser.isBlank()) return
        val currentKey = serverKeyOf(currentUrl, currentUser)
        if (persisted.serverKey.isNotEmpty() && persisted.serverKey != currentKey) return
        val lookup = buildLookup(persisted.tracks)
        synchronized(this) {
            if (syncGeneration.get() != generationBefore) return
            applyLibrary(persisted.tracks, persisted.playlists, persisted.lastSyncedMs, lookup)
            loadedServerKey = persisted.serverKey.ifEmpty { currentKey }
        }
        TrackLog.d(TAG, "loaded cached index (${persisted.tracks.size} tracks, ${persisted.playlists.size} playlists)")
    }

    private fun persistCurrentCache() {
        val currentUrl = NavidromeConfig.serverUrl.value
        val currentUser = NavidromeConfig.username.value
        if (currentUrl.isBlank() || currentUser.isBlank()) return
        val tracksSnapshot = _tracks.value
        val playlistsSnapshot = _playlists.value
        val syncedMsSnapshot = _lastSyncedMs.value
        val key = serverKeyOf(currentUrl, currentUser)
        scope.launch {
            persistCache(tracksSnapshot, playlistsSnapshot, syncedMsSnapshot, key)
        }
    }

    private suspend fun persistCache(
        tracks: List<NavidromeTrack>,
        playlists: List<NavidromePlaylist>,
        syncedMs: Long,
        serverKey: String,
    ) = withContext(Dispatchers.IO) {
        val target = cacheFile ?: return@withContext
        runCatching {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val payload = json.encodeToString(
                PersistedIndex.serializer(),
                PersistedIndex(
                    tracks = tracks,
                    playlists = playlists,
                    lastSyncedMs = syncedMs,
                    serverKey = serverKey,
                ),
            )
            val tmp = File(parent, "$CACHE_FILE_NAME.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            TrackLog.w(TAG, "failed to save index cache: ${err.message}")
        }
    }

    private fun serverKeyOf(url: String, username: String): String =
        "${NavidromeConfig.normalizeUrl(url)}|${username.trim()}"
}

object NavidromeTelemetry {
    private val _current = MutableStateFlow<NavidromeRouteTelemetry?>(null)
    val current: StateFlow<NavidromeRouteTelemetry?> = _current.asStateFlow()

    fun publish(t: NavidromeRouteTelemetry?) {
        _current.value = t
    }

    fun clear() {
        _current.value = null
    }
}
