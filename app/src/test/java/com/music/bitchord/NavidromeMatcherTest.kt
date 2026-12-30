package com.music.bitchord

import com.music.bitchord.connect.ConnectProtocol
import com.music.bitchord.connect.ConnectTrack
import com.music.bitchord.connect.isPortableTrackId
import com.music.bitchord.data.navidrome.MobileStreamPolicy
import com.music.bitchord.data.navidrome.NavidromeClient
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromeMatchKind
import com.music.bitchord.data.navidrome.NavidromeMatcher
import com.music.bitchord.data.navidrome.NavidromeProbe
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.navidrome.ProbeSnapshot
import com.music.bitchord.data.navidrome.ProbeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavidromeMatcherTest {

    private fun track(
        id: String,
        title: String,
        artist: String,
        album: String = "Album",
        durationSec: Int = 200,
        isrc: String? = null,
        sizeBytes: Long = 35L * 1024L * 1024L,
        bitRateKbps: Int? = 950,
        suffix: String = "flac",
    ) = NavidromeTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationSec = durationSec,
        isrc = isrc,
        sizeBytes = sizeBytes,
        bitRateKbps = bitRateKbps,
        suffix = suffix,
    )

    @Test
    fun isrcMatchIgnoresAlbumAndNormalizesFormatting() {
        val library = listOf(
            track(
                id = "t1",
                title = "Yellow",
                artist = "Coldplay",
                album = "Parachutes",
                durationSec = 269,
                isrc = "GB-AYE-00-00267",
            ),
        )
        val match = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Yellow (Completely Different Release Title)",
            artist = "Coldplay",
            durationSec = 271,
            isrc = "gbaye0000267",
        )
        assertNotNull(match)
        assertEquals("t1", match!!.track.id)
        assertEquals(NavidromeMatchKind.ISRC, match.kind)
        assertTrue(match.score >= 0.95f)
    }

    @Test
    fun isrcRejectsLargeDurationMismatch() {
        val library = listOf(
            track(
                id = "preview",
                title = "Yellow",
                artist = "Coldplay",
                durationSec = 30,
                isrc = "GBAYE0000267",
            ),
        )
        val match = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Yellow",
            artist = "Coldplay",
            durationSec = 269,
            isrc = "GBAYE0000267",
        )
        assertNull(match)
    }

    @Test
    fun fuzzyMatchIgnoresAlbumAndRemasterTags() {
        val library = listOf(
            track(
                id = "yellow-lp",
                title = "Yellow (2011 Remaster)",
                artist = "Coldplay",
                album = "Parachutes (Deluxe)",
                durationSec = 269,
            ),
        )
        val match = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Yellow",
            artist = "Coldplay",
            durationSec = 270,
        )
        assertNotNull(match)
        assertEquals("yellow-lp", match!!.track.id)
        assertEquals(NavidromeMatchKind.FUZZY, match.kind)
    }

    @Test
    fun fuzzyMatchHandlesFeaturingAndDiacritics() {
        val library = listOf(
            track(
                id = "maritza",
                title = "La Maritza",
                artist = "Sylvie Vartan",
                album = "Les Annees 60",
                durationSec = 216,
            ),
            track(
                id = "collab",
                title = "Fix You",
                artist = "Coldplay, Guest Artist",
                album = "X&Y",
                durationSec = 295,
            ),
        )
        val maritzaMatch = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Lá Maritzà (Remastered)",
            artist = "Sylvie Vartan",
            durationSec = 217,
        )
        assertNotNull(maritzaMatch)
        assertEquals("maritza", maritzaMatch!!.track.id)

        val featMatch = NavidromeMatcher.findMatch(
            tracks = library,
            title = "Fix You (feat. Guest Artist) [Official Audio]",
            artist = "Coldplay",
            durationSec = 294,
        )
        assertNotNull(featMatch)
        assertEquals("collab", featMatch!!.track.id)

        val artistSplitMatch = NavidromeMatcher.findMatch(
            tracks = listOf(
                track(id = "split", title = "Duet Song", artist = "Alice & Bob / Carol", durationSec = 200),
            ),
            title = "Duet Song",
            artist = "Alice x Dave",
            durationSec = 200,
        )
        assertNotNull(artistSplitMatch)
        assertEquals("split", artistSplitMatch!!.track.id)
    }

    @Test
    fun fuzzyMatchStripsNeutralEditionTags() {
        val library = listOf(
            track(id = "base", title = "Yellow", artist = "Coldplay", durationSec = 269),
        )
        val neutralVariants = listOf(
            "Yellow (Deluxe)",
            "Yellow (Explicit)",
            "Yellow [Official Audio]",
            "Yellow [Official Video]",
            "Yellow (Lyric Video)",
            "Yellow (Mono)",
            "Yellow (Stereo)",
            "Yellow (Radio Edit)",
            "Yellow (Single Version)",
            "Yellow (Bonus Track)",
        )
        for (variant in neutralVariants) {
            val match = NavidromeMatcher.findMatch(library, variant, "Coldplay", 269)
            assertNotNull("Expected match for $variant", match)
            assertEquals("base", match!!.track.id)
        }
    }

    @Test
    fun fuzzyRejectsLiveAcousticRemixInstrumentalDemoSpedSlowedMismatches() {
        val studioLibrary = listOf(
            track(id = "studio", title = "Yellow", artist = "Coldplay", durationSec = 269),
        )
        val distinctTakes = listOf(
            "Yellow (Live)",
            "Yellow (Live at Wembley)",
            "Yellow (Acoustic)",
            "Yellow (Remix)",
            "Yellow (Instrumental)",
            "Yellow (Demo)",
            "Yellow (Sped Up)",
            "Yellow (Slowed)",
            "Yellow (Slowed + Reverb)",
            "Yellow - Live",
        )
        for (take in distinctTakes) {
            assertNull(
                "Studio must not match $take",
                NavidromeMatcher.findMatch(studioLibrary, take, "Coldplay", 269),
            )
            val takeLibrary = listOf(track(id = "take", title = take, artist = "Coldplay", durationSec = 269))
            assertNull(
                "$take must not match studio",
                NavidromeMatcher.findMatch(takeLibrary, "Yellow", "Coldplay", 269),
            )
        }
    }

    @Test
    fun fuzzyDurationBoundsAreEnforced() {
        val library = listOf(
            track(id = "exact", title = "Yellow", artist = "Coldplay", durationSec = 269),
        )
        // Exact normalized title + artist allows up to +/- 6s.
        assertNotNull(NavidromeMatcher.findMatch(library, "Yellow", "Coldplay", 275))
        assertNull(NavidromeMatcher.findMatch(library, "Yellow", "Coldplay", 276))

        // Non-exact artist (shared rather than exact) tightens limit to +/- 4s.
        val sharedLibrary = listOf(
            track(id = "shared", title = "Yellow", artist = "Coldplay, Guest", durationSec = 269),
        )
        assertNotNull(NavidromeMatcher.findMatch(sharedLibrary, "Yellow", "Coldplay", 273))
        assertNull(NavidromeMatcher.findMatch(sharedLibrary, "Yellow", "Coldplay", 274))
    }

    @Test
    fun fuzzyRejectsDifferentArtistAndNumberedTitles() {
        val library = listOf(
            track(id = "cover", title = "Yellow", artist = "Someone Else", durationSec = 269),
            track(id = "pt1", title = "Symphony Part 1", artist = "Composer", durationSec = 200),
            track(id = "ch10", title = "Chapter 10", artist = "Narrator", durationSec = 200),
        )
        assertNull(NavidromeMatcher.findMatch(library, "Yellow", "Coldplay", 269))
        assertNull(NavidromeMatcher.findMatch(library, "Symphony Part 2", "Composer", 200))
        assertNull(NavidromeMatcher.findMatch(library, "Chapter 11", "Narrator", 200))
    }

    @Test
    fun fuzzyPicksBestDuplicateAndMatchesViaIndex() {
        val low = track(id = "mp3", title = "Yellow", artist = "Coldplay", album = "Hits", durationSec = 269, bitRateKbps = 320, sizeBytes = 9_000_000L, suffix = "mp3")
        val flac = track(id = "flac", title = "Yellow", artist = "Coldplay", album = "Parachutes", durationSec = 269, bitRateKbps = 1000, sizeBytes = 32_000_000L, suffix = "flac")
        val index = NavidromeMatcher.Index(listOf(low, flac))
        val indexedMatch = index.findMatch("Yellow (2011 Remaster)", "Coldplay", 269)
        assertNotNull(indexedMatch)
        assertEquals("flac", indexedMatch!!.track.id)
    }

    @Test
    fun trackKeyRoundTrip() {
        val key = NavidromeIndex.trackKey("song-abc-123")
        assertEquals("navidrome:song-abc-123", key)
        assertTrue(NavidromeIndex.isNavidromeKey(key))
        assertEquals("song-abc-123", NavidromeIndex.songIdFromKey(key))
        assertFalse(NavidromeIndex.isNavidromeKey("webdav:https://example.com/a.flac"))
        assertNull(NavidromeIndex.songIdFromKey("webdav:https://example.com/a.flac"))
        assertNull(NavidromeIndex.songIdFromKey("navidrome:"))
        assertNull(NavidromeIndex.songIdFromKey("dQw4w9WgXcQ"))
    }

    @Test
    fun buildStreamPlanSelectsRawOnWifiAndOpusOnMobileOrOversize() {
        val largeFlac = track(
            id = "hi-res",
            title = "Long Track",
            artist = "Artist",
            durationSec = 600,
            sizeBytes = 198_400_000L,
            suffix = "flac",
        )
        val mediumFlac = track(
            id = "cd-flac",
            title = "Normal Track",
            artist = "Artist",
            durationSec = 240,
            sizeBytes = 40L * 1024L * 1024L,
            suffix = "flac",
        )

        val wifiSmart = NavidromeClient.buildStreamPlan(
            track = largeFlac,
            isMeteredMobile = false,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.SMART_OPUS_256,
            largeFileThresholdMb = 60,
        )
        assertFalse(wifiSmart.isTranscoded)
        assertEquals("FLAC", wifiSmart.codecLabel)
        assertTrue(wifiSmart.url.contains("format=raw"))
        assertFalse(wifiSmart.url.contains("format=opus"))
        assertTrue(wifiSmart.detailLabel.startsWith("Raw FLAC"))

        val wifiAlwaysOpus = NavidromeClient.buildStreamPlan(
            track = mediumFlac,
            isMeteredMobile = false,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_OPUS_256,
            largeFileThresholdMb = 60,
        )
        assertTrue(wifiAlwaysOpus.isTranscoded)
        assertEquals("OPUS 256k", wifiAlwaysOpus.codecLabel)
        assertTrue(wifiAlwaysOpus.url.contains("format=opus"))
        assertTrue(wifiAlwaysOpus.url.contains("maxBitRate=256"))
        assertTrue(wifiAlwaysOpus.detailLabel.contains("policy"))

        val mobileAlwaysOpus = NavidromeClient.buildStreamPlan(
            track = mediumFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_OPUS_256,
            largeFileThresholdMb = 60,
        )
        assertTrue(mobileAlwaysOpus.isTranscoded)
        assertEquals("OPUS 256k", mobileAlwaysOpus.codecLabel)
        assertTrue(mobileAlwaysOpus.url.contains("format=opus"))
        assertTrue(mobileAlwaysOpus.url.contains("maxBitRate=256"))
        assertTrue(mobileAlwaysOpus.detailLabel.contains("policy"))

        val wifiAlwaysOpusThresholdOff = NavidromeClient.buildStreamPlan(
            track = largeFlac,
            isMeteredMobile = false,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_OPUS_256,
            largeFileThresholdMb = 0,
        )
        assertTrue(wifiAlwaysOpusThresholdOff.isTranscoded)
        assertEquals("OPUS 256k", wifiAlwaysOpusThresholdOff.codecLabel)

        val mobileSmart = NavidromeClient.buildStreamPlan(
            track = largeFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.SMART_OPUS_256,
            largeFileThresholdMb = 60,
        )
        assertTrue(mobileSmart.isTranscoded)
        assertEquals("OPUS 256k", mobileSmart.codecLabel)
        assertTrue(mobileSmart.url.contains("format=opus"))
        assertTrue(mobileSmart.url.contains("maxBitRate=256"))
        assertTrue(mobileSmart.detailLabel.contains("mobile"))

        val mobileSmartThresholdOff = NavidromeClient.buildStreamPlan(
            track = mediumFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.SMART_OPUS_256,
            largeFileThresholdMb = 0,
        )
        assertTrue(mobileSmartThresholdOff.isTranscoded)
        assertEquals("OPUS 256k", mobileSmartThresholdOff.codecLabel)

        val wifiRawLarge = NavidromeClient.buildStreamPlan(
            track = largeFlac,
            isMeteredMobile = false,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_RAW_FLAC,
            largeFileThresholdMb = 60,
        )
        assertFalse(wifiRawLarge.isTranscoded)
        assertEquals("FLAC", wifiRawLarge.codecLabel)
        assertTrue(wifiRawLarge.url.contains("format=raw"))

        val mobileRawUnderThreshold = NavidromeClient.buildStreamPlan(
            track = mediumFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_RAW_FLAC,
            largeFileThresholdMb = 60,
        )
        assertFalse(mobileRawUnderThreshold.isTranscoded)
        assertEquals("FLAC", mobileRawUnderThreshold.codecLabel)

        val exactThresholdFlac = mediumFlac.copy(sizeBytes = 60L * 1024L * 1024L)
        val mobileRawAtThreshold = NavidromeClient.buildStreamPlan(
            track = exactThresholdFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_RAW_FLAC,
            largeFileThresholdMb = 60,
        )
        assertFalse(mobileRawAtThreshold.isTranscoded)
        assertEquals("FLAC", mobileRawAtThreshold.codecLabel)

        val mobileRawJustOverThreshold = NavidromeClient.buildStreamPlan(
            track = exactThresholdFlac.copy(sizeBytes = 60L * 1024L * 1024L + 1L),
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_RAW_FLAC,
            largeFileThresholdMb = 60,
        )
        assertTrue(mobileRawJustOverThreshold.isTranscoded)
        assertEquals("OPUS 256k", mobileRawJustOverThreshold.codecLabel)
        assertTrue(mobileRawJustOverThreshold.detailLabel.contains("mobile > 60 MB"))

        val mobileRawOverThreshold = NavidromeClient.buildStreamPlan(
            track = largeFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_RAW_FLAC,
            largeFileThresholdMb = 60,
        )
        assertTrue(mobileRawOverThreshold.isTranscoded)
        assertEquals("OPUS 256k", mobileRawOverThreshold.codecLabel)
        assertTrue(mobileRawOverThreshold.url.contains("format=opus"))
        assertTrue(mobileRawOverThreshold.detailLabel.contains("mobile > 60 MB"))

        val mobileRawThresholdOff = NavidromeClient.buildStreamPlan(
            track = largeFlac,
            isMeteredMobile = true,
            url = "https://music.example.com",
            username = "alice",
            password = "secret",
            policy = MobileStreamPolicy.ALWAYS_RAW_FLAC,
            largeFileThresholdMb = 0,
        )
        assertFalse(mobileRawThresholdOff.isTranscoded)
        assertEquals("FLAC", mobileRawThresholdOff.codecLabel)
        assertTrue(mobileRawThresholdOff.url.contains("format=raw"))
        assertFalse(mobileRawThresholdOff.url.contains("format=opus"))
    }

    @Test
    fun probeSummaryFormatting() {
        assertEquals("Not checked", NavidromeProbe.formatSummary(ProbeSnapshot(ProbeState.UNKNOWN)))
        assertEquals(
            "Online · 38 ms",
            NavidromeProbe.formatSummary(ProbeSnapshot(ProbeState.ONLINE, latencyMs = 38)),
        )
        assertEquals(
            "Offline · timeout",
            NavidromeProbe.formatSummary(ProbeSnapshot(ProbeState.OFFLINE, error = "timeout")),
        )
    }

    @Test
    fun connectPortabilityAndFallbackSerialization() {
        assertTrue(isPortableTrackId("dQw4w9WgXcQ"))
        assertTrue(isPortableTrackId("navidrome:song-abc-123"))
        assertFalse(isPortableTrackId("navidrome:"))
        assertFalse(isPortableTrackId("navidrome:   "))
        assertFalse(isPortableTrackId("src:addon::track1"))
        assertFalse(isPortableTrackId("content://media/external/audio/media/42"))
        assertFalse(isPortableTrackId("short"))

        // v1 track payload without fallbackYoutubeId must decode with null fallback.
        val v1Decoded = ConnectProtocol.json.decodeFromString(
            ConnectTrack.serializer(),
            """{"id":"dQw4w9WgXcQ","title":"Never Gonna Give You Up","artist":"Rick Astley"}""",
        )
        assertEquals("dQw4w9WgXcQ", v1Decoded.id)
        assertNull(v1Decoded.fallbackYoutubeId)

        // Navidrome-resolved track carries fallbackYoutubeId across JSON round-trip.
        val navTrack = ConnectTrack(
            id = "navidrome:song-42",
            title = "Yellow",
            artist = "Coldplay",
            fallbackYoutubeId = "yKNxeF4KMsY",
        )
        val encoded = ConnectProtocol.json.encodeToString(ConnectTrack.serializer(), navTrack)
        assertTrue(encoded.contains("\"fallbackYoutubeId\":\"yKNxeF4KMsY\""))
        val roundTripped = ConnectProtocol.json.decodeFromString(ConnectTrack.serializer(), encoded)
        assertEquals(navTrack, roundTripped)
    }
}
