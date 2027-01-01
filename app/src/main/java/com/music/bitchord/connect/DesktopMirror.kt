package com.music.bitchord.connect

/** The desktop can publish the clock and queue in either order. Only a
 * queue that names the reported occurrence may move the phone's player. */
internal class DesktopMirror {
    var state: State? = null
        private set
    var queue: Queue? = null
        private set

    fun report(value: State) {
        state = value
    }

    fun report(value: Queue) {
        if (!value.edit && value.index in value.tracks.indices) queue = value
    }

    fun clear() {
        state = null
        queue = null
    }

    /** A seek is authoritative even when no queue frame follows it. */
    fun position(now: Long, receivedAt: Long): Long {
        val clock = state ?: return 0
        val advanced = if (clock.playing && !clock.buffering && !clock.ended) {
            ((now - receivedAt).coerceAtLeast(0) * clock.rate.coerceAtLeast(0f)).toLong()
        } else 0L
        val limit = clock.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        val start = clock.positionMs.coerceIn(0, limit)
        return start + advanced.coerceIn(0, limit - start)
    }

    fun matchingQueue(): Queue? {
        val current = state?.takeIf { it.active }?.track ?: return null
        return queue?.takeIf { it.tracks[it.index].matches(current) }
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
    val cappedListened = state.durationMs.takeIf { it > 0L }?.let { rawListened.coerceAtMost(it) } ?: rawListened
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
