package com.music.bitchord.connect

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.music.bitchord.BuildConfig
import com.music.bitchord.R
import com.music.bitchord.data.Http
import com.music.bitchord.data.LikeState
import com.music.bitchord.data.apple.AppleMusicConfig
import com.music.bitchord.data.apple.ApplePlaybackBridge
import com.music.bitchord.data.lyrics.LyricAlignment
import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.data.lyrics.LyricsRepository
import com.music.bitchord.data.lyrics.LyricsSource
import com.music.bitchord.data.navidrome.NavidromeConfig
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromeProbe
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.TrackMatcher
import com.music.bitchord.download.Downloads
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.NavidromePlaybackBridge
import com.music.bitchord.playback.PlaybackService
import com.music.bitchord.playback.QueueShuffle
import com.music.bitchord.playback.cast.CastController
import com.music.bitchord.playback.cast.RemoteSpeaker
import com.music.bitchord.playback.startQueue
import com.music.bitchord.playback.toMediaItem
import com.music.bitchord.playback.toSong
import com.music.bitchord.playback.toggleAutoplay
import com.music.bitchord.playback.toggleShuffle
import com.music.bitchord.wear.WearBridge
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.interfaces.ECPublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * BitChord Connect on the phone: the desktop app on the same network, as a
 * speaker this phone can send its music to and as a remote that can send its
 * own here. See [ConnectProtocol] for the wire, [PcSpeaker] for the phone
 * driving the desktop.
 *
 * The phone is the side that listens. A WebSocket server runs while the app's
 * process does, advertised over mDNS as [ConnectProtocol.SERVICE_TYPE]; the
 * desktop finds it there, or on its default gateway when this phone *is* the
 * gateway (a hotspot, USB tethering), and dials in.
 *
 * Main thread for everything a listener can see; the sockets run on IO.
 */
object LanConnect {
    private const val TAG = "BitChordConnect"

    /** How often the playhead is compared with what the computer was last told. */
    private const val PUBLISH_TICK_MS = 250L

    /** How far the computer's idea of the playhead may stray before it is corrected. */
    private const val DRIFT_MS = 250L

    /** Short coalescing window when State arrives just ahead of Queue. */
    private const val FOLLOW_DELAY_MS = 120L

    /** A desktop that is connected right now. */
    data class Peer(
        val id: String,
        val name: String,
        val platform: String,
        val form: String,
        /** What it last said it is playing; null until it says. */
        val state: State? = null,
        /** elapsedRealtime when [state] arrived, to run its playhead on from. */
        val stateAt: Long = 0L,
        val queue: Queue? = null,
        val addons: List<ConnectAddon>? = null,
    ) {
        /** Its playhead now, run on from the last report. */
        fun positionNow(): Long {
            val s = state ?: return 0L
            val dur = s.durationMs.takeIf { it > 0L } ?: s.track?.durationMs?.takeIf { it > 0L } ?: 0L
            val base = s.positionMs.coerceAtLeast(0L)
            if (!s.playing || s.buffering || s.ended) return if (dur > 0L) base.coerceAtMost(dur) else base
            val rate = s.rate.takeIf { it.isFinite() && it >= 0f } ?: 1f
            val ran = ((android.os.SystemClock.elapsedRealtime() - stateAt).coerceAtLeast(0L) * rate).toLong()
            return (base + ran).let { if (dur > 0L) it.coerceAtMost(dur) else it }
        }
    }

    /** A desktop asking to pair; both screens show [code]. */
    data class PairingRequest(val name: String, val platform: String, val form: String, val code: String)

    /** A QR/URI pairing invite advertised by the desktop app. */
    data class PairInvite(val host: String, val port: Int, val token: String, val name: String? = null)

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    private val _pairing = MutableStateFlow<PairingRequest?>(null)
    val pairing: StateFlow<PairingRequest?> = _pairing.asStateFlow()

    private val _paired = MutableStateFlow<List<PairedDevice>>(emptyList())
    val paired: StateFlow<List<PairedDevice>> = _paired.asStateFlow()

    private val _enabled = MutableStateFlow(false)
    /** Whether this phone can be found at all: off, or no secure storage to keep keys in. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name.asStateFlow()

    /** The desktop the music is on, while this phone is its remote; null while it plays here. */
    private val _speakerPeer = MutableStateFlow<String?>(null)
    val speakerPeer: StateFlow<String?> = _speakerPeer.asStateFlow()

    private val _speakerVolume = MutableStateFlow<Float?>(null)
    /** That desktop's volume, 0..1, while it is the speaker. */
    val speakerVolume: StateFlow<Float?> = _speakerVolume.asStateFlow()

    /** Explicit independent playback mode: phone and PC play separate queues concurrently. */
    private val _independentMode = MutableStateFlow(false)
    val independentMode: StateFlow<Boolean> = _independentMode.asStateFlow()

    private lateinit var app: Context
    private var store: ConnectStore? = null
    // Logged rather than thrown: nothing Connect does is worth the app.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.w(TAG, "connect: ${e.message}", e) },
    )
    private val main = Handler(Looper.getMainLooper())

    private val _localEndpointState = MutableStateFlow<Pair<String, Int>?>(null)
    val localEndpointState: StateFlow<Pair<String, Int>?> = _localEndpointState.asStateFlow()

    private val lifecycleLock = Any()

    @Volatile
    private var startJob: Job? = null

    @Volatile
    private var server: EmbeddedServer<*, *>? = null
    @Volatile
    private var port = 0
    private val knockClient: OkHttpClient by lazy {
        Http.transportClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val sessions = ConcurrentHashMap<String, Session>()
    private var pairingDecision: CompletableDeferred<Boolean>? = null

    private var speaker: PcSpeaker? = null
    private var localPlayerProvider: (() -> ExoPlayer?)? = null
    private var scrobbleHandoffProvider: ((mediaId: String) -> ScrobbleHandoff?)? = null
    private var scrobbleHandoffReceiver: ((matchIds: Set<String>, handoff: ScrobbleHandoff?) -> Unit)? = null

    /** Set when the listener explicitly pulls playback onto this phone; prevents auto-route from fighting them. */
    @Volatile
    private var localOverrideActive = false

    /** Track ids recently rejected by Sonora so auto-routing never retries them in a loop. */
    private val rejectedAutoRouteMediaIds = ConcurrentHashMap.newKeySet<String>()

    /** Background evaluation job for optional paired Sonora auto-routing (off-main download/index checks). */
    private var autoRouteJob: Job? = null
    private var pendingAutoRouteKey: Pair<String, String>? = null

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        store = ConnectStore.open(app)
        val s = store
        if (s == null) {
            Log.w(TAG, "no secure storage for pairing keys; Connect stays off")
            return
        }
        _name.value = s.customName ?: ConnectStore.systemName(app)
        _paired.value = s.paired()
        if (s.enabled) start()
    }

    // ---- Settings ---------------------------------------------------------------

    fun setEnabled(on: Boolean) {
        val s = store ?: return
        s.enabled = on
        if (on) start() else stop()
    }

    fun rename(name: String?) {
        val s = store ?: return
        s.customName = name
        _name.value = s.customName ?: ConnectStore.systemName(app)
        sessions.values.forEach { it.send(DeviceInfo(_name.value)) }
        // The advertised name follows: the desktop lists phones by it before pairing.
        if (_enabled.value) {
            unregisterNsd()
            registerNsd()
        }
    }

    fun forget(id: String) {
        val s = store ?: return
        s.forget(id)
        _paired.value = s.paired()
        if (AppleMusicConfig.preferredPeerId.value == id) {
            cancelPendingAutoRoute()
            AppleMusicConfig.onPeerForgotten(id)
        }
        sessions[id]?.close("forgotten")
    }

    fun acceptPairing() = decidePairing(true)

    fun declinePairing() = decidePairing(false)

    /** Returns `(phoneLanIpv4, port)` while the Connect server is running, or `null` otherwise. */
    fun localEndpoint(): Pair<String, Int>? = localEndpointState.value

    /**
     * Parses `bitchord-connect://pair?host=...&port=...&token=...&name=...`,
     * validating non-blank host, port in `1..65535`, and non-blank token.
     */
    fun parsePairUri(uri: Uri): PairInvite? {
        if (!uri.scheme.equals("bitchord-connect", ignoreCase = true)) return null
        if (!uri.authority.equals("pair", ignoreCase = true)) return null
        val host = uri.getQueryParameter("host")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (host.any { it.isWhitespace() } || '/' in host || '?' in host || '#' in host) return null
        val portNum = uri.getQueryParameter("port")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val token = uri.getQueryParameter("token")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val name = uri.getQueryParameter("name")?.trim()?.takeIf { it.isNotEmpty() }
        return PairInvite(host = host, port = portNum, token = token, name = name)
    }

    /** Parses a full `bitchord-connect://pair?...` URI string or trimmed `pair?...` text. */
    fun parsePairText(raw: String): PairInvite? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidate = when {
            trimmed.startsWith("bitchord-connect://", ignoreCase = true) -> trimmed
            trimmed.startsWith("pair?", ignoreCase = true) -> "bitchord-connect://$trimmed"
            else -> return null
        }
        return runCatching { parsePairUri(Uri.parse(candidate)) }.getOrNull()
    }

    /**
     * Ensures this phone's Connect server is listening, then POSTs this phone's
     * LAN endpoint and the invite token to `http://<host>:<port>/knock`.
     */
    suspend fun knockPc(host: String, port: Int, token: String): Result<Unit> {
        if (!::app.isInitialized || store == null) {
            return Result.failure(IllegalStateException("BitChord Connect is unavailable on this device"))
        }
        val cleanHost = host.trim()
        val cleanToken = token.trim()
        if (cleanHost.isEmpty()) {
            return Result.failure(IllegalArgumentException("PC host address is empty"))
        }
        if (port !in 1..65535) {
            return Result.failure(IllegalArgumentException("PC port must be between 1 and 65535"))
        }
        if (cleanToken.isEmpty()) {
            return Result.failure(IllegalArgumentException("Pairing token is missing"))
        }
        if (server == null || this.port <= 0 || !_enabled.value) {
            setEnabled(true)
            val started = withTimeoutOrNull(5_000L) {
                while (server == null || this@LanConnect.port <= 0) {
                    if (server == null && !_enabled.value && startJob?.isActive != true) return@withTimeoutOrNull false
                    delay(50L)
                }
                true
            } ?: false
            if (!started) {
                return Result.failure(IllegalStateException("Could not start BitChord Connect server on this phone"))
            }
        }
        if (_localEndpointState.value == null && server != null && this.port > 0) {
            _localEndpointState.value = findSiteLocalIpv4()?.let { it to this.port }
        }
        val (phoneHost, phonePort) = localEndpoint()
            ?: return Result.failure(IllegalStateException("No local LAN IPv4 address found on this phone"))
        val url = runCatching {
            HttpUrl.Builder()
                .scheme("http")
                .host(cleanHost.removePrefix("[").removeSuffix("]"))
                .port(port)
                .addPathSegment("knock")
                .build()
        }.getOrElse {
            return Result.failure(IllegalArgumentException("Invalid PC address: $cleanHost:$port"))
        }
        val payload = buildJsonObject {
            put("token", cleanToken)
            put("host", phoneHost)
            put("port", phonePort)
        }.toString()
        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return withContext(Dispatchers.IO) {
            try {
                knockClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        Result.success(Unit)
                    } else if (response.code == 401 || response.code == 403) {
                        Result.failure(IOException("Pairing invite expired or rejected (HTTP ${response.code})"))
                    } else {
                        Result.failure(IOException("PC rejected pairing knock (HTTP ${response.code})"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SocketTimeoutException) {
                Result.failure(IOException("Timed out reaching PC at $cleanHost:$port"))
            } catch (e: IOException) {
                Result.failure(IOException(e.message?.takeIf { it.isNotBlank() } ?: "Could not reach PC at $cleanHost:$port", e))
            } catch (t: Throwable) {
                Result.failure(IOException("Could not reach PC at $cleanHost:$port", t))
            }
        }
    }

    private fun findSiteLocalIpv4(): String? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        var fallback: String? = null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val name = iface.name.orEmpty().lowercase()
            val preferred = name.startsWith("wlan") ||
                name.startsWith("ap") ||
                name.startsWith("swlan") ||
                name.startsWith("eth") ||
                name.startsWith("rndis") ||
                name.startsWith("usb")
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (preferred) return@runCatching ip
                    if (fallback == null) fallback = ip
                }
            }
        }
        fallback
    }.getOrNull()

    private fun decidePairing(accept: Boolean) {
        pairingDecision?.complete(accept)
    }

    // ---- The speaker: this phone driving a desktop ---------------------------------

    /** Built by the playback service alongside the Cast and watch speakers. */
    fun createSpeaker(
        localPlayer: () -> ExoPlayer?,
        onChanged: () -> Unit,
        captureScrobbleHandoff: (mediaId: String) -> ScrobbleHandoff? = { null },
        onIncomingScrobbleHandoff: (matchIds: Set<String>, handoff: ScrobbleHandoff?) -> Unit = { _, _ -> },
    ): RemoteSpeaker = PcSpeaker(
        localPlayer = localPlayer,
        send = { peer, message -> sessions[peer]?.send(message) != null },
        notPortable = { peer ->
            val name = _peers.value.firstOrNull { it.id == peer }?.name ?: "PC"
            toast(app.getString(R.string.connect_track_not_portable, name))
        },
        onUnplayable = { peer, message ->
            val name = _peers.value.firstOrNull { it.id == peer }?.name ?: "PC"
            toast(message ?: app.getString(R.string.connect_track_not_portable, name))
        },
        onRejectedMedia = { mediaId ->
            rejectedAutoRouteMediaIds.add(mediaId)
        },
        captureScrobbleHandoff = captureScrobbleHandoff,
        onTakeBackHandoff = onIncomingScrobbleHandoff,
        onChanged = {
            val active = speaker?.takeIf { it.active }
            _speakerPeer.value = active?.peerId
            _speakerVolume.value = active?.let { it.deviceVolume / 100f }
            onChanged()
        },
    ).also {
        localPlayerProvider = localPlayer
        scrobbleHandoffProvider = captureScrobbleHandoff
        scrobbleHandoffReceiver = onIncomingScrobbleHandoff
        speaker = it
        // Cold start: if a paired PC already connected and reported active playback
        // before PlaybackService created PcSpeaker, mirror it immediately once init settles.
        main.post { maybeFollowActivePeer() }
    }

    fun releaseSpeaker() {
        cancelPendingAutoRoute()
        cancelPendingFollow()
        speaker?.takeIf { it.active }?.stop(resumeHere = false, notifyPeer = false)
        speaker = null
        localPlayerProvider = null
        scrobbleHandoffProvider = null
        scrobbleHandoffReceiver = null
        _speakerPeer.value = null
        _speakerVolume.value = null
    }

    /** Whether this phone currently has a track loaded locally (playing or paused). */
    fun hasLocalTrack(): Boolean {
        if (speaker?.active == true) return false
        return localPlayerProvider?.invoke()?.currentMediaItem != null ||
            controller?.takeIf { it.isConnected }?.currentMediaItem != null
    }

    private fun isLocalPlaybackActive(): Boolean {
        if (speaker?.active == true) return false
        val p = localPlayerProvider?.invoke()
        if (p != null) return p.playWhenReady && p.playbackState != Player.STATE_ENDED
        val c = controller?.takeIf { it.isConnected }
        return c != null && c.playWhenReady && c.playbackState != Player.STATE_ENDED
    }

    private fun otherRemoteActive(): Boolean =
        CastController.state.value.casting ||
            WearBridge.watchOutput.value.active ||
            com.music.bitchord.data.listentogether.ListenTogether.state.value.inParty

    /**
     * Explicit device-picker selection of a PC: if that PC is already playing and
     * this phone is idle, rejoins/controls the PC without stomping its playback;
     * otherwise transfers this phone's playback to that PC. Main thread.
     */
    fun selectPeer(id: String) {
        val peer = _peers.value.firstOrNull { it.id == id }
        val action = ConnectSessionPolicy.resolvePeerTapAction(
            isCurrentSpeaker = speaker?.peerId == id && speaker?.active == true,
            peerState = peer?.state,
            phoneHasTrack = hasLocalTrack(),
        )
        when (action) {
            PeerTapAction.NONE -> return
            PeerTapAction.FOLLOW_REMOTE -> {
                if (!isLocalPlaybackActive()) {
                    followPeerExplicit(id)
                } else {
                    transferToPeer(id)
                }
            }
            PeerTapAction.TRANSFER_TO_PEER -> transferToPeer(id)
        }
    }

    /** Explicitly transfers this phone's current queue and position to [id]. Main thread. */
    fun transferToPeer(id: String) {
        cancelPendingAutoRoute()
        cancelPendingFollow()
        disconnectedSpeaker = null
        suppressedAutoFollowPeer = null
        localOverrideActive = false
        _independentMode.value = false
        rejectedAutoRouteMediaIds.clear()
        cancelLoad()
        if (speaker?.peerId == id && speaker?.active == true) return
        // One speaker at a time: a receiver lets go first, and the desktop
        // picks the queue up from where the phone's player is.
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)
        if (WearBridge.watchOutput.value.active) WearBridge.leaveWatchOutput()
        val s = speaker
        if (s == null) {
            // The playback service isn't up (nothing has played yet): wake it
            // and try again once its speaker exists.
            withController { main.post { transferToPeer(id) } }
            return
        }
        s.start(id)
        publishNow()
    }

    /**
     * Explicitly rejoins/controls a connected PC that is already playing (or paused
     * with a track) without sending a Load or disturbing the PC's audio. Main thread.
     */
    fun followPeerExplicit(id: String) {
        cancelPendingAutoRoute()
        cancelPendingFollow()
        disconnectedSpeaker = null
        suppressedAutoFollowPeer = null
        localOverrideActive = false
        _independentMode.value = false
        rejectedAutoRouteMediaIds.clear()
        cancelLoad()
        if (speaker?.peerId == id && speaker?.active == true) return
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)
        if (WearBridge.watchOutput.value.active) WearBridge.leaveWatchOutput()
        val peer = _peers.value.firstOrNull { it.id == id } ?: return
        val state = peer.state?.takeIf(ConnectSessionPolicy::isAttachableDesktopState)
        if (state == null) {
            transferToPeer(id)
            return
        }
        val s = speaker
        if (s == null) {
            withController { main.post { followPeerExplicit(id) } }
            return
        }
        s.attach(id, state, peer.queue, stateAt = peer.stateAt, forcePauseLocal = true)
        publishNow()
    }

    /**
     * Explicit Independent Mode: keep any connected PC playing untouched while
     * detaching this phone so it can play a different song concurrently.
     * Outgoing Connect [State] frames advertise `independent = true` so a paused
     * desktop never auto-follows this phone. Main thread.
     */
    fun enterIndependentMode() {
        cancelPendingAutoRoute()
        cancelPendingFollow()
        disconnectedSpeaker = null
        suppressedAutoFollowPeer = null
        localOverrideActive = true
        _independentMode.value = true
        speaker?.takeIf { it.active }?.stop(
            resumeHere = false,
            notifyPeer = false,
            restoreStashedLocal = true,
        )
        // MediaController still holds the PC snapshot until Media3's route event.
        publishSoon()
    }

    /**
     * Leaves explicit Independent Mode without stomping active local playback.
     * When [rejoinIfIdle] is true and this phone is idle, mirrors an actively
     * playing desktop peer if one is connected. Main thread.
     */
    fun exitIndependentMode(rejoinIfIdle: Boolean = true) {
        if (!_independentMode.value) return
        _independentMode.value = false
        localOverrideActive = false
        suppressedAutoFollowPeer = null
        if (rejoinIfIdle) {
            maybeFollowActivePeer()
        }
        publishNow()
    }

    /**
     * A desktop playing music of its own while this phone is idle: the phone
     * becomes its remote by itself, showing the desktop's track and queue,
     * with nothing sent to it.
     */
    private var disconnectedSpeaker: String? = null
    private var suppressedAutoFollowPeer: String? = null
    private var pendingFollowPeer: String? = null
    private var pendingFollowRunnable: Runnable? = null

    private fun cancelPendingFollow() {
        pendingFollowRunnable?.let(main::removeCallbacks)
        pendingFollowRunnable = null
        pendingFollowPeer = null
    }

    private fun followPeerSoon(id: String) {
        cancelPendingFollow()
        pendingFollowPeer = id
        val task = Runnable {
            pendingFollowRunnable = null
            pendingFollowPeer = null
            followPeer(id)
        }
        pendingFollowRunnable = task
        main.postDelayed(task, FOLLOW_DELAY_MS)
    }

    private fun maybeFollowActivePeer() {
        val activeSpeakerId = speaker?.takeIf { it.active }?.peerId
        val candidate = _peers.value.firstOrNull { peer ->
            ConnectSessionPolicy.shouldAutoFollowOnColdStart(
                peerId = peer.id,
                state = peer.state,
                activeSpeakerPeerId = activeSpeakerId,
                disconnectedSpeakerPeerId = disconnectedSpeaker,
                independentMode = _independentMode.value,
                suppressedPeerId = suppressedAutoFollowPeer,
                localPlaybackActive = isLocalPlaybackActive(),
                otherRemoteActive = otherRemoteActive(),
                incomingLoadActive = incoming != null,
            )
        } ?: return
        followPeer(candidate.id)
    }

    private fun followPeer(id: String) {
        val peer = _peers.value.firstOrNull { it.id == id } ?: return
        val canFollow = ConnectSessionPolicy.shouldAutoFollowOnColdStart(
            peerId = id,
            state = peer.state,
            activeSpeakerPeerId = speaker?.takeIf { it.active }?.peerId,
            disconnectedSpeakerPeerId = disconnectedSpeaker,
            independentMode = _independentMode.value,
            suppressedPeerId = suppressedAutoFollowPeer,
            localPlaybackActive = isLocalPlaybackActive(),
            otherRemoteActive = otherRemoteActive(),
            incomingLoadActive = incoming != null,
        )
        if (!canFollow) {
            // If phone started local playback while PC was disconnected, don't
            // force a rejoin on reconnect.
            if (disconnectedSpeaker == id && (isLocalPlaybackActive() || _independentMode.value)) {
                disconnectedSpeaker = null
            }
            return
        }
        val state = peer.state ?: return
        val s = speaker
        if (s == null) {
            // Nothing has played here yet: wake the playback service, and
            // follow once its speaker exists, if the desktop still plays.
            withController {
                main.post { if (speaker != null) followPeer(id) }
            }
            return
        }
        if (s.attach(id, state, peer.queue, stateAt = peer.stateAt, forcePauseLocal = false)) {
            disconnectedSpeaker = null
            publishNow()
        }
    }

    /** Hands playback to the preferred (or first connected) paired Sonora PC. */
    fun selectPreferredSonoraPeer(): Boolean {
        val targetId = AppleMusicConfig.resolveTargetPeerId(
            connectedPeerIds = _peers.value.map { it.id },
            pairedSonoraEnabled = true,
            preferredPeerId = AppleMusicConfig.preferredPeerId.value,
        ) ?: return false
        transferToPeer(targetId)
        return true
    }

    /** Clears the local-phone override (for example when the user enables auto-routing). */
    fun clearLocalOverride() {
        localOverrideActive = false
        rejectedAutoRouteMediaIds.clear()
    }

    /** Cancels any in-flight paired Sonora auto-route evaluation. Main thread. */
    fun cancelPendingAutoRoute() {
        autoRouteJob?.cancel()
        autoRouteJob = null
        pendingAutoRouteKey = null
    }

    /**
     * When the user has explicitly opted into paired Sonora Apple Music auto-routing,
     * hands eligible locally-started tracks over to the chosen connected Sonora PC.
     *
     * Respects **Navidrome > Apple Music (paired Sonora) > YouTube Music**:
     * - Explicit preferred PC selection is strict (never routes to a different PC).
     * - Blocking download-file `stat` checks and Navidrome library matching run off
     *   the main thread on [Dispatchers.IO].
     * - Before committing `selectPeer`, live state on the main thread (same current
     *   media item, active play intent, settings, output, strict peer, overrides) is
     *   re-verified atomically so fast skips, pauses, or setting changes never hand
     *   off the wrong song or device.
     */
    fun maybeAutoRouteToSonora(item: androidx.media3.common.MediaItem?, playing: Boolean) {
        if (item == null || !playing) {
            cancelPendingAutoRoute()
            return
        }
        if (!AppleMusicConfig.pairedSonoraEnabled.value || !AppleMusicConfig.autoRouteToSonora.value) {
            cancelPendingAutoRoute()
            return
        }
        if (incoming != null || localOverrideActive || _independentMode.value) {
            cancelPendingAutoRoute()
            return
        }
        if (speaker?.active == true ||
            CastController.state.value.casting ||
            WearBridge.watchOutput.value.active ||
            com.music.bitchord.data.listentogether.ListenTogether.state.value.inParty
        ) {
            cancelPendingAutoRoute()
            return
        }
        val mediaId = item.mediaId.takeIf { it.isNotBlank() } ?: run {
            cancelPendingAutoRoute()
            return
        }
        val targetPeerId = AppleMusicConfig.resolveTargetPeerId(
            connectedPeerIds = _peers.value.map { it.id },
        ) ?: run {
            cancelPendingAutoRoute()
            return
        }
        val song = item.toSong()
        val isLocalUri = mediaId.startsWith("content://") ||
            mediaId.startsWith("file://") ||
            song.localUri != null
        val isNavidromeKey = NavidromeIndex.isNavidromeKey(mediaId)
        val initialNavidromeEnabled = NavidromeConfig.isConfigured() && NavidromeConfig.enabled.value
        val initialProbe = NavidromeProbe.status.value.state
        // Fast synchronous pre-filter without disk I/O or index scanning.
        val fastEligible = AppleMusicConfig.shouldAutoRouteToSonora(
            mediaId = mediaId,
            pairedSonoraEnabled = true,
            autoRouteToSonora = true,
            hasTargetPeer = true,
            isPlaying = true,
            isLocalOrDownloaded = isLocalUri,
            isVideo = song.isVideo,
            isPodcast = song.isPodcast,
            hasActiveRemoteOutput = false,
            inListenTogetherParty = false,
            localOverrideActive = false,
            rejectedByPeer = mediaId in rejectedAutoRouteMediaIds,
            isNavidromeKey = isNavidromeKey,
            navidromeConfiguredAndEnabled = initialNavidromeEnabled,
            navidromePreferOwnedOnYouTube = NavidromeConfig.preferOwnedOnYouTube.value,
            navidromeProbeState = initialProbe,
            navidromeLibraryMatch = false,
        )
        if (!fastEligible) {
            cancelPendingAutoRoute()
            return
        }
        val requestKey = mediaId to targetPeerId
        if (autoRouteJob?.isActive == true && pendingAutoRouteKey == requestKey) return
        cancelPendingAutoRoute()
        pendingAutoRouteKey = requestKey
        val title = song.title
        val artist = song.artist
        val durationSec = TrackMatcher.secondsOf(song.durationText)
        val isVideo = song.isVideo
        val isPodcast = song.isPodcast
        val isrc = ApplePlaybackBridge.isrcFor(mediaId)
        val job = scope.launch(Dispatchers.IO) {
            val self = coroutineContext[Job]
            val isDownloaded = Downloads.verifiedSavedUri(mediaId) != null
            val navidromeLibraryMatch = if (!isDownloaded &&
                !isNavidromeKey &&
                NavidromeConfig.isConfigured() &&
                NavidromeConfig.enabled.value &&
                NavidromeConfig.preferOwnedOnYouTube.value &&
                NavidromeProbe.status.value.state != ProbeState.OFFLINE
            ) {
                NavidromeIndex.match(
                    title = title,
                    artist = artist,
                    durationSec = durationSec,
                    isrc = isrc,
                ) != null
            } else {
                false
            }
            withContext(Dispatchers.Main) {
                if (autoRouteJob !== self) return@withContext
                autoRouteJob = null
                pendingAutoRouteKey = null
                val player = localPlayerProvider?.invoke() ?: return@withContext
                val currentItem = player.currentMediaItem
                val stillPlaying = player.playWhenReady && player.playbackState != Player.STATE_ENDED
                val currentTargetPeerId = AppleMusicConfig.resolveTargetPeerId(
                    connectedPeerIds = _peers.value.map { it.id },
                )
                val commit = AppleMusicConfig.shouldCommitAutoRoute(
                    AppleMusicConfig.AutoRouteCommitCheck(
                        expectedMediaId = mediaId,
                        currentMediaId = currentItem?.mediaId,
                        expectedTargetPeerId = targetPeerId,
                        currentTargetPeerId = currentTargetPeerId,
                        isPlaying = stillPlaying,
                        pairedSonoraEnabled = AppleMusicConfig.pairedSonoraEnabled.value,
                        autoRouteToSonora = AppleMusicConfig.autoRouteToSonora.value,
                        hasActiveRemoteOutput = speaker?.active == true ||
                            CastController.state.value.casting ||
                            WearBridge.watchOutput.value.active,
                        inListenTogetherParty = com.music.bitchord.data.listentogether.ListenTogether.state.value.inParty,
                        incomingLoadActive = incoming != null,
                        localOverrideActive = localOverrideActive || _independentMode.value,
                        rejectedByPeer = mediaId in rejectedAutoRouteMediaIds,
                        isLocalOrDownloaded = isLocalUri || isDownloaded,
                        isVideo = isVideo,
                        isPodcast = isPodcast,
                        isNavidromeKey = isNavidromeKey,
                        navidromeConfiguredAndEnabled = NavidromeConfig.isConfigured() && NavidromeConfig.enabled.value,
                        navidromePreferOwnedOnYouTube = NavidromeConfig.preferOwnedOnYouTube.value,
                        navidromeProbeState = NavidromeProbe.status.value.state,
                        navidromeLibraryMatch = navidromeLibraryMatch,
                    ),
                )
                if (commit) {
                    selectPeer(targetPeerId)
                }
            }
        }
        autoRouteJob = job
    }

    /** Take the music back from the desktop onto this phone. */
    fun leavePeer(resumeHere: Boolean = true) {
        val activeSpeaker = speaker?.takeIf { it.active } ?: return
        cancelPendingAutoRoute()
        cancelPendingFollow()
        disconnectedSpeaker = null
        val previousPeer = activeSpeaker.peerId
        // Ask Sonora to enrich Apple items with an alternate id and fresh
        // scrobble progress before moving audio. Older PCs use local take-back.
        if (resumeHere && previousPeer != null) {
            val pc = _peers.value.firstOrNull { it.id == previousPeer }?.state
            val id = pc?.track?.id
            val session = sessions[previousPeer]
            if (pc?.active == true && pc.canRequestTransfer && id != null &&
                (isAppleTrackId(id) || !isPortable(id)) && session != null
            ) {
                session.send(Control("transferHere", id = id))
                return
            }
        }
        if (resumeHere) {
            _independentMode.value = false
            localOverrideActive = true
            suppressedAutoFollowPeer = previousPeer
        }
        activeSpeaker.stop(resumeHere = resumeHere, notifyPeer = true)
        if (resumeHere) publishNow()
    }

    fun setPeerVolume(fraction: Float) {
        speaker?.takeIf { it.active }?.setVolume(fraction)
    }

    // ---- Addons --------------------------------------------------------------------

    /** Ask a desktop for its addons; the answer lands on its [Peer.addons]. */
    /**
     * A computer's request for lyrics, answered from this phone's own lookup
     * of the track where there is one (finished, or joined mid-flight) and
     * from a lookup made now, with this phone's sources, where there isn't —
     * either way, one device asks the lyrics servers, not two. Its own later
     * lookup of the same song is then the only repeat, and that is local.
     */
    private suspend fun answerLyrics(from: String, request: LyricsRequest) {
        if (!isPortable(request.id)) return
        val result = runCatching {
            LyricsRepository.recent(request.id)?.let { pending -> runCatching { pending.await() }.getOrNull() }
                ?: LyricsRepository.lyrics(
                    videoId = request.id,
                    title = request.title,
                    artist = request.artist,
                    durationMs = request.durationMs,
                    album = request.album,
                    sources = AppSettings.lyricsSources.value,
                    order = AppSettings.lyricsSourceOrder.value,
                    prioritizeSyllableSync = AppSettings.prioritizeSyllableSync.value,
                )
        }.getOrNull()
        val answer = if (result == null || result.lines.isEmpty()) {
            LyricsAnswer(request.id, found = false)
        } else {
            LyricsAnswer(
                id = request.id,
                found = true,
                source = DESKTOP_SOURCE_IDS[result.source],
                label = result.source.label,
                lines = result.lines.map { it.toWire() },
            )
        }
        sessions[from]?.send(answer)
    }

    /** This phone's lyrics sources by the desktop's ids; the two it lacks go by label alone. */
    private val DESKTOP_SOURCE_IDS = mapOf(
        LyricsSource.LRC_RED to "lrc-red",
        LyricsSource.BINI_LYRICS to "bini",
        LyricsSource.BETTER_LYRICS to "better-lyrics",
        LyricsSource.BETTER_LYRICS_PORTATO to "better-lyrics-portato",
        LyricsSource.LYRICS_PLUS to "lyrics-plus",
        LyricsSource.UNISON to "unison",
        LyricsSource.YOUTUBE_TRANSCRIPT to "youtube-captions",
        LyricsSource.YOUTUBE_MUSIC to "youtube-music",
        LyricsSource.KUGOU to "kugou",
        LyricsSource.LRCLIB to "lrclib",
        LyricsSource.GENIUS to "genius",
    )

    private fun LyricLine.toWire(): WireLyricLine = WireLyricLine(
        timeMs = timeMs,
        text = text,
        words = words.map { word ->
            WireLyricWord(
                word.startMs,
                word.endMs,
                word.text,
                word.syllables.map { WireSyllable(it.startMs, it.endMs, it.startChar, it.endChar) },
            )
        },
        sungUntilMs = sungUntilMs,
        background = background?.toWire(),
        alignment = if (alignment == LyricAlignment.End) "end" else "start",
    )

    /**
     * Tells every connected PC that [videoId] was rated here, so its star
     * follows without waiting for a refetch. Called by the places that rate
     * (the player and the notification), never by seeding, so a library load
     * doesn't flood the link; a rollback after YouTube refuses calls it again.
     */
    fun announceLike(videoId: String, status: LikeStatus) {
        if (!isYoutubeTrackId(videoId)) return
        val message = Favorite(videoId, status == LikeStatus.LIKE)
        sessions.values.forEach { it.send(message) }
    }

    fun requestAddons(peerId: String) {
        sessions[peerId]?.send(AddonsRequest)
    }

    /** The phone's own, for a desktop that asks: addons by URL, and modules (which only the phone runs). */
    private fun localAddons(): List<ConnectAddon> =
        com.music.bitchord.data.sources.SourceRegistry.configs.value
            .filter { it.baseUrl.isNotBlank() }
            .mapNotNull { config ->
                val kind = when (config.kind) {
                    com.music.bitchord.data.sources.SourceKind.ADDON -> "addon"
                    com.music.bitchord.data.sources.SourceKind.CUSTOM_MODULE,
                    com.music.bitchord.data.sources.SourceKind.MODULE -> "module"
                    else -> return@mapNotNull null
                }
                val name = config.label.ifBlank { runCatching { java.net.URI(config.baseUrl).host }.getOrNull().orEmpty() }
                ConnectAddon(url = config.baseUrl, name = name.ifBlank { config.kind.label }, kind = kind)
            }

    /** Whether this phone already has the addon at [url]. */
    fun hasAddon(url: String): Boolean = com.music.bitchord.data.sources.SourceRegistry.duplicateOf(url) != null

    /** Adds a desktop's addon here; the auth service gives this phone a token of its own. */
    fun installAddon(addon: ConnectAddon) {
        scope.launch {
            val registry = com.music.bitchord.data.sources.SourceRegistry
            if (registry.duplicateOf(addon.url) != null) return@launch toast(app.getString(R.string.connect_addon_already, addon.name))
            registry.identify(addon.url)
                .onSuccess { config ->
                    withContext(Dispatchers.Main) { registry.add(config) }
                    toast(app.getString(R.string.connect_addon_added, addon.name))
                }
                .onFailure { toast(app.getString(R.string.connect_addon_failed, addon.name)) }
        }
    }

    // ---- Server ---------------------------------------------------------------------

    private fun start() {
        synchronized(lifecycleLock) {
            if (server != null || startJob?.isActive == true) {
                _enabled.value = true
                return
            }
            _enabled.value = true
            val job = scope.launch {
                val self = coroutineContext[Job]
                var started: EmbeddedServer<*, *>? = null
                try {
                    // The default port only if nothing holds it — another BitChord on
                    // this phone, say the installed build beside a dev one. CIO binds
                    // in a coroutine of its own after start() returns, so a taken port
                    // never reaches the runCatching below: it crashed the app instead
                    // of falling back to a port of the system's choosing.
                    val candidates = listOf(ConnectProtocol.DEFAULT_PORT).filter(::portFree) + 0
                    started = candidates.firstNotNullOfOrNull { candidate ->
                        if (!_enabled.value) return@firstNotNullOfOrNull null
                        runCatching {
                            embeddedServer(CIO, port = candidate, host = "0.0.0.0") {
                                install(WebSockets) {
                                    pingPeriod = 10.seconds
                                    timeout = 25.seconds
                                    maxFrameSize = 2L * 1024 * 1024
                                }
                                routing {
                                    webSocket(ConnectProtocol.PATH) {
                                        // A desktop scanning the network says hello and hangs up;
                                        // a dropped link mid-handshake is not worth a stack trace.
                                        runCatching { handle(this) }
                                            .onFailure {
                                                if (it is CancellationException) throw it
                                                else Log.d(TAG, "session ended: ${it.message}")
                                            }
                                    }
                                }
                            }.also { it.start(wait = false) }
                        }.onFailure { Log.w(TAG, "port $candidate: ${it.message}") }.getOrNull()
                    }
                    if (started == null) {
                        synchronized(lifecycleLock) {
                            if (startJob === self) _enabled.value = false
                        }
                        return@launch
                    }
                    val boundPort = started.engine.resolvedConnectors().firstOrNull()?.port
                        ?: ConnectProtocol.DEFAULT_PORT
                    val committed = synchronized(lifecycleLock) {
                        if (!_enabled.value || startJob !== self) {
                            false
                        } else {
                            server = started
                            port = boundPort
                            _localEndpointState.value = findSiteLocalIpv4()?.let { it to boundPort }
                            true
                        }
                    }
                    if (!committed) {
                        runCatching { started.stop(500, 1500) }
                        return@launch
                    }
                    Log.i(TAG, "listening on $boundPort")
                    withContext(Dispatchers.Main) {
                        if (_enabled.value && server === started) registerNsd()
                    }
                } catch (ce: CancellationException) {
                    runCatching { started?.stop(500, 1500) }
                    throw ce
                } finally {
                    synchronized(lifecycleLock) {
                        if (startJob === self) startJob = null
                    }
                }
            }
            startJob = job
        }
    }

    /** Whether [port] can be listened on right now. */
    private fun portFree(port: Int): Boolean = runCatching {
        java.net.ServerSocket().use { it.bind(java.net.InetSocketAddress(port)) }
    }.isSuccess

    private fun stop() {
        val pendingStart: Job?
        val s: EmbeddedServer<*, *>?
        synchronized(lifecycleLock) {
            _enabled.value = false
            pendingStart = startJob
            startJob = null
            s = server
            server = null
            port = 0
            _localEndpointState.value = null
        }
        pendingStart?.cancel()
        unregisterNsd()
        sessions.values.forEach { it.close("off") }
        scope.launch { s?.stop(500, 1500) }
        main.post {
            cancelPendingAutoRoute()
            cancelPendingFollow()
            disconnectedSpeaker = null
            suppressedAutoFollowPeer = null
            _independentMode.value = false
            leavePeer(resumeHere = false)
        }
    }

    private fun registerNsd() {
        if (nsdListener != null || port == 0) return
        val nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = _name.value.ifBlank { "Aria" }
            serviceType = ConnectProtocol.SERVICE_TYPE
            setPort(this@LanConnect.port)
            setAttribute("id", store?.deviceId)
            setAttribute("v", ConnectProtocol.VERSION.toString())
            setAttribute("platform", "android")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "advertised as ${info.serviceName}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                Log.w(TAG, "mDNS registration failed: $error")
                if (nsdListener === this) nsdListener = null
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        nsdListener = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { nsdListener = null; Log.w(TAG, "mDNS: ${it.message}") }
    }

    private fun unregisterNsd() {
        val listener = nsdListener ?: return
        nsdListener = null
        val nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        runCatching { nsd.unregisterService(listener) }
    }

    // ---- One connection ---------------------------------------------------------------

    private suspend fun handle(ws: DefaultWebSocketServerSession) {
        val s = store ?: return ws.close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "off"))
        val hello = (ws.incoming.receive() as? Frame.Text)?.let { decode(it.readText()) } as? Hello
            ?: return ws.close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "hello"))
        if (hello.v != ConnectProtocol.VERSION) {
            ws.sendText(ConnectError("version", "BitChord ${BuildConfig.VERSION_NAME} speaks Connect v${ConnectProtocol.VERSION}"))
            return ws.close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "version"))
        }
        val clientNonce = Base64.decode(hello.nonce, Base64.NO_WRAP)
        val serverNonce = ConnectCrypto.nonce()
        val known = s.keyOf(hello.id)
        ws.sendText(
            Hello(
                id = s.deviceId,
                name = _name.value,
                platform = "android",
                form = form(),
                app = BuildConfig.VERSION_NAME,
                nonce = Base64.encodeToString(serverNonce, Base64.NO_WRAP),
                known = known != null,
            ),
        )

        // A paired dialler opens with its sealed Ready, which proves it holds
        // the key; a new one opens with a PairOffer, and says Ready (sealed)
        // only after this phone's listener accepted and this side said it first.
        when (val next = ws.incoming.receive()) {
            is Frame.Binary -> {
                val key = known ?: run {
                    ws.sendText(ConnectError("unpaired"))
                    return ws.close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "unpaired"))
                }
                val channel = channelFor(key, clientNonce, serverNonce)
                val ready = channel.open(next.readBytes())?.let { decode(it.decodeToString()) } as? Ready
                if (ready == null) {
                    // The dialler's key isn't ours any more (it forgot us, or we it).
                    ws.sendText(ConnectError("unpaired"))
                    return ws.close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "unpaired"))
                }
                val session = Session(hello, ws, channel)
                session.send(Ready(_name.value))
                session.run(ready = true)
            }
            is Frame.Text -> {
                val offer = decode(next.readText()) as? PairOffer
                    ?: return ws.close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "pair"))
                val key = pair(ws, s, hello, clientNonce, serverNonce, offer) ?: return
                val session = Session(hello, ws, channelFor(key, clientNonce, serverNonce))
                session.send(Ready(_name.value))
                session.run(ready = false)
            }
            else -> Unit
        }
    }

    private fun channelFor(key: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray): ConnectCrypto.Channel {
        val (c2s, s2c) = ConnectCrypto.sessionKeys(key, clientNonce, serverNonce)
        return ConnectCrypto.Channel(sendKey = s2c, receiveKey = c2s)
    }

    /** Runs the code comparison; the key on acceptance, null (and closed) otherwise. */
    private suspend fun pair(
        ws: DefaultWebSocketServerSession,
        s: ConnectStore,
        hello: Hello,
        clientNonce: ByteArray,
        serverNonce: ByteArray,
        offer: PairOffer,
    ): ByteArray? {
        if (pairingDecision != null) {
            ws.sendText(ConnectError("busy"))
            ws.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "busy"))
            return null
        }
        val decision = CompletableDeferred<Boolean>()
        pairingDecision = decision
        try {
            val own = ConnectCrypto.generateKeyPair()
            val ownPub = ConnectCrypto.encodePublic(own.public as ECPublicKey)
            val clientPub = Base64.decode(offer.pub, Base64.NO_WRAP)
            val peer = runCatching { ConnectCrypto.decodePublic(clientPub, own.public as ECPublicKey) }.getOrNull()
                ?: run { ws.close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "key")); return null }
            ws.sendText(PairOffer(Base64.encodeToString(ownPub, Base64.NO_WRAP)))
            val shared = ConnectCrypto.agree(own, peer)
            val transcript = ConnectCrypto.transcript(hello.id, s.deviceId, clientNonce, serverNonce, clientPub, ownPub)
            _pairing.value = PairingRequest(hello.name, hello.platform, hello.form, ConnectCrypto.pairingCode(shared, transcript))
            val accepted = withTimeoutOrNull(90_000) { decision.await() } == true
            if (!accepted) {
                ws.sendText(ConnectError("declined"))
                ws.close(CloseReason(CloseReason.Codes.NORMAL, "declined"))
                return null
            }
            val key = ConnectCrypto.pairingKey(shared, transcript)
            s.remember(
                PairedDevice(
                    id = hello.id,
                    name = hello.name,
                    platform = hello.platform,
                    form = hello.form,
                    key = Base64.encodeToString(key, Base64.NO_WRAP),
                    pairedAt = System.currentTimeMillis(),
                ),
            )
            _paired.value = s.paired()
            return key
        } finally {
            _pairing.value = null
            pairingDecision = null
        }
    }

    private class Session(
        val hello: Hello,
        val ws: DefaultWebSocketServerSession,
        private val channel: ConnectCrypto.Channel,
    ) {
        val id: String get() = hello.id
        private val outbox = Channel<ConnectMessage>(Channel.UNLIMITED)
        private var writer: Job? = null

        fun send(message: ConnectMessage) {
            outbox.trySend(message)
        }

        fun close(reason: String) {
            scope.launch { runCatching { ws.close(CloseReason(CloseReason.Codes.NORMAL, reason)) } }
        }

        /** [ready]: the dialler has proven its key already; otherwise its first sealed frame must be [Ready]. */
        suspend fun run(ready: Boolean) {
            writer = scope.launch {
                for (message in outbox) {
                    val plain = ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), message).toByteArray()
                    runCatching { ws.send(Frame.Binary(true, channel.seal(plain))) }.onFailure { return@launch }
                }
            }
            var registered = false
            if (ready) {
                registered = true
                sessions.put(id, this)?.takeIf { it !== this }?.close("replaced")
                onMain { addPeer(hello) }
            }
            try {
                for (frame in ws.incoming) {
                    if (frame !is Frame.Binary) continue
                    val plain = channel.open(frame.readBytes()) ?: run {
                        // A key that doesn't open this is a key the dialler no
                        // longer has: the pairing is gone on its side.
                        if (!registered) ws.sendText(ConnectError("unpaired"))
                        return
                    }
                    val message = decode(plain.decodeToString()) ?: continue
                    if (!registered) {
                        if (message !is Ready) continue
                        registered = true
                        sessions.put(id, this)?.takeIf { it !== this }?.close("replaced")
                        onMain { addPeer(hello) }
                        continue
                    }
                    onMain { if (sessions[id] === this) dispatch(id, message) }
                }
            } finally {
                writer?.cancel()
                outbox.close()
                if (registered && sessions.remove(id, this)) onMain { if (sessions[id] == null) removePeer(id) }
            }
        }
    }

    // ---- Messages --------------------------------------------------------------------

    private fun addPeer(hello: Hello) {
        rejectedAutoRouteMediaIds.clear()
        val name = store?.find(hello.id)?.name ?: hello.name
        _peers.update { list -> list.filterNot { it.id == hello.id } + Peer(hello.id, name, hello.platform, hello.form) }
        sessions[hello.id]?.send(AddonsRequest)
        // The desktop reports its state only when it changes (or every 15 s),
        // and its queue only when that changes: asked now, so a phone that
        // just connected can follow what plays there straight away.
        sessions[hello.id]?.send(Control("sync"))
        startPublishing()
        // A second connection must see the queue even if it hasn't changed.
        withController { publishNow() }
    }

    private fun removePeer(id: String) {
        _peers.update { list -> list.filterNot { it.id == id } }
        if (suppressedAutoFollowPeer == id) suppressedAutoFollowPeer = null
        if (pendingFollowPeer == id) cancelPendingFollow()
        if (incoming?.from == id) cancelLoad()
        if (speaker?.peerId == id && speaker?.active == true) {
            disconnectedSpeaker = id
            speaker?.onPeerGone()
        }
        if (_peers.value.isEmpty()) stopPublishing()
    }

    private fun updatePeer(id: String, change: (Peer) -> Peer) {
        _peers.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    private fun dispatch(from: String, message: ConnectMessage) {
        when (message) {
            is State -> {
                message.track?.let(::recordWireTrackMetadata)
                val now = android.os.SystemClock.elapsedRealtime()
                val beforePeer = _peers.value.firstOrNull { it.id == from }
                val before = beforePeer?.state
                if (suppressedAutoFollowPeer == from && (!message.active || !message.playing)) {
                    suppressedAutoFollowPeer = null
                }
                updatePeer(from) { it.copy(state = message, stateAt = now) }
                speaker?.takeIf { it.peerId == from }?.onState(message, now)
                // Reconnect with active local playback or independent mode never stomps the phone.
                if (disconnectedSpeaker == from && (isLocalPlaybackActive() || _independentMode.value)) {
                    disconnectedSpeaker = null
                }
                val shouldFollow = ConnectSessionPolicy.shouldAutoFollowOnState(
                    peerId = from,
                    before = before,
                    incoming = message,
                    activeSpeakerPeerId = speaker?.takeIf { it.active }?.peerId,
                    disconnectedSpeakerPeerId = disconnectedSpeaker,
                    independentMode = _independentMode.value,
                    suppressedPeerId = suppressedAutoFollowPeer,
                    localPlaybackActive = isLocalPlaybackActive(),
                    otherRemoteActive = otherRemoteActive(),
                    incomingLoadActive = incoming != null,
                )
                if (shouldFollow) {
                    val existingQueue = beforePeer?.queue
                    val track = message.track
                    val queueAlreadyMatches = existingQueue != null &&
                        track != null &&
                        !existingQueue.edit &&
                        existingQueue.index in existingQueue.tracks.indices &&
                        existingQueue.tracks[existingQueue.index].matches(track)
                    if (queueAlreadyMatches) {
                        cancelPendingFollow()
                        followPeer(from)
                    } else {
                        followPeerSoon(from)
                    }
                }
            }
            is Queue -> {
                message.tracks.forEach(::recordWireTrackMetadata)
                updatePeer(from) { it.copy(queue = message) }
                speaker?.takeIf { it.peerId == from }?.onQueue(message)
                // If State arrived just before Queue on cold start, attach immediately now.
                if (pendingFollowPeer == from && !message.edit && message.index in message.tracks.indices) {
                    val peerState = _peers.value.firstOrNull { it.id == from }?.state
                    val track = peerState?.track
                    if (track != null && message.tracks[message.index].matches(track)) {
                        cancelPendingFollow()
                        followPeer(from)
                    }
                }
            }
            is Load -> receiveLoad(from, message)
            is Control -> {
                // A stale remote command after splitting the queues cannot affect
                // independent playback. An explicit Load starts a new handoff.
                if (_independentMode.value && message.action != "sync") return
                // A seek immediately after choosing a song belongs to the new queue.
                val pending = incoming
                if (pending == null) receiveControl(message)
                else if (pending.from == from) pending.defer(message)
            }
            is Release -> {
                if (_independentMode.value) return
                if (incoming?.from == from) cancelLoad()
                if (message.stop && speaker?.active != true) withController { it.pause() }
            }
            is DeviceInfo -> {
                store?.rename(from, message.name)
                _paired.value = store?.paired().orEmpty()
                updatePeer(from) { it.copy(name = message.name) }
            }
            AddonsRequest -> sessions[from]?.send(Addons(localAddons()))
            is Addons -> updatePeer(from) { it.copy(addons = message.addons) }
            is ConnectError -> speaker?.takeIf { it.peerId == from }?.onError(message)
            is Ping -> sessions[from]?.send(Pong(message.at))
            is LyricsRequest -> scope.launch { answerLyrics(from, message) }
            // The other device already told YouTube; this only repaints.
            is Favorite -> if (isYoutubeTrackId(message.id)) {
                LikeState.set(message.id, if (message.liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT)
            }
            else -> Unit
        }
    }

    private var loadJob: Job? = null
    private var incoming: IncomingQueue? = null

    private fun cancelLoad() {
        incoming = null
        loadJob?.cancel()
        loadJob = null
        scrobbleHandoffReceiver?.invoke(emptySet(), null)
    }

    /** A desktop handing its music to this phone. */
    private fun receiveLoad(from: String, load: Load) {
        if (load.index !in load.tracks.indices || !isPortable(load.tracks[load.index].id)) {
            sessions[from]?.send(ConnectError("unplayable"))
            return
        }
        cancelPendingAutoRoute()
        cancelPendingFollow()
        cancelLoad()
        disconnectedSpeaker = null
        suppressedAutoFollowPeer = null
        _independentMode.value = false
        localOverrideActive = true
        val pending = IncomingQueue(from)
        incoming = pending
        if (speaker?.active == true) {
            // When the same desktop is handing playback over to us, detach silently so
            // we don't send Pause/Release back and clear its newly selected remote_peer.
            speaker?.stop(resumeHere = false, notifyPeer = speaker?.peerId != from)
        }
        if (CastController.state.value.casting) CastController.disconnect(resumeHere = false)
        if (WearBridge.watchOutput.value.active) WearBridge.leaveWatchOutput()
        val songs = load.tracks.map { it.toSong() }
        val targetTrack = load.tracks[load.index]
        val name = _peers.value.firstOrNull { it.id == from }?.name
        loadJob = scope.launch(Dispatchers.Main) {
            try {
                val ready = CompletableDeferred<MediaController>()
                withController { ready.complete(it) }
                val c = withTimeoutOrNull(10_000L) { ready.await() }
                if (c == null) {
                    scrobbleHandoffReceiver?.invoke(emptySet(), null)
                    sessions[from]?.send(ConnectError("unplayable"))
                    return@launch
                }
                val matchIds = buildSet {
                    addAll(connectTrackMatchIds(targetTrack))
                    if (NavidromeIndex.isNavidromeKey(targetTrack.id)) {
                        NavidromePlaybackBridge.fallbackYoutubeId(targetTrack.id)?.let(::add)
                    } else if (isAppleTrackId(targetTrack.id)) {
                        ApplePlaybackBridge.fallbackYoutubeId(targetTrack.id)?.let(::add)
                    } else {
                        NavidromePlaybackBridge.matchedSongId(targetTrack.id)?.let(NavidromeIndex::trackKey)?.let(::add)
                    }
                }
                scrobbleHandoffReceiver?.invoke(matchIds, load.scrobble)
                c.startQueue(songs, load.index, load.playing, load.shuffle) {
                    pending.initialPosition(load.positionMs)
                }
                c.repeatMode = Repeat.toPlayer(load.repeat)
                windowStart = 0
                pending.applyControls(::receiveControl)
                if (name != null) toast(app.getString(R.string.connect_now_playing_here, name))
            } finally {
                if (incoming === pending) {
                    incoming = null
                    publishNow()
                }
            }
        }
    }

    /** A desktop acting as this phone's remote. */
    private fun receiveControl(control: Control) {
        if (control.action == "volume") {
            control.volume?.let(::setLocalVolume)
            publishNow()
            return
        }
        if (control.action == "autoplay") {
            // Through the service, as the phone's own toggle goes: it adds or
            // drops the suggested tracks along with the setting.
            val on = control.autoplay ?: return
            if (AppSettings.autoplay.value != on) withController { it.toggleAutoplay() }
            return
        }
        withController { c ->
            when (control.action) {
                "sync" -> {
                    publishNow()
                    return@withController
                }
                "enqueue" -> {
                    val items = control.tracks.take(ConnectProtocol.QUEUE_AHEAD)
                        .filter { isPortable(it.id) }.map { it.toSong().toMediaItem() }
                    if (items.isNotEmpty()) c.addMediaItems(items)
                }
                "play" -> {
                    if (c.playbackState == Player.STATE_IDLE) c.prepare()
                    if (c.playbackState == Player.STATE_ENDED) c.seekTo(0L)
                    c.play()
                }
                "pause" -> c.pause()
                "stop" -> c.pause()
                "seek" -> control.positionMs?.let { ms ->
                    // Media3 can withhold SEEK_IN_CURRENT_MEDIA_ITEM while it
                    // discovers the duration. An indexed seek also works then.
                    val at = c.currentMediaItemIndex
                    if (at in 0 until c.mediaItemCount) c.seekTo(at, ms.coerceAtLeast(0L))
                }
                "next" -> c.seekToNextMediaItem()
                "previous" -> c.seekToPrevious()
                "repeat" -> c.repeatMode = Repeat.toPlayer(control.repeat)
                "shuffle" -> control.shuffle?.let { on ->
                    if (QueueShuffle.enabled.value != on) c.toggleShuffle()
                }
                "jump" -> {
                    fun matches(mediaId: String): Boolean =
                        mediaId == control.id ||
                            NavidromePlaybackBridge.matchedSongId(mediaId)?.let(NavidromeIndex::trackKey) == control.id ||
                            (isAppleTrackId(mediaId) && ApplePlaybackBridge.fallbackYoutubeId(mediaId) == control.id) ||
                            (control.id?.let(::isAppleTrackId) == true &&
                                ApplePlaybackBridge.fallbackYoutubeId(control.id) == mediaId)
                    val wanted = control.index?.let { windowStart + it }
                    val at = when {
                        wanted != null && wanted in 0 until c.mediaItemCount &&
                            matches(c.getMediaItemAt(wanted).mediaId) -> wanted
                        else -> (0 until c.mediaItemCount).firstOrNull { matches(c.getMediaItemAt(it).mediaId) }
                    }
                    if (at != null) {
                        c.seekTo(at, 0L)
                        c.play()
                    }
                }
            }
            main.postDelayed(::publishNow, 150)
        }
    }

    // ---- Publishing this phone's playback -------------------------------------------------

    private var controller: MediaController? = null
    private var connecting = false
    private val waiting = mutableListOf<(MediaController) -> Unit>()
    private var publisher: Job? = null
    private var lastSent: State? = null
    private var lastSentAt = 0L
    private var lastQueueIds: List<String>? = null
    /** Where the last [Queue] sent starts in the player's queue. */
    private var windowStart = 0

    /** The session's own controller, connecting (and so starting the service) if it has to. Main thread. */
    private fun withController(block: (MediaController) -> Unit) {
        controller?.takeIf { it.isConnected }?.let { return block(it) }
        waiting += block
        if (connecting) return
        connecting = true
        scope.launch(Dispatchers.Main) {
            val c = runCatching {
                MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
                    .setApplicationLooper(Looper.getMainLooper())
                    .buildAsync()
                    .await()
            }.getOrNull()
            connecting = false
            controller = c
            c?.addListener(playerEvents)
            val pending = waiting.toList()
            waiting.clear()
            if (c != null) pending.forEach { it(c) }
        }
    }

    /**
     * Anything that moves the playhead other than time passing — a seek, a
     * track change, an automix or crossfade handing over to the next track
     * part-way in, a mix position jump — is sent the moment it happens, so the
     * other device's bar jumps with this one's instead of a tick later.
     */
    private val playerEvents = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) = publishSoon()

        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) = publishSoon()
        override fun onIsPlayingChanged(isPlaying: Boolean) = publishSoon()
        override fun onPlaybackStateChanged(playbackState: Int) = publishSoon()
    }

    private var publishQueued = false

    /** Coalesces a burst of player events (a transition fires several) into one frame. */
    private fun publishSoon() {
        if (publishQueued || sessions.isEmpty()) return
        publishQueued = true
        main.postDelayed({
            publishQueued = false
            publish(force = true)
        }, 40)
    }

    private fun startPublishing() {
        if (publisher?.isActive == true) return
        lastSent = null
        lastQueueIds = null
        withController { }
        publisher = scope.launch(Dispatchers.Main) {
            var tick = 0
            while (isActive) {
                // The playhead is checked four times a second; the queue,
                // which only changes on an event, once a second.
                publish(force = false, queue = tick++ % 4 == 0)
                delay(PUBLISH_TICK_MS)
            }
        }
        autoplayWatch?.cancel()
        autoplayWatch = scope.launch(Dispatchers.Main) {
            // Changed here (the player, the notification, a setting): the
            // computer follows. The first value is where things stand, not a change.
            var first = true
            AppSettings.autoplay.collect { on ->
                if (first) {
                    first = false
                } else {
                    sessions.values.forEach { it.send(Control("autoplay", autoplay = on)) }
                }
            }
        }
    }

    private var autoplayWatch: Job? = null

    private fun stopPublishing() {
        publisher?.cancel()
        publisher = null
        autoplayWatch?.cancel()
        autoplayWatch = null
        if (speaker?.active != true) {
            controller?.removeListener(playerEvents)
            controller?.release()
            controller = null
        }
    }

    private fun publishNow() = publish(force = true)

    private fun publish(force: Boolean, queue: Boolean = true) {
        // Until the swap completes, the controller still describes the old song.
        if (incoming != null) return
        val c = controller?.takeIf { it.isConnected } ?: return
        if (sessions.isEmpty()) return
        val remote = speaker?.active == true || CastController.state.value.casting || WearBridge.watchOutput.value.active
        val independent = !remote && _independentMode.value
        val item = c.currentMediaItem
        val now = android.os.SystemClock.elapsedRealtime()
        val state = State(
            active = !remote && item != null && c.playerError == null,
            // A play request on an idle/failed decoder is not a handoff acknowledgement.
            playing = !remote && (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)),
            buffering = !remote && c.playbackState == Player.STATE_BUFFERING,
            ended = !remote && c.playbackState == Player.STATE_ENDED,
            track = if (remote) null else item?.toSong()?.toConnect(),
            // A mirrored desktop clock is not local playback. Sending it back
            // as a paused playhead looks like a new seek every poll.
            positionMs = if (remote) 0L else c.currentPosition.coerceAtLeast(0L),
            durationMs = if (remote) 0L else c.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L) ?: 0L,
            volume = localVolume(),
            repeat = Repeat.fromPlayer(c.repeatMode),
            shuffle = QueueShuffle.enabled.value,
            rate = c.playbackParameters.speed,
            scrobble = if (!remote && item != null) scrobbleHandoffProvider?.invoke(item.mediaId) else null,
            independent = independent,
        )
        val previous = lastSent
        val expected = previous?.let {
            if (it.playing && !it.buffering) it.positionMs + ((now - lastSentAt) * it.rate).toLong() else it.positionMs
        }
        val changed = previous == null ||
            previous.copy(
                positionMs = 0,
                durationMs = 0,
                scrobble = previous.scrobble?.copy(listenedMs = 0L),
            ) != state.copy(
                positionMs = 0,
                durationMs = 0,
                scrobble = state.scrobble?.copy(listenedMs = 0L),
            ) ||
            kotlin.math.abs((expected ?: 0) - state.positionMs) > DRIFT_MS ||
            previous.durationMs != state.durationMs ||
            now - lastSentAt > 15_000
        if (force || changed) {
            lastSent = state
            lastSentAt = now
            sessions.values.forEach { it.send(state) }
        }

        // The queue, when its window moved or changed.
        if (!queue && !force) return
        val count = c.mediaItemCount
        val current = c.currentMediaItemIndex
        if (count == 0 || current !in 0 until count || remote) {
            if ((force || lastQueueIds != emptyList<String>()) && !remote) {
                lastQueueIds = emptyList()
                sessions.values.forEach { it.send(Queue(emptyList(), 0)) }
            }
            return
        }
        val start = (current - ConnectProtocol.QUEUE_BEHIND).coerceAtLeast(0)
        val end = (current + ConnectProtocol.QUEUE_AHEAD).coerceAtMost(count - 1)
        val items = (start..end).map { c.getMediaItemAt(it) }
        val ids = items.map { it.mediaId } + "@${current - start}"
        if (ids != lastQueueIds || force) {
            lastQueueIds = ids
            windowStart = start
            val queue = Queue(items.map { it.toSong().toConnect() }, current - start)
            sessions.values.forEach { it.send(queue) }
        }
    }

    private fun localVolume(): Float {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 1f
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun setLocalVolume(fraction: Float) {
        val audio = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (fraction.coerceIn(0f, 1f) * max).let(Math::round), 0)
    }

    // ---- Helpers -------------------------------------------------------------------------

    private fun form(): String =
        if (app.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone"

    private fun decode(text: String): ConnectMessage? =
        runCatching { ConnectProtocol.json.decodeFromString(ConnectMessage.serializer(), text) }
            .onFailure { Log.d(TAG, "unreadable frame: ${it.message}") }
            .getOrNull()

    private suspend fun DefaultWebSocketServerSession.sendText(message: ConnectMessage) {
        send(Frame.Text(ConnectProtocol.json.encodeToString(ConnectMessage.serializer(), message)))
    }

    private fun onMain(block: () -> Unit) {
        main.post(block)
    }

    internal fun toast(message: String) {
        main.post { Toast.makeText(app, message, Toast.LENGTH_SHORT).show() }
    }
}

/** Records optional cross-provider wire metadata (`fallbackYoutubeId`, `isrc`) locally. */
internal fun recordWireTrackMetadata(track: ConnectTrack) {
    if (isAppleTrackId(track.id)) {
        if (!track.fallbackYoutubeId.isNullOrBlank()) {
            ApplePlaybackBridge.recordFallbackYoutubeId(track.id, track.fallbackYoutubeId)
        }
        ApplePlaybackBridge.recordIsrc(track.id, track.isrc)
        track.fallbackYoutubeId?.takeIf(::isYoutubeTrackId)?.let { ytId ->
            ApplePlaybackBridge.recordIsrc(ytId, track.isrc)
        }
        return
    }
    if (NavidromeIndex.isNavidromeKey(track.id)) {
        if (!track.fallbackYoutubeId.isNullOrBlank()) {
            NavidromePlaybackBridge.recordFallbackYoutubeId(track.id, track.fallbackYoutubeId)
        }
        ApplePlaybackBridge.recordIsrc(track.id, track.isrc)
        return
    }
    ApplePlaybackBridge.recordIsrc(track.id, track.isrc)
}

/** What a desktop needs to find and show one of this phone's tracks. */
internal fun Song.toConnect(): ConnectTrack {
    val isNavidrome = NavidromeIndex.isNavidromeKey(videoId)
    val isApple = isAppleTrackId(videoId)
    val resolvedNavidromeId = if (!isNavidrome &&
        !isApple &&
        NavidromeProbe.status.value.state == ProbeState.ONLINE
    ) {
        NavidromePlaybackBridge.matchedSongId(videoId)
    } else {
        null
    }
    val connectId = resolvedNavidromeId?.let(NavidromeIndex::trackKey) ?: videoId
    val safeThumbnail = if (connectId.startsWith("navidrome:")) null else thumbnailUrl
    val navidromeTrack = (resolvedNavidromeId ?: NavidromeIndex.songIdFromKey(connectId))
        ?.let(NavidromeIndex::trackById)
    val resolvedFallbackYoutubeId = when {
        resolvedNavidromeId != null -> videoId.takeIf(::isYoutubeTrackId)
        NavidromeIndex.isNavidromeKey(connectId) -> NavidromePlaybackBridge.fallbackYoutubeId(connectId)
        isAppleTrackId(connectId) -> ApplePlaybackBridge.fallbackYoutubeId(connectId)
        else -> null
    }
    val resolvedIsrc = navidromeTrack?.isrc?.takeIf { it.isNotBlank() }
        ?: ApplePlaybackBridge.isrcFor(connectId)
        ?: ApplePlaybackBridge.isrcFor(videoId)
    return ConnectTrack(
        id = connectId,
        title = title,
        artist = artist,
        artistId = artistId,
        album = albumName,
        albumId = albumId,
        durationMs = durationText?.let(::parseDurationMs),
        thumbnail = safeThumbnail,
        explicit = isExplicit == true,
        video = isVideo,
        fallbackYoutubeId = resolvedFallbackYoutubeId,
        isrc = resolvedIsrc,
    )
}

internal fun ConnectTrack.toSong(): Song {
    recordWireTrackMetadata(this)
    val navidromeSongId = NavidromeIndex.songIdFromKey(id)
    val indexedTrack = navidromeSongId?.let(NavidromeIndex::trackById)
    val resolvedThumb = thumbnail?.takeIf { it.isNotBlank() }
        ?: indexedTrack?.coverArtId?.let { NavidromeIndex.coverArtUrl(it) }
    val resolvedDuration = durationMs?.takeIf { it > 0L }?.let(::formatDuration)
        ?: indexedTrack?.durationSec?.takeIf { it > 0 }?.let { formatDuration(it * 1000L) }
    return Song(
        videoId = id,
        title = title.ifBlank { indexedTrack?.title.orEmpty() },
        artist = artist.ifBlank { indexedTrack?.artist.orEmpty() },
        thumbnailUrl = resolvedThumb,
        durationText = resolvedDuration,
        artistId = artistId ?: indexedTrack?.artistId,
        albumId = albumId ?: indexedTrack?.albumId,
        albumName = album ?: indexedTrack?.album?.ifBlank { null },
        isVideo = video,
        isExplicit = explicit,
    )
}

/** "3:45" or "1:02:03" to milliseconds. */
internal fun parseDurationMs(text: String): Long? {
    val parts = text.trim().split(':').map { it.toLongOrNull() ?: return null }
    if (parts.isEmpty() || parts.size > 3) return null
    return parts.fold(0L) { acc, n -> acc * 60 + n } * 1000
}

internal fun formatDuration(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** A YouTube video id or a `navidrome:<songId>` track that both devices can play. */
internal fun isPortable(id: String): Boolean = isPortableTrackId(id)
