package com.lonny.sensorwidget

import android.content.Context
import java.time.LocalDate

/** Persisted view of the reboot step counter, reduced to steps taken on the local calendar day. */
data class DayStepState(
    val day: String = "",
    val baseline: Float = Float.NaN,
    val offset: Float = 0f,
    val last: Float = Float.NaN,
)

/**
 * [android.hardware.Sensor.TYPE_STEP_COUNTER] is steps since boot. Today's count is that
 * counter minus the value at the start of the local day, with steps kept across a reboot.
 */
object DaySteps {
    fun localDay(now: LocalDate = LocalDate.now()): String = now.toString()

    fun todayCount(s: DayStepState): Float {
        if (s.last.isNaN() || s.baseline.isNaN()) return Float.NaN
        return (s.offset + (s.last - s.baseline)).coerceAtLeast(0f)
    }

    /** New local day with no fresh counter reading: today's total starts at 0 from the last counter. */
    fun roll(s: DayStepState, day: String): DayStepState {
        if (s.day.isEmpty() || s.day == day || s.last.isNaN()) return s
        return s.copy(day = day, baseline = s.last, offset = 0f)
    }

    fun observe(s: DayStepState, counter: Float, day: String): DayStepState {
        if (counter.isNaN()) return roll(s, day)
        // First reading ever: steps before this moment cannot be split into today vs earlier.
        if (s.day.isEmpty() || s.last.isNaN()) return DayStepState(day, counter, 0f, counter)
        var st = roll(s, day)
        if (counter < st.last) {
            val kept = todayCount(st).let { if (it.isNaN()) 0f else it }
            st = st.copy(baseline = 0f, offset = kept, last = counter)
        } else {
            st = st.copy(last = counter)
        }
        return st
    }

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun load(ctx: Context): DayStepState {
        val p = sp(ctx)
        return DayStepState(
            day = p.getString("steps_day", "") ?: "",
            baseline = p.getFloat("steps_baseline", Float.NaN),
            offset = p.getFloat("steps_offset", 0f),
            last = p.getFloat("steps_last", Float.NaN),
        )
    }

    private fun save(ctx: Context, s: DayStepState) {
        sp(ctx).edit()
            .putString("steps_day", s.day)
            .putFloat("steps_baseline", s.baseline)
            .putFloat("steps_offset", s.offset)
            .putFloat("steps_last", s.last)
            .apply()
    }

    @Synchronized
    fun observe(ctx: Context, counter: Float): Float {
        val next = observe(load(ctx), counter, localDay())
        save(ctx, next)
        return todayCount(next)
    }

    /** Last known today count, rolled forward if the local date changed and no new step has arrived. */
    @Synchronized
    fun shown(ctx: Context): Float {
        val cur = load(ctx)
        val next = roll(cur, localDay())
        if (next != cur) save(ctx, next)
        return todayCount(next)
    }
}
