package com.lonny.sensorwidget

import kotlin.math.abs

/**
 * Junction-sequence guidance for the way back (pure, unit-tested).
 *
 * Dead reckoning loses absolute position quickly indoors (a 10° heading error is 17 m sideways after 100 m), and the
 * recorded trail carries an error of its own, so comparing "where I am" with "where the route is" fails exactly when
 * guidance is needed. Turns, on the other hand, are measured very well: a corner takes a few seconds, far too short
 * for the gyro to drift. So the way back is followed as a sequence of legs and junctions ("32 m, right, 15 m, lift
 * down 2"): each turn the walker makes is matched to the next junction by angle and distance, and progress snaps to
 * that junction. Errors then only build up within one leg instead of over the whole walk.
 */

/** A turn the walker made: [angle] degrees (+ = right), at [atDist] metres walked, [since] metres ago. */
data class LiveTurn(val angle: Double, val atDist: Double, val since: Double)

/**
 * Detects turns from the walking bearing of each step. Only bearing *changes* between straight stretches are used,
 * so a constant heading error, or one that drifts slowly, does not matter.
 *
 * Each step's bearing is first averaged with the previous one: in real walks the phone sways left and right with
 * alternate steps (±8° is common), so one gait cycle (two steps) is the shortest stretch whose direction means much.
 *
 * A turn starts when a step leaves the current straight direction by more than [leaveDeg]. It ends once [settle]
 * steps in a row agree within [straightTol] again; if the new direction is at least [minTurn] from the old one, that
 * is a turn, otherwise (sidestepping a car, a wobble) the old line simply carries on.
 */
class TurnDetector(
    private val minTurn: Double = 35.0,
    private val leaveDeg: Double = 20.0,
    private val settle: Int = 3,
    private val straightTol: Double = 15.0,
) {
    private val bs = ArrayDeque<Double>()
    private val ls = ArrayDeque<Double>()
    private var last = Double.NaN
    private var prevRaw = Double.NaN
    private var ref: Double? = null
    private var candStart = -1.0
    /** Metres walked so far. */
    var dist = 0.0; private set
    /** Walking straight along an established direction (not in or just out of a turn). */
    val straight get() = ref != null && candStart < 0 && settled()
    /** Left the straight line and not settled yet: a turn may be under way. */
    val turning get() = candStart >= 0

    /** The bearing frame changed (e.g. re-aligned): forget the reference direction, keep the distance. */
    fun reset() { bs.clear(); ls.clear(); last = Double.NaN; prevRaw = Double.NaN; ref = null; candStart = -1.0 }

    private fun settled() = bs.size == settle && bs.max() - bs.min() <= straightTol

    fun step(len: Double, bearing: Double): LiveTurn? {
        // Gait-cycle average of this step and the previous one.
        val cycle = if (prevRaw.isNaN()) bearing else prevRaw + WayMath.angleDiff(prevRaw, bearing) / 2
        prevRaw = bearing
        // Unwrap so that bearings can be averaged and subtracted across north.
        val b = if (last.isNaN()) cycle else last + WayMath.angleDiff(last, cycle)
        last = b
        val before = dist
        dist += len
        bs.addLast(b); ls.addLast(len)
        while (bs.size > settle) { bs.removeFirst(); ls.removeFirst() }
        val isSettled = settled()
        val mean = bs.average()
        val r = ref
        if (r == null) { if (isSettled) ref = mean; return null }
        if (candStart < 0) {
            if (abs(b - r) > leaveDeg) { candStart = before; return null }
            if (isSettled) ref = r + 0.3 * (mean - r) // follow gentle curves and slow drift
            return null
        }
        if (!isSettled) return null
        val angle = mean - r
        val start = candStart
        candStart = -1.0
        ref = mean
        if (abs(angle) < minTurn) return null
        // The corner lies between where the walker left the old line and where the new straight stretch began.
        val windowStart = dist - ls.sum()
        val at = (start + maxOf(start, windowStart)) / 2
        return LiveTurn(angle, at, dist - at)
    }
}

/** What a step or event did to the matcher. */
sealed class MatchEvent {
    /** A live turn matched route vertex [vertex]; progress snapped there. */
    data class Matched(val vertex: Int, val turn: LiveTurn) : MatchEvent()
    /** A clear turn that is not on the route here. */
    data class Unmatched(val turn: LiveTurn) : MatchEvent()
}

/**
 * Follows [route] (as from [WayMath.backtrack] or [WayMath.shortest], starting where the walker is) by distance walked
 * and by matching turns to junctions. Position along the route is [anchorCum] (a confirmed point) plus metres walked
 * since. It never runs past the next significant junction (a real turn or floor change) until that is confirmed,
 * so the instruction for it stays up until the walker actually turns there.
 */
class RouteMatcher(private val route: List<RPt>) {
    private val n = route.size
    /** Horizontal distance along the route to vertex i. */
    private val cum = DoubleArray(n)
    /** Signed turn at inner vertex i (0 where the floor changes around it). */
    private val ang = DoubleArray(n)
    private val detector = TurnDetector()

    private var anchorIdx = 0
    private var anchorCum = 0.0
    private var walked = 0.0
    /** Metres walked since an unmatched turn; 0 while on the route. */
    var lost = 0.0; private set
    /**
     * Step-length correction learned from confirmed junctions: real leg length (as recorded) over measured. Relative
     * to the recording, which used the same step model, so it also absorbs what the two walks have in common.
     */
    var scale = 1.0; private set
    /** True once a confirmed junction leg was reliable enough to update [scale]. */
    var scaleLearned = false; private set
    val straight get() = detector.straight

    init {
        for (i in 1 until n) cum[i] = cum[i - 1] + if (route[i].floor == route[i - 1].floor) WayMath.dist(route[i - 1], route[i]) else 0.0
        for (i in 1 until n - 1) {
            val a = route[i - 1]; val b = route[i]; val c = route[i + 1]
            if (a.floor != b.floor || b.floor != c.floor || WayMath.dist(a, b) < 0.3 || WayMath.dist(b, c) < 0.3) continue
            ang[i] = WayMath.angleDiff(WayMath.bearing(b.x - a.x, b.y - a.y), WayMath.bearing(c.x - b.x, c.y - b.y))
        }
        // Spikes: two sharp opposite turns a few metres apart (a GPS jump or a reset in the recorded trail; nobody walks
        // back a few metres and then forward again). Count them as the small turn they add up to.
        for (i in 1 until n - 2) {
            if (abs(ang[i]) > 100 && abs(ang[i + 1]) > 100 && ang[i] * ang[i + 1] < 0 && cum[i + 1] - cum[i] < SPIKE_M) {
                ang[i] = WayMath.angleDiff(0.0, ang[i] + ang[i + 1]); ang[i + 1] = 0.0
            }
        }
    }

    private fun floorChangeAt(i: Int) = i in 1 until n && route[i].floor != route[i - 1].floor
    private fun significant(i: Int) = abs(ang[i]) >= SIG_TURN || floorChangeAt(i)

    /** The next junction after the anchor that must be confirmed before progress may pass it (or the end). */
    private fun nextGate(): Int {
        for (i in anchorIdx + 1 until n) if (significant(i)) return i
        return n - 1
    }

    /** Where the walker is along the route (metres), held at the next unconfirmed junction. */
    val pos get() = if (n < 2) 0.0 else minOf(anchorCum + walked, cum[nextGate()])

    /** Metres beyond the next junction the walker has gone without turning there (0 if not past it). */
    val overshoot get() = if (n < 2 || lost > 0) 0.0 else (anchorCum + walked - cum[nextGate()]).coerceAtLeast(0.0)

    /** The walker went well past a real turn without making it. */
    val missedTurn: Boolean get() {
        // Not while a turn is being made: it is only recognised a few steps after it began.
        if (n < 2 || lost > 0 || detector.turning) return false
        val g = nextGate()
        if (g == n - 1 && !significant(g)) return false
        val expected = cum[g] - anchorCum
        return overshoot > 10 + 0.3 * expected
    }

    /** So far past an unmade turn that the walker is clearly not following this route. */
    val wayPast: Boolean get() = missedTurn && overshoot > 30 + 0.3 * (cum[nextGate()] - anchorCum)

    /** Index of the vertex the walker is heading to. */
    private fun segAt(p: Double): Int {
        val g = nextGate()
        for (i in anchorIdx + 1..g) if (cum[i] > p + 1e-6 || i == g) return i
        return g
    }

    fun progress(): Progress {
        if (n < 2) return Progress(maxOf(0, n - 1), lost, 0.0, 0.0)
        val p = pos
        val seg = segAt(p)
        return Progress(seg, lost, (cum[seg] - p).coerceAtLeast(0.0), (cum[n - 1] - p).coerceAtLeast(0.0))
    }

    /** Point on the route at the current position and the bearing of the leg there (null at a floor change / end). */
    fun point(): Pair<RPt, Double?> {
        if (n < 2) return (route.firstOrNull() ?: RPt(0.0, 0.0, 0)) to null
        val p = pos
        val s = segAt(p)
        val a = route[s - 1]; val b = route[s]
        if (a.floor != b.floor) return b to null
        val len = cum[s] - cum[s - 1]
        val t = if (len > 1e-6) ((p - cum[s - 1]) / len).coerceIn(0.0, 1.0) else 1.0
        val pt = RPt(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.floor)
        return pt to if (len > 1e-6) WayMath.bearing(b.x - a.x, b.y - a.y) else null
    }

    /** Metres from the last confirmed junction (how much along-route error can have built up). */
    val sinceAnchor get() = walked

    /**
     * On the last leg and (nearly) at its end. No junction confirms the end, so the tolerance grows with the distance
     * walked since the last one.
     */
    val arrived: Boolean get() {
        if (n < 2 || lost > 0) return false
        val tol = ARRIVE_M + 0.1 * walked
        val g = nextGate()
        // A turn just before the end may not be recognised before the walker gets there: it does not hold them up.
        val reach = if (g == n - 1 || cum[n - 1] - cum[g] < END_TURN_M) anchorCum + walked else pos
        return cum[n - 1] - reach < tol
    }

    /**
     * One step of [len] metres along walking bearing [bearing] (any frame, as long as it is consistent between
     * steps: no filter corrections in it).
     */
    fun step(len: Double, bearing: Double): MatchEvent? {
        walked += len * scale
        if (lost > 0) lost += len * scale
        val t = detector.step(len, bearing) ?: return null
        return onTurn(t)
    }

    private fun onTurn(t: LiveTurn): MatchEvent? {
        val walkedAtTurn = walked - t.since
        val floor = route[anchorIdx].floor
        var best: Triple<Int, Int, Double>? = null // first vertex, last vertex, score
        var skipped = 0.0
        var j = anchorIdx + 1
        while (j < n - 1) {
            if (floorChangeAt(j) || route[j].floor != floor) break
            val expected = cum[j] - anchorCum
            if (expected > walkedAtTurn * 1.5 + 15) break
            // A corner can be split into several vertices close together: try runs of them as one turn.
            var m = j; var sum = 0.0
            while (m < n - 1 && !floorChangeAt(m) && cum[m] - cum[j] <= COMPOUND_M) {
                sum += ang[m]
                val at = (cum[j] + cum[m]) / 2 - anchorCum
                val dErr = (walkedAtTurn - at) / (2.0 + 0.15 * at)
                val aDiff = WayMath.angleDiff(sum, t.angle)
                if (abs(aDiff) <= 40 && abs(dErr) <= 3.0) {
                    val score = dErr * dErr + (aDiff / 20) * (aDiff / 20) + skipped
                    if (score <= MAX_SCORE && (best == null || score < best.third)) best = Triple(j, m, score)
                }
                m++
            }
            if (abs(ang[j]) >= SIG_TURN) skipped += SKIP_PENALTY
            j++
        }
        val b = best
        if (b == null) {
            // Setting off: people often take a few steps, then turn to face the way back. Not a junction.
            if (anchorIdx == 0 && walkedAtTurn < START_GRACE_M && lost == 0.0) { walked = t.since; return null }
            if (abs(t.angle) < LOST_TURN) return null
            if (lost == 0.0) lost = t.since.coerceAtLeast(0.1)
            return MatchEvent.Unmatched(t)
        }
        val at = (cum[b.first] + cum[b.second]) / 2
        // Learn the step-length ratio, but only from legs long enough to say something whose length fitted well: a
        // match that was only just within the gate may be the wrong junction, and would teach a wrong scale.
        val leg = at - anchorCum
        val fit = (walkedAtTurn - leg) / (2.0 + 0.15 * leg)
        // A turn is placed to within a couple of metres, so short legs say little: weight by length.
        if (leg >= 15 && walkedAtTurn > 1 && abs(fit) < 1.0) {
            scale = (scale + 0.3 * minOf(1.0, leg / 60) * (scale * leg / walkedAtTurn - scale)).coerceIn(0.75, 1.3)
            scaleLearned = true
        }
        anchorIdx = b.second; anchorCum = at; walked = t.since
        lost = 0.0
        return MatchEvent.Matched(b.second, t)
    }

    /**
     * The walker is now on [floor] (lift, stairs, or a manual change): jump to where the route arrives on that floor.
     * Returns false if the route does not go there next.
     */
    fun floorChanged(floor: Int): Boolean {
        for (i in anchorIdx + 1 until n) {
            if (floorChangeAt(i) && route[i].floor == floor) {
                anchorIdx = i; anchorCum = cum[i]; walked = 0.0; lost = 0.0
                detector.reset()
                return true
            }
        }
        return false
    }

    /** The walker is known to be at (x, y) on [floor] (a confirmed landmark, or good GPS): re-anchor there. */
    fun relocate(x: Double, y: Double, floor: Int) {
        if (n < 2) return
        var bestI = -1; var bestD = Double.MAX_VALUE; var bestC = 0.0
        for (i in maxOf(1, anchorIdx) until n) {
            val a = route[i - 1]; val b = route[i]
            if (a.floor != floor || b.floor != floor) continue
            val d = WayMath.pointSegDist(x, y, a, b)
            if (d < bestD - 0.01) {
                val (t, len) = WayMath.project(x, y, a, b)
                bestD = d; bestI = i; bestC = cum[i - 1] + t * len
            }
        }
        if (bestI < 0) return
        anchorIdx = bestI - 1; anchorCum = bestC; walked = 0.0; lost = 0.0
    }

    /** The bearing frame changed: start the turn detector afresh. */
    fun resetHeading() = detector.reset()

    companion object {
        /** A vertex turning at least this much must be confirmed by a real turn. */
        const val SIG_TURN = 45.0
        /** An unmatched live turn of at least this much means the walker left the route. */
        const val LOST_TURN = 50.0
        const val COMPOUND_M = 6.0
        const val SKIP_PENALTY = 2.0
        const val ARRIVE_M = 2.0
        const val START_GRACE_M = 8.0
        const val SPIKE_M = 10.0
        const val END_TURN_M = 6.0
        /** Squared-σ score above which a candidate junction is not believed (e.g. it would skip several real turns). */
        const val MAX_SCORE = 9.0
    }
}

/**
 * Notices a walker going the opposite way to the route (pure, unit-tested). Holding the position on the route is only
 * right while they follow it: recorded on a way back planned in the wrong direction, it pinned the position to one
 * spot for 150 m while the walker went home.
 */
class AwayWatch {
    /** Metres walked in a row against the route. */
    var against = 0.0; private set

    /** One step; [leg] is the bearing of the route here (null: a floor change). True if the step goes against it. */
    fun offer(len: Double, bearing: Double, leg: Double?): Boolean {
        val opposed = leg != null && abs(WayMath.angleDiff(leg, bearing)) > 110
        against = if (opposed) against + len else 0.0
        return opposed
    }

    fun clear() { against = 0.0 }

    companion object {
        /** Farther than this against the route is a choice, not the walker still turning round. */
        const val INDOORS_M = 12.0
        const val OUTDOORS_M = 20.0
    }
}
