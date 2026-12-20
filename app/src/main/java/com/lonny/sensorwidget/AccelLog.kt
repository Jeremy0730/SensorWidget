package com.lonny.sensorwidget

import android.content.Context
import java.io.File
import java.util.Locale

/**
 * Raw data of one launched acceleration run, for offline analysis and replay (see AccelReplayTest):
 *   Android/data/<package>/files/accellog/accel-<wall-clock ms>.csv
 * Lines:
 *   CFG,kind,start,end,dist,rollout       TRIG,launch nanos
 *   A,t,x,y,z  accelerometer incl. gravity (m/s²)      W,t,x,y,z  gyroscope (rad/s)
 *   G,t,speed m/s,accuracy m,speed accuracy m/s
 *   GPSRES,seconds,meters,endKmh           (GNSS-only method)
 *   FUSE,seconds,meters,endKmh,lag,drift,rms,fixes   or   NOFUSE,reason
 *   SPLIT,gps|fused,name,seconds,kmh,meters
 * Only the newest 20 logs are kept.
 */
object AccelLog {
    fun write(ctx: Context, cfg: PerfConfig, rollout: Boolean, launch: Long, acc: Samples, gyro: Samples,
              fixes: List<GpsFix>, gps: PerfRun?, fused: FusionResult?, reason: String) {
        runCatching {
            val dir = File(ctx.getExternalFilesDir(null), "accellog").apply { mkdirs() }
            dir.listFiles()?.sortedByDescending { it.name }?.drop(19)?.forEach { it.delete() }
            File(dir, "accel-${System.currentTimeMillis()}.csv").bufferedWriter().use { w ->
                writeTo(w, cfg, rollout, launch, acc, gyro, fixes, gps, fused, reason)
            }
        }
    }

    internal fun writeTo(w: java.io.Writer, cfg: PerfConfig, rollout: Boolean, launch: Long, acc: Samples, gyro: Samples,
                         fixes: List<GpsFix>, gps: PerfRun?, fused: FusionResult?, reason: String) {
        fun f(x: Double) = "%.4f".format(Locale.ROOT, x)
        w.write("CFG,${cfg.kind},${cfg.start},${cfg.end},${cfg.dist},${if (rollout) 1 else 0}\n")
        w.write("TRIG,$launch\n")
        for (i in 0 until acc.n) w.write("A,${acc.t[i]},${acc.x[i]},${acc.y[i]},${acc.z[i]}\n")
        for (i in 0 until gyro.n) w.write("W,${gyro.t[i]},${gyro.x[i]},${gyro.y[i]},${gyro.z[i]}\n")
        for (g in fixes) w.write("G,${g.t},${g.speed},${g.acc},${g.speedAcc}\n")
        gps?.let { r ->
            w.write("GPSRES,${f(r.seconds)},${f(r.meters)},${f(r.endKmh)}\n")
            r.splits.forEach { w.write("SPLIT,gps,${it.name},${f(it.seconds)},${f(it.kmh)},${f(it.meters)}\n") }
        }
        if (fused != null) {
            w.write("FUSE,${f(fused.seconds)},${f(fused.meters)},${f(fused.endKmh)},${f(fused.lag)},${f(fused.drift)},${f(fused.rms)},${fused.fixes}\n")
            fused.splits.forEach { w.write("SPLIT,fused,${it.name},${f(it.seconds)},${f(it.kmh)},${f(it.meters)}\n") }
        } else w.write("NOFUSE,${reason.replace(',', ';')}\n")
    }

    /** Parse a log back (for replay). */
    class Parsed(val cfg: PerfConfig, val rollout: Boolean, val launch: Long, val acc: Samples, val gyro: Samples,
                 val fixes: List<GpsFix>, val lines: List<String>)

    fun read(file: File): Parsed {
        var cfg = PerfConfig(); var rollout = false; var launch = 0L
        val acc = Samples(); val gyro = Samples(); val fixes = ArrayList<GpsFix>(); val other = ArrayList<String>()
        file.forEachLine { l ->
            val p = l.split(',')
            when (p[0]) {
                "CFG" -> { cfg = PerfConfig(p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4].toInt()); rollout = p[5] == "1" }
                "TRIG" -> launch = p[1].toLong()
                "A" -> acc.add(p[1].toLong(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                "W" -> gyro.add(p[1].toLong(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                "G" -> fixes += GpsFix(p[1].toLong(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                else -> other += l
            }
        }
        return Parsed(cfg, rollout, launch, acc, gyro, fixes, other)
    }
}
