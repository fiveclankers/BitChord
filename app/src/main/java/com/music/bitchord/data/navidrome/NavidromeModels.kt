package com.music.bitchord.data.navidrome

import kotlinx.serialization.Serializable

@Serializable
data class NavidromeTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: String? = null,
    val artistId: String? = null,
    val durationSec: Int = 0,
    val isrc: String? = null,
    val sizeBytes: Long = 0L,
    val bitRateKbps: Int? = null,
    val suffix: String = "",
    val coverArtId: String? = null,
)

@Serializable
data class NavidromePlaylist(
    val id: String,
    val name: String,
    val songCount: Int = 0,
    val durationSec: Int = 0,
    val isSmart: Boolean = false,
    val coverArtId: String? = null,
    val songIds: List<String> = emptyList(),
)

enum class MobileStreamPolicy {
    SMART_OPUS_256,
    ALWAYS_RAW_FLAC,
    ALWAYS_OPUS_256,
}

enum class ProbeState {
    UNKNOWN,
    ONLINE,
    OFFLINE,
}

data class ProbeSnapshot(
    val state: ProbeState = ProbeState.UNKNOWN,
    val latencyMs: Long? = null,
    val lastCheckedMs: Long = 0L,
    val error: String? = null,
)

enum class NavidromeMatchKind {
    DIRECT,
    ISRC,
    FUZZY,
}

data class NavidromeMatch(
    val track: NavidromeTrack,
    val kind: NavidromeMatchKind,
    val score: Float,
)

data class NavidromeStreamPlan(
    val url: String,
    val isTranscoded: Boolean,
    val codecLabel: String,
    val detailLabel: String,
    val track: NavidromeTrack,
)

data class NavidromeRouteTelemetry(
    val mediaId: String,
    val decision: String,
    val probeSummary: String,
    val streamSummary: String,
    val matchKind: NavidromeMatchKind? = null,
    val fallbackUsed: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
)
