package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Developer tool: re-runs the position filter on recorded walks (WAYLOGS=folder of way-*.csv), with the inputs the
 * service gave it (steps, GPS fixes, compass observations, in log order), and builds the trail the way the service
 * does. Prints how far the trail strays from the GPS track, how far the heading bias wandered, and how many resets
 * there were. Skipped when WAYLOGS is not set.
 */
class WayFilterReplayTest {
    @Test fun replayAll() {
        val dir = System.getenv("WAYLOGS") ?: return
        File(dir).listFiles { f -> f.name.startsWith("way-") && f.name.endsWith(".csv") }!!.sorted().forEach { replay(it) }
    }

    private fun replay(f: File) {
        val lines = f.readLines().map { it.split(',') }
        val fixes = lines.filter { it[0] == "G" }.map { doubleArrayOf(it[6].toDouble(), it[7].toDouble(), it[5].toDouble()) }
        if (fixes.size < 10) { println("${f.name}: ${fixes.size} GPS fixes, skipped"); return }
        // Reference: GPS track smoothed over 5 fixes.
        val ref = fixes.indices.map { i -> val w = fixes.subList(maxOf(0, i - 2), minOf(fixes.size, i + 3)); RPt(w.sumOf { it[0] } / w.size, w.sumOf { it[1] } / w.size, 0) }
        fun off(x: Double, y: Double) = (1 until ref.size).minOf { WayMath.pointSegDist(x, y, ref[it - 1], ref[it]) }

        val ekf = PdrEkf()
        val trail = ArrayList<WPt>()
        var good = 0
        val repair = System.getenv("NOREPAIR") == null
        fun moved() { val l = trail.lastOrNull(); if (l == null || hypot(ekf.x - l.x, ekf.y - l.y) >= 1.0) trail += WPt(ekf.x, ekf.y, 0, trail.size.toLong()) }
        var started = false
        var lastGoodGps = -1L
        var resets = 0; var minBias = Double.MAX_VALUE; var maxBias = -Double.MAX_VALUE; var minScale = 9.0
        var raw = 0.0
        val trace = System.getenv("WAYTRACE")?.let { f.name.contains(it) } == true
        var gpsTurn = 0.0; var magTurn = 0.0; var lastTrace = 0.0
        for (p in lines) when (p[0]) {
            "S", "SF", "SO" -> {
                if (!started) continue
                val t = p[2].toLong()
                val heading = p[4].toDouble() + (p.getOrNull(11)?.toDoubleOrNull() ?: 0.0)
                val outdoors = lastGoodGps > 0 && t - lastGoodGps < 5_000_000_000L
                ekf.step(p[3].toDouble(), heading, biasNoiseDeg = if (outdoors) 1.5 else 0.8)
                raw += p[3].toDouble()
                moved()
                minBias = minOf(minBias, ekf.biasDeg); maxBias = maxOf(maxBias, ekf.biasDeg); minScale = minOf(minScale, ekf.scale)
            }
            "G" -> {
                val zx = p[6].toDouble(); val zy = p[7].toDouble(); val acc = p[5].toDouble()
                if (!started) { ekf.reset(zx, zy, acc * acc); started = true; moved(); continue }
                val bx = ekf.x; val by = ekf.y; val b0 = ekf.biasDeg
                val r = ekf.gps(zx, zy, acc)
                gpsTurn += WayMath.angleDiff(b0, ekf.biasDeg)
                if (trace && raw - lastTrace >= 20) {
                    println("    %4.0f m  bias %5.0f°  scale %.2f  off %5.1f m  σpos %.1f  σbias %.1f°  by GPS %+5.0f°  by compass %+5.0f°"
                        .format(raw, ekf.biasDeg, ekf.scale, hypot(zx - bx, zy - by), ekf.posSigma, ekf.biasSigmaDeg, gpsTurn, magTurn))
                    lastTrace = raw; gpsTurn = 0.0; magTurn = 0.0
                }
                if (r == PdrEkf.Gps.RESET) resets++
                if (r != PdrEkf.Gps.REJECTED && acc <= 15) lastGoodGps = p[2].toLong()
                if (repair && trail.isNotEmpty() && hypot(ekf.x - bx, ekf.y - by) >= 3.0) WayMath.rubberBand(trail, good, ekf.x - bx, ekf.y - by)
                moved()
                if (r == PdrEkf.Gps.ACCEPTED && ekf.lastAgreed) good = trail.size - 1
            }
            "M" -> if (started && ekf.biasSigmaDeg > 3) {
                val b0 = ekf.biasDeg
                ekf.heading(WayMath.angleDiff(p[4].toDouble() + ekf.biasDeg, p[3].toDouble()), 15.0)
                magTurn += WayMath.angleDiff(b0, ekf.biasDeg)
            }
        }
        val pts = trail.map { it.x to it.y }
        val offs = pts.map { off(it.first, it.second) }
        var len = 0.0
        for (i in 1 until pts.size) len += hypot(pts[i].first - pts[i - 1].first, pts[i].second - pts[i - 1].second)
        var maxJump = 0.0
        for (i in 1 until pts.size) maxJump = maxOf(maxJump, hypot(pts[i].first - pts[i - 1].first, pts[i].second - pts[i - 1].second))
        println("=== ${f.name}: ${"%.0f".format(raw)} m of steps, trail ${"%.0f".format(len)} m, off GPS mean ${"%.1f".format(offs.average())} m " +
            "max ${"%.1f".format(offs.max())} m, biggest jump ${"%.1f".format(maxJump)} m, bias ${"%.0f".format(minBias)}..${"%.0f".format(maxBias)}°, " +
            "min scale ${"%.2f".format(minScale)}, resets $resets")
        if (abs(maxBias - minBias) > 360) println("    (bias wrapped)")
    }
}
