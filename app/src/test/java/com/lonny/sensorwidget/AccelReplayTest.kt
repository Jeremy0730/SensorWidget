package com.lonny.sensorwidget

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Developer tool: replays acceleration logs pulled from the phone through [AccelFusion] and prints the result next to
 * what the phone recorded. Skipped unless ACCELLOG points at a log file or a folder of them:
 *   ACCELLOG=path ./gradlew testDebugUnitTest --tests '*AccelReplayTest*' -i
 */
class AccelReplayTest {
    @Test fun replay() {
        val path = System.getenv("ACCELLOG")
        assumeTrue(path != null)
        val root = File(path!!)
        val files = if (root.isDirectory) root.listFiles { f -> f.name.endsWith(".csv") }!!.sorted() else listOf(root)
        for (f in files) {
            val p = AccelLog.read(f)
            println("=== ${f.name}  ${p.cfg.label}${if (p.rollout) " rollout" else ""}  acc ${p.acc.n}  gyro ${p.gyro.n}  fixes ${p.fixes.size}")
            p.lines.filter { it.startsWith("GPSRES") || it.startsWith("FUSE") || it.startsWith("NOFUSE") }.forEach { println("  phone: $it") }
            for (ro in listOf(false, true)) {
                var why = ""
                val r = AccelFusion.solve(p.acc, p.gyro, p.fixes, p.launch, p.cfg, ro) { why = it }
                if (r == null) { println("  replay(rollout=$ro): no fusion: $why"); continue }
                println("  replay(rollout=$ro): %.2f s  %.0f m  lag %.2f s  drift %.2f m/s  rms %.2f  fixes %d  peak %.2f g".format(
                    r.seconds, r.meters, r.lag, r.drift, r.rms, r.fixes, r.peakG))
                r.splits.forEach { println("      %-6s %6.2f s  %5.0f km/h  %5.0f m".format(it.name, it.seconds, it.kmh, it.meters)) }
            }
            // GNSS speeds relative to the launch, to eyeball static hold and lag.
            println("  fixes (t from launch, km/h): " + p.fixes.filter { it.t >= p.launch - 2_000_000_000L }
                .joinToString(" ") { "%.2f:%.1f".format((it.t - p.launch) / 1e9, it.speed * 3.6) })
        }
    }
}
