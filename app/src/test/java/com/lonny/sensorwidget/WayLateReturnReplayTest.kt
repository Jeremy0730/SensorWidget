package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Developer tool: the way back of a recorded walk without GPS (WAYLOG=way-*.csv), followed again from the RETURN line
 * by the same rules as WayService (retrace trimming, holding the position on the route, noticing the wrong way).
 * WAYNOTRIM=1 plans the route untrimmed, to test the wrong-way detection alone. Prints where the walk ends relative to
 * the start, against where the app had it. Skipped when WAYLOG is not set.
 */
class WayLateReturnReplayTest {
    @Test fun replay() {
        val rows = File(System.getenv("WAYLOG") ?: return).readLines().map { it.split(',') }
        val ret = rows.indexOfFirst { it[0] == "RETURN" }; if (ret < 0) return
        val t0 = rows.first()[1].toLong()
        // WAYLATER=deg: as if the way back were walked hours later, the heading having drifted by that much.
        val later = System.getenv("WAYLATER")?.toDoubleOrNull()
        val isStep = setOf("S", "SF", "SO")
        val trail = ArrayList<WPt>().apply { add(WPt(0.0, 0.0, 0, 0)) }
        for (r in rows.subList(0, ret)) if (r[0] in isStep) {
            val x = r[6].toDouble(); val y = r[7].toDouble()
            if (hypot(x - trail.last().x, y - trail.last().y) >= 1) trail += WPt(x, y, 0, r[2].toLong() / 1_000_000)
        }
        val ekf = PdrEkf(trail.last().x, trail.last().y)
        ekf.setBias(rows.subList(0, ret).last { it[0] in isStep }[5].toDouble(), 10.0)
        val back = arrayListOf(trail.last())
        var route: List<RPt> = emptyList(); var direct = false
        fun plan(snap: List<WPt>, fromWalk: Boolean, at: String) {
            val k = if (!fromWalk && System.getenv("WAYNOTRIM") == "1") snap else WayMath.trimRetrace(snap, WayMath.PDR_DRIFT)
            if (fromWalk && k.size == snap.size) { direct = true; println("  $at straight to the start"); return }
            route = WayMath.backtrack(k)
            println("  $at route %.0f m of %.0f m".format(WayMath.length(route), WayMath.length(WayMath.backtrack(snap))))
        }
        plan(trail, false, "at the start:")
        var m = RouteMatcher(route); val away = AwayWatch(); var arrivedAt = -1.0
        for (r in rows.subList(ret, rows.size)) when (r[0]) {
            "M" -> if (later == null) ekf.heading(WayMath.angleDiff(r[4].toDouble() + ekf.biasDeg, r[3].toDouble()), 15.0)
            in isStep -> {
                val len = r[3].toDouble(); val raw = r[4].toDouble() + r[11].toDouble() + (later ?: 0.0); val t = (r[2].toLong() - t0) / 1e9
                ekf.step(len, raw, biasNoiseDeg = 0.8)
                val bearing = raw + ekf.biasDeg
                if (!direct) {
                    if (m.step(len, raw) is MatchEvent.Matched) m.point().first.let { ekf.position(it.x, it.y, 1.0) }
                    if (m.lost == 0.0) {
                        val opposed = later == null && away.offer(len, bearing, m.point().second)
                        if (later == null && (away.against > AwayWatch.INDOORS_M || m.wayPast)) {
                            plan(trail + back, true, "%.0f s, position (%.0f, %.0f):".format(t, ekf.x, ekf.y)); m = RouteMatcher(route); away.clear()
                        } else if (!opposed && !m.missedTurn) {
                            m.point().first.let { ekf.position(it.x, it.y, 1.5 + 0.05 * m.sinceAnchor) }
                            val leg = m.point().second
                            if (m.straight && leg != null && m.sinceAnchor > 2 && m.progress().toNext > 3)
                                WayMath.angleDiff(bearing, leg).let { if (abs(it) < 30) ekf.heading(it, 8.0) }
                        }
                        if (m.arrived && arrivedAt < 0) { arrivedAt = t; println("  %.0f s arrived".format(t)) }
                    }
                }
                if (hypot(ekf.x - back.last().x, ekf.y - back.last().y) >= 1) back += WPt(ekf.x, ekf.y, 0, r[2].toLong() / 1_000_000)
            }
        }
        val a = rows.last { it[0] in isStep }
        println("  end: %.0f m from the start (app: %.0f m), %.0f m left on the route".format(hypot(ekf.x, ekf.y), hypot(a[6].toDouble(), a[7].toDouble()), m.progress().remaining))
    }
}
