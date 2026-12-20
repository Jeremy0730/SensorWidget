package com.lonny.sensorwidget

import android.content.Context

data class WidgetConfig(
    val hero: Metric = Metric.TEMP,
    val metrics: List<Metric> = DEFAULT_METRICS,
    /** 0 = follow system, 1 = dark, 2 = light */
    val theme: Int = 0,
    /** Background opacity, 0–100. */
    val opacity: Int = 85,
    val showHeader: Boolean = true,
) {
    fun encode() = listOf(hero.name, metrics.joinToString(",") { it.name }, theme, opacity, showHeader).joinToString("|")

    companion object {
        val DEFAULT_METRICS = listOf(
            Metric.POWER, Metric.CURRENT, Metric.VOLTAGE, Metric.THERMAL,
            Metric.LUX, Metric.STEPS, Metric.HEADING, Metric.UPDATED,
        )

        fun decode(s: String?): WidgetConfig {
            if (s.isNullOrBlank()) return WidgetConfig()
            return try {
                val p = s.split("|")
                WidgetConfig(
                    hero = Metric.valueOf(p[0]),
                    metrics = p[1].split(",").filter { it.isNotBlank() }.mapNotNull { n -> Metric.entries.find { it.name == n } },
                    theme = p[2].toInt(),
                    opacity = p[3].toInt(),
                    showHeader = p[4].toBoolean(),
                )
            } catch (_: Exception) { WidgetConfig() }
        }
    }
}

object Prefs {
    val INTERVALS = listOf(1, 2, 5, 10, 30, 60)

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun intervalSec(ctx: Context) = sp(ctx).getInt("interval", 5)
    fun setIntervalSec(ctx: Context, v: Int) = sp(ctx).edit().putInt("interval", v).apply()

    fun pauseScreenOff(ctx: Context) = sp(ctx).getBoolean("pause_off", true)
    fun setPauseScreenOff(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("pause_off", v).apply()

    fun fahrenheit(ctx: Context) = sp(ctx).getBoolean("fahrenheit", false)
    fun setFahrenheit(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("fahrenheit", v).apply()

    /** "system", "en" or "zh-CN" */
    fun language(ctx: Context) = sp(ctx).getString("lang", "system") ?: "system"
    fun setLanguage(ctx: Context, v: String) = sp(ctx).edit().putString("lang", v).commit()

    fun widget(ctx: Context, id: Int) = WidgetConfig.decode(sp(ctx).getString("w_$id", null))
    fun setWidget(ctx: Context, id: Int, c: WidgetConfig) = sp(ctx).edit().putString("w_$id", c.encode()).apply()
    fun removeWidget(ctx: Context, id: Int) = sp(ctx).edit().remove("w_$id").apply()
}

object TrackPrefs {
    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun weightKg(ctx: Context) = sp(ctx).getInt("weight", 70)
    fun setWeightKg(ctx: Context, v: Int) = sp(ctx).edit().putInt("weight", v).apply()
    fun voiceKm(ctx: Context) = sp(ctx).getBoolean("voice_km", true)
    fun setVoiceKm(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("voice_km", v).apply()
    fun lastType(ctx: Context) = runCatching { SportType.valueOf(sp(ctx).getString("sport", "RUN")!!) }.getOrDefault(SportType.RUN)
    fun setLastType(ctx: Context, t: SportType) = sp(ctx).edit().putString("sport", t.name).apply()
    /** Session being recorded, so it can be resumed if the process is killed. -1 = none. */
    fun activeSession(ctx: Context) = sp(ctx).getLong("active_session", -1)
    fun setActiveSession(ctx: Context, id: Long) = sp(ctx).edit().putLong("active_session", id).apply()
}

object UpdatePrefs {
    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun auto(ctx: Context) = sp(ctx).getBoolean("u_auto", true)
    fun setAuto(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("u_auto", v).apply()
    fun lastCheck(ctx: Context) = sp(ctx).getLong("u_last", 0L)
    fun setLastCheck(ctx: Context, t: Long) = sp(ctx).edit().putLong("u_last", t).apply()
}

object PerfPrefs {
    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun kind(ctx: Context) = sp(ctx).getInt("p_kind", 0)
    fun start(ctx: Context) = sp(ctx).getInt("p_start", 0)
    fun end(ctx: Context) = sp(ctx).getInt("p_end", 100)
    fun distance(ctx: Context) = sp(ctx).getInt("p_dist", 402)
    fun save(ctx: Context, kind: Int, start: Int, end: Int, dist: Int) =
        sp(ctx).edit().putInt("p_kind", kind).putInt("p_start", start).putInt("p_end", end).putInt("p_dist", dist).apply()
    /** Start the clock after the first foot (0.3 m) of travel, drag-strip style. */
    fun rollout(ctx: Context) = sp(ctx).getBoolean("p_rollout", false)
    fun setRollout(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("p_rollout", v).apply()
}

object DrivePrefs {
    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** km/h above the limit before alerting. */
    fun tolerance(ctx: Context) = sp(ctx).getInt("d_tol", 3)
    fun setTolerance(ctx: Context, v: Int) = sp(ctx).edit().putInt("d_tol", v).apply()
    /** 0 = always, 1 = only when Android Auto is connected, 2 = off */
    fun voiceMode(ctx: Context) = sp(ctx).getInt("d_voice", 1)
    fun setVoiceMode(ctx: Context, v: Int) = sp(ctx).edit().putInt("d_voice", v).apply()
    fun announceLimit(ctx: Context) = sp(ctx).getBoolean("d_announce", false)
    fun setAnnounceLimit(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("d_announce", v).apply()
    fun alertEstimated(ctx: Context) = sp(ctx).getBoolean("d_est", false)
    fun setAlertEstimated(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("d_est", v).apply()
    fun autoStart(ctx: Context) = sp(ctx).getBoolean("d_auto", true)
    fun setAutoStart(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("d_auto", v).apply()
    /** Fixed limit in km/h overriding map data; 0 = off. */
    fun manualLimit(ctx: Context) = sp(ctx).getInt("d_manual", 0)
    fun setManualLimit(ctx: Context, v: Int) = sp(ctx).edit().putInt("d_manual", v).apply()
}
