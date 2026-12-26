package com.lonny.sensorwidget

import android.content.Context
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * Diagnostic log of one wayfinding session (raw-ish sensor data and filter outputs) in the app's external files
 * folder, so a walk can be analysed and replayed offline:
 *   Android/data/<package>/files/waylog/way-<start>.csv (park-<start>.csv when started by parking)
 * Lines: type, elapsedRealtimeNanos at write, then fields (see the call sites). Doubles are written with 4 decimals:
 * enough for metres and degrees of heading, NOT for latitude/longitude (0.0001° ≈ 11 m), which callers pre-format.
 * Old logs beyond the newest [KEEP] are deleted. Raw sensor streams (Q, W at the sensor rate) make a log about 1 MB per minute.
 */
class WayLog(ctx: Context, started: Long, auto: Boolean = false) {
    companion object {
        const val KEEP = 20
        /** Recordings started by parking come every day; they must not push out the ones made on purpose. */
        const val KEEP_AUTO = 5
        /** Bumped when lines are added or extended: 3 = WIFI / WIFIMATCH / ROOT lines for Root Enhanced Mode. */
        const val FORMAT = 3
    }

    private val w: BufferedWriter?
    private var lastFlush = 0L
    /** Nothing is written while paused. */
    var paused = false

    init {
        w = runCatching {
            val dir = File(ctx.getExternalFilesDir(null), "waylog").apply { mkdirs() }
            val kind = if (auto) "park-" else "way-"
            dir.listFiles()?.filter { it.name.startsWith(kind) && it.name != "$kind$started.csv" }?.sortedByDescending { it.name }
                ?.drop((if (auto) KEEP_AUTO else KEEP) - 1)?.forEach { it.delete() }
            BufferedWriter(FileWriter(File(dir, "$kind$started.csv"), true), 64 * 1024)
        }.getOrNull()
    }

    fun line(type: String, vararg v: Any?) {
        if (paused) return
        val out = w ?: return
        runCatching {
            out.write(type); out.write(","); out.write(SystemClock.elapsedRealtimeNanos().toString())
            for (x in v) { out.write(","); out.write(if (x is Double) "%.4f".format(java.util.Locale.ROOT, x) else x.toString()) }
            out.write("\n")
            val now = SystemClock.elapsedRealtime()
            if (now - lastFlush > 2000) { out.flush(); lastFlush = now }
        }
    }

    fun close() { runCatching { w?.flush(); w?.close() } }
}
