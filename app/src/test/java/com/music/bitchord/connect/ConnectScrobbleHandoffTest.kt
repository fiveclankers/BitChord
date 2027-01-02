package com.music.bitchord.connect

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.scrobbling.PlaybackScrobbleTracker
import com.music.bitchord.data.scrobbling.ScrobbleConfig
import com.music.bitchord.data.scrobbling.ScrobbleHandoffState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for Connect wire compatibility and end-to-end cross-device
 * scrobble handoff (transfer via [Load] and take-back via [State] extrapolation).
 */
class ConnectScrobbleHandoffTest {

    private fun song(id: String = "dQw4w9WgXcQ", durationText: String = "4:00") = Song(
        videoId = id,
        title = "Track",
        artist = "Artist",
        thumbnailUrl = null,
        albumName = "Album",
        durationText = durationText,
    )

    private fun config(
        lastFm: Boolean = true,
        listenBrainz: Boolean = true,
        resonance: Boolean = false,
    ) = ScrobbleConfig(
        scrobblingAvailable = true,
        lastFmEnabled = lastFm,
        lastFmNowPlaying = lastFm,
        listenBrainzEnabled = listenBrainz,
        resonanceEnabled = resonance,
    )

    @Test
    fun `legacy state and load frames without scrobble decode cleanly and omit null on encode`() {
        val legacyState = """{"t":"state","active":true,"playing":true,"positionMs":42000,"durationMs":240000}"""
        val decodedState = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), legacyState) as State
        assertNull(decodedState.scrobble)

        val encodedState = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), decodedState)
        assertFalse(encodedState.contains("\"scrobble\""))

        val legacyLoad = """{"t":"load","tracks":[{"id":"dQw4w9WgXcQ","title":"Track"}],"index":0,"positionMs":42000,"playing":true}"""
        val decodedLoad = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), legacyLoad) as Load
        assertNull(decodedLoad.scrobble)

        val encodedLoad = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), decodedLoad)
        assertFalse(encodedLoad.contains("\"scrobble\""))
    }

    @Test
    fun `scrobble handoff round trips on state and load with Sonora camelCase keys`() {
        val handoff = ScrobbleHandoff(
            listenedMs = 84_000L,
            startedAtMs = 1_700_000_000_000L,
            credited = listOf("lastfm", "navidrome"),
        )
        val load = Load(
            tracks = listOf(ConnectTrack(id = "dQw4w9WgXcQ", title = "Track", artist = "Artist")),
            index = 0,
            positionMs = 84_000L,
            playing = true,
            scrobble = handoff,
        )
        val loadJson = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), load)
        assertTrue(loadJson.contains("\"scrobble\""))
        assertTrue(loadJson.contains("\"listenedMs\":84000"))
        assertTrue(loadJson.contains("\"startedAtMs\":1700000000000"))
        assertTrue(loadJson.contains("\"credited\":[\"lastfm\",\"navidrome\"]"))
        val roundTrippedLoad = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), loadJson) as Load
        assertEquals(handoff, roundTrippedLoad.scrobble)

        val state = State(
            active = true,
            playing = true,
            track = ConnectTrack(id = "dQw4w9WgXcQ", title = "Track", artist = "Artist"),
            positionMs = 84_000L,
            durationMs = 240_000L,
            scrobble = handoff,
        )
        val stateJson = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), state)
        val roundTrippedState = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), stateJson) as State
        assertEquals(handoff, roundTrippedState.scrobble)
    }

    @Test
    fun `extrapolateScrobbleHandoff advances only while actively playing and clamps to duration`() {
        val base = ScrobbleHandoff(
            listenedMs = 60_000L,
            startedAtMs = 1_700_000_000_000L,
            credited = listOf("lastfm"),
        )
        val playing = State(
            active = true,
            playing = true,
            buffering = false,
            ended = false,
            positionMs = 60_000L,
            durationMs = 100_000L,
            scrobble = base,
        )
        assertEquals(85_000L, extrapolateScrobbleHandoff(playing, receivedAtMs = 1_000L, nowMs = 26_000L)?.listenedMs)
        assertEquals(100_000L, extrapolateScrobbleHandoff(playing, receivedAtMs = 1_000L, nowMs = 80_000L)?.listenedMs)
        assertEquals(60_000L, extrapolateScrobbleHandoff(playing.copy(playing = false), 1_000L, 26_000L)?.listenedMs)
        assertEquals(60_000L, extrapolateScrobbleHandoff(playing.copy(buffering = true), 1_000L, 26_000L)?.listenedMs)
        assertEquals(60_000L, extrapolateScrobbleHandoff(playing.copy(ended = true), 1_000L, 26_000L)?.listenedMs)
        assertNull(extrapolateScrobbleHandoff(playing.copy(scrobble = null), 1_000L, 26_000L))
    }

    @Test
    fun `end to end transfer and take back preserve 35 plus 35 listen and prevent long track duplication`() {
        var phoneElapsed = 0L
        var phoneWall = 1_700_000_000_000L
        val phone = PlaybackScrobbleTracker({ phoneElapsed }, { phoneWall })

        var deskElapsed = 0L
        var deskWall = 1_700_000_000_000L
        val desktop = PlaybackScrobbleTracker({ deskElapsed }, { deskWall })

        val track = song("dQw4w9WgXcQ", durationText = "4:00") // 240s -> 50% = 120s
        val cfg = config(lastFm = true, listenBrainz = true)

        // 1. Phone plays 35% (84s), exports handoff on Load, then mirrors desktop.
        phone.onTrackChanged(track, 240_000L, true, 0L, false, false, null, cfg)
        phoneElapsed += 84_000L
        phoneWall += 84_000L
        deskWall = phoneWall
        val exportedFromPhone = phone.exportHandoff(expectedMediaId = track.videoId)
        assertNotNull(exportedFromPhone)
        assertEquals(84_000L, exportedFromPhone!!.listenedMs)
        assertTrue(exportedFromPhone.credited.isEmpty())

        val loadWire = ConnectProtocol.json.encodeToString(
            ConnectMessage.serializer(),
            Load(
                tracks = listOf(ConnectTrack(id = track.videoId, title = track.title, artist = track.artist)),
                index = 0,
                positionMs = 84_000L,
                playing = true,
                scrobble = ScrobbleHandoff(
                    listenedMs = exportedFromPhone.listenedMs,
                    startedAtMs = exportedFromPhone.startedAtMs,
                    credited = exportedFromPhone.credited,
                ),
            ),
        )
        phone.onRemoteOwnershipChanged(remoteActive = true)

        // 2. Desktop receives Load, plays 15% (36s -> total 120s), submits once, then publishes State.
        val decodedLoad = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), loadWire) as Load
        desktop.stageHandoff(
            connectTrackMatchIds(decodedLoad.tracks[decodedLoad.index]),
            decodedLoad.scrobble?.let { ScrobbleHandoffState(it.listenedMs, it.startedAtMs, it.credited) },
        )
        desktop.onTrackChanged(track, 240_000L, true, 84_000L, false, false, null, cfg)
        deskElapsed += 36_000L
        deskWall += 36_000L
        val deskEarned = desktop.onTick(240_000L, false, null, cfg)
        assertEquals(1_700_000_000_000L, deskEarned.submitLastFm?.startedWallMs)
        assertEquals(1_700_000_000_000L, deskEarned.submitListenBrainz?.startedWallMs)

        // Desktop plays 20s more (140s total) and sends State; phone takes back 10s after receiving State.
        val deskExport = desktop.exportHandoff(expectedMediaId = track.videoId)!!
        val deskStateWire = ConnectProtocol.json.encodeToString(
            ConnectMessage.serializer(),
            State(
                active = true,
                playing = true,
                track = ConnectTrack(id = track.videoId, title = track.title, artist = track.artist),
                positionMs = 120_000L,
                durationMs = 240_000L,
                scrobble = ScrobbleHandoff(deskExport.listenedMs, deskExport.startedAtMs, deskExport.credited),
            ),
        )
        val decodedState = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), deskStateWire) as State
        val extrapolated = extrapolateScrobbleHandoff(decodedState, receivedAtMs = 10_000L, nowMs = 20_000L)!!
        assertEquals(130_000L, extrapolated.listenedMs)
        assertTrue(extrapolated.credited.contains("lastfm"))
        assertTrue(extrapolated.credited.contains("listenbrainz"))

        // 3. Phone takes playback back and plays remaining 110s -> ZERO duplicate scrobbles!
        phone.onRemoteOwnershipChanged(remoteActive = false)
        phone.stageHandoff(
            connectTrackMatchIds(decodedState.track!!),
            ScrobbleHandoffState(extrapolated.listenedMs, extrapolated.startedAtMs, extrapolated.credited),
        )
        val phoneResumed = phone.onIsPlayingChanged(true, track, 240_000L, 130_000L, false, null, cfg)
        assertNull(phoneResumed.submitLastFm)
        assertNull(phoneResumed.submitListenBrainz)

        phoneElapsed += 110_000L
        phoneWall += 110_000L
        val phoneEnd = phone.onPlaybackEnded(240_000L, false, cfg)
        assertNull(phoneEnd.submitLastFm)
        assertNull(phoneEnd.submitListenBrainz)
    }

    @Test
    fun desktopEvidenceIsIndependentOfTrackIdentityAndOptionalForOldPeers() {
        val frame = """{"t":"state","active":true,"playing":true,"track":{"id":"navidrome:77","title":"Test"},"source":"YouTube","quality":"Opus"}"""
        val state = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), frame) as State
        assertEquals("YouTube", state.source)
        assertEquals("Opus", state.quality)
        val legacy = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(),
            """{"t":"state","active":true,"playing":true}""") as State
        assertNull(legacy.quality)
        assertNull(legacy.source)
    }
}
