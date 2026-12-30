package com.lonny.sensorwidget

import android.app.AlarmManager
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
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.sqrt

data class ChargeLog(val t: Long, val text: String)

data class ChargeState(
    val running: Boolean = false,
    val rooted: Boolean? = null,
    val nodePath: String? = null,
    val nodeKind: String? = null,
    val mode: ChargeMode = ChargeMode.ALLOW,
    val reason: ChargeReason = ChargeReason.NONE,
    val tempC: Float = Float.NaN,
    val level: Int = -1,
    val currentMa: Int? = null,
    val plugged: Boolean = false,
    val pluggedUsb: Boolean = false,
    val plugSource: Int = 0,
    val adbEnabled: Boolean = false,
    val flat: Boolean = false,
    val still: Boolean = false,
    val lux: Float = Float.NaN,
    val nightScene: Boolean = false,
    val preAlarm: Boolean = false,
    val suspended: Boolean = false,
    val readOnly: Boolean = true,
    val log: List<ChargeLog> = emptyList(),
)

object ChargePrefs {
    private fun p(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun enabled(c: Context) = p(c).getBoolean("chg_on", false)
    fun setEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean("chg_on", v).apply()
    fun thermalC(c: Context) = p(c).getFloat("chg_thermal", 38f)
    fun setThermalC(c: Context, v: Float) = p(c).edit().putFloat("chg_thermal", v).apply()
    fun hysteresisC(c: Context) = p(c).getFloat("chg_hyst", 3f)
    fun setHysteresisC(c: Context, v: Float) = p(c).edit().putFloat("chg_hyst", v).apply()
    fun nightCap(c: Context) = p(c).getBoolean("chg_night", true)
    fun setNightCap(c: Context, v: Boolean) = p(c).edit().putBoolean("chg_night", v).apply()
    fun nightPercent(c: Context) = p(c).getInt("chg_night_pct", 80)
    fun setNightPercent(c: Context, v: Int) = p(c).edit().putInt("chg_night_pct", v).apply()
    fun preAlarmMin(c: Context) = p(c).getInt("chg_prealarm", 30)
    fun setPreAlarmMin(c: Context, v: Int) = p(c).edit().putInt("chg_prealarm", v).apply()
    fun usbDebugBypass(c: Context) = p(c).getBoolean("chg_usb_adb_bypass", false)
    fun setUsbDebugBypass(c: Context, v: Boolean) = p(c).edit().putBoolean("chg_usb_adb_bypass", v).apply()
    fun manualBypass(c: Context) = p(c).getBoolean("chg_manual_bypass", false)
    fun setManualBypass(c: Context, v: Boolean) = p(c).edit().putBoolean("chg_manual_bypass", v).apply()
}

/**
 * Applies [ChargePolicy] using battery / IMU / light / next-alarm / USB+ADB inputs and [SysfsChargingController].
 * Without root: runs read-only (status + policy preview) and never mutates sysfs.
 */
class ChargeService : Service(), SensorEventListener {
    companion object {
        private const val CHANNEL = "charge"
        private const val NOTIF_ID = 7
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_RELOAD = "reload"
        val state = MutableStateFlow(ChargeState())

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, ChargeService::class.java).setAction(action)
            if (action == ACTION_START) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun isUsbPlugged(plugged: Int): Boolean =
            plugged == BatteryManager.BATTERY_PLUGGED_USB ||
                (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0

        fun isAdbEnabled(ctx: Context): Boolean =
            runCatching { Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1 }
                .getOrDefault(false)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var sm: SensorManager
    private val handler = Handler(Looper.getMainLooper())
    private val policy = ChargePolicy()
    private val ctrl = SysfsChargingController()
    private val logs = ArrayDeque<ChargeLog>()
    private var lux = Float.NaN
    private var gx = 0f; private var gy = 0f; private var gz = 9.8f
    private var stillSince = 0L
    private var lastMode = ChargeMode.ALLOW
    private var rooted: Boolean? = null
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            // Periodic ensure(): charger firmware on ColorOS/Oplus often rewrites the
            // sysfs node after PD negotiation; without re-check, bypass silently dies.
            tickOnce(forceRewrite = false)
            handler.postDelayed(this, 5_000)
        }
    }

    private val powerEvents = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_DISCONNECTED -> {
                    // Charger gone: release suspend so the next plug starts clean,
                    // but keep recovery/boot-persist metadata when the feature stays on.
                    if (ctrl.node != null) {
                        runBlocking(Dispatchers.IO) {
                            ctrl.applyAllow()
                            if (policy.config.enabled) ctrl.saveRecovery(this@ChargeService)
                            else {
                                ctrl.restoreOriginal()
                                ctrl.clearRecovery(this@ChargeService)
                                withContext(NonCancellable) { ChargeBootPersist.clear() }
                            }
                        }
                        log("restore (unplug)")
                    }
                    lastMode = ChargeMode.ALLOW
                    tickOnce()
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    // OEM charger drivers often reset sysfs on plug — force re-ensure.
                    tickOnce(forceRewrite = true)
                }
                Intent.ACTION_BATTERY_CHANGED -> tickOnce()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sm = getSystemService(SensorManager::class.java)
        scope.launch {
            RootHelper.recoverIfNeeded(this@ChargeService)
            // When smart charging is enabled, recoverIfNeeded only reloads node metadata
            // (does NOT restore charging). When disabled, it restores a crashed suspend.
            ctrl.recoverIfNeeded(this@ChargeService)
            rooted = RootHelper.probe()
            publish()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        registerReceiver(powerEvents, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopManager(); return START_NOT_STICKY }
            ACTION_RELOAD -> {
                loadConfig()
                if (running) tickOnce()
            }
            ACTION_START, null -> startManager()
        }
        return START_STICKY
    }

    private fun startManager() {
        if (running) { loadConfig(); tickOnce(); return }
        running = true
        loadConfig()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, LocaleHelper.wrap(this).getString(R.string.tool_charge), NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        sm.getDefaultSensor(Sensor.TYPE_LIGHT)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        sm.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        scope.launch {
            rooted = RootHelper.probe()
            if (rooted == true && policy.config.enabled) {
                if (ctrl.node == null) ctrl.probe()
                ctrl.saveRecovery(this@ChargeService)
            }
            // Always rewrite/delete service.d to match prefs (kills leftover 1.0.17 scripts).
            ChargeBootPersist.reconcileFromPrefs(this@ChargeService, ctrl)
            publish()
            tickOnce(forceRewrite = true)
        }
        handler.post(tick)
        log("started")
    }

    private fun stopManager() {
        running = false
        handler.removeCallbacks(tick)
        sm.unregisterListener(this)
        restoreCharging("stop")
        // NonCancellable: must remove service.d even if the service scope is tearing down.
        scope.launch { withContext(NonCancellable) { ChargeBootPersist.clear() } }
        policy.reset()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        state.value = ChargeState(rooted = rooted)
        stopSelf()
    }

    private fun loadConfig() {
        policy.config = ChargeConfig(
            enabled = ChargePrefs.enabled(this),
            thermalLimitC = ChargePrefs.thermalC(this),
            thermalHysteresisC = ChargePrefs.hysteresisC(this),
            nightCapEnabled = ChargePrefs.nightCap(this),
            nightCapPercent = ChargePrefs.nightPercent(this),
            nightResumePercent = (ChargePrefs.nightPercent(this) - 5).coerceAtLeast(50),
            preAlarmMinutes = ChargePrefs.preAlarmMin(this),
            usbDebugBypassEnabled = ChargePrefs.usbDebugBypass(this),
            manualBypassEnabled = ChargePrefs.manualBypass(this),
        )
        if (!policy.config.enabled) {
            restoreCharging("disabled")
            scope.launch { withContext(NonCancellable) { ChargeBootPersist.clear() } }
            policy.reset()
        } else {
            // Prefs may have changed (e.g. toggled manual bypass) — refresh boot script.
            scope.launch { ChargeBootPersist.reconcileFromPrefs(this@ChargeService, ctrl) }
        }
        publish()
    }

    private fun tickOnce(forceRewrite: Boolean = false) {
        val bat = BatteryReader.read(this)
        val now = SystemClock.elapsedRealtime()
        val flat = abs(gz) > 8.5f && abs(gx) < 2.5f && abs(gy) < 2.5f
        val still = stillSince != 0L && now - stillSince > 8_000
        val alarm = nextAlarmMs()
        val usb = isUsbPlugged(bat.plugged)
        val adb = isAdbEnabled(this)
        val sense = ChargeSense(
            plugged = bat.plugged != 0,
            level = bat.level,
            tempC = bat.tempC,
            flat = flat,
            still = still,
            lux = lux,
            msToAlarm = alarm,
            pluggedUsb = usb,
            adbEnabled = adb,
        )
        val d = policy.decide(sense)
        applyDecision(d, forceRewrite = forceRewrite)
        publish(
            temp = bat.tempC, level = bat.level, current = bat.currentMa,
            plugged = bat.plugged != 0, pluggedUsb = usb, plugSource = bat.plugged,
            adbEnabled = adb, flat = flat, still = still, decision = d,
        )
    }

    private fun applyDecision(d: ChargeDecision, forceRewrite: Boolean = false) {
        val wantRoot = rooted == true && policy.config.enabled
        if (!wantRoot) {
            // Do not latch lastMode when we could not write — otherwise a later successful
            // probe skips ensure() because lastMode already matches the decision.
            return
        }
        if (ctrl.node == null && ctrl.probe() == null) return

        val wantSuspend = d.mode == ChargeMode.SUSPEND || d.mode == ChargeMode.THROTTLE
        val needsWrite = forceRewrite ||
            lastMode != d.mode ||
            ctrl.suspended != wantSuspend ||
            !ctrl.matchesDesired(wantSuspend)

        if (!needsWrite) {
            lastMode = d.mode
            return
        }

        val ok = ctrl.ensure(wantSuspend)
        if (ok) {
            log(if (wantSuspend) "suspend (${d.reason.name.lowercase()})" else "resume (${d.reason.name.lowercase()})")
            ctrl.saveRecovery(this)
            scope.launch {
                when {
                    !policy.config.enabled -> withContext(NonCancellable) { ChargeBootPersist.clear() }
                    // Persist suspend across reboot so KernelSU service.d can re-apply before the app starts.
                    wantSuspend -> ChargeBootPersist.sync(ctrl, suspended = true)
                    // Unplugged / floor while manual/USB bypass stays on: keep the last suspend payload.
                    policy.config.manualBypassEnabled || policy.config.usbDebugBypassEnabled -> Unit
                    // Thermal/night-only: do not leave a stale boot-time suspend.
                    else -> withContext(NonCancellable) { ChargeBootPersist.clear() }
                }
            }
            lastMode = d.mode
        }
    }

    private fun restoreCharging(why: String) {
        if (ctrl.node != null || ctrl.suspended) {
            runBlocking(Dispatchers.IO) {
                ctrl.restoreOriginal()
                ctrl.clearRecovery(this@ChargeService)
            }
            log("restore ($why)")
        }
    }

    private fun nextAlarmMs(): Long? {
        val am = getSystemService(AlarmManager::class.java) ?: return null
        val next = am.nextAlarmClock ?: return null
        val at = next.triggerTime - System.currentTimeMillis()
        return if (at >= 0) at else null
    }

    private var gyroMag = 0.0
    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_LIGHT -> lux = e.values[0]
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                gx = e.values[0]; gy = e.values[1]; gz = e.values[2]
            }
            Sensor.TYPE_GYROSCOPE -> {
                gyroMag = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble()
                val now = SystemClock.elapsedRealtime()
                if (gyroMag < 0.03) {
                    if (stillSince == 0L) stillSince = now
                } else stillSince = 0L
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun log(msg: String) {
        logs.addFirst(ChargeLog(System.currentTimeMillis(), msg))
        while (logs.size > 30) logs.removeLast()
    }

    private fun publish(
        temp: Float = state.value.tempC,
        level: Int = state.value.level,
        current: Int? = state.value.currentMa,
        plugged: Boolean = state.value.plugged,
        pluggedUsb: Boolean = state.value.pluggedUsb,
        plugSource: Int = state.value.plugSource,
        adbEnabled: Boolean = state.value.adbEnabled,
        flat: Boolean = state.value.flat,
        still: Boolean = state.value.still,
        decision: ChargeDecision? = null,
    ) {
        val d = decision
        state.value = ChargeState(
            running = running,
            rooted = rooted,
            nodePath = ctrl.node?.path,
            nodeKind = ctrl.node?.kind?.name,
            mode = d?.mode ?: lastMode,
            reason = d?.reason ?: ChargeReason.NONE,
            tempC = temp,
            level = level,
            currentMa = current,
            plugged = plugged,
            pluggedUsb = pluggedUsb,
            plugSource = plugSource,
            adbEnabled = adbEnabled,
            flat = flat,
            still = still,
            lux = lux,
            nightScene = d?.nightScene ?: false,
            preAlarm = d?.preAlarm ?: false,
            suspended = ctrl.suspended,
            readOnly = rooted != true || ctrl.node == null,
            log = logs.toList(),
        )
        if (running) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun notification(): Notification {
        val l = LocaleHelper.wrap(this)
        val text = when {
            !running -> l.getString(R.string.charge_idle)
            state.value.readOnly -> l.getString(R.string.charge_readonly)
            state.value.mode == ChargeMode.SUSPEND -> when (state.value.reason) {
                ChargeReason.USB_DEBUG_BYPASS -> l.getString(R.string.charge_badge_usb_debug)
                ChargeReason.MANUAL_BYPASS -> l.getString(R.string.charge_badge_bypass)
                ChargeReason.THERMAL -> l.getString(R.string.charge_badge_thermal)
                ChargeReason.NIGHT_CAP -> l.getString(R.string.charge_badge_night)
                else -> l.getString(R.string.charge_suspended)
            }
            else -> l.getString(R.string.charge_allowing)
        }
        val pi = PendingIntent.getActivity(this, 0, Intent(this, ChargeActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(l.getString(R.string.tool_charge))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        runCatching { unregisterReceiver(powerEvents) }
        sm.unregisterListener(this)
        restoreCharging("destroy")
        scope.cancel()
        super.onDestroy()
    }
}
