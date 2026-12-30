package com.lonny.sensorwidget

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.CellSignalStrength
import android.telephony.CellSignalStrengthCdma
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthTdscdma
import android.telephony.CellSignalStrengthWcdma
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** One SIM's serving-cell signal. [level] is Android's 0–4 bars. */
data class CellSig(val name: String, val type: String, val dbm: Int?, val level: Int, val details: List<String>)

data class WifiSig(
    val ssid: String?, val rssi: Int, val level: Int, val freqMHz: Int, val standard: String?,
    val linkMbps: Int, val txMbps: Int?, val rxMbps: Int?,
) {
    val band get() = when { freqMHz < 3000 -> "2.4 GHz"; freqMHz < 5925 -> "5 GHz"; else -> "6 GHz" }
    val channel get() = when { freqMHz < 3000 -> (freqMHz - 2407) / 5; freqMHz < 5925 -> (freqMHz - 5000) / 5; else -> (freqMHz - 5950) / 5 }
}

/**
 * Signal strength needs no permission. READ_PHONE_STATE is only used to list both SIMs of a dual-SIM phone
 * (and their carrier names); without it the default data SIM is shown. The Wi-Fi name needs location access.
 *
 * Subscription list is cached: ColorOS logs
 * `TelephonyPermissions: reportAccessDeniedToReadIdentifiers … getActiveSubscriptionInfoList`
 * on every denied call, and the dashboard used to hit that every 2s.
 */
object SignalReader {
    private const val NA = CellInfo.UNAVAILABLE
    private const val SUB_CACHE_MS = 60_000L

    @Volatile private var cachedTargets: List<Pair<String, Int>>? = null
    @Volatile private var cachedAtElapsed = 0L
    @Volatile private var subListDenied = false

    fun phoneGranted(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun clearSubscriptionCache() {
        cachedTargets = null
        cachedAtElapsed = 0L
        subListDenied = false
    }

    @SuppressLint("MissingPermission")
    fun cells(ctx: Context): List<CellSig> {
        if (Build.VERSION.SDK_INT < 28) return emptyList()
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        return resolveTargets(ctx, tm).mapNotNull { (name, subId) ->
            val t = if (subId == Int.MIN_VALUE) tm else runCatching { tm.createForSubscriptionId(subId) }.getOrElse { tm }
            runCatching { t.signalStrength }.getOrNull()?.let { describe(name, it) }
        }
    }

    /**
     * Resolve SIM labels + subscription ids. Never calls
     * [SubscriptionManager.getActiveSubscriptionInfoList] without READ_PHONE_STATE,
     * and after a denial caches the fallback so we do not spam logcat every poll.
     */
    @SuppressLint("MissingPermission")
    private fun resolveTargets(ctx: Context, tm: TelephonyManager): List<Pair<String, Int>> {
        val fallback = listOf((tm.networkOperatorName.ifBlank { "SIM" }) to Int.MIN_VALUE)
        if (!phoneGranted(ctx) || subListDenied) return fallback

        val now = SystemClock.elapsedRealtime()
        val hit = cachedTargets
        if (hit != null && now - cachedAtElapsed < SUB_CACHE_MS) return hit

        val listed = runCatching {
            val sm = ctx.getSystemService(SubscriptionManager::class.java) ?: return@runCatching null
            // AOSP returns null when access is denied (and logs reportAccessDeniedToReadIdentifiers).
            // An empty list means "no SIMs", which is fine to cache.
            val list = sm.activeSubscriptionInfoList
            if (list == null) {
                subListDenied = true
                null
            } else {
                list.sortedBy { it.simSlotIndex }.map { info ->
                    val label = "SIM ${info.simSlotIndex + 1} · ${info.carrierName}"
                    label to info.subscriptionId
                }
            }
        }.getOrElse {
            subListDenied = true
            null
        }

        val targets = listed?.takeIf { it.isNotEmpty() } ?: fallback
        cachedTargets = targets
        cachedAtElapsed = now
        return targets
    }

    private fun describe(name: String, ss: SignalStrength): CellSig? {
        if (Build.VERSION.SDK_INT < 29) return CellSig(name, "", null, ss.level, emptyList())
        val list = ss.cellSignalStrengths
        if (list.isEmpty()) return null
        val nr = list.filterIsInstance<CellSignalStrengthNr>().firstOrNull()
        val lte = list.filterIsInstance<CellSignalStrengthLte>().firstOrNull()
        val type = when {
            nr != null && lte != null -> "5G NSA"
            nr != null -> "5G SA"
            lte != null -> "4G LTE"
            list.any { it is CellSignalStrengthWcdma || it is CellSignalStrengthTdscdma } -> "3G"
            list.any { it is CellSignalStrengthCdma } -> "3G CDMA"
            list.any { it is CellSignalStrengthGsm } -> "2G"
            else -> ""
        }
        val primary: CellSignalStrength = nr?.takeIf { it.ssRsrp != NA } ?: lte ?: list.first()
        fun v(x: Int, unit: String, label: String) = if (x == NA) null else "$label $x $unit"
        val details = buildList {
            if (nr != null) { v(nr.ssRsrp, "dBm", "RSRP")?.let(::add); v(nr.ssRsrq, "dB", "RSRQ")?.let(::add); v(nr.ssSinr, "dB", "SINR")?.let(::add) }
            if (lte != null) {
                val p = if (nr != null) "LTE " else ""
                v(lte.rsrp, "dBm", p + "RSRP")?.let(::add)
                if (nr == null) { v(lte.rsrq, "dB", "RSRQ")?.let(::add); v(lte.rssnr, "dB", "SNR")?.let(::add) }
            }
        }
        return CellSig(name, type, primary.dbm.takeIf { it != NA && it < 0 }, primary.level, details)
    }

    @Suppress("DEPRECATION")
    fun wifi(ctx: Context): WifiSig? {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        if (!wm.isWifiEnabled) return null
        val i = wm.connectionInfo ?: return null
        if (i.supplicantState != SupplicantState.COMPLETED || i.rssi <= -127) return null
        val level = if (Build.VERSION.SDK_INT >= 30) wm.calculateSignalLevel(i.rssi) * 4 / wm.maxSignalLevel.coerceAtLeast(1)
        else WifiManager.calculateSignalLevel(i.rssi, 5)
        val ssid = i.ssid?.removeSurrounding("\"")?.takeUnless { it.isBlank() || it == "<unknown ssid>" } // unknown without location access
        val standard = if (Build.VERSION.SDK_INT >= 30) when (i.wifiStandard) {
            4 -> "Wi-Fi 4"; 5 -> "Wi-Fi 5"; 6 -> if (i.frequency >= 5925) "Wi-Fi 6E" else "Wi-Fi 6"; 8 -> "Wi-Fi 7"; else -> null
        } else null
        val tx = if (Build.VERSION.SDK_INT >= 29) i.txLinkSpeedMbps.takeIf { it > 0 } else null
        val rx = if (Build.VERSION.SDK_INT >= 29) i.rxLinkSpeedMbps.takeIf { it > 0 } else null
        return WifiSig(ssid, i.rssi, level.coerceIn(0, 4), i.frequency, standard, i.linkSpeed, tx, rx)
    }
}

private fun barColor(level: Int) = when (level) {
    0, 1 -> Color(0xFFE5484D)
    2 -> Color(0xFFFF9500)
    else -> Color(0xFF34C759)
}

@Composable
fun SignalBars(level: Int, modifier: Modifier = Modifier) {
    val on = barColor(level)
    val off = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f)
    Row(modifier.height(22.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
        for (i in 1..4) Box(Modifier.width(5.dp).height((6 + i * 4).dp).clip(RoundedCornerShape(2.dp)).background(if (level >= i) on else off))
    }
}

/** Dashboard section: each SIM and the current Wi-Fi, refreshed every 2 s. */
@Composable
fun SignalSection(key: Any, requestPhone: () -> Unit) {
    val ctx = LocalContext.current
    var cells by remember { mutableStateOf<List<CellSig>>(emptyList()) }
    var wifi by remember { mutableStateOf<WifiSig?>(null) }
    LaunchedEffect(key) {
        // Permission just granted → allow a fresh subscription-list attempt.
        SignalReader.clearSubscriptionCache()
        while (true) {
            withContext(Dispatchers.Default) { SignalReader.cells(ctx) to SignalReader.wifi(ctx) }.let { (c, w) -> cells = c; wifi = w }
            delay(2000)
        }
    }
    val quality = listOf(R.string.sig_q0, R.string.sig_q1, R.string.sig_q2, R.string.sig_q3, R.string.sig_q4)

    AppCard(Modifier.fillMaxWidth()) {
        if (cells.isEmpty()) Text(stringResource(R.string.sig_no_sim), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        cells.forEachIndexed { idx, c ->
            if (idx > 0) Spacer(Modifier.height(12.dp))
            SignalRow(c.level, c.name, listOf(c.type, stringResource(quality[c.level.coerceIn(0, 4)])).filter { it.isNotBlank() }.joinToString(" · "),
                c.dbm?.let { "$it dBm" } ?: "--", c.details.joinToString("  "))
        }
        if (!SignalReader.phoneGranted(ctx)) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.sig_phone_perm), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilledTonalButton(onClick = requestPhone) { Text(stringResource(R.string.grant)) }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    AppCard(Modifier.fillMaxWidth()) {
        val w = wifi
        if (w == null) Text(stringResource(R.string.sig_no_wifi), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else {
            val speed = buildString {
                append(stringResource(R.string.sig_link, w.linkMbps))
                if (w.txMbps != null && w.rxMbps != null) append("  ↑${w.txMbps} ↓${w.rxMbps}")
            }
            SignalRow(w.level, w.ssid ?: "Wi-Fi",
                listOfNotNull(w.band, w.standard, stringResource(R.string.sig_channel, w.channel), stringResource(quality[w.level])).joinToString(" · "),
                "${w.rssi} dBm", speed)
        }
    }
}

@Composable
private fun SignalRow(level: Int, title: String, subtitle: String, value: String, details: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SignalBars(level)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = barColor(level))
    }
    if (details.isNotBlank()) Text(details, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 37.dp, top = 4.dp))
}
