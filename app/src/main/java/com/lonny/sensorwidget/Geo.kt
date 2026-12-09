package com.lonny.sensorwidget

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Geo {
    private const val R = 6_371_000.0

    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).let { it * it } +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).let { it * it }
        return 2 * R * atan2(sqrt(a), sqrt(1 - a))
    }

    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2); val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2); val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    /** Smallest difference between two bearings, 0–180. */
    fun angleDiff(a: Double, b: Double): Double { val d = Math.abs(a - b) % 360; return if (d > 180) 360 - d else d }

    /** Distance in metres from point P to segment AB (local equirectangular projection; fine for < few km). */
    fun distanceToSegment(pLat: Double, pLon: Double, aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val k = cos(Math.toRadians(pLat))
        fun xy(lat: Double, lon: Double) = doubleArrayOf(Math.toRadians(lon - pLon) * k * R, Math.toRadians(lat - pLat) * R)
        val a = xy(aLat, aLon); val b = xy(bLat, bLon)
        val dx = b[0] - a[0]; val dy = b[1] - a[1]
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else (-(a[0] * dx + a[1] * dy) / len2).coerceIn(0.0, 1.0)
        val cx = a[0] + t * dx; val cy = a[1] + t * dy
        return sqrt(cx * cx + cy * cy)
    }
}
