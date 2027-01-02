package com.music.bitchord

import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.VersionTimeMap
import com.music.bitchord.data.navidrome.NavidromeMatchKind
import com.music.bitchord.data.navidrome.NavidromeMatcher
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.MusicSource
import com.music.bitchord.data.sources.SourceHealth
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceResolver
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.StreamRequest
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.playback.MusicVideoAudioSync
import com.music.bitchord.playback.PlaybackFallback
import com.music.bitchord.playback.youtubeOpusFloor
import com.music.bitchord.playback.shouldBypassCacheForFreshNavidrome
import com.music.bitchord.playback.QualityUpgrade
import com.music.bitchord.playback.smart.RemoteAudioDataSource
import com.music.bitchord.playback.smart.VersionAudioAligner
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * End-to-end decision tests for:
 *  - preserving visible music videos while upgrading their audio via Navidrome
 *    and user add-ons only when same-recording + acoustic sync evidence hold,
 *  - rejecting wrong cuts (live, remix, acoustic, intro/outro mismatches,
 *    tempo drift, missing sync evidence, unsafe non-song uploads),
 *  - picture sync, intro-skit handoff, seeking, and fallback/revert clocks,
 *  - preventing prefetched Mixes from staying stuck on YouTube Opus, and
 *  - leaving ordinary audio matching and default video settings unchanged.
 */
class MusicVideoAudioUpgradeTest {

    @After
    fun tearDown() {
        MusicVideoAudioSync.clearSessionCache()
        QualityUpgrade.forgetLastSession()
    }

    private fun navTrack(
        id: String,
        title: String,
        artist: String,
        durationSec: Int,
        isrc: String? = null,
        suffix: String = "flac",
        bitRateKbps: Int? = 960,
    ) = NavidromeTrack(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        durationSec = durationSec,
        isrc = isrc,
        sizeBytes = 32L * 1024L * 1024L,
        bitRateKbps = bitRateKbps,
        suffix = suffix,
    )

    private class FakeAddonSource(
        private val rows: List<Pair<Song, StreamFormat>>,
        override val kind: SourceKind = SourceKind.ADDON,
        override val displayName: String = "Lossless Addon",
    ) : MusicSource {
        override val configId: String = "addon-test"

        override suspend fun health(): SourceHealth = SourceHealth.Ok()

        override suspend fun search(
            query: String,
            limit: Int,
            waitForAll: Boolean,
            request: StreamRequest?,
            target: TrackMatcher.Target?,
        ): List<Song> = rows.map { it.first }

        override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
            val row = rows.firstOrNull { it.first.videoId == trackId } ?: return null
            val durSec = TrackMatcher.targetOf(row.first).durationSec
            return SourceStream(
                url = "https://addon.example/stream/$trackId.flac",
                format = row.second,
                durationSec = durSec,
                sourceConfigId = configId,
            )
        }
    }

    // ── Visible music video retention & defaults ────────────────────────────

    @Test
    fun `replace music videos default remains off and upgraded URI retains actual video marker`() {
        assertFalse(
            "Default 'Replace music videos with tracks' setting must stay false",
            AppSettings.preferMusicOnly.value,
        )

        val baseVideoUri = "bitchord://watch?v=fHI8X4OXluQ&n=Blinding%20Lights&a=The%20Weeknd&d=263&m=1"
        val upgraded = QualityUpgrade.upgradedUri(baseVideoUri)

        assertTrue("Upgraded URI must keep m=1 so the actual video player remains active", upgraded.contains("&m=1"))
        assertTrue("Upgraded URI must keep original video id", upgraded.contains("v=fHI8X4OXluQ"))
        assertTrue("Upgraded URI must keep original title metadata", upgraded.contains("n=Blinding%20Lights"))
        assertTrue("Upgraded URI must carry upgrade rendition tag", upgraded.endsWith("&q=hifi"))
        assertTrue(
            "Upgraded video URI must be recognized as a fallback-capable alternative",
            PlaybackFallback.isAlternative(upgraded, substitutedYouTube = false),
        )
        assertFalse(
            "Direct YouTube video fallback must not recurse",
            PlaybackFallback.isAlternative("$baseVideoUri&direct_youtube=1&q=original", substitutedYouTube = false),
        )
    }

    @Test
    fun `QualityUpgrade allows eligible music videos even under DirectSourceGate and rejects unsafe titles`() {
        assertTrue(
            "Eligible music video should upgrade via Navidrome/addons even with DirectSourceGate active",
            QualityUpgrade.canUpgradeCandidate(
                mediaId = "vid-1",
                hasVideoId = true,
                isVideo = true,
                title = "Blinding Lights (Official Video)",
                artist = "The Weeknd",
                rendition = null,
                directSourceActive = true,
                streamChoiceIsYouTube = false,
                sourcesCanUpgrade = true,
            ),
        )
        assertFalse(
            "Already-upgraded music video must not re-enter automatic upgrade",
            QualityUpgrade.canUpgradeCandidate(
                mediaId = "vid-1",
                hasVideoId = true,
                isVideo = true,
                title = "Blinding Lights (Official Video)",
                artist = "The Weeknd",
                rendition = "hifi",
                directSourceActive = false,
                streamChoiceIsYouTube = true,
                sourcesCanUpgrade = true,
            ),
        )
        assertFalse(
            "Teaser/behind-the-scenes videos must be skipped",
            QualityUpgrade.canUpgradeCandidate(
                mediaId = "vid-teaser",
                hasVideoId = true,
                isVideo = true,
                title = "Blinding Lights (Official Teaser)",
                artist = "The Weeknd",
                rendition = null,
                directSourceActive = false,
                streamChoiceIsYouTube = true,
                sourcesCanUpgrade = true,
            ),
        )
        assertFalse(
            "Artistless music video uploads must be skipped",
            QualityUpgrade.canUpgradeCandidate(
                mediaId = "vid-no-artist",
                hasVideoId = true,
                isVideo = true,
                title = "Blinding Lights (Official Video)",
                artist = "",
                rendition = null,
                directSourceActive = false,
                streamChoiceIsYouTube = true,
                sourcesCanUpgrade = true,
            ),
        )
        assertFalse(
            "Ordinary DirectSource addon audio stays untouched when not on YouTube",
            QualityUpgrade.canUpgradeCandidate(
                mediaId = "aud-1",
                hasVideoId = true,
                isVideo = false,
                title = "Blinding Lights",
                artist = "The Weeknd",
                rendition = null,
                directSourceActive = true,
                streamChoiceIsYouTube = false,
                sourcesCanUpgrade = true,
            ),
        )
        assertTrue(
            "Ordinary audio that started on YouTube Opus under DirectSourceGate still upgrades",
            QualityUpgrade.canUpgradeCandidate(
                mediaId = "aud-2",
                hasVideoId = true,
                isVideo = false,
                title = "Blinding Lights",
                artist = "The Weeknd",
                rendition = null,
                directSourceActive = true,
                streamChoiceIsYouTube = true,
                sourcesCanUpgrade = true,
            ),
        )
    }

    // ── Navidrome matcher: video drift safeguards vs ordinary audio ─────────

    @Test
    fun `Navidrome matcher matches intro-skit music video when allowVideoDrift is true while keeping ordinary audio strict`() {
        val library = listOf(
            navTrack(
                id = "studio-blinding",
                title = "Blinding Lights",
                artist = "The Weeknd",
                durationSec = 200,
                isrc = "USUG11904206",
            ),
        )

        // 22s cinematic video intro + 200s studio song = 222s music video.
        val videoMatch = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Blinding Lights (Official Video)",
            artist = "The Weeknd",
            durationSec = 222,
            allowVideoDrift = true,
        )
        assertNotNull("Video with intro skit should match studio track under allowVideoDrift", videoMatch)
        assertEquals("studio-blinding", videoMatch!!.track.id)
        assertEquals(NavidromeMatchKind.FUZZY, videoMatch.kind)

        // Ordinary audio MUST still reject 22s drift!
        val ordinaryAudioMatch = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Blinding Lights",
            artist = "The Weeknd",
            durationSec = 222,
            allowVideoDrift = false,
        )
        assertNull("Ordinary audio matching must remain strictly bounded to +/-6s", ordinaryAudioMatch)

        // ISRC match with intro-skit video length also works when allowVideoDrift is true.
        val isrcVideoMatch = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Blinding Lights (Official Music Video)",
            artist = "The Weeknd",
            durationSec = 222,
            isrc = "USUG11904206",
            allowVideoDrift = true,
        )
        assertNotNull(isrcVideoMatch)
        assertEquals(NavidromeMatchKind.ISRC, isrcVideoMatch!!.kind)
    }

    @Test
    fun `Navidrome video matcher rejects live, remix, acoustic, cover, unsafe titles, and shorter edited video`() {
        val studio = listOf(
            navTrack(
                id = "studio-1",
                title = "Yellow",
                artist = "Coldplay",
                durationSec = 269,
                isrc = "GBAYE0000267",
            ),
        )

        val rejectedTitles = listOf(
            "Yellow (Live at Wembley)",
            "Yellow (Live Performance)",
            "Yellow (Club Remix)",
            "Yellow (Acoustic)",
            "Yellow (Instrumental)",
            "Yellow (Medley)",
            "Yellow (Official Teaser)",
            "Yellow (Behind The Scenes)",
            "Yellow [Dance Practice]",
            "Yellow (Tiny Desk Concert)",
            "Yellow (Making Of)",
            "Yellow (Reaction)",
        )
        for (badTitle in rejectedTitles) {
            assertNull(
                "Must reject mismatched/unsafe video title: $badTitle",
                NavidromeMatcher.findMatch(
                    tracks = studio,
                    title = badTitle,
                    artist = "Coldplay",
                    durationSec = 275,
                    isrc = "GBAYE0000267",
                    allowVideoDrift = true,
                ),
            )
        }

        // Wrong artist (cover) rejected even with exact title.
        assertNull(
            NavidromeMatcher.findMatch(
                tracks = studio,
                title = "Yellow (Official Video)",
                artist = "Random Cover Band",
                durationSec = 269,
                allowVideoDrift = true,
            ),
        )

        // Blank artist rejected under video drift mode.
        assertNull(
            NavidromeMatcher.findMatch(
                tracks = studio,
                title = "Yellow (Official Video)",
                artist = "",
                durationSec = 269,
                allowVideoDrift = true,
            ),
        )

        // Video significantly shorter than studio track (edited cut: 209s vs 269s studio) rejected.
        assertNull(
            NavidromeMatcher.findMatch(
                tracks = studio,
                title = "Yellow (Official Video)",
                artist = "Coldplay",
                durationSec = 209,
                allowVideoDrift = true,
            ),
        )

        // Video over 90s longer than studio track (long short film) rejected.
        assertNull(
            NavidromeMatcher.findMatch(
                tracks = studio,
                title = "Yellow (Official Video)",
                artist = "Coldplay",
                durationSec = 370,
                allowVideoDrift = true,
            ),
        )
    }

    @Test
    fun `unsafe video title detector allows genuine song titles containing live or dance`() {
        assertFalse(MusicVideoAudioSync.isUnsafeVideoTitle("Oasis - Live Forever (Official Video)"))
        assertFalse(MusicVideoAudioSync.isUnsafeVideoTitle("Dance Monkey (Official Video)"))
        assertFalse(MusicVideoAudioSync.isUnsafeVideoTitle("Live Forever (Official HD Video)"))
        assertFalse(MusicVideoAudioSync.isUnsafeVideoTitle("Save Your Tears (Official Music Video)"))
        assertTrue(MusicVideoAudioSync.isUnsafeVideoTitle("Save Your Tears (Behind The Scenes)"))
        assertTrue(MusicVideoAudioSync.isUnsafeVideoTitle("Save Your Tears - Dance Practice"))
        assertTrue(MusicVideoAudioSync.isUnsafeVideoTitle("Save Your Tears [Official Teaser]"))
        assertTrue(MusicVideoAudioSync.isUnsafeVideoTitle("Save Your Tears (Tiny Desk Concert)"))
    }

    // ── Add-on source resolution for music videos ───────────────────────────

    @Test
    fun `SourceResolver matches intro-skit music video to addon studio FLAC while refusing live, remix, and video rows`() = runBlocking {
        val videoTarget = TrackMatcher.Target(
            title = "Blinding Lights (Official Video)",
            artist = "The Weeknd",
            durationSec = 222,
            isVideo = true,
        )

        // Live / remix / video rows / edited-mismatch candidates must all be rejected.
        val badSource = FakeAddonSource(
            rows = listOf(
                Song("live-1", "Blinding Lights (Live)", "The Weeknd", null, durationText = "3:20") to
                    StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100),
                Song("remix-1", "Blinding Lights (Remix)", "The Weeknd", null, durationText = "3:20") to
                    StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100),
                Song("vid-row", "Blinding Lights", "The Weeknd", null, durationText = "3:42", isVideo = true) to
                    StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100),
                Song("cover-1", "Blinding Lights", "Tribute Stars", null, durationText = "3:20") to
                    StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100),
                Song("too-long", "Blinding Lights", "The Weeknd", null, durationText = "5:05") to
                    StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100),
            ),
        )
        assertNull(
            "Wrong cuts and video rows must never win addon matching for a music video",
            SourceResolver.bestAcross(
                sources = listOf(badSource),
                target = videoTarget,
                request = StreamRequest.Lossless,
                strictLength = true,
                requireSharedArtist = true,
            ),
        )

        // Real studio audio row matches cleanly.
        val studioRow = Song("studio-flac", "Blinding Lights", "The Weeknd", null, durationText = "3:20")
        val goodSource = FakeAddonSource(
            rows = listOf(
                studioRow to StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100),
            ),
        )
        val matched = SourceResolver.bestAcross(
            sources = listOf(goodSource),
            target = videoTarget,
            request = StreamRequest.Lossless,
            strictLength = true,
            requireSharedArtist = true,
        )
        assertNotNull("Valid studio FLAC should match intro-skit music video via addon", matched)
        assertEquals("https://addon.example/stream/studio-flac.flac", matched!!.second.url)
        assertEquals(true, matched.second.format.isLossless)

        // Blind immediate substitution must still refuse music videos.
        assertNull(SourceResolver.substituteForYouTube(videoTarget))
    }

    // ── Acoustic sync verification + FFT correlation + seeking/fallback ─────

    @Test
    fun `real FFT cross-correlation and evaluateSync verify intro-skit music video and preserve picture sync across seeks and fallback`() {
        val random = Random(2027)
        // Build a realistic 200-second song envelope (10ms hop = 20_000 frames) with distinct dynamics.
        val songFrames = 20_000
        val songEnv = FloatArray(songFrames) { i ->
            val beat = if ((i % 48) < 8) 0.7f else 0.15f
            val section = if ((i / 1500) % 2 == 0) 0.8f else 0.45f
            (beat * section + random.nextFloat() * 0.25f).coerceIn(0f, 1f)
        }
        // Video has a 20-second quiet spoken intro skit (2_000 frames) before the identical song starts.
        val introFrames = 2_000
        val videoEnv = FloatArray(introFrames + songFrames) { i ->
            if (i < introFrames) {
                random.nextFloat() * 0.12f
            } else {
                (songEnv[i - introFrames] + random.nextFloat() * 0.05f).coerceIn(0f, 1f)
            }
        }

        // Opening window: YouTube [0..70s] vs studio [0..50s].
        val ytOpen = videoEnv.copyOfRange(0, 7_000)
        val candOpen = songEnv.copyOfRange(0, 5_000)
        val openCorr = VersionAudioAligner.crossCorrelateDetailed(
            sourceEnv = ytOpen,
            targetEnv = candOpen,
            maxLagSec = 40.0,
            minOverlapSec = MusicVideoAudioSync.MIN_OPENING_OVERLAP_SEC,
        )
        val openOffsetMs = (openCorr.lagFrames * 10.0).toLong()
        assertEquals("Opening lag should recover -20s (t_audio - t_video)", -20_000L, openOffsetMs)

        // Mid-track verification window: studio [110s..135s] vs YouTube [124s..161s].
        val candVerStartSec = 110.0
        val ytVerStartSec = 124.0
        val ytVer = videoEnv.copyOfRange(12_400, 16_100)
        val candVer = songEnv.copyOfRange(11_000, 13_500)
        val verCorr = VersionAudioAligner.crossCorrelateDetailed(
            sourceEnv = ytVer,
            targetEnv = candVer,
            maxLagSec = 10.0,
            minOverlapSec = MusicVideoAudioSync.MIN_VERIFY_OVERLAP_SEC,
        )
        val verOffsetMs = (verCorr.lagFrames * 10.0).toLong() +
            ((candVerStartSec - ytVerStartSec) * 1000.0).toLong()
        assertEquals("Mid-track verification lag should agree with opening lag", -20_000L, verOffsetMs)

        val decision = MusicVideoAudioSync.evaluateSync(
            title = "Blinding Lights (Official Video)",
            videoDurationMs = 220_000L,
            candidateDurationMs = 200_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = openOffsetMs,
                confidence = openCorr.confidence,
                secondPeakConfidence = openCorr.secondPeakConfidence,
                overlapSec = openCorr.overlapFrames * 0.01,
                pinnedToEdge = openCorr.lagFrames == openCorr.floor || openCorr.lagFrames == openCorr.ceiling,
                referenceVideoMs = 20_000L,
            ),
            verification = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = verOffsetMs,
                confidence = verCorr.confidence,
                secondPeakConfidence = verCorr.secondPeakConfidence,
                overlapSec = verCorr.overlapFrames * 0.01,
                pinnedToEdge = verCorr.lagFrames == verCorr.floor || verCorr.lagFrames == verCorr.ceiling,
                referenceVideoMs = 130_000L,
            ),
        )

        assertTrue("Verified intro-skit recording must be accepted: $decision", decision is MusicVideoAudioSync.SyncDecision.Accepted)
        val accepted = decision as MusicVideoAudioSync.SyncDecision.Accepted
        assertEquals(MusicVideoAudioSync.Alignment.Linear(20_000L), accepted.alignment)
        assertEquals(0L, accepted.driftMs)

        // Intro skit hold: keep playing YouTube audio while listener is inside the 20s skit.
        assertTrue(MusicVideoAudioSync.shouldWaitForVideoIntro(accepted.alignment, 5_000L))
        assertTrue(MusicVideoAudioSync.shouldWaitForVideoIntro(accepted.alignment, 19_000L))
        assertFalse(MusicVideoAudioSync.shouldWaitForVideoIntro(accepted.alignment, 19_900L))

        // Swap continuity: cutting over at video 55s lands audio at 35s, and maps picture back to 55s (0ms jump!).
        val swapAudioPos = MusicVideoAudioSync.audioStartPositionForSwap(accepted.alignment, 55_000L)
        assertEquals(35_000L, swapAudioPos)
        val videoSync = MusicVideoAudioSync.mapAudioToVideo(accepted.alignment, swapAudioPos, 220_000L)
        assertEquals(55_000L, videoSync.positionMs)
        assertFalse(videoSync.holdPaused)

        // Seeking while upgraded: seeking audio to 120s places video accurately at 140s.
        val seekTarget = MusicVideoAudioSync.mapAudioToVideo(accepted.alignment, 120_000L, 220_000L)
        assertEquals(140_000L, seekTarget.positionMs)
        assertFalse(seekTarget.holdPaused)

        // Fallback / revert: reverting at audio 120s returns YouTube playback to video 140s.
        assertEquals(140_000L, MusicVideoAudioSync.videoPositionForFallback(accepted.alignment, 120_000L))

        // Runtime activation emits revision update and clears cleanly.
        val revBefore = MusicVideoAudioSync.activeChanges.value
        MusicVideoAudioSync.activate("vid-sync-1", accepted.alignment)
        assertTrue(MusicVideoAudioSync.activeChanges.value > revBefore)
        assertEquals(140_000L, MusicVideoAudioSync.audioToVideoMs("vid-sync-1", 120_000L))
        MusicVideoAudioSync.clearActive("vid-sync-1")
        assertNull(MusicVideoAudioSync.activeAlignment("vid-sync-1"))
    }

    @Test
    fun `evaluateSync rejects uncorrelated live or remix takes, missing sync evidence, edge-pinned peaks, and mid-song skit drift`() {
        val random = Random(99)
        // Uncorrelated live/remix audio through real FFT correlation.
        val ytEnv = FloatArray(5_000) { random.nextFloat() }
        val wrongEnv = FloatArray(5_000) { random.nextFloat() }
        val badCorr = VersionAudioAligner.crossCorrelateDetailed(
            sourceEnv = ytEnv,
            targetEnv = wrongEnv,
            maxLagSec = 25.0,
            minOverlapSec = MusicVideoAudioSync.MIN_OPENING_OVERLAP_SEC,
        )
        val wrongTakeDecision = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 200_000L,
            candidateDurationMs = 200_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = (badCorr.lagFrames * 10.0).toLong(),
                confidence = badCorr.confidence,
                secondPeakConfidence = badCorr.secondPeakConfidence,
                overlapSec = badCorr.overlapFrames * 0.01,
                pinnedToEdge = badCorr.lagFrames == badCorr.floor || badCorr.lagFrames == badCorr.ceiling,
            ),
            verification = null,
        )
        assertTrue("Uncorrelated audio must be rejected", wrongTakeDecision is MusicVideoAudioSync.SyncDecision.Rejected)

        // No sync evidence at all -> rejected.
        val noEvidence = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 200_000L,
            candidateDurationMs = 200_000L,
            opening = null,
            verification = null,
        )
        assertEquals(MusicVideoAudioSync.SyncDecision.Rejected("no_sync_evidence"), noEvidence)

        // Unmapped mid-video skit / tempo drift (opening 0ms, mid-track -15s -> drift >> 250ms) -> rejected.
        val midSkitDrift = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 215_000L,
            candidateDurationMs = 200_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = 0L,
                confidence = 0.91,
                secondPeakConfidence = 0.25,
                overlapSec = 35.0,
                pinnedToEdge = false,
                referenceVideoMs = 0L,
            ),
            verification = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = -15_000L,
                confidence = 0.89,
                secondPeakConfidence = 0.22,
                overlapSec = 20.0,
                pinnedToEdge = false,
                referenceVideoMs = 130_000L,
            ),
        )
        assertTrue("Unmapped mid-video skit drift must be rejected", midSkitDrift is MusicVideoAudioSync.SyncDecision.Rejected)

        // Tempo-drifted / sped-up upload (400ms drift > 250ms threshold) -> rejected.
        val tempoDrift = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 200_000L,
            candidateDurationMs = 200_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(0L, 0.88, 0.20, 30.0, false),
            verification = MusicVideoAudioSync.WindowMeasurement(400L, 0.85, 0.21, 20.0, false),
        )
        assertTrue("Tempo drift >250ms must be rejected", tempoDrift is MusicVideoAudioSync.SyncDecision.Rejected)

        // Missing verification window on a full-length track -> rejected.
        val missingVerify = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 200_000L,
            candidateDurationMs = 200_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(0L, 0.92, 0.20, 30.0, false),
            verification = null,
        )
        assertEquals(MusicVideoAudioSync.SyncDecision.Rejected("missing_verification_window"), missingVerify)

        // Edge-pinned peak -> rejected.
        val edgePinned = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 60_000L,
            candidateDurationMs = 60_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(-25_000L, 0.85, 0.20, 20.0, pinnedToEdge = true),
            verification = null,
        )
        assertEquals(MusicVideoAudioSync.SyncDecision.Rejected("opening_pinned_to_edge"), edgePinned)

        // Ambiguous repetitive peak -> rejected.
        val ambiguous = MusicVideoAudioSync.evaluateSync(
            title = "Song (Official Video)",
            videoDurationMs = 60_000L,
            candidateDurationMs = 60_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(0L, 0.65, secondPeakConfidence = 0.61, overlapSec = 25.0, pinnedToEdge = false),
            verification = null,
        )
        assertEquals(MusicVideoAudioSync.SyncDecision.Rejected("opening_ambiguous_peak"), ambiguous)
    }

    @Test
    fun `evaluateSync accepts verified multi-segment VersionTimeMap across mid-video skit and rejects disagreeing map`() {
        // Video has 0..60s song1, 60..75s spoken skit, 75..195s song2 (total 195s vs 180s studio).
        val map = VersionTimeMap(
            listOf(
                VersionTimeMap.Segment(fromStartMs = 0L, toStartMs = 0L, durationMs = 60_000L),
                VersionTimeMap.Segment(fromStartMs = 75_000L, toStartMs = 60_000L, durationMs = 120_000L),
            ),
        )

        val accepted = MusicVideoAudioSync.evaluateSync(
            title = "Thriller (Official Video)",
            videoDurationMs = 195_000L,
            candidateDurationMs = 180_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = 40L,
                confidence = 0.88,
                secondPeakConfidence = 0.20,
                overlapSec = 30.0,
                pinnedToEdge = false,
                referenceVideoMs = 10_000L,
            ),
            verification = MusicVideoAudioSync.WindowMeasurement(
                offsetMs = -14_940L, // map offset at 120s is 105s - 120s = -15_000ms; fine trim = +60ms
                confidence = 0.84,
                secondPeakConfidence = 0.18,
                overlapSec = 20.0,
                pinnedToEdge = false,
                referenceVideoMs = 120_000L,
            ),
            officialTimeMap = map,
            officialAudioDurationMs = 180_000L,
        )
        assertTrue("Verified multi-segment map must be accepted: $accepted", accepted is MusicVideoAudioSync.SyncDecision.Accepted)
        val alignment = (accepted as MusicVideoAudioSync.SyncDecision.Accepted).alignment
        assertTrue(alignment is MusicVideoAudioSync.Alignment.TimeMapped)
        // Before skit: audio 30s -> video ~30s; after skit: audio 90s -> video ~105s.
        assertTrue(abs(alignment.audioToVideoMs(30_000L) - 30_000L) <= 100L)
        assertTrue(abs(alignment.audioToVideoMs(90_000L) - 105_000L) <= 100L)

        // If acoustic verification disagrees with the map by 2 seconds, reject!
        val disagreed = MusicVideoAudioSync.evaluateSync(
            title = "Thriller (Official Video)",
            videoDurationMs = 195_000L,
            candidateDurationMs = 180_000L,
            opening = MusicVideoAudioSync.WindowMeasurement(0L, 0.88, 0.20, 30.0, false, referenceVideoMs = 10_000L),
            verification = MusicVideoAudioSync.WindowMeasurement(-13_000L, 0.84, 0.18, 20.0, false, referenceVideoMs = 120_000L),
            officialTimeMap = map,
            officialAudioDurationMs = 180_000L,
        )
        assertTrue("Disagreeing multi-segment map must be rejected", disagreed is MusicVideoAudioSync.SyncDecision.Rejected)
    }

    @Test
    fun `mapAudioToVideo holds picture paused before frame zero and past video end`() {
        val negativeLead = MusicVideoAudioSync.Alignment.Linear(videoMinusAudioMs = -2_000L)
        val beforeStart = MusicVideoAudioSync.mapAudioToVideo(negativeLead, audioPosMs = 500L, videoDurationMs = 200_000L)
        assertEquals(0L, beforeStart.positionMs)
        assertTrue("Video should hold at frame 0 while audio lead-in plays", beforeStart.holdPaused)

        val duringTrack = MusicVideoAudioSync.mapAudioToVideo(negativeLead, audioPosMs = 5_000L, videoDurationMs = 200_000L)
        assertEquals(3_000L, duringTrack.positionMs)
        assertFalse(duringTrack.holdPaused)

        val pastEnd = MusicVideoAudioSync.mapAudioToVideo(
            MusicVideoAudioSync.Alignment.Linear(videoMinusAudioMs = 5_000L),
            audioPosMs = 198_000L,
            videoDurationMs = 200_000L,
        )
        assertEquals(200_000L, pastEnd.positionMs)
        assertTrue("Video should hold paused once picture reaches end", pastEnd.holdPaused)
    }

    // ── Prefetched Mixes stuck on Opus regression tests ─────────────────────

    @Test
    fun `fresh playback open bypasses cached Mix Opus for owned Navidrome while mid-stream open stays safe`() {
        // Fresh open (position == 0) of a Mix track whose YouTube Opus was cached + pinned earlier.
        assertTrue(
            "Fresh open should bypass YouTube Opus cache and stale YouTube pin for owned Navidrome track",
            shouldBypassCacheForFreshNavidrome(
                position = 0L,
                isVideo = false,
                isForcedUpgrade = false,
                isForcedNavidrome = false,
                hasNavidromePin = false,
                hasYouTubeFallbackPin = false,
                navidromeActive = false,
                streamChoiceIsSubstitute = false,
                streamChoiceIsYouTube = true,
                heldByYouTubeCache = true,
                navidromeConfiguredAndPreferred = true,
                navidromeOffline = false,
                isDownloaded = false,
                substitutesRefused = false,
                hasNavidromeMatch = true,
            ),
        )

        // Mid-stream continuation / seek (position > 0) MUST NOT switch containers mid-stream!
        assertFalse(
            "Mid-stream continuation over YouTube cache must never bypass to Navidrome",
            shouldBypassCacheForFreshNavidrome(
                position = 45_000L,
                isVideo = false,
                isForcedUpgrade = false,
                isForcedNavidrome = false,
                hasNavidromePin = false,
                hasYouTubeFallbackPin = false,
                navidromeActive = false,
                streamChoiceIsSubstitute = false,
                streamChoiceIsYouTube = true,
                heldByYouTubeCache = true,
                navidromeConfiguredAndPreferred = true,
                navidromeOffline = false,
                isDownloaded = false,
                substitutesRefused = false,
                hasNavidromeMatch = true,
            ),
        )

        // Fresh open of a music video MUST NOT bypass without sync verification.
        assertFalse(
            "Unverified music video must start on YouTube audio rather than blindly bypassing to Navidrome",
            shouldBypassCacheForFreshNavidrome(
                position = 0L,
                isVideo = true,
                isForcedUpgrade = false,
                isForcedNavidrome = false,
                hasNavidromePin = false,
                hasYouTubeFallbackPin = false,
                navidromeActive = false,
                streamChoiceIsSubstitute = false,
                streamChoiceIsYouTube = false,
                heldByYouTubeCache = false,
                navidromeConfiguredAndPreferred = true,
                navidromeOffline = false,
                isDownloaded = false,
                substitutesRefused = false,
                hasNavidromeMatch = true,
            ),
        )

        // Verified forced Navidrome upgrade (including for a music video) MUST bypass AudioCache.
        assertTrue(
            "Forced Navidrome upgrade should bypass AudioCache cleanly",
            shouldBypassCacheForFreshNavidrome(
                position = 35_000L,
                isVideo = true,
                isForcedUpgrade = true,
                isForcedNavidrome = true,
                hasNavidromePin = false,
                hasYouTubeFallbackPin = false,
                navidromeActive = false,
                streamChoiceIsSubstitute = false,
                streamChoiceIsYouTube = true,
                heldByYouTubeCache = true,
                navidromeConfiguredAndPreferred = true,
                navidromeOffline = false,
                isDownloaded = false,
                substitutesRefused = false,
                hasNavidromeMatch = false,
            ),
        )

        // Forced addon upgrade stays on AudioCache (#hifi slot).
        assertFalse(
            shouldBypassCacheForFreshNavidrome(
                position = 0L,
                isVideo = true,
                isForcedUpgrade = true,
                isForcedNavidrome = false,
                hasNavidromePin = false,
                hasYouTubeFallbackPin = false,
                navidromeActive = false,
                streamChoiceIsSubstitute = false,
                streamChoiceIsYouTube = false,
                heldByYouTubeCache = false,
                navidromeConfiguredAndPreferred = true,
                navidromeOffline = false,
                isDownloaded = false,
                substitutesRefused = false,
                hasNavidromeMatch = true,
            ),
        )
    }

    @Test
    fun `youtubeOpusFloor never returns null so cached Mix Opus tracks allow 256k and 320k upgrades`() {
        val fallbackFloor = youtubeOpusFloor(null)
        assertEquals("opus", fallbackFloor.codec)
        assertEquals(160, fallbackFloor.kbps)

        assertTrue(
            "Navidrome Opus 256k transcode should clear worthSwapping against fallback YouTube Opus floor",
            SourceResolver.worthSwapping(StreamFormat(codec = "opus", kbps = 256), fallbackFloor),
        )
        assertTrue(
            "320k addon AAC should clear worthSwapping against fallback YouTube Opus floor",
            SourceResolver.worthSwapping(StreamFormat(codec = "aac", kbps = 320), fallbackFloor),
        )
        assertTrue(
            "FLAC should clear worthSwapping against fallback YouTube Opus floor",
            SourceResolver.worthSwapping(StreamFormat(codec = "flac", bitDepth = 16, sampleRateHz = 44_100), fallbackFloor),
        )
        assertEquals(132, youtubeOpusFloor(132).kbps)
    }

    @Test
    fun `RemoteAudioDataSource parses unencrypted HLS playlists, refuses encrypted ones, and parses Content-Range`() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.000,
            seg_001.m4s
            #EXTINF:4.000,
            seg_002.m4s
        """.trimIndent()
        val parsed = RemoteAudioDataSource.parseHlsPlaylist(playlist, "https://addon.example/dash/123/index.m3u8")
        assertNotNull(parsed)
        assertEquals("https://addon.example/dash/123/init.mp4", parsed!!.initializationUrl)
        assertEquals(
            listOf(
                "https://addon.example/dash/123/seg_001.m4s",
                "https://addon.example/dash/123/seg_002.m4s",
            ),
            parsed.mediaUrls,
        )
        assertEquals(listOf(4.0, 4.0), parsed.durationsSec)

        val encrypted = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="https://addon.example/key"
            #EXTINF:4.0,
            seg_001.m4s
        """.trimIndent()
        assertNull(
            "Encrypted HLS playlists must be refused for raw segment sync",
            RemoteAudioDataSource.parseHlsPlaylist(encrypted, "https://addon.example/dash/123/index.m3u8"),
        )

        assertEquals(42_500_000L, RemoteAudioDataSource.parseTotalSize("bytes 0-65535/42500000"))
        assertNull(RemoteAudioDataSource.parseTotalSize("bytes 0-65535/*"))
        assertNull(RemoteAudioDataSource.parseTotalSize(null))
    }
}
