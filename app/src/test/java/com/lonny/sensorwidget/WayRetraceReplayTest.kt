package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Developer tool: on a recorded walk (WAYLOG=way-*.csv), what the way back would be if it were asked for at any moment
 * (every ~25 m), with and without [WayMath.trimRetrace]. Uses the GNSS track, so it does not depend on the heading.
 * Skipped when WAYLOG is not set.
 */
class WayRetraceReplayTest {
    @Test fun replay() {
        val rows = File(System.getenv("WAYLOG") ?: return).readLines().map { it.split(',') }
        val t0 = rows.first()[1].toLong()
        val fixes = rows.filter { it[0] == "GR" && it[5].toDouble() <= 15 }
        val la0 = fixes.first()[3].toDouble(); val lo0 = fixes.first()[4].toDouble()
        val trail = ArrayList<WPt>(); var walked = 0.0; var next = 25.0
        for (r in fixes) {
            val x = (r[4].toDouble() - lo0) * 111320 * cos(Math.toRadians(la0)); val y = (r[3].toDouble() - la0) * 110540
            val d = trail.lastOrNull()?.let { hypot(x - it.x, y - it.y) } ?: 99.0
            if (d < 1) continue
            if (trail.isNotEmpty()) walked += d
            trail += WPt(x, y, 0, r[2].toLong())
            if (walked < next) continue
            next += 25
            val k = WayMath.trimRetrace(trail)
            println("%5.0f s walked %5.0f m, start %4.0f m away: backtrack %5.0f m, trimmed %s".format((r[2].toLong() - t0) / 1e9, walked, hypot(x, y),
                WayMath.length(WayMath.backtrack(trail)), if (k.size == trail.size) "-" else "%.0f m".format(WayMath.length(WayMath.backtrack(k)))))
        }
    }
}
