package com.music.bitchord.data.apple

import com.music.bitchord.connect.isAppleTrackId
import com.music.bitchord.connect.isYoutubeTrackId
import com.music.bitchord.data.navidrome.NavidromeStreamPlan
import com.music.bitchord.data.sources.StreamFormat
import com.music.bitchord.data.sources.SourceStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** Diagnostic telemetry for the current Apple Music route/fallback decision. */
data class AppleRouteTelemetry(
    val mediaId: String,
    val route: String,
    val playbackTarget: String,
    val detail: String,
    val fallbackUsed: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Thread-safe bridge for portable `apple:<digits>` tracks traveling over
 * BitChord Connect and playing locally on Aria via fallback.
 *
 * Tracks three pieces of process-local state:
 * 1. `fallbackYoutubeId` for `apple:<digits>` keys (preserved across queue/handoff).
 * 2. Optional `isrc` for any portable track id (used for Navidrome ISRC matching
 *    and forwarded back over Connect).
 * 3. Pinned local stream renditions for `bitchord://apple` items so mid-song seeks
 *    keep the exact same Navidrome, add-on or YouTube stream instead of switching containers.
 */
object ApplePlaybackBridge {

    sealed interface PinnedRendition {
        data class Navidrome(
            val plan: NavidromeStreamPlan,
            val songId: String,
        ) : PinnedRendition

        data class Addon(val stream: SourceStream, val name: String) : PinnedRendition

        data class YouTubeFallback(
            val url: String,
            val headers: Map<String, String> = emptyMap(),
            val format: StreamFormat = StreamFormat(),
            val fallbackVideoId: String? = null,
        ) : PinnedRendition
    }

    private const val MAX_ENTRIES = 256

    private val fallbackYoutubeByAppleKey = ConcurrentHashMap<String, String>()
    private val isrcByMediaId = ConcurrentHashMap<String, String>()
    private val pinnedRenditions = ConcurrentHashMap<String, PinnedRendition>()
    private val navidromeResolvedMediaIds = ConcurrentHashMap.newKeySet<String>()

    private val _telemetry = MutableStateFlow<AppleRouteTelemetry?>(null)
    val telemetry: StateFlow<AppleRouteTelemetry?> = _telemetry.asStateFlow()

    fun publishTelemetry(snapshot: AppleRouteTelemetry) {
        _telemetry.value = snapshot
    }

    fun clearTelemetry() {
        _telemetry.value = null
    }

    fun recordFallbackYoutubeId(appleKey: String, youtubeId: String?) {
        if (!isAppleTrackId(appleKey)) return
        val clean = youtubeId?.trim()?.takeIf(::isYoutubeTrackId)
        if (clean == null) {
            fallbackYoutubeByAppleKey.remove(appleKey)
            return
        }
        evictIfNeeded(fallbackYoutubeByAppleKey, appleKey)
        fallbackYoutubeByAppleKey[appleKey] = clean
    }

    fun fallbackYoutubeId(appleKey: String): String? =
        fallbackYoutubeByAppleKey[appleKey]

    fun recordIsrc(mediaId: String, isrc: String?) {
        if (mediaId.isBlank()) return
        val clean = normalizeIsrc(isrc)
        if (clean == null) return
        evictIfNeeded(isrcByMediaId, mediaId)
        isrcByMediaId[mediaId] = clean
    }

    fun isrcFor(mediaId: String): String? = isrcByMediaId[mediaId]

    fun pinNavidrome(mediaId: String, plan: NavidromeStreamPlan, songId: String) {
        evictIfNeeded(pinnedRenditions, mediaId)
        pinnedRenditions[mediaId] = PinnedRendition.Navidrome(plan = plan, songId = songId)
        if (navidromeResolvedMediaIds.size >= MAX_ENTRIES && mediaId !in navidromeResolvedMediaIds) {
            navidromeResolvedMediaIds.firstOrNull { it != mediaId }?.let(navidromeResolvedMediaIds::remove)
        }
        navidromeResolvedMediaIds.add(mediaId)
    }

    fun pinAddon(mediaId: String, stream: SourceStream, name: String) {
        evictIfNeeded(pinnedRenditions, mediaId)
        pinnedRenditions[mediaId] = PinnedRendition.Addon(stream, name)
        navidromeResolvedMediaIds.remove(mediaId)
    }

    fun pinYouTubeFallback(
        mediaId: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        format: StreamFormat = StreamFormat(),
        fallbackVideoId: String? = null,
    ) {
        evictIfNeeded(pinnedRenditions, mediaId)
        pinnedRenditions[mediaId] = PinnedRendition.YouTubeFallback(
            url = url,
            headers = headers,
            format = format,
            fallbackVideoId = fallbackVideoId?.trim()?.takeIf(::isYoutubeTrackId),
        )
        navidromeResolvedMediaIds.remove(mediaId)
    }

    fun pinnedRendition(mediaId: String?): PinnedRendition? =
        mediaId?.let { pinnedRenditions[it] }

    fun isNavidromeResolved(mediaId: String?): Boolean =
        mediaId != null && mediaId in navidromeResolvedMediaIds

    fun clearPin(mediaId: String) {
        pinnedRenditions.remove(mediaId)
        navidromeResolvedMediaIds.remove(mediaId)
    }

    fun clearAll() {
        fallbackYoutubeByAppleKey.clear()
        isrcByMediaId.clear()
        pinnedRenditions.clear()
        navidromeResolvedMediaIds.clear()
        _telemetry.value = null
    }

    internal fun normalizeIsrc(raw: String?): String? {
        val cleaned = raw?.trim()?.replace("-", "")?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        return cleaned.takeIf { it.length in 10..15 && it.all(Char::isLetterOrDigit) }
    }

    private fun <V> evictIfNeeded(map: ConcurrentHashMap<String, V>, keepKey: String) {
        if (map.size >= MAX_ENTRIES && !map.containsKey(keepKey)) {
            map.keys.firstOrNull { it != keepKey }?.let(map::remove)
        }
    }
}
