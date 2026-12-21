package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class WayMathTest {
    private fun walk(vararg xy: Pair<Double, Double>, floor: Int = 0) = xy.mapIndexed { i, (x, y) -> WPt(x, y, floor, i.toLong()) }

    /** Dense points along straight legs between corners, 1 m apart. */
    private fun dense(corners: List<Pair<Double, Double>>, floor: Int = 0, t0: Long = 0): List<WPt> {
        val out = ArrayList<WPt>(); out += WPt(corners[0].first, corners[0].second, floor, t0)
        for (i in 1 until corners.size) {
            val (ax, ay) = corners[i - 1]; val (bx, by) = corners[i]
            val n = hypot(bx - ax, by - ay).toInt().coerceAtLeast(1)
            for (k in 1..n) out += WPt(ax + (bx - ax) * k / n, ay + (by - ay) * k / n, floor, t0 + out.size)
        }
        return out
    }

    @Test fun bearingsAndTurns() {
        assertEquals(0.0, WayMath.bearing(0.0, 1.0), 1e-9)
        assertEquals(90.0, WayMath.bearing(1.0, 0.0), 1e-9)
        assertEquals(Turn.RIGHT, WayMath.turnFor(0.0, 90.0))
        assertEquals(Turn.LEFT, WayMath.turnFor(0.0, 270.0))
        assertEquals(Turn.STRAIGHT, WayMath.turnFor(350.0, 10.0))
        assertEquals(Turn.UTURN, WayMath.turnFor(0.0, 180.0))
        val (x, y) = WayMath.rotate(0.0, 10.0, 90.0) // north rotated clockwise 90° = east
        assertEquals(10.0, x, 1e-9); assertEquals(0.0, y, 1e-9)
    }

    @Test fun backtrackReversesAndTurnsAreMirrored() {
        // Walk north 20 m, then turn right (east) 15 m.
        val trail = dense(listOf(0.0 to 0.0, 0.0 to 20.0, 15.0 to 20.0))
        val r = WayMath.backtrack(trail)
        assertEquals(3, r.size)
        assertEquals(15.0, r.first().x, 1e-6); assertEquals(0.0, r.last().x, 1e-6); assertEquals(0.0, r.last().y, 1e-6)
        val ins = WayMath.instructions(r)
        assertEquals(listOf(Turn.LEFT), ins.map { it.turn }) // going back: west, then turn left to head south
    }

    @Test fun floorChangeIsReversed() {
        val a = dense(listOf(0.0 to 0.0, 0.0 to 10.0), floor = 0)
        val b = listOf(WPt(0.0, 10.0, -2, 100, FloorVia.LIFT)) + dense(listOf(0.0 to 10.0, 10.0 to 10.0), floor = -2, t0 = 101).drop(1)
        val r = WayMath.backtrack(a + b)
        val ins = WayMath.instructions(r)
        val f = ins.single { it.floorDelta != 0 }
        assertEquals(2, f.floorDelta); assertEquals(FloorVia.LIFT, f.via)
    }

    @Test fun shortestUsesTheCrossing() {
        // A loop: north 30, east 30, south 30, west 25 (ends 5 m east of the start, next to the first leg's base),
        // then a long detour away; the shortest way back should be much shorter than backtracking.
        val trail = dense(listOf(0.0 to 0.0, 0.0 to 30.0, 30.0 to 30.0, 30.0 to 0.0, 3.0 to 0.0, 3.0 to -40.0))
        val back = WayMath.backtrack(trail)
        val short = WayMath.shortest(trail, 3.0, -40.0, 0)
        assertTrue("shortest ${WayMath.length(short)} < backtrack ${WayMath.length(back)}", WayMath.length(short) < 50)
        assertTrue(WayMath.length(back) > 140)
        assertEquals(0.0, hypot(short.last().x, short.last().y), 1e-6)
    }

    /** Out A(0,0) → B(0,100) → C(80,100), then [until]. */
    private fun outAndBack(until: List<Pair<Double, Double>>) = dense(listOf(0.0 to 0.0, 0.0 to 100.0, 80.0 to 100.0) + until)

    @Test fun askingLateOnTheWayBackDoesNotLeadToTheTurningPoint() {
        // Turned round at C, nearly at B again when asking for the way back; the return pass is recorded 5 m aside.
        val trail = outAndBack(listOf(80.0 to 95.0, 12.0 to 95.0))
        assertTrue("untrimmed goes to C", WayMath.backtrack(trail).any { it.x > 75 })
        val r = WayMath.backtrack(WayMath.trimRetrace(trail))
        assertTrue("route $r", r.all { it.x < 20 })
        assertEquals(112.0, WayMath.length(r), 5.0)
        assertEquals(0.0, hypot(r.last().x, r.last().y), 1e-6)
        // Already past B, on the first leg: only the rest of it is left.
        val past = WayMath.backtrack(WayMath.trimRetrace(outAndBack(listOf(80.0 to 95.0, 5.0 to 95.0, 5.0 to 40.0))))
        assertEquals(40.0, WayMath.length(past), 5.0)
        // The return pass measured 6 % short.
        val short = WayMath.trimRetrace(outAndBack(listOf(80.0 to 97.0, 14.0 to 97.0)))
        assertTrue(WayMath.backtrack(short).all { it.x < 25 })
    }

    @Test fun aLoopBeforeComingBackIsDroppedToo() {
        // Round a block and back down the first leg, 40 m from the start: home is 40 m, not round the block again.
        val trail = dense(listOf(0.0 to 0.0, 0.0 to 100.0, 60.0 to 100.0, 60.0 to 70.0, 0.0 to 70.0, 0.0 to 40.0))
        assertEquals(40.0, WayMath.length(WayMath.backtrack(WayMath.trimRetrace(trail))), 4.0)
    }

    @Test fun onlyARealRetraceIsTrimmed() {
        fun kept(vararg c: Pair<Double, Double>) = dense(c.toList()).let { assertEquals(it.size, WayMath.trimRetrace(it).size) }
        kept(0.0 to 0.0, 0.0 to 100.0)                                                  // straight on
        kept(0.0 to 0.0, 0.0 to 100.0, 80.0 to 100.0)                                   // at the far end
        kept(0.0 to 0.0, 0.0 to 100.0, 80.0 to 100.0, 80.0 to 40.0, 0.0 to 40.0)        // round a block, back on the first leg
        kept(0.0 to 0.0, 0.0 to 100.0, 60.0 to 100.0, 60.0 to 50.0, -40.0 to 50.0)      // crossing the first leg
        kept(0.0 to 0.0, 0.0 to 100.0, 60.0 to 100.0, 60.0 to 50.0, -4.0 to 50.0)       // just at the crossing
        kept(0.0 to 0.0, 0.0 to 100.0, 60.0 to 100.0, 60.0 to 20.0, 0.0 to 20.0, 0.0 to 70.0) // a second lap, same way round
        kept(0.0 to 0.0, 0.0 to 60.0, 16.0 to 60.0, 16.0 to 5.0)                        // the next car-park aisle, 16 m over
        // Same spot, other floor: not the same place.
        val up = dense(listOf(0.0 to 0.0, 0.0 to 50.0)); val down = dense(listOf(0.0 to 50.0, 0.0 to 5.0), floor = 1, t0 = 100)
        assertEquals((up + down).size, WayMath.trimRetrace(up + down).size)
    }

    @Test fun driftingPassesOfOneCorridorAreRecognised() {
        // No GPS: 250 m on, the way back is recorded 16 m beside the way out.
        val trail = dense(listOf(0.0 to 0.0, 0.0 to 250.0, 16.0 to 250.0, 16.0 to 130.0))
        assertEquals(trail.size, WayMath.trimRetrace(trail).size) // with GPS that is another street
        assertEquals(130.0, WayMath.length(WayMath.backtrack(WayMath.trimRetrace(trail, WayMath.PDR_DRIFT))), 6.0)
        // Hours later the heading has drifted anywhere: nothing is concluded from it.
        val late = trail.mapIndexed { i, p -> if (i > 260) p.copy(t = p.t + 2 * 3_600_000L) else p }
        assertEquals(late.size, WayMath.trimRetrace(late, WayMath.PDR_DRIFT).size)
        // The next aisle over, or crossing the old way, still is not a retrace.
        for (c in listOf(
            listOf(0.0 to 0.0, 0.0 to 60.0, 16.0 to 60.0, 16.0 to 5.0),
            listOf(0.0 to 0.0, 0.0 to 100.0, 60.0 to 100.0, 60.0 to 50.0, -4.0 to 50.0),
        )) dense(c).let { assertEquals(it.size, WayMath.trimRetrace(it, WayMath.PDR_DRIFT).size) }
    }

    @Test fun simplifyKeepsCorners() {
        val pts = dense(listOf(0.0 to 0.0, 0.0 to 20.0, 20.0 to 20.0)).map { RPt(it.x + if (it.t % 2 == 0L) 0.3 else -0.3, it.y, 0) }
        val s = WayMath.simplify(pts, 1.0)
        assertTrue(s.size in 3..5)
    }

    @Test fun liftHeightWithBias() {
        // 1 s at +1 m/s², 6 s cruise at 1 m/s, 1 s at -1 m/s² → 7 m up; add a constant 0.05 m/s² sensor bias.
        val dt = 0.02
        val a = DoubleArray(500) { i ->
            val t = i * dt
            (when { t < 1.0 -> 1.0; t < 7.0 -> 0.0; t < 8.0 -> -1.0; else -> 0.0 }) + 0.05
        }
        val h = WayMath.liftHeight(a, dt)
        assertTrue("h=$h", abs(h - 7.0) < 0.5)
        assertEquals(2, WayMath.floorsFor(h))
        assertEquals(0, WayMath.floorsFor(1.0))
        assertEquals(-1, WayMath.floorsFor(-3.0))
    }

    @Test fun progressAlongRoute() {
        val route = listOf(RPt(0.0, 0.0, 0), RPt(0.0, 20.0, 0), RPt(20.0, 20.0, 0))
        val p = WayNav.progress(route, 1.0, 15.0, 0, 1)
        assertEquals(1, p.seg); assertEquals(1.0, p.offRoute, 1e-6); assertEquals(5.0, p.toNext, 1e-6); assertEquals(25.0, p.remaining, 1e-6)
        val q = WayNav.progress(route, 10.0, 21.0, 0, p.seg)
        assertEquals(2, q.seg); assertEquals(10.0, q.remaining, 1e-6)
    }

    @Test fun progressAcrossFloors() {
        val route = listOf(RPt(0.0, 0.0, -1), RPt(0.0, 10.0, -1), RPt(0.0, 10.0, 0, FloorVia.LIFT), RPt(10.0, 10.0, 0))
        val before = WayNav.progress(route, 0.0, 5.0, -1, 1)
        assertEquals(1, before.seg); assertEquals(5.0, before.toNext, 1e-6)
        val after = WayNav.progress(route, 2.0, 10.0, 0, before.seg) // took the lift
        assertEquals(3, after.seg); assertEquals(8.0, after.toNext, 1e-6)
    }

    @Test fun aimLooksAheadAroundCorners() {
        val route = listOf(RPt(0.0, 0.0, 0), RPt(0.0, 20.0, 0), RPt(20.0, 20.0, 0), RPt(20.0, 20.0, 1, FloorVia.LIFT))
        // 2 m before the corner, 4 m ahead = 2 m past the corner on the next leg.
        val p = WayNav.progress(route, 0.0, 18.0, 0, 1)
        val a = WayNav.aim(route, 0.0, 18.0, 0, p)!!
        assertEquals(2.0, a.x, 1e-6); assertEquals(20.0, a.y, 1e-6)
        // Near the end of the floor: stops at the floor-change point.
        val q = WayNav.progress(route, 19.0, 20.0, 0, 2)
        val b = WayNav.aim(route, 19.0, 20.0, 0, q)!!
        assertEquals(20.0, b.x, 1e-6)
    }

    @Test fun gridLearnsAxisAndSnaps() {
        val g = GridHeading()
        assertEquals(null, g.snap(10.0)) // nothing learned yet
        // Corridors at 30° / 120° / 210° with a little noise.
        listOf(31.0, 29.0, 122.0, 118.0, 211.0, 300.5, 28.0, 32.0).forEach { g.add(it, 5.0) }
        assertEquals(30.0, g.axis()!!, 1.0)
        assertEquals(-5.0, g.snap(35.0)!!, 1.0)   // 35° → pulled back to 30°
        assertEquals(4.0, g.snap(116.0)!!, 1.0)   // 116° → 120°
        assertEquals(null, g.snap(75.0))          // diagonal: leave alone
    }

    @Test fun calibrationHelpers() {
        assertEquals(0.415 * 1.75, WayCalib.typicalStep(WayCalib.kForHeight(175)), 1e-6)
        assertEquals(0.5, WayCalib.kFromWalk(20.0, 40.0)!!, 1e-9)
        assertEquals(null, WayCalib.kFromWalk(20.0, 2.0))
        // From (0,0) the walker thinks they went 20 m north but the landmark is 20 m north-east-ish: drift ≈ +10°.
        val t = WayMath.rotate(0.0, 20.0, 10.0)
        assertEquals(10.0, WayCalib.headingFix(0.0, 0.0, 0.0, 20.0, t.first, t.second)!!, 1e-6)
        assertEquals(null, WayCalib.headingFix(0.0, 0.0, 0.0, 3.0, 1.0, 3.0)) // too short to tell
        assertEquals(2.5, WayCalib.closurePercent(5.0, 200.0), 1e-9)
    }

    @Test fun stepLengthClamped() {
        assertEquals(0.48 * Math.pow(4.0, 0.25), WayMath.stepLength(0.48, 2.0, -2.0), 1e-9)
        assertEquals(0.3, WayMath.stepLength(0.48, 0.0, 0.0), 1e-9)
    }

    @Test fun rubberBandStretchesInsteadOfJumping() {
        // 20 m east; GPS then says the end is really 10 m further north. The start was right.
        val trail = dense(listOf(0.0 to 0.0, 20.0 to 0.0)).toMutableList()
        val frac = WayMath.rubberBand(trail, 0, 0.0, 10.0)
        assertEquals(0.0, trail.first().y, 1e-9)
        assertEquals(5.0, trail[10].y, 1e-6)
        assertEquals(10.0, trail.last().y, 1e-6)
        assertEquals(20.0, trail.last().x, 1e-9)
        // No step along the trail is longer than the original spacing plus its share of the correction.
        for (i in 1 until trail.size) assertTrue(hypot(trail[i].x - trail[i - 1].x, trail[i].y - trail[i - 1].y) < 1.2)
        assertEquals(0.5, frac(trail[10].t), 1e-6)
    }

    @Test fun rubberBandOnlyMovesPointsAfterTheGoodOne() {
        val trail = dense(listOf(0.0 to 0.0, 20.0 to 0.0)).toMutableList()
        WayMath.rubberBand(trail, 10, 0.0, -4.0)
        assertTrue((0..10).all { trail[it].y == 0.0 })
        assertEquals(-4.0, trail.last().y, 1e-6)
        // Nothing to stretch when the good point is the last one.
        val before = trail.toList()
        WayMath.rubberBand(trail, trail.size - 1, 5.0, 5.0)
        assertEquals(before, trail)
    }
}
