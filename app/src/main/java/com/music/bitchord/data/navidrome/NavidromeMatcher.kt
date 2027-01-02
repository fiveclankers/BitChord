package com.music.bitchord.data.navidrome

import com.music.bitchord.playback.MusicVideoAudioSync
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin ISRC + fuzzy matcher for matching streaming queue rows against a
 * local Navidrome library (ignoring album completely).
 *
 * Designed for sub-millisecond lookups via [Index], with zero Android runtime
 * dependencies so all matching rules are directly unit-testable on the JVM.
 */
object NavidromeMatcher {

    private const val ISRC_DURATION_LIMIT_SEC = 10
    private const val EXACT_DURATION_LIMIT_SEC = 6
    private const val FUZZY_DURATION_LIMIT_SEC = 4
    private const val MIN_TITLE_SIMILARITY = 0.86f
    private const val MIN_ACCEPT_SCORE = 0.78f
    private const val AMBIGUITY_MARGIN = 0.03f
    private const val VIDEO_AMBIGUITY_MARGIN = 0.06f
    private const val AMBIGUITY_HIGH_CONFIDENCE = 0.92f

    /**
     * Pre-indexed lookup structure for repeated sub-millisecond queries
     * against a synced library snapshot.
     */
    class Index(tracks: List<NavidromeTrack>) {
        private val byIsrc: Map<String, List<NavidromeTrack>>
        private val byCoreTitle: Map<String, List<IndexedTrack>>
        private val all: List<IndexedTrack>

        init {
            val isrcMap = HashMap<String, MutableList<NavidromeTrack>>()
            val coreMap = HashMap<String, MutableList<IndexedTrack>>()
            val indexed = ArrayList<IndexedTrack>(tracks.size)
            for (track in tracks) {
                val normIsrc = normalizeIsrc(track.isrc)
                if (normIsrc != null) {
                    isrcMap.getOrPut(normIsrc) { ArrayList(1) }.add(track)
                }
                val parsedTitle = parseTitle(track.title, track.artist)
                val parsedArtist = parseArtist(track.artist)
                val entry = IndexedTrack(track, parsedTitle, parsedArtist)
                indexed.add(entry)
                if (parsedTitle.core.isNotEmpty()) {
                    coreMap.getOrPut(parsedTitle.core) { ArrayList(1) }.add(entry)
                }
            }
            byIsrc = isrcMap
            byCoreTitle = coreMap
            all = indexed
        }

        fun findMatch(
            title: String,
            artist: String,
            durationSec: Int?,
            isrc: String? = null,
            allowVideoDrift: Boolean = false,
        ): NavidromeMatch? {
            if (all.isEmpty()) return null
            if (allowVideoDrift && MusicVideoAudioSync.isUnsafeVideoTitle(title)) return null
            val wantedTitle = parseTitle(title, artist)
            val normIsrc = normalizeIsrc(isrc)
            if (normIsrc != null) {
                byIsrc[normIsrc]?.let { candidates ->
                    bestIsrcCandidate(
                        candidates = candidates,
                        durationSec = durationSec,
                        allowVideoDrift = allowVideoDrift,
                        wantedTitle = wantedTitle,
                    )?.let { return it }
                }
            }
            if (wantedTitle.core.isEmpty()) return null
            val wantedArtist = parseArtist(artist)
            val exactCandidates = byCoreTitle[wantedTitle.core]
            if (!exactCandidates.isNullOrEmpty()) {
                pickBestFuzzy(exactCandidates, wantedTitle, wantedArtist, durationSec, allowVideoDrift)
                    ?.let { return it }
            }
            return pickBestFuzzy(all, wantedTitle, wantedArtist, durationSec, allowVideoDrift)
        }

        companion object {
            val EMPTY = Index(emptyList())
        }
    }

    fun findMatch(
        tracks: List<NavidromeTrack>,
        title: String,
        artist: String,
        durationSec: Int?,
        isrc: String? = null,
        allowVideoDrift: Boolean = false,
    ): NavidromeMatch? {
        if (tracks.isEmpty()) return null
        if (allowVideoDrift && MusicVideoAudioSync.isUnsafeVideoTitle(title)) return null
        val wantedTitle = parseTitle(title, artist)
        val normIsrc = normalizeIsrc(isrc)
        if (normIsrc != null) {
            val isrcHits = tracks.filter { normalizeIsrc(it.isrc) == normIsrc }
            if (isrcHits.isNotEmpty()) {
                bestIsrcCandidate(
                    candidates = isrcHits,
                    durationSec = durationSec,
                    allowVideoDrift = allowVideoDrift,
                    wantedTitle = wantedTitle,
                )?.let { return it }
            }
        }
        if (wantedTitle.core.isEmpty()) return null
        val wantedArtist = parseArtist(artist)
        val hasTargetDur = durationSec != null && durationSec > 0
        val candidates = ArrayList<IndexedTrack>()
        for (track in tracks) {
            // Fast integer rejection before allocating normalized strings.
            if (hasTargetDur && track.durationSec > 0 &&
                !durationWithinFastBound(durationSec!!, track.durationSec, allowVideoDrift)
            ) {
                continue
            }
            candidates.add(
                IndexedTrack(track, parseTitle(track.title, track.artist), parseArtist(track.artist)),
            )
        }
        return pickBestFuzzy(candidates, wantedTitle, wantedArtist, durationSec, allowVideoDrift)
    }

    private fun durationWithinFastBound(
        wantedSec: Int,
        candidateSec: Int,
        allowVideoDrift: Boolean,
    ): Boolean = if (allowVideoDrift) {
        MusicVideoAudioSync.isVideoDurationCompatible(wantedSec, candidateSec)
    } else {
        abs(candidateSec - wantedSec) <= EXACT_DURATION_LIMIT_SEC
    }

    private fun bestIsrcCandidate(
        candidates: List<NavidromeTrack>,
        durationSec: Int?,
        allowVideoDrift: Boolean = false,
        wantedTitle: ParsedTitle? = null,
    ): NavidromeMatch? {
        val hasTargetDur = durationSec != null && durationSec > 0
        var bestTrack: NavidromeTrack? = null
        var bestDrift = Int.MAX_VALUE
        var bestBitRate = -1
        var bestSize = -1L
        for (track in candidates) {
            if (allowVideoDrift && wantedTitle != null) {
                val gotVersions = parseTitle(track.title, track.artist).versions
                if (gotVersions != wantedTitle.versions) continue
            }
            val drift = if (hasTargetDur && track.durationSec > 0) {
                val allowed = if (allowVideoDrift) {
                    MusicVideoAudioSync.isVideoDurationCompatible(durationSec, track.durationSec)
                } else {
                    abs(track.durationSec - durationSec!!) <= ISRC_DURATION_LIMIT_SEC
                }
                if (!allowed) continue
                abs(track.durationSec - durationSec!!)
            } else {
                0
            }
            val bitRate = track.bitRateKbps ?: 0
            val better = bestTrack == null ||
                drift < bestDrift ||
                (drift == bestDrift && bitRate > bestBitRate) ||
                (drift == bestDrift && bitRate == bestBitRate && track.sizeBytes > bestSize)
            if (better) {
                bestTrack = track
                bestDrift = drift
                bestBitRate = bitRate
                bestSize = track.sizeBytes
            }
        }
        val winner = bestTrack ?: return null
        val score = (1.0f - (bestDrift * 0.005f)).coerceIn(0.95f, 1.0f)
        return NavidromeMatch(winner, NavidromeMatchKind.ISRC, score)
    }

    private fun pickBestFuzzy(
        candidates: List<IndexedTrack>,
        wantedTitle: ParsedTitle,
        wantedArtist: ParsedArtist,
        durationSec: Int?,
        allowVideoDrift: Boolean = false,
    ): NavidromeMatch? {
        val scored = ArrayList<ScoredCandidate>()
        val hasTargetDur = durationSec != null && durationSec > 0
        for (entry in candidates) {
            val track = entry.track
            // Fast integer bound before any string or edit-distance work.
            if (hasTargetDur && track.durationSec > 0 &&
                !durationWithinFastBound(durationSec!!, track.durationSec, allowVideoDrift)
            ) {
                continue
            }
            val candidate = scoreCandidate(entry, wantedTitle, wantedArtist, durationSec, allowVideoDrift)
                ?: continue
            scored.add(candidate)
        }
        if (scored.isEmpty()) return null
        scored.sortWith(
            compareByDescending<ScoredCandidate> { it.score }
                .thenBy { it.driftOrMax }
                .thenByDescending { it.entry.track.bitRateKbps ?: 0 }
                .thenByDescending { it.entry.track.sizeBytes },
        )
        val top = scored[0]
        val isVideoDriftWinner = allowVideoDrift && top.driftOrMax > EXACT_DURATION_LIMIT_SEC
        val ambiguityMargin = if (isVideoDriftWinner) VIDEO_AMBIGUITY_MARGIN else AMBIGUITY_MARGIN
        if ((isVideoDriftWinner || top.score < AMBIGUITY_HIGH_CONFIDENCE) && scored.size > 1) {
            val distinctRunnerUp = scored.drop(1).firstOrNull { other ->
                !isSameRecording(top.entry, other.entry)
            }
            if (distinctRunnerUp != null && (top.score - distinctRunnerUp.score) < ambiguityMargin) {
                return null
            }
        }
        return NavidromeMatch(top.entry.track, NavidromeMatchKind.FUZZY, top.score)
    }

    private fun scoreCandidate(
        entry: IndexedTrack,
        wantedTitle: ParsedTitle,
        wantedArtist: ParsedArtist,
        durationSec: Int?,
        allowVideoDrift: Boolean = false,
    ): ScoredCandidate? {
        val gotTitle = entry.parsedTitle
        val gotArtist = entry.parsedArtist
        if (gotTitle.core.isEmpty()) return null

        // Strict bidirectional version guard: studio never matches live/acoustic/remix/etc.
        if (wantedTitle.versions != gotTitle.versions) return null

        val exactTitle = wantedTitle.core == gotTitle.core
        val titleSim = if (exactTitle) {
            1.0f
        } else {
            if (wantedTitle.core.length <= 3 || gotTitle.core.length <= 3) return null
            if (wantedTitle.numbers != gotTitle.numbers) return null
            val sim = titleSimilarity(wantedTitle, gotTitle)
            if (sim < MIN_TITLE_SIMILARITY) return null
            sim
        }

        val hasWantedArtist = wantedArtist.full.isNotEmpty()
        val hasGotArtist = gotArtist.full.isNotEmpty()
        val hasBothDurations = durationSec != null && durationSec > 0 && entry.track.durationSec > 0
        val drift = if (hasBothDurations) abs(entry.track.durationSec - durationSec!!) else null

        val artistMatch = if (hasWantedArtist && hasGotArtist) {
            compareArtists(wantedArtist, gotArtist) ?: return null
        } else {
            // Video audio replacement always requires artist corroboration.
            if (allowVideoDrift) return null
            // Without both artist fields, only accept an exact title with tight duration corroboration.
            if (!exactTitle || drift == null || drift > 2) return null
            ArtistScore(score = 0.78f, isExact = false)
        }

        if (drift != null) {
            val maxDrift = if (exactTitle && artistMatch.isExact) {
                EXACT_DURATION_LIMIT_SEC
            } else {
                FUZZY_DURATION_LIMIT_SEC
            }
            if (drift > maxDrift) {
                if (!allowVideoDrift ||
                    !exactTitle ||
                    !MusicVideoAudioSync.isVideoDurationCompatible(durationSec, entry.track.durationSec)
                ) {
                    return null
                }
            }
        } else if (!exactTitle) {
            // Missing duration on either side requires exact normalized title.
            return null
        }

        val durationSim = if (drift != null) {
            when {
                drift == 0 -> 1.0f
                drift <= 2 -> 0.92f
                drift <= 4 -> 0.80f
                drift <= EXACT_DURATION_LIMIT_SEC -> 0.68f
                else -> (0.64f - ((drift - EXACT_DURATION_LIMIT_SEC).toFloat() / 220f)).coerceAtLeast(0.42f)
            }
        } else {
            0.50f
        }

        val total = (titleSim * 0.45f) + (artistMatch.score * 0.35f) + (durationSim * 0.20f)
        if (total < MIN_ACCEPT_SCORE) return null
        return ScoredCandidate(entry = entry, score = total, driftOrMax = drift ?: Int.MAX_VALUE)
    }

    private fun isSameRecording(a: IndexedTrack, b: IndexedTrack): Boolean {
        if (a.parsedTitle.core != b.parsedTitle.core) return false
        if (a.parsedTitle.versions != b.parsedTitle.versions) return false
        if (a.parsedArtist.normalizedSet != b.parsedArtist.normalizedSet) return false
        if (a.track.durationSec > 0 && b.track.durationSec > 0) {
            if (abs(a.track.durationSec - b.track.durationSec) > 2) return false
        }
        return true
    }

    private fun compareArtists(want: ParsedArtist, got: ParsedArtist): ArtistScore? {
        if (want.full == got.full) return ArtistScore(1.0f, isExact = true)
        if (want.compactFull.isNotEmpty() && want.compactFull == got.compactFull) {
            return ArtistScore(0.99f, isExact = true)
        }
        if (want.normalizedSet == got.normalizedSet) {
            return ArtistScore(0.97f, isExact = true)
        }
        val wantPrimary = want.artists.firstOrNull()
        val gotPrimary = got.artists.firstOrNull()
        if (wantPrimary != null && gotPrimary != null && sameArtistEntry(wantPrimary, gotPrimary)) {
            return ArtistScore(0.92f, isExact = false)
        }
        if (want.artists.any { w -> got.artists.any { g -> sameArtistEntry(w, g) } }) {
            return ArtistScore(0.85f, isExact = false)
        }
        // Fallback: strong whole-token overlap for minor formatting splits,
        // rejecting generic prefixes like "the", "dj", "lil".
        val overlap = artistTokenOverlap(want.distinctiveTokens, got.distinctiveTokens)
        return if (overlap >= 0.66f) ArtistScore(0.80f, isExact = false) else null
    }

    private fun sameArtistEntry(a: ArtistEntry, b: ArtistEntry): Boolean =
        a.normalized == b.normalized || (a.compact.isNotEmpty() && a.compact == b.compact)

    private fun artistTokenOverlap(a: Set<String>, b: Set<String>): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        var shared = 0
        for (token in a) {
            if (token in b) shared++
        }
        if (shared == 0) return 0f
        val union = a.size + b.size - shared
        return shared.toFloat() / union.toFloat()
    }

    private fun titleSimilarity(a: ParsedTitle, b: ParsedTitle): Float {
        val maxLen = max(a.core.length, b.core.length)
        val maxDist = ((1.0f - MIN_TITLE_SIMILARITY) * maxLen).toInt() + 1
        val coreSim = if (abs(a.core.length - b.core.length) <= maxDist) {
            val dist = levenshtein(a.core, b.core, maxDist)
            if (dist > maxDist) 0f else 1.0f - (dist.toFloat() / maxLen.toFloat())
        } else {
            0f
        }
        val tokenSim = if (a.words.isNotEmpty() && b.words.isNotEmpty()) {
            val setA = a.words.toSet()
            val setB = b.words.toSet()
            val inter = setA.count { it in setB }
            val union = setA.size + setB.size - inter
            if (union == 0) 0f else inter.toFloat() / union.toFloat()
        } else {
            0f
        }
        return max(coreSim, tokenSim)
    }

    private fun levenshtein(a: String, b: String, limit: Int): Int {
        if (a == b) return 0
        val short: String
        val long: String
        if (a.length <= b.length) {
            short = a
            long = b
        } else {
            short = b
            long = a
        }
        if (long.length - short.length > limit) return limit + 1
        var prev = IntArray(short.length + 1) { it }
        var curr = IntArray(short.length + 1)
        for (i in 1..long.length) {
            curr[0] = i
            var rowMin = curr[0]
            val lc = long[i - 1]
            for (j in 1..short.length) {
                val cost = if (lc == short[j - 1]) 0 else 1
                val v = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > limit) return limit + 1
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[short.length]
    }

    internal fun normalizeIsrc(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch.isLetterOrDigit()) append(ch.uppercaseChar())
            }
        }
        return cleaned.takeIf { it.length >= 8 }
    }

    internal fun parseTitle(raw: String, artist: String = ""): ParsedTitle {
        val versions = sortedSetOf<String>()
        var text = normalizeText(raw)
            .replace(CJK_OPEN, "(")
            .replace(CJK_CLOSE, ")")

        // Bracketed/parenthesized edition tags and take markers, innermost first.
        repeat(BRACKET_PASSES) {
            if (!BRACKETED.containsMatchIn(text)) return@repeat
            text = BRACKETED.replace(text) { match ->
                classifySegment(match.groupValues[1], versions)
                " "
            }
        }
        text.indexOfFirst { it == '(' || it == '[' }.takeIf { it >= 0 }?.let { open ->
            classifySegment(text.substring(open), versions)
            text = text.substring(0, open)
        }

        // Dash- and pipe-separated tails: drop packaging/remasters and capture takes,
        // while keeping genuine subtitles like "Part 2".
        repeat(DASH_PASSES) {
            val match = DASH.findAll(text).lastOrNull() ?: return@repeat
            val head = text.substring(0, match.range.first)
            val tail = text.substring(match.range.last + 1)
            if (artist.isNotBlank() && isArtistHead(head, artist)) {
                text = tail
            } else if (consumeTailIfTagOrTake(tail, versions)) {
                text = head
            } else {
                return@repeat
            }
        }

        // Strip trailing unbracketed guest credits ("Song feat. Guest"), never at start.
        text = text.replace(TRAILING_FEAT, "")

        var words = text.replace("&", " and ")
            .split(WORD_SPLIT)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }

        // Handle bare trailing labels ("Yellow Official Video", "Song Instrumental")
        // without stripping real title words like "Let Me Live" or "Take Cover".
        while (words.size > 1) {
            val last = words.last()
            when {
                last in TRAILING_NOISE || YEAR_TOKEN.matches(last) -> {
                    words = words.dropLast(1)
                }
                last in TRAILING_TAKES -> {
                    versions.add(canonicalVersion(last))
                    words = words.dropLast(1)
                }
                else -> break
            }
        }

        val core = words.joinToString("")
        val numbers = NUMBER_TOKEN.findAll(core).mapTo(ArrayList()) { it.value }
        return ParsedTitle(words = words, core = core, versions = versions, numbers = numbers)
    }

    private fun classifySegment(rawSegment: String, versions: MutableSet<String>) {
        val seg = rawSegment.trim()
        if (seg.isEmpty()) return
        // Guest credits never carry take markers even if a guest is named "Live" or "Remix".
        if (GUEST_SEGMENT_PREFIX.containsMatchIn(seg)) return
        val words = seg.replace(SEGMENT_SPLIT, " ")
            .split(WORD_SPLIT)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return
        val filtered = words.filterNot { YEAR_TOKEN.matches(it) || ORDINAL_TOKEN.matches(it) }
        val joined = filtered.joinToString("")
        if (joined in NEUTRAL_SEGMENTS) return
        for (word in filtered) {
            if (word in VERSION_WORDS) {
                versions.add(canonicalVersion(word))
            }
        }
    }

    private fun consumeTailIfTagOrTake(rawTail: String, versions: MutableSet<String>): Boolean {
        val tail = rawTail.trim()
        if (tail.isEmpty()) return true
        if (GUEST_SEGMENT_PREFIX.containsMatchIn(tail) || FROM_SEGMENT_PREFIX.containsMatchIn(tail)) {
            return true
        }
        val words = tail.replace(SEGMENT_SPLIT, " ")
            .split(WORD_SPLIT)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val filtered = words.filterNot { YEAR_TOKEN.matches(it) || ORDINAL_TOKEN.matches(it) }
        val joined = filtered.joinToString("")
        if (joined in NEUTRAL_SEGMENTS) return true
        val foundVersions = filtered.filter { it in VERSION_WORDS }
        if (foundVersions.isNotEmpty()) {
            for (v in foundVersions) versions.add(canonicalVersion(v))
            return true
        }
        return filtered.isNotEmpty() && filtered.all { it in PACKAGING_WORDS }
    }

    private fun isArtistHead(head: String, artist: String): Boolean {
        val headNorm = normalizeText(head).replace(NON_ALNUM, "")
        if (headNorm.isEmpty()) return false
        val artistFull = normalizeText(artist).replace(NON_ALNUM, "")
        return headNorm == artistFull
    }

    private fun parseArtist(raw: String): ParsedArtist {
        val norm = normalizeText(raw)
        val fullWords = norm.split(WORD_SPLIT)
            .map { it.replace(NON_ALNUM, "") }
            .filter { it.isNotEmpty() }
        val full = fullWords.joinToString(" ")
        val compactFull = fullWords.joinToString("")
        if (full.isEmpty()) {
            return ParsedArtist("", "", emptyList(), emptySet(), emptySet())
        }
        val parts = norm.split(ARTIST_SEPARATORS)
        val entries = ArrayList<ArtistEntry>(parts.size)
        val distinctive = HashSet<String>()
        for (part in parts) {
            var words = part.split(WORD_SPLIT)
                .map { it.replace(NON_ALNUM, "") }
                .filter { it.isNotEmpty() }
            if (words.size > 1 && words.first() == "the") {
                words = words.drop(1)
            }
            if (words.isEmpty()) continue
            val normalized = words.joinToString(" ")
            val compact = words.joinToString("")
            entries.add(ArtistEntry(normalized = normalized, compact = compact))
            for (w in words) {
                if (w.length >= 2 && w !in ARTIST_STOP_WORDS) distinctive.add(w)
            }
        }
        val set = entries.mapTo(HashSet()) { it.normalized }
        return ParsedArtist(
            full = full,
            compactFull = compactFull,
            artists = entries,
            normalizedSet = set,
            distinctiveTokens = distinctive,
        )
    }

    private fun canonicalVersion(word: String): String = when (word) {
        "remixes", "rmx" -> "remix"
        "spedup", "speedup" -> "sped"
        "acappella" -> "acapella"
        "stems" -> "stem"
        "vocals" -> "vocal"
        "sessions" -> "session"
        "concert", "unplugged" -> if (word == "unplugged") "acoustic" else "live"
        else -> word
    }

    private fun normalizeText(input: String): String =
        foldLatin(Normalizer.normalize(input, Normalizer.Form.NFKC).lowercase(Locale.ROOT))

    private fun foldLatin(text: String): String = buildString(text.length) {
        for (ch in text) {
            when {
                ch == 'ı' -> append('i')
                ch.code < 0x80 || Character.UnicodeScript.of(ch.code) != Character.UnicodeScript.LATIN ->
                    append(ch)
                else -> {
                    val decomposed = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
                    for (d in decomposed) {
                        if (Character.getType(d) != Character.NON_SPACING_MARK.toInt()) append(d)
                    }
                }
            }
        }
    }

    internal data class ParsedTitle(
        val words: List<String>,
        val core: String,
        val versions: Set<String>,
        val numbers: List<String>,
    )

    private data class ArtistEntry(val normalized: String, val compact: String)

    private data class ParsedArtist(
        val full: String,
        val compactFull: String,
        val artists: List<ArtistEntry>,
        val normalizedSet: Set<String>,
        val distinctiveTokens: Set<String>,
    )

    private data class ArtistScore(val score: Float, val isExact: Boolean)

    private data class IndexedTrack(
        val track: NavidromeTrack,
        val parsedTitle: ParsedTitle,
        val parsedArtist: ParsedArtist,
    )

    private data class ScoredCandidate(
        val entry: IndexedTrack,
        val score: Float,
        val driftOrMax: Int,
    )

    private const val BRACKET_PASSES = 3
    private const val DASH_PASSES = 3

    private val CJK_OPEN = Regex("[「『【〈《〔［｛]")
    private val CJK_CLOSE = Regex("[」』】〉》〕］｝]")
    private val BRACKETED = Regex("""[(\[]([^()\[\]]*)[)\]]""")
    private val DASH = Regex("""\s+[-–—|]+\s+""")
    private val TRAILING_FEAT = Regex("""\s+\b(?:feat|ft|featuring)\b\.?\s+.*""")
    private val GUEST_SEGMENT_PREFIX = Regex(
        """^(?:featuring|feat\.?|ft\.?|with|part\.(?!\s*(?:\d|[ivx]+\b))|part\s+(?:esp\.?|especial)\b)(?:\s+|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val FROM_SEGMENT_PREFIX = Regex("""^from\s+""", RegexOption.IGNORE_CASE)
    private val WORD_SPLIT = Regex("""[\s./·~〜:_-]+""")
    private val SEGMENT_SPLIT = Regex("""[-+/&,;:]+""")
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]""")
    private val YEAR_TOKEN = Regex("""(?:19|20)\d{2}""")
    private val ORDINAL_TOKEN = Regex("""\d+(?:st|nd|rd|th)""")
    private val NUMBER_TOKEN = Regex("""\d+""")
    private val ARTIST_SEPARATORS = Regex(
        """\s*(?:[,&/;｜|、，×]|\b(?:featuring|with|and)\b|\b(?:feat|ft|vs)(?:\.(?=\s|$)|\b))\s*|\s+x\s+""",
    )

    /** Meaningful take differences that must match bidirectionally. */
    private val VERSION_WORDS = setOf(
        "live", "concert", "unplugged", "acoustic", "remix", "remixes", "rmx", "refix",
        "instrumental", "karaoke", "acapella", "acappella", "demo",
        "sped", "spedup", "speedup", "slowed", "reverb", "nightcore",
        "cover", "reprise", "remake", "rework", "extended", "edit",
        "mix", "dub", "vip", "bootleg", "mashup", "medley", "flip",
        "session", "sessions", "lofi", "orchestral", "symphonic",
        "vocal", "vocals", "backing", "stem", "stems", "stripped", "alternate",
    )

    /** Unambiguous takes safe to move out of a bare title ending. */
    private val TRAILING_TAKES = setOf(
        "instrumental", "karaoke", "acapella", "acappella", "remix", "rmx", "nightcore",
    )

    /** Packaging labels that describe edition/presentation rather than a different recording. */
    private val NEUTRAL_SEGMENTS = setOf(
        "remaster", "remastered", "remasteredversion", "remasterversion",
        "deluxe", "deluxeedition", "deluxeversion", "expandededition", "anniversaryedition",
        "explicit", "explicitversion", "clean", "cleanversion",
        "officialaudio", "officialvideo", "officialmusicvideo", "musicvideo",
        "lyricvideo", "lyricsvideo", "lyrics", "lyric", "visualizer", "audio", "video",
        "mono", "monoversion", "monomix", "stereo", "stereoversion", "stereomix",
        "radioedit", "radioversion", "singleversion", "singleedit",
        "albumversion", "albumedit", "originalversion", "originalmix", "originaltrack",
        "studioversion", "fullversion", "standardversion", "bonustrack", "bonus",
    )

    private val PACKAGING_WORDS = setOf(
        "remaster", "remastered", "deluxe", "edition", "expanded", "anniversary",
        "explicit", "clean", "official", "audio", "video", "music", "lyric", "lyrics",
        "visualizer", "mono", "stereo", "radio", "single", "album", "bonus", "track",
        "version", "original", "hd", "hq", "4k", "mp3", "flac", "ost", "soundtrack",
        "full", "standard", "special", "limited", "reissue",
    )

    private val TRAILING_NOISE = setOf(
        "official", "audio", "video", "lyric", "lyrics", "lyrical", "visualizer",
        "remaster", "remastered", "explicit", "clean", "hd", "hq", "4k", "mp3",
        "song", "full",
    )

    private val ARTIST_STOP_WORDS = setOf(
        "the", "and", "of", "dj", "mc", "lil", "big", "young",
        "la", "le", "el", "los", "las", "de",
    )
}
