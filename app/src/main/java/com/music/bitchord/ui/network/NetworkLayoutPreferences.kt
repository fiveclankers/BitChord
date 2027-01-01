package com.music.bitchord.ui.network

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.settings.LibraryViewType
import com.music.bitchord.ui.components.LIBRARY_GRID_SPACING
import com.music.bitchord.ui.components.PAGE_GUTTER
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class NetworkTab(
    val prefSuffix: String,
    val defaultViewType: LibraryViewType,
) {
    SONGS("songs", LibraryViewType.LIST),
    ALBUMS("albums", LibraryViewType.GRID),
    ARTISTS("artists", LibraryViewType.LIST),
    PLAYLISTS("playlists", LibraryViewType.LIST),
}

/**
 * Persisted card and row sizing tier for the Network library.
 *
 * [MEDIUM] matches BitChord's standard `libraryGrid` 140.dp minimum card width,
 * 2–5 column adaptive range, and 52.dp list row artwork. [COMPACT] packs a
 * denser 3-column phone grid and 44.dp rows for fast scanning; [LARGE] widens
 * cards into spacious 1-column phone / 2–3-column tablet layouts with 64.dp
 * list artwork (matching the Spotify-style library rows).
 */
internal enum class NetworkCardSize(
    val minCardWidth: Dp,
    val minColumns: Int,
    val maxColumns: Int,
    val gridSpacing: Dp,
    val gridRowBottomPadding: Dp,
    val rowArtSize: Dp,
    val rowVerticalPadding: Dp,
    val cardCornerRadius: Dp,
    val rowCornerRadius: Dp,
) {
    COMPACT(
        minCardWidth = 100.dp,
        minColumns = 3,
        maxColumns = 6,
        gridSpacing = 8.dp,
        gridRowBottomPadding = 12.dp,
        rowArtSize = 44.dp,
        rowVerticalPadding = 6.dp,
        cardCornerRadius = 10.dp,
        rowCornerRadius = 7.dp,
    ),
    MEDIUM(
        minCardWidth = 140.dp,
        minColumns = 2,
        maxColumns = 5,
        gridSpacing = LIBRARY_GRID_SPACING,
        gridRowBottomPadding = 16.dp,
        rowArtSize = 52.dp,
        rowVerticalPadding = 8.dp,
        cardCornerRadius = 12.dp,
        rowCornerRadius = 8.dp,
    ),
    LARGE(
        minCardWidth = 240.dp,
        minColumns = 1,
        maxColumns = 3,
        gridSpacing = 14.dp,
        gridRowBottomPadding = 18.dp,
        rowArtSize = 64.dp,
        rowVerticalPadding = 10.dp,
        cardCornerRadius = 14.dp,
        rowCornerRadius = 10.dp,
    ),
    ;

    /**
     * Computes adaptive grid columns for a container of [containerWidth] using
     * the same arithmetic as `libraryGrid`, honoring [PAGE_GUTTER] on both edges.
     */
    fun gridColumns(containerWidth: Dp): Int {
        val usable = (containerWidth - PAGE_GUTTER * 2).coerceAtLeast(0.dp)
        val raw = ((usable + gridSpacing) / (minCardWidth + gridSpacing)).toInt()
        return raw.coerceIn(minColumns, maxColumns)
    }
}

@Immutable
internal data class NetworkLayoutState(
    val songsViewType: LibraryViewType = NetworkTab.SONGS.defaultViewType,
    val albumsViewType: LibraryViewType = NetworkTab.ALBUMS.defaultViewType,
    val artistsViewType: LibraryViewType = NetworkTab.ARTISTS.defaultViewType,
    val playlistsViewType: LibraryViewType = NetworkTab.PLAYLISTS.defaultViewType,
    val cardSize: NetworkCardSize = NetworkCardSize.MEDIUM,
    val showQualityBadges: Boolean = false,
    val lastTab: NetworkTab = NetworkTab.SONGS,
) {
    fun viewTypeFor(tab: NetworkTab): LibraryViewType = when (tab) {
        NetworkTab.SONGS -> songsViewType
        NetworkTab.ALBUMS -> albumsViewType
        NetworkTab.ARTISTS -> artistsViewType
        NetworkTab.PLAYLISTS -> playlistsViewType
    }

    fun withViewType(tab: NetworkTab, viewType: LibraryViewType): NetworkLayoutState = when (tab) {
        NetworkTab.SONGS -> copy(songsViewType = viewType)
        NetworkTab.ALBUMS -> copy(albumsViewType = viewType)
        NetworkTab.ARTISTS -> copy(artistsViewType = viewType)
        NetworkTab.PLAYLISTS -> copy(playlistsViewType = viewType)
    }

    val isDefaultDisplay: Boolean
        get() = songsViewType == NetworkTab.SONGS.defaultViewType &&
            albumsViewType == NetworkTab.ALBUMS.defaultViewType &&
            artistsViewType == NetworkTab.ARTISTS.defaultViewType &&
            playlistsViewType == NetworkTab.PLAYLISTS.defaultViewType &&
            cardSize == NetworkCardSize.MEDIUM &&
            !showQualityBadges

    companion object {
        val Default = NetworkLayoutState()
    }
}

/**
 * Pure [SharedPreferences] persistence for Network tab layout choices, card
 * sizing, and row detail preferences. Stored in the app's `bitchord_settings`
 * preferences file following `AppSettings` and `SmartBufferingPreference`.
 */
internal object NetworkLayoutPreferences {

    const val PREFS_NAME = "bitchord_settings"
    const val KEY_VIEW_PREFIX = "network_view_type_"
    const val KEY_CARD_SIZE = "network_card_size"
    const val KEY_SHOW_QUALITY_BADGES = "network_show_quality_badges"
    const val KEY_LAST_TAB = "network_last_tab"

    fun viewTypeKey(tab: NetworkTab): String = "$KEY_VIEW_PREFIX${tab.prefSuffix}"

    fun read(prefs: SharedPreferences): NetworkLayoutState = NetworkLayoutState(
        songsViewType = readViewType(prefs, NetworkTab.SONGS),
        albumsViewType = readViewType(prefs, NetworkTab.ALBUMS),
        artistsViewType = readViewType(prefs, NetworkTab.ARTISTS),
        playlistsViewType = readViewType(prefs, NetworkTab.PLAYLISTS),
        cardSize = readCardSize(prefs),
        showQualityBadges = prefs.getBoolean(KEY_SHOW_QUALITY_BADGES, false),
        lastTab = readLastTab(prefs),
    )

    fun writeViewType(prefs: SharedPreferences, tab: NetworkTab, viewType: LibraryViewType) {
        prefs.edit().putString(viewTypeKey(tab), viewType.name).apply()
    }

    fun writeCardSize(prefs: SharedPreferences, cardSize: NetworkCardSize) {
        prefs.edit().putString(KEY_CARD_SIZE, cardSize.name).apply()
    }

    fun writeShowQualityBadges(prefs: SharedPreferences, show: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_QUALITY_BADGES, show).apply()
    }

    fun writeLastTab(prefs: SharedPreferences, tab: NetworkTab) {
        prefs.edit().putString(KEY_LAST_TAB, tab.name).apply()
    }

    fun resetDisplay(prefs: SharedPreferences) {
        prefs.edit().apply {
            NetworkTab.entries.forEach { remove(viewTypeKey(it)) }
            remove(KEY_CARD_SIZE)
            remove(KEY_SHOW_QUALITY_BADGES)
        }.apply()
    }

    private fun readViewType(prefs: SharedPreferences, tab: NetworkTab): LibraryViewType {
        val raw = prefs.getString(viewTypeKey(tab), null)
        return raw?.let { name -> LibraryViewType.entries.firstOrNull { it.name == name } }
            ?: tab.defaultViewType
    }

    private fun readCardSize(prefs: SharedPreferences): NetworkCardSize {
        val raw = prefs.getString(KEY_CARD_SIZE, null)
        return raw?.let { name -> NetworkCardSize.entries.firstOrNull { it.name == name } }
            ?: NetworkCardSize.MEDIUM
    }

    private fun readLastTab(prefs: SharedPreferences): NetworkTab {
        val raw = prefs.getString(KEY_LAST_TAB, null)
        return raw?.let { name -> NetworkTab.entries.firstOrNull { it.name == name } }
            ?: NetworkTab.SONGS
    }
}

/**
 * Reactive in-process store for [NetworkLayoutState], lazily attached to
 * `bitchord_settings` on first Compose render so `BitChordApplication` does
 * not need additional startup hooks.
 */
internal object NetworkLayoutStore {

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(NetworkLayoutState.Default)
    val state: StateFlow<NetworkLayoutState> = _state.asStateFlow()

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (prefs != null) return
        val store = context.applicationContext.getSharedPreferences(
            NetworkLayoutPreferences.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        prefs = store
        _state.value = NetworkLayoutPreferences.read(store)
    }

    fun setViewType(tab: NetworkTab, viewType: LibraryViewType) {
        val next = _state.value.withViewType(tab, viewType)
        if (next == _state.value) return
        _state.value = next
        prefs?.let { NetworkLayoutPreferences.writeViewType(it, tab, viewType) }
    }

    fun toggleViewType(tab: NetworkTab) {
        val current = _state.value.viewTypeFor(tab)
        val next = if (current == LibraryViewType.GRID) LibraryViewType.LIST else LibraryViewType.GRID
        setViewType(tab, next)
    }

    fun setCardSize(cardSize: NetworkCardSize) {
        if (_state.value.cardSize == cardSize) return
        _state.value = _state.value.copy(cardSize = cardSize)
        prefs?.let { NetworkLayoutPreferences.writeCardSize(it, cardSize) }
    }

    fun setShowQualityBadges(show: Boolean) {
        if (_state.value.showQualityBadges == show) return
        _state.value = _state.value.copy(showQualityBadges = show)
        prefs?.let { NetworkLayoutPreferences.writeShowQualityBadges(it, show) }
    }

    fun setLastTab(tab: NetworkTab) {
        if (_state.value.lastTab == tab) return
        _state.value = _state.value.copy(lastTab = tab)
        prefs?.let { NetworkLayoutPreferences.writeLastTab(it, tab) }
    }

    fun resetDisplay() {
        val preservedTab = _state.value.lastTab
        _state.value = NetworkLayoutState.Default.copy(lastTab = preservedTab)
        prefs?.let { NetworkLayoutPreferences.resetDisplay(it) }
    }
}
