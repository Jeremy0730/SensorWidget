package com.lonny.sensorwidget

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.abs

data class BatterySnap(
    val time: Long,
    val level: Int,
    val tempC: Float,
    val voltageV: Float,
    /** Positive = charging, negative = discharging, mA. Null if the device doesn't report it. */
    val currentMa: Int?,
    val status: Int,
    val plugged: Int,
    val health: Int,
    /** -1 when unsupported (Android < 10). */
    val thermalStatus: Int,
    val headroom: Float,
    val maxChargeV: Float,
    val maxChargeA: Float,
    val cycleCount: Int,
) {
    val powerW: Float? get() = currentMa?.let { voltageV * abs(it) / 1000f }
    val maxChargeW: Float get() = maxChargeV * maxChargeA
    val charging: Boolean get() = status == BatteryManager.BATTERY_STATUS_CHARGING
}

object BatteryReader {
    private var lastHeadroom = Float.NaN
    private var lastHeadroomAt = 0L

    fun read(ctx: Context): BatterySnap {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        fun extra(k: String, d: Int = 0) = i?.getIntExtra(k, d) ?: d
        val status = extra(BatteryManager.EXTRA_STATUS)
        val scale = extra(BatteryManager.EXTRA_SCALE, 100)
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val pm = ctx.getSystemService(PowerManager::class.java)

        // CURRENT_NOW is specified in µA, but several OEM kernels report mA, and the sign convention varies.
        val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        var ma: Int? = when {
            raw == Int.MIN_VALUE || raw == 0 -> null
            abs(raw) > 20000 -> raw / 1000
            else -> raw
        }
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING
        if (ma != null && ma != 0 && charging != (ma > 0)) ma = -ma

        // EXTRA_VOLTAGE should be mV, but OPLUS (OPPO/OnePlus/realme) broadcasts whole volts and puts
        // the precise value in a vendor extra. Use it when present.
        val rawV = extra(BatteryManager.EXTRA_VOLTAGE)
        val oplusMv = extra("battery_now_voltage_type")
        val volts = when {
            oplusMv > 1000 -> oplusMv / 1000f
            rawV in 1..99 -> rawV.toFloat()
            else -> rawV / 1000f
        }

        val thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1
        // getThermalHeadroom returns NaN when polled more than about once per second; cache it.
        if (Build.VERSION.SDK_INT >= 30 && SystemClock.elapsedRealtime() - lastHeadroomAt > 2000) {
            val h = try { pm.getThermalHeadroom(0) } catch (_: Exception) { Float.NaN }
            if (!h.isNaN()) lastHeadroom = h
            lastHeadroomAt = SystemClock.elapsedRealtime()
        }

        return BatterySnap(
            time = System.currentTimeMillis(),
            level = if (scale > 0) extra(BatteryManager.EXTRA_LEVEL, -1) * 100 / scale else -1,
            tempC = extra(BatteryManager.EXTRA_TEMPERATURE) / 10f,
            voltageV = volts,
            currentMa = ma,
            status = status,
            plugged = extra(BatteryManager.EXTRA_PLUGGED),
            health = extra(BatteryManager.EXTRA_HEALTH),
            thermalStatus = thermal,
            headroom = lastHeadroom,
            maxChargeV = extra("max_charging_voltage") / 1_000_000f,
            maxChargeA = extra("max_charging_current") / 1_000_000f,
            cycleCount = if (Build.VERSION.SDK_INT >= 34) extra(BatteryManager.EXTRA_CYCLE_COUNT, -1) else -1,
        )
    }
}

/** Everything the widget can show, captured at one moment. */
data class LiveState(
    val battery: BatterySnap,
    val lux: Float = Float.NaN,
    val steps: Float = Float.NaN,
    val azimuth: Float = Float.NaN,
)
