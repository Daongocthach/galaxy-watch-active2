package com.osm.galaxywatch2

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchHttpServerTest {
    @Test
    fun navStateDefaultsAreEmpty() {
        val state = WatchHttpServer.NavState()
        assertEquals("", state.turnText)
        assertEquals("", state.streetText)
        assertEquals("", state.totalDistText)
        assertEquals("", state.totalDurText)
    }

    @Test
    fun outputResolutionMatchesGalaxyWatchActive2() {
        assertEquals(360, OsmTileFetcher.OUTPUT_WIDTH_PX)
        assertEquals(360, OsmTileFetcher.OUTPUT_HEIGHT_PX)
    }
}
