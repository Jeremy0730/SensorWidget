package com.lonny.sensorwidget

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional root helpers. Detection and every `su` call run off the UI thread.
 * Global Wi‑Fi / GNSS settings are reference-counted so Way and Signal Map can share a throttle-off
 * session without one ending the other's protection. Originals are persisted for crash recovery.
 */
object RootHelper {
    private const val PREFS = "root_session"
    private const val KEY_ACTIVE = "active"
    private const val KEY_WIFI_THROTTLE = "wifi_throttle"
    private const val KEY_GNSS_FULL = "gnss_full"
    private const val KEY_HAD_WIFI = "had_wifi"
    private const val KEY_HAD_GNSS = "had_gnss"
    private const val KEY_REFS = "refs"

    private const val WIFI_THROTTLE = "wifi_scan_throttle_enabled"
    private const val GNSS_FULL = "enable_gnss_raw_meas_full_tracking"
    private const val PKG = "com.lonny.sensorwidget"

    private val mutex = Mutex()
    private val rooted = AtomicReference<Boolean?>(null)
    private val refs = AtomicInteger(0)

    fun rootedOrNull(): Boolean? = rooted.get()
    fun isRooted(): Boolean = rooted.get() == true
    fun sessionActive(): Boolean = refs.get() > 0

    /** Non-blocking probe. Safe to call from a coroutine; caches the result. */
    suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        rooted.get()?.let { return@withContext it }
        val ok = shell.exec("id")?.contains("uid=0") == true
        rooted.set(ok)
        ok
    }

    /**
     * If a previous process died while Root helpers held global settings, restore them.
     * Call once at process start (e.g. [WayService.onCreate] / [MonitorService]).
     */
    suspend fun recoverIfNeeded(ctx: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val sp = sp(ctx)
            if (!sp.getBoolean(KEY_ACTIVE, false)) return@withLock
            restoreLocked(ctx)
            refs.set(0)
        }
    }

    /**
     * Acquire a Root Enhanced session: disable Wi‑Fi scan throttle, optionally enable full GNSS
     * tracking, and (best-effort) keep the app out of Doze / OEM freezers.
     * Reference-counted: multiple callers (Way, Signal Map) share one system change.
     */
    suspend fun startSession(ctx: Context, enabled: Boolean, fullGnss: Boolean = true): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!enabled) return@withLock false
                if (!probeUnlocked()) return@withLock false
                val n = refs.incrementAndGet()
                if (n == 1) {
                    val sp = sp(ctx)
                    val wifi = getGlobal(WIFI_THROTTLE)
                    val gnss = getGlobal(GNSS_FULL)
                    sp.edit()
                        .putBoolean(KEY_ACTIVE, true)
                        .putBoolean(KEY_HAD_WIFI, wifi != null)
                        .putString(KEY_WIFI_THROTTLE, wifi ?: "")
                        .putBoolean(KEY_HAD_GNSS, gnss != null)
                        .putString(KEY_GNSS_FULL, gnss ?: "")
                        .putInt(KEY_REFS, 1)
                        .commit()
                    putGlobal(WIFI_THROTTLE, "0")
                    if (fullGnss) putGlobal(GNSS_FULL, "1")
                    shell.exec("dumpsys deviceidle whitelist +$PKG")
                    shell.exec("cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow")
                } else {
                    sp(ctx).edit().putInt(KEY_REFS, n).apply()
                }
                true
            }
        }

    /** Release one session reference; restore globals when the last holder leaves. */
    suspend fun endSession(ctx: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val n = refs.updateAndGet { (it - 1).coerceAtLeast(0) }
            if (n == 0 && sp(ctx).getBoolean(KEY_ACTIVE, false)) restoreLocked(ctx)
            else if (n > 0) sp(ctx).edit().putInt(KEY_REFS, n).apply()
        }
    }

    /** Shared shell used by RootHelper and [SysfsChargingController] by default. */
    var shell: RootShell = SuShell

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
        refs.set(0)
    }

    private fun probeUnlocked(): Boolean {
        rooted.get()?.let { return it }
        val ok = shell.exec("id")?.contains("uid=0") == true
        rooted.set(ok)
        return ok
    }

    private fun getGlobal(key: String): String? {
        val out = shell.exec("settings get global $key")?.trim() ?: return null
        if (out.isEmpty() || out.equals("null", ignoreCase = true)) return null
        return out
    }

    private fun putGlobal(key: String, value: String) {
        shell.exec("settings put global $key $value")
    }

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun highRateDeclared(): Boolean = Build.VERSION.SDK_INT >= 31
}
