package com.lonny.sensorwidget

import android.annotation.SuppressLint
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
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.math.atan2

data class SignalMapState(
    val running: Boolean = false,
    val rootActive: Boolean = false,
    val x: Double = 0.0,
    val y: Double = 0.0,
    val steps: Int = 0,
    val samples: List<HeatSample> = emptyList(),
    val filter: HeatFilter = HeatFilter.STRONGEST_WIFI,
    val filterKey: String? = null,
    val stats: HeatStats? = null,
)

/**
 * Indoor signal mapper: light PDR (steps × rotation heading into [PdrEkf]) plus Wi‑Fi / cellular samples.
 * Uses [RootHelper] to disable Wi‑Fi scan throttling while mapping; restores on stop/destroy.
 */
class SignalMapService : Service(), SensorEventListener {
    companion object {
        private const val CHANNEL = "signalmap"
        private const val NOTIF_ID = 8
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_CLEAR = "clear"
        const val ACTION_FILTER = "filter"
        val state = MutableStateFlow(SignalMapState())
        val grid = SignalHeatmapGrid()

        fun send(ctx: Context, action: String, extras: Intent.() -> Unit = {}) {
            val i = Intent(ctx, SignalMapService::class.java).setAction(action).apply(extras)
            if (action == ACTION_START) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var sm: SensorManager
    private var wifi: WifiScanner? = null
    private var ekf = PdrEkf()
    private var heading = 0.0
    private var hasRot = false
    private val rot = FloatArray(9)
    private var lastStepAt = 0L
    private var lastSampleDist = 0.0
    private var distance = 0.0
    private var steps = 0
    private var rootActive = false
    private var rootGen = 0
    private var filter = HeatFilter.STRONGEST_WIFI
    private var filterKey: String? = null
    private var running = false
    private var k = 0.48

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopMapping(); return START_NOT_STICKY }
            ACTION_CLEAR -> { grid.clear(); lastSampleDist = 0.0; publish(); }
            ACTION_FILTER -> {
                filter = runCatching { HeatFilter.valueOf(intent.getStringExtra("filter") ?: filter.name) }.getOrDefault(filter)
                filterKey = intent.getStringExtra("key")
                publish()
            }
            ACTION_START, null -> startMapping()
        }
        return START_STICKY
    }

    private fun startMapping() {
        if (running) return
        running = true
        k = WayPrefs.k(this)
        ekf = PdrEkf(); steps = 0; distance = 0.0; lastSampleDist = -1.0
        sm = getSystemService(SensorManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, LocaleHelper.wrap(this).getString(R.string.tool_signalmap), NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
        )
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (stepsPermitted(this)) sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        wifi = WifiScanner(this)
        armRoot()
        publish()
        // Seed origin sample.
        sampleNow(force = true)
    }

    private fun stopMapping() {
        if (!running) { stopSelf(); return }
        running = false
        sm.unregisterListener(this)
        wifi?.close(); wifi = null
        disarmRoot()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        publish()
        stopSelf()
    }

    private fun armRoot() {
        val gen = rootGen
        scope.launch {
            val on = RootHelper.startSession(this@SignalMapService, enabled = true, fullGnss = false)
            if (gen != rootGen) {
                RootHelper.endSession(this@SignalMapService)
                return@launch
            }
            rootActive = on
            publish()
        }
    }

    private fun disarmRoot() {
        rootGen++
        rootActive = false
        runBlocking(Dispatchers.IO) { RootHelper.endSession(this@SignalMapService) }
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rot, e.values)
                // Phone pointing: yaw from rotation matrix (game frame).
                heading = Math.toDegrees(atan2(rot[1].toDouble(), rot[4].toDouble()).let { if (it < 0) it + 2 * Math.PI else it })
                hasRot = true
            }
            Sensor.TYPE_STEP_DETECTOR -> onStep()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun onStep() {
        if (!running || !hasRot) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastStepAt < 250) return
        lastStepAt = now
        val len = WayCalib.typicalStep(k)
        ekf.step(len, heading)
        steps++; distance += len * ekf.scale
        publish()
        if (lastSampleDist < 0 || distance - lastSampleDist >= 1.2) sampleNow()
    }

    private fun sampleNow(force: Boolean = false) {
        val scanner = wifi ?: return
        if (!force && lastSampleDist >= 0 && distance - lastSampleDist < 1.0) return
        lastSampleDist = distance
        val x = ekf.x; val y = ekf.y
        scanner.scan { aps ->
            if (!running && !force) return@scan
            val rich = readWifiRich()
            val merged = if (rich.isNotEmpty()) rich else aps.map { HeatWifiAp(it.bssid, "", it.rssi, 0) }
            val cell = SignalReader.cells(this).firstOrNull()
            val conn = runCatching {
                @Suppress("DEPRECATION")
                getSystemService(WifiManager::class.java)?.connectionInfo
            }.getOrNull()
            val connectedBssid = conn?.bssid?.lowercase()
            val connectedSsid = conn?.ssid?.removeSurrounding("\"")?.takeUnless { it == "<unknown ssid>" }
            val sample = HeatSample(
                x = x, y = y, t = System.currentTimeMillis(),
                wifi = merged,
                cellDbm = cell?.dbm,
                cellType = cell?.type,
                connectedBssid = connectedBssid,
                connectedSsid = connectedSsid,
            )
            grid.add(sample)
            publish()
        }
    }

    @SuppressLint("MissingPermission")
    private fun readWifiRich(): List<HeatWifiAp> {
        if (wifi?.hasPermission() != true) return emptyList()
        val results = runCatching { getSystemService(WifiManager::class.java)?.scanResults }.getOrNull() ?: return emptyList()
        return results.mapNotNull { r ->
            val bssid = r.BSSID?.lowercase() ?: return@mapNotNull null
            if (bssid.isBlank() || bssid == "00:00:00:00:00:00") return@mapNotNull null
            @Suppress("DEPRECATION")
            val ssid = r.SSID?.takeIf { it.isNotBlank() } ?: ""
            HeatWifiAp(bssid, ssid, r.level, r.frequency)
        }.sortedByDescending { it.rssi }.distinctBy { it.bssid }.take(16)
    }

    private fun publish() {
        state.value = SignalMapState(
            running = running,
            rootActive = rootActive,
            x = ekf.x,
            y = ekf.y,
            steps = steps,
            samples = grid.samples(),
            filter = filter,
            filterKey = filterKey,
            stats = grid.stats(filter, filterKey, wifi = filter != HeatFilter.CELLULAR),
        )
        if (running) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun notification(): Notification {
        val l = LocaleHelper.wrap(this)
        val text = l.getString(R.string.signalmap_notif, grid.size, steps)
        val pi = PendingIntent.getActivity(this, 0, Intent(this, SignalMapActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(l.getString(R.string.tool_signalmap))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        if (running) {
            runCatching { sm.unregisterListener(this) }
            wifi?.close()
            disarmRoot()
        }
        scope.cancel()
        super.onDestroy()
    }
}
