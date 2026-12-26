package com.lonny.sensorwidget

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional root helpers for Way "Root Enhanced Mode". Detection and every `su` call run off the UI thread.
 * Global settings are saved before change and restored on stop, including after a crash (persisted originals).
 * When root is missing or the toggle is off, nothing is touched.
 */
object RootHelper {
    private const val PREFS = "root_session"
    private const val KEY_ACTIVE = "active"
    private const val KEY_WIFI_THROTTLE = "wifi_throttle"
    private const val KEY_GNSS_FULL = "gnss_full"
    private const val KEY_HAD_WIFI = "had_wifi"
    private const val KEY_HAD_GNSS = "had_gnss"

    private const val WIFI_THROTTLE = "wifi_scan_throttle_enabled"
    private const val GNSS_FULL = "enable_gnss_raw_meas_full_tracking"
    private const val PKG = "com.lonny.sensorwidget"

    private val mutex = Mutex()
    private val rooted = AtomicReference<Boolean?>(null)
    private val sessionOn = AtomicBoolean(false)

    /** Cached result of the last root probe; null until [probe] has finished once. */
    fun rootedOrNull(): Boolean? = rooted.get()
    fun isRooted(): Boolean = rooted.get() == true
    fun sessionActive(): Boolean = sessionOn.get()

    /** Non-blocking probe. Safe to call from a coroutine; caches the result. */
    suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        rooted.get()?.let { return@withContext it }
        val ok = runSu("id")?.contains("uid=0") == true
        rooted.set(ok)
        ok
    }

    /**
     * If a previous Way session died while Root Enhanced Mode held global settings, restore them.
     * Call once at process start (e.g. [WayService.onCreate]).
     */
    suspend fun recoverIfNeeded(ctx: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val sp = sp(ctx)
            if (!sp.getBoolean(KEY_ACTIVE, false)) return@withLock
            restoreLocked(ctx)
        }
    }

    /**
     * Apply Root Enhanced Mode for a Way recording session: disable Wi‑Fi scan throttle, enable full GNSS
     * tracking, and (best-effort) keep the app out of Doze / OEM background freezers.
     * No-op when [enabled] is false or root is unavailable.
     */
    suspend fun startSession(ctx: Context, enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (sessionOn.get()) return@withLock true
            if (!enabled) return@withLock false
            if (!probeUnlocked()) return@withLock false
            val sp = sp(ctx)
            val wifi = getGlobal(WIFI_THROTTLE)
            val gnss = getGlobal(GNSS_FULL)
            sp.edit()
                .putBoolean(KEY_ACTIVE, true)
                .putBoolean(KEY_HAD_WIFI, wifi != null)
                .putString(KEY_WIFI_THROTTLE, wifi ?: "")
                .putBoolean(KEY_HAD_GNSS, gnss != null)
                .putString(KEY_GNSS_FULL, gnss ?: "")
                .commit()
            putGlobal(WIFI_THROTTLE, "0")
            putGlobal(GNSS_FULL, "1")
            // Best-effort keep-alive; failures are ignored (still useful when they succeed).
            runSu("dumpsys deviceidle whitelist +$PKG")
            runSu("cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow")
            sessionOn.set(true)
            true
        }
    }

    /** Restore every global setting this session changed. Safe to call multiple times. */
    suspend fun endSession(ctx: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!sessionOn.get() && !sp(ctx).getBoolean(KEY_ACTIVE, false)) return@withLock
            restoreLocked(ctx)
        }
    }

    private fun restoreLocked(ctx: Context) {
        val sp = sp(ctx)
        if (sp.getBoolean(KEY_HAD_WIFI, false)) {
            val v = sp.getString(KEY_WIFI_THROTTLE, null)
            if (v != null) putGlobal(WIFI_THROTTLE, v)
        }
        if (sp.getBoolean(KEY_HAD_GNSS, false)) {
            val v = sp.getString(KEY_GNSS_FULL, null)
            if (v != null) putGlobal(GNSS_FULL, v)
        }
        sp.edit().clear().commit()
        sessionOn.set(false)
    }

    private fun probeUnlocked(): Boolean {
        rooted.get()?.let { return it }
        val ok = runSu("id")?.contains("uid=0") == true
        rooted.set(ok)
        return ok
    }

    private fun getGlobal(key: String): String? {
        val out = runSu("settings get global $key")?.trim() ?: return null
        if (out.isEmpty() || out.equals("null", ignoreCase = true)) return null
        return out
    }

    private fun putGlobal(key: String, value: String) {
        runSu("settings put global $key $value")
    }

    private fun runSu(cmd: String): String? = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        val code = p.waitFor()
        if (code != 0 && out.isBlank()) null else out.ifBlank { err }
    }.getOrNull()

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Whether [HIGH_SAMPLING_RATE_SENSORS] is declared (always true once in the manifest). */
    fun highRateDeclared(): Boolean = Build.VERSION.SDK_INT >= 31
}
