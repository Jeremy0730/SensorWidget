package com.lonny.sensorwidget

import android.content.Context

/** In-process state shared by the service, widgets and UI. */
object Store {
    private const val WINDOW_MS = 30 * 60 * 1000L

    @Volatile var battery: BatterySnap? = null
    @Volatile var lux: Float = Float.NaN
    @Volatile var steps: Float = Float.NaN
    @Volatile var azimuth: Float = Float.NaN

    private val history = ArrayDeque<Pair<Long, Float>>()

    fun addHistory(t: Long, v: Float) = synchronized(history) {
        if (history.isNotEmpty() && t - history.last().first < 900) return@synchronized
        history.addLast(t to v)
        while (history.isNotEmpty() && t - history.first().first > WINDOW_MS) history.removeFirst()
    }

    fun historySnapshot(): List<Pair<Long, Float>> = synchronized(history) { history.toList() }

    fun live(ctx: Context): LiveState {
        val b = battery?.takeIf { System.currentTimeMillis() - it.time < 120_000 } ?: BatteryReader.read(ctx)
        val today = if (stepsPermitted(ctx)) DaySteps.shown(ctx) else Float.NaN
        return LiveState(b, lux, if (today.isNaN()) steps else today, azimuth)
    }
}
