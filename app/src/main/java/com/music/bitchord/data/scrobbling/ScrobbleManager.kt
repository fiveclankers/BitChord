package com.music.bitchord.data.scrobbling

import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.roundToLong

class ScrobbleManager(
    private val scope: CoroutineScope,
    var minSongDuration: Int = 30,
    var scrobbleDelayPercent: Float = 0.5f,
    var scrobbleDelaySeconds: Int = 180,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val submitScrobble: suspend (
        artist: String,
        track: String,
        album: String?,
        durationSeconds: Int,
        timestampSeconds: Long,
    ) -> Unit = { artist, track, album, durationSeconds, timestampSeconds ->
        ScrobbleRetry.submitLastFm(
            artist = artist,
            track = track,
            album = album,
            durationSeconds = durationSeconds,
            timestampSeconds = timestampSeconds,
        )
    },
    private val sendNowPlaying: suspend (
        artist: String,
        track: String,
        album: String?,
        durationSeconds: Int?,
    ) -> Unit = { artist, track, album, durationSeconds ->
        LastFM
            .updateNowPlaying(
                artist = artist,
                track = track,
                album = album,
                duration = durationSeconds,
            ).onSuccess {
                Log.d(TAG, "Updated now playing: $track")
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                Log.e(TAG, "Failed to update now playing: $track", throwable)
            }
    },
) {
    private var scrobbleJob: Job? = null
    private var scrobbleRemainingMillis: Long = 0L
    private var scrobbleTimerStartedAt: Long = 0L
    private var songStartedAt: Long = 0L
    private var songStarted = false
    private var scrobbled = false
    private var currentSongId: String? = null
    private var currentDurationSeconds: Int = 0
    var useNowPlaying = true
    var usePrimaryArtistOnly = false
    var suppressSubmissions = false

    fun destroy() {
        scrobbleJob?.cancel()
        scrobbleJob = null
        scrobbleRemainingMillis = 0L
        scrobbleTimerStartedAt = 0L
        songStartedAt = 0L
        songStarted = false
        scrobbled = false
        currentSongId = null
        currentDurationSeconds = 0
    }

    fun onSongStart(
        song: Song?,
        durationMs: Long? = null,
    ) {
        if (song == null || suppressSubmissions) return
        songStartedAt = clockMs() / 1000L
        songStarted = true
        scrobbled = false
        currentSongId = song.videoId
        currentDurationSeconds = resolveDurationSeconds(song, durationMs)
        startScrobbleTimer(song, durationMs)
        if (useNowPlaying) {
            updateNowPlaying(song, currentDurationSeconds.takeIf { it > 0 })
        }
    }

    fun onSongResume(song: Song, durationMs: Long? = null) {
        if (suppressSubmissions || scrobbled) return
        val resolved = resolveDurationSeconds(song, durationMs)
        if (resolved > 0 && currentDurationSeconds <= 0) {
            currentDurationSeconds = resolved
            startScrobbleTimer(song, durationMs)
            return
        }
        resumeScrobbleTimer(song, durationMs)
    }

    fun onSongPause() {
        pauseScrobbleTimer()
    }

    fun onSongStop() {
        stopScrobbleTimer()
        songStarted = false
        scrobbled = false
        currentSongId = null
        currentDurationSeconds = 0
    }

    private fun startScrobbleTimer(
        song: Song,
        durationMs: Long? = null,
    ) {
        scrobbleJob?.cancel()
        scrobbleJob = null
        scrobbleTimerStartedAt = 0L
        val resolvedDurationSeconds = resolveDurationSeconds(song, durationMs)
        currentDurationSeconds = resolvedDurationSeconds

        if (resolvedDurationSeconds <= 0 || resolvedDurationSeconds < minSongDuration) {
            scrobbleRemainingMillis = 0L
            return
        }

        val thresholdMs = (resolvedDurationSeconds * 1000L * scrobbleDelayPercent).roundToLong()
        scrobbleRemainingMillis = min(thresholdMs, scrobbleDelaySeconds * 1000L)

        if (scrobbleRemainingMillis <= 0L) {
            scrobbleSong(song, resolvedDurationSeconds)
            return
        }
        scrobbleTimerStartedAt = clockMs()
        scrobbleJob =
            scope.launch {
                delay(scrobbleRemainingMillis)
                scrobbleRemainingMillis = 0L
                scrobbleTimerStartedAt = 0L
                scrobbleSong(song, resolvedDurationSeconds)
                scrobbleJob = null
            }
    }

    private fun pauseScrobbleTimer() {
        scrobbleJob?.cancel()
        scrobbleJob = null
        if (scrobbleTimerStartedAt != 0L) {
            val elapsed = (clockMs() - scrobbleTimerStartedAt).coerceAtLeast(0L)
            scrobbleRemainingMillis = (scrobbleRemainingMillis - elapsed).coerceAtLeast(0L)
            scrobbleTimerStartedAt = 0L
        }
    }

    private fun resumeScrobbleTimer(song: Song, durationMs: Long? = null) {
        if (scrobbled || scrobbleRemainingMillis <= 0L) return
        // Already running: keep counting down instead of resetting the clock.
        if (scrobbleTimerStartedAt != 0L && scrobbleJob?.isActive == true) return
        scrobbleJob?.cancel()
        val durationSeconds = resolveDurationSeconds(song, durationMs).takeIf { it > 0 } ?: currentDurationSeconds
        scrobbleTimerStartedAt = clockMs()
        scrobbleJob =
            scope.launch {
                delay(scrobbleRemainingMillis)
                scrobbleRemainingMillis = 0L
                scrobbleTimerStartedAt = 0L
                scrobbleSong(song, durationSeconds)
                scrobbleJob = null
            }
    }

    private fun stopScrobbleTimer() {
        scrobbleJob?.cancel()
        scrobbleJob = null
        scrobbleRemainingMillis = 0L
        scrobbleTimerStartedAt = 0L
    }

    private fun scrobbleSong(song: Song, durationSeconds: Int) {
        if (scrobbled || suppressSubmissions) return
        scrobbled = true
        val scrobbleArtist = song.artist.forScrobble()
        val startedAt = songStartedAt
        scope.launch {
            runCatching {
                submitScrobble(
                    scrobbleArtist,
                    song.title,
                    song.albumName,
                    durationSeconds,
                    startedAt,
                )
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                Log.e(TAG, "Failed to queue scrobble: ${song.title}", throwable)
            }
        }
    }

    private fun updateNowPlaying(song: Song, durationSeconds: Int?) {
        if (suppressSubmissions) return
        val scrobbleArtist = song.artist.forScrobble()
        scope.launch {
            runCatching {
                sendNowPlaying(
                    scrobbleArtist,
                    song.title,
                    song.albumName,
                    durationSeconds ?: song.durationText?.let { parseDurationSeconds(it) }?.takeIf { it > 0 },
                )
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                Log.e(TAG, "Failed to update now playing: ${song.title}", throwable)
            }
        }
    }

    fun onPlayerStateChanged(
        isPlaying: Boolean,
        song: Song?,
        durationMs: Long? = null,
    ) {
        if (suppressSubmissions) {
            onSongStop()
            return
        }
        if (song == null) return
        if (isPlaying) {
            if (!songStarted || currentSongId != song.videoId) {
                onSongStart(song, durationMs)
            } else {
                onSongResume(song, durationMs)
            }
        } else {
            onSongPause()
        }
    }

    private fun resolveDurationSeconds(song: Song, durationMs: Long?): Int {
        val fromPlayer = durationMs?.takeIf { it > 0L }?.div(1000L)?.toInt()
        if (fromPlayer != null && fromPlayer > 0) return fromPlayer
        return song.durationText?.let { parseDurationSeconds(it) } ?: 0
    }

    /**
     * Parse "M:SS" or "MM:SS" or "H:MM:SS" duration text to total seconds.
     */
    private fun parseDurationSeconds(text: String): Int {
        val parts = text.trim().split(":")
        return when (parts.size) {
            2 -> {
                val minutes = parts[0].toIntOrNull() ?: return 0
                val seconds = parts[1].toIntOrNull() ?: return 0
                minutes * 60 + seconds
            }
            3 -> {
                val hours = parts[0].toIntOrNull() ?: return 0
                val minutes = parts[1].toIntOrNull() ?: return 0
                val seconds = parts[2].toIntOrNull() ?: return 0
                hours * 3600 + minutes * 60 + seconds
            }
            else -> 0
        }
    }

    private fun String.forScrobble(): String = if (usePrimaryArtistOnly) primaryArtist() else this

    companion object {
        private const val TAG = "ScrobbleManager"
    }
}
