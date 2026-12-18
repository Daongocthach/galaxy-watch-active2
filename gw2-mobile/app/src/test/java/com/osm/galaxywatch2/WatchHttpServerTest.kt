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

    @Test
    fun localIpPrefersHotspotAndWifiOverCellular() {
        val candidates = listOf(
            "rmnet_data0" to "10.120.4.5",
            "wlan0" to "192.168.1.25",
            "ap0" to "192.168.43.1"
        )
        assertEquals("192.168.43.1", WatchHttpServer.pickBestLocalIp(candidates))

        val wifiAndCell = listOf(
            "rmnet_data0" to "10.120.4.5",
            "wlan0" to "192.168.0.105"
        )
        assertEquals("192.168.0.105", WatchHttpServer.pickBestLocalIp(wifiAndCell))
    }

    @Test
    fun parseSinceReadsLongPollCursor() {
        assertEquals(42, WatchHttpServer.parseSince("t=123&since=42"))
        assertEquals(7, WatchHttpServer.parseSince("since=7"))
        assertEquals(null, WatchHttpServer.parseSince("t=123"))
        assertEquals(null, WatchHttpServer.parseSince(""))
        assertEquals(null, WatchHttpServer.parseSince("since=abc"))
    }

    @Test
    fun parseRangeHandlesVideoRequests() {
        assertEquals(0 to 99, WatchHttpServer.parseRange("bytes=0-", 100))
        assertEquals(10 to 19, WatchHttpServer.parseRange("bytes=10-19", 100))
        assertEquals(90 to 99, WatchHttpServer.parseRange("bytes=-10", 100))
        assertEquals(50 to 99, WatchHttpServer.parseRange("bytes=50-500", 100))
        assertEquals(null, WatchHttpServer.parseRange(null, 100))
    }

    @Test
    fun maxSpeedUsesOnlyRealSignValues() {
        assertEquals(50, OsmRouter.parseMaxSpeedKmh("50"))
        assertEquals(80, OsmRouter.parseMaxSpeedKmh("50 mph"))
        assertEquals(0, OsmRouter.parseMaxSpeedKmh(""))
        assertEquals(0, OsmRouter.parseMaxSpeedKmh("VN:urban"))
        assertEquals(0, OsmRouter.parseMaxSpeedKmh("none"))
    }
}
