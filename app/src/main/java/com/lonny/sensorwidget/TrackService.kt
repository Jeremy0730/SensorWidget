package com.lonny.sensorwidget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow

data class TrackLiveState(
    val sessionId: Long,
    val type: SportType,
    val start: Long,
    val paused: Boolean,
    val autoPaused: Boolean,
    val movingMs: Long,
    val distanceM: Double,
    val speedMs: Float,
    val maxSpeedMs: Float,
    val ascentM: Double,
    val steps: Int,
    val cadence: Float,
    val kcal: Double,
    val accuracy: Float,
    val hasFix: Boolean,
    val points: List<TrackPoint>,
    val splits: List<Long>,
)

object TrackLive {
    val state = MutableStateFlow<TrackLiveState?>(null)
    /** Set when a session finishes, so the UI can open its detail page. */
    val finished = MutableStateFlow<Long?>(null)
}

class TrackService : Service(), SensorEventListener {
    companion object {
        private const val CHANNEL = "track"
        private const val NOTIF_ID = 2
        private const val ACTION_START = "start"; private const val ACTION_PAUSE = "pause"
        private const val ACTION_RESUME = "resume"; private const val ACTION_STOP = "stop"

        fun start(ctx: Context, type: SportType) = ctx.startForegroundService(
            Intent(ctx, TrackService::class.java).setAction(ACTION_START).putExtra("type", type.name))
        fun pause(ctx: Context) = ctx.startService(Intent(ctx, TrackService::class.java).setAction(ACTION_PAUSE))
        fun resume(ctx: Context) = ctx.startService(Intent(ctx, TrackService::class.java).setAction(ACTION_RESUME))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, TrackService::class.java).setAction(ACTION_STOP))
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var db: Db
    private var locator: Locator? = null
    private var sessionId = -1L
    private var type = SportType.RUN
    private var start = 0L

    private var paused = false
    private var autoPaused = false
    private var slowSince = 0L
    private var segment = 0
    private var movingMs = 0L
    private var lastTick = 0L
    private var distance = 0.0
    private var speed = 0f
    private var maxSpeed = 0f
    private var ascent = 0.0
    private var altSmooth = Double.NaN
    private var altBase = Double.NaN
    private var kcal = 0.0
    private var accuracy = 0f
    private var hasFix = false
    private var anchor: TrackPoint? = null
    private var hasStepDetector = false
    private var lastStepAt = 0L
    private var lastFixAt = 0L
    private var stepOffset = 0
    private val points = ArrayList<TrackPoint>()
    private val splits = ArrayList<Long>()
    private var lastSplitMoving = 0L
    private var stepBase = -1f
    private var steps = 0
    private val stepWindow = ArrayDeque<Pair<Long, Int>>()
    private var lastSave = 0L

    private val ticker = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val dt = now - lastTick; lastTick = now
            // No fix for 5 s (tunnel, signal loss): stop counting moving time and calories.
            if (!paused && !autoPaused && hasFix && slowSince == 0L && speed > 0f && now - lastFixAt < 5000) {
                movingMs += dt
                kcal += type.met(speed * 3.6) * TrackPrefs.weightKg(this@TrackService) * dt / 3_600_000.0
            }
            if (System.currentTimeMillis() - lastSave > 10_000) { save(); lastSave = System.currentTimeMillis() }
            publish()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        db = Db.get(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (sessionId < 0) begin(SportType.valueOf(intent.getStringExtra("type") ?: "RUN"))
            ACTION_PAUSE -> { paused = true; publish() }
            ACTION_RESUME -> { paused = false; autoPaused = false; segment++; anchor = null; publish() }
            ACTION_STOP -> finish()
            null -> if (sessionId < 0) restore() // restarted by the system after the process was killed
        }
        return START_STICKY
    }

    private fun begin(t: SportType) {
        type = t
        start = System.currentTimeMillis()
        sessionId = db.newSession(type, start)
        TrackPrefs.setActiveSession(this, sessionId)
        startRecording()
    }

    /** Continue the session that was running when the process died, from what was saved in the database. */
    private fun restore() {
        val id = TrackPrefs.activeSession(this)
        val s = if (id > 0) db.session(id) else null
        if (s == null) { TrackPrefs.setActiveSession(this, -1); stopSelf(); return }
        sessionId = s.id; type = s.type; start = s.start
        distance = s.distanceM; movingMs = s.movingMs; maxSpeed = s.maxSpeedMs; ascent = s.ascentM; kcal = s.kcal
        stepOffset = s.steps; steps = s.steps
        points.clear(); points += db.points(s.id)
        segment = (points.lastOrNull()?.segment ?: -1) + 1 // the gap is drawn as a break, not a straight line
        lastSplitMoving = movingMs
        repeat((distance / 1000).toInt()) { splits += 0L } // keep km numbering; times of earlier splits are lost
        if (!startRecording()) { finish(); return }
    }

    /** Foreground + GPS + sensors. Returns false if the system refuses the foreground service. */
    private fun startRecording(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, LocaleHelper.wrap(this).getString(R.string.tool_tracker), NotificationManager.IMPORTANCE_LOW))
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        } catch (e: Exception) { return false } // e.g. restarted in the background without location access
        locator = Locator(this, 1000) { onLocation(it) }.also { it.start() }
        val sm = getSystemService(SensorManager::class.java)
        if (stepsPermitted(this)) {
            sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            // The step detector has low latency (the counter may batch for ~10 s), so it gates "moving".
            sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let { hasStepDetector = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        }
        lastTick = SystemClock.elapsedRealtime()
        handler.post(ticker)
        return true
    }

    private fun onLocation(loc: Location) {
        accuracy = loc.accuracy
        if (loc.accuracy > 25f) { publish(); return }
        hasFix = true
        lastFixAt = SystemClock.elapsedRealtime()
        if (paused) { publish(); return }
        val now = SystemClock.elapsedRealtime()
        val p = TrackPoint(loc.time, loc.latitude, loc.longitude, loc.altitude, if (loc.hasSpeed()) loc.speed else 0f, loc.accuracy, segment)
        val a = anchor
        if (a == null) { anchor = p; commit(p); publish(); return }
        val d = Geo.distance(a.lat, a.lon, p.lat, p.lon)
        val dt = (p.t - a.t) / 1000.0
        if (dt <= 0) return

        // Moving = Doppler speed above the sport's threshold AND (for foot sports) steps in the last 4 s.
        // The step gate is what stops indoor/standing GPS drift from turning into distance.
        val doppler = if (loc.hasSpeed()) loc.speed else (d / dt).toFloat()
        val stepping = !(type != SportType.CYCLE && hasStepDetector) || now - lastStepAt < 4000
        val movingNow = doppler >= type.pauseBelowMs && stepping
        if (!movingNow) {
            speed = 0f
            if (slowSince == 0L) slowSince = now
            if (now - slowSince > 3000) autoPaused = true
            // While stopped, silently follow the fix so drift isn't added when moving resumes.
            if (autoPaused) anchor = p
            publish(); return
        }
        slowSince = 0L; autoPaused = false
        speed = doppler

        // Only commit once we've clearly left the previous point's error circle.
        if (d < maxOf(3.0, loc.accuracy * 0.75)) { publish(); return }
        if (d / dt > type.maxPlausibleMs) { anchor = p; publish(); return } // GPS jump
        val before = distance
        distance += d
        if (doppler > maxSpeed && doppler < type.maxPlausibleMs) maxSpeed = doppler
        checkSplit(before)
        updateAscent(loc)
        commit(p)
        publish()
    }

    private fun commit(p: TrackPoint) {
        points += p
        db.addPoint(sessionId, p)
        anchor = p
    }

    private fun updateAscent(loc: Location) {
        if (!loc.hasAltitude()) return
        altSmooth = if (altSmooth.isNaN()) loc.altitude else altSmooth + 0.2 * (loc.altitude - altSmooth)
        if (altBase.isNaN()) altBase = altSmooth
        if (altSmooth - altBase > 3) { if (!autoPaused) ascent += altSmooth - altBase; altBase = altSmooth }
        else if (altSmooth < altBase - 3) altBase = altSmooth
    }

    private fun checkSplit(before: Double) {
        val k = (distance / 1000).toInt()
        if (k > (before / 1000).toInt()) {
            val split = movingMs - lastSplitMoving
            lastSplitMoving = movingMs
            splits += split
            if (TrackPrefs.voiceKm(this)) {
                val avg = distance / (movingMs / 1000.0).coerceAtLeast(1.0)
                Speaker.speak(this) { c ->
                    if (type.showPace) c.getString(R.string.voice_km_pace, k, spokenDuration(c, movingMs), spokenPace(c, split))
                    else c.getString(R.string.voice_km_speed, k, spokenDuration(c, movingMs), "%.1f".format(avg * 3.6))
                }
            }
        }
    }

    private fun spokenDuration(c: Context, ms: Long): String {
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) c.getString(R.string.voice_hms, h, m, sec) else c.getString(R.string.voice_ms, m, sec)
    }

    private fun spokenPace(c: Context, splitMs: Long): String {
        val s = splitMs / 1000
        return c.getString(R.string.voice_ms, s / 60, s % 60)
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_STEP_DETECTOR) { lastStepAt = SystemClock.elapsedRealtime(); return }
        val v = e.values[0]
        if (stepBase < 0) stepBase = v
        steps = stepOffset + (v - stepBase).toInt()
        val now = SystemClock.elapsedRealtime()
        stepWindow.addLast(now to steps)
        while (stepWindow.size > 1 && now - stepWindow.first().first > 60_000) stepWindow.removeFirst()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun cadence(): Float {
        if (stepWindow.size < 2 || autoPaused || paused) return 0f
        val (t0, s0) = stepWindow.first(); val (t1, s1) = stepWindow.last()
        val min = (t1 - t0) / 60_000f
        return if (min > 0.1f) (s1 - s0) / min else 0f
    }

    private fun publish() {
        if (sessionId < 0) return
        TrackLive.state.value = TrackLiveState(
            sessionId, type, start, paused, autoPaused, movingMs, distance, speed, maxSpeed, ascent, steps, cadence(), kcal,
            accuracy, hasFix, points.toList(), splits.toList(),
        )
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun save() {
        if (sessionId < 0) return
        db.updateSession(TrackSession(sessionId, type, start, System.currentTimeMillis(), distance, movingMs, maxSpeed, ascent, steps, kcal))
    }

    private fun finish() {
        if (sessionId < 0) { stopSelf(); return }
        handler.removeCallbacks(ticker)
        locator?.stop()
        getSystemService(SensorManager::class.java).unregisterListener(this)
        save()
        val id = sessionId
        // Only discard sessions with no movement at all, and say so.
        if (points.size < 2 && distance < 1) {
            db.deleteSession(id)
            android.widget.Toast.makeText(this, LocaleHelper.wrap(this).getString(R.string.track_too_short), android.widget.Toast.LENGTH_LONG).show()
        } else TrackLive.finished.value = id
        sessionId = -1
        TrackPrefs.setActiveSession(this, -1)
        TrackLive.state.value = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (sessionId >= 0) finish()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val l = LocaleHelper.wrap(this)
        val text = "${l.getString(type.labelRes)} · ${SportFormat.km(distance)} km · ${SportFormat.duration(movingMs)}" +
            (if (paused || autoPaused) " · " + l.getString(R.string.paused) else "")
        val pi = PendingIntent.getActivity(this, 1, Intent(this, TrackerActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(l.getString(R.string.tool_tracker))
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}

object Gpx {
    fun export(ctx: Context, s: TrackSession, pts: List<TrackPoint>): android.net.Uri {
        val dir = java.io.File(ctx.cacheDir, "exports").apply { mkdirs() }
        val f = java.io.File(dir, "track_${s.id}.gpx")
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        f.bufferedWriter().use { w ->
            w.write("""<?xml version="1.0" encoding="UTF-8"?>""" + "\n")
            w.write("""<gpx version="1.1" creator="Sensor Monitor" xmlns="http://www.topografix.com/GPX/1/1">""" + "\n")
            w.write("<trk><name>${s.type.name} ${iso.format(java.util.Date(s.start))}</name><type>${s.type.name.lowercase()}</type>\n")
            pts.groupBy { it.segment }.toSortedMap().values.forEach { seg ->
                w.write("<trkseg>\n")
                seg.forEach { p ->
                    w.write("""<trkpt lat="${p.lat}" lon="${p.lon}"><ele>${"%.1f".format(java.util.Locale.US, p.alt)}</ele><time>${iso.format(java.util.Date(p.t))}</time></trkpt>""" + "\n")
                }
                w.write("</trkseg>\n")
            }
            w.write("</trk></gpx>\n")
        }
        return androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
    }
}
