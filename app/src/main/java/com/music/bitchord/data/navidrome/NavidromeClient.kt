package com.music.bitchord.data.navidrome

import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.data.sources.cleartextPermitted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pure OpenSubsonic (1.16.1) REST client for Navidrome using salted MD5 auth.
 *
 * Uses [Http.transportClient] so requests share BitChord's dispatcher,
 * connection pool, DNS and proxy routing without attaching ambient WebDAV
 * Basic credentials to a Navidrome host. Never logs full URLs because they
 * carry salted MD5 auth parameters (`t`, `s`).
 */
object NavidromeClient {

    private const val TAG = "Navidrome"
    private const val API_VERSION = "1.16.1"
    private const val CLIENT_NAME = "BitChord"
    private const val PAGE_SIZE = 500
    private const val MAX_PAGES = 1000
    private const val OPUS_MAX_BITRATE = 256
    private const val BYTES_PER_MB = 1024L * 1024L

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val random = SecureRandom()

    /**
     * Dedicated short-timeout client for pre-track health pings so an
     * unreachable home server fails fast (~1.2–1.5s) instead of stalling
     * playback on the shared 20s/30s timeouts.
     */
    private val pingClient: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .connectTimeout(1200, TimeUnit.MILLISECONDS)
            .readTimeout(1200, TimeUnit.MILLISECONDS)
            .callTimeout(1500, TimeUnit.MILLISECONDS)
            // A pooled keep-alive can expire between songs. Let OkHttp retry
            // this read-only ping on a fresh socket within the same deadline.
            .retryOnConnectionFailure(true)
            .build()
    }

    suspend fun ping(url: String, username: String, password: String): ProbeSnapshot =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val baseUrl = NavidromeConfig.normalizeUrl(url)
            val user = username.trim()
            if (!NavidromeConfig.isValidServerUrl(baseUrl) || user.isBlank() || password.isBlank()) {
                return@withContext ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = now,
                    error = "Not configured",
                )
            }
            val parsedUrl = baseUrl.toHttpUrlOrNull()
            if (parsedUrl == null ||
                (!parsedUrl.scheme.equals("https", ignoreCase = true) &&
                    !parsedUrl.scheme.equals("http", ignoreCase = true))
            ) {
                return@withContext ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = now,
                    error = "Invalid URL",
                )
            }
            if (parsedUrl.scheme.equals("http", ignoreCase = true) && !cleartextPermitted(baseUrl)) {
                return@withContext ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = now,
                    error = "HTTPS required",
                )
            }
            val endpoint = buildEndpointUrl(baseUrl, "ping.view", user, password)
                ?: return@withContext ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = now,
                    error = "Invalid URL",
                )
            val request = Request.Builder().url(endpoint).get().build()
            val startNs = System.nanoTime()
            try {
                pingClient.newCall(request).execute().use { response ->
                    val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                    val checkedAt = System.currentTimeMillis()
                    if (!response.isSuccessful) {
                        return@withContext ProbeSnapshot(
                            state = ProbeState.OFFLINE,
                            latencyMs = elapsedMs,
                            lastCheckedMs = checkedAt,
                            error = "HTTP ${response.code}",
                        )
                    }
                    val body = response.body.string()
                    val subsonic = parseEnvelope(body)
                    if (subsonic == null) {
                        return@withContext ProbeSnapshot(
                            state = ProbeState.OFFLINE,
                            latencyMs = elapsedMs,
                            lastCheckedMs = checkedAt,
                            error = "Invalid response",
                        )
                    }
                    if (subsonic.string("status").equals("ok", ignoreCase = true)) {
                        ProbeSnapshot(
                            state = ProbeState.ONLINE,
                            latencyMs = elapsedMs,
                            lastCheckedMs = checkedAt,
                        )
                    } else {
                        val errMsg = subsonic.obj("error")?.string("message")
                            ?.takeIf { it.isNotBlank() }
                            ?: "Server rejected request"
                        ProbeSnapshot(
                            state = ProbeState.OFFLINE,
                            latencyMs = elapsedMs,
                            lastCheckedMs = checkedAt,
                            error = errMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SocketTimeoutException) {
                ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = System.currentTimeMillis(),
                    error = "timeout",
                )
            } catch (_: InterruptedIOException) {
                ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = System.currentTimeMillis(),
                    error = "timeout",
                )
            } catch (e: IOException) {
                ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = System.currentTimeMillis(),
                    error = e.message?.take(80)?.ifBlank { null } ?: "unreachable",
                )
            } catch (t: Throwable) {
                ProbeSnapshot(
                    state = ProbeState.OFFLINE,
                    lastCheckedMs = System.currentTimeMillis(),
                    error = t.message?.take(80)?.ifBlank { null } ?: t.javaClass.simpleName,
                )
            }
        }

    suspend fun fetchAllTracks(
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<List<NavidromeTrack>> = withContext(Dispatchers.IO) {
        try {
            val (baseUrl, user) = requireCredentials(url, username, password)
            val collected = LinkedHashMap<String, NavidromeTrack>()
            var offset = 0
            var pages = 0
            while (pages < MAX_PAGES) {
                pages++
                val endpoint = buildEndpointUrl(
                    baseUrl = baseUrl,
                    endpoint = "search3.view",
                    username = user,
                    password = password,
                    params = listOf(
                        "query" to "",
                        "songCount" to PAGE_SIZE.toString(),
                        "songOffset" to offset.toString(),
                        "albumCount" to "0",
                        "artistCount" to "0",
                    ),
                ) ?: error("Invalid Navidrome server URL")
                val subsonic = executeGet(endpoint, "search3.view")
                val songs = subsonic.obj("searchResult3")?.array("song").orEmpty()
                if (songs.isEmpty()) break
                val beforeSize = collected.size
                for (element in songs) {
                    val track = (element as? JsonObject)?.let(::parseTrack) ?: continue
                    collected.putIfAbsent(track.id, track)
                }
                if (songs.size < PAGE_SIZE) break
                if (collected.size == beforeSize) break
                offset += songs.size
            }
            TrackLog.d(TAG, "search3.view synced ${collected.size} tracks")
            Result.success(collected.values.toList())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun fetchPlaylists(
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<List<NavidromePlaylist>> = withContext(Dispatchers.IO) {
        try {
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(baseUrl, "getPlaylists.view", user, password)
                ?: error("Invalid Navidrome server URL")
            val subsonic = executeGet(endpoint, "getPlaylists.view")
            val items = subsonic.obj("playlists")?.array("playlist").orEmpty()
            val playlists = items.mapNotNull { element ->
                (element as? JsonObject)?.let { parsePlaylist(it, user) }
            }
            TrackLog.d(TAG, "getPlaylists.view synced ${playlists.size} playlists")
            Result.success(playlists)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun fetchPlaylistTracks(
        playlistId: String,
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<List<NavidromeTrack>> = withContext(Dispatchers.IO) {
        try {
            require(playlistId.isNotBlank()) { "Playlist ID is required" }
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(
                baseUrl = baseUrl,
                endpoint = "getPlaylist.view",
                username = user,
                password = password,
                params = listOf("id" to playlistId),
            ) ?: error("Invalid Navidrome server URL")
            val subsonic = executeGet(endpoint, "getPlaylist.view")
            val entries = subsonic.obj("playlist")?.array("entry").orEmpty()
            Result.success(entries.mapNotNull { (it as? JsonObject)?.let(::parseTrack) })
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun createPlaylist(
        name: String,
        songIds: List<String> = emptyList(),
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<NavidromePlaylist> = withContext(Dispatchers.IO) {
        try {
            val trimmedName = name.trim()
            require(trimmedName.isNotEmpty()) { "Playlist name is required" }
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(baseUrl, "createPlaylist.view", user, password)
                ?: error("Invalid Navidrome server URL")
            val form = FormBody.Builder()
                .add("name", trimmedName)
                .apply {
                    for (songId in songIds) {
                        if (songId.isNotBlank()) add("songId", songId)
                    }
                }
                .build()
            val subsonic = executePost(endpoint, form, "createPlaylist.view")
            val playlistObj = subsonic.obj("playlist")
                ?: error("Server did not return created playlist")
            val created = parsePlaylist(playlistObj, user)
                ?: error("Created playlist was missing an ID")
            Result.success(created)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun renamePlaylist(
        playlistId: String,
        newName: String,
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val trimmedName = newName.trim()
            require(playlistId.isNotBlank()) { "Playlist ID is required" }
            require(trimmedName.isNotEmpty()) { "Playlist name is required" }
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(baseUrl, "updatePlaylist.view", user, password)
                ?: error("Invalid Navidrome server URL")
            val form = FormBody.Builder()
                .add("playlistId", playlistId)
                .add("name", trimmedName)
                .build()
            executePost(endpoint, form, "updatePlaylist.view")
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun deletePlaylist(
        playlistId: String,
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(playlistId.isNotBlank()) { "Playlist ID is required" }
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(
                baseUrl = baseUrl,
                endpoint = "deletePlaylist.view",
                username = user,
                password = password,
                params = listOf("id" to playlistId),
            ) ?: error("Invalid Navidrome server URL")
            executeGet(endpoint, "deletePlaylist.view")
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun addTracksToPlaylist(
        playlistId: String,
        songIds: List<String>,
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(playlistId.isNotBlank()) { "Playlist ID is required" }
            val cleanIds = songIds.filter { it.isNotBlank() }
            if (cleanIds.isEmpty()) return@withContext Result.success(Unit)
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(baseUrl, "updatePlaylist.view", user, password)
                ?: error("Invalid Navidrome server URL")
            val form = FormBody.Builder()
                .add("playlistId", playlistId)
                .apply {
                    for (songId in cleanIds) {
                        add("songIdToAdd", songId)
                    }
                }
                .build()
            executePost(endpoint, form, "updatePlaylist.view")
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun removeTrackFromPlaylist(
        playlistId: String,
        songIndexToRemove: Int,
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(playlistId.isNotBlank()) { "Playlist ID is required" }
            require(songIndexToRemove >= 0) { "Track index must be non-negative" }
            val (baseUrl, user) = requireCredentials(url, username, password)
            val endpoint = buildEndpointUrl(baseUrl, "updatePlaylist.view", user, password)
                ?: error("Invalid Navidrome server URL")
            val form = FormBody.Builder()
                .add("playlistId", playlistId)
                .add("songIndexToRemove", songIndexToRemove.toString())
                .build()
            executePost(endpoint, form, "updatePlaylist.view")
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun scrobble(
        songId: String,
        submission: Boolean,
        timeMs: Long? = null,
        url: String = NavidromeConfig.serverUrl.value,
        username: String = NavidromeConfig.username.value,
        password: String = NavidromeConfig.currentPassword(),
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            require(songId.isNotBlank()) { "Song ID is required" }
            val (baseUrl, user) = requireCredentials(url, username, password)
            val params = buildList {
                add("id" to songId)
                add("submission" to submission.toString())
                if (submission && timeMs != null && timeMs > 0L) {
                    add("time" to timeMs.toString())
                }
            }
            val endpoint = buildEndpointUrl(
                baseUrl = baseUrl,
                endpoint = "scrobble.view",
                username = user,
                password = password,
                params = params,
            ) ?: error("Invalid Navidrome server URL")
            executeGet(endpoint, "scrobble.view")
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Cover art URL with a deterministic per-artwork salt so Coil hits its
     * disk/memory cache across recompositions without sending a plaintext password.
     */
    fun coverArtUrl(
        url: String,
        username: String,
        password: String,
        coverArtId: String,
        size: Int = 512,
    ): String {
        val baseUrl = NavidromeConfig.normalizeUrl(url)
        val user = username.trim()
        if (!NavidromeConfig.isValidServerUrl(baseUrl) ||
            user.isBlank() ||
            password.isBlank() ||
            coverArtId.isBlank()
        ) {
            return ""
        }
        val salt = sha256Hex("bitchord-cover:$coverArtId:$size").take(12)
        val params = buildList {
            add("id" to coverArtId)
            if (size > 0) add("size" to size.toString())
        }
        return buildEndpointUrl(
            baseUrl = baseUrl,
            endpoint = "getCoverArt.view",
            username = user,
            password = password,
            params = params,
            salt = salt,
        )?.toString().orEmpty()
    }

    fun buildStreamPlan(
        track: NavidromeTrack,
        isMeteredMobile: Boolean,
    ): NavidromeStreamPlan = buildStreamPlan(
        track = track,
        isMeteredMobile = isMeteredMobile,
        url = NavidromeConfig.serverUrl.value,
        username = NavidromeConfig.username.value,
        password = NavidromeConfig.currentPassword(),
        policy = NavidromeConfig.mobileStreamPolicy.value,
        largeFileThresholdMb = NavidromeConfig.largeFileThresholdMb.value,
    )

    /**
     * Pure overload for deterministic unit tests and callers supplying explicit
     * configuration values.
     */
    fun buildStreamPlan(
        track: NavidromeTrack,
        isMeteredMobile: Boolean,
        url: String,
        username: String,
        password: String,
        policy: MobileStreamPolicy,
        largeFileThresholdMb: Int,
    ): NavidromeStreamPlan {
        val baseUrl = NavidromeConfig.normalizeUrl(url)
        val user = username.trim()
        val thresholdMb = largeFileThresholdMb.coerceIn(0, 2048)
        val thresholdBytes = thresholdMb.toLong() * BYTES_PER_MB
        val exceedsThreshold = thresholdMb > 0 && track.sizeBytes > thresholdBytes
        val transcode = when (policy) {
            MobileStreamPolicy.ALWAYS_OPUS_256 -> true
            MobileStreamPolicy.SMART_OPUS_256 -> isMeteredMobile
            MobileStreamPolicy.ALWAYS_RAW_FLAC -> isMeteredMobile && exceedsThreshold
        }
        val rawCodec = track.suffix.trim().uppercase(Locale.ROOT).ifBlank { "FLAC" }
        val sizeText = track.sizeBytes.takeIf { it > 0L }?.let(::formatMb)

        val streamParams = buildList {
            add("id" to track.id)
            if (transcode) {
                add("format" to "opus")
                add("maxBitRate" to OPUS_MAX_BITRATE.toString())
            } else {
                add("format" to "raw")
            }
        }
        val streamUrl = if (NavidromeConfig.isValidServerUrl(baseUrl) &&
            user.isNotBlank() &&
            password.isNotBlank()
        ) {
            buildEndpointUrl(
                baseUrl = baseUrl,
                endpoint = "stream.view",
                username = user,
                password = password,
                params = streamParams,
            )?.toString().orEmpty()
        } else {
            ""
        }

        val codecLabel = if (transcode) "OPUS ${OPUS_MAX_BITRATE}k" else rawCodec
        val detailLabel = if (!transcode) {
            if (sizeText != null) "Raw $rawCodec · $sizeText" else "Raw $rawCodec"
        } else {
            val reason = when {
                isMeteredMobile && policy == MobileStreamPolicy.ALWAYS_RAW_FLAC && exceedsThreshold ->
                    "mobile > $thresholdMb MB"
                isMeteredMobile && policy == MobileStreamPolicy.SMART_OPUS_256 -> "mobile"
                else -> "policy"
            }
            if (sizeText != null) {
                "Opus ${OPUS_MAX_BITRATE}k transcode ($reason, raw $sizeText)"
            } else {
                "Opus ${OPUS_MAX_BITRATE}k transcode ($reason)"
            }
        }

        return NavidromeStreamPlan(
            url = streamUrl,
            isTranscoded = transcode,
            codecLabel = codecLabel,
            detailLabel = detailLabel,
            track = track,
        )
    }

    private fun requireCredentials(
        url: String,
        username: String,
        password: String,
    ): Pair<String, String> {
        val baseUrl = NavidromeConfig.normalizeUrl(url)
        val user = username.trim()
        require(NavidromeConfig.isValidServerUrl(baseUrl)) { "Navidrome server URL is not configured" }
        require(user.isNotBlank() && password.isNotBlank()) { "Navidrome credentials are not configured" }
        val parsedUrl = baseUrl.toHttpUrlOrNull()
        require(
            parsedUrl != null &&
                (parsedUrl.scheme.equals("https", ignoreCase = true) ||
                    parsedUrl.scheme.equals("http", ignoreCase = true)),
        ) { "Navidrome server URL is invalid" }
        if (parsedUrl.scheme.equals("http", ignoreCase = true) && !cleartextPermitted(baseUrl)) {
            error("Navidrome requires HTTPS for non-local servers; plain HTTP is only allowed on local networks")
        }
        return baseUrl to user
    }

    private fun executeGet(url: HttpUrl, endpointName: String): JsonObject =
        executeRequest(Request.Builder().url(url).get().build(), endpointName)

    private fun executePost(url: HttpUrl, body: FormBody, endpointName: String): JsonObject =
        executeRequest(Request.Builder().url(url).post(body).build(), endpointName)

    private fun executeRequest(request: Request, endpointName: String): JsonObject {
        Http.transportClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw NavidromeException("$endpointName returned HTTP ${response.code}")
            }
            val raw = response.body.string()
            val subsonic = parseEnvelope(raw)
                ?: throw NavidromeException("$endpointName returned invalid OpenSubsonic JSON")
            if (!subsonic.string("status").equals("ok", ignoreCase = true)) {
                val errObj = subsonic.obj("error")
                val code = errObj?.int("code")
                val msg = errObj?.string("message")?.takeIf { it.isNotBlank() }
                    ?: "OpenSubsonic request failed"
                throw NavidromeException(if (code != null) "$msg (code $code)" else msg)
            }
            return subsonic
        }
    }

    private fun parseEnvelope(body: String): JsonObject? = runCatching {
        val root = json.parseToJsonElement(body) as? JsonObject ?: return null
        root.obj("subsonic-response")
    }.getOrNull()

    private fun parseTrack(obj: JsonObject): NavidromeTrack? {
        val id = obj.string("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val artist = obj.string("artist")?.takeIf { it.isNotBlank() }
            ?: obj.string("displayArtist").orEmpty()
        return NavidromeTrack(
            id = id,
            title = obj.string("title").orEmpty(),
            artist = artist,
            album = obj.string("album").orEmpty(),
            albumId = obj.string("albumId")?.takeIf { it.isNotBlank() },
            artistId = obj.string("artistId")?.takeIf { it.isNotBlank() },
            durationSec = (obj.int("duration") ?: 0).coerceAtLeast(0),
            isrc = obj.extractIsrc(),
            sizeBytes = (obj.long("size") ?: 0L).coerceAtLeast(0L),
            bitRateKbps = obj.int("bitRate")?.takeIf { it > 0 },
            suffix = obj.string("suffix").orEmpty(),
            coverArtId = obj.string("coverArt")?.takeIf { it.isNotBlank() },
        )
    }

    private fun parsePlaylist(obj: JsonObject, currentUsername: String): NavidromePlaylist? {
        val id = obj.string("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val songIds = obj.array("entry")
            ?.mapNotNull { (it as? JsonObject)?.string("id")?.takeIf(String::isNotBlank) }
            .orEmpty()
        val comment = obj.string("comment").orEmpty().lowercase(Locale.ROOT)
        val owner = obj.string("owner")
        val readOnly = obj.bool("readOnly") ?: false
        val explicitSmart = obj.bool("isSmart") ?: false
        // Navidrome flags a user's own smart playlists as readOnly (unlike
        // another user's shared static playlist, which carries owner != user).
        val isSmart = explicitSmart ||
            comment.contains("smart playlist") ||
            comment.contains("auto-generated") ||
            (readOnly && (owner.isNullOrBlank() || owner.equals(currentUsername, ignoreCase = true)))
        return NavidromePlaylist(
            id = id,
            name = obj.string("name").orEmpty(),
            songCount = (obj.int("songCount") ?: songIds.size).coerceAtLeast(0),
            durationSec = (obj.int("duration") ?: 0).coerceAtLeast(0),
            isSmart = isSmart,
            coverArtId = obj.string("coverArt")?.takeIf { it.isNotBlank() },
            songIds = songIds,
        )
    }

    private fun buildEndpointUrl(
        baseUrl: String,
        endpoint: String,
        username: String,
        password: String,
        params: List<Pair<String, String>> = emptyList(),
        salt: String = generateSalt(),
    ): HttpUrl? {
        val parsed = baseUrl.toHttpUrlOrNull() ?: return null
        val token = md5Hex(password + salt)
        return parsed.newBuilder()
            .addPathSegment("rest")
            .addPathSegment(endpoint)
            .apply {
                for ((key, value) in params) {
                    addQueryParameter(key, value)
                }
                addQueryParameter("u", username)
                addQueryParameter("t", token)
                addQueryParameter("s", salt)
                addQueryParameter("v", API_VERSION)
                addQueryParameter("c", CLIENT_NAME)
                addQueryParameter("f", "json")
            }
            .build()
    }

    private fun generateSalt(): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        return bytes.toHex()
    }

    private fun md5Hex(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8)).toHex()

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).toHex()

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (b in this@toHex) {
            val v = b.toInt() and 0xFF
            append(HEX_DIGITS[v ushr 4])
            append(HEX_DIGITS[v and 0x0F])
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes.toDouble() / BYTES_PER_MB.toDouble())

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.intOrNull ?: p.contentOrNull?.toIntOrNull()
    }

    private fun JsonObject.long(key: String): Long? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.longOrNull ?: p.contentOrNull?.toLongOrNull()
    }

    private fun JsonObject.bool(key: String): Boolean? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.booleanOrNull ?: p.contentOrNull?.toBooleanStrictOrNull()
    }

    private fun JsonObject.extractIsrc(): String? = when (val elem: JsonElement? = this["isrc"]) {
        is JsonArray -> elem.firstNotNullOfOrNull { item ->
            (item as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
        is JsonPrimitive -> elem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        else -> null
    }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    class NavidromeException(message: String) : IOException(message)
}
