package com.music.bitchord.ui.network

import androidx.compose.ui.unit.dp
import com.music.bitchord.data.navidrome.NavidromeTrack
import com.music.bitchord.data.settings.LibraryViewType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class NetworkLibraryTest {
    @Test
    fun searchCombinesFieldsAndKeepsQueueOrder() {
        val first = NavidromeTrack("one", "First Light", "Rose", "North", durationSec = 3670)
        val second = first.copy(id = "two", title = "After Hours")
        val library = buildNetworkLibrarySnapshot(listOf(first, second, first), emptyList())
        assertSame(library.tracks, filterIndexedTracks(library.tracks, "  "))
        val matches = filterIndexedTracks(library.tracks, "  nORth   LIGHT rose ")
        assertEquals(listOf(first, first), matches.map { it.track })
        assertEquals(2, matches.map { it.stableKey }.distinct().size)
        assertEquals("1:01:10", matches.first().durationLabel)
        assertEquals(1, library.albums.size)
        assertEquals(1, library.artists.size)
    }

    @Test
    fun layoutIsIndependentAcrossSectionsAndAdaptsToWidth() {
        val state = NetworkLayoutState.Default.withViewType(NetworkTab.SONGS, LibraryViewType.GRID)
        assertEquals(LibraryViewType.GRID, state.viewTypeFor(NetworkTab.SONGS))
        assertEquals(LibraryViewType.LIST, state.viewTypeFor(NetworkTab.ARTISTS))
        assertEquals(3, NetworkCardSize.COMPACT.gridColumns(360.dp))
        assertEquals(2, NetworkCardSize.MEDIUM.gridColumns(360.dp))
        assertEquals(1, NetworkCardSize.LARGE.gridColumns(360.dp))
    }
}
