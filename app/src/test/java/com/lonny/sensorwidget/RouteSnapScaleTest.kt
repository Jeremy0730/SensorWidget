package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RouteSnapScaleTest {
    @Test
    fun routeSnapDoesNotMoveStrideScale() {
        val ekf = PdrEkf()
        repeat(40) { ekf.step(0.7, 0.0) }
        // Correlate position error with scale by walking, then snap sideways/along.
        val before = ekf.scale
        ekf.position(ekf.x + 4.0, ekf.y - 6.0, 1.0, updateScale = false)
        assertEquals(before, ekf.scale, 1e-12)
    }

    @Test
    fun ordinaryPositionObservationMayStillUpdateScale() {
        val ekf = PdrEkf()
        repeat(40) { ekf.step(0.7, 0.0) }
        val before = ekf.scale
        ekf.position(ekf.x, ekf.y - 8.0, 1.0)
        assertTrue("default position update should be allowed to touch scale, delta=${abs(ekf.scale - before)}", abs(ekf.scale - before) > 1e-6)
    }

    @Test
    fun nudgeScaleMovesGentlyTowardLearnedScale() {
        val ekf = PdrEkf()
        ekf.nudgeScale(0.959, 0.35)
        assertEquals(1.0 + 0.35 * (0.959 - 1.0), ekf.scale, 1e-9)
    }
}
