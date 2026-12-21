package com.lonny.sensorwidget

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

object ParkPrefs {
    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Start recording the way back by itself when the user parks and walks off. Off until the user turns it on. */
    fun enabled(ctx: Context) = sp(ctx).getBoolean("park_auto", false)
    fun setEnabled(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("park_auto", v).apply()
    /** Only drives with Android Auto connected count (not buses, taxis or trains). */
    fun carOnly(ctx: Context) = sp(ctx).getBoolean("park_car_only", false)
    fun setCarOnly(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("park_car_only", v).apply()
}

/**
 * Tells "driving, then parked and walking away" from GNSS speed, the car connection and steps (pure, unit-tested).
 * Times are elapsedRealtime in ms. Parking is not when the car stops (that is any red light) but when, after a drive,
 * somebody walks: a run of regular steps while GNSS, if there is any, does not show a moving vehicle.
 */
class ParkDetector(private val carOnly: Boolean = false) {
    enum class Event { DROVE, PARKED, GAVE_UP }

    var driving = false; private set
    private var connected = false
    private val fast = ArrayDeque<Long>()
    private var lastDrive = 0L
    private var movingAt = Long.MIN_VALUE / 2
    private var firstStep = 0L; private var lastStep = 0L; private var steps = 0

    fun fix(t: Long, speed: Double, accuracy: Double): Event? {
        if (accuracy > MAX_ACC || speed.isNaN()) return null
        if (speed >= MOVING) { movingAt = t; steps = 0 }
        if (speed < MOVING) fast.clear()
        if (speed < DRIVE) return null
        if (driving) { lastDrive = t; return null }
        if (carOnly) return null
        fast.addLast(t); while (fast.first() < t - 60_000) fast.removeFirst()
        return if (fast.size >= 3 && t - fast.first() >= 8_000) drive(t) else null
    }

    fun car(t: Long, on: Boolean): Event? {
        if (on == connected) return null
        connected = on
        if (driving) { lastDrive = t; return null }
        return if (on) drive(t) else null
    }

    fun step(t: Long): Event? {
        if (!driving || t - movingAt < 5_000) return null
        val gap = t - lastStep
        if (steps > 0 && gap < 250) return null // bumps, and late duplicates
        if (steps == 0 || gap > 2_000) { steps = 0; firstStep = t }
        steps++; lastStep = t
        // A car still connected is most likely still being sat in (wireless Android Auto lets go a little later).
        if (steps < (if (connected) 20 else STEPS) || t - firstStep < 3_000) return null
        driving = false; steps = 0; fast.clear()
        return Event.PARKED
    }

    /** Call now and then: nobody drove or walked for long, so this drive is not going to end with a walk. */
    fun tick(t: Long): Event? {
        if (!driving || connected || t - lastDrive < GIVE_UP_MS) return null
        driving = false; steps = 0; fast.clear()
        return Event.GAVE_UP
    }

    private fun drive(t: Long): Event { driving = true; lastDrive = t; steps = 0; fast.clear(); return Event.DROVE }

    private companion object {
        const val DRIVE = 7.0      // m/s: 25 km/h, faster than anyone runs
        const val MOVING = 3.0     // m/s: not walking
        const val MAX_ACC = 30.0
        const val STEPS = 8        // about 5 m from the car
        const val GIVE_UP_MS = 30 * 60_000L
    }
}

/**
 * Runs [ParkDetector] inside [MonitorService]. Costs next to nothing while nobody drives: it listens in on fixes
 * other apps ask for (navigation), and the significant-motion sensor wakes it to look at GNSS speed for a moment.
 * While driving it keeps the CPU awake and GNSS on at a slow rate, to notice the walk away from the car.
 */
class ParkWatch(private val ctx: Context) {
    companion object {
        private const val CHANNEL = "park"
        const val NOTIF_ID = 6
        private const val PROBE_MS = 45_000L
        private const val NO_FIX_MS = 25_000L
        private const val COOLDOWN_MS = 120_000L

        fun ready(ctx: Context) = Locator.hasPermission(ctx) && Locator.hasBackground(ctx) && stepsPermitted(ctx)
    }

    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val wake = ctx.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SensorWidget:park").apply { setReferenceCounted(false) }
    private var scope: CoroutineScope? = null
    private var det = ParkDetector()
    private var carOnly = false
    private var probing = false; private var probeFixes = 0; private var probeMoving = false
    private var lastFixNs = 0L
    private var probeSteps = 0; private var nextProbe = 0L; private var failed = 0

    /** Start, stop or restart according to the settings and permissions. */
    fun sync() {
        val on = ParkPrefs.enabled(ctx) && ready(ctx)
        if (on == (scope != null) && (!on || carOnly == ParkPrefs.carOnly(ctx))) return
        stop()
        if (!on) return
        carOnly = ParkPrefs.carOnly(ctx); det = ParkDetector(carOnly)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { s ->
            s.launch { CarState.connected.collect { handle(det.car(SystemClock.elapsedRealtime(), it)) } }
        }
        if (!carOnly) { listen(LocationManager.PASSIVE_PROVIDER, 1000, passive); arm() }
    }

    fun stop() {
        scope?.cancel(); scope = null
        lm.removeUpdates(passive); lm.removeUpdates(active)
        sm.unregisterListener(stepListener); disarm()
        handler.removeCallbacksAndMessages(null)
        probing = false
        if (wake.isHeld) wake.release()
    }

    // ---- sources ----

    private val passive = LocationListener { onFix(it) }
    private val active = LocationListener { onFix(it) }

    @SuppressLint("MissingPermission")
    private fun listen(provider: String, ms: Long, l: LocationListener) {
        runCatching { lm.requestLocationUpdates(provider, ms, 0f, l, Looper.getMainLooper()) }
    }

    private fun onFix(loc: Location) {
        // Our own request also reaches the passive listener: count each fix once.
        if (scope == null || !loc.hasSpeed() || !loc.hasAccuracy() || loc.elapsedRealtimeNanos <= lastFixNs) return
        lastFixNs = loc.elapsedRealtimeNanos
        if (probing) {
            probeFixes++; if (loc.speed >= 2) probeMoving = true
            // Clearly not in a vehicle: no need to look any longer.
            if (probeFixes >= 12 && !probeMoving) { endProbe(); return }
        }
        handle(det.fix(loc.elapsedRealtimeNanos / 1_000_000, loc.speed.toDouble(), loc.accuracy.toDouble()))
    }

    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (probing && !det.driving) { if (++probeSteps >= 6) endProbe(); return } // on foot
            handle(det.step(e.timestamp / 1_000_000))
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun steps(on: Boolean) {
        sm.unregisterListener(stepListener)
        if (on) sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let { sm.registerListener(stepListener, it, SensorManager.SENSOR_DELAY_FASTEST) }
    }

    private val motion = object : TriggerEventListener() {
        override fun onTrigger(e: TriggerEvent?) {
            if (scope == null) return
            if (!det.driving && !probing && SystemClock.elapsedRealtime() >= nextProbe) probe()
            arm() // one-shot
        }
    }

    private fun arm() { sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.requestTriggerSensor(motion, it) } }
    private fun disarm() { sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.cancelTriggerSensor(motion, it) } }

    // ---- is this a vehicle? ----

    private fun probe() {
        probing = true; probeFixes = 0; probeSteps = 0; probeMoving = false
        wake.acquire(PROBE_MS + 5_000)
        steps(true)
        listen(LocationManager.GPS_PROVIDER, 1000, active)
        handler.postDelayed(noFix, NO_FIX_MS)
        handler.postDelayed(probeEnd, PROBE_MS)
    }

    private val noFix = Runnable { if (probing && probeFixes == 0) endProbe() }
    private val probeEnd = Runnable { if (probing) endProbe() }

    private fun endProbe() {
        probing = false
        handler.removeCallbacks(noFix); handler.removeCallbacks(probeEnd)
        if (det.driving) return
        lm.removeUpdates(active); steps(false)
        // Without a fix (indoors) wait longer each time, up to 5 min.
        failed = if (probeFixes == 0) failed + 1 else 0
        nextProbe = SystemClock.elapsedRealtime() + (COOLDOWN_MS * (1 + failed / 2)).coerceAtMost(300_000)
        if (wake.isHeld) wake.release()
    }

    // ---- driving, parked ----

    private val check = object : Runnable {
        override fun run() {
            handle(det.tick(SystemClock.elapsedRealtime()))
            if (det.driving) { wake.acquire(180_000); handler.postDelayed(this, 60_000) }
        }
    }

    private fun handle(e: ParkDetector.Event?) {
        when (e) {
            ParkDetector.Event.DROVE -> {
                endProbe()
                wake.acquire(180_000)
                steps(true)
                lm.removeUpdates(active); listen(LocationManager.GPS_PROVIDER, 5000, active)
                handler.removeCallbacks(check); handler.postDelayed(check, 60_000)
                // Back in the car and off: the walk recorded from the last parking is over (it stays in the history).
                val way = WayService.state.value
                if (way.auto && way.mode != WayMode.IDLE) runCatching { WayService.send(ctx, WayService.ACTION_FINISH) }
            }
            ParkDetector.Event.PARKED -> { idle(); parked() }
            ParkDetector.Event.GAVE_UP -> idle()
            null -> {}
        }
    }

    private fun idle() {
        handler.removeCallbacks(check)
        lm.removeUpdates(active); steps(false)
        nextProbe = SystemClock.elapsedRealtime() + COOLDOWN_MS; failed = 0
        // Let go a little later, so the recording service is up before the CPU may sleep.
        wake.acquire(10_000)
    }

    private fun parked() {
        if (WayService.state.value.mode != WayMode.IDLE) return // already recording, started by hand
        // Left over from a killed service: keep it instead of overwriting it.
        if (WayService.hasSession(ctx)) runCatching {
            WayHistory.archive(ctx, WayService.sessionFile(ctx), WayService.photoFile(ctx), System.currentTimeMillis())
            WayService.sessionFile(ctx).delete()
        }
        val started = runCatching { WayService.send(ctx, WayService.ACTION_START) { putExtra("auto", true) } }.isSuccess
        notifyParked(started)
    }

    private fun notifyParked(started: Boolean) {
        val l = LocaleHelper.wrap(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, l.getString(R.string.park_title), NotificationManager.IMPORTANCE_DEFAULT))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(ctx, 6, Intent(ctx, WayActivity::class.java), flags)
        fun service(code: Int, action: String) = Intent(ctx, WayService::class.java).setAction(action).putExtra("auto", true).let {
            if (action == WayService.ACTION_START) PendingIntent.getForegroundService(ctx, code, it, flags) else PendingIntent.getService(ctx, code, it, flags)
        }
        val b = Notification.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_app).setAutoCancel(true)
        if (started) b.setContentTitle(l.getString(R.string.park_started)).setContentText(l.getString(R.string.park_started_text)).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, l.getString(R.string.park_discard), service(7, WayService.ACTION_DISCARD)).build())
        // The system refused a start from the background: a tap on the notification is allowed to.
        else b.setContentTitle(l.getString(R.string.park_blocked)).setContentText(l.getString(R.string.park_blocked_text))
            .setContentIntent(service(8, WayService.ACTION_START))
        nm.notify(NOTIF_ID, b.build())
    }
}
