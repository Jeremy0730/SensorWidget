package com.lonny.sensorwidget

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/** One nearby access point in a fingerprint: [bssid] lower-case, [rssi] dBm. */
data class WifiAp(val bssid: String, val rssi: Int) {
    companion object {
        fun of(bssid: String, rssi: Int) = WifiAp(bssid.trim().lowercase(), rssi)
    }
}

/** Compact Wi‑Fi snapshot attached to an outbound trail sample. */
data class WifiFp(
    val x: Double,
    val y: Double,
    val floor: Int,
    val t: Long,
    val aps: List<WifiAp>,
)

/** Result of comparing two fingerprints. */
data class WifiScore(
    /** Shared BSSID count. */
    val shared: Int,
    /** Jaccard index on BSSID sets (0..1). */
    val jaccard: Double,
    /** Mean absolute RSSI difference over shared APs (dB); NaN if none shared. */
    val l1: Double,
    /** Cosine similarity of RSSI vectors over the union (0..1-ish). */
    val cosine: Double,
    /**
     * Combined confidence in [0, 1]. High only when enough APs overlap and RSSI patterns agree.
     * Tuned so random corridor fingerprints rarely exceed [WifiMatch.MIN_CONFIDENCE].
     */
    val confidence: Double,
)

/** A high-confidence match of the live scan against a recorded outbound fingerprint. */
data class WifiHit(val fp: WifiFp, val score: WifiScore, val index: Int)

/**
 * Indoor Wi‑Fi fingerprint matching for loop-closure anchors (pure, unit-tested).
 *
 * Similarity blends Jaccard (set overlap) with an RSSI L1 / cosine score. Strict thresholds keep false
 * positives from yanking the EKF: need enough shared APs, high confidence, and a position pull that is
 * not absurdly far from the current estimate unless confidence is near-certain.
 */
object WifiMatch {
    const val MIN_SHARED = 3
    const val MIN_CONFIDENCE = 0.72
    /** Soft gate: farther than this from the EKF needs near-perfect confidence. */
    const val MAX_SOFT_M = 18.0
    const val MAX_HARD_M = 35.0
    /** Position observation sigma (m) from confidence: stronger matches pull harder, never below 2 m. */
    fun sigma(confidence: Double): Double = (2.0 + 10.0 * (1.0 - confidence)).coerceIn(2.0, 12.0)

    fun score(a: List<WifiAp>, b: List<WifiAp>): WifiScore {
        if (a.isEmpty() || b.isEmpty()) return WifiScore(0, 0.0, Double.NaN, 0.0, 0.0)
        val am = a.associateBy({ it.bssid }, { it.rssi })
        val bm = b.associateBy({ it.bssid }, { it.rssi })
        val sharedKeys = am.keys.intersect(bm.keys)
        val shared = sharedKeys.size
        val union = am.keys.union(bm.keys).size
        val jaccard = if (union == 0) 0.0 else shared.toDouble() / union
        if (shared == 0) return WifiScore(0, jaccard, Double.NaN, 0.0, 0.0)

        var l1Sum = 0.0
        var dot = 0.0; var na = 0.0; var nb = 0.0
        // Shift RSSI into a positive scale for cosine (typical indoor −40..−90 → 50..0).
        fun pos(r: Int) = (r + 100).coerceIn(1, 80).toDouble()
        for (k in sharedKeys) {
            val ra = am[k]!!; val rb = bm[k]!!
            l1Sum += abs(ra - rb)
            val pa = pos(ra); val pb = pos(rb)
            dot += pa * pb; na += pa * pa; nb += pb * pb
        }
        // Unseen APs on either side count as zero contribution to cosine over the union.
        for (k in am.keys - sharedKeys) { val p = pos(am[k]!!); na += p * p }
        for (k in bm.keys - sharedKeys) { val p = pos(bm[k]!!); nb += p * p }
        val l1 = l1Sum / shared
        val cosine = if (na <= 0 || nb <= 0) 0.0 else (dot / (sqrt(na) * sqrt(nb))).coerceIn(0.0, 1.0)
        // L1 of ~0 dB → 1, ~12 dB → ~0.37, ~20 dB → ~0.19.
        val rssiSim = exp(-l1 / 12.0)
        // Shared-count boost: 3 APs already usable, 5+ near-certain.
        val shareBoost = (1.0 - exp(-(shared - 2).coerceAtLeast(0) / 2.5)).coerceIn(0.0, 1.0)
        val confidence = (0.35 * jaccard + 0.40 * rssiSim + 0.25 * cosine) * (0.85 + 0.15 * shareBoost)
        return WifiScore(shared, jaccard, l1, cosine, confidence.coerceIn(0.0, 1.0))
    }

    /**
     * Best recorded fingerprint for [live], or null if nothing clears the thresholds.
     * [ekfX]/[ekfY]/[floor] gate far mismatches; [minShared] / [minConfidence] are overridable for tests.
     */
    fun findBest(
        live: List<WifiAp>,
        anchors: List<WifiFp>,
        ekfX: Double,
        ekfY: Double,
        floor: Int,
        minShared: Int = MIN_SHARED,
        minConfidence: Double = MIN_CONFIDENCE,
        maxSoftM: Double = MAX_SOFT_M,
        maxHardM: Double = MAX_HARD_M,
    ): WifiHit? {
        if (live.size < minShared || anchors.isEmpty()) return null
        var best: WifiHit? = null
        for (i in anchors.indices) {
            val fp = anchors[i]
            if (fp.floor != floor) continue
            if (fp.aps.size < minShared) continue
            val s = score(live, fp.aps)
            if (s.shared < minShared || s.confidence < minConfidence) continue
            val dist = hypot(ekfX - fp.x, ekfY - fp.y)
            if (dist > maxHardM) continue
            if (dist > maxSoftM && s.confidence < 0.88) continue
            if (best == null || s.confidence > best.score.confidence) best = WifiHit(fp, s, i)
        }
        return best
    }

    /** Keep the strongest APs (by RSSI) so trail storage and logs stay compact. */
    fun compact(aps: List<WifiAp>, limit: Int = 12): List<WifiAp> =
        aps.sortedByDescending { it.rssi }.distinctBy { it.bssid }.take(limit)

    private fun hypot(a: Double, b: Double) = kotlin.math.hypot(a, b)
}

/**
 * Starts Wi‑Fi scans and delivers compact AP lists. Requires location (and on Android 13+ nearby-Wi‑Fi)
 * permission; returns empty when scans are refused or throttled.
 */
class WifiScanner(private val ctx: Context) {
    private val wifi = ctx.applicationContext.getSystemService(WifiManager::class.java)
    private var lastScanAt = 0L
    private var pending: ((List<WifiAp>) -> Unit)? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) return
            val cb = pending ?: return
            pending = null
            cb(readResults())
        }
    }
    private var registered = false

    fun hasPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine) return false
        if (Build.VERSION.SDK_INT >= 33) {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED ||
                // Fine location still unlocks scan results on many OEMs when nearby-Wi‑Fi was never requested.
                fine
        }
        return true
    }

    /** Fire a scan; [onResult] may be called later (or immediately with the last results if a scan is refused). */
    fun scan(onResult: (List<WifiAp>) -> Unit) {
        if (wifi == null || !hasPermission()) { onResult(emptyList()); return }
        val now = SystemClock.elapsedRealtime()
        if (now - lastScanAt < 2_500) {
            onResult(readResults())
            return
        }
        ensureRegistered()
        pending = onResult
        lastScanAt = now
        val started = runCatching { @Suppress("DEPRECATION") wifi.startScan() }.getOrDefault(false)
        if (!started) {
            pending = null
            onResult(readResults())
        }
    }

    fun close() {
        if (registered) runCatching { ctx.unregisterReceiver(receiver) }
        registered = false
        pending = null
    }

    private fun ensureRegistered() {
        if (registered) return
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, filter)
        }
        registered = true
    }

    @SuppressLint("MissingPermission")
    private fun readResults(): List<WifiAp> {
        if (!hasPermission()) return emptyList()
        val results = runCatching { wifi?.scanResults }.getOrNull() ?: return emptyList()
        return WifiMatch.compact(results.mapNotNull { r ->
            val bssid = r.BSSID ?: return@mapNotNull null
            if (bssid.isBlank() || bssid == "00:00:00:00:00:00") return@mapNotNull null
            WifiAp.of(bssid, r.level)
        })
    }
}
