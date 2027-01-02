package com.music.bitchord.playback

import com.music.bitchord.data.model.VersionTimeMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Recording safeguards, time-alignment evaluation, and live audio↔video clock
 * mapping for upgrading the audio stream of a visible music video without
 * replacing the video queue entry or breaking picture sync.
 *
 * All matching, alignment evaluation, and position mapping rules live here in
 * pure Kotlin with zero Android runtime dependencies so every decision boundary
 * is directly unit-testable on the JVM.
 */
object MusicVideoAudioSync {

    /**
     * How far longer a music video may run than its studio audio counterpart
     * (visual intro skit + end credits) before refusing to treat them as the
     * same linear sync candidate.
     */
    const val MAX_VIDEO_LONGER_SEC = 90

    /**
     * How far longer a studio audio candidate may run than the music video.
     * A 3:29 edited video cannot play in sync with a 5:02 album track.
     */
    const val MAX_AUDIO_LONGER_SEC = 15

    /** Maximum verified leading visual intro before the music begins. */
    const val MAX_VIDEO_INTRO_MS = 75_000L

    /** Maximum lead where studio audio begins slightly before the video picture. */
    const val MAX_AUDIO_BEFORE_VIDEO_MS = 10_000L

    /** Maximum amount by which the video picture may end before the studio audio. */
    const val MAX_TAIL_SHORTFALL_MS = 15_000L

    /** Maximum unexplained trailing video padding when no late verification window exists. */
    const val MAX_UNEXPLAINED_OUTRO_MS = 45_000L

    /** Minimum normalized envelope correlation required on the opening window. */
    const val MIN_OPENING_CONFIDENCE = 0.58

    /** Minimum normalized envelope correlation required on the mid/late verification window. */
    const val MIN_VERIFY_CONFIDENCE = 0.52

    /** Above this confidence with a corroborating second window, repetitive beat peaks are safe. */
    const val HIGH_CONFIDENCE_THRESHOLD = 0.80

    /** Required separation above the best off-peak lag when confidence is below [HIGH_CONFIDENCE_THRESHOLD]. */
    const val MIN_PEAK_DISTINCTNESS = 0.08

    /** Minimum shared audio overlap required for an opening sync measurement. */
    const val MIN_OPENING_OVERLAP_SEC = 8.0

    /** Minimum shared audio overlap required for a mid/late verification measurement. */
    const val MIN_VERIFY_OVERLAP_SEC = 6.0

    /**
     * Maximum allowed offset drift between the opening window and the mid/late
     * verification window. Rejects mid-song skits (without a time map), PAL
     * speedups, live tempo drift, and radio edits.
     */
    const val MAX_MID_TRACK_DRIFT_MS = 250L

    /** Maximum fine trim allowed between an official YouTube segment map and the upgraded master. */
    const val MAX_MAP_TRIM_MS = 500L

    /** Tracks at least this long must pass a second-window mid/late sync verification. */
    const val SECOND_WINDOW_REQUIRED_TRACK_MS = 75_000L

    /** Any duration gap above this requires a second-window consistency check. */
    const val LINEAR_EXTRA_CHECK_DIFF_MS = 4_000L

    /** Any opening offset above this requires a second-window consistency check. */
    const val LINEAR_EXTRA_CHECK_OFFSET_MS = 1_500L

    /** Official audio counterpart duration must agree tightly with the upgraded master. */
    const val OFFICIAL_AUDIO_DURATION_TOLERANCE_MS = 3_000L

    /** Lead before the end of a video intro skit at which the audio swap may commit. */
    const val INTRO_SWAP_LEAD_MS = 150L

    private const val MAX_CACHE_ENTRIES = 128

    /** Mapping between the audio player's clock and the YouTube video picture's clock. */
    sealed interface Alignment {
        /** Given [audioPosMs] in the upgraded audio, the matching timestamp in the video picture. */
        fun audioToVideoMs(audioPosMs: Long): Long

        /** Given [videoPosMs] in the YouTube video, the matching timestamp in the upgraded audio. */
        fun videoToAudioMs(videoPosMs: Long): Long

        /** Earliest video timestamp at which the upgraded audio's musical timeline begins. */
        val introEndVideoMs: Long

        /**
         * Constant offset between timelines:
         * `t_video = t_audio + videoMinusAudioMs`, `t_audio = t_video - videoMinusAudioMs`.
         *
         * Positive [videoMinusAudioMs] means the video has a visual intro before
         * the upgraded audio starts (e.g., `+20_000L` for a 20-second skit).
         */
        data class Linear(val videoMinusAudioMs: Long) : Alignment {
            override fun audioToVideoMs(audioPosMs: Long): Long = audioPosMs + videoMinusAudioMs
            override fun videoToAudioMs(videoPosMs: Long): Long = videoPosMs - videoMinusAudioMs
            override val introEndVideoMs: Long get() = videoMinusAudioMs.coerceAtLeast(0L)
        }

        /**
         * Piecewise alignment backed by YouTube Music's official multi-segment
         * [VersionTimeMap], adjusted by any measured master-to-master [fineOffsetMs]
         * (`t_upgraded = t_officialAudio + fineOffsetMs`).
         */
        data class TimeMapped(
            val videoToAudio: VersionTimeMap,
            val audioToVideo: VersionTimeMap,
            val fineOffsetMs: Long = 0L,
        ) : Alignment {
            override fun audioToVideoMs(audioPosMs: Long): Long =
                audioToVideo.map((audioPosMs - fineOffsetMs).coerceAtLeast(0L))

            override fun videoToAudioMs(videoPosMs: Long): Long =
                (videoToAudio.map(videoPosMs) + fineOffsetMs).coerceAtLeast(0L)

            override val introEndVideoMs: Long
                get() = videoToAudio.segments.first().fromStartMs.coerceAtLeast(0L)
        }
    }

    /** Target position and hold state for [com.music.bitchord.ui.player.MusicVideoEngine]. */
    data class VideoSyncTarget(
        val positionMs: Long,
        /** True when the picture should hold paused at [positionMs] (before frame 0 or past video end). */
        val holdPaused: Boolean,
    )

    /**
     * Acoustic cross-correlation result for one analysis window.
     *
     * Sign matches [com.music.bitchord.playback.smart.VersionAudioAligner]:
     * `offsetMs = t_candidateAudio - t_youtubeVideoAudio`.
     */
    data class WindowMeasurement(
        val offsetMs: Long,
        val confidence: Double,
        val secondPeakConfidence: Double? = null,
        val overlapSec: Double,
        val pinnedToEdge: Boolean = false,
        /** Reference timestamp inside the YouTube video timeline used to validate a segment map. */
        val referenceVideoMs: Long = 0L,
    )

    /** Outcome of evaluating sync evidence between a YouTube music video and a candidate audio track. */
    sealed interface SyncDecision {
        data class Accepted(
            val alignment: Alignment,
            val openingConfidence: Double,
            val verifyConfidence: Double? = null,
            val driftMs: Long? = null,
        ) : SyncDecision

        data class Rejected(val reason: String) : SyncDecision
    }

    // ── Pure decision rules ─────────────────────────────────────────────────

    /**
     * Whether [title] carries an aside or tail marking a non-song video upload
     * (teaser, trailer, behind-the-scenes, reaction, dance practice, etc.) that
     * must not have its audio replaced with a studio release.
     *
     * Inspects only bracketed/parenthesized asides and dash/pipe tails so real
     * song titles like "Dance Monkey" or "Trailer Park" are never rejected.
     */
    fun isUnsafeVideoTitle(title: String): Boolean {
        if (title.isBlank()) return true
        var text = normalizeText(title)
            .replace(CJK_OPEN, "(")
            .replace(CJK_CLOSE, ")")
        val segments = ArrayList<String>()
        var alternateTake = false

        repeat(3) {
            if (!BRACKETED.containsMatchIn(text)) return@repeat
            text = BRACKETED.replace(text) { match ->
                val aside = match.groupValues[1]
                if (ALTERNATE_TAKE.containsMatchIn(aside)) alternateTake = true
                segments.add(aside)
                " "
            }
        }
        if (alternateTake) return true
        text.indexOfFirst { it == '(' || it == '[' }.takeIf { it >= 0 }?.let { open ->
            segments.add(text.substring(open + 1))
            text = text.substring(0, open)
        }
        repeat(3) {
            val match = DASH.findAll(text).lastOrNull() ?: return@repeat
            val head = text.substring(0, match.range.first)
            val tail = text.substring(match.range.last + 1)
            segments.add(tail)
            text = head
        }

        for (seg in segments) {
            val words = seg.replace(SEGMENT_SPLIT, " ")
                .split(WORD_SPLIT)
                .map { it.replace(NON_ALNUM, "") }
                .filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            val joined = words.joinToString("")
            if (joined in UNSAFE_VIDEO_PHRASES) return true
            if (words.any { it in UNSAFE_VIDEO_WORDS }) return true
            // Multi-word combinations inside a longer aside like "Official Dance Practice Video".
            for (phrase in UNSAFE_VIDEO_CONTAINS) {
                if (joined.contains(phrase)) return true
            }
        }
        return false
    }

    /**
     * Asymmetric duration window for matching a music video to a studio audio
     * recording before Stage 2 acoustic sync verification runs.
     *
     * Music videos may carry up to [MAX_VIDEO_LONGER_SEC] of visual intro/outro
     * padding; studio audio may not run substantially longer than the video.
     */
    fun isVideoDurationCompatible(videoDurationSec: Int?, candidateDurationSec: Int?): Boolean {
        if (videoDurationSec == null || candidateDurationSec == null) return false
        if (videoDurationSec <= 0 || candidateDurationSec <= 0) return false
        val diff = videoDurationSec - candidateDurationSec
        return diff in -MAX_AUDIO_LONGER_SEC..MAX_VIDEO_LONGER_SEC
    }

    /**
     * Whether a second-window mid/late verification measurement is required for
     * this pair (catches mid-song skits, tempo drift, and live cuts).
     */
    fun requiresSecondWindow(
        videoDurationMs: Long,
        candidateDurationMs: Long,
        openingOffsetMs: Long,
    ): Boolean {
        val shorterMs = min(videoDurationMs, candidateDurationMs)
        return shorterMs >= SECOND_WINDOW_REQUIRED_TRACK_MS ||
            abs(videoDurationMs - candidateDurationMs) > LINEAR_EXTRA_CHECK_DIFF_MS ||
            abs(openingOffsetMs) > LINEAR_EXTRA_CHECK_OFFSET_MS
    }

    /**
     * Evaluates acoustic sync measurements and optional official segment map to
     * decide whether a candidate audio stream has enough evidence to safely
     * replace the audio of a visible music video.
     */
    fun evaluateSync(
        title: String,
        videoDurationMs: Long,
        candidateDurationMs: Long,
        opening: WindowMeasurement?,
        verification: WindowMeasurement?,
        officialTimeMap: VersionTimeMap? = null,
        officialAudioDurationMs: Long? = null,
    ): SyncDecision {
        if (isUnsafeVideoTitle(title)) {
            return SyncDecision.Rejected("unsafe_video_title")
        }
        if (videoDurationMs <= 0L || candidateDurationMs <= 0L) {
            return SyncDecision.Rejected("unknown_duration")
        }
        val audioLongerMs = candidateDurationMs - videoDurationMs
        if (audioLongerMs > MAX_AUDIO_LONGER_SEC * 1_000L) {
            return SyncDecision.Rejected("audio_longer_than_video_${audioLongerMs}ms")
        }
        val videoLongerMs = videoDurationMs - candidateDurationMs
        val usableMultiSegmentMap = officialTimeMap?.takeIf { map ->
            map.segments.size > 1 &&
                officialAudioDurationMs != null &&
                abs(officialAudioDurationMs - candidateDurationMs) <= OFFICIAL_AUDIO_DURATION_TOLERANCE_MS
        }
        if (usableMultiSegmentMap == null && videoLongerMs > MAX_VIDEO_LONGER_SEC * 1_000L) {
            return SyncDecision.Rejected("video_longer_than_limit_${videoLongerMs}ms")
        }

        // Never cut over without acoustic sync evidence.
        if (opening == null) {
            return SyncDecision.Rejected("no_sync_evidence")
        }
        if (opening.pinnedToEdge) {
            return SyncDecision.Rejected("opening_pinned_to_edge")
        }
        if (opening.overlapSec < MIN_OPENING_OVERLAP_SEC) {
            return SyncDecision.Rejected("opening_overlap_too_short")
        }
        if (opening.confidence < MIN_OPENING_CONFIDENCE) {
            return SyncDecision.Rejected("opening_low_confidence_${"%.2f".format(Locale.ROOT, opening.confidence)}")
        }

        val needsVerify = usableMultiSegmentMap != null ||
            requiresSecondWindow(videoDurationMs, candidateDurationMs, opening.offsetMs)

        // Peak distinctness guards against flat/repetitive false peaks when confidence
        // is moderate or there is no corroborating second window.
        val secondPeak = opening.secondPeakConfidence
        if (secondPeak != null &&
            (opening.confidence < HIGH_CONFIDENCE_THRESHOLD || verification == null) &&
            (opening.confidence - secondPeak) < MIN_PEAK_DISTINCTNESS
        ) {
            return SyncDecision.Rejected("opening_ambiguous_peak")
        }

        if (needsVerify && verification == null) {
            return SyncDecision.Rejected("missing_verification_window")
        }
        if (verification != null) {
            if (verification.pinnedToEdge) {
                return SyncDecision.Rejected("verify_pinned_to_edge")
            }
            if (verification.overlapSec < MIN_VERIFY_OVERLAP_SEC) {
                return SyncDecision.Rejected("verify_overlap_too_short")
            }
            if (verification.confidence < MIN_VERIFY_CONFIDENCE) {
                return SyncDecision.Rejected("verify_low_confidence_${"%.2f".format(Locale.ROOT, verification.confidence)}")
            }
        }

        // Multi-segment official YouTube map verified acoustically at two points.
        if (usableMultiSegmentMap != null && verification != null) {
            val openingMapOffset = usableMultiSegmentMap.map(opening.referenceVideoMs) - opening.referenceVideoMs
            val verifyMapOffset = usableMultiSegmentMap.map(verification.referenceVideoMs) - verification.referenceVideoMs
            val fine1 = opening.offsetMs - openingMapOffset
            val fine2 = verification.offsetMs - verifyMapOffset
            val mapDrift = abs(fine1 - fine2)
            if (abs(fine1) <= MAX_MAP_TRIM_MS &&
                abs(fine2) <= MAX_MAP_TRIM_MS &&
                mapDrift <= MAX_MID_TRACK_DRIFT_MS
            ) {
                val fineOffset = ((fine1 + fine2) / 2.0).roundToLong()
                return SyncDecision.Accepted(
                    alignment = Alignment.TimeMapped(
                        videoToAudio = usableMultiSegmentMap,
                        audioToVideo = usableMultiSegmentMap.inverted(),
                        fineOffsetMs = fineOffset,
                    ),
                    openingConfidence = opening.confidence,
                    verifyConfidence = verification.confidence,
                    driftMs = mapDrift,
                )
            }
            return SyncDecision.Rejected("time_map_disagrees_fine1=${fine1}ms_fine2=${fine2}ms")
        }

        // Linear alignment path: verify opening and mid/late offsets agree tightly.
        val driftMs = verification?.let { abs(it.offsetMs - opening.offsetMs) }
        if (driftMs != null && driftMs > MAX_MID_TRACK_DRIFT_MS) {
            return SyncDecision.Rejected("offset_drift_${driftMs}ms")
        }

        val combinedOffsetMs = if (verification != null) {
            val w1 = max(opening.confidence, 0.01)
            val w2 = max(verification.confidence, 0.01)
            ((opening.offsetMs * w1 + verification.offsetMs * w2) / (w1 + w2)).roundToLong()
        } else {
            opening.offsetMs
        }

        // offsetMs = t_audio - t_video  =>  videoMinusAudioMs = -offsetMs.
        val videoMinusAudioMs = -combinedOffsetMs
        if (videoMinusAudioMs < -MAX_AUDIO_BEFORE_VIDEO_MS) {
            return SyncDecision.Rejected("audio_starts_before_video_${-videoMinusAudioMs}ms")
        }
        if (videoMinusAudioMs > MAX_VIDEO_INTRO_MS) {
            return SyncDecision.Rejected("video_intro_too_long_${videoMinusAudioMs}ms")
        }

        val remainingVideoMs = videoDurationMs - videoMinusAudioMs
        if (candidateDurationMs - remainingVideoMs > MAX_TAIL_SHORTFALL_MS) {
            return SyncDecision.Rejected("video_ends_too_early")
        }
        if (verification == null && remainingVideoMs - candidateDurationMs > MAX_UNEXPLAINED_OUTRO_MS) {
            return SyncDecision.Rejected("unverified_long_outro")
        }

        return SyncDecision.Accepted(
            alignment = Alignment.Linear(videoMinusAudioMs),
            openingConfidence = opening.confidence,
            verifyConfidence = verification?.confidence,
            driftMs = driftMs,
        )
    }

    /**
     * Maps the audio player's current timestamp [audioPosMs] to the YouTube
     * video player's timestamp and hold state.
     */
    fun mapAudioToVideo(
        alignment: Alignment?,
        audioPosMs: Long,
        videoDurationMs: Long?,
    ): VideoSyncTarget {
        val safeAudio = audioPosMs.coerceAtLeast(0L)
        val rawVideo = alignment?.audioToVideoMs(safeAudio) ?: safeAudio
        if (rawVideo < 0L) {
            return VideoSyncTarget(positionMs = 0L, holdPaused = true)
        }
        if (videoDurationMs != null && videoDurationMs > 0L && rawVideo >= videoDurationMs) {
            return VideoSyncTarget(positionMs = videoDurationMs, holdPaused = true)
        }
        return VideoSyncTarget(positionMs = rawVideo, holdPaused = false)
    }

    /**
     * Whether a verified video upgrade should wait before cutting over because
     * the listener is still watching a leading intro skit that precedes the
     * studio audio.
     */
    fun shouldWaitForVideoIntro(alignment: Alignment?, currentVideoPosMs: Long): Boolean {
        val introEnd = alignment?.introEndVideoMs ?: return false
        return introEnd > INTRO_SWAP_LEAD_MS && currentVideoPosMs < introEnd - INTRO_SWAP_LEAD_MS
    }

    /** Audio seek position when swapping from YouTube video audio at [currentVideoPosMs] to upgraded audio. */
    fun audioStartPositionForSwap(alignment: Alignment?, currentVideoPosMs: Long): Long =
        alignment?.videoToAudioMs(currentVideoPosMs)?.coerceAtLeast(0L)
            ?: currentVideoPosMs.coerceAtLeast(0L)

    /** Video-clock position when reverting/falling back from upgraded audio at [currentAudioPosMs] to YouTube. */
    fun videoPositionForFallback(alignment: Alignment?, currentAudioPosMs: Long): Long =
        alignment?.audioToVideoMs(currentAudioPosMs)?.coerceAtLeast(0L)
            ?: currentAudioPosMs.coerceAtLeast(0L)

    // ── Live runtime coordination ───────────────────────────────────────────

    private val activeAlignments = ConcurrentHashMap<String, Alignment>()
    private val verifiedCache = ConcurrentHashMap<Pair<String, String>, SyncDecision>()
    private val _activeChanges = MutableStateFlow(0L)

    /** Emits a monotonic revision whenever an active video alignment is installed or cleared. */
    val activeChanges: StateFlow<Long> = _activeChanges.asStateFlow()

    fun activate(videoId: String, alignment: Alignment) {
        if (activeAlignments.size >= MAX_CACHE_ENTRIES && !activeAlignments.containsKey(videoId)) {
            activeAlignments.keys.firstOrNull { it != videoId }?.let(activeAlignments::remove)
        }
        activeAlignments[videoId] = alignment
        _activeChanges.value = _activeChanges.value + 1L
    }

    fun activeAlignment(videoId: String?): Alignment? = videoId?.let(activeAlignments::get)

    fun clearActive(videoId: String?) {
        if (videoId == null) return
        if (activeAlignments.remove(videoId) != null) {
            _activeChanges.value = _activeChanges.value + 1L
        }
    }

    fun clearActiveAll() {
        if (activeAlignments.isNotEmpty()) {
            activeAlignments.clear()
            _activeChanges.value = _activeChanges.value + 1L
        }
    }

    fun mapAudioToVideo(videoId: String?, audioPosMs: Long, videoDurationMs: Long?): VideoSyncTarget =
        mapAudioToVideo(activeAlignment(videoId), audioPosMs, videoDurationMs)

    fun audioToVideoMs(videoId: String?, audioPosMs: Long): Long =
        videoPositionForFallback(activeAlignment(videoId), audioPosMs)

    fun videoToAudioMs(videoId: String?, videoPosMs: Long): Long =
        audioStartPositionForSwap(activeAlignment(videoId), videoPosMs)

    fun cachedVerification(videoId: String, candidateKey: String): SyncDecision? =
        verifiedCache[videoId to candidateKey]

    fun rememberVerification(videoId: String, candidateKey: String, decision: SyncDecision) {
        if (verifiedCache.size >= MAX_CACHE_ENTRIES && !verifiedCache.containsKey(videoId to candidateKey)) {
            verifiedCache.keys.firstOrNull()?.let(verifiedCache::remove)
        }
        verifiedCache[videoId to candidateKey] = decision
    }

    fun clearSessionCache() {
        clearActiveAll()
        verifiedCache.clear()
    }

    // ── Text helpers ────────────────────────────────────────────────────────

    private fun normalizeText(input: String): String =
        Normalizer.normalize(input, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private val CJK_OPEN = Regex("[「『【〈《〔［｛]")
    private val CJK_CLOSE = Regex("[」』】〉》〕］｝]")
    private val BRACKETED = Regex("""[(\[]([^()\[\]]*)[)\]]""")
    private val DASH = Regex("""\s+[-–—|]+\s+""")
    private val WORD_SPLIT = Regex("""[\s./·~〜:_-]+""")
    private val SEGMENT_SPLIT = Regex("""[-+/&,;:]+""")
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]""")

    // Only inspect parenthetical version labels here. The text after an
    // artist separator may be the actual title, e.g. "Oasis - Live Forever".
    private val ALTERNATE_TAKE = Regex("""(?<![\p{L}\p{N}])(?:live|acoustic|instrumental|remix|cover)(?![\p{L}\p{N}])""")

    private val UNSAFE_VIDEO_WORDS = setOf(
        "teaser", "trailer", "reaction", "interview", "choreography",
        "vlog", "commentary", "breakdown", "tutorial", "unboxing",
        "performance", "concert", "unplugged", "karaoke", "medley", "mashup",
    )

    private val UNSAFE_VIDEO_PHRASES = setOf(
        "behindthescenes", "makingof", "dancepractice", "shortfilm",
        "officialteaser", "officialtrailer", "reactionvideo",
        "liveperformance", "tinydesk", "tinydeskconcert", "colorsxstudios",
        "vevolift", "movieclip", "filmclip", "directorscut", "extendedvideo",
    )

    private val UNSAFE_VIDEO_CONTAINS = listOf(
        "behindthescenes", "makingof", "dancepractice", "shortfilm",
        "tinydesk", "colorsxstudios", "vevolift", "directorscut",
    )
}
