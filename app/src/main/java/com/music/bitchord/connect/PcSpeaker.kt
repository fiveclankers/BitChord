package com.music.bitchord.connect

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.apple.ApplePlaybackBridge
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromeProbe
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.playback.NavidromePlaybackBridge
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.cast.CastSink
import com.music.bitchord.playback.cast.RemoteSpeaker
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong

/**
 * The desktop app as the speaker: [WatchSpeaker][com.music.bitchord.wear.WatchSpeaker]'s
 * model, the phone's player keeping the queue and held idle while the desktop
 * plays it and owns the clock, which the session player reports.
 *
 * One difference from the watch: the desktop is handed the *whole* queue (a
 * window of it, [ConnectProtocol.QUEUE_AHEAD] long), not the next two tracks.
 * It plays on by itself when this phone sleeps, leaves the network or is
 * switched off — Spotify's behaviour, and the one a listener at a desk
 * expects. When it moves to a track this phone's queue doesn't have (its own
 * AutoPlay, or someone picking a song at the desk), the phone's queue is
 * rebuilt from the desktop's so the notification still tells the truth.
 *
 * YouTube and Navidrome tracks travel: a local file or an addon-only track is not
 * something the desktop can open, so those are left out of the queue sent,
 * and refused with a message when it's the one playing. Main thread.
 */
internal class PcSpeaker(
    private val localPlayer: () -> ExoPlayer?,
    /** False when the desktop is not connected any more. */
    private val send: (peer: String, message: ConnectMessage) -> Boolean,
    /** Tell the listener the track can't play on the desktop. */
    private val notPortable: (peer: String) -> Unit,
    /** Tell the listener the desktop rejected a track as unplayable, with optional reason. */
    private val onUnplayable: (peer: String, message: String?) -> Unit = { peer, _ -> notPortable(peer) },
    /** Record a track id rejected or timed out by the desktop so auto-routing does not bounce it back. */
    private val onRejectedMedia: (mediaId: String) -> Unit = {},
    /** Captures local scrobble handoff progress just before handing playback to the desktop. */
    private val captureScrobbleHandoff: (mediaId: String) -> ScrobbleHandoff? = { null },
    /** Stages (or clears) a one-shot handoff when taking playback back from the desktop. */
    private val onTakeBackHandoff: (matchIds: Set<String>, handoff: ScrobbleHandoff?) -> Unit = { _, _ -> },
    private val onChanged: () -> Unit,
) : RemoteSpeaker {

    override var sink: CastSink? = null

    /** The desktop playing, while [active]. */
    var peerId: String? = null
        private set

    override var active = false
        private set

    private val mirror = DesktopMirror()
    private val status: State? get() = mirror.state
    // ExoPlayer invokes transition and timeline listeners during queue writes.
    private var applyingReport = false
    private var statusAt = 0L
    private var wantsPlay = false
    private var loading = false
    private var requestedPositionMs = 0L
    private var requestedAt = 0L

    /** What the desktop was last told the queue is, the playing track's place marked. */
    private var sentIds: List<String> = emptyList()
    private var sentFallbacks: List<String?> = emptyList()
    private var sentWindowStart = 0
    private var pendingOutgoingHandoff: Pair<Set<String>, ScrobbleHandoff>? = null
    private var localRepeatAt = 0L
    private var localShuffleAt = 0L
    private val main = Handler(Looper.getMainLooper())
    private val loadTimeoutRunnable = Runnable {
        if (!active || !loading) return@Runnable
        val rejectedId = localPlayer()?.currentMediaItem?.mediaId
            ?: sentWindow().getOrNull(sentIndex())
        rejectedId?.let(onRejectedMedia)
        stop(resumeHere = true)
    }

    override val playWhenReady: Boolean get() = wantsPlay
    override val isPlaying: Boolean get() = active && !loading && status?.playing == true && status?.buffering != true

    override val playbackState: Int
        get() = when {
            loading -> Player.STATE_BUFFERING
            status?.ended == true -> Player.STATE_ENDED
            status?.buffering == true -> Player.STATE_BUFFERING
            else -> Player.STATE_READY
        }

    override val positionMs: Long
        get() {
            val now = SystemClock.elapsedRealtime()
            if (status == null || loading || (requestedAt != 0L && now - requestedAt < SEEK_GRACE_MS)) {
                return requestedPositionMs
            }
            return mirror.position(now, statusAt)
        }

    override val durationMs: Long get() = status?.durationMs?.takeIf { it > 0 } ?: C.TIME_UNSET

    override val deviceVolume: Int get() = ((status?.volume ?: 1f) * 100).toInt().coerceIn(0, 100)

    // ---- start / stop -----------------------------------------------------------------

    fun start(peer: String) {
        if (active && peerId == peer) return
        if (active) stop(resumeHere = false)
        val player = localPlayer() ?: return
        val item = player.currentMediaItem ?: return
        if (!isPortable(item.mediaId)) {
            notPortable(peer)
            return
        }
        peerId = peer
        active = true
        val wasPlaying = player.playWhenReady && player.playbackState != Player.STATE_ENDED
        val position = player.currentPosition.coerceAtLeast(0L)
        val handoff = captureScrobbleHandoff(item.mediaId)
        // Quiet first, then idle: a paused player keeps buffering whatever it
        // is moved to, and every move the desktop makes moves it.
        player.pause()
        player.stop()
        load(player, position, play = wasPlaying, scrobble = handoff)
        sink?.onRemoteRouteChanged()
        changed()
    }

    /**
     * The desktop is already playing music of its own: this phone becomes its
     * remote without sending anything, its queue and track taking the place of
     * the phone's, as though the phone had handed them over. Refused while the
     * phone is playing itself, since that music is the one being listened to.
     */
    fun attach(peer: String, state: State, queue: Queue?) {
        if (active) return
        val track = state.track ?: return
        if (!state.active || !isPortable(track.id)) return
        val player = localPlayer() ?: return
        val sounding = player.playWhenReady &&
            player.playbackState != Player.STATE_IDLE &&
            player.playbackState != Player.STATE_ENDED
        if (sounding) return
        val (tracks, index) = queue
            ?.takeIf { it.tracks.getOrNull(it.index)?.matches(track) == true }
            ?.let { it.tracks to it.index }
            ?: (listOf(track) to 0)
        // Set while still inactive, so this queue swap isn't taken for the
        // listener picking something to send to the desktop.
        player.pause()
        player.stop()
        QueueShuffle.acceptOrder(state.shuffle)
        player.repeatMode = Repeat.toPlayer(state.repeat)
        player.setMediaItems(tracks.map { it.toSong().toMediaItem() }, index, state.positionMs.coerceAtLeast(0L))
        peerId = peer
        active = true
        clearLoading()
        mirror.report(state)
        statusAt = SystemClock.elapsedRealtime()
        requestedAt = 0L
        wantsPlay = state.playing
        queue?.let(mirror::report)
        sentWindowStart = 0
        sentIds = tracks.map { it.id } + "@$index"
        sentFallbacks = tracks.map { it.fallbackYoutubeId }
        sink?.onRemoteRouteChanged()
        sink?.onRemotePlaybackChanged()
        changed()
    }

    /** Hands the music back to the phone at the desktop's place; [resumeHere] plays on here. */
    fun stop(resumeHere: Boolean, notifyPeer: Boolean = true) {
        if (!active) return
        val peer = peerId
        val s = status
        val wasPlaying = wantsPlay
        val wasLoading = loading
        val position = positionMs
        val takeBackHandoff: Pair<Set<String>, ScrobbleHandoff>? = if (resumeHere) {
            if (!wasLoading) {
                val track = s?.track
                val extrapolated = s?.let {
                    extrapolateScrobbleHandoff(it, statusAt, SystemClock.elapsedRealtime())
                }
                if (track != null && extrapolated != null) {
                    buildMatchIdsForTrack(track) to extrapolated
                } else {
                    null
                }
            } else {
                pendingOutgoingHandoff
            }
        } else {
            null
        }
        if (peer != null && notifyPeer) {
            // Paused first: the desktop stops on a Release only for music this
            // phone sent it, not for its own that this phone took up.
            send(peer, Control("pause"))
            send(peer, Release(stop = true))
        }
        active = false
        peerId = null
        mirror.clear()
        appliedQueue = null
        clearLoading()
        sentIds = emptyList()
        sentFallbacks = emptyList()
        localShuffleAt = 0L
        if (takeBackHandoff != null) {
            onTakeBackHandoff(takeBackHandoff.first, takeBackHandoff.second)
        } else if (resumeHere) {
            onTakeBackHandoff(emptySet(), null)
        }
        localPlayer()?.let { player ->
            val index = if (wasLoading) null else s?.track?.let { indexOf(player, it.id, it.fallbackYoutubeId) }
            if (index != null) player.seekTo(index, position) else player.seekTo(position)
            if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
            if (resumeHere && wasPlaying) player.play()
        }
        wantsPlay = false
        sink?.onRemoteRouteChanged()
        changed()
    }

    /** The desktop left the network: the music stays where it is, and this phone stops being its remote. */
    fun onPeerGone() {
        if (!active) return
        // It is not told (it can't be), and the phone does not start playing:
        // the desktop may well still be playing, out of reach.
        peerId = null
        stop(resumeHere = false)
    }

    // ---- transport ------------------------------------------------------------------

    override fun play() {
        if (!active) return
        // A load in flight already says to play: a second "play" reaching the
        // desktop mid-load toggles its pending start off again.
        if (loading && wantsPlay) return
        wantsPlay = true
        control(Control("play"))
    }

    override fun pause() {
        if (!active) return
        wantsPlay = false
        control(Control("pause"))
    }

    override fun seekTo(positionMs: Long) {
        if (!active) return
        requestedPositionMs = positionMs.coerceAtLeast(0L)
        requestedAt = SystemClock.elapsedRealtime()
        control(Control("seek", positionMs = requestedPositionMs))
    }

    override fun setVolume(fraction: Float) {
        if (!active) return
        control(Control("volume", volume = fraction.coerceIn(0f, 1f)))
    }

    override fun restoreQueueCurrent(item: MediaItem?, positionMs: Long, playWhenReady: Boolean): Boolean {
        if (!active) return false
        val player = localPlayer() ?: return false
        if (item == null) {
            wantsPlay = false
            control(Control("stop"))
            return true
        }
        if (player.currentMediaItem !== item) return false
        load(player, positionMs.coerceAtLeast(0L), playWhenReady)
        return true
    }

    // ---- the phone's player moved ------------------------------------------------------

    override fun onLocalTransition(item: MediaItem?, reason: Int) {
        if (!active || applyingReport || item == null) return
        if (status?.track?.let { matchesLocalId(it, item.mediaId) } == true && !loading) {
            // The desktop moved first. Never echo that movement as an edit.
            return
        }
        val player = localPlayer() ?: return
        if (!isPortable(item.mediaId)) {
            notPortable(peerId.orEmpty())
            player.seekToNextMediaItem()
            return
        }
        val window = sentWindow()
        val mappedId = connectTrackIdFor(item.mediaId)
        val occurrence = player.currentMediaItemIndex - sentWindowStart
        val at = occurrence.takeIf { window.getOrNull(it) == mappedId || window.getOrNull(it) == item.mediaId }
            ?: window.indexOf(mappedId).takeIf { it >= 0 } ?: window.indexOf(item.mediaId)
        // A new queue (a song tapped in a list) is loaded whole: the desktop's
        // queue is still the old one, so a jump to a track it doesn't hold
        // would leave it playing what it was.
        val newQueue = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        if (at >= 0 && !loading && !newQueue) {
            requestedPositionMs = 0L
            requestedAt = SystemClock.elapsedRealtime()
            control(Control("jump", id = window[at], index = at))
        } else {
            load(player, 0L, play = wantsPlay || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        }
    }

    override fun onLocalQueueChanged() {
        if (!active || applyingReport || loading) return
        // Shuffle pressed here: the desktop shows it, and the new order follows as a Queue.
        val shuffle = QueueShuffle.enabled.value
        if (status != null && status?.shuffle != shuffle && !loading) {
            localShuffleAt = SystemClock.elapsedRealtime()
            status?.copy(shuffle = shuffle)?.let(mirror::report)
            control(Control("shuffle", shuffle = shuffle))
        }
        // The playing track itself changed with the queue (a song tapped in a
        // list): the transition that follows loads it, queue and all. Sent
        // now, the desktop would drop this queue as not matching what it plays.
        val current = localPlayer()?.currentMediaItem?.mediaId
        val desktops = sentWindow().getOrNull(sentIndex())
        if (current != null && desktops != null && current != desktops && connectTrackIdFor(current) != desktops) return
        sendQueue()
    }

    override fun onLocalRepeatChanged(repeatMode: Int) {
        if (!active) return
        // Echo of a mode taken from the desk: nothing to send back.
        if (status?.repeat == Repeat.fromPlayer(repeatMode)) return
        localRepeatAt = SystemClock.elapsedRealtime()
        control(Control("repeat", repeat = Repeat.fromPlayer(repeatMode)))
    }

    override fun onLocalStartedPlaying(player: Player) {
        if (!active) return
        player.pause()
        play()
    }

    // ---- the desktop moved -----------------------------------------------------------------

    fun onState(state: State) {
        if (!active) return
        val volumeChanged = status?.volume != state.volume
        mirror.report(state)
        statusAt = SystemClock.elapsedRealtime()
        requestedAt = 0L
        val stateTrack = state.track
        if (loading && state.active && stateTrack != null &&
            matchesSentTrack(
                incoming = stateTrack,
                expectedId = sentWindow().getOrNull(sentIndex()),
                expectedFallbackId = sentFallbacks.getOrNull(sentIndex()),
            )
        ) {
            clearLoading()
        }
        if (!loading) wantsPlay = state.playing
        if (!state.active && !loading) {
            // The desktop stopped being the speaker by itself (its listener
            // took over there, or sent the music elsewhere).
            wantsPlay = false
        }
        val player = localPlayer()
        // Repeat set at the desk shows here too. Not for a moment after it was
        // changed here: a report already on its way would still carry the old
        // mode and switch it straight back.
        //
        val settled = SystemClock.elapsedRealtime() - localRepeatAt > SETTINGS_GRACE_MS
        if (!loading && player != null && settled) {
            val repeat = Repeat.toPlayer(state.repeat)
            if (player.repeatMode != repeat) player.repeatMode = repeat
        }
        if (!loading && state.active && player != null && stateTrack != null) {
            if (state.shuffle != QueueShuffle.enabled.value &&
                SystemClock.elapsedRealtime() - localShuffleAt > SETTINGS_GRACE_MS
            ) QueueShuffle.acceptOrder(state.shuffle)
            reconcile(player, stateTrack)
        }
        sink?.onRemotePlaybackChanged()
        if (volumeChanged) sink?.onRemoteVolumeChanged()
        changed()
    }

    fun onQueue(queue: Queue) {
        if (!active) return
        mirror.report(queue)
        val player = localPlayer() ?: return
        if (loading || mirror.matchingQueue() == null) return
        reconcile(player, status?.track ?: return)
        sink?.onRemotePlaybackChanged()
    }

    /** Either frame can arrive first. A desktop seek only moves our clock.
     * A new song immediately replaces stale metadata, then its queue fills in. */
    private fun reconcile(player: ExoPlayer, current: ConnectTrack) {
        val queue = mirror.matchingQueue()
        val same = matchesLocalId(current, player.currentMediaItem?.mediaId)
        if (queue == null && same) return
        // Most reports are just a clock tick. Compare the queue once per frame.
        if (same && queue === appliedQueue) return
        applyingReport = true
        try {
            if (queue == null) {
                val at = indexOf(player, current.id, current.fallbackYoutubeId)
                if (at != null) player.seekTo(at, positionMs)
                else player.setMediaItems(listOf(current.toSong().toMediaItem()), 0, positionMs)
            } else {
                val matches = player.mediaItemCount == queue.tracks.size &&
                    queue.tracks.indices.all { matchesLocalId(queue.tracks[it], player.getMediaItemAt(it).mediaId) }
                if (!matches) {
                    player.setMediaItems(queue.tracks.map { it.toSong().toMediaItem() }, queue.index, positionMs)
                } else if (player.currentMediaItemIndex != queue.index) {
                    player.seekTo(queue.index, positionMs)
                }
                sentWindowStart = 0
                sentIds = queue.tracks.map { it.id } + "@${queue.index}"
                sentFallbacks = queue.tracks.map { it.fallbackYoutubeId }
            }
            appliedQueue = queue
        } finally {
            applyingReport = false
        }
    }

    private var appliedQueue: Queue? = null

    fun onError(error: ConnectError) {
        if (!active) return
        if (error.code == "unplayable") {
            val peer = peerId.orEmpty()
            val rejectedId = localPlayer()?.currentMediaItem?.mediaId
                ?: sentWindow().getOrNull(sentIndex())
            rejectedId?.let(onRejectedMedia)
            main.removeCallbacks(loadTimeoutRunnable)
            onUnplayable(peer, error.message?.takeIf { it.isNotBlank() })
            stop(resumeHere = true)
        }
    }

    // ---- sending --------------------------------------------------------------------------

    private fun load(
        player: Player,
        positionMs: Long,
        play: Boolean,
        scrobble: ScrobbleHandoff? = null,
    ) {
        val peer = peerId ?: return
        val (tracks, index) = window(player)
        if (tracks.isEmpty() || index < 0) return
        wantsPlay = play
        loading = true
        pendingOutgoingHandoff = scrobble?.let { buildMatchIdsForTrack(tracks[index]) to it }
        appliedQueue = null
        mirror.clear()
        scheduleLoadTimeout()
        requestedPositionMs = positionMs
        requestedAt = SystemClock.elapsedRealtime()
        sentIds = tracks.map { it.id } + "@$index"
        sentFallbacks = tracks.map { it.fallbackYoutubeId }
        val sent = send(
            peer,
            Load(
                tracks = tracks,
                index = index,
                positionMs = positionMs,
                playing = play,
                repeat = Repeat.fromPlayer(player.repeatMode),
                shuffle = QueueShuffle.enabled.value,
                scrobble = scrobble,
            ),
        )
        if (!sent) stop(resumeHere = false)
        changed()
    }

    private fun sendQueue() {
        if (applyingReport || loading) return
        val peer = peerId ?: return
        val player = localPlayer() ?: return
        val (tracks, index) = window(player)
        if (index < 0) return
        val ids = tracks.map { it.id } + "@$index"
        if (ids == sentIds) return
        sentIds = ids
        sentFallbacks = tracks.map { it.fallbackYoutubeId }
        send(peer, Queue(tracks, index, edit = true))
    }

    private fun control(control: Control) {
        val peer = peerId ?: return
        if (!send(peer, control)) stop(resumeHere = false)
        changed()
    }

    /** The phone's queue around the playing track, the tracks the desktop can play, and the playing one's place. */
    private fun window(player: Player): kotlin.Pair<List<ConnectTrack>, Int> {
        val count = player.mediaItemCount
        val current = player.currentMediaItemIndex
        if (count == 0 || current !in 0 until count) return emptyList<ConnectTrack>() to -1
        val start = (current - ConnectProtocol.QUEUE_BEHIND).coerceAtLeast(0)
        sentWindowStart = start
        val end = (current + ConnectProtocol.QUEUE_AHEAD).coerceAtMost(count - 1)
        val tracks = ArrayList<ConnectTrack>()
        var index = -1
        for (i in start..end) {
            val item = player.getMediaItemAt(i)
            if (!isPortable(item.mediaId)) continue
            if (i == current) index = tracks.size
            tracks += item.toSong().toConnect()
        }
        return tracks to index
    }

    private fun sentWindow(): List<String> = sentIds.dropLast(1)

    private fun sentIndex(): Int = sentIds.lastOrNull()?.removePrefix("@")?.toIntOrNull() ?: -1

    private fun connectTrackIdFor(mediaId: String): String {
        if (NavidromeIndex.isNavidromeKey(mediaId) || isAppleTrackId(mediaId)) return mediaId
        if (NavidromeProbe.status.value.state != ProbeState.ONLINE) return mediaId
        return NavidromePlaybackBridge.matchedSongId(mediaId)?.let(NavidromeIndex::trackKey) ?: mediaId
    }

    private fun matchesLocalId(track: ConnectTrack, mediaId: String?): Boolean {
        if (mediaId == null) return false
        if (mediaId == track.id) return true
        if (track.fallbackYoutubeId != null && mediaId == track.fallbackYoutubeId) return true
        if (isAppleTrackId(mediaId) && ApplePlaybackBridge.fallbackYoutubeId(mediaId) == track.id) return true
        if (NavidromeIndex.isNavidromeKey(mediaId) && NavidromePlaybackBridge.fallbackYoutubeId(mediaId) == track.id) return true
        if (NavidromePlaybackBridge.matchedSongId(mediaId)?.let(NavidromeIndex::trackKey) == track.id) return true
        return false
    }

    private fun matchesSentTrack(
        incoming: ConnectTrack,
        expectedId: String?,
        expectedFallbackId: String?,
    ): Boolean {
        if (expectedId == null) return false
        if (incoming.id == expectedId) return true
        if (expectedFallbackId != null && incoming.id == expectedFallbackId) return true
        if (incoming.fallbackYoutubeId != null && incoming.fallbackYoutubeId == expectedId) return true
        if (expectedFallbackId != null && incoming.fallbackYoutubeId == expectedFallbackId) return true
        return false
    }

    private fun scheduleLoadTimeout() {
        main.removeCallbacks(loadTimeoutRunnable)
        main.postDelayed(loadTimeoutRunnable, LOAD_TIMEOUT_MS)
    }

    private fun clearLoading() {
        loading = false
        pendingOutgoingHandoff = null
        main.removeCallbacks(loadTimeoutRunnable)
    }

    private fun buildMatchIdsForTrack(track: ConnectTrack): Set<String> = buildSet {
        addAll(connectTrackMatchIds(track))
        if (NavidromeIndex.isNavidromeKey(track.id)) {
            NavidromePlaybackBridge.fallbackYoutubeId(track.id)?.let(::add)
        } else if (isAppleTrackId(track.id)) {
            ApplePlaybackBridge.fallbackYoutubeId(track.id)?.let(::add)
        } else {
            NavidromePlaybackBridge.matchedSongId(track.id)?.let(NavidromeIndex::trackKey)?.let(::add)
        }
    }

    private fun indexOf(player: Player, mediaId: String, fallbackMediaId: String? = null): Int? {
        val from = player.currentMediaItemIndex.coerceAtLeast(0)
        val matches: (Int) -> Boolean = { idx ->
            val id = player.getMediaItemAt(idx).mediaId
            id == mediaId ||
                (fallbackMediaId != null && id == fallbackMediaId) ||
                (isAppleTrackId(id) && ApplePlaybackBridge.fallbackYoutubeId(id) == mediaId) ||
                (NavidromeIndex.isNavidromeKey(id) && NavidromePlaybackBridge.fallbackYoutubeId(id) == mediaId)
        }
        return (from until player.mediaItemCount).firstOrNull(matches)
            ?: (0 until from).firstOrNull(matches)
    }

    private fun changed() = onChanged()

    private companion object {
        const val SEEK_GRACE_MS = 1_500L

        /** How long a repeat change made here outranks the desk's reports. */
        const val SETTINGS_GRACE_MS = 3_000L

        /** Maximum wait for the desktop peer to confirm a handoff load. */
        const val LOAD_TIMEOUT_MS = 12_000L
    }
}
