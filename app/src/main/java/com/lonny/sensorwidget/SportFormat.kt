package com.lonny.sensorwidget

object SportFormat {
    fun duration(ms: Long): String {
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
    }
    fun km(m: Double) = "%.2f".format(m / 1000)
    fun kmh(ms: Double) = "%.1f".format(ms * 3.6)
    /** Pace in min/km, e.g. 5'26". */
    fun pace(ms: Double): String {
        if (ms < 0.3) return "--"
        val secPerKm = (1000 / ms).toInt()
        if (secPerKm >= 3600) return "--"
        return "%d'%02d\"".format(secPerKm / 60, secPerKm % 60)
    }
    fun speedOrPace(type: SportType, ms: Double) = if (type.showPace) pace(ms) else kmh(ms)
}
