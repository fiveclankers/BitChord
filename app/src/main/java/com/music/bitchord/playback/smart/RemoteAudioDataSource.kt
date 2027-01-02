package com.music.bitchord.playback.smart

import android.media.MediaDataSource
import androidx.media3.common.MimeTypes
import com.music.bitchord.data.Http
import com.music.bitchord.data.TrackLog
import com.music.bitchord.download.OfflineDash
import com.music.bitchord.playback.StreamContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Bounded remote [MediaDataSource] helpers used strictly for verifying acoustic
 * sync between a music video's YouTube audio and a candidate Navidrome or addon
 * audio stream before swapping playback.
 *
 * Supports:
 *  - Progressive HTTP streams with Range support (chunk-cached in memory so
 *    both opening and mid-track verification windows seek without downloading
 *    the entire lossless file).
 *  - Non-seekable progressive HTTP streams (e.g. Navidrome live Opus transcodes)
 *    via a bounded opening buffer.
 *  - MPEG-DASH `.mpd` manifests (e.g. Tidal addons) via [OfflineDash.plans],
 *    selecting the lightest stereo representation to keep sync checks fast and
 *    low-bandwidth.
 */
internal object RemoteAudioDataSource {

    private const val TAG = "VideoSync"
    private const val PROBE_BYTES = 64 * 1024
    private const val CHUNK_BYTES = 256 * 1024
    private const val MAX_CACHED_CHUNKS = 32 // 8 MiB ceiling per verification
    private const val MAX_SEQUENTIAL_BYTES = 4 * 1024 * 1024 // ~2 min at 256 kbps
    private const val MAX_DASH_SLICE_BYTES = 8 * 1024 * 1024

    /** Opened candidate audio windows ready for [VersionAudioAligner.measureVideoAudioSync]. */
    interface SyncAudioHandle : AutoCloseable {
        val openingSource: MediaDataSource

        /**
         * Returns a [MediaDataSource] capable of decoding `[startSec, endSec]`,
         * or null if this stream cannot safely provide a late window (e.g. a
         * non-seekable live transcode shorter than `startSec`).
         */
        suspend fun verifySource(startSec: Double, endSec: Double): MediaDataSource?
    }

    private val syncClient: OkHttpClient by lazy {
        Http.client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val transportSyncClient: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Opens [url] for bounded acoustic sync measurement, or returns null when
     * the stream cannot be read or uses an unsupported manifest format.
     */
    suspend fun openForSync(
        url: String,
        headers: Map<String, String> = emptyMap(),
        useTransportClient: Boolean = false,
        openingSec: Double = 55.0,
    ): SyncAudioHandle? = withContext(Dispatchers.IO) {
        val client = if (useTransportClient) transportSyncClient else syncClient
        val manifestMime = StreamContainer.manifestMimeOf(url)
        when {
            manifestMime == MimeTypes.APPLICATION_MPD || OfflineDash.handles(url) ->
                openDashForSync(client, url, headers, openingSec)
            manifestMime == MimeTypes.APPLICATION_M3U8 ->
                openHlsForSync(client, url, headers, openingSec)
            manifestMime != null -> {
                TrackLog.d(TAG, "skipping sync verification for unsupported manifest type $manifestMime")
                null
            }
            else -> openProgressiveForSync(client, url, headers)
        }
    }

    private fun openProgressiveForSync(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
    ): SyncAudioHandle? {
        val probeReq = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .header("Range", "bytes=0-${PROBE_BYTES - 1}")
            .get()
            .build()

        return try {
            client.newCall(probeReq).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (response.code == 206) {
                    val totalSize = parseTotalSize(response.header("Content-Range"))
                    val firstBytes = readBounded(body.byteStream(), PROBE_BYTES)
                    if (totalSize != null && totalSize > 0L && firstBytes.isNotEmpty()) {
                        val ds = RangeHttpMediaDataSource(
                            client = client,
                            url = url,
                            headers = headers,
                            totalSize = totalSize,
                            initialBytes = firstBytes,
                        )
                        return object : SyncAudioHandle {
                            override val openingSource: MediaDataSource = ds
                            override suspend fun verifySource(startSec: Double, endSec: Double): MediaDataSource = ds
                            override fun close() = runCatching { ds.close() }.let { }
                        }
                    }
                    if (firstBytes.isEmpty()) return null
                    val ds = ByteArrayMediaDataSource(firstBytes)
                    return object : SyncAudioHandle {
                        override val openingSource: MediaDataSource = ds
                        override suspend fun verifySource(startSec: Double, endSec: Double): MediaDataSource = ds
                        override fun close() = runCatching { ds.close() }.let { }
                    }
                }
                // Non-range 200 OK (e.g., live transcode): read bounded prefix into memory.
                val buffer = readBounded(body.byteStream(), MAX_SEQUENTIAL_BYTES)
                if (buffer.isEmpty()) return null
                val ds = ByteArrayMediaDataSource(buffer)
                object : SyncAudioHandle {
                    override val openingSource: MediaDataSource = ds
                    override suspend fun verifySource(startSec: Double, endSec: Double): MediaDataSource = ds
                    override fun close() = runCatching { ds.close() }.let { }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            TrackLog.d(TAG, "progressive sync probe failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun openDashForSync(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        openingSec: Double,
    ): SyncAudioHandle? {
        val manifestReq = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        val manifestText = try {
            client.newCall(manifestReq).execute().use { response ->
                if (!response.isSuccessful) return null
                val stream = response.body?.byteStream() ?: return null
                readBounded(stream, 1_048_577).takeIf { it.size <= 1_048_576 }?.decodeToString() ?: return null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            TrackLog.d(TAG, "DASH manifest fetch for sync failed: ${e.javaClass.simpleName}")
            return null
        }

        val plans = runCatching { OfflineDash.plans(manifestText) }.getOrNull().orEmpty()
        if (plans.isEmpty()) return null
        // Prefer the lightest non-Atmos representation for fast, low-bandwidth
        // energy-envelope verification; every representation shares the same master clock.
        val chosenRaw = plans
            .filterNot { plan ->
                val c = OfflineDash.codecName(plan.codecs).orEmpty()
                c.startsWith("ec-3") || c.startsWith("ac-3")
            }
            .minByOrNull { it.bandwidth.takeIf { bw -> bw > 0L } ?: Long.MAX_VALUE }
            ?: plans.minByOrNull { it.bandwidth.takeIf { bw -> bw > 0L } ?: Long.MAX_VALUE }
            ?: return null
        val plan = OfflineDash.resolvePlan(chosenRaw, url)
        if (headers.isNotEmpty() && !sameOrigin(url, plan.media + plan.initialization)) return null

        val initBytes = fetchBytes(client, plan.initialization, headers, MAX_DASH_SLICE_BYTES)
            ?: return null
        val openingBytes = assembleDashWindow(
            client = client,
            plan = plan,
            initBytes = initBytes,
            headers = headers,
            startSec = 0.0,
            endSec = openingSec,
        ) ?: return null

        val openingDs = ByteArrayMediaDataSource(openingBytes)
        return object : SyncAudioHandle {
            override val openingSource: MediaDataSource = openingDs
            override suspend fun verifySource(startSec: Double, endSec: Double): MediaDataSource? =
                withContext(Dispatchers.IO) {
                    val slice = assembleDashWindow(
                        client = client,
                        plan = plan,
                        initBytes = initBytes,
                        headers = headers,
                        startSec = startSec,
                        endSec = endSec,
                    ) ?: return@withContext null
                    ByteArrayMediaDataSource(slice)
                }

            override fun close() {
                runCatching { openingDs.close() }
            }
        }
    }

    private fun openHlsForSync(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        openingSec: Double,
    ): SyncAudioHandle? {
        val playlistReq = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        val playlistText = try {
            client.newCall(playlistReq).execute().use { response ->
                if (!response.isSuccessful) return null
                val stream = response.body?.byteStream() ?: return null
                readBounded(stream, 1_048_577).takeIf { it.size <= 1_048_576 }?.decodeToString() ?: return null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            TrackLog.d(TAG, "HLS playlist fetch for sync failed: ${e.javaClass.simpleName}")
            return null
        }

        val parsed = parseHlsPlaylist(playlistText, url) ?: return null
        if (headers.isNotEmpty() && !sameOrigin(url, parsed.mediaUrls + listOfNotNull(parsed.initializationUrl))) return null
        val initBytes = parsed.initializationUrl?.let { initUrl ->
            fetchBytes(client, initUrl, headers, MAX_DASH_SLICE_BYTES) ?: return null
        } ?: ByteArray(0)
        val plan = OfflineDash.Plan(
            initialization = parsed.initializationUrl.orEmpty(),
            media = parsed.mediaUrls,
            seconds = parsed.durationsSec,
        )
        val openingBytes = assembleDashWindow(
            client = client,
            plan = plan,
            initBytes = initBytes,
            headers = headers,
            startSec = 0.0,
            endSec = openingSec,
        ) ?: return null

        val openingDs = ByteArrayMediaDataSource(openingBytes)
        return object : SyncAudioHandle {
            override val openingSource: MediaDataSource = openingDs
            override suspend fun verifySource(startSec: Double, endSec: Double): MediaDataSource? =
                withContext(Dispatchers.IO) {
                    val slice = assembleDashWindow(
                        client = client,
                        plan = plan,
                        initBytes = initBytes,
                        headers = headers,
                        startSec = startSec,
                        endSec = endSec,
                    ) ?: return@withContext null
                    ByteArrayMediaDataSource(slice)
                }

            override fun close() {
                runCatching { openingDs.close() }
            }
        }
    }

    internal data class ParsedHls(
        val initializationUrl: String?,
        val mediaUrls: List<String>,
        val durationsSec: List<Double>,
    )

    internal fun parseHlsPlaylist(playlist: String, playlistUrl: String): ParsedHls? {
        if (!playlist.trimStart().startsWith("#EXTM3U")) return null
        if (playlist.contains("#EXT-X-KEY:") && !playlist.contains("METHOD=NONE")) return null
        val base = playlistUrl.toHttpUrlOrNull() ?: return null
        val initRaw = Regex("#EXT-X-MAP:.*URI=\"([^\"]+)\"").find(playlist)?.groupValues?.get(1)
        val initUrl = initRaw?.let { base.resolve(it)?.toString() ?: it }
        val urls = ArrayList<String>()
        val durations = ArrayList<Double>()
        var pendingDuration: Double? = null
        for (rawLine in playlist.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:")) {
                pendingDuration = line.removePrefix("#EXTINF:")
                    .substringBefore(',')
                    .trim()
                    .toDoubleOrNull()
                    ?.takeIf { it > 0.0 }
                continue
            }
            if (line.startsWith("#")) continue
            val resolved = base.resolve(line)?.toString() ?: continue
            urls.add(resolved)
            durations.add(pendingDuration ?: 4.0)
            pendingDuration = null
        }
        if (urls.isEmpty()) return null
        return ParsedHls(initUrl, urls, durations)
    }

    private fun assembleDashWindow(
        client: OkHttpClient,
        plan: OfflineDash.Plan,
        initBytes: ByteArray,
        headers: Map<String, String>,
        startSec: Double,
        endSec: Double,
    ): ByteArray? {
        val out = ByteArrayOutputStream(min(MAX_DASH_SLICE_BYTES, initBytes.size * 8))
        out.write(initBytes)
        var cursorSec = 0.0
        var addedMedia = false
        for (i in plan.media.indices) {
            val segDur = plan.seconds.getOrElse(i) { 4.0 }.coerceAtLeast(0.1)
            val segEnd = cursorSec + segDur
            if (segEnd > startSec && cursorSec < endSec) {
                val remainingBudget = MAX_DASH_SLICE_BYTES - out.size()
                if (remainingBudget <= 0) break
                val segBytes = fetchBytes(client, plan.media[i], headers, remainingBudget) ?: return null
                out.write(segBytes)
                addedMedia = true
            }
            cursorSec = segEnd
            if (cursorSec >= endSec) break
        }
        return if (addedMedia) out.toByteArray() else null
    }

    // A manifest cannot delegate the caller's credentials to another host.
    internal fun sameOrigin(baseUrl: String, urls: List<String>): Boolean {
        val base = baseUrl.toHttpUrlOrNull() ?: return false
        return urls.all { raw ->
            val url = raw.toHttpUrlOrNull() ?: return@all false
            url.scheme == base.scheme && url.host == base.host && url.port == base.port
        }
    }

    private fun fetchBytes(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
    ): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        return try {
            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return null
                val stream = response.body?.byteStream() ?: return null
                readBounded(stream, maxBytes)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(min(maxBytes, 256 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val toRead = min(buf.size, maxBytes - total)
            val n = stream.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    internal fun parseTotalSize(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0) return null
        return contentRange.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L }
    }

    private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0 || position >= data.size) return -1
            val pos = position.toInt()
            val count = min(size, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, count)
            return count
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }

    private class RangeHttpMediaDataSource(
        private val client: OkHttpClient,
        private val url: String,
        private val headers: Map<String, String>,
        private val totalSize: Long,
        initialBytes: ByteArray,
    ) : MediaDataSource() {

        @Volatile
        private var closed = false

        private val chunks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
                size > MAX_CACHED_CHUNKS
        }

        private val headBytes: ByteArray = initialBytes

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (closed) return -1
            if (size == 0) return 0
            if (position < 0 || position >= totalSize) return -1

            // Serve small header reads directly from the initial probe.
            if (position < headBytes.size) {
                val pos = position.toInt()
                val avail = min(size, headBytes.size - pos)
                System.arraycopy(headBytes, pos, buffer, offset, avail)
                return avail
            }

            val chunkIndex = position / CHUNK_BYTES
            val chunkStart = chunkIndex * CHUNK_BYTES
            val chunk = loadChunk(chunkIndex, chunkStart) ?: return -1
            val inChunk = (position - chunkStart).toInt()
            if (inChunk < 0 || inChunk >= chunk.size) return -1
            val count = min(size, chunk.size - inChunk)
            System.arraycopy(chunk, inChunk, buffer, offset, count)
            return count
        }

        private fun loadChunk(chunkIndex: Long, chunkStart: Long): ByteArray? {
            synchronized(chunks) {
                chunks[chunkIndex]?.let { return it }
            }
            if (closed) return null
            val chunkEnd = min(totalSize - 1L, chunkStart + CHUNK_BYTES - 1L)
            val req = Request.Builder()
                .url(url)
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .header("Range", "bytes=$chunkStart-$chunkEnd")
                .get()
                .build()
            val bytes = try {
                client.newCall(req).execute().use { response ->
                    if (response.code != 206) return null
                    val stream = response.body?.byteStream() ?: return null
                    readBounded(stream, CHUNK_BYTES)
                }
            } catch (_: IOException) {
                null
            } catch (_: Exception) {
                null
            } ?: return null

            synchronized(chunks) {
                chunks[chunkIndex] = bytes
            }
            return bytes
        }

        override fun getSize(): Long = totalSize

        override fun close() {
            closed = true
            synchronized(chunks) { chunks.clear() }
        }
    }
}
