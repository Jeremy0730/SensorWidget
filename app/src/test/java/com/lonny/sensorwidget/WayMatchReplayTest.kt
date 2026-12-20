package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Developer tool: junction matching on real recorded walks (WAYLOGS=folder of way-*.csv). Skipped when not set.
 *
 * The route is built exactly as the app builds it (backtrack of the recorded trail). The way back is the walker's own
 * recorded steps in reverse, turned round 180°: real sensor data (grip changes, filled steps, wobble) for the turn
 * detector, without anyone having to walk. Prints, per log, which route junctions were confirmed, any turn that did
 * not fit the route, and whether the walker would have been told "arrived".
 */
class WayMatchReplayTest {
    private data class Step(val len: Double, val raw: Double, val x: Double, val y: Double)

    @Test fun replayAll() {
        val dir = System.getenv("WAYLOGS") ?: return
        File(dir).listFiles { f -> f.name.startsWith("way-") && f.name.endsWith(".csv") }!!.sorted().forEach { replay(it) }
    }

    private fun replay(f: File) {
        val steps = ArrayList<Step>()
        var floor = 0
        val trail = ArrayList<WPt>()
        var returned = false
        f.forEachLine { line ->
            val p = line.split(',')
            when (p[0]) {
                "RETURN" -> returned = true
                "F" -> if (!returned) floor += p[2].toInt()
                "S", "SF", "SO" -> if (!returned) {
                    val s = Step(p[3].toDouble(), p[4].toDouble() + (p.getOrNull(11)?.toDoubleOrNull() ?: 0.0), p[6].toDouble(), p[7].toDouble())
                    steps += s
                    val last = trail.lastOrNull()
                    if (last == null || hypot(s.x - last.x, s.y - last.y) >= 1.0 || last.floor != floor)
                        trail += WPt(s.x, s.y, floor, trail.size.toLong(), if (last != null && last.floor != floor) FloorVia.LIFT else FloorVia.WALK)
                }
            }
        }
        if (steps.size < 20) { println("${f.name}: only ${steps.size} steps, skipped"); return }
        val route = WayMath.backtrack(trail)
        val m = RouteMatcher(route)
        val sig = (1 until route.size - 1).filter { i ->
            val a = route[i - 1]; val b = route[i]; val c = route[i + 1]
            abs(WayMath.angleDiff(WayMath.bearing(b.x - a.x, b.y - a.y), WayMath.bearing(c.x - b.x, c.y - b.y))) >= RouteMatcher.SIG_TURN
        }
        val events = ArrayList<String>()
        var walked = 0.0
        var missedAt: Double? = null
        for (s in steps.asReversed()) {
            walked += s.len
            when (val e = m.step(s.len, s.raw + 180)) {
                is MatchEvent.Matched -> events += "✓v${e.vertex}(${e.turn.angle.toInt()}°@${e.turn.atDist.toInt()}m)"
                is MatchEvent.Unmatched -> events += "✗(${e.turn.angle.toInt()}°@${e.turn.atDist.toInt()}m)"
                null -> {}
            }
            if (m.missedTurn && missedAt == null) missedAt = walked
        }
        if (System.getenv("WAYDEBUG")?.let { f.name.contains(it) } == true) {
            var c = 0.0
            for (i in 1 until route.size) {
                c += WayMath.dist(route[i - 1], route[i])
                val ang = if (i < route.size - 1) WayMath.angleDiff(WayMath.bearing(route[i].x - route[i - 1].x, route[i].y - route[i - 1].y),
                    WayMath.bearing(route[i + 1].x - route[i].x, route[i + 1].y - route[i].y)) else 0.0
                println("    v$i at ${"%.1f".format(c)} m  turn ${ang.toInt()}°")
            }
            val d = TurnDetector(); var w = 0.0
            for (s in steps.asReversed()) { w += s.len; d.step(s.len, s.raw + 180)?.let { println("    live turn ${it.angle.toInt()}° at ${"%.1f".format(it.atDist)} m (raw dist)") } }
            println("    raw step total ${"%.1f".format(w)} m")
        }
        val matched = events.count { it.startsWith("✓") }
        println("=== ${f.name}: ${steps.size} steps, ${"%.0f".format(WayMath.length(route))} m route, ${route.size} vertices, " +
            "${sig.size} real turns (≥45°) at ${sig}")
        println("    events: ${events.joinToString(" ")}")
        println("    matched $matched, unmatched ${events.size - matched}, lost ${"%.1f".format(m.lost)} m, scale ${"%.2f".format(m.scale)}, " +
            "remaining ${"%.1f".format(m.progress().remaining)} m, arrived ${m.arrived}" + (missedAt?.let { ", missed-turn warning at ${it.toInt()} m" } ?: ""))
    }
}
