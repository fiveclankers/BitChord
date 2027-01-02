package com.music.bitchord.connect

import com.music.bitchord.data.apple.AppleMusicConfig
import com.music.bitchord.data.apple.ApplePlaybackBridge
import com.music.bitchord.data.navidrome.NavidromeStreamPlan
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.playback.NavidromePlaybackBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConnectAppleProtocolTest {

    @Before
    fun setUp() {
        AppleMusicConfig.resetForTest()
        ApplePlaybackBridge.clearAll()
        NavidromePlaybackBridge.clearAll()
    }

    @After
    fun tearDown() {
        AppleMusicConfig.resetForTest()
        ApplePlaybackBridge.clearAll()
        NavidromePlaybackBridge.clearAll()
    }

    @Test
    fun `portable track ids accept youtube navidrome and apple digits only`() {
        assertTrue(isPortableTrackId("dQw4w9WgXcQ"))
        assertTrue(isPortableTrackId("navidrome:song-42"))
        assertTrue(isPortableTrackId("apple:1440857781"))
        assertTrue(isPortableTrackId("apple:0"))

        assertTrue(isAppleTrackId("apple:1440857781"))
        assertEquals("1440857781", appleCatalogIdFromKey("apple:1440857781"))
        assertEquals("apple:1440857781", appleTrackKey("1440857781"))
        assertEquals("apple:42", appleTrackKey("  42  "))

        assertFalse(isAppleTrackId("apple:"))
        assertFalse(isAppleTrackId("apple: "))
        assertFalse(isAppleTrackId("apple: 123"))
        assertFalse(isAppleTrackId("apple:i.abc123"))
        assertFalse(isAppleTrackId("apple:abc"))
        assertFalse(isAppleTrackId("apple:123abc"))
        assertFalse(isAppleTrackId("apple:-123"))
        assertFalse(isAppleTrackId("apple:12 34"))
        assertFalse(isAppleTrackId("APPLE:123"))
        assertNull(appleCatalogIdFromKey("apple:123abc"))
        assertNull(appleCatalogIdFromKey("apple:i.abc123"))
        assertNull(appleTrackKey("abc"))
        assertNull(appleTrackKey("i.abc123"))
        assertNull(appleTrackKey(""))

        assertFalse(isPortableTrackId("apple:"))
        assertFalse(isPortableTrackId("apple:notdigits"))
        assertFalse(isPortableTrackId("local:/music/track.m4a"))
        assertFalse(isPortableTrackId("src:addon1::999"))
    }

    @Test
    fun `wire ConnectTrack is backward compatible and round-trips isrc and fallbackYoutubeId`() {
        // Legacy peer JSON omitting fallbackYoutubeId and isrc must still decode cleanly.
        val legacyJson = """{"t":"state","active":true,"playing":true,"track":{"id":"dQw4w9WgXcQ","title":"Song","artist":"Artist"}}"""
        val decodedLegacy = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), legacyJson) as State
        assertEquals("dQw4w9WgXcQ", decodedLegacy.track?.id)
        assertNull(decodedLegacy.track?.fallbackYoutubeId)
        assertNull(decodedLegacy.track?.isrc)

        // When isrc is null, explicitNulls=false must omit it from the serialized frame.
        val plainTrack = ConnectTrack(id = "dQw4w9WgXcQ", title = "Song", artist = "Artist")
        val plainEncoded = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), State(active = true, playing = true, track = plainTrack))
        assertFalse(plainEncoded.contains("\"isrc\""))
        assertFalse(plainEncoded.contains("\"fallbackYoutubeId\""))

        // Portable Apple track with fallbackYoutubeId and isrc round-trips faithfully.
        val appleTrack = ConnectTrack(
            id = "apple:1440857781",
            title = "Instant Crush",
            artist = "Daft Punk",
            album = "Random Access Memories",
            durationMs = 337_000L,
            fallbackYoutubeId = "a5uQMwRMHcs",
            isrc = "USQX91300105",
        )
        val loadMsg = Load(
            tracks = listOf(appleTrack),
            index = 0,
            positionMs = 45_200L,
            playing = true,
            repeat = "all",
            shuffle = false,
        )
        val encoded = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), loadMsg)
        assertTrue(encoded.contains("\"id\":\"apple:1440857781\""))
        assertTrue(encoded.contains("\"fallbackYoutubeId\":\"a5uQMwRMHcs\""))
        assertTrue(encoded.contains("\"isrc\":\"USQX91300105\""))

        val decoded = ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), encoded) as Load
        assertEquals(loadMsg, decoded)
    }

    @Test
    fun `DesktopMirror matches YouTube track resolved to Apple on Sonora`() {
        val sentYoutube = ConnectTrack(id = "a5uQMwRMHcs", title = "Instant Crush", artist = "Daft Punk")
        val desktopApple = ConnectTrack(
            id = "apple:1440857781",
            title = "Instant Crush",
            artist = "Daft Punk",
            fallbackYoutubeId = "a5uQMwRMHcs",
            isrc = "USQX91300105",
        )
        assertTrue(sentYoutube.matches(desktopApple))
        assertTrue(desktopApple.matches(sentYoutube))

        val mirror = DesktopMirror()
        mirror.report(
            State(
                active = true,
                playing = true,
                track = desktopApple,
                positionMs = 12_000L,
                durationMs = 337_000L,
            ),
        )
        mirror.report(Queue(tracks = listOf(sentYoutube), index = 0))
        assertNotNull(mirror.matchingQueue())
        assertEquals(14_000L, mirror.position(now = 5_000L, receivedAt = 3_000L))
    }

    @Test
    fun `AppleMusicConfig defaults to opt-out and enforces auto-route gating`() {
        assertFalse(AppleMusicConfig.pairedSonoraEnabled.value)
        assertFalse(AppleMusicConfig.autoRouteToSonora.value)

        // Auto-route cannot be enabled while paired Sonora opt-in is off.
        AppleMusicConfig.setAutoRouteToSonora(true)
        assertFalse(AppleMusicConfig.autoRouteToSonora.value)

        // Turning opt-in on allows auto-route; turning opt-in off clears auto-route.
        AppleMusicConfig.setPairedSonoraEnabled(true)
        AppleMusicConfig.setAutoRouteToSonora(true)
        assertTrue(AppleMusicConfig.autoRouteToSonora.value)
        AppleMusicConfig.setPairedSonoraEnabled(false)
        assertFalse(AppleMusicConfig.autoRouteToSonora.value)
    }

    @Test
    fun `forgetting preferred PC disables auto-routing while forgetting unrelated PC preserves it`() {
        AppleMusicConfig.setPairedSonoraEnabled(true)
        AppleMusicConfig.setAutoRouteToSonora(true)
        AppleMusicConfig.setPreferredPeerId("pc-desk")

        // Forgetting an unrelated PC leaves preferred peer and auto-routing intact.
        assertFalse(AppleMusicConfig.onPeerForgotten("pc-livingroom"))
        assertEquals("pc-desk", AppleMusicConfig.preferredPeerId.value)
        assertTrue(AppleMusicConfig.autoRouteToSonora.value)
        assertTrue(AppleMusicConfig.pairedSonoraEnabled.value)

        // Forgetting the explicitly preferred PC disables auto-routing and clears preferred peer
        // so remaining PCs are never silently auto-routed to.
        assertTrue(AppleMusicConfig.onPeerForgotten("pc-desk"))
        assertNull(AppleMusicConfig.preferredPeerId.value)
        assertFalse(AppleMusicConfig.autoRouteToSonora.value)
        assertTrue(AppleMusicConfig.pairedSonoraEnabled.value)
        assertNull(
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = listOf("pc-other"),
                pairedSonoraEnabled = AppleMusicConfig.pairedSonoraEnabled.value &&
                    AppleMusicConfig.autoRouteToSonora.value,
                preferredPeerId = AppleMusicConfig.preferredPeerId.value,
            ),
        )

        // When no specific PC was chosen ("Any connected PC"), forgetting a PC leaves auto-route untouched.
        AppleMusicConfig.setAutoRouteToSonora(true)
        assertFalse(AppleMusicConfig.onPeerForgotten("pc-other"))
        assertNull(AppleMusicConfig.preferredPeerId.value)
        assertTrue(AppleMusicConfig.autoRouteToSonora.value)
    }

    @Test
    fun `resolveTargetPeerId enforces strict preferred peer and uses Any PC only when unset`() {
        assertNull(
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = listOf("pc-1", "pc-2"),
                pairedSonoraEnabled = false,
                preferredPeerId = "pc-2",
            ),
        )
        assertEquals(
            "pc-2",
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = listOf("pc-1", "pc-2"),
                pairedSonoraEnabled = true,
                preferredPeerId = "pc-2",
            ),
        )
        // Strict preferred peer: if the explicitly chosen PC is offline, never route to another PC.
        assertNull(
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = listOf("pc-1", "pc-2"),
                pairedSonoraEnabled = true,
                preferredPeerId = "pc-offline",
            ),
        )
        // Only when no preference is set ("Any connected PC") does it pick the first connected PC.
        assertEquals(
            "pc-1",
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = listOf("pc-1", "pc-2"),
                pairedSonoraEnabled = true,
                preferredPeerId = null,
            ),
        )
        assertEquals(
            "pc-1",
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = listOf("pc-1", "pc-2"),
                pairedSonoraEnabled = true,
                preferredPeerId = "   ",
            ),
        )
        assertNull(
            AppleMusicConfig.resolveTargetPeerId(
                connectedPeerIds = emptyList(),
                pairedSonoraEnabled = true,
                preferredPeerId = null,
            ),
        )
    }

    @Test
    fun `shouldCommitAutoRoute re-checks live media item play intent settings output and peer`() {
        val base = AppleMusicConfig.AutoRouteCommitCheck(
            expectedMediaId = "a5uQMwRMHcs",
            currentMediaId = "a5uQMwRMHcs",
            expectedTargetPeerId = "pc-desk",
            currentTargetPeerId = "pc-desk",
            isPlaying = true,
            pairedSonoraEnabled = true,
            autoRouteToSonora = true,
            hasActiveRemoteOutput = false,
            inListenTogetherParty = false,
            incomingLoadActive = false,
            localOverrideActive = false,
            rejectedByPeer = false,
            isLocalOrDownloaded = false,
            isVideo = false,
            isPodcast = false,
            isNavidromeKey = false,
            navidromeConfiguredAndEnabled = true,
            navidromePreferOwnedOnYouTube = true,
            navidromeProbeState = ProbeState.ONLINE,
            navidromeLibraryMatch = false,
        )
        assertTrue(AppleMusicConfig.shouldCommitAutoRoute(base))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(currentMediaId = "otherTrack1")))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(currentMediaId = null)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(isPlaying = false)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(currentTargetPeerId = "pc-other")))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(currentTargetPeerId = null)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(pairedSonoraEnabled = false)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(autoRouteToSonora = false)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(hasActiveRemoteOutput = true)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(inListenTogetherParty = true)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(incomingLoadActive = true)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(localOverrideActive = true)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(isLocalOrDownloaded = true)))
        assertFalse(AppleMusicConfig.shouldCommitAutoRoute(base.copy(navidromeLibraryMatch = true)))
    }

    @Test
    fun `auto-route policy enforces Navidrome greater than Apple Music greater than YouTube`() {
        fun evaluate(
            mediaId: String = "a5uQMwRMHcs",
            pairedSonoraEnabled: Boolean = true,
            autoRouteToSonora: Boolean = true,
            hasTargetPeer: Boolean = true,
            isPlaying: Boolean = true,
            isLocalOrDownloaded: Boolean = false,
            isVideo: Boolean = false,
            isPodcast: Boolean = false,
            hasActiveRemoteOutput: Boolean = false,
            inListenTogetherParty: Boolean = false,
            localOverrideActive: Boolean = false,
            rejectedByPeer: Boolean = false,
            isNavidromeKey: Boolean = false,
            navidromeConfiguredAndEnabled: Boolean = true,
            navidromePreferOwnedOnYouTube: Boolean = true,
            navidromeProbeState: ProbeState = ProbeState.ONLINE,
            navidromeLibraryMatch: Boolean = false,
        ) = AppleMusicConfig.shouldAutoRouteToSonora(
            mediaId = mediaId,
            pairedSonoraEnabled = pairedSonoraEnabled,
            autoRouteToSonora = autoRouteToSonora,
            hasTargetPeer = hasTargetPeer,
            isPlaying = isPlaying,
            isLocalOrDownloaded = isLocalOrDownloaded,
            isVideo = isVideo,
            isPodcast = isPodcast,
            hasActiveRemoteOutput = hasActiveRemoteOutput,
            inListenTogetherParty = inListenTogetherParty,
            localOverrideActive = localOverrideActive,
            rejectedByPeer = rejectedByPeer,
            isNavidromeKey = isNavidromeKey,
            navidromeConfiguredAndEnabled = navidromeConfiguredAndEnabled,
            navidromePreferOwnedOnYouTube = navidromePreferOwnedOnYouTube,
            navidromeProbeState = navidromeProbeState,
            navidromeLibraryMatch = navidromeLibraryMatch,
        )

        // YouTube track with no Navidrome match routes to paired Sonora (Apple > YouTube).
        assertTrue(evaluate(mediaId = "a5uQMwRMHcs", navidromeLibraryMatch = false))

        // Portable Apple track with no Navidrome match routes to paired Sonora.
        assertTrue(evaluate(mediaId = "apple:1440857781", navidromeLibraryMatch = false))

        // Navidrome > Apple Music: online Navidrome match stays local!
        assertFalse(evaluate(mediaId = "a5uQMwRMHcs", navidromeLibraryMatch = true, navidromeProbeState = ProbeState.ONLINE))
        assertFalse(evaluate(mediaId = "apple:1440857781", navidromeLibraryMatch = true, navidromeProbeState = ProbeState.UNKNOWN))

        // Direct Navidrome key stays local when Navidrome is not offline.
        assertFalse(evaluate(mediaId = "navidrome:42", isNavidromeKey = true, navidromeProbeState = ProbeState.ONLINE))

        // When Navidrome is OFFLINE, Apple via paired Sonora can take over!
        assertTrue(evaluate(mediaId = "a5uQMwRMHcs", navidromeLibraryMatch = true, navidromeProbeState = ProbeState.OFFLINE))

        // Respects opt-in, user take-back, rejection, videos, downloads, and active remotes.
        assertFalse(evaluate(pairedSonoraEnabled = false))
        assertFalse(evaluate(autoRouteToSonora = false))
        assertFalse(evaluate(hasTargetPeer = false))
        assertFalse(evaluate(isPlaying = false))
        assertFalse(evaluate(isLocalOrDownloaded = true))
        assertFalse(evaluate(isVideo = true))
        assertFalse(evaluate(isPodcast = true))
        assertFalse(evaluate(hasActiveRemoteOutput = true))
        assertFalse(evaluate(inListenTogetherParty = true))
        assertFalse(evaluate(localOverrideActive = true))
        assertFalse(evaluate(rejectedByPeer = true))
        assertFalse(evaluate(mediaId = "src:addon::123"))
    }

    @Test
    fun `ApplePlaybackBridge stores fallback YouTube id normalized ISRC and pinned renditions`() {
        val appleKey = "apple:1440857781"
        ApplePlaybackBridge.recordFallbackYoutubeId(appleKey, "a5uQMwRMHcs")
        assertEquals("a5uQMwRMHcs", ApplePlaybackBridge.fallbackYoutubeId(appleKey))

        // Invalid fallback IDs clear/do not pollute fallback lookup.
        ApplePlaybackBridge.recordFallbackYoutubeId(appleKey, "navidrome:99")
        assertNull(ApplePlaybackBridge.fallbackYoutubeId(appleKey))

        // ISRC normalization strips dashes and uppercases.
        ApplePlaybackBridge.recordIsrc(appleKey, "us-qx9-13-00105")
        assertEquals("USQX91300105", ApplePlaybackBridge.isrcFor(appleKey))
        ApplePlaybackBridge.recordIsrc("a5uQMwRMHcs", "bad!")
        assertNull(ApplePlaybackBridge.isrcFor("a5uQMwRMHcs"))

        // Pinned Navidrome vs YouTube fallback rendition tracking.
        val plan = NavidromeStreamPlan(
            url = "https://music.example/stream?id=42",
            isTranscoded = false,
            codecLabel = "FLAC",
            detailLabel = "Raw FLAC",
            track = NavidromeTrack(id = "42", title = "Instant Crush", artist = "Daft Punk", album = "RAM"),
        )
        ApplePlaybackBridge.pinNavidrome(appleKey, plan, "42")
        assertTrue(ApplePlaybackBridge.isNavidromeResolved(appleKey))
        assertTrue(ApplePlaybackBridge.pinnedRendition(appleKey) is ApplePlaybackBridge.PinnedRendition.Navidrome)

        ApplePlaybackBridge.pinYouTubeFallback(
            mediaId = appleKey,
            url = "https://googlevideo.example/audio",
            headers = mapOf("User-Agent" to "Test"),
            format = StreamFormat(codec = "Opus", kbps = 160),
            fallbackVideoId = "a5uQMwRMHcs",
        )
        assertFalse(ApplePlaybackBridge.isNavidromeResolved(appleKey))
        val pinnedYt = ApplePlaybackBridge.pinnedRendition(appleKey) as ApplePlaybackBridge.PinnedRendition.YouTubeFallback
        assertEquals("a5uQMwRMHcs", pinnedYt.fallbackVideoId)

        ApplePlaybackBridge.clearPin(appleKey)
        assertNull(ApplePlaybackBridge.pinnedRendition(appleKey))
    }

    @Test
    fun `apple to navidrome fallback sets confirmed Navidrome id for scrobble dedupe and clears on YouTube fallback`() {
        val appleKey = "apple:1440857781"
        val plan = NavidromeStreamPlan(
            url = "https://music.example/stream?id=nd-42",
            isTranscoded = false,
            codecLabel = "FLAC",
            detailLabel = "Raw FLAC",
            track = NavidromeTrack(id = "nd-42", title = "Instant Crush", artist = "Daft Punk", album = "RAM"),
        )

        // When Apple local fallback resolves to Navidrome, both bridges confirm the Navidrome song id.
        NavidromePlaybackBridge.recordMatch(appleKey, "nd-42")
        NavidromePlaybackBridge.pinNavidrome(appleKey, plan)
        ApplePlaybackBridge.pinNavidrome(appleKey, plan, "nd-42")

        assertTrue(NavidromePlaybackBridge.isConfirmedNavidromeStream(appleKey))
        assertEquals("nd-42", NavidromePlaybackBridge.matchedSongId(appleKey))
        assertTrue(ApplePlaybackBridge.isNavidromeResolved(appleKey))

        // When falling back to YouTube (Navidrome offline or stream error), Navidrome confirmation clears cleanly.
        NavidromePlaybackBridge.clearMatch(appleKey)
        NavidromePlaybackBridge.pinYouTubeFallback(
            mediaId = appleKey,
            url = "https://googlevideo.example/audio",
            headers = mapOf("User-Agent" to "Test"),
            format = StreamFormat(codec = "Opus", kbps = 160),
            fallbackVideoId = "a5uQMwRMHcs",
        )
        ApplePlaybackBridge.pinYouTubeFallback(
            mediaId = appleKey,
            url = "https://googlevideo.example/audio",
            headers = mapOf("User-Agent" to "Test"),
            format = StreamFormat(codec = "Opus", kbps = 160),
            fallbackVideoId = "a5uQMwRMHcs",
        )

        assertFalse(NavidromePlaybackBridge.isConfirmedNavidromeStream(appleKey))
        assertNull(NavidromePlaybackBridge.matchedSongId(appleKey))
        assertFalse(ApplePlaybackBridge.isNavidromeResolved(appleKey))
        assertTrue(ApplePlaybackBridge.pinnedRendition(appleKey) is ApplePlaybackBridge.PinnedRendition.YouTubeFallback)
    }

    @Test
    fun appleHandoffRetainsSelectedAddonAndHeadersAcrossSeeks() {
        val id = "apple:12345"
        val stream = SourceStream("https://example.invalid/audio", headers = mapOf("Accept" to "audio/flac"))
        ApplePlaybackBridge.pinAddon(id, stream, "Library")
        val pinned = ApplePlaybackBridge.pinnedRendition(id) as ApplePlaybackBridge.PinnedRendition.Addon
        assertEquals("Library", pinned.name)
        assertEquals(stream, pinned.stream)
        assertFalse(ApplePlaybackBridge.isNavidromeResolved(id))
        ApplePlaybackBridge.clearPin(id)
        assertNull(ApplePlaybackBridge.pinnedRendition(id))
    }
}
