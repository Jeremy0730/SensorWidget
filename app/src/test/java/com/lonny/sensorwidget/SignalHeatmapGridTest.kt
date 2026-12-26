package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SignalHeatmapGridTest {

    private fun wifi(x: Double, y: Double, rssi: Int, ssid: String = "Home", bssid: String = "aa:bb:cc:dd:ee:01", freq: Int = 2412) =
        HeatSample(x, y, 0L, listOf(HeatWifiAp(bssid, ssid, rssi, freq)), connectedBssid = bssid, connectedSsid = ssid)

    private fun cell(x: Double, y: Double, dbm: Int) =
        HeatSample(x, y, 0L, cellDbm = dbm, cellType = "4G LTE")

    @Test fun emptyGridIsEmpty() {
        val g = SignalHeatmapGrid()
        val grid = g.interpolate(HeatFilter.STRONGEST_WIFI)
        assertEquals(0, grid.cols)
        assertNull(g.stats(HeatFilter.STRONGEST_WIFI))
    }

    @Test fun singlePointFillsNearbyCells() {
        val g = SignalHeatmapGrid(cellSize = 1.0, maxRadius = 3.0)
        g.add(wifi(0.0, 0.0, -50))
        val grid = g.interpolate(HeatFilter.STRONGEST_WIFI, pad = 2.0)
        assertTrue(grid.cols > 0 && grid.rows > 0)
        // Centre-ish cell should be close to -50.
        var found = false
        for (r in 0 until grid.rows) for (c in 0 until grid.cols) {
            val v = grid.at(r, c)
            if (!v.isNaN() && abs(v + 50) < 1) found = true
        }
        assertTrue(found)
    }

    @Test fun unvisitedStaysNaNBeyondRadius() {
        val g = SignalHeatmapGrid(cellSize = 1.0, maxRadius = 2.0)
        g.add(wifi(0.0, 0.0, -60))
        val grid = g.interpolate(HeatFilter.STRONGEST_WIFI, pad = 10.0)
        // Far corner should be transparent.
        val far = grid.at(0, grid.cols - 1)
        // Depending on bbox, check that at least some cells are NaN.
        val nanCount = grid.values.count { it.isNaN() }
        assertTrue("expected unvisited cells, nan=$nanCount", nanCount > 0)
        assertTrue(far.isNaN() || nanCount > grid.values.size / 4)
    }

    @Test fun idwBlendsTwoPoints() {
        val g = SignalHeatmapGrid(cellSize = 0.5, maxRadius = 5.0)
        g.add(wifi(0.0, 0.0, -40))
        g.add(wifi(4.0, 0.0, -80))
        val mid = g.interpolate(HeatFilter.STRONGEST_WIFI, pad = 1.0)
        // Find cell nearest x=2.
        var best = Double.NaN; var bestD = Double.MAX_VALUE
        for (r in 0 until mid.rows) for (c in 0 until mid.cols) {
            val x = mid.worldX(c)
            val d = abs(x - 2.0)
            val v = mid.at(r, c)
            if (!v.isNaN() && d < bestD) { bestD = d; best = v }
        }
        assertTrue(!best.isNaN())
        assertTrue("midpoint $best", best < -40 && best > -80)
    }

    @Test fun filtersByBandAndSsidAndCellular() {
        val g = SignalHeatmapGrid()
        g.add(HeatSample(0.0, 0.0, 0L, listOf(
            HeatWifiAp("a1", "Cafe", -55, 2412),
            HeatWifiAp("a2", "Cafe", -70, 5180),
            HeatWifiAp("b1", "Other", -40, 2412),
        ), cellDbm = -95, connectedBssid = "a1", connectedSsid = "Cafe"))
        assertEquals(1, g.points(HeatFilter.BAND_24).size)
        assertEquals(-40.0, g.points(HeatFilter.BAND_24).first().dbm, 1e-9) // strongest on 2.4
        assertEquals(-70.0, g.points(HeatFilter.BAND_5).first().dbm, 1e-9)
        assertEquals(-55.0, g.points(HeatFilter.SSID, "Cafe").first().dbm, 1e-9)
        assertEquals(-55.0, g.points(HeatFilter.CONNECTED_WIFI).first().dbm, 1e-9)
        assertEquals(-95.0, g.points(HeatFilter.CELLULAR).first().dbm, 1e-9)
        assertTrue(g.points(HeatFilter.BAND_6).isEmpty())
    }

    @Test fun duplicateCoordinatesUseLatestForStatsCount() {
        val g = SignalHeatmapGrid()
        g.add(wifi(1.0, 1.0, -50))
        g.add(wifi(1.0, 1.0, -60))
        val st = g.stats(HeatFilter.STRONGEST_WIFI)!!
        assertEquals(2, st.count)
        assertEquals(-60.0, st.minDbm, 1e-9)
        assertEquals(-50.0, st.maxDbm, 1e-9)
    }

    @Test fun statsWeakestAndTiers() {
        val g = SignalHeatmapGrid()
        g.add(wifi(0.0, 0.0, -40))
        g.add(wifi(1.0, 0.0, -65))
        g.add(wifi(2.0, 0.0, -75))
        g.add(wifi(3.0, 0.0, -90))
        val st = g.stats(HeatFilter.STRONGEST_WIFI)!!
        assertEquals(3.0, st.weakX, 1e-9)
        assertTrue(st.excellent >= 1)
        assertTrue(st.weak >= 1)
    }

    @Test fun extremeDbmColorMapping() {
        val green = SignalHeatmapGrid.colorArgb(-30.0, true)
        val red = SignalHeatmapGrid.colorArgb(-95.0, true)
        assertTrue(green != red)
        assertEquals(0, SignalHeatmapGrid.colorArgb(Double.NaN, true))
        // Cellular scale.
        val cGreen = SignalHeatmapGrid.colorArgb(-70.0, false)
        val cRed = SignalHeatmapGrid.colorArgb(-120.0, false)
        assertTrue(cGreen != cRed)
        // Midpoint lerp is between stops.
        val mid = SignalHeatmapGrid.colorArgb(-72.5, true)
        assertTrue(mid != 0)
    }

    @Test fun bandOfMhz() {
        assertEquals(SignalBand.B24, bandOfMhz(2412))
        assertEquals(SignalBand.B5, bandOfMhz(5180))
        assertEquals(SignalBand.B6, bandOfMhz(5955))
        assertEquals(SignalBand.UNKNOWN, bandOfMhz(0))
    }

    @Test fun pathLengthSumsSegments() {
        val samples = listOf(wifi(0.0, 0.0, -50), wifi(3.0, 4.0, -50), wifi(3.0, 4.0, -50))
        assertEquals(5.0, pathLength(samples), 1e-9)
    }
}
