package com.lonny.sensorwidget

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

data class GestureWaveformSample(
    val tMs: Long,
    val zImpulse: Float,
    val chopAccel: Float,
    val gyroMag: Float,
    val tapThreshold: Float,
    val chopThreshold: Float,
    val pocketGated: Boolean,
)

/**
 * Pure-Kotlin 3-layer physical gesture detector (zero Android framework dependency):
 * - Layer 1: Pocket / proximity gate
 * - Layer 2: Gravity high-pass linear acceleration + impulse wake threshold
 * - Layer 3: Gyroscope cross-validated Chop-Chop and Back Double/Triple Tap state machines
 */
class GestureDetectorEngine(
    var pocketGuard: Boolean = true,
    var cooldownMs: Long = 1800L,
    var chopSensitivity: Float = 0.60f,
    var tapSensitivity: Float = 0.60f,
    var enableTripleTapWait: Boolean = false,
) {
    companion object {
        private const val GRAVITY_TAU_MS = 110.0f
        private const val TAP_REFRACTORY_MS = 120L
        private const val TAP_MIN_INTERVAL_MS = 135L
        private const val TAP_MAX_INTERVAL_MS = 460L
        private const val TRIPLE_WAIT_MS = 420L

        private const val CHOP_REFRACTORY_MS = 135L
        private const val CHOP_MIN_INTERVAL_MS = 135L
        private const val CHOP_MAX_INTERVAL_MS = 650L
        private const val GYRO_WINDOW_MS = 140L

        fun tapThresholdFor(sensitivity: Float): Float {
            val s = sensitivity.coerceIn(0.1f, 1.0f)
            return 10.5f - 6.8f * s // 0.1 -> 9.82, 0.6 -> 6.42, 1.0 -> 3.70 m/s^2
        }

        fun tapMaxGyroFor(sensitivity: Float): Float {
            val s = sensitivity.coerceIn(0.1f, 1.0f)
            return 2.6f + 1.4f * s // rad/s; real back-taps stay well below this
        }

        fun chopAccelThresholdFor(sensitivity: Float): Float {
            val s = sensitivity.coerceIn(0.1f, 1.0f)
            return 24.0f - 14.0f * s // 0.1 -> 22.6, 0.6 -> 15.6, 1.0 -> 10.0 m/s^2
        }

        fun chopGyroThresholdFor(sensitivity: Float): Float {
            val s = sensitivity.coerceIn(0.1f, 1.0f)
            return 3.8f - 2.0f * s // 0.1 -> 3.6, 0.6 -> 2.6, 1.0 -> 1.8 rad/s
        }
    }

    private var proximityNear = false
    private var lightLux: Float? = null

    private var hasGravity = false
    private var gx = 0f
    private var gy = 0f
    private var gz = 0f
    private var lastAccelMs = -1L

    private var lastGyroMag = 0f
    private var recentGyroPeak = 0f
    private var recentGyroPeakMs = -1L
    private var lastGyroZ = 0f

    private var lastTriggerMs = -10_000L

    // Tap state
    private var tapCount = 0
    private var lastTapMs = -1L
    private var pendingDoubleTapDeadlineMs = -1L

    // Chop state
    private var chopFirstMs = -1L
    private var chopFirstSign = 0
    private var chopFirstGyroZ = 0f
    private var lastChopPeakMs = -1L

    var lastSample: GestureWaveformSample? = null
        private set

    val isPocketGated: Boolean
        get() = pocketGuard && proximityNear

    fun reset() {
        hasGravity = false
        lastAccelMs = -1L
        lastGyroMag = 0f
        recentGyroPeak = 0f
        recentGyroPeakMs = -1L
        lastGyroZ = 0f
        tapCount = 0
        lastTapMs = -1L
        pendingDoubleTapDeadlineMs = -1L
        chopFirstMs = -1L
        chopFirstSign = 0
        chopFirstGyroZ = 0f
        lastChopPeakMs = -1L
    }

    fun clearPendingGestures() {
        tapCount = 0
        lastTapMs = -1L
        pendingDoubleTapDeadlineMs = -1L
        chopFirstMs = -1L
        chopFirstSign = 0
        chopFirstGyroZ = 0f
        lastChopPeakMs = -1L
    }

    fun onProximity(near: Boolean) {
        proximityNear = near
        if (isPocketGated) clearPendingGestures()
    }

    fun onLight(lux: Float) {
        lightLux = lux
    }

    fun onGyro(tMs: Long, rx: Float, ry: Float, rz: Float) {
        val mag = sqrt(rx * rx + ry * ry + rz * rz)
        lastGyroMag = mag
        lastGyroZ = rz
        if (recentGyroPeakMs < 0 || tMs - recentGyroPeakMs > GYRO_WINDOW_MS || mag >= recentGyroPeak) {
            recentGyroPeak = mag
            recentGyroPeakMs = tMs
        }
    }

    /**
     * Checks if a pending double-tap timer has elapsed without a 3rd tap.
     * Call periodically (e.g. from sensor callbacks or a handler tick).
     */
    fun onTick(nowMs: Long): GestureType? {
        if (isPocketGated) {
            clearPendingGestures()
            return null
        }
        if (pendingDoubleTapDeadlineMs > 0 && nowMs >= pendingDoubleTapDeadlineMs) {
            pendingDoubleTapDeadlineMs = -1L
            tapCount = 0
            if (nowMs - lastTriggerMs >= cooldownMs) {
                lastTriggerMs = nowMs
                return GestureType.BACK_DOUBLE_TAP
            }
        }
        return null
    }

    /**
     * Returns true if the current sample carries enough energy to justify waking
     * Stage 2 high-frequency accel + gyro burst sampling.
     */
    fun shouldWakeBurst(zImpulse: Float, chopAccel: Float): Boolean {
        if (isPocketGated) return false
        val tapWake = tapThresholdFor(tapSensitivity) * 0.62f
        val chopWake = chopAccelThresholdFor(chopSensitivity) * 0.62f
        return zImpulse >= tapWake || chopAccel >= chopWake
    }

    /**
     * Feed one accelerometer sample (raw m/s^2). Returns a detected GestureType or null.
     */
    fun onAccel(tMs: Long, ax: Float, ay: Float, az: Float): GestureType? {
        val pending = onTick(tMs)
        if (pending != null) return pending

        if (!hasGravity || lastAccelMs < 0 || tMs - lastAccelMs > 600L) {
            gx = ax
            gy = ay
            gz = az
            hasGravity = true
            lastAccelMs = tMs
            val tapT = tapThresholdFor(tapSensitivity)
            val chopT = chopAccelThresholdFor(chopSensitivity)
            lastSample = GestureWaveformSample(tMs, 0f, 0f, currentGyroPeak(tMs), tapT, chopT, isPocketGated)
            return null
        }

        val dt = (tMs - lastAccelMs).coerceIn(1L, 200L).toFloat()
        lastAccelMs = tMs

        val alpha = exp(-dt / GRAVITY_TAU_MS)
        gx = alpha * gx + (1f - alpha) * ax
        gy = alpha * gy + (1f - alpha) * ay
        gz = alpha * gz + (1f - alpha) * az

        val lx = ax - gx
        val ly = ay - gy
        val lz = az - gz

        val zImpulse = abs(lz)
        val chopAccel = hypot(lx.toDouble(), ly.toDouble()).toFloat()
        val gyroPeak = currentGyroPeak(tMs)

        val tapThresh = tapThresholdFor(tapSensitivity)
        val chopThresh = chopAccelThresholdFor(chopSensitivity)

        lastSample = GestureWaveformSample(
            tMs = tMs,
            zImpulse = zImpulse,
            chopAccel = chopAccel,
            gyroMag = gyroPeak,
            tapThreshold = tapThresh,
            chopThreshold = chopThresh,
            pocketGated = isPocketGated,
        )

        if (isPocketGated) {
            clearPendingGestures()
            return null
        }

        if (tMs - lastTriggerMs < cooldownMs) {
            return null
        }

        // 1. Check Chop-Chop (dominant lateral acceleration + active gyro rotation)
        val chopGyroThresh = chopGyroThresholdFor(chopSensitivity)
        if (chopAccel >= chopThresh && gyroPeak >= chopGyroThresh) {
            // Cancel any pending tap sequence because this is clearly a vigorous shake/chop
            tapCount = 0
            pendingDoubleTapDeadlineMs = -1L

            if (lastChopPeakMs < 0 || tMs - lastChopPeakMs >= CHOP_REFRACTORY_MS) {
                val domAxis = if (abs(lx) >= abs(ly)) lx else ly
                val sign = if (domAxis >= 0f) 1 else -1
                lastChopPeakMs = tMs

                if (chopFirstMs > 0) {
                    val gap = tMs - chopFirstMs
                    if (gap in CHOP_MIN_INTERVAL_MS..CHOP_MAX_INTERVAL_MS) {
                        val reversed = (sign != chopFirstSign) || (lastGyroZ * chopFirstGyroZ < 0f)
                        if (reversed || gap >= 180L) {
                            clearPendingGestures()
                            lastTriggerMs = tMs
                            return GestureType.CHOP_CHOP
                        }
                    } else if (gap > CHOP_MAX_INTERVAL_MS) {
                        chopFirstMs = tMs
                        chopFirstSign = sign
                        chopFirstGyroZ = lastGyroZ
                    }
                } else {
                    chopFirstMs = tMs
                    chopFirstSign = sign
                    chopFirstGyroZ = lastGyroZ
                }
            }
            return null
        }

        // Expire stale first chop
        if (chopFirstMs > 0 && tMs - chopFirstMs > CHOP_MAX_INTERVAL_MS) {
            chopFirstMs = -1L
            chopFirstSign = 0
        }

        // 2. Check Back-Tap (sharp Z-axis impulse + low rotational velocity)
        val tapMaxGyro = tapMaxGyroFor(tapSensitivity)
        val zDominant = zImpulse >= chopAccel * 0.72f
        if (zImpulse >= tapThresh && zDominant && gyroPeak <= tapMaxGyro) {
            if (lastTapMs < 0 || tMs - lastTapMs >= TAP_REFRACTORY_MS) {
                val prevTap = lastTapMs
                lastTapMs = tMs
                val gap = if (prevTap > 0) tMs - prevTap else Long.MAX_VALUE

                if (tapCount == 0 || gap > TAP_MAX_INTERVAL_MS) {
                    tapCount = 1
                    pendingDoubleTapDeadlineMs = -1L
                } else if (gap >= TAP_MIN_INTERVAL_MS) {
                    tapCount++
                    if (tapCount == 2) {
                        if (enableTripleTapWait) {
                            pendingDoubleTapDeadlineMs = tMs + TRIPLE_WAIT_MS
                        } else {
                            clearPendingGestures()
                            lastTriggerMs = tMs
                            return GestureType.BACK_DOUBLE_TAP
                        }
                    } else if (tapCount >= 3) {
                        clearPendingGestures()
                        lastTriggerMs = tMs
                        return GestureType.BACK_TRIPLE_TAP
                    }
                }
            }
        }

        // Expire stale single tap
        if (tapCount == 1 && lastTapMs > 0 && tMs - lastTapMs > TAP_MAX_INTERVAL_MS) {
            tapCount = 0
        }

        return null
    }

    private fun currentGyroPeak(nowMs: Long): Float {
        if (recentGyroPeakMs < 0) return lastGyroMag
        return if (nowMs - recentGyroPeakMs <= GYRO_WINDOW_MS) {
            max(recentGyroPeak, lastGyroMag)
        } else {
            recentGyroPeak = lastGyroMag
            recentGyroPeakMs = nowMs
            lastGyroMag
        }
    }
}
