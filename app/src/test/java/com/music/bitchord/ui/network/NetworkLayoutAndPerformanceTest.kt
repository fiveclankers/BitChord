package com.music.bitchord.ui.network

import android.content.SharedPreferences
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.navidrome.NavidromePlaylist
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.settings.LibraryViewType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLayoutAndPerformanceTest {

    @Test
    fun `layout preferences default cleanly and persist round trip`() {
        val prefs = FakeSharedPreferences()
        val initial = NetworkLayoutPreferences.read(prefs)

        assertEquals(LibraryViewType.LIST, initial.viewTypeFor(NetworkTab.SONGS))
        assertEquals(LibraryViewType.GRID, initial.viewTypeFor(NetworkTab.ALBUMS))
        assertEquals(LibraryViewType.LIST, initial.viewTypeFor(NetworkTab.ARTISTS))
        assertEquals(LibraryViewType.LIST, initial.viewTypeFor(NetworkTab.PLAYLISTS))
        assertEquals(NetworkCardSize.MEDIUM, initial.cardSize)
        assertFalse(initial.showQualityBadges)
        assertEquals(NetworkTab.SONGS, initial.lastTab)
        assertTrue(initial.isDefaultDisplay)

        NetworkLayoutPreferences.writeViewType(prefs, NetworkTab.SONGS, LibraryViewType.GRID)
        NetworkLayoutPreferences.writeViewType(prefs, NetworkTab.ALBUMS, LibraryViewType.LIST)
        NetworkLayoutPreferences.writeCardSize(prefs, NetworkCardSize.COMPACT)
        NetworkLayoutPreferences.writeShowQualityBadges(prefs, true)
        NetworkLayoutPreferences.writeLastTab(prefs, NetworkTab.ALBUMS)

        val restored = NetworkLayoutPreferences.read(prefs)
        assertEquals(LibraryViewType.GRID, restored.viewTypeFor(NetworkTab.SONGS))
        assertEquals(LibraryViewType.LIST, restored.viewTypeFor(NetworkTab.ALBUMS))
        assertEquals(LibraryViewType.LIST, restored.viewTypeFor(NetworkTab.ARTISTS))
        assertEquals(NetworkCardSize.COMPACT, restored.cardSize)
        assertTrue(restored.showQualityBadges)
        assertEquals(NetworkTab.ALBUMS, restored.lastTab)
        assertFalse(restored.isDefaultDisplay)

        NetworkLayoutPreferences.resetDisplay(prefs)
        val afterReset = NetworkLayoutPreferences.read(prefs)
        assertTrue(afterReset.isDefaultDisplay)
        assertEquals(NetworkTab.ALBUMS, afterReset.lastTab)
    }

    @Test
    fun `corrupt persisted values fall back safely to defaults`() {
        val prefs = FakeSharedPreferences()
        prefs.edit()
            .putString(NetworkLayoutPreferences.viewTypeKey(NetworkTab.ALBUMS), "UNKNOWN_MODE")
            .putString(NetworkLayoutPreferences.KEY_CARD_SIZE, "GIANT")
            .putString(NetworkLayoutPreferences.KEY_LAST_TAB, "PODCASTS")
            .apply()

        val state = NetworkLayoutPreferences.read(prefs)
        assertEquals(LibraryViewType.GRID, state.viewTypeFor(NetworkTab.ALBUMS))
        assertEquals(NetworkCardSize.MEDIUM, state.cardSize)
        assertEquals(NetworkTab.SONGS, state.lastTab)
    }

    @Test
    fun `card sizes compute expected adaptive columns across phone and tablet widths`() {
        assertEquals(3, NetworkCardSize.COMPACT.gridColumns(360.dp))
        assertEquals(2, NetworkCardSize.MEDIUM.gridColumns(360.dp))
        assertEquals(1, NetworkCardSize.LARGE.gridColumns(360.dp))

        assertEquals(6, NetworkCardSize.COMPACT.gridColumns(840.dp))
        assertEquals(5, NetworkCardSize.MEDIUM.gridColumns(840.dp))
        assertEquals(3, NetworkCardSize.LARGE.gridColumns(840.dp))
    }

    @Test
    fun `snapshot deduplicates repeated ids and filters multi-token queries accurately`() {
        val tracks = listOf(
            NavidromeTrack(
                id = "t1",
                title = "Time",
                artist = "Pink Floyd",
                album = "The Dark Side of the Moon",
                albumId = "a1",
                artistId = "ar1",
                durationSec = 413,
                suffix = "flac",
                sizeBytes = 42_000_000L,
            ),
            NavidromeTrack(
                id = "t1",
                title = "Time (Live)",
                artist = "Pink Floyd",
                album = "Pulse",
                albumId = "a2",
                artistId = "ar1",
                durationSec = 425,
                suffix = "flac",
                sizeBytes = 45_000_000L,
            ),
            NavidromeTrack(
                id = "t2",
                title = "Weird Fishes",
                artist = "Radiohead",
                album = "In Rainbows",
                albumId = "a3",
                artistId = "ar2",
                durationSec = 318,
                suffix = "mp3",
                bitRateKbps = 320,
                sizeBytes = 12_000_000L,
            ),
        )
        val playlists = listOf(
            NavidromePlaylist(id = "p1", name = "Late Night Vinyl", songCount = 24, durationSec = 5400),
            NavidromePlaylist(id = "p2", name = "Workout Mix", songCount = 15, durationSec = 3200),
        )

        val snapshot = buildNetworkLibrarySnapshot(tracks, playlists)
        assertTrue(snapshot.isReady)
        assertEquals(3, snapshot.tracks.size)
        assertEquals(3, snapshot.tracks.map { it.stableKey }.toSet().size)
        assertEquals("6:53", snapshot.tracks[0].durationLabel)
        assertEquals("Pink Floyd · The Dark Side of the Moon", snapshot.tracks[0].byline)

        // Multi-token match spans artist + album fields
        val pinkMoon = filterIndexedTracks(snapshot.tracks, "floyd moon")
        assertEquals(1, pinkMoon.size)
        assertEquals("Time", pinkMoon.first().track.title)

        val floydAlbums = filterIndexedAlbums(snapshot.albums, "pink pulse")
        assertEquals(1, floydAlbums.size)
        assertEquals("Pulse", floydAlbums.first().group.title)

        val artists = filterIndexedArtists(snapshot.artists, "radio")
        assertEquals(1, artists.size)
        assertEquals("Radiohead", artists.first().group.name)

        val matchedPlaylists = filterIndexedPlaylists(snapshot.playlists, "vinyl night")
        assertEquals(1, matchedPlaylists.size)
        assertEquals("p1", matchedPlaylists.first().playlist.id)
    }

    @Test
    fun `fast duration formatter matches standard formatting`() {
        assertEquals("", formatDurationFast(0))
        assertEquals("", formatDurationFast(-5))
        assertEquals("0:09", formatDurationFast(9))
        assertEquals("4:05", formatDurationFast(245))
        assertEquals("1:02:03", formatDurationFast(3723))
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): Map<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? =
            data[key] as? Set<String> ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Number)?.toInt() ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Number)?.toLong() ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Number)?.toFloat() ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(this)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}

        private class Editor(private val prefs: FakeSharedPreferences) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putStringSet(key: String?, values: Set<String>?): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = values }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                apply { if (key != null) pending[key] = value }

            override fun remove(key: String?): SharedPreferences.Editor =
                apply { if (key != null) removed += key }

            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) prefs.data.clear()
                removed.forEach { prefs.data.remove(it) }
                prefs.data.putAll(pending)
            }
        }
    }
}
