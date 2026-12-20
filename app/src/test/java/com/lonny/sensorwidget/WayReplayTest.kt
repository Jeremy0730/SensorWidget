package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.hypot

/**
 * Developer tool: replays a recorded walk (WAYLOG=path/to/way-*.csv) through the real filter with different
 * settings and prints how far the resulting trail stays from the GPS track. Skipped when WAYLOG is not set.
 */
class WayReplayTest {
    private data class Step(val t: Long, val len: Double, val raw: Double)
    private data class Fix(val t: Long, val x: Double, val y: Double, val acc: Double)

    @Test fun replay() {
        val path = System.getenv("WAYLOG") ?: return
        val steps = ArrayList<Step>(); val fixes = ArrayList<Fix>()
        File(path).forEachLine { line ->
            val p = line.split(',')
            when (p[0]) {
                "S", "SF", "SO" -> steps += Step(p[2].toLong(), p[3].toDouble(), p[4].toDouble())
                "G" -> fixes += Fix(p[2].toLong(), p[6].toDouble(), p[7].toDouble(), p[5].toDouble())
            }
        }
        if (fixes.size < 5) return
        // Reference: GPS track smoothed over 5 fixes.
        val ref = fixes.indices.map { i -> val w = fixes.subList(maxOf(0, i - 2), minOf(fixes.size, i + 3)); w.sumOf { it.x } / w.size to w.sumOf { it.y } / w.size }
        fun distToRef(x: Double, y: Double): Double {
            var best = Double.MAX_VALUE
            for (i in 1 until ref.size) best = minOf(best, WayMath.pointSegDist(x, y, RPt(ref[i - 1].first, ref[i - 1].second, 0), RPt(ref[i].first, ref[i].second, 0)))
            return best
        }
        for (biasNoise in listOf(0.25, 0.6, 1.0, 1.5)) for (gpsFactor in listOf(1.2, 0.9, 0.7)) {
            val ekf = PdrEkf(fixes[0].x, fixes[0].y)
            var fi = 0; var sum = 0.0; var max = 0.0; var n = 0
            for (s in steps) {
                while (fi < fixes.size && fixes[fi].t <= s.t) { ekf.gps(fixes[fi].x, fixes[fi].y, fixes[fi].acc * gpsFactor / 1.2); fi++ }
                if (fi == 0) continue
                ekf.step(s.len, s.raw, biasNoiseDeg = biasNoise)
                val d = distToRef(ekf.x, ekf.y); sum += d; max = maxOf(max, d); n++
            }
            println("biasNoise=%.2f°/step gpsσ=%.1f×acc  mean off-track %.1f m  max %.1f m  final bias %.0f°  scale %.2f"
                .format(biasNoise, gpsFactor, sum / n, max, ekf.biasDeg, ekf.scale))
        }
    }
}
