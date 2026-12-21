package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class WayMatchTest {
    private data class Step(val len: Double, val bearing: Double)

    /** Dense trail along straight legs between corners, 1 m apart. */
    private fun dense(corners: List<Pair<Double, Double>>, floor: Int = 0): List<WPt> {
        val out = ArrayList<WPt>(); out += WPt(corners[0].first, corners[0].second, floor, 0)
        for (i in 1 until corners.size) {
            val (ax, ay) = corners[i - 1]; val (bx, by) = corners[i]
            val n = hypot(bx - ax, by - ay).toInt().coerceAtLeast(1)
            for (k in 1..n) out += WPt(ax + (bx - ax) * k / n, ay + (by - ay) * k / n, floor, out.size.toLong())
        }
        return out
    }

    /**
     * The steps of someone really walking along [corners] (0.7 m steps, a short pivot step half-way round each
     * corner), as the phone measures them: lengths × [scale], bearings + [offset] + [driftPerStep] × step, + noise.
     */
    private fun walk(corners: List<Pair<Double, Double>>, scale: Double = 1.0, offset: Double = 0.0,
                     driftPerStep: Double = 0.0, noise: Double = 0.0, seed: Long = 1): List<Step> {
        val rnd = Random(seed)
        val truth = ArrayList<Step>()
        var prev: Double? = null
        for (i in 1 until corners.size) {
            val (ax, ay) = corners[i - 1]; val (bx, by) = corners[i]
            val b = WayMath.bearing(bx - ax, by - ay)
            var d = hypot(bx - ax, by - ay)
            prev?.let { p -> truth += Step(0.4, p + WayMath.angleDiff(p, b) / 2); d -= 0.4 }
            val n = (d / 0.7).toInt()
            repeat(n) { truth += Step(0.7, b) }
            if (d - n * 0.7 > 0.05) truth += Step(d - n * 0.7, b)
            prev = b
        }
        return truth.mapIndexed { i, s -> Step(s.len * scale, s.bearing + offset + driftPerStep * i + rnd.nextGaussian() * noise) }
    }

    private fun turns(steps: List<Step>): List<LiveTurn> {
        val d = TurnDetector()
        return steps.mapNotNull { d.step(it.len, it.bearing) }
    }

    @Test fun detectsARightTurnWhereItHappens() {
        val t = turns(walk(listOf(0.0 to 0.0, 0.0 to 10.0, 10.0 to 10.0)))
        assertEquals(1, t.size)
        assertEquals(90.0, t[0].angle, 3.0)
        assertEquals(10.0, t[0].atDist, 1.5)
    }

    @Test fun noTurnsFromWobbleOrSidestep() {
        val straight = walk(listOf(0.0 to 0.0, 0.0 to 40.0), noise = 5.0)
        assertTrue(turns(straight).isEmpty())
        // Two steps 30° off the line (round a parked car), then back on it.
        val dodge = straight.mapIndexed { i, s -> if (i == 20 || i == 21) s.copy(bearing = s.bearing + 30) else s }
        assertTrue(turns(dodge).isEmpty())
    }

    @Test fun turnAcrossNorthAndLeftTurns() {
        val t = turns(walk(listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 10.0, 0.0 to 10.0))) // east, left to north, left to west
        assertEquals(listOf(-90.0, -90.0), t.map { Math.round(it.angle).toDouble() })
    }

    /** Car park walk: there and back with several turns. */
    private val carPark = listOf(0.0 to 0.0, 0.0 to 30.0, 25.0 to 30.0, 25.0 to 55.0, -10.0 to 55.0, -10.0 to 70.0)

    @Test fun followsTheWayBackDespiteBadHeadingAndStepLength() {
        val route = WayMath.backtrack(dense(carPark))
        val m = RouteMatcher(route)
        // Back along the true path, measured with 15% long steps, a 25° heading error and 0.15°/step gyro drift.
        val steps = walk(carPark.reversed(), scale = 1.15, offset = 25.0, driftPerStep = 0.15, noise = 4.0)
        val matched = ArrayList<Int>()
        var dx = 0.0; var dy = 0.0 // what plain dead reckoning would say (from the route's start)
        for (s in steps) {
            (m.step(s.len, s.bearing) as? MatchEvent.Matched)?.let { matched += it.vertex }
            dx += s.len * sin(Math.toRadians(s.bearing)); dy += s.len * cos(Math.toRadians(s.bearing))
        }
        val corners = route.indices.filter { it in 1 until route.size - 1 }
        assertEquals(corners, matched)
        assertEquals(0.0, m.lost, 0.0)
        assertTrue("arrived", m.arrived)
        val (end, _) = m.point()
        assertTrue("matched end ${end.x},${end.y}", hypot(end.x, end.y) < 3)
        // The same steps without junction matching end up far from the start.
        val dr = hypot(route[0].x + dx, route[0].y + dy)
        assertTrue("dead reckoning off by $dr m", dr > 15)
    }

    @Test fun robustOverManyBadWalks() {
        val route = WayMath.backtrack(dense(carPark))
        val rnd = Random(42)
        var ok = 0
        val runs = 50
        repeat(runs) { r ->
            val m = RouteMatcher(route)
            val steps = walk(carPark.reversed(), scale = 0.82 + rnd.nextDouble() * 0.4, offset = rnd.nextDouble() * 360,
                driftPerStep = (rnd.nextDouble() - 0.5) * 0.6, noise = 6.0, seed = r.toLong())
            val ev = steps.mapNotNull { m.step(it.len, it.bearing) }
            if (m.arrived && m.lost == 0.0) ok++
            else println("FAIL run $r: lost=${m.lost} prog=${m.progress()} ev=${ev.map { when (it) { is MatchEvent.Matched -> "M${it.vertex}(${it.turn.angle.toInt()}@${it.turn.atDist.toInt()})"; is MatchEvent.Unmatched -> "U(${it.turn.angle.toInt()}@${it.turn.atDist.toInt()})" } }}")
        }
        println("junction matching: $ok / $runs walks arrived")
        assertTrue("$ok / $runs", ok >= runs * 0.9)
    }

    @Test fun cornerSplitIntoTwoVerticesIsOneTurn() {
        // A rounded corner: two 45° bends 2 m apart.
        val route = listOf(RPt(0.0, 0.0, 0), RPt(0.0, 20.0, 0), RPt(1.414, 21.414, 0), RPt(3.414, 21.414, 0), RPt(23.0, 21.414, 0))
        val m = RouteMatcher(route)
        val ev = walk(listOf(0.0 to 0.0, 0.0 to 21.0, 23.0 to 21.0), scale = 0.9).mapNotNull { m.step(it.len, it.bearing) }
        assertEquals(listOf(2), ev.map { (it as MatchEvent.Matched).vertex })
        assertTrue(m.arrived)
    }

    @Test fun wrongTurnIsReported() {
        val route = WayMath.backtrack(dense(listOf(0.0 to 0.0, 0.0 to 40.0))) // straight back, 40 m
        val m = RouteMatcher(route)
        // Turns left after 15 m where the route goes straight on.
        val ev = walk(listOf(0.0 to 40.0, 0.0 to 25.0, 15.0 to 25.0)).mapNotNull { m.step(it.len, it.bearing) }
        assertTrue(ev.single() is MatchEvent.Unmatched)
        assertTrue(m.lost > 10)
        assertFalse(m.arrived)
    }

    @Test fun holdsAtAMissedTurn() {
        val route = WayMath.backtrack(dense(listOf(0.0 to 0.0, 0.0 to 20.0, 20.0 to 20.0)))
        val m = RouteMatcher(route)
        // The way back: 20 m west then left (south). The walker keeps going west for 40 m.
        walk(listOf(20.0 to 20.0, -20.0 to 20.0)).forEach { m.step(it.len, it.bearing) }
        assertTrue(m.missedTurn)
        val p = m.progress()
        assertEquals(1, p.seg); assertEquals(0.0, p.toNext, 0.01) // still waiting at the junction
    }

    @Test fun floorChangeJumpsToTheLift() {
        val a = dense(listOf(0.0 to 0.0, 0.0 to 10.0), floor = 0)
        val b = listOf(WPt(0.0, 10.0, -2, 100, FloorVia.LIFT)) + dense(listOf(0.0 to 10.0, 15.0 to 10.0), floor = -2).drop(1)
        val route = WayMath.backtrack(a + b)
        val m = RouteMatcher(route)
        walk(listOf(15.0 to 10.0, 0.0 to 10.0), scale = 1.3).forEach { m.step(it.len, it.bearing) }
        assertEquals(0.0, m.progress().toNext, 0.01) // held at the lift
        assertTrue(m.floorChanged(0))
        assertFalse(m.floorChanged(5))
        walk(listOf(0.0 to 10.0, 0.0 to 0.0)).forEach { m.step(it.len, it.bearing) }
        assertTrue(m.arrived)
    }

    @Test fun turningRoundAtTheStartIsNotAWrongTurn() {
        val route = WayMath.backtrack(dense(listOf(0.0 to 0.0, 0.0 to 30.0, 20.0 to 30.0)))
        val m = RouteMatcher(route)
        // Three steps the wrong way (east), turn round, then the way back.
        val wrong = walk(listOf(20.0 to 30.0, 23.0 to 30.0))
        val back = walk(listOf(23.0 to 30.0, 0.0 to 30.0, 0.0 to 0.0))
        val ev = (wrong + back).mapNotNull { m.step(it.len, it.bearing) }
        assertTrue(ev.none { it is MatchEvent.Unmatched })
        assertEquals(0.0, m.lost, 0.0)
        assertTrue(m.arrived)
    }

    @Test fun relocateSnapsOntoTheRoute() {
        val route = WayMath.backtrack(dense(listOf(0.0 to 0.0, 0.0 to 30.0)))
        val m = RouteMatcher(route)
        m.relocate(1.0, 10.0, 0)
        assertEquals(10.0, m.progress().remaining, 0.01)
    }

    @Test
    fun awayWatchCountsOnlyWalkingAgainstTheRoute() {
        val w = AwayWatch()
        repeat(20) { assertTrue(!w.offer(0.7, 40.0, 0.0)) } // heading error, or a side street
        assertEquals(0.0, w.against, 1e-9)
        repeat(20) { assertTrue(w.offer(0.7, 200.0, 10.0)) }
        assertTrue(w.against > AwayWatch.INDOORS_M)
        w.offer(0.7, 10.0, 10.0)
        assertEquals(0.0, w.against, 1e-9)
    }
}
