package com.lonny.sensorwidget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat

/**
 * Foreground service that samples battery and the sensors the widgets need, at the
 * user-chosen interval, and pushes updates to every widget.
 */
class MonitorService : Service(), SensorEventListener {
    companion object {
        private const val CHANNEL = "monitor"
        private const val NOTIF_ID = 1
        const val ACTION_RELOAD = "com.lonny.sensorwidget.RELOAD"

        fun start(ctx: Context, reload: Boolean = false): Boolean = try {
            val i = Intent(ctx, MonitorService::class.java)
            if (reload) i.action = ACTION_RELOAD
            ctx.startForegroundService(i); true
        } catch (_: Exception) { false } // background start not allowed right now (Android 12+)
    }

    private lateinit var sm: SensorManager
    private val handler = Handler(Looper.getMainLooper())
    private val gravity = FloatArray(3)
    private val geomag = FloatArray(3)
    private var hasGravity = false
    private var hasGeomag = false
    private var running = false
    private val park by lazy { ParkWatch(this) }

    private val tick = object : Runnable {
        override fun run() {
            sampleAndPublish()
            handler.postDelayed(this, Prefs.intervalSec(this@MonitorService) * 1000L)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_ON -> resume()
                Intent.ACTION_SCREEN_OFF -> if (Prefs.pauseScreenOff(c)) pause()
            }
        }
    }

    private fun lctx() = LocaleHelper.wrap(this)

    override fun onCreate() {
        super.onCreate()
        sm = getSystemService(SensorManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, lctx().getString(R.string.notif_channel), NotificationManager.IMPORTANCE_MIN))
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(lctx().getString(R.string.notif_starting)),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        CarState.observe(this) // auto-start the speed monitor when Android Auto connects
        park.sync()
        // Crash recovery for Root helpers. Charging sysfs is only restored when smart
        // charging is OFF — if it is ON, starting ChargeService must not briefly undo bypass.
        Thread {
            kotlinx.coroutines.runBlocking {
                RootHelper.recoverIfNeeded(this@MonitorService)
                SysfsChargingController().recoverIfNeeded(this@MonitorService)
            }
            if (ChargePrefs.enabled(this@MonitorService)) {
                handler.post { ChargeService.send(this@MonitorService, ChargeService.ACTION_START) }
            }
        }.start()
        if (getSystemService(PowerManager::class.java).isInteractive || !Prefs.pauseScreenOff(this)) resume() else sampleAndPublish()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD) {
            // Settings or widget configuration changed: re-evaluate sensors and refresh immediately.
            park.sync()
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, lctx().getString(R.string.notif_channel), NotificationManager.IMPORTANCE_MIN))
            if (running) { running = false; sm.unregisterListener(this); handler.removeCallbacks(tick); resume() }
            else sampleAndPublish()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pause(); park.stop()
        unregisterReceiver(screenReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Only listen to sensors that some widget actually displays. */
    private fun neededSensors(): Set<Int> {
        val used = WidgetProvider.ids(this).flatMap { Prefs.widget(this, it).let { c -> c.metrics + c.hero } }.toSet()
        val s = mutableSetOf<Int>()
        if (Metric.LUX in used) s += Sensor.TYPE_LIGHT
        if (Metric.STEPS in used && stepsPermitted(this)) s += Sensor.TYPE_STEP_COUNTER
        if (Metric.HEADING in used) { s += Sensor.TYPE_ACCELEROMETER; s += Sensor.TYPE_MAGNETIC_FIELD }
        return s
    }

    private fun resume() {
        if (running) return
        running = true
        neededSensors().mapNotNull { sm.getDefaultSensor(it) }
            .forEach { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private fun pause() {
        if (!running) return
        running = false
        sm.unregisterListener(this)
        handler.removeCallbacks(tick)
        sampleAndPublish()
    }

    private fun sampleAndPublish() {
        val b = BatteryReader.read(this)
        Store.battery = b
        Store.addHistory(b.time, b.tempC)
        if (stepsPermitted(this)) DaySteps.shown(this).takeUnless { it.isNaN() }?.let { Store.steps = it }
        WidgetProvider.updateAll(this)
        val l = lctx(); val f = Fmt(l)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(l.getString(R.string.notif_text, f.temp(b.tempC), b.level, f.thermal(b.thermalStatus))))
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(lctx().getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_LIGHT -> Store.lux = e.values[0]
            Sensor.TYPE_STEP_COUNTER -> Store.steps = DaySteps.observe(this, e.values[0])
            Sensor.TYPE_ACCELEROMETER -> { Compass.lowPass(e.values, gravity); hasGravity = true; updateAzimuth() }
            Sensor.TYPE_MAGNETIC_FIELD -> { Compass.lowPass(e.values, geomag); hasGeomag = true; updateAzimuth() }
        }
    }

    private fun updateAzimuth() {
        if (hasGravity && hasGeomag) Compass.azimuth(gravity, geomag)?.let { Store.azimuth = it }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

object Compass {
    fun lowPass(input: FloatArray, out: FloatArray, a: Float = 0.2f) {
        for (k in 0..2) out[k] = out[k] + a * (input[k] - out[k])
    }

    fun azimuth(gravity: FloatArray, geomag: FloatArray): Float? {
        val r = FloatArray(9)
        if (!SensorManager.getRotationMatrix(r, null, gravity, geomag)) return null
        val o = FloatArray(3)
        SensorManager.getOrientation(r, o)
        return (Math.toDegrees(o[0].toDouble()).toFloat() + 360f) % 360f
    }
}
