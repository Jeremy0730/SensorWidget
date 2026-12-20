package com.lonny.sensorwidget

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

enum class SportType(val labelRes: Int, val pauseBelowMs: Float, val maxPlausibleMs: Float, val showPace: Boolean) {
    RUN(R.string.sport_run, 0.6f, 12f, true),
    WALK(R.string.sport_walk, 0.4f, 6f, true),
    CYCLE(R.string.sport_cycle, 1.5f, 30f, false),
    HIKE(R.string.sport_hike, 0.3f, 6f, true);

    /** Rough MET by speed (Compendium of Physical Activities). */
    fun met(speedKmh: Double): Double = when (this) {
        RUN -> (speedKmh * 1.0).coerceIn(6.0, 16.0)
        WALK -> when { speedKmh < 4 -> 2.8; speedKmh < 5.5 -> 3.5; else -> 4.8 }
        CYCLE -> when { speedKmh < 16 -> 4.0; speedKmh < 20 -> 6.8; speedKmh < 25 -> 8.0; else -> 10.0 }
        HIKE -> 6.0
    }
}

data class TrackSession(
    val id: Long, val type: SportType, val start: Long, val end: Long,
    val distanceM: Double, val movingMs: Long, val maxSpeedMs: Float, val ascentM: Double,
    val steps: Int, val kcal: Double,
) {
    val avgSpeedMs: Double get() = if (movingMs > 0) distanceM / (movingMs / 1000.0) else 0.0
}

data class TrackPoint(val t: Long, val lat: Double, val lon: Double, val alt: Double, val speed: Float, val acc: Float, val segment: Int)

/** A split inside a performance run: name like "60" (km/h) or "201m", time from start, speed there (km/h), distance there (m). */
data class PerfSplit(val name: String, val seconds: Double, val kmh: Double, val meters: Double)

/** kind 0 = speed range (startKmh -> target km/h), 1 = distance (target metres from a standstill). */
data class PerfRun(
    val id: Long, val time: Long, val kind: Int, val startKmh: Int, val target: Int,
    val seconds: Double, val meters: Double, val endKmh: Double, val peakG: Double, val gpsHz: Double,
    val splits: List<PerfSplit>,
    /** [ROLLOUT], [FUSED] bits. */
    val flags: Int = 0,
    /** GNSS speed latency removed by the fusion (s). */
    val gpsLag: Double = 0.0,
) {
    val rollout get() = flags and ROLLOUT != 0
    val fused get() = flags and FUSED != 0
    val key get() = "$kind:$startKmh:$target:$rollout"
    val label get() = if (kind == 0) "$startKmh–$target km/h" else "$target m"

    companion object {
        const val ROLLOUT = 1
        const val FUSED = 2
        fun encode(l: List<PerfSplit>) = l.joinToString(";") { "${it.name},${it.seconds},${it.kmh},${it.meters}" }
        fun decode(s: String?) = s.orEmpty().split(';').mapNotNull { e ->
            e.split(',').takeIf { it.size == 4 }?.let { PerfSplit(it[0], it[1].toDouble(), it[2].toDouble(), it[3].toDouble()) }
        }
    }
}

class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "data.db", null, 3) {
    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context) = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE session(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, start INTEGER, end INTEGER,
            distance REAL, moving INTEGER, max_speed REAL, ascent REAL, steps INTEGER, kcal REAL)""")
        db.execSQL("""CREATE TABLE point(session INTEGER, t INTEGER, lat REAL, lon REAL, alt REAL, speed REAL, acc REAL, seg INTEGER)""")
        db.execSQL("CREATE INDEX point_session ON point(session, t)")
        createPerf(db)
    }

    private fun createPerf(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE perf(id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER, kind INTEGER, start_kmh INTEGER,
            target INTEGER, seconds REAL, meters REAL, end_kmh REAL, peak_g REAL, gps_hz REAL, splits TEXT,
            flags INTEGER DEFAULT 0, gps_lag REAL DEFAULT 0)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createPerf(db)
            // Carry v1 0–100 runs over.
            db.execSQL("""INSERT INTO perf(time, kind, start_kmh, target, seconds, meters, end_kmh, peak_g, gps_hz, splits)
                SELECT time, 0, 0, 100, t100, IFNULL(dist100, 0), 100, peak_g, gps_hz,
                  IFNULL('50,' || t50 || ',50.0,0.0', '') || IFNULL(';60,' || t60 || ',60.0,0.0', '')
                FROM accel WHERE t100 IS NOT NULL""")
            db.execSQL("DROP TABLE IF EXISTS accel")
        }
        if (oldVersion == 2) { // (a v1 database got the new perf table above)
            db.execSQL("ALTER TABLE perf ADD COLUMN flags INTEGER DEFAULT 0")
            db.execSQL("ALTER TABLE perf ADD COLUMN gps_lag REAL DEFAULT 0")
        }
    }

    fun newSession(type: SportType, start: Long): Long = writableDatabase.insert("session", null, ContentValues().apply {
        put("type", type.name); put("start", start); put("end", start); put("distance", 0.0); put("moving", 0L)
        put("max_speed", 0f); put("ascent", 0.0); put("steps", 0); put("kcal", 0.0)
    })

    fun updateSession(s: TrackSession) {
        writableDatabase.update("session", ContentValues().apply {
            put("end", s.end); put("distance", s.distanceM); put("moving", s.movingMs); put("max_speed", s.maxSpeedMs)
            put("ascent", s.ascentM); put("steps", s.steps); put("kcal", s.kcal)
        }, "id=?", arrayOf(s.id.toString()))
    }

    fun addPoint(session: Long, p: TrackPoint) {
        writableDatabase.insert("point", null, ContentValues().apply {
            put("session", session); put("t", p.t); put("lat", p.lat); put("lon", p.lon); put("alt", p.alt)
            put("speed", p.speed); put("acc", p.acc); put("seg", p.segment)
        })
    }

    fun deleteSession(id: Long) {
        writableDatabase.delete("point", "session=?", arrayOf(id.toString()))
        writableDatabase.delete("session", "id=?", arrayOf(id.toString()))
    }

    fun sessions(): List<TrackSession> = readableDatabase.rawQuery("SELECT * FROM session ORDER BY start DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(readSession(c)) }
    }

    fun session(id: Long): TrackSession? = readableDatabase.rawQuery("SELECT * FROM session WHERE id=?", arrayOf(id.toString())).use { c ->
        if (c.moveToFirst()) readSession(c) else null
    }

    private fun readSession(c: android.database.Cursor) = TrackSession(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        type = runCatching { SportType.valueOf(c.getString(c.getColumnIndexOrThrow("type"))) }.getOrDefault(SportType.RUN),
        start = c.getLong(c.getColumnIndexOrThrow("start")), end = c.getLong(c.getColumnIndexOrThrow("end")),
        distanceM = c.getDouble(c.getColumnIndexOrThrow("distance")), movingMs = c.getLong(c.getColumnIndexOrThrow("moving")),
        maxSpeedMs = c.getFloat(c.getColumnIndexOrThrow("max_speed")), ascentM = c.getDouble(c.getColumnIndexOrThrow("ascent")),
        steps = c.getInt(c.getColumnIndexOrThrow("steps")), kcal = c.getDouble(c.getColumnIndexOrThrow("kcal")),
    )

    fun points(session: Long): List<TrackPoint> =
        readableDatabase.rawQuery("SELECT t,lat,lon,alt,speed,acc,seg FROM point WHERE session=? ORDER BY t", arrayOf(session.toString())).use { c ->
            buildList { while (c.moveToNext()) add(TrackPoint(c.getLong(0), c.getDouble(1), c.getDouble(2), c.getDouble(3), c.getFloat(4), c.getFloat(5), c.getInt(6))) }
        }

    fun addPerf(r: PerfRun): Long = writableDatabase.insert("perf", null, ContentValues().apply {
        put("time", r.time); put("kind", r.kind); put("start_kmh", r.startKmh); put("target", r.target)
        put("seconds", r.seconds); put("meters", r.meters); put("end_kmh", r.endKmh)
        put("peak_g", r.peakG); put("gps_hz", r.gpsHz); put("splits", PerfRun.encode(r.splits))
        put("flags", r.flags); put("gps_lag", r.gpsLag)
    })

    fun perfRuns(): List<PerfRun> = readableDatabase.rawQuery(
        "SELECT id,time,kind,start_kmh,target,seconds,meters,end_kmh,peak_g,gps_hz,splits,flags,gps_lag FROM perf ORDER BY time DESC LIMIT 100", null).use { c ->
        buildList {
            while (c.moveToNext()) add(PerfRun(c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getDouble(5),
                c.getDouble(6), c.getDouble(7), c.getDouble(8), c.getDouble(9), PerfRun.decode(c.getString(10)), c.getInt(11), c.getDouble(12)))
        }
    }

    fun deletePerf(id: Long) = writableDatabase.delete("perf", "id=?", arrayOf(id.toString()))
}
