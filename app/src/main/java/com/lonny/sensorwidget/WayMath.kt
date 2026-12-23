package com.lonny.sensorwidget

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure geometry for the find-my-way-back tool (no Android types, unit-tested).
 * Coordinates are local metres: x = east, y = north, origin = where recording started. Floors are relative
 * to the starting floor (0 = start, -1 = one level down).
 */

/** How a floor change happened; reversed in the return instructions ("take the lift down"). */
enum class FloorVia { WALK, LIFT, STAIRS, MANUAL }

/** One recorded position. [via] describes how this point's floor was reached from the previous point. */
data class WPt(val x: Double, val y: Double, val floor: Int, val t: Long, val via: FloorVia = FloorVia.WALK)

/** A route vertex; [via] is how to get from the previous vertex to this one when the floor changes. */
data class RPt(val x: Double, val y: Double, val floor: Int, val via: FloorVia = FloorVia.WALK)

enum class Turn { STRAIGHT, SLIGHT_LEFT, LEFT, SHARP_LEFT, SLIGHT_RIGHT, RIGHT, SHARP_RIGHT, UTURN }

/** What to do at a route vertex. [floorDelta] != 0 means change floor there instead of turning. */
data class Instr(val at: Int, val turn: Turn, val floorDelta: Int = 0, val via: FloorVia = FloorVia.WALK)

/**
 * The app was frozen by the system (seen on ColorOS: 130 s without a single sensor event or fix while another app was
 * in front). The hardware step counter kept counting; what it counted beyond our own steps was walked unseen (pure).
 */
object WayFreeze {
    /** A step-counter reading at sensor time [t]: its [count], and how many steps we had counted by then. */
    data class Count(val t: Long, val count: Float, val ours: Int)

    /** Steps walked unseen since [fromNs] (the start of the freeze), from [counts] in time order; 0 if unknown. */
    fun missed(counts: List<Count>, fromNs: Long): Int {
        val base = counts.lastOrNull { it.t <= fromNs } ?: return 0
        val last = counts.last()
        if (last === base) return 0
        // The counter restarts at a reboot (not during a session, but be safe).
        if (last.count < base.count) return 0
        return ((last.count - base.count).toInt() - (last.ours - base.ours)).coerceIn(0, 5000)
    }
}

/**
 * After a gap in the gyro the turn made meanwhile is taken from the system rotation vector, which a phone may restart
 * with a new heading after pausing the app (recorded on ColorOS: 65° and 90° off after two gaps, then for half an hour).
 * So a few clean compass readings afterwards say how far the heading really moved (pure, unit-tested).
 */
class GapCheck(private val need: Int = 5, private val spacingNs: Long = 900_000_000L, private val giveUpNs: Long = 60_000_000_000L) {
    private val seen = ArrayList<Double>()
    private var since = 0L; private var lastNs = 0L
    val active get() = since != 0L

    /** A gap ended at [tNs]; readings count from [delayNs] later (once the turn across the gap has been bridged). */
    fun start(tNs: Long, delayNs: Long = 0L) { since = tNs + delayNs; lastNs = 0L; seen.clear() }
    fun stop() { since = 0L; seen.clear() }

    /**
     * A clean compass reading at [tNs]: [diffDeg] is how far the heading should turn to agree with it. Returns the
     * correction once [need] readings are in (their median, 0 if within [okDeg]), else null; gives up after a minute.
     */
    fun offer(tNs: Long, diffDeg: Double, okDeg: Double = 20.0): Double? {
        if (!active || tNs < since) return null
        if (tNs - since > giveUpNs) { stop(); return null }
        if (lastNs != 0L && tNs - lastNs < spacingNs) return null
        lastNs = tNs; seen += diffDeg
        if (seen.size < need) return null
        // Median around their circular mean, so readings near ±180° do not average to 0.
        val m = Math.toDegrees(atan2(seen.sumOf { sin(Math.toRadians(it)) }, seen.sumOf { cos(Math.toRadians(it)) }))
        val med = m + seen.map { WayMath.angleDiff(m, it) }.sorted()[seen.size / 2]
        val spread = seen.count { abs(WayMath.angleDiff(med, it)) > 25 }
        // A disturbed compass: wait for cleaner readings (until giving up).
        if (spread > need / 2) { seen.clear(); return null }
        stop()
        return if (abs(med) < okDeg) 0.0 else WayMath.angleDiff(0.0, med)
    }
}

object WayMath {
    /** Drift between two passes of one street is allowed for up to this (parallel streets are farther apart). */
    private const val MAX_DRIFT_M = 17.0
    /**
     * Without GPS, how long directions walked can still be compared with each other. Recorded: a Galaxy S23 held flat
     * drifts 3° a minute (its own rotation vector too), i.e. 45° in this time; turns in sequence do not suffer from it.
     */
    const val FRESH_MS = 15 * 60_000L
    /** Dead reckoning without GPS: metres of drift per metre walked. */
    const val PDR_DRIFT = 0.06

    /** Compass bearing (degrees clockwise from north) of the vector (dx east, dy north). */
    fun bearing(dx: Double, dy: Double): Double = (Math.toDegrees(atan2(dx, dy)) + 360) % 360

    /** Signed smallest difference b - a in (-180, 180]. */
    fun angleDiff(a: Double, b: Double): Double {
        var d = (b - a) % 360
        if (d > 180) d -= 360
        if (d <= -180) d += 360
        return d
    }

    fun dist(a: RPt, b: RPt) = hypot(b.x - a.x, b.y - a.y)

    /** Rotate (x, y) by [deg] clockwise (i.e. bearings increase by deg). */
    fun rotate(x: Double, y: Double, deg: Double): Pair<Double, Double> {
        val r = Math.toRadians(deg)
        return (x * cos(r) + y * sin(r)) to (-x * sin(r) + y * cos(r))
    }

    fun turnFor(inBearing: Double, outBearing: Double): Turn {
        val d = angleDiff(inBearing, outBearing) // + = clockwise = right
        val a = abs(d)
        return when {
            a < 30 -> Turn.STRAIGHT
            a > 155 -> Turn.UTURN
            d > 0 -> if (a < 60) Turn.SLIGHT_RIGHT else if (a < 120) Turn.RIGHT else Turn.SHARP_RIGHT
            else -> if (a < 60) Turn.SLIGHT_LEFT else if (a < 120) Turn.LEFT else Turn.SHARP_LEFT
        }
    }

    /** Douglas–Peucker on one floor's polyline. */
    fun simplify(pts: List<RPt>, eps: Double): List<RPt> {
        if (pts.size < 3) return pts
        val keep = BooleanArray(pts.size); keep[0] = true; keep[pts.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>(); stack.addLast(0 to pts.size - 1)
        while (stack.isNotEmpty()) {
            val (s, e) = stack.removeLast()
            var maxD = 0.0; var idx = -1
            for (i in s + 1 until e) {
                val d = pointSegDist(pts[i].x, pts[i].y, pts[s], pts[e])
                if (d > maxD) { maxD = d; idx = i }
            }
            if (idx >= 0 && maxD > eps) { keep[idx] = true; stack.addLast(s to idx); stack.addLast(idx to e) }
        }
        return pts.filterIndexed { i, _ -> keep[i] }
    }

    /** Simplify a multi-floor route: each same-floor run separately, floor-change vertices always kept. */
    fun simplifyRoute(pts: List<RPt>, eps: Double = 2.5): List<RPt> {
        if (pts.isEmpty()) return pts
        val out = ArrayList<RPt>()
        var run = ArrayList<RPt>()
        for (p in pts) {
            if (run.isNotEmpty() && p.floor != run.last().floor) {
                out += simplify(run, eps); run = ArrayList()
            }
            run += p
        }
        out += simplify(run, eps)
        // Drop zero-length duplicates on the same floor.
        return out.filterIndexed { i, p -> i == 0 || p.floor != out[i - 1].floor || dist(p, out[i - 1]) > 0.3 }
    }

    fun pointSegDist(px: Double, py: Double, a: RPt, b: RPt): Double {
        val (t, _) = project(px, py, a, b)
        val qx = a.x + (b.x - a.x) * t; val qy = a.y + (b.y - a.y) * t
        return hypot(px - qx, py - qy)
    }

    /** Projection parameter t in [0,1] of P onto segment AB, and the segment length. */
    fun project(px: Double, py: Double, a: RPt, b: RPt): Pair<Double, Double> {
        val dx = b.x - a.x; val dy = b.y - a.y
        val len2 = dx * dx + dy * dy
        if (len2 < 1e-9) return 0.0 to 0.0
        return (((px - a.x) * dx + (py - a.y) * dy) / len2).coerceIn(0.0, 1.0) to sqrt(len2)
    }

    /**
     * The trail without what a walker already on the way back has behind them. Someone who turned round at C and only
     * asked for the way back when nearly at B again has recorded A→B→C→B: played backwards that would send them to C
     * first. If the last [retrace] metres run along an earlier stretch of the trail in the opposite direction, i.e.
     * towards the start, the rest of the way is that stretch, and everything after it is dropped, whatever lies
     * between (out and back, or a loop on the way). Crossing the old path, or walking it the same way again, does not
     * count. [tol] is how far apart two passes of one street may be recorded; without GPS ([drift] > 0) that grows by
     * [drift] metres per metre walked between the two (recorded indoors: 15-20 m apart after 290 m), and only passes
     * walked within [FRESH_MS] of now are compared: after hours in a mall neither position nor heading means much.
     */
    fun trimRetrace(trail: List<WPt>, drift: Double = 0.0, tol: Double = 8.0, retrace: Double = 20.0): List<WPt> {
        val n = trail.size
        if (n < 8) return trail
        val cum = DoubleArray(n)
        for (i in 1 until n) cum[i] = cum[i - 1] + hypot(trail[i].x - trail[i - 1].x, trail[i].y - trail[i - 1].y)
        val total = cum[n - 1]
        val end = trail[n - 1]
        fun gap(i: Int, k: Int) = if (trail[i].floor == trail[k].floor) hypot(trail[i].x - trail[k].x, trail[i].y - trail[k].y) else Double.MAX_VALUE

        fun comparable(i: Int) = drift == 0.0 || end.t - trail[i].t <= FRESH_MS
        fun apart(i: Int) = tol + minOf(drift * (total - cum[i]), MAX_DRIFT_M)
        val tail = trail.indices.last { total - cum[it] >= retrace || it == 0 }

        /** The last [retrace] metres, taken backwards, run along the trail forwards from [from]. */
        fun retraces(from: Int): Boolean {
            val ahead = (from until n).firstOrNull { cum[it] - cum[from] >= retrace } ?: return false
            val back = bearing(end.x - trail[tail].x, end.y - trail[tail].y)
            val out = bearing(trail[ahead].x - trail[from].x, trail[ahead].y - trail[from].y)
            if (abs(angleDiff(out + 180, back)) > 40) return false
            val near = apart(from)
            var all = 0; var ok = 0
            var k = n - 1
            while (k >= 0 && total - cum[k] <= retrace) {
                val s = total - cum[k] // this far back from the end ~ this far on from [from], give or take
                all++
                var q = from
                while (q < k && cum[q] - cum[from] <= s + tol / 2) {
                    if (cum[q] - cum[from] >= s - tol / 2 && gap(q, k) <= near) { ok++; break }
                    q++
                }
                k--
            }
            return ok >= 0.9 * all
        }

        var i = 0
        while (i < n && total - cum[i] >= 2 * retrace) {
            if (!comparable(i) || gap(i, n - 1) > apart(i)) { i++; continue }
            // One pass by the present position: its closest point stands for it. Earliest pass first (drops the most).
            var best = i
            while (i < n && total - cum[i] >= 2 * retrace && gap(i, n - 1) <= apart(i)) { if (gap(i, n - 1) < gap(best, n - 1)) best = i; i++ }
            if (trail[best].floor == end.floor && retraces(best)) return trail.subList(0, best + 1)
        }
        return trail
    }

    /** The trail walked backwards, simplified. The floor transition carries the reversed [FloorVia]. */
    fun backtrack(trail: List<WPt>): List<RPt> {
        if (trail.isEmpty()) return emptyList()
        val rev = ArrayList<RPt>(trail.size)
        for (i in trail.indices.reversed()) {
            val p = trail[i]
            // Going backwards, the way to reach p's floor from trail[i+1] is the way trail[i+1] was reached.
            val via = if (i + 1 < trail.size && trail[i + 1].floor != p.floor) trail[i + 1].via else FloorVia.WALK
            rev += RPt(p.x, p.y, p.floor, via)
        }
        return simplifyRoute(rev)
    }

    /**
     * Shortest way back to the start using only places already walked: the trail is resampled into nodes,
     * consecutive nodes are linked, and nodes on the same floor that come within [junction] metres of each other
     * (but far apart in time) are linked too, i.e. the places where the walk crossed itself.
     */
    fun shortest(trail: List<WPt>, fromX: Double, fromY: Double, fromFloor: Int, junction: Double = 4.0, floorCost: Double = 25.0): List<RPt> {
        val nodes = resample(trail, 2.0)
        if (nodes.size < 2) return backtrack(trail)
        val n = nodes.size
        val adj = Array(n) { ArrayList<Pair<Int, Double>>(4) }
        fun link(a: Int, b: Int, w: Double) { adj[a] += b to w; adj[b] += a to w }
        for (i in 1 until n) {
            val a = nodes[i - 1]; val b = nodes[i]
            link(i - 1, i, if (a.floor != b.floor) floorCost * abs(b.floor - a.floor) + hypot(b.x - a.x, b.y - a.y) else hypot(b.x - a.x, b.y - a.y))
        }
        // Grid hash for junction search.
        val cell = junction
        val grid = HashMap<Triple<Int, Int, Int>, MutableList<Int>>()
        for (i in 0 until n) grid.getOrPut(Triple((nodes[i].x / cell).toInt(), (nodes[i].y / cell).toInt(), nodes[i].floor)) { ArrayList() } += i
        for (i in 0 until n) {
            val p = nodes[i]; val cx = (p.x / cell).toInt(); val cy = (p.y / cell).toInt()
            for (dx in -1..1) for (dy in -1..1) {
                val list = grid[Triple(cx + dx, cy + dy, p.floor)] ?: continue
                for (j in list) {
                    if (j <= i + 5) continue // neighbours along the trail are already linked
                    val d = hypot(nodes[j].x - p.x, nodes[j].y - p.y)
                    if (d <= junction) link(i, j, d)
                }
            }
        }
        // Start the search at the nearest node on the current floor (or nearest overall).
        val src = (0 until n).filter { nodes[it].floor == fromFloor }.ifEmpty { (0 until n).toList() }
            .minByOrNull { hypot(nodes[it].x - fromX, nodes[it].y - fromY) } ?: return backtrack(trail)
        val distArr = DoubleArray(n) { Double.MAX_VALUE }; val prev = IntArray(n) { -1 }
        distArr[src] = 0.0
        val pq = PriorityQueue<Pair<Double, Int>>(compareBy { it.first }); pq += 0.0 to src
        while (pq.isNotEmpty()) {
            val (d, u) = pq.poll()!!
            if (d > distArr[u]) continue
            if (u == 0) break
            for ((v, w) in adj[u]) if (d + w < distArr[v]) { distArr[v] = d + w; prev[v] = u; pq += (d + w) to v }
        }
        if (distArr[0] == Double.MAX_VALUE) return backtrack(trail)
        val path = ArrayList<Int>(); var c = 0
        while (c != -1) { path += c; c = prev[c] }
        path.reverse() // src ... 0
        val out = ArrayList<RPt>(path.size + 1)
        out += RPt(fromX, fromY, fromFloor)
        for (k in path.indices) {
            val p = nodes[path[k]]
            val via = if (k > 0 && nodes[path[k - 1]].floor != p.floor) {
                // Moving between consecutive trail nodes a→b: reuse the recorded way, whichever direction.
                val a = path[k - 1]; val b = path[k]
                (if (b > a) nodes[b].via else nodes[a].via)
            } else FloorVia.WALK
            out += RPt(p.x, p.y, p.floor, via)
        }
        return simplifyRoute(out)
    }

    /** Points every ~[step] metres along the trail (floor changes kept exactly). */
    fun resample(trail: List<WPt>, step: Double): List<RPt> {
        if (trail.isEmpty()) return emptyList()
        val out = ArrayList<RPt>(); out += RPt(trail[0].x, trail[0].y, trail[0].floor, trail[0].via)
        var acc = 0.0
        for (i in 1 until trail.size) {
            val a = trail[i - 1]; val b = trail[i]
            if (b.floor != a.floor) { out += RPt(b.x, b.y, b.floor, b.via); acc = 0.0; continue }
            acc += hypot(b.x - a.x, b.y - a.y)
            if (acc >= step || i == trail.size - 1) { out += RPt(b.x, b.y, b.floor); acc = 0.0 }
        }
        return out
    }

    /** Turn / floor instructions at each inner vertex of a route, plus the final arrival. */
    fun instructions(route: List<RPt>): List<Instr> {
        val out = ArrayList<Instr>()
        for (i in 1 until route.size) {
            val cur = route[i]; val prev = route[i - 1]
            if (cur.floor != prev.floor) { out += Instr(i, Turn.STRAIGHT, cur.floor - prev.floor, cur.via); continue }
            if (i + 1 >= route.size) break
            val next = route[i + 1]
            if (next.floor != cur.floor) continue // floor change follows; no turn here
            // Incoming direction: from the last vertex on this floor that is not at the same spot.
            var k = i - 1
            while (k > 0 && (route[k].floor != cur.floor || dist(route[k], cur) < 0.5)) k--
            if (route[k].floor != cur.floor || dist(route[k], cur) < 0.5) continue
            val t = turnFor(bearing(cur.x - route[k].x, cur.y - route[k].y), bearing(next.x - cur.x, next.y - cur.y))
            if (t != Turn.STRAIGHT) out += Instr(i, t)
        }
        return out
    }

    /** Total horizontal length of a route from vertex [from] (plus a fixed cost per floor change is not added). */
    fun length(route: List<RPt>, from: Int = 0): Double {
        var s = 0.0
        for (i in maxOf(1, from + 1) until route.size) if (route[i].floor == route[i - 1].floor) s += dist(route[i - 1], route[i])
        return s
    }

    /**
     * Vertical displacement of a lift ride from vertical acceleration samples (m/s², up positive) at [dt] s:
     * v = ∫a dt, h = ∫v dt. The car is at rest before and after the ride (zero-velocity update), so any velocity
     * left at the end is integration drift from sensor bias; it is removed linearly over the ride, which makes
     * the result exact for a constant bias.
     */
    fun liftHeight(az: DoubleArray, dt: Double): Double {
        val n = az.size
        if (n < 2) return 0.0
        val v = DoubleArray(n)
        for (i in 1 until n) v[i] = v[i - 1] + (az[i - 1] + az[i]) / 2 * dt
        val drift = v[n - 1]
        var h = 0.0
        for (i in 1 until n) {
            val vi = v[i] - drift * i / (n - 1)
            val vp = v[i - 1] - drift * (i - 1) / (n - 1)
            h += (vp + vi) / 2 * dt
        }
        return h
    }

    /** Floors for a height change, assuming ~3.5 m per level; below 2 m counts as no change. */
    fun floorsFor(height: Double, perFloor: Double = 3.5): Int = if (abs(height) < 2.0) 0 else (height / perFloor).roundToInt().let {
        if (it == 0) (if (height > 0) 1 else -1) else it
    }

    /**
     * The filter's position was just corrected by ([dx], [dy]) (a GPS fix far from it, or a reset onto GPS). The error
     * built up gradually since [from], the last point known to be right, so instead of a straight jump the trail after
     * it is stretched: each point moves by the correction times the fraction of the path walked since [from].
     * Returns that fraction as a function of time, for things recorded along the way (landmarks).
     */
    fun rubberBand(trail: MutableList<WPt>, from: Int, dx: Double, dy: Double): (Long) -> Double {
        val last = trail.size - 1
        if (from !in 0 until last) return { 0.0 }
        var total = 0.0
        for (i in from + 1..last) total += hypot(trail[i].x - trail[i - 1].x, trail[i].y - trail[i - 1].y)
        var acc = 0.0
        val pts = ArrayList<WPt>(last - from + 1)
        for (i in from..last) pts += trail[i]
        for (i in from + 1..last) {
            acc += hypot(pts[i - from].x - pts[i - from - 1].x, pts[i - from].y - pts[i - from - 1].y)
            val f = if (total > 1e-6) acc / total else (i - from).toDouble() / (last - from)
            trail[i] = trail[i].copy(x = trail[i].x + dx * f, y = trail[i].y + dy * f)
        }
        val t0 = pts.first().t; val t1 = pts.last().t
        return { t -> if (t1 <= t0) 1.0 else ((t - t0).toDouble() / (t1 - t0)).coerceIn(0.0, 1.0) }
    }

    /** Weinberg step length: K · (a_max − a_min)^¼ of vertical acceleration within the step, clamped. */
    fun stepLength(k: Double, aMax: Double, aMin: Double): Double =
        (k * Math.pow((aMax - aMin).coerceAtLeast(0.0), 0.25)).coerceIn(0.3, 1.2)
}

/** Where the walker is along a route, and what comes next. */
data class Progress(
    val seg: Int,            // index of the vertex we are heading to
    val offRoute: Double,    // metres from the route (same floor)
    val toNext: Double,      // metres to vertex [seg]
    val remaining: Double,   // metres to the end along the route
)

object WayNav {
    /**
     * Where (x, y, floor) is along [route], looking only at vertex [hint] onward so progress never goes backwards.
     * Only legs on the walker's floor are considered, up to the next floor change.
     */
    fun progress(route: List<RPt>, x: Double, y: Double, floor: Int, hint: Int): Progress {
        if (route.size < 2) return Progress(route.size - 1, 0.0, 0.0, 0.0)
        var k = hint.coerceIn(1, route.size - 1)
        // Already changed floor (e.g. took the lift): continue from where the route arrives on this floor.
        if (route[k - 1].floor != floor) {
            val j = (k until route.size).firstOrNull { route[it].floor == floor }
            if (j != null) k = (j + 1).coerceAtMost(route.size - 1)
            if (j == route.size - 1) return Progress(j, hypot(route[j].x - x, route[j].y - y), hypot(route[j].x - x, route[j].y - y), 0.0)
        }
        var best = -1; var bestD = Double.MAX_VALUE; var bestT = 0.0; var bestLen = 0.0
        var i = k
        while (i < route.size && route[i].floor == floor && route[i - 1].floor == floor) {
            val a = route[i - 1]; val b = route[i]
            val (t, len) = WayMath.project(x, y, a, b)
            val d = WayMath.pointSegDist(x, y, a, b)
            if (d < bestD - 0.01) { bestD = d; best = i; bestT = t; bestLen = len }
            i++
        }
        if (best < 0) {
            // The next step is a floor change at vertex k-1: walk to it.
            val target = (k - 1).coerceAtLeast(1)
            val d = hypot(route[k - 1].x - x, route[k - 1].y - y)
            return Progress(target, d, d, d + WayMath.length(route, k - 1))
        }
        val toNext = bestLen * (1 - bestT)
        return Progress(best, bestD, toNext, toNext + WayMath.length(route, best))
    }

    /**
     * The leg of [route] nearest to (x, y) on [floor], anywhere along it: (index of the vertex it leads to, distance),
     * or null if no leg is on that floor.
     */
    fun nearest(route: List<RPt>, x: Double, y: Double, floor: Int): Pair<Int, Double>? {
        var best: Pair<Int, Double>? = null
        for (i in 1 until route.size) {
            if (route[i].floor != floor || route[i - 1].floor != floor) continue
            val d = WayMath.pointSegDist(x, y, route[i - 1], route[i])
            if (best == null || d < best.second) best = i to d
        }
        return best
    }

    /**
     * The point to steer towards: [ahead] metres further along the route from the walker's projection onto it,
     * staying on the current floor (a "carrot" like pure-pursuit steering, so the arrow turns smoothly into corners
     * and gently pulls the walker back when off the line). Stops at a floor change or the end.
     */
    fun aim(route: List<RPt>, x: Double, y: Double, floor: Int, p: Progress, ahead: Double = 4.0): RPt? {
        val s = p.seg
        if (s !in route.indices) return null
        if (s == 0 || route[s - 1].floor != floor || route[s].floor != floor) return route[s].takeIf { it.floor == floor }
        val a = route[s - 1]; val b = route[s]
        val (t, _) = WayMath.project(x, y, a, b)
        var cx = a.x + (b.x - a.x) * t; var cy = a.y + (b.y - a.y) * t
        var left = ahead
        var i = s
        while (i < route.size && route[i].floor == floor) {
            val d = hypot(route[i].x - cx, route[i].y - cy)
            if (d >= left) {
                val f = left / d
                return RPt(cx + (route[i].x - cx) * f, cy + (route[i].y - cy) * f, floor)
            }
            left -= d; cx = route[i].x; cy = route[i].y; i++
        }
        return RPt(cx, cy, floor)
    }
}

/**
 * Learns the building's dominant walking directions from straight walking (corridors and car-park aisles are
 * nearly always at right angles), then reports how far a heading is from the nearest one, so straight walking can
 * be "snapped" onto the grid and gyro drift removed (heuristic drift elimination).
 * Directions are folded modulo 90°: each straight step votes with weight = its length at angle 4θ, so 0°, 90°,
 * 180° and 270° all reinforce the same axis.
 */
class GridHeading(private val snapWithin: Double = 12.0, private val minLength: Double = 25.0) {
    private var c = 0.0; private var s = 0.0; private var total = 0.0

    fun add(bearing: Double, len: Double) {
        val r = Math.toRadians(4 * bearing)
        c += len * cos(r); s += len * sin(r); total += len
    }

    /** Dominant axis in [0, 90), or null until enough consistent straight walking has been seen. */
    fun axis(): Double? {
        if (total < minLength || hypot(c, s) / total < 0.55) return null
        return ((Math.toDegrees(atan2(s, c)) / 4) % 90 + 90) % 90
    }

    /** Signed correction (degrees) that moves [bearing] onto the nearest grid direction, or null if not close. */
    fun snap(bearing: Double): Double? {
        val a = axis() ?: return null
        val off = ((bearing - a) % 90 + 90) % 90 // 0..90
        val d = if (off > 45) 90 - off else -off
        return d.takeIf { abs(it) <= snapWithin }
    }

    fun state() = doubleArrayOf(c, s, total)
    fun restore(v: DoubleArray) { c = v[0]; s = v[1]; total = v[2] }
}

object WayCalib {
    /** Weinberg K so that a typical step (a_max − a_min ≈ 4 m/s²) is ≈ 0.415 × body height. */
    fun kForHeight(cm: Int): Double = (cm / 100.0 * 0.415 / Math.pow(4.0, 0.25)).coerceIn(0.35, 0.65)

    /** Typical step length for a given K. */
    fun typicalStep(k: Double) = k * Math.pow(4.0, 0.25)

    /** K from a walk of known [distance] whose steps had Σ (a_max − a_min)^¼ = [sumRoots]. */
    fun kFromWalk(distance: Double, sumRoots: Double): Double? =
        if (sumRoots < 5) null else (distance / sumRoots).takeIf { it in 0.25..0.8 }

    /**
     * Heading error revealed by a landmark: from the last known-good point A, the walker thinks they went to E but is
     * really at T. The angle E→T as seen from A is how far the heading drifted (degrees, + = clockwise); only
     * meaningful when A→T is long enough.
     */
    fun headingFix(ax: Double, ay: Double, ex: Double, ey: Double, tx: Double, ty: Double, minDist: Double = 10.0): Double? {
        if (hypot(tx - ax, ty - ay) < minDist || hypot(ex - ax, ey - ay) < minDist / 2) return null
        return WayMath.angleDiff(WayMath.bearing(ex - ax, ey - ay), WayMath.bearing(tx - ax, ty - ay)).takeIf { abs(it) <= 35 }
    }

    /** Loop-closure error as a percentage of the distance walked. */
    fun closurePercent(errorM: Double, walkedM: Double) = if (walkedM < 1) 0.0 else errorM / walkedM * 100
}
