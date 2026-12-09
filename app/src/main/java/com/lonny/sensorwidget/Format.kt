package com.lonny.sensorwidget

import android.content.Context
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Locale- and unit-aware formatting. Pass a context from [LocaleHelper.wrap]. */
class Fmt(private val ctx: Context) {
    private val fahrenheit = Prefs.fahrenheit(ctx)
    private fun s(id: Int, vararg a: Any) = ctx.getString(id, *a)

    fun temp(c: Float, decimals: Int = 1): String =
        if (fahrenheit) "%.${decimals}f°F".format(c * 9f / 5f + 32f) else "%.${decimals}f°C".format(c)

    fun thermal(st: Int): String =
        if (st < 0) s(R.string.na) else ctx.resources.getStringArray(R.array.thermal_names).getOrElse(st) { "?" }

    fun state(b: BatterySnap): String = when (b.status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> s(R.string.st_charging, plug(b.plugged)) +
            (if (b.maxChargeW > 0) " · " + s(R.string.charge_limit, b.maxChargeW) else "")
        BatteryManager.BATTERY_STATUS_FULL -> s(R.string.st_full)
        BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> s(R.string.st_discharging)
        else -> s(R.string.st_unknown)
    }

    fun plug(p: Int) = s(when (p) {
        BatteryManager.BATTERY_PLUGGED_AC -> R.string.plug_ac
        BatteryManager.BATTERY_PLUGGED_USB -> R.string.plug_usb
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> R.string.plug_wireless
        else -> R.string.plug_other
    })

    fun health(h: Int) = s(when (h) {
        BatteryManager.BATTERY_HEALTH_GOOD -> R.string.health_good
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> R.string.health_overheat
        BatteryManager.BATTERY_HEALTH_DEAD -> R.string.health_dead
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> R.string.health_over_voltage
        BatteryManager.BATTERY_HEALTH_COLD -> R.string.health_cold
        else -> R.string.health_unknown
    })

    fun power(b: BatterySnap) = b.powerW?.let { "%.2f W".format(it) } ?: s(R.string.na)
    fun current(b: BatterySnap) = b.currentMa?.let { "%+d mA".format(it) } ?: s(R.string.na)
    fun voltage(b: BatterySnap) = "%.2f V".format(b.voltageV)

    fun heading(deg: Float): String {
        if (deg.isNaN()) return "--"
        val dirs = ctx.resources.getStringArray(R.array.directions)
        val d = ((deg % 360) + 360) % 360
        return "${dirs[((d + 22.5f) / 45f).toInt() % 8]} ${d.toInt()}°"
    }

    fun time(t: Long): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(t))

    companion object {
        /** Battery temperature colour scale, green → red. */
        fun tempColor(c: Float): Int = when {
            c < 35 -> 0xFF34C759.toInt(); c < 40 -> 0xFFA3D139.toInt(); c < 43 -> 0xFFFFC107.toInt()
            c < 46 -> 0xFFFF9500.toInt(); else -> 0xFFFF3B30.toInt()
        }

        fun thermalColor(s: Int): Int = when {
            s <= 0 -> 0xFF34C759.toInt(); s == 1 -> 0xFFA3D139.toInt(); s == 2 -> 0xFFFFC107.toInt()
            s == 3 -> 0xFFFF9500.toInt(); else -> 0xFFFF3B30.toInt()
        }

        const val CHARGE_BLUE = 0xFF4FC3F7.toInt()
    }
}

/** A value the widget can display. */
enum class Metric(val labelRes: Int, val heroCapable: Boolean) {
    TEMP(R.string.m_temp, true),
    LEVEL(R.string.m_level, true),
    POWER(R.string.m_power, true),
    CURRENT(R.string.m_current, true),
    VOLTAGE(R.string.m_voltage, false),
    THERMAL(R.string.m_thermal, false),
    HEADROOM(R.string.m_headroom, false),
    CYCLES(R.string.m_cycles, false),
    CHARGER(R.string.m_charger, false),
    LUX(R.string.m_lux, true),
    STEPS(R.string.m_steps, true),
    HEADING(R.string.m_heading, false),
    UPDATED(R.string.m_updated, false);

    data class Shown(val label: String, val value: String, val color: Int?)

    fun render(ctx: Context, f: Fmt, s: LiveState): Shown {
        val b = s.battery
        val label = ctx.getString(
            if (this == POWER) (if (b.charging) R.string.m_power_charging else R.string.m_power_draw) else labelRes
        )
        val na = ctx.getString(R.string.na)
        return when (this) {
            TEMP -> Shown(label, f.temp(b.tempC), Fmt.tempColor(b.tempC))
            LEVEL -> Shown(label, "${b.level}%", null)
            POWER -> Shown(label, f.power(b), if (b.charging) Fmt.CHARGE_BLUE else null)
            CURRENT -> Shown(label, f.current(b), null)
            VOLTAGE -> Shown(label, f.voltage(b), null)
            THERMAL -> Shown(label, f.thermal(b.thermalStatus), if (b.thermalStatus >= 0) Fmt.thermalColor(b.thermalStatus) else null)
            HEADROOM -> Shown(label, if (b.headroom.isNaN()) na else "%.2f".format(b.headroom), null)
            CYCLES -> Shown(label, if (b.cycleCount >= 0) b.cycleCount.toString() else na, null)
            CHARGER -> Shown(label, if (b.charging && b.maxChargeW > 0) "%.0f W".format(b.maxChargeW) else "--", null)
            LUX -> Shown(label, if (s.lux.isNaN()) "--" else "%.0f lx".format(s.lux), null)
            STEPS -> Shown(label, if (s.steps.isNaN()) "--" else "%.0f".format(s.steps), null)
            HEADING -> Shown(label, f.heading(s.azimuth), null)
            UPDATED -> Shown(label, f.time(b.time), null)
        }
    }
}
