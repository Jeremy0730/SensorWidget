package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureDetectorEngineTest {

    private fun primeGravity(engine: GestureDetectorEngine, startMs: Long = 0L, samples: Int = 25): Long {
        var t = startMs
        for (i in 0 until samples) {
            engine.onGyro(t, 0f, 0f, 0f)
            engine.onAccel(t, 0f, 0f, 9.81f)
            t += 10L
        }
        return t
    }

    @Test
    fun backDoubleTapDetectedWithLowGyro() {
        val engine = GestureDetectorEngine(
            pocketGuard = true,
            cooldownMs = 1500L,
            tapSensitivity = 0.60f,
            enableTripleTapWait = false,
        )
        var t = primeGravity(engine)

        // First clean Z-axis back tap
        engine.onGyro(t, 0.2f, 0.1f, 0.1f)
        assertNull(engine.onAccel(t, 0.3f, 0.2f, 9.81f + 9.5f))
        t += 10L
        repeat(20) {
            engine.onGyro(t, 0.1f, 0.0f, 0.0f)
            assertNull(engine.onAccel(t, 0f, 0f, 9.81f))
            t += 10L
        }

        // Second clean Z-axis back tap ~210ms later
        engine.onGyro(t, 0.2f, 0.1f, 0.0f)
        val detected = engine.onAccel(t, 0.2f, 0.1f, 9.81f + 9.2f)
        assertEquals(GestureType.BACK_DOUBLE_TAP, detected)
    }

    @Test
    fun backTripleTapAndDoubleTapDisambiguation() {
        val engine = GestureDetectorEngine(
            pocketGuard = true,
            cooldownMs = 1500L,
            tapSensitivity = 0.60f,
            enableTripleTapWait = true,
        )
        var t = primeGravity(engine)

        // Tap 1
        engine.onGyro(t, 0.1f, 0.1f, 0.1f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 9.5f))
        t += 10L
        repeat(19) { engine.onGyro(t, 0f, 0f, 0f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }

        // Tap 2 -> should wait for potential 3rd tap
        engine.onGyro(t, 0.1f, 0.1f, 0.1f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 9.5f))
        t += 10L
        repeat(19) { engine.onGyro(t, 0f, 0f, 0f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }

        // Tap 3 -> fires BACK_TRIPLE_TAP immediately
        engine.onGyro(t, 0.1f, 0.1f, 0.1f)
        assertEquals(GestureType.BACK_TRIPLE_TAP, engine.onAccel(t, 0f, 0f, 9.81f + 9.5f))

        // Wait past cooldown, then do only 2 taps and verify onTick fires BACK_DOUBLE_TAP
        t += 1700L
        t = primeGravity(engine, t)
        engine.onGyro(t, 0.1f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 9.5f))
        t += 10L
        repeat(19) { engine.onGyro(t, 0f, 0f, 0f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }
        engine.onGyro(t, 0.1f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 9.5f))

        assertEquals(GestureType.BACK_DOUBLE_TAP, engine.onTick(t + 450L))
    }

    @Test
    fun highGyroRejectsFalseBackTap() {
        val engine = GestureDetectorEngine(tapSensitivity = 0.60f)
        var t = primeGravity(engine)

        // Two Z spikes while rotating rapidly (e.g., drop / toss)
        engine.onGyro(t, 5.5f, 2.0f, 3.0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))
        t += 220L
        engine.onGyro(t, 5.2f, 2.0f, 3.0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))
    }

    @Test
    fun chopChopDetectedWithGyroReversal() {
        val engine = GestureDetectorEngine(chopSensitivity = 0.60f, cooldownMs = 1500L)
        var t = primeGravity(engine)

        // First chop (+X, +gz)
        engine.onGyro(t, 0.5f, 1.0f, 4.5f)
        assertNull(engine.onAccel(t, 20.0f, 2.0f, 9.81f))
        t += 10L
        repeat(20) { engine.onGyro(t, 0.2f, 0.2f, 0.5f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }

        // Second chop (-X, -gz) ~210ms later
        engine.onGyro(t, 0.5f, 1.0f, -4.5f)
        val detected = engine.onAccel(t, -20.0f, -2.0f, 9.81f)
        assertEquals(GestureType.CHOP_CHOP, detected)
    }

    @Test
    fun pocketGuardBlocksGesturesAndCooldownPreventsDoubleFire() {
        val engine = GestureDetectorEngine(pocketGuard = true, cooldownMs = 1800L, tapSensitivity = 0.60f)
        var t = primeGravity(engine)

        // Put in pocket
        engine.onProximity(true)
        assertTrue(engine.isPocketGated)

        engine.onGyro(t, 0f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))
        t += 220L
        engine.onGyro(t, 0f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))

        // Take out of pocket -> now works once, then blocked by cooldown
        engine.onProximity(false)
        t += 200L
        t = primeGravity(engine, t)
        engine.onGyro(t, 0f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))
        t += 10L
        repeat(20) { engine.onGyro(t, 0f, 0f, 0f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }
        engine.onGyro(t, 0f, 0f, 0f)
        assertEquals(GestureType.BACK_DOUBLE_TAP, engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))

        // Immediate retry within cooldown -> suppressed
        t += 10L
        repeat(25) { engine.onGyro(t, 0f, 0f, 0f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }
        engine.onGyro(t, 0f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))
        t += 10L
        repeat(20) { engine.onGyro(t, 0f, 0f, 0f); assertNull(engine.onAccel(t, 0f, 0f, 9.81f)); t += 10L }
        engine.onGyro(t, 0f, 0f, 0f)
        assertNull(engine.onAccel(t, 0f, 0f, 9.81f + 10.0f))
    }
}
