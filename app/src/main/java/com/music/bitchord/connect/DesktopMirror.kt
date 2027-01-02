package com.music.bitchord.connect

import kotlin.math.abs

/** The desktop can publish the clock and queue in either order. Only a
 * queue that names the reported occurrence may move the phone's player. */
internal class DesktopMirror {
    var state: State? = null
        private set
    var queue: Queue? = null
        private set

    var requestedPositionMs: Long = 0L
        private set
    var requestedAt: Long = 0L
        private set
    private var requestedTrackId: String? = null

    fun report(value: State) {
        state = value
    }

    /**
     * Records a desktop [State] frame received at [now] (elapsedRealtime ms),
     * keeping an in-flight user seek pinned through [SEEK_GRACE_MS] until either
     * the desktop confirms the new position, changes tracks, or grace expires.
     */
    fun report(value: State, now: Long) {
        val previousTrack = state?.track
        state = value
        if (requestedAt == 0L) return
        val incomingTrack = value.track
        val trackChanged = when {
            requestedTrackId != null && incomingTrack != null ->
                incomingTrack.id != requestedTrackId &&
                    incomingTrack.fallbackYoutubeId != requestedTrackId &&
                    previousTrack?.matches(incomingTrack) != true
            requestedTrackId != null && incomingTrack == null -> true
            else -> false
        }
        val settled = abs(value.positionMs - requestedPositionMs) <= SEEK_SETTLE_TOLERANCE_MS
        val expired = now - requestedAt >= SEEK_GRACE_MS
        if (trackChanged || settled || expired) {
            clearSeek()
        }
    }

    fun report(value: Queue) {
        if (!value.edit && value.index in value.tracks.indices) queue = value
    }

    fun requestSeek(positionMs: Long, now: Long, trackId: String? = state?.track?.id) {
        val limit = durationMs().takeIf { it > 0L }
        requestedPositionMs = positionMs.coerceAtLeast(0L).let { pos ->
            if (limit != null) pos.coerceAtMost(limit) else pos
        }
        requestedAt = now
        requestedTrackId = trackId
    }

    fun clearSeek() {
        requestedAt = 0L
        requestedTrackId = null
    }

    fun clear() {
        state = null
        queue = null
        requestedPositionMs = 0L
        requestedAt = 0L
        requestedTrackId = null
    }

    /**
     * Effective track duration in ms, falling back from [State.durationMs] to
     * [ConnectTrack.durationMs] on the active track or matching queue entry so
     * peers that only populate track metadata never display 0:00 / -0:00.
     */
    fun durationMs(): Long {
        val s = state ?: return 0L
        s.durationMs.takeIf { it > 0L }?.let { return it }
        s.track?.durationMs?.takeIf { it > 0L }?.let { return it }
        matchingQueue()?.let { q ->
            q.tracks.getOrNull(q.index)?.durationMs?.takeIf { it > 0L }?.let { return it }
        }
        return 0L
    }

    /** A seek is authoritative even when no queue frame follows it. */
    fun position(now: Long, receivedAt: Long): Long {
        val clock = state ?: return 0L
        val rate = clock.rate.takeIf { it.isFinite() && it >= 0f } ?: 1f
        val advanced = if (clock.playing && !clock.buffering && !clock.ended) {
            ((now - receivedAt).coerceAtLeast(0L) * rate).toLong()
        } else 0L
        val limit = durationMs().takeIf { it > 0L } ?: Long.MAX_VALUE
        val start = clock.positionMs.coerceIn(0L, limit)
        return start + advanced.coerceIn(0L, limit - start)
    }

    /** Playhead to expose to Media3, honoring pending loads and in-flight seeks. */
    fun effectivePosition(now: Long, receivedAt: Long, loading: Boolean): Long {
        if (state == null || loading) return requestedPositionMs.coerceAtLeast(0L)
        if (requestedAt != 0L && now - requestedAt < SEEK_GRACE_MS) {
            return requestedPositionMs.coerceAtLeast(0L)
        }
        return position(now, receivedAt)
    }

    fun matchingQueue(): Queue? {
        val current = state?.takeIf { it.active }?.track ?: return null
        return queue?.takeIf { it.index in it.tracks.indices && it.tracks[it.index].matches(current) }
    }

    companion object {
        const val SEEK_GRACE_MS = 1_500L
        const val SEEK_SETTLE_TOLERANCE_MS = 2_000L
    }
}

/** What tapping a connected PC row in the device picker should do. */
internal enum class PeerTapAction {
    NONE,
    FOLLOW_REMOTE,
    TRANSFER_TO_PEER,
}

/**
 * Pure routing and mirroring decisions shared by [LanConnect] and unit tests:
 * - Cold start / idle phone automatically mirrors an actively playing paired PC
 *   without moving audio.
 * - Active local playback is never stomped by incoming desktop states or reconnects.
 * - Explicit independent mode keeps phone and PC on separate queues without either
 *   side auto-following the other.
 * - Rejoining a remote PC attaches cleanly without forcing a Load over its playback.
 */
internal object ConnectSessionPolicy {
    private val displayOnly = Regex("""(?:local|station):[0-9a-f]{16}|apple:i[.][A-Za-z0-9_-]{1,128}""")
    fun canMirror(id: String) = isPortable(id) || displayOnly.matches(id)

    fun isFollowableDesktopState(state: State?): Boolean {
        val track = state?.track ?: return false
        return state.active && state.playing && !state.ended && canMirror(track.id)
    }

    fun isAttachableDesktopState(state: State?): Boolean {
        val track = state?.track ?: return false
        return state.active && canMirror(track.id)
    }

    fun shouldAutoFollowOnState(
        peerId: String,
        before: State?,
        incoming: State,
        activeSpeakerPeerId: String?,
        disconnectedSpeakerPeerId: String?,
        independentMode: Boolean,
        suppressedPeerId: String?,
        localPlaybackActive: Boolean,
        otherRemoteActive: Boolean,
        incomingLoadActive: Boolean,
    ): Boolean {
        if (independentMode || activeSpeakerPeerId != null) return false
        if (localPlaybackActive || otherRemoteActive || incomingLoadActive) return false
        if (disconnectedSpeakerPeerId == peerId) {
            return isAttachableDesktopState(incoming)
        }
        if (suppressedPeerId == peerId) return false
        return isFollowableDesktopState(incoming) && !isFollowableDesktopState(before)
    }

    fun shouldAutoFollowOnColdStart(
        peerId: String,
        state: State?,
        activeSpeakerPeerId: String?,
        disconnectedSpeakerPeerId: String?,
        independentMode: Boolean,
        suppressedPeerId: String?,
        localPlaybackActive: Boolean,
        otherRemoteActive: Boolean,
        incomingLoadActive: Boolean,
    ): Boolean {
        if (independentMode || activeSpeakerPeerId != null) return false
        if (localPlaybackActive || otherRemoteActive || incomingLoadActive) return false
        if (disconnectedSpeakerPeerId == peerId) {
            return isAttachableDesktopState(state)
        }
        if (suppressedPeerId == peerId) return false
        return isFollowableDesktopState(state)
    }

    fun resolvePeerTapAction(
        isCurrentSpeaker: Boolean,
        peerState: State?,
        phoneHasTrack: Boolean,
    ): PeerTapAction = when {
        isCurrentSpeaker -> PeerTapAction.NONE
        isAttachableDesktopState(peerState) -> PeerTapAction.FOLLOW_REMOTE
        phoneHasTrack -> PeerTapAction.TRANSFER_TO_PEER
        else -> PeerTapAction.NONE
    }
}

internal fun ConnectTrack.matches(other: ConnectTrack): Boolean =
    id == other.id || fallbackYoutubeId == other.id || other.fallbackYoutubeId == id ||
        (fallbackYoutubeId != null && fallbackYoutubeId == other.fallbackYoutubeId)

/**
 * Extrapolates a desktop peer's [State.scrobble] handoff to [nowMs] while the
 * desktop is actively playing (not buffering or ended), so taking playback back
 * preserves listening time accumulated since the last Connect [State] frame.
 */
internal fun extrapolateScrobbleHandoff(
    state: State,
    receivedAtMs: Long,
    nowMs: Long,
): ScrobbleHandoff? {
    val base = state.scrobble ?: return null
    val elapsed = if (state.active && state.playing && !state.buffering && !state.ended) {
        (nowMs - receivedAtMs).coerceAtLeast(0L)
    } else {
        0L
    }
    val rawListened = (base.listenedMs.coerceAtLeast(0L) + elapsed).coerceAtLeast(0L)
    val durationCap = state.durationMs.takeIf { it > 0L } ?: state.track?.durationMs?.takeIf { it > 0L }
    val cappedListened = durationCap?.let { rawListened.coerceAtMost(it) } ?: rawListened
    if (cappedListened <= 0L && base.credited.isEmpty()) return null
    return base.copy(listenedMs = cappedListened)
}

/**
 * Returns the portable wire identifiers that identify [track] for one-shot
 * cross-device scrobble handoff matching.
 */
internal fun connectTrackMatchIds(track: ConnectTrack): Set<String> = buildSet {
    if (track.id.isNotBlank()) add(track.id)
    track.fallbackYoutubeId?.takeIf { it.isNotBlank() }?.let(::add)
}

/** Controls received while Media3 is preparing a replacement queue, on the main thread. */
internal class IncomingQueue(val from: String) {
    private val controls = ArrayDeque<Control>()

    fun defer(control: Control) {
        // The completed load always publishes a fresh snapshot.
        if (control.action == "sync") return
        if (control.action == "seek" && controls.lastOrNull()?.action == "seek") controls.removeLast()
        if (controls.size == 128) controls.removeFirst()
        controls.addLast(control)
    }

    // Start at the requested time even before Media3 discovers that the
    // new track is seekable. A seek after Next belongs to another song.
    fun initialPosition(default: Long): Long =
        if (controls.firstOrNull()?.action == "seek") controls.removeFirst().positionMs ?: default else default

    fun applyControls(apply: (Control) -> Unit) {
        while (controls.isNotEmpty()) apply(controls.removeFirst())
    }
}
