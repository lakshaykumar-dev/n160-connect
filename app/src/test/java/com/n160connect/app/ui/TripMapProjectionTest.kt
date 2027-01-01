package com.n160connect.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.floor

class TripMapProjectionTest {
    @Test
    fun projectionMatchesOsmTileNumbers() {
        // India Gate, Delhi at zoom 15, from OSM's slippy-map formula
        val n = 1 shl 15
        assertEquals(23413, floor(mercatorX(77.2295) * n).toInt())
        assertEquals(0.5, mercatorY(0.0), 1e-9)
        assertEquals(0.0, mercatorY(85.0511), 1e-4)
        assertEquals(13664, floor(mercatorY(28.6129) * n).toInt())
    }
}
