package com.music.bitchord.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopMirrorTest {
    private val one = ConnectTrack("song0000001", "First")
    private val two = ConnectTrack("song0000002", "Second")
    private val three = ConnectTrack("song0000003", "Third")

    @Test fun seeksAndTwoDesktopSelectionsOnOneConnection() {
        val mirror = DesktopMirror()
        val songs = listOf(one, two, three)
        fun state(track: ConnectTrack, at: Long) =
            State(active = true, playing = true, track = track, positionMs = at, durationMs = 180000)
        mirror.report(Queue(songs, 0))
        mirror.report(state(one, 1000))
        assertEquals(1500L, mirror.position(500, 0))
        mirror.report(state(one, 90000))
        assertEquals(90000L, mirror.position(500, 500))
        mirror.report(state(one, 1234).copy(playing = false))
        assertEquals(1234L, mirror.position(5000, 1000))

        // New song first. The old queue must never select the first song again.
        mirror.report(state(two, 0))
        assertNull(mirror.matchingQueue())
        assertEquals(two, mirror.state?.track)
        mirror.report(Queue(songs, 1))
        assertEquals(1, mirror.matchingQueue()?.index)

        // Queue first. The next state must consume it without waiting for another queue.
        mirror.report(Queue(songs, 2))
        assertNull(mirror.matchingQueue())
        mirror.report(state(three, 5000))
        assertEquals(2, mirror.matchingQueue()?.index)
        assertEquals(5100L, mirror.position(200, 100))
    }

    @Test fun invalidFramesAndDuplicateSongsDoNotMoveTheCursor() {
        val mirror = DesktopMirror()
        mirror.report(State(true, true, track = one, buffering = true, positionMs = 3200))
        val songs = listOf(one, two, one)
        mirror.report(Queue(songs, 2))
        mirror.report(Queue(songs, -1))
        mirror.report(Queue(songs, 3))
        mirror.report(Queue(songs, 0, edit = true))
        assertEquals(2, mirror.matchingQueue()?.index)
        assertEquals(3200L, mirror.position(9000, 0))
        mirror.clear()
        assertNull(mirror.matchingQueue())
        assertEquals(0L, mirror.position(9000, 0))
    }

    @Test fun controlsDuringHandoffPreserveTrackBoundaries() {
        val pending = IncomingQueue("pc")
        pending.defer(Control("seek", positionMs = 1000))
        pending.defer(Control("seek", positionMs = 2500))
        pending.defer(Control("next"))
        pending.defer(Control("sync"))
        pending.defer(Control("seek", positionMs = 4000))
        pending.defer(Control("pause"))
        assertEquals(2500L, pending.initialPosition(0))
        assertEquals(1250L, pending.initialPosition(1250))
        val applied = mutableListOf<Control>()
        pending.applyControls { applied += it }
        pending.applyControls { applied += it }
        assertEquals(listOf("next", "seek", "pause"), applied.map { it.action })
        assertEquals(listOf(4000L), applied.mapNotNull { it.positionMs })
    }

    @Test fun readsSonoraFramesWithProviderFallbackAndOldQueueDefaults() {
        val mirror = DesktopMirror()
        fun parse(text: String) = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), text)
        mirror.report(parse("""{"t":"queue","index":0,"tracks":[{"id":"song0000001","title":"First"}]}""") as Queue)
        mirror.report(parse("""{"t":"state","active":true,"playing":true,"positionMs":8200,"track":{"id":"navidrome:42","fallbackYoutubeId":"song0000001","title":"First"}}""") as State)
        assertEquals(0, mirror.matchingQueue()?.index)
        assertEquals(8200L, mirror.position(100, 100))
        val seek = parse("""{"t":"control","action":"seek","positionMs":90000}""") as Control
        assertEquals(90000L, seek.positionMs)
    }

    @Test fun desktopDurationFallsBackToTrackAndQueueAndTicksToLimit() {
        val mirror = DesktopMirror()
        val withTrackDuration = one.copy(durationMs = 213_000L)
        mirror.report(State(active = true, playing = true, track = withTrackDuration, positionMs = 41_000L, durationMs = 0L))
        assertEquals(213_000L, mirror.durationMs())
        assertEquals(43_500L, mirror.position(now = 12_500L, receivedAt = 10_000L))
        assertEquals(213_000L, mirror.position(now = 500_000L, receivedAt = 10_000L))

        // When both State.durationMs and State.track.durationMs are missing, fall back to matching Queue row.
        val queueOnlyDuration = DesktopMirror()
        queueOnlyDuration.report(Queue(tracks = listOf(one.copy(durationMs = 195_000L)), index = 0))
        queueOnlyDuration.report(State(active = true, playing = true, track = one, positionMs = 10_000L, durationMs = 0L))
        assertEquals(195_000L, queueOnlyDuration.durationMs())

        // Explicit State.durationMs takes precedence and NaN rate never breaks ticking.
        mirror.report(State(active = true, playing = true, track = withTrackDuration, positionMs = 41_000L, durationMs = 180_000L, rate = Float.NaN))
        assertEquals(180_000L, mirror.durationMs())
        assertEquals(42_000L, mirror.position(now = 11_000L, receivedAt = 10_000L))
    }

    @Test fun seekGraceHoldsTargetAgainstStaleTicksUntilConfirmedOrTrackChanges() {
        val mirror = DesktopMirror()
        val playing = State(active = true, playing = true, track = one, positionMs = 60_000L, durationMs = 180_000L)
        mirror.report(playing, now = 10_000L)

        // User seeks to 120s (and an over-end seek clamps to duration).
        mirror.requestSeek(positionMs = 120_000L, now = 10_100L)
        assertEquals(120_000L, mirror.effectivePosition(now = 10_120L, receivedAt = 10_000L, loading = false))

        // A stale in-flight 500ms tick from desktop still near 60s must not snap the scrubber back.
        mirror.report(playing.copy(positionMs = 60_500L), now = 10_200L)
        assertEquals(120_000L, mirror.effectivePosition(now = 10_250L, receivedAt = 10_200L, loading = false))

        // Once desktop confirms near the requested target, seek settles and ticks live from desktop.
        mirror.report(playing.copy(positionMs = 120_200L), now = 10_400L)
        assertEquals(0L, mirror.requestedAt)
        assertEquals(120_700L, mirror.effectivePosition(now = 10_900L, receivedAt = 10_400L, loading = false))

        // Track change clears any pending seek immediately.
        mirror.requestSeek(positionMs = 90_000L, now = 20_000L)
        mirror.report(playing.copy(track = two, positionMs = 0L), now = 20_100L)
        assertEquals(0L, mirror.requestedAt)
        assertEquals(0L, mirror.effectivePosition(now = 20_100L, receivedAt = 20_100L, loading = false))

        // Seeking past duration clamps to track duration.
        mirror.requestSeek(positionMs = 999_000L, now = 30_000L)
        assertEquals(180_000L, mirror.requestedPositionMs)
    }

    @Test fun coldStartAndReconnectPolicyFollowsIdlePhoneWithoutStompingLocalPlayback() {
        val playingPc = State(active = true, playing = true, track = one, positionMs = 41_000L, durationMs = 180_000L)
        val pausedPc = playingPc.copy(playing = false)

        // Cold start: paired PC already playing while phone is idle -> automatically mirrors without moving audio.
        assertTrue(
            ConnectSessionPolicy.shouldAutoFollowOnState(
                peerId = "pc-1",
                before = null,
                incoming = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = null,
                independentMode = false,
                suppressedPeerId = null,
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )
        assertTrue(
            ConnectSessionPolicy.shouldAutoFollowOnColdStart(
                peerId = "pc-1",
                state = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = null,
                independentMode = false,
                suppressedPeerId = null,
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )

        // Trackless initial state followed by real track still triggers auto-follow.
        val trackless = playingPc.copy(track = null)
        assertFalse(ConnectSessionPolicy.isFollowableDesktopState(trackless))
        assertTrue(
            ConnectSessionPolicy.shouldAutoFollowOnState(
                peerId = "pc-1",
                before = trackless,
                incoming = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = null,
                independentMode = false,
                suppressedPeerId = null,
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )

        // Active local playback on phone is NEVER stomped on cold start, live updates, or reconnect.
        assertFalse(
            ConnectSessionPolicy.shouldAutoFollowOnState(
                peerId = "pc-1",
                before = null,
                incoming = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = "pc-1",
                independentMode = false,
                suppressedPeerId = null,
                localPlaybackActive = true,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )

        // Reconnect recovers even a paused desktop when phone stayed idle.
        assertTrue(
            ConnectSessionPolicy.shouldAutoFollowOnState(
                peerId = "pc-1",
                before = null,
                incoming = pausedPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = "pc-1",
                independentMode = false,
                suppressedPeerId = null,
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )

        // Post-transfer suppression prevents an in-flight desktop playing frame from bouncing back.
        assertFalse(
            ConnectSessionPolicy.shouldAutoFollowOnState(
                peerId = "pc-1",
                before = null,
                incoming = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = null,
                independentMode = false,
                suppressedPeerId = "pc-1",
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )
    }

    @Test fun independentModeBlocksAutoFollowSerializesWireFlagAndDevicePickerSeparatesRejoinAndTransfer() {
        val playingPc = State(active = true, playing = true, track = one, positionMs = 41_000L, durationMs = 180_000L)
        val pausedPc = playingPc.copy(playing = false)
        val idlePc = State(active = false, playing = false, track = null)

        // Explicit independent mode blocks auto-follow on new playback, cold start, and reconnect.
        assertFalse(
            ConnectSessionPolicy.shouldAutoFollowOnState(
                peerId = "pc-1",
                before = null,
                incoming = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = "pc-1",
                independentMode = true,
                suppressedPeerId = null,
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )
        assertFalse(
            ConnectSessionPolicy.shouldAutoFollowOnColdStart(
                peerId = "pc-1",
                state = playingPc,
                activeSpeakerPeerId = null,
                disconnectedSpeakerPeerId = "pc-1",
                independentMode = true,
                suppressedPeerId = null,
                localPlaybackActive = false,
                otherRemoteActive = false,
                incomingLoadActive = false,
            ),
        )

        // Wire State carries independent=true when phone is playing separately and defaults false on legacy JSON.
        val independentState = State(active = true, playing = true, track = two, independent = true)
        val encoded = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), independentState)
        assertTrue(encoded.contains("\"independent\":true"))
        val decoded = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), encoded) as State
        assertTrue(decoded.independent)
        val legacy = ConnectProtocol.json.decodeFromString(
            ConnectMessage.serializer(),
            """{"t":"state","active":true,"playing":true}""",
        ) as State
        assertFalse(legacy.independent)

        // Device picker: active PC rejoins without stomping; idle PC transfers phone's track.
        assertEquals(
            PeerTapAction.NONE,
            ConnectSessionPolicy.resolvePeerTapAction(isCurrentSpeaker = true, peerState = playingPc, phoneHasTrack = true),
        )
        assertEquals(
            PeerTapAction.FOLLOW_REMOTE,
            ConnectSessionPolicy.resolvePeerTapAction(isCurrentSpeaker = false, peerState = playingPc, phoneHasTrack = true),
        )
        assertEquals(
            PeerTapAction.FOLLOW_REMOTE,
            ConnectSessionPolicy.resolvePeerTapAction(isCurrentSpeaker = false, peerState = pausedPc, phoneHasTrack = true),
        )
        assertEquals(
            PeerTapAction.TRANSFER_TO_PEER,
            ConnectSessionPolicy.resolvePeerTapAction(isCurrentSpeaker = false, peerState = idlePc, phoneHasTrack = true),
        )
        assertEquals(
            PeerTapAction.NONE,
            ConnectSessionPolicy.resolvePeerTapAction(isCurrentSpeaker = false, peerState = idlePc, phoneHasTrack = false),
        )
    }
}
