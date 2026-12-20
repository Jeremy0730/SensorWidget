package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dev tool: is the walking direction (not just its axis) recoverable from acceleration alone, whatever the grip?
 * WAYLOG = a way-*.csv; WAYPHASES = "name:from-to,..." (s). For every step: [StepDirection] over the last ~2 s,
 * compared with the GNSS course. The replayed attitude frame is not north-up, so what matters is that the offset
 * (course − direction) stays the same: a sign error shows as a second cluster 180° away. Skipped without WAYLOG.
 */
class WayAxisReplayTest {
    @Test fun replay() {
        val path = System.getenv("WAYLOG") ?: return
        val phases = (System.getenv("WAYPHASES") ?: "all:0-99999").split(',').map { s ->
            val (n, r) = s.split(':'); val (a, b) = r.split('-'); Triple(n, a.toDouble(), b.toDouble())
        }
        val rows = File(path).readLines().map { it.split(',') }
        val t0 = rows.first()[1].toLong()
        fun T(ns: Long) = (ns - t0) / 1e9
        val gps = rows.filter { it[0] == "GR" && it[7] != "NaN" && it[8] != "NaN" && it[8].toDouble() > 0.9 && it[5].toDouble() <= 15 }
            .map { T(it[2].toLong()) to it[7].toDouble() }
        fun course(t: Double): Double? {
            val near = gps.filter { abs(it.first - t) <= 1.5 }
            if (near.size < 2) return null
            val c = WayMath.bearing(near.sumOf { sin(Math.toRadians(it.second)) }, near.sumOf { cos(Math.toRadians(it.second)) })
            // Straight walking only: the course must be steady over ±3 s.
            val wide = gps.filter { abs(it.first - t) <= 3 }
            return if (wide.all { abs(WayMath.angleDiff(c, it.second)) < 15 }) c else null
        }

        val att = GyroAttitude()
        val m = FloatArray(9)
        val attHist = AttitudeHistory()
        val dir = StepDirection()
        val res = ArrayList<Triple<Double, Double, Double>>() // t, offset, quality
        for (r in rows) when (r[0]) {
            "Q" -> att.reference(floatArrayOf(r[3].toFloat(), r[4].toFloat(), r[5].toFloat(), r[6].toFloat()), r[2].toLong())
            "W" -> {
                val g0 = att.gaps
                att.gyro(r[2].toLong(), r[3].toDouble(), r[4].toDouble(), r[5].toDouble())
                if (att.gaps != g0) println("  gap at %.1f s: %.2f s, %.0f°".format(T(r[2].toLong()), att.lastGapS, att.lastGapDeg))
                if (att.ready) { att.matrix(m); attHist.add(r[2].toLong(), m) }
            }
            "A" -> if (r.size > 8) {
                val t = r[2].toLong()
                val rm = attHist.at(t) ?: continue
                val lx = r[6].toDouble(); val ly = r[7].toDouble(); val lz = r[8].toDouble()
                dir.add(t, rm[0] * lx + rm[1] * ly + rm[2] * lz, rm[3] * lx + rm[4] * ly + rm[5] * lz, rm[6] * lx + rm[7] * ly + rm[8] * lz)
            }
            "S", "SF", "SO" -> {
                val t = r[2].toLong()
                dir.step(t)
                val d = dir.estimate(t) ?: continue
                val c = course(T(t)) ?: continue
                res += Triple(T(t), WayMath.angleDiff(d.bearing, c), d.quality)
            }
        }
        println("=== ${File(path).name}")
        // Offset per minute (median of good steps): a jump is the attitude frame turning, not the grip.
        println("  per minute: " + res.filter { it.third >= 0.3 }.groupBy { (it.first / 60).toInt() }.toSortedMap().map { (k, v) ->
            val o = v.map { it.second }.sorted(); "%d:%+.0f".format(k * 60, o[o.size / 2]) }.joinToString(" "))
        for ((name, a, b) in phases) {
            val sel = res.filter { it.first in a..b }
            if (sel.size < 20) { println("  $name: too few (${sel.size})"); continue }
            for (minQ in listOf(0.0, 0.3, 0.5)) {
                val s = sel.filter { it.third >= minQ }
                if (s.size < 10) continue
                // Mode of the offset (10° bins), then the share within ±45° of it and within ±45° of it + 180°.
                val bins = IntArray(36); s.forEach { bins[(((it.second % 360) + 360) % 360 / 10).toInt() % 36]++ }
                val mode = (0 until 36).maxBy { k -> (-1..1).sumOf { bins[(k + it + 36) % 36] } } * 10.0 + 5
                val near = s.count { abs(WayMath.angleDiff(mode, it.second)) <= 45 }
                val flip = s.count { abs(WayMath.angleDiff(mode + 180, it.second)) <= 45 }
                val err = s.filter { abs(WayMath.angleDiff(mode, it.second)) <= 45 }.map { abs(WayMath.angleDiff(mode, it.second)) }.sorted()
                println("  %-8s q≥%.1f mode %+4.0f°: %4d steps, right way %5.1f%%, reversed %5.1f%%, other %4.1f%%; |err| p50 %.0f° p90 %.0f°".format(
                    name, minQ, WayMath.angleDiff(0.0, mode), s.size, 100.0 * near / s.size, 100.0 * flip / s.size, 100.0 * (s.size - near - flip) / s.size,
                    err.getOrElse(err.size / 2) { 0.0 }, err.getOrElse(err.size * 9 / 10) { 0.0 }))
            }
        }
    }
}
