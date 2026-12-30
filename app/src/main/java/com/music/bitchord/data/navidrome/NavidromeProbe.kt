package com.music.bitchord.data.navidrome

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Fast pre-track health and latency probe for Navidrome.
 *
 * Avoids stalling every song during an outage:
 * - While [ProbeState.OFFLINE] (and `force = false`), [checkNow] returns
 *   immediately in 0 ms while a background recovery loop retries with
 *   10s -> 20s -> 30s capped exponential backoff.
 * - While [ProbeState.ONLINE] within the 10s freshness window, [checkNow]
 *   returns the cached snapshot immediately.
 * - Any network transition (Wi-Fi <-> Mobile, VPN, reconnect) or credential
 *   change resets backoff and triggers a fresh background probe immediately.
 */
object NavidromeProbe {

    private const val TAG = "Navidrome"
    private const val ONLINE_FRESH_MS = 10_000L
    private val BACKOFF_DELAYS_MS = longArrayOf(10_000L, 20_000L, 30_000L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probeMutex = Mutex()
    private val recoveryLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var recoveryJob: Job? = null

    @Volatile
    private var lastNetworkId: String? = null

    @Volatile
    private var lastCapsSignature: String? = null

    private val _status = MutableStateFlow(ProbeSnapshot())
    val status: StateFlow<ProbeSnapshot> = _status.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        registerNetworkWatcher(app)
        observeConfigChanges()
    }

    suspend fun checkNow(force: Boolean = false): ProbeSnapshot {
        if (!NavidromeConfig.isConfigured() || !NavidromeConfig.enabled.value) {
            cancelRecovery()
            return ProbeSnapshot(ProbeState.UNKNOWN).also { _status.value = it }
        }
        if (!force) {
            val current = _status.value
            if (current.state == ProbeState.OFFLINE) {
                ensureRecoveryLoop()
                return current
            }
            if (current.state == ProbeState.ONLINE &&
                current.lastCheckedMs > 0L &&
                (System.currentTimeMillis() - current.lastCheckedMs) < ONLINE_FRESH_MS
            ) {
                return current
            }
        }
        return runLiveProbe(force = force)
    }

    /**
     * Always runs a live ping without modifying saved credentials or the
     * standing probe state.
     */
    suspend fun testCredentials(
        url: String,
        username: String,
        password: String,
    ): ProbeSnapshot = NavidromeClient.ping(url, username, password)

    fun formatSummary(snapshot: ProbeSnapshot = status.value): String = when (snapshot.state) {
        ProbeState.UNKNOWN -> "Not checked"
        ProbeState.ONLINE -> snapshot.latencyMs?.let { "Online · $it ms" } ?: "Online"
        ProbeState.OFFLINE -> snapshot.error?.takeIf { it.isNotBlank() }
            ?.let { "Offline · $it" }
            ?: "Offline"
    }

    private suspend fun runLiveProbe(force: Boolean, fromRecovery: Boolean = false): ProbeSnapshot {
        val result = probeMutex.withLock {
            if (!NavidromeConfig.isConfigured() || !NavidromeConfig.enabled.value) {
                val unknown = ProbeSnapshot(ProbeState.UNKNOWN)
                _status.value = unknown
                return@withLock unknown
            }
            if (!force) {
                val current = _status.value
                if (current.state == ProbeState.OFFLINE && !fromRecovery) {
                    return@withLock current
                }
                if (current.state == ProbeState.ONLINE &&
                    current.lastCheckedMs > 0L &&
                    (System.currentTimeMillis() - current.lastCheckedMs) < ONLINE_FRESH_MS
                ) {
                    return@withLock current
                }
            }
            val url = NavidromeConfig.serverUrl.value
            val user = NavidromeConfig.username.value
            val pass = NavidromeConfig.currentPassword()
            val snapshot = NavidromeClient.ping(url, user, pass)
            // Ignore stale result if credentials or enabled state changed mid-flight.
            val stillCurrent = NavidromeConfig.enabled.value &&
                NavidromeConfig.serverUrl.value == url &&
                NavidromeConfig.username.value == user &&
                NavidromeConfig.currentPassword() == pass
            if (stillCurrent) {
                _status.value = snapshot
                TrackLog.d(TAG, "probe: ${formatSummary(snapshot)}")
            }
            snapshot
        }

        if (result.state == ProbeState.ONLINE || result.state == ProbeState.UNKNOWN) {
            if (!fromRecovery) cancelRecovery()
        } else if (!fromRecovery && NavidromeConfig.isConfigured() && NavidromeConfig.enabled.value) {
            ensureRecoveryLoop()
        }
        return result
    }

    private fun ensureRecoveryLoop() {
        synchronized(recoveryLock) {
            if (recoveryJob?.isActive == true) return
            recoveryJob = scope.launch {
                val self = coroutineContext[Job]
                var attempt = 0
                try {
                    while (NavidromeConfig.isConfigured() && NavidromeConfig.enabled.value) {
                        val waitMs = BACKOFF_DELAYS_MS[attempt.coerceAtMost(BACKOFF_DELAYS_MS.lastIndex)]
                        attempt++
                        delay(waitMs)
                        if (!NavidromeConfig.isConfigured() || !NavidromeConfig.enabled.value) {
                            _status.value = ProbeSnapshot(ProbeState.UNKNOWN)
                            break
                        }
                        val snap = runLiveProbe(force = true, fromRecovery = true)
                        if (snap.state == ProbeState.ONLINE) {
                            break
                        }
                    }
                } finally {
                    synchronized(recoveryLock) {
                        if (recoveryJob === self) {
                            recoveryJob = null
                        }
                    }
                }
            }
        }
    }

    private fun cancelRecovery() {
        synchronized(recoveryLock) {
            recoveryJob?.cancel()
            recoveryJob = null
        }
    }

    private fun triggerNetworkChangeProbe() {
        if (!NavidromeConfig.isConfigured() || !NavidromeConfig.enabled.value) return
        cancelRecovery()
        // Invalidate freshness immediately so any playback check during the
        // transition joins the live probe rather than trusting the old network.
        val current = _status.value
        if (current.lastCheckedMs > 0L) {
            _status.value = current.copy(lastCheckedMs = 0L)
        }
        scope.launch {
            runLiveProbe(force = true)
        }
    }

    private fun registerNetworkWatcher(context: Context) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val id = network.toString()
                    if (id != lastNetworkId) {
                        lastNetworkId = id
                        lastCapsSignature = null
                        triggerNetworkChangeProbe()
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    val id = network.toString()
                    val capsSig = capsSignature(capabilities)
                    if (id == lastNetworkId && lastCapsSignature == null) {
                        // First capabilities report for the network onAvailable just probed.
                        lastCapsSignature = capsSig
                        return
                    }
                    if (id == lastNetworkId && capsSig == lastCapsSignature) return
                    val firstSeen = lastNetworkId == null
                    lastNetworkId = id
                    lastCapsSignature = capsSig
                    if (!firstSeen) triggerNetworkChangeProbe()
                }

                override fun onLost(network: Network) {
                    if (network.toString() == lastNetworkId) {
                        lastNetworkId = null
                        lastCapsSignature = null
                    }
                    if (NavidromeConfig.isConfigured() && NavidromeConfig.enabled.value) {
                        val active = runCatching { manager.activeNetwork }.getOrNull()
                        if (active == null) {
                            lastNetworkId = null
                            lastCapsSignature = null
                            cancelRecovery()
                            _status.value = ProbeSnapshot(
                                state = ProbeState.OFFLINE,
                                lastCheckedMs = System.currentTimeMillis(),
                                error = "no network",
                            )
                        } else if (active.toString() != lastNetworkId) {
                            lastNetworkId = active.toString()
                            lastCapsSignature = null
                            triggerNetworkChangeProbe()
                        }
                    }
                }
            }
            manager.registerDefaultNetworkCallback(callback)
        }
    }

    private fun observeConfigChanges() {
        scope.launch {
            combine(
                NavidromeConfig.serverUrl,
                NavidromeConfig.username,
                NavidromeConfig.enabled,
            ) { url, user, enabled -> Triple(url, user, enabled) }
                .distinctUntilChanged()
                .drop(1)
                .collectLatest { (_, _, enabled) ->
                    cancelRecovery()
                    if (!enabled || !NavidromeConfig.isConfigured()) {
                        _status.value = ProbeSnapshot(ProbeState.UNKNOWN)
                    } else {
                        // Brief coalesce so saveCredentials updating multiple flows
                        // in sequence triggers a single probe.
                        delay(150L)
                        _status.value = _status.value.copy(lastCheckedMs = 0L)
                        runLiveProbe(force = true)
                    }
                }
        }
    }

    private fun capsSignature(caps: NetworkCapabilities): String = buildString {
        append("m=").append(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        append("|w=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        append("|c=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        append("|v=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        append("|e=").append(caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
}
