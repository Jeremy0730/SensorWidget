package com.lonny.sensorwidget

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class SignalBand { B24, B5, B6, UNKNOWN }

fun bandOfMhz(freqMHz: Int): SignalBand = when {
    freqMHz <= 0 -> SignalBand.UNKNOWN
    freqMHz < 3000 -> SignalBand.B24
    freqMHz < 5925 -> SignalBand.B5
    else -> SignalBand.B6
}

enum class HeatFilter {
    CONNECTED_WIFI,
    STRONGEST_WIFI,
    SSID,
    BSSID,
    BAND_24,
    BAND_5,
    BAND_6,
    CELLULAR,
}

/** One sample at a PDR position. Wi‑Fi fields may be empty; [cellDbm] may be null. */
data class HeatSample(
    val x: Double,
    val y: Double,
    val t: Long,
    val wifi: List<HeatWifiAp> = emptyList(),
    val cellDbm: Int? = null,
    val cellType: String? = null,
    val connectedBssid: String? = null,
    val connectedSsid: String? = null,
)

data class HeatWifiAp(
    val bssid: String,
    val ssid: String,
    val rssi: Int,
    val freqMHz: Int,
) {
    val band get() = bandOfMhz(freqMHz)
}

data class HeatPoint(val x: Double, val y: Double, val dbm: Double)

data class HeatStats(
    val count: Int,
    val minDbm: Double,
    val maxDbm: Double,
    val avgDbm: Double,
    val weakX: Double,
    val weakY: Double,
    val excellent: Int,
    val good: Int,
    val fair: Int,
    val weak: Int,
)

/**
 * Pure 2D Inverse-Distance-Weighting heatmap over walked samples.
 * Cells farther than [maxRadius] from every sample stay NaN (transparent / unvisited).
 */
class SignalHeatmapGrid(
    val cellSize: Double = 0.5,
    val maxRadius: Double = 4.0,
    val power: Double = 2.0,
) {
    private val samples = ArrayList<HeatSample>()

    val size get() = samples.size
    fun samples(): List<HeatSample> = samples.toList()
    fun clear() = samples.clear()
    fun add(s: HeatSample) { samples += s }

    /** Extract scalar dBm points for the active [filter]. */
    fun points(filter: HeatFilter, key: String? = null): List<HeatPoint> {
        val out = ArrayList<HeatPoint>()
        for (s in samples) {
            val dbm = when (filter) {
                HeatFilter.CELLULAR -> s.cellDbm?.toDouble()
                HeatFilter.CONNECTED_WIFI -> {
                    val b = s.connectedBssid?.lowercase()
                    s.wifi.firstOrNull { it.bssid == b }?.rssi?.toDouble()
                        ?: s.wifi.firstOrNull { it.ssid == s.connectedSsid }?.rssi?.toDouble()
                }
                HeatFilter.STRONGEST_WIFI -> s.wifi.maxByOrNull { it.rssi }?.rssi?.toDouble()
                HeatFilter.SSID -> key?.let { k -> s.wifi.filter { it.ssid.equals(k, true) }.maxByOrNull { it.rssi }?.rssi?.toDouble() }
                HeatFilter.BSSID -> key?.let { k -> s.wifi.firstOrNull { it.bssid.equals(k, true) }?.rssi?.toDouble() }
                HeatFilter.BAND_24 -> s.wifi.filter { it.band == SignalBand.B24 }.maxByOrNull { it.rssi }?.rssi?.toDouble()
                HeatFilter.BAND_5 -> s.wifi.filter { it.band == SignalBand.B5 }.maxByOrNull { it.rssi }?.rssi?.toDouble()
                HeatFilter.BAND_6 -> s.wifi.filter { it.band == SignalBand.B6 }.maxByOrNull { it.rssi }?.rssi?.toDouble()
            } ?: continue
            out += HeatPoint(s.x, s.y, dbm)
        }
        return out
    }

    /**
     * IDW grid. Returns row-major values (north→south rows, west→east cols) with NaN for unvisited cells.
     * [pad] metres of margin around the walked bounding box.
     */
    fun interpolate(filter: HeatFilter, key: String? = null, pad: Double = 2.0): HeatGrid {
        val pts = points(filter, key)
        if (pts.isEmpty()) return HeatGrid(0, 0, 0.0, 0.0, cellSize, DoubleArray(0))
        var minX = pts[0].x; var maxX = pts[0].x; var minY = pts[0].y; var maxY = pts[0].y
        for (p in pts) {
            minX = min(minX, p.x); maxX = max(maxX, p.x)
            minY = min(minY, p.y); maxY = max(maxY, p.y)
        }
        minX -= pad; maxX += pad; minY -= pad; maxY += pad
        val cols = max(1, ((maxX - minX) / cellSize).roundToInt() + 1)
        val rows = max(1, ((maxY - minY) / cellSize).roundToInt() + 1)
        val values = DoubleArray(rows * cols) { Double.NaN }
        val r2 = maxRadius * maxRadius
        for (r in 0 until rows) {
            val y = maxY - r * cellSize
            for (c in 0 until cols) {
                val x = minX + c * cellSize
                var wSum = 0.0; var vSum = 0.0; var any = false
                for (p in pts) {
                    val d2 = (x - p.x) * (x - p.x) + (y - p.y) * (y - p.y)
                    if (d2 > r2) continue
                    any = true
                    if (d2 < 1e-9) { wSum = 1.0; vSum = p.dbm; break }
                    val w = 1.0 / d2.pow(power / 2.0)
                    wSum += w; vSum += w * p.dbm
                }
                if (any && wSum > 0) values[r * cols + c] = vSum / wSum
            }
        }
        return HeatGrid(cols, rows, minX, maxY, cellSize, values)
    }

    fun stats(filter: HeatFilter, key: String? = null, wifi: Boolean = true): HeatStats? {
        val pts = points(filter, key)
        if (pts.isEmpty()) return null
        var minV = pts[0].dbm; var maxV = pts[0].dbm; var sum = 0.0
        var weakX = pts[0].x; var weakY = pts[0].y
        var excellent = 0; var good = 0; var fair = 0; var weak = 0
        for (p in pts) {
            sum += p.dbm
            if (p.dbm < minV) { minV = p.dbm; weakX = p.x; weakY = p.y }
            if (p.dbm > maxV) maxV = p.dbm
            when (tier(p.dbm, wifi)) {
                0 -> excellent++; 1 -> good++; 2 -> fair++; else -> weak++
            }
        }
        return HeatStats(pts.size, minV, maxV, sum / pts.size, weakX, weakY, excellent, good, fair, weak)
    }

    companion object {
        /** 0 excellent … 3 weak. */
        fun tier(dbm: Double, wifi: Boolean): Int = if (wifi) when {
            dbm >= -55 -> 0
            dbm >= -70 -> 1
            dbm >= -80 -> 2
            else -> 3
        } else when {
            dbm >= -85 -> 0
            dbm >= -95 -> 1
            dbm >= -105 -> 2
            else -> 3
        }

        /**
         * Wi‑Fi: −30 green → −65 yellow → −80 orange → −95 red.
         * Cellular: −70 green → −90 yellow → −105 orange → −120 red.
         * Returns packed ARGB.
         */
        fun colorArgb(dbm: Double, wifi: Boolean = true): Int {
            val stops = if (wifi) {
                listOf(-30.0 to 0xFF34C759.toInt(), -65.0 to 0xFFFFCC00.toInt(), -80.0 to 0xFFFF9500.toInt(), -95.0 to 0xFFFF3B30.toInt())
            } else {
                listOf(-70.0 to 0xFF34C759.toInt(), -90.0 to 0xFFFFCC00.toInt(), -105.0 to 0xFFFF9500.toInt(), -120.0 to 0xFFFF3B30.toInt())
            }
            if (dbm.isNaN()) return 0
            if (dbm >= stops.first().first) return stops.first().second
            if (dbm <= stops.last().first) return stops.last().second
            for (i in 0 until stops.lastIndex) {
                val (d0, c0) = stops[i]; val (d1, c1) = stops[i + 1]
                if (dbm <= d0 && dbm >= d1) {
                    val t = ((d0 - dbm) / (d0 - d1)).coerceIn(0.0, 1.0)
                    return lerpArgb(c0, c1, t)
                }
            }
            return stops.last().second
        }

        fun lerpArgb(a: Int, b: Int, t: Double): Int {
            fun ch(v: Int, shift: Int) = (v ushr shift) and 0xFF
            val aa = ch(a, 24); val ar = ch(a, 16); val ag = ch(a, 8); val ab = ch(a, 0)
            val ba = ch(b, 24); val br = ch(b, 16); val bg = ch(b, 8); val bb = ch(b, 0)
            fun mix(x: Int, y: Int) = (x + ((y - x) * t)).roundToInt().coerceIn(0, 255)
            return (mix(aa, ba) shl 24) or (mix(ar, br) shl 16) or (mix(ag, bg) shl 8) or mix(ab, bb)
        }
    }
}

data class HeatGrid(
    val cols: Int,
    val rows: Int,
    /** World X of the west edge of column 0. */
    val originX: Double,
    /** World Y of the north edge of row 0. */
    val originY: Double,
    val cellSize: Double,
    /** Row-major; NaN = unvisited. */
    val values: DoubleArray,
) {
    fun at(row: Int, col: Int): Double =
        if (row !in 0 until rows || col !in 0 until cols) Double.NaN else values[row * cols + col]

    fun worldX(col: Int) = originX + col * cellSize
    fun worldY(row: Int) = originY - row * cellSize
}

/** Path length of consecutive samples (for UI). */
fun pathLength(samples: List<HeatSample>): Double {
    var d = 0.0
    for (i in 1 until samples.size) d += hypot(samples[i].x - samples[i - 1].x, samples[i].y - samples[i - 1].y)
    return d
}
