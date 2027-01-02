package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.scrobbling.PlaybackScrobbleTracker
import com.music.bitchord.data.scrobbling.ScrobbleConfig
import com.music.bitchord.data.scrobbling.ScrobbleHandoffState
import com.music.bitchord.data.scrobbling.ScrobbleManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for double-scrobble prevention across playback ownership,
 * remote mirroring, seeking, transfer/handoff, legitimate repeat listens,
 * version swaps, and Navidrome server + direct scrobbling coordination.
 */
class PlaybackScrobbleTrackerTest {

    private fun song(
        id: String = "yt_abc12345678",
        title: String = "Test Track",
        artist: String = "Test Artist",
        durationText: String? = "4:00",
    ) = Song(
        videoId = id,
        title = title,
        artist = artist,
        thumbnailUrl = null,
        albumName = "Test Album",
        durationText = durationText,
    )

    private fun allEnabled(
        navidromeExternal: Boolean = false,
        navidromeOnline: Boolean = true,
        navidromeEnabled: Boolean = true,
    ) = ScrobbleConfig(
        scrobblingAvailable = true,
        lastFmEnabled = true,
        lastFmNowPlaying = true,
        lastFmMinDurationSec = 30,
        lastFmDelayPercent = 0.5f,
        lastFmDelaySeconds = 180,
        listenBrainzEnabled = true,
        resonanceEnabled = true,
        resonanceThresholdPercent = 50,
        navidromeEnabled = navidromeEnabled,
        navidromeOnline = navidromeOnline,
        navidromeServerScrobblesExternally = navidromeExternal,
    )

    @Test
    fun `remote mirror suppresses now playing and finished submissions`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        val start = tracker.onTrackChanged(
            song = track,
            durationMs = 240_000L,
            isPlaying = true,
            positionMs = 0L,
            previousEnded = false,
            remoteActive = true,
            navidromeSongId = "nd-1",
            config = cfg,
        )
        assertFalse(start.hasAnyWork)

        elapsed += 200_000L
        wall += 200_000L
        val tick = tracker.onTick(240_000L, remoteActive = true, navidromeSongId = "nd-1", config = cfg)
        assertFalse(tick.hasAnyWork)

        val end = tracker.onPlaybackEnded(240_000L, remoteActive = true, config = cfg)
        assertFalse(end.hasAnyWork)

        val destroy = tracker.onServiceDestroy(240_000L, remoteActive = true, config = cfg)
        assertFalse(destroy.hasAnyWork)
    }

    @Test
    fun `handoff to remote clears local state so stale progress cannot double scrobble`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        // Local plays 100s of a 240s track (under 120s threshold).
        tracker.onIsPlayingChanged(
            isPlaying = true,
            song = track,
            durationMs = 240_000L,
            positionMs = 0L,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
        )
        elapsed += 100_000L
        wall += 100_000L

        // Hand off to desktop speaker: local play must be cleared immediately.
        tracker.onRemoteOwnershipChanged(remoteActive = true)
        assertNull(tracker.currentPlayId)
        assertEquals(0L, tracker.activeListenedMs())

        // Destroying service while desktop owns playback submits nothing.
        val destroyWhileRemote = tracker.onServiceDestroy(240_000L, remoteActive = true, config = cfg)
        assertFalse(destroyWhileRemote.hasAnyWork)

        // Desktop later transfers back at 200s (only 40s left): phone plays remaining 40s.
        tracker.onRemoteOwnershipChanged(remoteActive = false)
        tracker.onIsPlayingChanged(
            isPlaying = true,
            song = track,
            durationMs = 240_000L,
            positionMs = 200_000L,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
        )
        elapsed += 40_000L
        wall += 40_000L

        // Only 40s listened after transfer back (< 120s), not 100s + 40s = 140s.
        val end = tracker.onPlaybackEnded(240_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
    }

    @Test
    fun `transfer in past 50 percent does not double scrobble any service`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        // Transferred from Sonora at 150s of a 240s track (62.5% already played on desktop).
        val start = tracker.onTrackChanged(
            song = track,
            durationMs = 240_000L,
            isPlaying = true,
            positionMs = 150_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = "nd-42",
            config = cfg,
        )
        assertNull(start.submitLastFm)
        assertNull(start.submitListenBrainz)
        assertNull(start.submitResonance)
        assertNull(start.submitNavidrome)

        // Play remaining 90s to the end of the track (90s < 120s threshold).
        elapsed += 90_000L
        wall += 90_000L
        val end = tracker.onPlaybackEnded(240_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
        assertNull(end.submitNavidrome)
    }

    @Test
    fun `transfer in early at 25 percent still scrobbles once on receiver`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        // Transferred from Sonora at 60s of a 240s track (desktop did not reach 50%).
        tracker.onTrackChanged(
            song = track,
            durationMs = 240_000L,
            isPlaying = true,
            positionMs = 60_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = "nd-42",
            config = cfg,
        )

        // Listen for 120s locally -> crosses 50% threshold and submits once.
        elapsed += 120_000L
        wall += 120_000L
        val mid = tracker.onTick(240_000L, remoteActive = false, navidromeSongId = "nd-42", config = cfg)
        assertNotNull(mid.submitLastFm)
        assertNotNull(mid.submitListenBrainz)
        assertNotNull(mid.submitResonance)
        assertNotNull(mid.submitNavidrome)

        // Track finishes 60s later -> must not submit a second time.
        elapsed += 60_000L
        wall += 60_000L
        val end = tracker.onPlaybackEnded(240_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
        assertNull(end.submitNavidrome)
    }

    @Test
    fun `seeking forward past threshold does not trigger false scrobble`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        tracker.onIsPlayingChanged(
            isPlaying = true,
            song = track,
            durationMs = 240_000L,
            positionMs = 0L,
            remoteActive = false,
            navidromeSongId = "nd-1",
            config = cfg,
        )
        // Listen for 10s, then seek forward to 230s and let last 10s play out.
        elapsed += 10_000L
        wall += 10_000L
        val afterSeek = tracker.onIsPlayingChanged(
            isPlaying = true,
            song = track,
            durationMs = 240_000L,
            positionMs = 230_000L,
            remoteActive = false,
            navidromeSongId = "nd-1",
            config = cfg,
        )
        assertNull(afterSeek.submitLastFm)
        assertNull(afterSeek.submitListenBrainz)
        assertNull(afterSeek.submitResonance)
        assertNull(afterSeek.submitNavidrome)

        elapsed += 10_000L
        wall += 10_000L
        val next = tracker.onTrackChanged(
            song = song(id = "yt_next1234567", title = "Next"),
            durationMs = 200_000L,
            isPlaying = true,
            positionMs = 0L,
            previousEnded = true,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
        )
        // Only 20s actually listened (< 120s) -> nothing submitted for skipped-through song.
        assertNull(next.submitLastFm)
        assertNull(next.submitListenBrainz)
        assertNull(next.submitResonance)
        assertNull(next.submitNavidrome)
    }

    @Test
    fun `seeking backward or pausing after scrobble does not duplicate`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        tracker.onIsPlayingChanged(
            isPlaying = true,
            song = track,
            durationMs = 240_000L,
            positionMs = 0L,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
        )
        elapsed += 125_000L
        wall += 125_000L
        val earned = tracker.onTick(240_000L, remoteActive = false, navidromeSongId = null, config = cfg)
        assertNotNull(earned.submitLastFm)
        assertNotNull(earned.submitListenBrainz)
        assertNotNull(earned.submitResonance)

        // Pause, seek back to 1:00, resume, and listen another 180s.
        tracker.onIsPlayingChanged(false, track, 240_000L, 125_000L, false, null, cfg)
        elapsed += 60_000L
        wall += 60_000L
        val resumed = tracker.onIsPlayingChanged(true, track, 240_000L, 60_000L, false, null, cfg)
        assertNull(resumed.submitLastFm)
        assertNull(resumed.submitListenBrainz)
        assertNull(resumed.submitResonance)

        elapsed += 180_000L
        wall += 180_000L
        val tick = tracker.onTick(240_000L, remoteActive = false, navidromeSongId = null, config = cfg)
        assertNull(tick.submitLastFm)
        assertNull(tick.submitListenBrainz)
        assertNull(tick.submitResonance)

        val end = tracker.onPlaybackEnded(240_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
    }

    @Test
    fun `legitimate repeat listens via repeat-one and replay after queue end still scrobble`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song()

        // First listen.
        tracker.onTrackChanged(track, 200_000L, true, 0L, false, false, null, cfg)
        val play1 = tracker.currentPlayId
        elapsed += 105_000L
        wall += 105_000L
        val firstSubmit = tracker.onTick(200_000L, false, null, cfg)
        assertNotNull(firstSubmit.submitLastFm)
        assertNotNull(firstSubmit.submitListenBrainz)

        // Repeat-One transition starts a new play instance.
        elapsed += 95_000L
        wall += 95_000L
        val repeatStart = tracker.onTrackChanged(track, 200_000L, true, 0L, true, false, null, cfg)
        assertNull(repeatStart.submitLastFm)
        assertNull(repeatStart.submitListenBrainz)
        val play2 = tracker.currentPlayId
        assertNotEquals(play1, play2)

        elapsed += 105_000L
        wall += 105_000L
        val secondSubmit = tracker.onTick(200_000L, false, null, cfg)
        assertNotNull(secondSubmit.submitLastFm)
        assertNotNull(secondSubmit.submitListenBrainz)
        assertNotEquals(firstSubmit.submitLastFm?.startedWallMs, secondSubmit.submitLastFm?.startedWallMs)

        // Queue ends (`STATE_ENDED`), then user hits Play again to listen a third time.
        elapsed += 95_000L
        wall += 95_000L
        tracker.onPlaybackEnded(200_000L, false, cfg)
        assertNull(tracker.currentPlayId)

        elapsed += 5_000L
        wall += 5_000L
        tracker.onIsPlayingChanged(true, track, 200_000L, 0L, false, null, cfg)
        val play3 = tracker.currentPlayId
        assertNotEquals(play2, play3)

        elapsed += 105_000L
        wall += 105_000L
        val thirdSubmit = tracker.onTick(200_000L, false, null, cfg)
        assertNotNull(thirdSubmit.submitLastFm)
        assertNotNull(thirdSubmit.submitListenBrainz)
    }

    @Test
    fun `version swap preserves active play and prevents duplicate scrobble`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val audioSong = song(id = "yt_audio12345")
        val videoSong = song(id = "yt_video67890")

        tracker.onTrackChanged(audioSong, 200_000L, true, 0L, false, false, null, cfg)
        elapsed += 110_000L
        wall += 110_000L
        val first = tracker.onTick(200_000L, false, null, cfg)
        assertNotNull(first.submitLastFm)
        assertNotNull(first.submitListenBrainz)

        // Mid-song swap from audio to video version of the same track.
        val swap = tracker.onTrackChanged(
            song = videoSong,
            durationMs = 200_000L,
            isPlaying = true,
            positionMs = 110_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
            preserveActivePlay = true,
        )
        assertNull(swap.submitLastFm)
        assertNull(swap.submitListenBrainz)

        elapsed += 90_000L
        wall += 90_000L
        val end = tracker.onPlaybackEnded(200_000L, false, cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
    }

    @Test
    fun `onDestroy does not submit unearned short play`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()

        tracker.onIsPlayingChanged(true, song(), 240_000L, 0L, false, null, cfg)
        elapsed += 5_000L
        wall += 5_000L

        val destroy = tracker.onServiceDestroy(240_000L, remoteActive = false, config = cfg)
        assertNull(destroy.submitLastFm)
        assertNull(destroy.submitListenBrainz)
        assertNull(destroy.submitResonance)
    }

    @Test
    fun `navidrome external scrobbling mode avoids duplication and falls back on failure or offline`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val deferCfg = allEnabled(navidromeExternal = true, navidromeOnline = true)
        val track = song(id = "navidrome:99")

        // Confirmed Navidrome stream with external scrobbling ON:
        // Navidrome gets now-playing, Resonance gets now-playing, direct Last.fm/ListenBrainz are suppressed.
        val start = tracker.onIsPlayingChanged(true, track, 240_000L, 0L, false, "99", deferCfg)
        assertEquals("99", start.nowPlayingNavidromeSongId)
        assertTrue(start.nowPlayingResonance)
        assertFalse(start.nowPlayingLastFm)
        assertFalse(start.nowPlayingListenBrainz)

        // Reach 50% -> Navidrome submits with deferredExternalToNavidrome=true; direct Last.fm/LB wait.
        elapsed += 120_000L
        wall += 120_000L
        val earned = tracker.onTick(240_000L, false, "99", deferCfg)
        assertNotNull(earned.submitNavidrome)
        assertTrue(earned.submitNavidrome!!.deferredExternalToNavidrome)
        assertNull(earned.submitLastFm)
        assertNull(earned.submitListenBrainz)
        assertNotNull(earned.submitResonance)

        // Case A: Navidrome succeeds -> no direct fallback, and track end does not duplicate.
        val ok = tracker.onNavidromeSubmitResult(earned.submitNavidrome!!, succeeded = true, config = deferCfg)
        assertNull(ok.submitLastFm)
        assertNull(ok.submitListenBrainz)
        elapsed += 120_000L
        wall += 120_000L
        val endAfterOk = tracker.onPlaybackEnded(240_000L, false, deferCfg)
        assertNull(endAfterOk.submitLastFm)
        assertNull(endAfterOk.submitListenBrainz)

        // Case B: Next play where Navidrome rejects/times out -> automatic fallback to direct Last.fm & LB.
        elapsed += 1_000L
        wall += 1_000L
        tracker.onIsPlayingChanged(true, track, 240_000L, 0L, false, "99", deferCfg)
        elapsed += 120_000L
        wall += 120_000L
        val earned2 = tracker.onTick(240_000L, false, "99", deferCfg)
        val navSubmission2 = requireNotNull(earned2.submitNavidrome)
        val fallback = tracker.onNavidromeSubmitResult(navSubmission2, succeeded = false, config = deferCfg)
        assertNotNull(fallback.submitLastFm)
        assertNotNull(fallback.submitListenBrainz)

        // Case C: YouTube fallback when Navidrome is offline (navidromeSongId = null) -> direct scrobbles normally.
        tracker.onPlaybackEnded(240_000L, false, deferCfg)
        val offlineCfg = allEnabled(navidromeExternal = true, navidromeOnline = false)
        val fallbackStart = tracker.onIsPlayingChanged(true, track, 240_000L, 0L, false, null, offlineCfg)
        assertTrue(fallbackStart.nowPlayingLastFm)
        assertTrue(fallbackStart.nowPlayingListenBrainz)
        elapsed += 120_000L
        wall += 120_000L
        val fallbackEarned = tracker.onTick(240_000L, false, null, offlineCfg)
        assertNotNull(fallbackEarned.submitLastFm)
        assertNotNull(fallbackEarned.submitListenBrainz)
        assertNull(fallbackEarned.submitNavidrome)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `ScrobbleManager handles pause resume duplicate play callbacks and repeat after stop`() =
        runTest {
            val submitted = mutableListOf<Pair<String, Long>>()
            val manager = ScrobbleManager(
                scope = this,
                minSongDuration = 30,
                scrobbleDelayPercent = 0.5f,
                scrobbleDelaySeconds = 180,
                clockMs = { testScheduler.currentTime + 1_700_000_000_000L },
                submitScrobble = { _, track, _, _, ts -> submitted += track to ts },
                sendNowPlaying = { _, _, _, _ -> },
            )
            val track = song(durationText = "2:00") // 120s -> 60s threshold

            manager.onPlayerStateChanged(true, track, 120_000L)
            advanceTimeBy(30_000L)
            runCurrent()
            // Duplicate isPlaying=true callback must not reset countdown or double submit.
            manager.onPlayerStateChanged(true, track, 120_000L)
            advanceTimeBy(31_000L)
            runCurrent()
            assertEquals(1, submitted.size)

            // Extra resume after already scrobbled must not submit again.
            manager.onPlayerStateChanged(false, track, 120_000L)
            manager.onPlayerStateChanged(true, track, 120_000L)
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(1, submitted.size)

            // Stop (`STATE_ENDED`) then replay same song -> legitimate repeat listen scrobbles.
            manager.onSongStop()
            manager.onPlayerStateChanged(true, track, 120_000L)
            advanceTimeBy(61_000L)
            runCurrent()
            assertEquals(2, submitted.size)
            assertNotEquals(submitted[0].second, submitted[1].second)
        }

    @Test
    fun `split play 35 percent plus 35 percent handoff earns once with original start time`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song(id = "dQw4w9WgXcQ", durationText = "4:00") // 240s -> 50% = 120s; 35% = 84s

        val origStart = wall - 85_000L
        tracker.stageHandoff(
            matchIds = setOf("dQw4w9WgXcQ"),
            handoff = ScrobbleHandoffState(
                listenedMs = 84_000L,
                startedAtMs = origStart,
                credited = emptyList(),
            ),
        )

        val start = tracker.onTrackChanged(
            song = track,
            durationMs = 240_000L,
            isPlaying = true,
            positionMs = 84_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
        )
        // Only 84s so far (< 120s) -> nothing submitted yet, next check in 36s.
        assertNull(start.submitLastFm)
        assertNull(start.submitListenBrainz)
        assertEquals(36_000L, start.nextCheckDelayMs)

        // Listen 35% more locally (84s -> total 168s >= 120s) -> submits once with original start time!
        elapsed += 84_000L
        wall += 84_000L
        val earned = tracker.onTick(240_000L, remoteActive = false, navidromeSongId = null, config = cfg)
        assertEquals(origStart, earned.submitLastFm?.startedWallMs)
        assertEquals(origStart, earned.submitListenBrainz?.startedWallMs)
        assertEquals(origStart, earned.submitResonance?.startedWallMs)

        // Finishing the track does not duplicate.
        elapsed += 72_000L
        wall += 72_000L
        val end = tracker.onPlaybackEnded(240_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
    }

    @Test
    fun `long track transferred past 4 min with credited services does not duplicate on receiver`() {
        var elapsed = 0L
        var wall = 1_700_000_300_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val longSong = song(id = "longTrack01", durationText = "10:00") // 600s -> 4 min cap = 240s
        val origStart = wall - 250_000L

        tracker.stageHandoff(
            matchIds = setOf("longTrack01"),
            handoff = ScrobbleHandoffState(
                listenedMs = 250_000L,
                startedAtMs = origStart,
                credited = listOf("lastfm", "listenbrainz", "resonance", "navidrome"),
            ),
        )

        val start = tracker.onTrackChanged(
            song = longSong,
            durationMs = 600_000L,
            isPlaying = true,
            positionMs = 250_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = "nd-long",
            config = cfg,
        )
        assertNull(start.submitLastFm)
        assertNull(start.submitListenBrainz)
        assertNull(start.submitResonance)
        assertNull(start.submitNavidrome)

        // Listen for another 350s (past 4 min again on the receiver) -> STILL zero duplicates!
        elapsed += 350_000L
        wall += 350_000L
        val tick = tracker.onTick(600_000L, remoteActive = false, navidromeSongId = "nd-long", config = cfg)
        assertNull(tick.submitLastFm)
        assertNull(tick.submitListenBrainz)
        assertNull(tick.submitResonance)
        assertNull(tick.submitNavidrome)

        val end = tracker.onPlaybackEnded(600_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
        assertNull(end.submitNavidrome)
    }

    @Test
    fun `different enabled services across devices credits only uncredited service with original start`() {
        var elapsed = 0L
        var wall = 1_700_000_260_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val track = song(id = "dQw4w9WgXcQ", durationText = "4:00")
        val origStart = wall - 140_000L

        // Sender had Last.fm enabled (already credited at 120s) but NOT ListenBrainz or Resonance.
        tracker.stageHandoff(
            matchIds = setOf("dQw4w9WgXcQ"),
            handoff = ScrobbleHandoffState(
                listenedMs = 140_000L,
                startedAtMs = origStart,
                credited = listOf("lastfm"),
            ),
        )

        val start = tracker.onTrackChanged(
            song = track,
            durationMs = 240_000L,
            isPlaying = true,
            positionMs = 140_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = null,
            config = cfg,
        )
        // Last.fm is skipped (already credited), while ListenBrainz & Resonance submit once with origStart.
        assertNull(start.submitLastFm)
        assertEquals(origStart, start.submitListenBrainz?.startedWallMs)
        assertEquals(origStart, start.submitResonance?.startedWallMs)

        // Duplicate play callbacks and track end do not resubmit anything.
        val dup = tracker.onIsPlayingChanged(true, track, 240_000L, 145_000L, false, null, cfg)
        assertNull(dup.submitLastFm)
        assertNull(dup.submitListenBrainz)
        assertNull(dup.submitResonance)

        elapsed += 100_000L
        wall += 100_000L
        val end = tracker.onPlaybackEnded(240_000L, remoteActive = false, config = cfg)
        assertNull(end.submitLastFm)
        assertNull(end.submitListenBrainz)
        assertNull(end.submitResonance)
    }

    @Test
    fun `handoff is one-shot and rejects stale mismatched seek mirror and genuine repeat`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val trackA = song(id = "trackA_12345", durationText = "4:00")
        val trackB = song(id = "trackB_67890", durationText = "4:00")

        // 1. Stale handoff past HANDOFF_TTL_MS is ignored.
        tracker.stageHandoff(
            setOf(trackA.videoId),
            ScrobbleHandoffState(listenedMs = 110_000L, startedAtMs = wall - 110_000L, credited = listOf("lastfm")),
        )
        elapsed += PlaybackScrobbleTracker.HANDOFF_TTL_MS + 1_000L
        wall += PlaybackScrobbleTracker.HANDOFF_TTL_MS + 1_000L
        tracker.onTrackChanged(trackA, 240_000L, true, 110_000L, false, false, null, cfg)
        assertEquals(0L, tracker.activeListenedMs())

        // 2. Mismatched track discards the staged handoff immediately so it never leaks to trackA later.
        tracker.stageHandoff(
            setOf(trackA.videoId),
            ScrobbleHandoffState(listenedMs = 110_000L, startedAtMs = wall - 110_000L, credited = listOf("lastfm")),
        )
        tracker.onTrackChanged(trackB, 240_000L, true, 0L, false, false, null, cfg)
        assertEquals(0L, tracker.activeListenedMs())
        tracker.onTrackChanged(trackA, 240_000L, true, 0L, false, false, null, cfg)
        assertEquals(0L, tracker.activeListenedMs())

        // 3. Mirroring clears any staged handoff.
        tracker.stageHandoff(
            setOf(trackA.videoId),
            ScrobbleHandoffState(listenedMs = 110_000L, startedAtMs = wall - 110_000L, credited = listOf("lastfm")),
        )
        tracker.onRemoteOwnershipChanged(remoteActive = true)
        tracker.onRemoteOwnershipChanged(remoteActive = false)
        tracker.onIsPlayingChanged(true, trackA, 240_000L, 110_000L, false, null, cfg)
        assertEquals(0L, tracker.activeListenedMs())

        // 4. Consumed handoff cannot re-apply on arbitrary seek or genuine repeat listen.
        tracker.onPlaybackEnded(240_000L, false, cfg)
        tracker.stageHandoff(
            setOf(trackA.videoId),
            ScrobbleHandoffState(listenedMs = 100_000L, startedAtMs = wall - 100_000L, credited = listOf("lastfm")),
        )
        tracker.onTrackChanged(trackA, 240_000L, true, 100_000L, false, false, null, cfg)
        assertEquals(100_000L, tracker.activeListenedMs())
        // Arbitrary seek forward to 230s adds 0ms.
        tracker.onIsPlayingChanged(true, trackA, 240_000L, 230_000L, false, null, cfg)
        assertEquals(100_000L, tracker.activeListenedMs())
        // Genuine repeat listen starts cleanly from 0ms with fresh uncredited flags.
        tracker.onTrackChanged(trackA, 240_000L, true, 0L, true, false, null, cfg)
        assertEquals(0L, tracker.activeListenedMs())
        elapsed += 125_000L
        wall += 125_000L
        val repeatSubmit = tracker.onTick(240_000L, false, null, cfg)
        assertNotNull(repeatSubmit.submitLastFm)
        assertNotNull(repeatSubmit.submitListenBrainz)
    }

    @Test
    fun `alias id matching imports handoff across navidrome key and youtube fallback`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val cfg = allEnabled()
        val ytTrack = song(id = "dQw4w9WgXcQ", durationText = "4:00")

        tracker.stageHandoff(
            matchIds = setOf("navidrome:42"),
            handoff = ScrobbleHandoffState(
                listenedMs = 90_000L,
                startedAtMs = wall - 90_000L,
                credited = listOf("maloja"),
            ),
        )
        tracker.onTrackChanged(
            song = ytTrack,
            durationMs = 240_000L,
            isPlaying = true,
            positionMs = 90_000L,
            previousEnded = false,
            remoteActive = false,
            navidromeSongId = "42",
            config = cfg,
            aliasIds = setOf("dQw4w9WgXcQ", "navidrome:42"),
        )
        assertEquals(90_000L, tracker.activeListenedMs())

        // Exporting preserves extra canonical peer slugs (like "maloja") and never exports while remote.
        elapsed += 35_000L
        wall += 35_000L
        tracker.onTick(240_000L, false, "42", cfg)
        val exported = tracker.exportHandoff(expectedMediaId = "dQw4w9WgXcQ")
        assertNotNull(exported)
        assertTrue(exported!!.credited.contains("maloja"))
        assertTrue(exported.credited.contains("lastfm"))
        assertTrue(exported.credited.contains("listenbrainz"))
        assertTrue(exported.credited.contains("navidrome"))

        tracker.onRemoteOwnershipChanged(remoteActive = true)
        assertNull(tracker.exportHandoff())
    }

    @Test
    fun `per-service navidrome forwarding suppresses only selected service without dropping the other`() {
        var elapsed = 0L
        var wall = 1_700_000_000_000L
        val tracker = PlaybackScrobbleTracker({ elapsed }, { wall })
        val track = song(id = "navidrome:77", durationText = "4:00")

        // Server forwards ONLY Last.fm, NOT ListenBrainz.
        val lastFmOnlyCfg = allEnabled(navidromeExternal = false, navidromeOnline = true).copy(
            navidromeServerForwardsLastFm = true,
            navidromeServerForwardsListenBrainz = false,
        )
        val start1 = tracker.onIsPlayingChanged(true, track, 240_000L, 0L, false, "77", lastFmOnlyCfg)
        assertFalse(start1.nowPlayingLastFm)
        assertTrue(start1.nowPlayingListenBrainz)
        assertEquals("77", start1.nowPlayingNavidromeSongId)

        elapsed += 120_000L
        wall += 120_000L
        val earned1 = tracker.onTick(240_000L, false, "77", lastFmOnlyCfg)
        val nav1 = earned1.submitNavidrome
        assertNotNull(nav1)
        assertTrue(nav1!!.deferredLastFmToNavidrome)
        assertFalse(nav1.deferredListenBrainzToNavidrome)
        assertNull(earned1.submitLastFm)
        assertNotNull(earned1.submitListenBrainz) // Direct ListenBrainz MUST NOT be dropped!

        // Navidrome accepts scrobble.view -> marks Last.fm handled, does not re-emit ListenBrainz.
        val ok1 = tracker.onNavidromeSubmitResult(nav1, succeeded = true, config = lastFmOnlyCfg)
        assertNull(ok1.submitLastFm)
        assertNull(ok1.submitListenBrainz)

        // Next play: server forwards ONLY ListenBrainz, and Navidrome fails -> falls back ONLY for ListenBrainz.
        tracker.onPlaybackEnded(240_000L, false, lastFmOnlyCfg)
        val lbOnlyCfg = allEnabled(navidromeExternal = false, navidromeOnline = true).copy(
            navidromeServerForwardsLastFm = false,
            navidromeServerForwardsListenBrainz = true,
        )
        val start2 = tracker.onIsPlayingChanged(true, track, 240_000L, 0L, false, "77", lbOnlyCfg)
        assertTrue(start2.nowPlayingLastFm)
        assertFalse(start2.nowPlayingListenBrainz)

        elapsed += 120_000L
        wall += 120_000L
        val earned2 = tracker.onTick(240_000L, false, "77", lbOnlyCfg)
        val nav2 = earned2.submitNavidrome
        assertNotNull(nav2)
        assertFalse(nav2!!.deferredLastFmToNavidrome)
        assertTrue(nav2.deferredListenBrainzToNavidrome)
        assertNotNull(earned2.submitLastFm) // Direct Last.fm fires immediately!
        assertNull(earned2.submitListenBrainz)

        val fail2 = tracker.onNavidromeSubmitResult(nav2, succeeded = false, config = lbOnlyCfg)
        assertNull(fail2.submitLastFm) // Already submitted directly!
        assertNotNull(fail2.submitListenBrainz) // Fallback for deferred ListenBrainz only!
    }

    @Test
    fun handoffDuringServerSubmitReservesDeferredServicesAndRejectsStaleTrack() {
        var elapsed = 0L
        val owner = PlaybackScrobbleTracker({ elapsed }, { 1_700_000_000_000L + elapsed })
        val cfg = allEnabled(navidromeExternal = true)
        val track = song(id = "navidrome:77")
        owner.onIsPlayingChanged(true, track, 240_000L, 0L, false, "77", cfg)
        elapsed = 121_000L
        val sending = requireNotNull(owner.onTick(240_000L, false, "77", cfg).submitNavidrome)
        assertNull(owner.exportHandoff("navidrome:78", setOf("navidrome:78")))
        val handoff = requireNotNull(owner.exportHandoff("other-id", setOf(track.videoId)))
        assertTrue(handoff.credited.containsAll(listOf("lastfm", "listenbrainz", "navidrome")))
        owner.onRemoteOwnershipChanged(true)
        val peer = PlaybackScrobbleTracker({ elapsed }, { 1_700_000_000_000L + elapsed })
        peer.stageHandoff(setOf(track.videoId), handoff)
        val resumed = peer.onIsPlayingChanged(true, track, 240_000L, elapsed, false, null, allEnabled())
        assertNull(resumed.submitLastFm)
        assertNull(resumed.submitListenBrainz)
        val retry = owner.onNavidromeSubmitResult(sending, succeeded = false, config = cfg)
        assertNotNull(retry.submitLastFm)
        assertNotNull(retry.submitListenBrainz)
    }
}
