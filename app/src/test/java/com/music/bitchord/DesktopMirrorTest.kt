package com.music.bitchord.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
