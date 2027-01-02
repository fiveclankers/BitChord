package com.music.bitchord.data.scrobbling

import com.music.bitchord.data.model.Song
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Snapshot of user-configured scrobbling and Navidrome settings evaluated at
 * each playback transition or threshold tick.
 */
data class ScrobbleConfig(
    val scrobblingAvailable: Boolean = true,
    val lastFmEnabled: Boolean = false,
    val lastFmNowPlaying: Boolean = false,
    val lastFmMinDurationSec: Int = 30,
    val lastFmDelayPercent: Float = 0.5f,
    val lastFmDelaySeconds: Int = 180,
    val listenBrainzEnabled: Boolean = false,
    val resonanceEnabled: Boolean = false,
    val resonanceThresholdPercent: Int = 45,
    val navidromeEnabled: Boolean = false,
    val navidromeOnline: Boolean = false,
    /** Backward-compatible mute-all flag (defers both Last.fm and ListenBrainz). */
    val navidromeServerScrobblesExternally: Boolean = false,
    val navidromeServerForwardsLastFm: Boolean = false,
    val navidromeServerForwardsListenBrainz: Boolean = false,
)

/**
 * Privacy-safe cross-device scrobble handoff snapshot.
 *
 * Carries only actual listened time, original listen start timestamp, and
 * canonical credited service slugs (`"lastfm"`, `"listenbrainz"`, `"resonance"`,
 * `"navidrome"`, etc.) — never account identifiers, usernames, keys, or tokens.
 */
data class ScrobbleHandoffState(
    val listenedMs: Long,
    val startedAtMs: Long,
    val credited: List<String>,
)

/**
 * One earned submission for a single play instance.
 *
 * [startedWallMs] is the wall-clock start of the play and acts as the
 * idempotency timestamp across Last.fm, ListenBrainz, Resonance and Navidrome.
 */
data class ScrobbleSubmission(
    val playId: Long,
    val song: Song,
    val startedWallMs: Long,
    val endedWallMs: Long,
    val durationMs: Long?,
    val navidromeSongId: String? = null,
    val deferredLastFmToNavidrome: Boolean = false,
    val deferredListenBrainzToNavidrome: Boolean = false,
) {
    val deferredExternalToNavidrome: Boolean
        get() = deferredLastFmToNavidrome || deferredListenBrainzToNavidrome
}

/**
 * Side effects to execute after a playback state transition or threshold tick.
 *
 * Returning actions as plain data keeps all ownership, timing, seek, repeat
 * and Navidrome-deduplication rules deterministic and unit-testable without
 * Android or ExoPlayer dependencies.
 */
data class ScrobbleActions(
    val nowPlayingSong: Song? = null,
    val nowPlayingPositionMs: Long = 0L,
    val nowPlayingDurationMs: Long? = null,
    val nowPlayingLastFm: Boolean = false,
    val nowPlayingListenBrainz: Boolean = false,
    val nowPlayingResonance: Boolean = false,
    val nowPlayingNavidromeSongId: String? = null,
    val submitLastFm: ScrobbleSubmission? = null,
    val submitListenBrainz: ScrobbleSubmission? = null,
    val submitResonance: ScrobbleSubmission? = null,
    val submitNavidrome: ScrobbleSubmission? = null,
    val nextCheckDelayMs: Long? = null,
) {
    val hasAnyWork: Boolean
        get() = nowPlayingLastFm ||
            nowPlayingListenBrainz ||
            nowPlayingResonance ||
            nowPlayingNavidromeSongId != null ||
            submitLastFm != null ||
            submitListenBrainz != null ||
            submitResonance != null ||
            submitNavidrome != null ||
            nextCheckDelayMs != null
}

/**
 * Single source of truth for local playback scrobble ownership, elapsed listen
 * time, seek immunity, legitimate repeat listens, and Navidrome server vs
 * direct scrobble deduplication.
 *
 * ## Key invariants
 * 1. **Actual playback owner only**: when [remoteActive] is true (desktop
 *    mirror via BitChord Connect, Cast, or Watch speaker), all local scrobble
 *    tracking is cleared and suppressed so the mirroring phone never submits
 *    now-playing or finished listens.
 * 2. **Actual listened time, never playhead position**: seeks (forward or
 *    backward) and mid-track Connect handoffs never credit unplayed time.
 *    A track transferred at 70% only accumulates the remaining 30% on the
 *    receiver, preventing double scrobbles without protocol changes for
 *    standard (< 8 min) tracks.
 * 3. **At-most-once per play instance**: each play gets a monotonic [playId]
 *    and per-target submitted flags. Pauses, resumes, duplicate `isPlaying`
 *    callbacks, seeks, natural track end, and `onDestroy` cannot submit the
 *    same play twice.
 * 4. **Legitimate repeats still scrobble**: Repeat-One, duplicate queue rows,
 *    manual re-selection, and replaying after `STATE_ENDED` all start a new
 *    [playId] with fresh flags.
 * 5. **No silent loss with Navidrome**: when [ScrobbleConfig.navidromeServerScrobblesExternally]
 *    is enabled and a track is confirmed streaming from Navidrome, direct
 *    Last.fm and ListenBrainz submissions defer to Navidrome's `scrobble.view`.
 *    YouTube fallbacks (offline server) scrobble directly as normal, and if a
 *    Navidrome `scrobble.view` call fails mid-song, [onNavidromeSubmitResult]
 *    immediately emits direct fallback submissions.
 */
class PlaybackScrobbleTracker(
    private val elapsedClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    private data class PendingHandoff(
        val matchIds: Set<String>,
        val handoff: ScrobbleHandoffState,
        val stagedElapsedMs: Long,
    )

    private data class ActivePlay(
        val playId: Long,
        var song: Song,
        var durationMs: Long,
        var navidromeSongId: String?,
        var startedWallMs: Long = 0L,
        var accumulatedPlayedMs: Long = 0L,
        var playingSinceElapsedMs: Long? = null,
        var lastFmSubmitted: Boolean = false,
        var listenBrainzSubmitted: Boolean = false,
        var resonanceSubmitted: Boolean = false,
        var navidromeAttempted: Boolean = false,
        var navidromeConfirmed: Boolean = false,
        var lastFmDeferredToNavidrome: Boolean = false,
        var listenBrainzDeferredToNavidrome: Boolean = false,
        var navidromeNowPlayingSentFor: String? = null,
        val extraCreditedSlugs: MutableSet<String> = linkedSetOf(),
    ) {
        val isRunning: Boolean get() = playingSinceElapsedMs != null

        fun startStretch(nowElapsedMs: Long) {
            if (playingSinceElapsedMs == null) {
                playingSinceElapsedMs = nowElapsedMs
            }
        }

        fun pauseStretch(nowElapsedMs: Long) {
            val since = playingSinceElapsedMs ?: return
            accumulatedPlayedMs += (nowElapsedMs - since).coerceAtLeast(0L)
            playingSinceElapsedMs = null
        }

        fun listenedMs(nowElapsedMs: Long): Long {
            val live = playingSinceElapsedMs?.let { (nowElapsedMs - it).coerceAtLeast(0L) } ?: 0L
            return accumulatedPlayedMs + live
        }
    }

    private var nextPlayId: Long = 0L
    private var activePlay: ActivePlay? = null
    private var pendingHandoff: PendingHandoff? = null
    private var remoteActive: Boolean = false

    val currentPlayId: Long? get() = activePlay?.playId

    fun activeListenedMs(): Long = activePlay?.listenedMs(elapsedClockMs()) ?: 0L

    /**
     * Stages a one-shot cross-device scrobble handoff for the matching transferred
     * or taken-back track. Passing `null`, empty [matchIds], or an empty handoff
     * clears any previously staged handoff.
     */
    fun stageHandoff(matchIds: Set<String>, handoff: ScrobbleHandoffState?) {
        val cleanedIds = matchIds.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        val sanitizedCredited = handoff?.credited?.mapNotNull(::sanitizeServiceSlug).orEmpty()
        if (handoff == null || cleanedIds.isEmpty() || (handoff.listenedMs <= 0L && sanitizedCredited.isEmpty())) {
            pendingHandoff = null
            return
        }
        pendingHandoff = PendingHandoff(
            matchIds = cleanedIds,
            handoff = handoff.copy(
                listenedMs = handoff.listenedMs.coerceAtLeast(0L),
                credited = sanitizedCredited,
            ),
            stagedElapsedMs = elapsedClockMs(),
        )
    }

    fun clearPendingHandoff() {
        pendingHandoff = null
    }

    /**
     * Exports a privacy-safe scrobble handoff snapshot for the active local play.
     *
     * Returns `null` when a remote device owns playback, when nothing is active,
     * when [expectedMediaId] does not match the active play (including aliases),
     * or when neither listened time nor any credited service exists yet.
     */
    fun exportHandoff(
        expectedMediaId: String? = null,
        aliasIds: Set<String> = emptySet(),
    ): ScrobbleHandoffState? {
        if (remoteActive) return null
        val current = activePlay ?: return null
        if (expectedMediaId != null) {
            val activeIds = buildSet {
                add(current.song.videoId)
                current.navidromeSongId?.takeIf { it.isNotBlank() }?.let { add("navidrome:$it") }
            }
            // The caller supplies aliases of the requested item, including the requested
            // id itself. Adding those ids to activeIds would match every queue transition.
            if (expectedMediaId !in activeIds && aliasIds.none { it in activeIds }) return null
        }
        val listenedMs = current.listenedMs(elapsedClockMs()).coerceAtLeast(0L)
        val credited = linkedSetOf<String>()
        // The outgoing device owns an in-flight server submission, including any
        // direct retry if it fails. Its peer must not submit those services again.
        if (current.lastFmSubmitted || current.lastFmDeferredToNavidrome) credited += SERVICE_LASTFM
        if (current.listenBrainzSubmitted || current.listenBrainzDeferredToNavidrome) credited += SERVICE_LISTENBRAINZ
        if (current.resonanceSubmitted) credited += SERVICE_RESONANCE
        if (current.navidromeConfirmed || current.navidromeAttempted) credited += SERVICE_NAVIDROME
        current.extraCreditedSlugs.mapNotNullTo(credited, ::sanitizeServiceSlug)
        if (listenedMs <= 0L && credited.isEmpty()) return null
        return ScrobbleHandoffState(
            listenedMs = listenedMs,
            startedAtMs = current.startedWallMs.coerceAtLeast(0L),
            credited = credited.sorted(),
        )
    }

    /**
     * Called when playback ownership switches to or from a remote speaker
     * (BitChord Connect desktop mirror, Cast, or Watch).
     *
     * Relinquishing local ownership clears any active local play and any staged
     * handoff immediately so pre-transfer elapsed time cannot combine with a
     * later resume or trigger a stale submission on `onDestroy`.
     */
    fun onRemoteOwnershipChanged(remoteActive: Boolean) {
        this.remoteActive = remoteActive
        if (remoteActive) {
            activePlay = null
            pendingHandoff = null
        }
    }

    /**
     * Handles a track transition (auto-advance, repeat-one, skip, queue load,
     * crossfade handoff, or version swap).
     */
    fun onTrackChanged(
        song: Song?,
        durationMs: Long?,
        isPlaying: Boolean,
        positionMs: Long,
        previousEnded: Boolean,
        remoteActive: Boolean,
        navidromeSongId: String?,
        config: ScrobbleConfig,
        preserveActivePlay: Boolean = false,
        aliasIds: Set<String> = emptySet(),
    ): ScrobbleActions {
        this.remoteActive = remoteActive
        if (remoteActive) {
            activePlay = null
            pendingHandoff = null
            return ScrobbleActions()
        }

        val nowElapsed = elapsedClockMs()
        val existing = activePlay

        // Mid-song audio/video or quality swap: preserve accumulated listen
        // time and already-submitted flags so swapping versions never creates a
        // duplicate scrobble.
        if (preserveActivePlay && existing != null && song != null) {
            existing.song = song
            val resolved = resolveDurationMs(song, durationMs)
            if (resolved > 0L) existing.durationMs = resolved
            if (navidromeSongId != null) existing.navidromeSongId = navidromeSongId
            if (isPlaying) {
                if (existing.startedWallMs == 0L) existing.startedWallMs = wallClockMs()
                existing.startStretch(nowElapsed)
            } else {
                existing.pauseStretch(nowElapsed)
            }
            return evaluateActive(existing, nowElapsed, atTrackEnd = false, config = config)
        }

        var outgoing = ScrobbleActions()
        if (existing != null) {
            existing.pauseStretch(nowElapsed)
            outgoing = evaluateActive(existing, nowElapsed, atTrackEnd = previousEnded, config = config)
        }
        activePlay = null

        if (song == null) {
            return outgoing.copy(nextCheckDelayMs = null)
        }

        val fresh = createFreshPlay(
            song = song,
            durationMs = resolveDurationMs(song, durationMs),
            navidromeSongId = navidromeSongId,
            aliasIds = aliasIds,
            nowElapsed = nowElapsed,
            nowWall = wallClockMs(),
        )
        activePlay = fresh

        if (!isPlaying) {
            return outgoing.copy(nextCheckDelayMs = null)
        }

        if (fresh.startedWallMs == 0L) {
            fresh.startedWallMs = wallClockMs()
        }
        fresh.startStretch(nowElapsed)
        val nowPlaying = buildNowPlayingActions(fresh, positionMs, config)
        val evaluated = evaluateActive(fresh, nowElapsed, atTrackEnd = false, config = config)

        return ScrobbleActions(
            nowPlayingSong = nowPlaying.nowPlayingSong,
            nowPlayingPositionMs = nowPlaying.nowPlayingPositionMs,
            nowPlayingDurationMs = nowPlaying.nowPlayingDurationMs,
            nowPlayingLastFm = nowPlaying.nowPlayingLastFm,
            nowPlayingListenBrainz = nowPlaying.nowPlayingListenBrainz,
            nowPlayingResonance = nowPlaying.nowPlayingResonance,
            nowPlayingNavidromeSongId = nowPlaying.nowPlayingNavidromeSongId,
            submitLastFm = outgoing.submitLastFm ?: evaluated.submitLastFm,
            submitListenBrainz = outgoing.submitListenBrainz ?: evaluated.submitListenBrainz,
            submitResonance = outgoing.submitResonance ?: evaluated.submitResonance,
            submitNavidrome = outgoing.submitNavidrome ?: evaluated.submitNavidrome,
            nextCheckDelayMs = evaluated.nextCheckDelayMs,
        )
    }

    /**
     * Handles play/pause/buffering transitions on the local player.
     *
     * Calling with `isPlaying = true` while already playing is idempotent: it
     * updates newly discovered duration or Navidrome routing without resetting
     * elapsed listen time or re-arming already-submitted targets.
     */
    fun onIsPlayingChanged(
        isPlaying: Boolean,
        song: Song?,
        durationMs: Long?,
        positionMs: Long,
        remoteActive: Boolean,
        navidromeSongId: String?,
        config: ScrobbleConfig,
        aliasIds: Set<String> = emptySet(),
    ): ScrobbleActions {
        this.remoteActive = remoteActive
        if (remoteActive) {
            activePlay = null
            pendingHandoff = null
            return ScrobbleActions()
        }

        val nowElapsed = elapsedClockMs()
        if (!isPlaying) {
            activePlay?.pauseStretch(nowElapsed)
            return ScrobbleActions()
        }

        if (song == null) return ScrobbleActions()

        var current = activePlay
        val startedFresh = if (current == null || current.song.videoId != song.videoId) {
            current = createFreshPlay(
                song = song,
                durationMs = resolveDurationMs(song, durationMs),
                navidromeSongId = navidromeSongId,
                aliasIds = aliasIds,
                nowElapsed = nowElapsed,
                nowWall = wallClockMs(),
            )
            activePlay = current
            true
        } else {
            val resolved = resolveDurationMs(song, durationMs)
            if (resolved > 0L) current.durationMs = resolved
            if (navidromeSongId != null) current.navidromeSongId = navidromeSongId
            false
        }

        val wasRunning = current.isRunning
        if (current.startedWallMs == 0L) {
            current.startedWallMs = wallClockMs()
        }
        current.startStretch(nowElapsed)

        val nowPlaying = if (startedFresh || !wasRunning) {
            buildNowPlayingActions(current, positionMs, config)
        } else if (
            current.navidromeSongId != null &&
            current.navidromeNowPlayingSentFor != current.navidromeSongId &&
            config.navidromeEnabled &&
            config.navidromeOnline
        ) {
            current.navidromeNowPlayingSentFor = current.navidromeSongId
            ScrobbleActions(nowPlayingNavidromeSongId = current.navidromeSongId)
        } else {
            ScrobbleActions()
        }

        val evaluated = evaluateActive(current, nowElapsed, atTrackEnd = false, config = config)
        return evaluated.copy(
            nowPlayingSong = nowPlaying.nowPlayingSong,
            nowPlayingPositionMs = nowPlaying.nowPlayingPositionMs,
            nowPlayingDurationMs = nowPlaying.nowPlayingDurationMs,
            nowPlayingLastFm = nowPlaying.nowPlayingLastFm,
            nowPlayingListenBrainz = nowPlaying.nowPlayingListenBrainz,
            nowPlayingResonance = nowPlaying.nowPlayingResonance,
            nowPlayingNavidromeSongId = nowPlaying.nowPlayingNavidromeSongId,
        )
    }

    private fun createFreshPlay(
        song: Song,
        durationMs: Long,
        navidromeSongId: String?,
        aliasIds: Set<String>,
        nowElapsed: Long,
        nowWall: Long,
    ): ActivePlay {
        val fresh = ActivePlay(
            playId = ++nextPlayId,
            song = song,
            durationMs = durationMs,
            navidromeSongId = navidromeSongId,
        )
        val pending = pendingHandoff
        pendingHandoff = null
        if (pending != null) {
            val ageMs = nowElapsed - pending.stagedElapsedMs
            val isFresh = ageMs in 0L..HANDOFF_TTL_MS
            val candidateIds = buildSet {
                add(song.videoId)
                navidromeSongId?.takeIf { it.isNotBlank() }?.let { add("navidrome:$it") }
                aliasIds.forEach { if (it.isNotBlank()) add(it) }
            }
            if (isFresh && candidateIds.any { it in pending.matchIds }) {
                val maxMs = if (durationMs > 0L) durationMs else MAX_UNKNOWN_DURATION_HANDOFF_MS
                fresh.accumulatedPlayedMs = pending.handoff.listenedMs.coerceIn(0L, maxMs)
                fresh.startedWallMs = sanitizeHandoffStartedAtMs(pending.handoff.startedAtMs, nowWall)
                for (slug in pending.handoff.credited) {
                    when (slug) {
                        SERVICE_LASTFM -> fresh.lastFmSubmitted = true
                        SERVICE_LISTENBRAINZ -> fresh.listenBrainzSubmitted = true
                        SERVICE_RESONANCE -> fresh.resonanceSubmitted = true
                        SERVICE_NAVIDROME -> {
                            fresh.navidromeAttempted = true
                            fresh.navidromeConfirmed = true
                        }
                        else -> fresh.extraCreditedSlugs += slug
                    }
                }
            }
        }
        return fresh
    }

    /**
     * Re-evaluates the current active play when the threshold timer fires,
     * when stream duration or Navidrome routing resolves, or when settings change.
     */
    fun onTick(
        durationMs: Long?,
        remoteActive: Boolean,
        navidromeSongId: String?,
        config: ScrobbleConfig,
    ): ScrobbleActions {
        this.remoteActive = remoteActive
        if (remoteActive) {
            activePlay = null
            return ScrobbleActions()
        }
        val current = activePlay ?: return ScrobbleActions()
        val resolved = resolveDurationMs(current.song, durationMs)
        if (resolved > 0L) current.durationMs = resolved
        if (navidromeSongId != null) current.navidromeSongId = navidromeSongId

        var navNowPlaying: String? = null
        if (
            current.isRunning &&
            current.navidromeSongId != null &&
            current.navidromeNowPlayingSentFor != current.navidromeSongId &&
            config.navidromeEnabled &&
            config.navidromeOnline
        ) {
            current.navidromeNowPlayingSentFor = current.navidromeSongId
            navNowPlaying = current.navidromeSongId
        }

        val evaluated = evaluateActive(current, elapsedClockMs(), atTrackEnd = false, config = config)
        return if (navNowPlaying != null) {
            evaluated.copy(nowPlayingNavidromeSongId = navNowPlaying)
        } else {
            evaluated
        }
    }

    /**
     * Closes out the final track when the queue runs out (`STATE_ENDED`) and
     * clears [activePlay] so pressing Play again starts a new play instance
     * (preserving legitimate repeat listens of single-track queues).
     */
    fun onPlaybackEnded(
        finalDurationMs: Long?,
        remoteActive: Boolean,
        config: ScrobbleConfig,
    ): ScrobbleActions {
        this.remoteActive = remoteActive
        if (remoteActive) {
            activePlay = null
            return ScrobbleActions()
        }
        val current = activePlay ?: return ScrobbleActions()
        val nowElapsed = elapsedClockMs()
        current.pauseStretch(nowElapsed)
        val resolved = resolveDurationMs(current.song, finalDurationMs)
        if (resolved > 0L) current.durationMs = resolved
        val actions = evaluateActive(current, nowElapsed, atTrackEnd = true, config = config)
        activePlay = null
        return actions.copy(nextCheckDelayMs = null)
    }

    /**
     * Closes out the active play on service teardown (`onDestroy`).
     *
     * Unlike [onPlaybackEnded], a teardown is not a natural track end, so only
     * plays that already earned their listened-time threshold submit.
     */
    fun onServiceDestroy(
        finalDurationMs: Long?,
        remoteActive: Boolean,
        config: ScrobbleConfig,
    ): ScrobbleActions {
        this.remoteActive = remoteActive
        if (remoteActive) {
            activePlay = null
            return ScrobbleActions()
        }
        val current = activePlay ?: return ScrobbleActions()
        val nowElapsed = elapsedClockMs()
        current.pauseStretch(nowElapsed)
        val resolved = resolveDurationMs(current.song, finalDurationMs)
        if (resolved > 0L) current.durationMs = resolved
        val actions = evaluateActive(current, nowElapsed, atTrackEnd = false, config = config)
        activePlay = null
        return actions.copy(nextCheckDelayMs = null)
    }

    /**
     * Resolves an asynchronous Navidrome `scrobble.view?submission=true` call.
     *
     * On server acceptance, marks only the specifically deferred service(s) as
     * handled (so a server forwarding only Last.fm never drops ListenBrainz).
     * Note: Navidrome accepting `scrobble.view` does not guarantee downstream
     * delivery to Last.fm or ListenBrainz.
     *
     * When the Navidrome call fails, immediately returns direct fallback
     * submissions only for the deferred service(s).
     */
    fun onNavidromeSubmitResult(
        submission: ScrobbleSubmission,
        succeeded: Boolean,
        config: ScrobbleConfig,
    ): ScrobbleActions {
        val matching = activePlay?.takeIf { it.playId == submission.playId }
        if (succeeded) {
            matching?.navidromeConfirmed = true
            if (submission.deferredLastFmToNavidrome) {
                matching?.lastFmSubmitted = true
            }
            if (submission.deferredListenBrainzToNavidrome) {
                matching?.listenBrainzSubmitted = true
            }
            return ScrobbleActions()
        }

        if (submission.deferredLastFmToNavidrome) {
            matching?.lastFmDeferredToNavidrome = false
        }
        if (submission.deferredListenBrainzToNavidrome) {
            matching?.listenBrainzDeferredToNavidrome = false
        }

        if (!submission.deferredExternalToNavidrome || !config.scrobblingAvailable) {
            return ScrobbleActions()
        }

        val durationMs = submission.durationMs ?: 0L
        val lastFmMinMs = config.lastFmMinDurationSec.coerceAtLeast(1) * 1000L
        val fallbackLastFm = if (
            submission.deferredLastFmToNavidrome &&
            config.lastFmEnabled &&
            matching?.lastFmSubmitted != true &&
            (durationMs <= 0L || durationMs >= lastFmMinMs)
        ) {
            matching?.lastFmSubmitted = true
            submission.copy(
                deferredLastFmToNavidrome = false,
                deferredListenBrainzToNavidrome = false,
            )
        } else {
            null
        }
        val fallbackListenBrainz = if (
            submission.deferredListenBrainzToNavidrome &&
            config.listenBrainzEnabled &&
            matching?.listenBrainzSubmitted != true &&
            (durationMs <= 0L || durationMs >= MIN_TRACK_DURATION_MS)
        ) {
            matching?.listenBrainzSubmitted = true
            submission.copy(
                deferredLastFmToNavidrome = false,
                deferredListenBrainzToNavidrome = false,
            )
        } else {
            null
        }
        return ScrobbleActions(
            submitLastFm = fallbackLastFm,
            submitListenBrainz = fallbackListenBrainz,
        )
    }

    private fun buildNowPlayingActions(
        play: ActivePlay,
        positionMs: Long,
        config: ScrobbleConfig,
    ): ScrobbleActions {
        val deferLastFm = shouldDeferLastFmToNavidrome(config, play.navidromeSongId)
        val deferListenBrainz = shouldDeferListenBrainzToNavidrome(config, play.navidromeSongId)
        val navSongId = if (
            play.navidromeSongId != null &&
            config.navidromeEnabled &&
            config.navidromeOnline
        ) {
            play.navidromeNowPlayingSentFor = play.navidromeSongId
            play.navidromeSongId
        } else {
            null
        }
        return ScrobbleActions(
            nowPlayingSong = play.song,
            nowPlayingPositionMs = positionMs.coerceAtLeast(0L),
            nowPlayingDurationMs = play.durationMs.takeIf { it > 0L },
            nowPlayingLastFm = config.scrobblingAvailable &&
                config.lastFmEnabled &&
                config.lastFmNowPlaying &&
                !deferLastFm,
            nowPlayingListenBrainz = config.scrobblingAvailable &&
                config.listenBrainzEnabled &&
                !deferListenBrainz,
            nowPlayingResonance = config.scrobblingAvailable && config.resonanceEnabled,
            nowPlayingNavidromeSongId = navSongId,
        )
    }

    private fun evaluateActive(
        play: ActivePlay,
        nowElapsedMs: Long,
        atTrackEnd: Boolean,
        config: ScrobbleConfig,
    ): ScrobbleActions {
        if (play.startedWallMs <= 0L) return ScrobbleActions()

        val listenedMs = play.listenedMs(nowElapsedMs)
        val durationMs = play.durationMs
        val endedWallMs = wallClockMs()
        val deferLastFm = shouldDeferLastFmToNavidrome(config, play.navidromeSongId)
        val deferListenBrainz = shouldDeferListenBrainzToNavidrome(config, play.navidromeSongId)

        var submitLastFm: ScrobbleSubmission? = null
        var submitListenBrainz: ScrobbleSubmission? = null
        var submitResonance: ScrobbleSubmission? = null
        var submitNavidrome: ScrobbleSubmission? = null
        var earliestDelayMs: Long? = null

        fun recordDelay(delayMs: Long?) {
            if (delayMs == null) return
            val clamped = delayMs.coerceAtLeast(MIN_TIMER_DELAY_MS)
            earliestDelayMs = if (earliestDelayMs == null) clamped else min(earliestDelayMs!!, clamped)
        }

        // 1. Navidrome server scrobble (`scrobble.view?submission=true`).
        val navSongId = play.navidromeSongId
        if (navSongId != null && config.navidromeEnabled && config.navidromeOnline && !play.navidromeAttempted) {
            val threshold = standardThresholdMs(durationMs, atTrackEnd)
            when {
                threshold == THRESHOLD_UNKNOWN_DURATION -> if (play.isRunning) recordDelay(UNKNOWN_DURATION_RETRY_MS)
                threshold > 0L && listenedMs >= threshold -> {
                    play.navidromeAttempted = true
                    if (deferLastFm && !play.lastFmSubmitted) {
                        play.lastFmDeferredToNavidrome = true
                    }
                    if (deferListenBrainz && !play.listenBrainzSubmitted) {
                        play.listenBrainzDeferredToNavidrome = true
                    }
                    submitNavidrome = ScrobbleSubmission(
                        playId = play.playId,
                        song = play.song,
                        startedWallMs = play.startedWallMs,
                        endedWallMs = endedWallMs,
                        durationMs = durationMs.takeIf { it > 0L },
                        navidromeSongId = navSongId,
                        deferredLastFmToNavidrome = deferLastFm && !play.lastFmSubmitted,
                        deferredListenBrainzToNavidrome = deferListenBrainz && !play.listenBrainzSubmitted,
                    )
                }
                threshold > 0L && play.isRunning -> recordDelay(threshold - listenedMs)
            }
        }

        // 2. Direct Last.fm scrobble (skipped only when Last.fm is deferred to Navidrome).
        if (
            config.scrobblingAvailable &&
            config.lastFmEnabled &&
            !play.lastFmSubmitted &&
            !play.lastFmDeferredToNavidrome &&
            !deferLastFm
        ) {
            val threshold = lastFmThresholdMs(
                durationMs = durationMs,
                minDurationSec = config.lastFmMinDurationSec,
                delayPercent = config.lastFmDelayPercent,
                delaySeconds = config.lastFmDelaySeconds,
                atTrackEnd = atTrackEnd,
            )
            when {
                threshold == THRESHOLD_UNKNOWN_DURATION -> if (play.isRunning) recordDelay(UNKNOWN_DURATION_RETRY_MS)
                threshold > 0L && listenedMs >= threshold -> {
                    play.lastFmSubmitted = true
                    submitLastFm = ScrobbleSubmission(
                        playId = play.playId,
                        song = play.song,
                        startedWallMs = play.startedWallMs,
                        endedWallMs = endedWallMs,
                        durationMs = durationMs.takeIf { it > 0L },
                    )
                }
                threshold > 0L && play.isRunning -> recordDelay(threshold - listenedMs)
            }
        }

        // 3. Direct ListenBrainz scrobble (skipped only when ListenBrainz is deferred to Navidrome).
        if (
            config.scrobblingAvailable &&
            config.listenBrainzEnabled &&
            !play.listenBrainzSubmitted &&
            !play.listenBrainzDeferredToNavidrome &&
            !deferListenBrainz
        ) {
            val threshold = standardThresholdMs(durationMs, atTrackEnd)
            when {
                threshold == THRESHOLD_UNKNOWN_DURATION -> if (play.isRunning) recordDelay(UNKNOWN_DURATION_RETRY_MS)
                threshold > 0L && listenedMs >= threshold -> {
                    play.listenBrainzSubmitted = true
                    submitListenBrainz = ScrobbleSubmission(
                        playId = play.playId,
                        song = play.song,
                        startedWallMs = play.startedWallMs,
                        endedWallMs = endedWallMs,
                        durationMs = durationMs.takeIf { it > 0L },
                    )
                }
                threshold > 0L && play.isRunning -> recordDelay(threshold - listenedMs)
            }
        }

        // 4. Direct Resonance scrobble (Navidrome does not natively scrobble to Resonance).
        if (config.scrobblingAvailable && config.resonanceEnabled && !play.resonanceSubmitted) {
            val threshold = resonanceThresholdMs(
                durationMs = durationMs,
                thresholdPercent = config.resonanceThresholdPercent,
                atTrackEnd = atTrackEnd,
            )
            when {
                threshold == THRESHOLD_UNKNOWN_DURATION -> if (play.isRunning) recordDelay(UNKNOWN_DURATION_RETRY_MS)
                threshold > 0L && listenedMs >= threshold -> {
                    play.resonanceSubmitted = true
                    submitResonance = ScrobbleSubmission(
                        playId = play.playId,
                        song = play.song,
                        startedWallMs = play.startedWallMs,
                        endedWallMs = endedWallMs,
                        durationMs = durationMs.takeIf { it > 0L },
                    )
                }
                threshold > 0L && play.isRunning -> recordDelay(threshold - listenedMs)
            }
        }

        return ScrobbleActions(
            submitLastFm = submitLastFm,
            submitListenBrainz = submitListenBrainz,
            submitResonance = submitResonance,
            submitNavidrome = submitNavidrome,
            nextCheckDelayMs = if (play.isRunning) earliestDelayMs else null,
        )
    }

    companion object {
        const val SERVICE_LASTFM = "lastfm"
        const val SERVICE_LISTENBRAINZ = "listenbrainz"
        const val SERVICE_RESONANCE = "resonance"
        const val SERVICE_NAVIDROME = "navidrome"

        const val MIN_TRACK_DURATION_MS = 30_000L
        const val FULL_PLAY_CAP_MS = 240_000L
        const val END_SLACK_MS = 3_000L
        const val UNKNOWN_DURATION_RETRY_MS = 2_000L
        const val HANDOFF_TTL_MS = 30_000L
        const val MIN_HANDOFF_STARTED_AT_MS = 1_033_430_400_000L
        const val MAX_HANDOFF_FUTURE_SKEW_MS = 5 * 60 * 1000L
        const val MAX_UNKNOWN_DURATION_HANDOFF_MS = 24L * 60L * 60L * 1000L
        private const val MIN_TIMER_DELAY_MS = 50L
        private const val THRESHOLD_INELIGIBLE = -1L
        private const val THRESHOLD_UNKNOWN_DURATION = -2L
        private val SERVICE_SLUG_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

        internal fun sanitizeServiceSlug(raw: String): String? =
            raw.trim().lowercase().takeIf { SERVICE_SLUG_REGEX.matches(it) }

        internal fun sanitizeHandoffStartedAtMs(startedAtMs: Long, fallbackWallMs: Long): Long {
            if (startedAtMs < MIN_HANDOFF_STARTED_AT_MS) return fallbackWallMs
            if (startedAtMs > fallbackWallMs + MAX_HANDOFF_FUTURE_SKEW_MS) return fallbackWallMs
            return startedAtMs
        }

        /** Whether direct Last.fm submissions should defer to Navidrome for this play. */
        fun shouldDeferLastFmToNavidrome(
            config: ScrobbleConfig,
            navidromeSongId: String?,
        ): Boolean =
            (config.navidromeServerForwardsLastFm || config.navidromeServerScrobblesExternally) &&
                config.navidromeEnabled &&
                config.navidromeOnline &&
                !navidromeSongId.isNullOrBlank()

        /** Whether direct ListenBrainz submissions should defer to Navidrome for this play. */
        fun shouldDeferListenBrainzToNavidrome(
            config: ScrobbleConfig,
            navidromeSongId: String?,
        ): Boolean =
            (config.navidromeServerForwardsListenBrainz || config.navidromeServerScrobblesExternally) &&
                config.navidromeEnabled &&
                config.navidromeOnline &&
                !navidromeSongId.isNullOrBlank()

        /**
         * Whether any direct external service (Last.fm or ListenBrainz) should
         * defer to Navidrome's server-side scrobbler for this play.
         */
        fun shouldDeferExternalToNavidrome(
            config: ScrobbleConfig,
            navidromeSongId: String?,
        ): Boolean =
            shouldDeferLastFmToNavidrome(config, navidromeSongId) ||
                shouldDeferListenBrainzToNavidrome(config, navidromeSongId)

        /**
         * Standard ListenBrainz / OpenSubsonic threshold: track >= 30s, earned
         * after 50% of track length or 4 minutes of actual playback, whichever
         * comes first. If duration is unknown, requires >= 30s listened at
         * natural track end.
         */
        internal fun standardThresholdMs(durationMs: Long, atTrackEnd: Boolean): Long {
            if (durationMs <= 0L) {
                return if (atTrackEnd) MIN_TRACK_DURATION_MS else THRESHOLD_UNKNOWN_DURATION
            }
            if (durationMs < MIN_TRACK_DURATION_MS) return THRESHOLD_INELIGIBLE
            return min(durationMs / 2L, FULL_PLAY_CAP_MS).coerceAtLeast(1L)
        }

        internal fun lastFmThresholdMs(
            durationMs: Long,
            minDurationSec: Int,
            delayPercent: Float,
            delaySeconds: Int,
            atTrackEnd: Boolean,
        ): Long {
            val minDurationMs = minDurationSec.coerceAtLeast(1) * 1000L
            if (durationMs <= 0L) {
                return if (atTrackEnd) minDurationMs else THRESHOLD_UNKNOWN_DURATION
            }
            if (durationMs < minDurationMs) return THRESHOLD_INELIGIBLE
            val percent = delayPercent.coerceIn(0.05f, 1.0f)
            val capMs = delaySeconds.coerceAtLeast(1) * 1000L
            var threshold = min((durationMs * percent).roundToLong(), capMs)
            if (atTrackEnd) {
                threshold = min(threshold, (durationMs - END_SLACK_MS).coerceAtLeast(1L))
            }
            return threshold.coerceAtLeast(1L)
        }

        internal fun resonanceThresholdMs(
            durationMs: Long,
            thresholdPercent: Int,
            atTrackEnd: Boolean,
        ): Long {
            if (durationMs <= 0L) {
                return if (atTrackEnd) MIN_TRACK_DURATION_MS else THRESHOLD_UNKNOWN_DURATION
            }
            if (durationMs < MIN_TRACK_DURATION_MS) return THRESHOLD_INELIGIBLE
            var threshold = ResonanceManager.thresholdMs(durationMs, thresholdPercent)
            if (threshold <= 0L) return THRESHOLD_INELIGIBLE
            if (atTrackEnd) {
                threshold = min(threshold, (durationMs - END_SLACK_MS).coerceAtLeast(1L))
            }
            return threshold.coerceAtLeast(1L)
        }

        internal fun resolveDurationMs(song: Song, durationMs: Long?): Long {
            if (durationMs != null && durationMs > 0L) return durationMs
            return parseDurationTextMs(song.durationText) ?: 0L
        }

        internal fun parseDurationTextMs(text: String?): Long? {
            if (text.isNullOrBlank()) return null
            val parts = text.trim().split(":").map { it.toLongOrNull() ?: return null }
            return when (parts.size) {
                2 -> (parts[0] * 60L + parts[1]) * 1000L
                3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
                else -> null
            }
        }
    }
}
