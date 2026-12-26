package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class WifiFingerprintTest {

    private fun aps(vararg pairs: Pair<String, Int>) = pairs.map { WifiAp.of(it.first, it.second) }

    private fun fp(x: Double, y: Double, floor: Int, vararg pairs: Pair<String, Int>) =
        WifiFp(x, y, floor, 0L, aps(*pairs))

    @Test fun identicalFingerprintsScoreNearOne() {
        val a = aps("aa:aa:aa:aa:aa:01" to -50, "aa:aa:aa:aa:aa:02" to -60, "aa:aa:aa:aa:aa:03" to -70)
        val s = WifiMatch.score(a, a)
        assertEquals(3, s.shared)
        assertEquals(1.0, s.jaccard, 1e-9)
        assertEquals(0.0, s.l1, 1e-9)
        assertTrue("confidence ${s.confidence}", s.confidence >= 0.88)
    }

    @Test fun smallRssiNoiseStillMatches() {
        val a = aps("b1" to -45, "b2" to -55, "b3" to -65, "b4" to -72)
        val b = aps("b1" to -48, "b2" to -52, "b3" to -68, "b4" to -70)
        val s = WifiMatch.score(a, b)
        assertEquals(4, s.shared)
        assertTrue("l1 ${s.l1}", s.l1 < 5)
        assertTrue("confidence ${s.confidence}", s.confidence >= WifiMatch.MIN_CONFIDENCE)
    }

    @Test fun disjointSetsHaveZeroConfidence() {
        val a = aps("a1" to -50, "a2" to -60, "a3" to -70)
        val b = aps("b1" to -50, "b2" to -60, "b3" to -70)
        val s = WifiMatch.score(a, b)
        assertEquals(0, s.shared)
        assertEquals(0.0, s.confidence, 1e-9)
    }

    @Test fun oneSharedApIsNotEnough() {
        val a = aps("x" to -50, "a2" to -60, "a3" to -70)
        val b = aps("x" to -52, "b2" to -60, "b3" to -70)
        val s = WifiMatch.score(a, b)
        assertEquals(1, s.shared)
        val hit = WifiMatch.findBest(a, listOf(fp(0.0, 0.0, 0, "x" to -52, "b2" to -60, "b3" to -70)), 0.0, 0.0, 0)
        assertNull(hit)
    }

    @Test fun rejectsDistantCorridorWithOnlyWeakOverlap() {
        // Same building, different wing: one shared AP, otherwise unrelated.
        val live = aps("lobby" to -80, "shopA" to -55, "shopB" to -60, "shopC" to -65)
        val far = fp(40.0, 0.0, 0, "lobby" to -82, "other1" to -50, "other2" to -55, "other3" to -58)
        assertNull(WifiMatch.findBest(live, listOf(far), 0.0, 0.0, 0))
    }

    @Test fun findsNearestMatchingAnchor() {
        val live = aps("c1" to -48, "c2" to -58, "c3" to -68, "c4" to -75)
        val near = fp(5.0, 2.0, 0, "c1" to -50, "c2" to -55, "c3" to -70, "c4" to -72)
        val mid = fp(12.0, 0.0, 0, "c1" to -60, "c2" to -65, "c3" to -78, "d9" to -50)
        val hit = WifiMatch.findBest(live, listOf(mid, near), 0.0, 0.0, 0)
        assertNotNull(hit)
        assertEquals(1, hit!!.index)
        assertTrue(hit.score.confidence >= WifiMatch.MIN_CONFIDENCE)
    }

    @Test fun ignoresOtherFloors() {
        val live = aps("c1" to -50, "c2" to -60, "c3" to -70)
        val other = fp(1.0, 1.0, 1, "c1" to -50, "c2" to -60, "c3" to -70)
        assertNull(WifiMatch.findBest(live, listOf(other), 0.0, 0.0, 0))
    }

    @Test fun softDistanceGateBlocksFarMatchUnlessVeryConfident() {
        val live = aps("c1" to -50, "c2" to -55, "c3" to -60, "c4" to -65)
        // Same APs but EKF is 25 m away: soft gate needs confidence ≥ 0.88.
        val far = fp(25.0, 0.0, 0, "c1" to -62, "c2" to -68, "c3" to -72, "c4" to -78)
        // Noisy enough that confidence should clear MIN but not the soft-distance bar.
        val hit = WifiMatch.findBest(live, listOf(far), 0.0, 0.0, 0)
        // Either rejected entirely, or if accepted must be within hard max — never a silent far lock.
        if (hit != null) {
            assertTrue(hypot(hit.fp.x, hit.fp.y) <= WifiMatch.MAX_HARD_M)
            assertTrue(hit.score.confidence >= 0.88 || hypot(hit.fp.x, hit.fp.y) <= WifiMatch.MAX_SOFT_M)
        }
    }

    @Test fun hardDistanceGateRejectsAbsurdJumps() {
        val live = aps("c1" to -50, "c2" to -55, "c3" to -60, "c4" to -65)
        val absurd = fp(80.0, 0.0, 0, "c1" to -50, "c2" to -55, "c3" to -60, "c4" to -65)
        assertNull(WifiMatch.findBest(live, listOf(absurd), 0.0, 0.0, 0))
    }

    @Test fun compactKeepsStrongestUniqueBssids() {
        val many = (1..20).map { WifiAp.of("aa:aa:aa:aa:aa:%02x".format(it), -40 - it) } +
            listOf(WifiAp.of("aa:aa:aa:aa:aa:01", -90)) // weaker duplicate
        val c = WifiMatch.compact(many, limit = 8)
        assertEquals(8, c.size)
        assertEquals(8, c.map { it.bssid }.toSet().size)
        assertEquals(-41, c.first().rssi)
    }

    @Test fun sigmaTightensWithConfidence() {
        assertTrue(WifiMatch.sigma(0.95) < WifiMatch.sigma(0.75))
        assertTrue(WifiMatch.sigma(1.0) >= 2.0)
        assertTrue(WifiMatch.sigma(0.0) <= 12.0)
    }

    /** Wi‑Fi match feeds a bounded EKF correction that shrinks indoor drift without a hard snap. */
    @Test fun wifiAnchorCorrectsEkfDrift() {
        val ekf = PdrEkf()
        // Walk east with a heading bias so dead reckoning drifts north of truth.
        repeat(80) { ekf.step(0.7, 90.0 + 15.0) } // thinks ~NE
        val trueX = 80 * 0.7; val trueY = 0.0
        val err0 = hypot(ekf.x - trueX, ekf.y - trueY)
        assertTrue("pre-match error $err0", err0 > 8)

        val live = aps("a" to -50, "b" to -58, "c" to -66, "d" to -72)
        val anchor = fp(trueX, trueY, 0, "a" to -51, "b" to -57, "c" to -67, "d" to -70)
        val hit = WifiMatch.findBest(live, listOf(anchor), ekf.x, ekf.y, 0)
        assertNotNull(hit)
        val ok = ekf.positionBounded(hit!!.fp.x, hit.fp.y, WifiMatch.sigma(hit.score.confidence))
        assertTrue(ok)
        val err1 = hypot(ekf.x - trueX, ekf.y - trueY)
        assertTrue("post-match error $err1 (was $err0)", err1 < err0 * 0.5)
        // Not a hard reset onto the anchor (bounded / soft pull).
        assertTrue(hypot(ekf.x - trueX, ekf.y - trueY) > 0.05 || ekf.posSigma > 0.5)
    }

    @Test fun positionBoundedRejectsHugeInnovation() {
        val ekf = PdrEkf()
        repeat(10) { ekf.step(1.0, 0.0) } // ~10 m north
        assertTrue(!ekf.positionBounded(200.0, 0.0, 3.0, maxInnovM = 25.0))
        assertEquals(0.0, ekf.x, 1e-6)
        assertTrue(ekf.positionBounded(2.0, 10.0, 3.0, maxInnovM = 25.0))
    }

    @Test fun falsePositiveFromDifferentZoneRejected() {
        // Corridor A vs corridor B: different dominant APs, one weak shared beacon.
        val live = aps(
            "aa:01" to -48, "aa:02" to -52, "aa:03" to -58, "shared" to -85,
        )
        val other = fp(
            30.0, 5.0, 0,
            "bb:01" to -50, "bb:02" to -55, "bb:03" to -60, "shared" to -80,
        )
        assertNull(WifiMatch.findBest(live, listOf(other), 0.0, 0.0, 0))
    }
}
