package com.music.bitchord.data.navidrome

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.auth.EncryptedPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI

/**
 * Persistent configuration and credentials for a self-hosted Navidrome
 * (OpenSubsonic) server. Stored via [EncryptedPrefs] with an in-memory cache so
 * hot playback paths never incur Keystore decryption overhead.
 */
object NavidromeConfig {

    private const val PREFS_SECURE = "bitchord_navidrome_secure"
    private const val PREFS_PLAIN = "bitchord_navidrome"

    private const val KEY_URL = "server_url"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PREFER_OWNED_ON_YOUTUBE = "prefer_owned_on_youtube"
    private const val KEY_MOBILE_STREAM_POLICY = "mobile_stream_policy"
    private const val KEY_LARGE_FILE_THRESHOLD_MB = "large_file_threshold_mb"

    private const val DEFAULT_LARGE_FILE_THRESHOLD_MB = 60

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var passwordCache: String = ""

    // Cover URLs contain account-specific authentication. Invalidate them even
    // when the password changes without changing the server or username.
    private val _credentialRevision = MutableStateFlow(0L)
    val credentialRevision: StateFlow<Long> = _credentialRevision.asStateFlow()

    private val _serverUrl = MutableStateFlow("")
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _username = MutableStateFlow("")
    val username: StateFlow<String> = _username.asStateFlow()

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _preferOwnedOnYouTube = MutableStateFlow(true)
    val preferOwnedOnYouTube: StateFlow<Boolean> = _preferOwnedOnYouTube.asStateFlow()

    private val _mobileStreamPolicy = MutableStateFlow(MobileStreamPolicy.SMART_OPUS_256)
    val mobileStreamPolicy: StateFlow<MobileStreamPolicy> = _mobileStreamPolicy.asStateFlow()

    private val _largeFileThresholdMb = MutableStateFlow(DEFAULT_LARGE_FILE_THRESHOLD_MB)
    val largeFileThresholdMb: StateFlow<Int> = _largeFileThresholdMb.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        val store = EncryptedPrefs.open(context, PREFS_SECURE, PREFS_PLAIN)
        prefs = store
        _serverUrl.value = normalizeUrl(store.getString(KEY_URL, "").orEmpty())
        _username.value = store.getString(KEY_USERNAME, "").orEmpty().trim()
        passwordCache = store.getString(KEY_PASSWORD, "").orEmpty()
        _credentialRevision.value++
        _enabled.value = store.getBoolean(KEY_ENABLED, false)
        _preferOwnedOnYouTube.value = store.getBoolean(KEY_PREFER_OWNED_ON_YOUTUBE, true)
        val rawPolicy = store.getString(KEY_MOBILE_STREAM_POLICY, null)
        _mobileStreamPolicy.value = rawPolicy
            ?.let { name -> MobileStreamPolicy.entries.firstOrNull { it.name == name } }
            ?: MobileStreamPolicy.SMART_OPUS_256
        _largeFileThresholdMb.value = store
            .getInt(KEY_LARGE_FILE_THRESHOLD_MB, DEFAULT_LARGE_FILE_THRESHOLD_MB)
            .coerceIn(0, 2048)
    }

    fun isConfigured(): Boolean =
        isValidServerUrl(_serverUrl.value) &&
            _username.value.isNotBlank() &&
            passwordCache.isNotBlank()

    fun saveCredentials(
        url: String,
        username: String,
        password: String,
        enabled: Boolean = true,
    ) {
        val normalized = normalizeUrl(url)
        val trimmedUser = username.trim()
        val identityChanged = _serverUrl.value != normalized || _username.value != trimmedUser
        _serverUrl.value = normalized
        _username.value = trimmedUser
        passwordCache = password
        _credentialRevision.value++
        _enabled.value = enabled
        prefs?.edit()
            ?.putString(KEY_URL, normalized)
            ?.putString(KEY_USERNAME, trimmedUser)
            ?.putString(KEY_PASSWORD, password)
            ?.putBoolean(KEY_ENABLED, enabled)
            ?.apply()
        if (identityChanged) {
            NavidromeIndex.clearCache()
        }
    }

    fun clearCredentials() {
        _serverUrl.value = ""
        _username.value = ""
        passwordCache = ""
        _credentialRevision.value++
        _enabled.value = false
        prefs?.edit()
            ?.remove(KEY_URL)
            ?.remove(KEY_USERNAME)
            ?.remove(KEY_PASSWORD)
            ?.putBoolean(KEY_ENABLED, false)
            ?.apply()
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs?.edit()?.putBoolean(KEY_ENABLED, on)?.apply()
    }

    fun setPreferOwnedOnYouTube(enabled: Boolean) {
        _preferOwnedOnYouTube.value = enabled
        prefs?.edit()?.putBoolean(KEY_PREFER_OWNED_ON_YOUTUBE, enabled)?.apply()
    }

    fun setMobileStreamPolicy(policy: MobileStreamPolicy) {
        _mobileStreamPolicy.value = policy
        prefs?.edit()?.putString(KEY_MOBILE_STREAM_POLICY, policy.name)?.apply()
    }

    fun setLargeFileThresholdMb(mb: Int) {
        val clamped = mb.coerceIn(0, 2048)
        _largeFileThresholdMb.value = clamped
        prefs?.edit()?.putInt(KEY_LARGE_FILE_THRESHOLD_MB, clamped)?.apply()
    }

    fun currentPassword(): String = passwordCache

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    internal fun isValidServerUrl(raw: String): Boolean {
        val normalized = normalizeUrl(raw)
        if (!normalized.startsWith("http://", ignoreCase = true) &&
            !normalized.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        return runCatching {
            val uri = URI(normalized)
            !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }
}
