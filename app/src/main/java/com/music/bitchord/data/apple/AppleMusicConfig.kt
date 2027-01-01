package com.music.bitchord.data.apple

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.connect.isAppleTrackId
import com.music.bitchord.connect.isPortableTrackId
import com.music.bitchord.data.navidrome.ProbeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent configuration and routing policy for paired Sonora Apple Music
 * playback on Aria.
 *
 * Aria controls Sonora's own signed-in Apple Music provider over BitChord
 * Connect while audio plays from the paired desktop device. Source priority
 * remains:
 *   Navidrome (when online & matched) > Apple Music (paired Sonora) > YouTube Music.
 */
object AppleMusicConfig {

    private const val PREFS_NAME = "bitchord_apple_music"
    private const val KEY_PAIRED_SONORA_ENABLED = "paired_sonora_enabled"
    private const val KEY_AUTO_ROUTE_TO_SONORA = "auto_route_to_sonora"
    private const val KEY_PREFERRED_PEER_ID = "preferred_peer_id"

    @Volatile
    private var prefs: SharedPreferences? = null

    /** Explicit opt-in for controlling Apple Music playback through a paired Sonora PC. */
    private val _pairedSonoraEnabled = MutableStateFlow(false)
    val pairedSonoraEnabled: StateFlow<Boolean> = _pairedSonoraEnabled.asStateFlow()

    /**
     * Explicit opt-in for automatically handing eligible tracks from Aria to a
     * connected paired Sonora PC when Navidrome does not serve them locally.
     */
    private val _autoRouteToSonora = MutableStateFlow(false)
    val autoRouteToSonora: StateFlow<Boolean> = _autoRouteToSonora.asStateFlow()

    /** Optional preferred paired Sonora peer id; null picks the first connected peer. */
    private val _preferredPeerId = MutableStateFlow<String?>(null)
    val preferredPeerId: StateFlow<String?> = _preferredPeerId.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        val store = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = store
        _pairedSonoraEnabled.value = store.getBoolean(KEY_PAIRED_SONORA_ENABLED, false)
        _autoRouteToSonora.value = store.getBoolean(KEY_AUTO_ROUTE_TO_SONORA, false)
        _preferredPeerId.value = store.getString(KEY_PREFERRED_PEER_ID, null)?.takeIf { it.isNotBlank() }
    }

    fun setPairedSonoraEnabled(enabled: Boolean) {
        _pairedSonoraEnabled.value = enabled
        if (!enabled && _autoRouteToSonora.value) {
            _autoRouteToSonora.value = false
            prefs?.edit()
                ?.putBoolean(KEY_PAIRED_SONORA_ENABLED, false)
                ?.putBoolean(KEY_AUTO_ROUTE_TO_SONORA, false)
                ?.apply()
            return
        }
        prefs?.edit()?.putBoolean(KEY_PAIRED_SONORA_ENABLED, enabled)?.apply()
    }

    fun setAutoRouteToSonora(enabled: Boolean) {
        val effective = enabled && _pairedSonoraEnabled.value
        _autoRouteToSonora.value = effective
        prefs?.edit()?.putBoolean(KEY_AUTO_ROUTE_TO_SONORA, effective)?.apply()
    }

    fun setPreferredPeerId(peerId: String?) {
        val clean = peerId?.trim()?.takeIf { it.isNotEmpty() }
        _preferredPeerId.value = clean
        prefs?.edit()?.putString(KEY_PREFERRED_PEER_ID, clean)?.apply()
    }

    /**
     * Handles forgetting a paired PC. Only when [peerId] matches the explicitly
     * chosen preferred PC, disables auto-routing *before* clearing the preferred
     * PC so forgetting that computer never silently widens auto-routing to another
     * connected PC. Unrelated peers leave settings untouched.
     */
    fun onPeerForgotten(peerId: String): Boolean {
        if (_preferredPeerId.value != peerId) return false
        _autoRouteToSonora.value = false
        _preferredPeerId.value = null
        prefs?.edit()
            ?.putBoolean(KEY_AUTO_ROUTE_TO_SONORA, false)
            ?.remove(KEY_PREFERRED_PEER_ID)
            ?.apply()
        return true
    }

    /**
     * Picks the connected Sonora peer to target for paired Apple Music playback:
     * - When [preferredPeerId] is explicitly chosen, it is **strict**: returns it
     *   only while that exact peer is connected, never silently falling back to a
     *   different computer.
     * - Only when [preferredPeerId] is null ("Any connected PC") does it pick the
     *   first connected peer.
     * - Returns null when paired Apple playback is not opted in or no eligible peer
     *   is connected.
     */
    fun resolveTargetPeerId(
        connectedPeerIds: List<String>,
        pairedSonoraEnabled: Boolean = _pairedSonoraEnabled.value,
        preferredPeerId: String? = _preferredPeerId.value,
    ): String? {
        if (!pairedSonoraEnabled || connectedPeerIds.isEmpty()) return null
        val preferred = preferredPeerId?.takeIf { it.isNotBlank() }
        if (preferred != null) return preferred.takeIf { it in connectedPeerIds }
        return connectedPeerIds.firstOrNull()
    }

    /**
     * Snapshot of live main-thread playback state checked atomically right before
     * committing an asynchronous auto-handoff to a paired Sonora PC.
     */
    data class AutoRouteCommitCheck(
        val expectedMediaId: String,
        val currentMediaId: String?,
        val expectedTargetPeerId: String,
        val currentTargetPeerId: String?,
        val isPlaying: Boolean,
        val pairedSonoraEnabled: Boolean,
        val autoRouteToSonora: Boolean,
        val hasActiveRemoteOutput: Boolean,
        val inListenTogetherParty: Boolean,
        val incomingLoadActive: Boolean,
        val localOverrideActive: Boolean,
        val rejectedByPeer: Boolean,
        val isLocalOrDownloaded: Boolean,
        val isVideo: Boolean,
        val isPodcast: Boolean,
        val isNavidromeKey: Boolean,
        val navidromeConfiguredAndEnabled: Boolean,
        val navidromePreferOwnedOnYouTube: Boolean,
        val navidromeProbeState: ProbeState,
        val navidromeLibraryMatch: Boolean,
    )

    /**
     * Re-verifies every invariant (same current media item, still playing, same
     * strict target peer, settings still enabled, output/override/Navidrome state)
     * before committing a deferred auto-handoff.
     */
    fun shouldCommitAutoRoute(check: AutoRouteCommitCheck): Boolean {
        if (check.currentMediaId != check.expectedMediaId) return false
        if (check.currentTargetPeerId == null || check.currentTargetPeerId != check.expectedTargetPeerId) {
            return false
        }
        if (check.incomingLoadActive) return false
        return shouldAutoRouteToSonora(
            mediaId = check.expectedMediaId,
            pairedSonoraEnabled = check.pairedSonoraEnabled,
            autoRouteToSonora = check.autoRouteToSonora,
            hasTargetPeer = true,
            isPlaying = check.isPlaying,
            isLocalOrDownloaded = check.isLocalOrDownloaded,
            isVideo = check.isVideo,
            isPodcast = check.isPodcast,
            hasActiveRemoteOutput = check.hasActiveRemoteOutput,
            inListenTogetherParty = check.inListenTogetherParty,
            localOverrideActive = check.localOverrideActive,
            rejectedByPeer = check.rejectedByPeer,
            isNavidromeKey = check.isNavidromeKey,
            navidromeConfiguredAndEnabled = check.navidromeConfiguredAndEnabled,
            navidromePreferOwnedOnYouTube = check.navidromePreferOwnedOnYouTube,
            navidromeProbeState = check.navidromeProbeState,
            navidromeLibraryMatch = check.navidromeLibraryMatch,
        )
    }

    /**
     * Pure source-priority routing decision for optional auto-handoff to a paired
     * Sonora desktop peer.
     *
     * Enforces **Navidrome > Apple Music (paired Sonora) > YouTube Music**:
     * - Never routes unless both [pairedSonoraEnabled] and [autoRouteToSonora] are true.
     * - Never fights a user who pulled playback back to the phone ([localOverrideActive])
     *   or a track Sonora already rejected ([rejectedByPeer]).
     * - Never steals playback from another active remote output or Listen Together party.
     * - Never routes local files, downloads, music videos, podcasts, or non-portable IDs.
     * - Keeps playback local on Navidrome when Navidrome is configured, enabled, not offline,
     *   and owns/matches the track.
     */
    fun shouldAutoRouteToSonora(
        mediaId: String,
        pairedSonoraEnabled: Boolean,
        autoRouteToSonora: Boolean,
        hasTargetPeer: Boolean,
        isPlaying: Boolean,
        isLocalOrDownloaded: Boolean,
        isVideo: Boolean,
        isPodcast: Boolean,
        hasActiveRemoteOutput: Boolean,
        inListenTogetherParty: Boolean,
        localOverrideActive: Boolean,
        rejectedByPeer: Boolean,
        isNavidromeKey: Boolean,
        navidromeConfiguredAndEnabled: Boolean,
        navidromePreferOwnedOnYouTube: Boolean,
        navidromeProbeState: ProbeState,
        navidromeLibraryMatch: Boolean,
    ): Boolean {
        if (!pairedSonoraEnabled || !autoRouteToSonora || !hasTargetPeer || !isPlaying) return false
        if (hasActiveRemoteOutput || inListenTogetherParty || localOverrideActive || rejectedByPeer) {
            return false
        }
        if (isLocalOrDownloaded || isVideo || isPodcast) return false
        if (!isPortableTrackId(mediaId)) return false

        // Source priority: Navidrome > Apple Music > YouTube.
        // Direct Navidrome tracks stay on Navidrome whenever Navidrome is configured,
        // enabled, and not known offline.
        if (isNavidromeKey) {
            if (navidromeConfiguredAndEnabled && navidromeProbeState != ProbeState.OFFLINE) {
                return false
            }
            // If Navidrome is offline, only hand off if the caller actually has a
            // portable track Sonora can resolve; direct navidrome: keys with no
            // online server still allow fallback on desktop if desktop has Apple/YouTube.
            return true
        }

        // YouTube or Apple tracks matched in an online (or unprobed) Navidrome library
        // stay local so Navidrome wins over Apple Music.
        if (navidromeConfiguredAndEnabled &&
            navidromePreferOwnedOnYouTube &&
            navidromeProbeState != ProbeState.OFFLINE &&
            navidromeLibraryMatch
        ) {
            return false
        }

        // Eligible Apple catalog tracks or YouTube tracks (which Sonora can resolve
        // to Apple Music when enabled on desktop) route to paired Sonora.
        return isAppleTrackId(mediaId) || isPortableTrackId(mediaId)
    }

    /** Resets in-memory state for unit tests. */
    internal fun resetForTest() {
        prefs = null
        _pairedSonoraEnabled.value = false
        _autoRouteToSonora.value = false
        _preferredPeerId.value = null
    }
}
