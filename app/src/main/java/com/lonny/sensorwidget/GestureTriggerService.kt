package com.lonny.sensorwidget

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

enum class GestureServiceMode {
    STOPPED,
    SLEEPING_SCREEN_ON,
    WATCH_LOW_POWER,
    BURST_HIGH_FREQ,
    POCKET_PAUSED,
    CALIBRATING,
}

data class GestureLiveState(
    val running: Boolean = false,
    val mode: GestureServiceMode = GestureServiceMode.STOPPED,
    val pocketGated: Boolean = false,
    val torchOn: Boolean = false,
    val recording: Boolean = false,
    val recordingStartedAtMs: Long = 0L,
    val lastGesture: GestureType? = null,
    val lastGestureAtMs: Long = 0L,
    val lastActionSummary: String = "",
    val lastActionOk: Boolean = true,
    val hitCount: Int = 0,
)

class GestureTriggerService : Service(), SensorEventListener {
    companion object {
        private const val CHANNEL = "gesture_trigger"
        private const val NOTIF_ID = 42
        private const val ACTION_RELOAD = "com.lonny.sensorwidget.GESTURE_RELOAD"
        private const val ACTION_STOP = "com.lonny.sensorwidget.GESTURE_STOP"
        private const val ACTION_STOP_RECORDING = "com.lonny.sensorwidget.GESTURE_STOP_REC"
        private const val ACTION_TEST_WEBHOOK = "com.lonny.sensorwidget.GESTURE_TEST_WEBHOOK"

        private const val STAGE1_PERIOD_US = 20_000 // 50 Hz
        private const val STAGE1_BATCH_US = 200_000 // 200 ms hardware FIFO batch
        private const val STAGE2_PERIOD_US = 10_000 // 100 Hz
        private const val BURST_DURATION_MS = 2200L
        private const val WAKELOCK_RENEW_MS = 12 * 60_000L // renewed every 8s while listening
        private const val TYPE_OPLUS_CHOP = 33171085
        private const val TAG = "GestureTrigger"

        private val _state = MutableStateFlow(GestureLiveState())
        val state: StateFlow<GestureLiveState> = _state.asStateFlow()

        private val _waveform = MutableSharedFlow<GestureWaveformSample>(extraBufferCapacity = 64)
        val waveform: SharedFlow<GestureWaveformSample> = _waveform.asSharedFlow()

        @Volatile
        var calibrationActive: Boolean = false
            private set

        @Volatile
        var calibrationDryRun: Boolean = true
            private set

        @Volatile
        private var instance: GestureTriggerService? = null

        fun start(ctx: Context, reload: Boolean = false): Boolean = try {
            val i = Intent(ctx, GestureTriggerService::class.java)
            if (reload) i.action = ACTION_RELOAD
            ctx.startForegroundService(i)
            true
        } catch (_: Exception) {
            false
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, GestureTriggerService::class.java))
        }

        fun stopRecording(ctx: Context) {
            val svc = instance
            if (svc != null) {
                svc.handleStopRecording()
            } else {
                try {
                    ctx.startService(Intent(ctx, GestureTriggerService::class.java).apply {
                        action = ACTION_STOP_RECORDING
                    })
                } catch (_: Exception) {
                }
            }
        }

        fun testWebhook(ctx: Context, cfg: WebhookConfig) {
            val svc = instance
            if (svc != null) {
                svc.runWebhookTest(cfg)
            } else {
                val exec = GestureActionExecutor(ctx)
                exec.fireWebhook(cfg) { res ->
                    _state.value = _state.value.copy(
                        lastActionSummary = res.summary,
                        lastActionOk = res.ok,
                    )
                    exec.release()
                }
            }
        }

        fun setCalibration(ctx: Context, active: Boolean, dryRun: Boolean = true) {
            calibrationActive = active
            calibrationDryRun = dryRun
            val svc = instance
            if (svc != null) {
                svc.mainHandler.post { svc.syncSensorMode() }
            } else if (active) {
                start(ctx, reload = true)
            }
        }

        fun syncWithPrefs(ctx: Context) {
            val s = GesturePrefs.load(ctx)
            if (s.enabled || calibrationActive) {
                start(ctx, reload = true)
            } else {
                stop(ctx)
            }
        }
    }

    private lateinit var sm: SensorManager
    private lateinit var pm: PowerManager
    private lateinit var dm: DisplayManager
    private lateinit var executor: GestureActionExecutor
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engine = GestureDetectorEngine()

    private var settings = GestureSettings()
    private var screenInteractive = true
    private var stage = 0 // 0=none, 1=low-power watch, 2=high-freq burst, 3=calibration
    private var burstEndAtMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var sigMotionRegistered = false
    private var proxRegistered = false
    private var registeredAccel: Sensor? = null
    private var chopHwSensor: Sensor? = null
    private var chopHwRegistered = false
    private var lastChopHandledAtMs = 0L
    private var lastAccelEventAtMs = 0L

    private val sigMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            sigMotionRegistered = false
            if (shouldListenNow() && !engine.isPocketGated) {
                enterStage2Burst()
            }
            scheduleSigMotionIfIdle()
        }
    }

    /** ColorOS often drops non-wakeup sensor registrations after SCREEN_OFF; re-bind. */
    private val screenOffResyncRunnable = Runnable {
        if (!shouldListenNow()) return@Runnable
        Log.i(TAG, "screen-off resync sensors stage=$stage")
        enterStage1Watch()
    }

    /** If no accel sample arrives while screen-off, the OEM suspended the listener. */
    private val sensorWatchdogRunnable = object : Runnable {
        override fun run() {
            // ColorOS may skip SCREEN_ON/OFF broadcasts while the app is backgrounded
            // ("oplus skip sp"); re-read PowerManager so screen-off-only arming recovers.
            refreshScreenInteractive("watchdog")
            if (!shouldListenNow()) {
                releaseStandbyWakeLock()
                mainHandler.postDelayed(this, 8_000L)
                return
            }
            if (engine.isPocketGated) {
                // Pocket-paused: drop CPU lock but keep proximity / chop HW listening.
                releaseStandbyWakeLock()
                mainHandler.postDelayed(this, 8_000L)
                return
            }
            // Renew the timed wakelock so screen-off shake still works after 10+ minutes.
            acquireStandbyWakeLock()
            val now = SystemClock.elapsedRealtime()
            if (lastAccelEventAtMs != 0L && now - lastAccelEventAtMs > 12_000L && stage == 1) {
                Log.w(TAG, "accel watchdog: no samples for ${now - lastAccelEventAtMs}ms — re-register")
                enterStage1Watch()
            }
            mainHandler.postDelayed(this, 8_000L)
        }
    }

    /**
     * Faster path than the 8s watchdog when ColorOS drops SCREEN_ON/OFF broadcasts.
     * Display callbacks still arrive; we re-check [PowerManager.isInteractive].
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            mainHandler.post { refreshScreenInteractive("display") }
        }
    }

    private val burstTimeoutRunnable = Runnable {
        if (stage == 2 && !calibrationActive) {
            val now = SystemClock.elapsedRealtime()
            val pending = engine.onTick(now)
            if (pending != null) handleGestureDetected(pending)
            if (now >= burstEndAtMs) {
                dropToStage1OrStop()
            } else {
                mainHandler.postDelayed(this.burstTimeoutRunnableRef, (burstEndAtMs - now).coerceAtLeast(100L))
            }
        }
    }
    private val burstTimeoutRunnableRef: Runnable = burstTimeoutRunnable

    private val tripleTickRunnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        val g = engine.onTick(now)
        if (g != null) handleGestureDetected(g)
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> applyScreenInteractive(true, "broadcast")
                Intent.ACTION_SCREEN_OFF -> applyScreenInteractive(false, "broadcast")
            }
        }
    }

    /** Re-read [PowerManager.isInteractive] and arm/disarm if the cache drifted. */
    private fun refreshScreenInteractive(reason: String) {
        applyScreenInteractive(pm.isInteractive, reason)
    }

    private fun applyScreenInteractive(interactive: Boolean, reason: String) {
        if (interactive == screenInteractive) return
        Log.i(TAG, "screen interactive $screenInteractive -> $interactive ($reason)")
        screenInteractive = interactive
        if (interactive) {
            mainHandler.removeCallbacks(screenOffResyncRunnable)
            syncSensorMode()
        } else {
            syncSensorMode()
            // ColorOS may tear down listeners right as the screen turns off.
            mainHandler.removeCallbacks(screenOffResyncRunnable)
            mainHandler.postDelayed(screenOffResyncRunnable, 400L)
            mainHandler.postDelayed(screenOffResyncRunnable, 2_000L)
        }
    }

    private fun lctx() = LocaleHelper.wrap(this)

    override fun onCreate() {
        super.onCreate()
        instance = this
        sm = getSystemService(SensorManager::class.java)
        pm = getSystemService(PowerManager::class.java)
        dm = getSystemService(DisplayManager::class.java)
        executor = GestureActionExecutor(this)
        screenInteractive = pm.isInteractive
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SensorWidget:GestureBurst").apply {
            setReferenceCounted(false)
        }

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                lctx().getString(R.string.gesture_notif_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )

        promoteForeground(withMic = false)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(screenReceiver, filter)
        dm.registerDisplayListener(displayListener, mainHandler)
        mainHandler.post(sensorWatchdogRunnable)

        reloadSettings()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_RECORDING -> {
                handleStopRecording()
                return START_STICKY
            }
            ACTION_RELOAD, null -> {
                reloadSettings()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        mainHandler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        try {
            dm.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        unregisterAllSensors()
        releaseStandbyWakeLock()
        executor.release()
        _state.value = GestureLiveState(running = false, mode = GestureServiceMode.STOPPED)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun reloadSettings() {
        settings = GesturePrefs.load(this)
        engine.pocketGuard = settings.pocketGuard
        engine.cooldownMs = settings.cooldownMs
        engine.chopSensitivity = settings.chopSensitivity
        engine.tapSensitivity = settings.tapSensitivity
        engine.enableTripleTapWait = calibrationActive || settings.needsTripleTapDisambiguation()

        if (!settings.enabled && !calibrationActive && !executor.isRecording) {
            stopSelf()
            return
        }
        syncSensorMode()
    }

    private fun shouldListenNow(): Boolean {
        if (calibrationActive) return true
        if (!settings.enabled) return false
        if (settings.screenOffOnly && screenInteractive) return false
        return true
    }

    private fun syncSensorMode() {
        engine.enableTripleTapWait = calibrationActive || settings.needsTripleTapDisambiguation()

        if (!settings.enabled && !calibrationActive && !executor.isRecording) {
            stopSelf()
            return
        }

        if (calibrationActive) {
            enterCalibrationMode()
            return
        }

        if (!shouldListenNow()) {
            unregisterAllSensors()
            releaseStandbyWakeLock()
            stage = 0
            publishState(GestureServiceMode.SLEEPING_SCREEN_ON)
            return
        }

        // Start Stage 1 low-power watch
        if (stage != 1 && stage != 2) {
            enterStage1Watch()
        } else {
            // Update pocket proximity sensor if toggle changed
            syncProximitySensor()
            syncChopHardwareSensor()
            if (engine.isPocketGated) {
                if (registeredAccel != null) enterPocketPause()
                else publishState(GestureServiceMode.POCKET_PAUSED)
            } else if (registeredAccel == null) {
                enterStage1Watch()
            } else {
                acquireStandbyWakeLock()
                publishState(currentMode())
            }
        }
    }

    private fun findChopHardwareSensor(): Sensor? {
        if (chopHwSensor != null) return chopHwSensor
        val all = sm.getSensorList(Sensor.TYPE_ALL)
        chopHwSensor = all.firstOrNull { it.type == TYPE_OPLUS_CHOP }
            ?: all.firstOrNull { it.name.contains("chop", ignoreCase = true) && it.isWakeUpSensor }
        val found = chopHwSensor
        if (found != null) {
            Log.i(TAG, "qti.sensor.chop available name=" + found.name + " type=" + found.type + " wakeUp=" + found.isWakeUpSensor + " reporting=" + found.reportingMode)
        } else {
            Log.i(TAG, "qti.sensor.chop not exposed to app")
        }
        return found
    }

    private fun syncChopHardwareSensor() {
        val want = shouldListenNow() &&
            !calibrationActive &&
            settings.actionFor(GestureType.CHOP_CHOP) != GestureActionType.NONE &&
            !engine.isPocketGated
        val sensor = findChopHardwareSensor()
        if (want && sensor != null && !chopHwRegistered) {
            val ok = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            chopHwRegistered = ok
            Log.i(TAG, "register qti.sensor.chop ok=" + ok)
        } else if (!want && chopHwRegistered) {
            if (sensor != null) sm.unregisterListener(this, sensor)
            chopHwRegistered = false
            Log.i(TAG, "unregister qti.sensor.chop")
        }
    }

    private fun syncProximitySensor() {
        val prox = proximitySensor()
        if (settings.pocketGuard && prox != null && !proxRegistered) {
            sm.registerListener(this, prox, SensorManager.SENSOR_DELAY_NORMAL)
            proxRegistered = true
        } else if ((!settings.pocketGuard || prox == null) && proxRegistered) {
            if (prox != null) sm.unregisterListener(this, prox)
            proxRegistered = false
            engine.onProximity(false)
        }
    }

    private fun enterCalibrationMode() {
        if (stage == 3) {
            syncProximitySensor()
            publishState(GestureServiceMode.CALIBRATING)
            return
        }
        unregisterMotionSensors()
        releaseStandbyWakeLock()
        syncProximitySensor()
        val accel = accelSensor()
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (accel != null) {
            sm.registerListener(this, accel, STAGE2_PERIOD_US)
            registeredAccel = accel
        }
        if (gyro != null) sm.registerListener(this, gyro, STAGE2_PERIOD_US)
        stage = 3
        publishState(GestureServiceMode.CALIBRATING)
    }

    private fun accelSensor(): Sensor? {
        // Prefer wake-up accel whenever we listen screen-off so Doze delivers motion.
        val wake = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
        if (!screenInteractive && wake != null) return wake
        return wake ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    private fun proximitySensor(): Sensor? =
        sm.getDefaultSensor(Sensor.TYPE_PROXIMITY, true)
            ?: sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    private fun enterPocketPause() {
        unregisterMotionSensors()
        releaseStandbyWakeLock()
        syncProximitySensor()
        syncChopHardwareSensor()
        stage = 1
        publishState(GestureServiceMode.POCKET_PAUSED)
    }

    private fun enterStage1Watch() {
        unregisterMotionSensors()
        syncProximitySensor()
        syncChopHardwareSensor()
        if (engine.isPocketGated) {
            releaseStandbyWakeLock()
            stage = 1
            publishState(GestureServiceMode.POCKET_PAUSED)
            return
        }
        val accel = accelSensor()
        if (accel != null) {
            // Screen-off: avoid long hardware FIFO batches — MediaTek/ColorOS may not
            // flush them until the batch is full, so shakes feel "dead" after lock.
            val batchUs = if (screenInteractive) STAGE1_BATCH_US else 0
            val ok = sm.registerListener(this, accel, STAGE1_PERIOD_US, batchUs)
            registeredAccel = if (ok) accel else null
            Log.i(TAG, "stage1 accel register ok=$ok wakeUp=${accel.isWakeUpSensor} batchUs=$batchUs")
        }
        stage = 1
        lastAccelEventAtMs = SystemClock.elapsedRealtime()
        acquireStandbyWakeLock()
        scheduleSigMotionIfIdle()
        publishState(GestureServiceMode.WATCH_LOW_POWER)
    }

    private fun enterStage2Burst() {
        val now = SystemClock.elapsedRealtime()
        burstEndAtMs = now + BURST_DURATION_MS
        if (stage == 2) {
            acquireStandbyWakeLock()
            return
        }
        unregisterMotionSensors()
        syncProximitySensor()
        acquireStandbyWakeLock()
        val accel = accelSensor()
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (accel != null) {
            sm.registerListener(this, accel, STAGE2_PERIOD_US)
            registeredAccel = accel
        }
        if (gyro != null) sm.registerListener(this, gyro, STAGE2_PERIOD_US)
        stage = 2
        mainHandler.removeCallbacks(burstTimeoutRunnable)
        mainHandler.postDelayed(burstTimeoutRunnable, BURST_DURATION_MS)
        publishState(GestureServiceMode.BURST_HIGH_FREQ)
    }

    private fun dropToStage1OrStop() {
        mainHandler.removeCallbacks(burstTimeoutRunnable)
        if (calibrationActive) {
            enterCalibrationMode()
        } else if (shouldListenNow()) {
            enterStage1Watch()
        } else {
            unregisterAllSensors()
            releaseStandbyWakeLock()
            stage = 0
            publishState(GestureServiceMode.SLEEPING_SCREEN_ON)
        }
    }

    private fun scheduleSigMotionIfIdle() {
        if (sigMotionRegistered || stage != 1) return
        val sig = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) ?: return
        if (sm.requestTriggerSensor(sigMotionListener, sig)) {
            sigMotionRegistered = true
        }
    }

    private fun unregisterMotionSensors() {
        val accel = registeredAccel ?: accelSensor()
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (accel != null) sm.unregisterListener(this, accel)
        registeredAccel = null
        if (gyro != null) sm.unregisterListener(this, gyro)
        if (sigMotionRegistered) {
            val sig = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
            if (sig != null) sm.cancelTriggerSensor(sigMotionListener, sig)
            sigMotionRegistered = false
        }
    }

    private fun unregisterAllSensors() {
        sm.unregisterListener(this)
        proxRegistered = false
        registeredAccel = null
        chopHwRegistered = false
        if (sigMotionRegistered) {
            val sig = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
            if (sig != null) sm.cancelTriggerSensor(sigMotionListener, sig)
            sigMotionRegistered = false
        }
        engine.reset()
    }

    private fun acquireStandbyWakeLock() {
        try {
            val wl = wakeLock ?: return
            // Timed lock renewed by the 8s watchdog while listening. Calling acquire(timeout)
            // again while held resets the timeout (non-refcounted), so shake keeps working
            // after 10+ minutes locked without holding an indefinite wakelock forever.
            wl.acquire(WAKELOCK_RENEW_MS)
        } catch (_: Exception) {
        }
    }

    private fun releaseStandbyWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowMs = SystemClock.elapsedRealtime()
        when (event.sensor.type) {
            TYPE_OPLUS_CHOP -> handleHardwareChop(event)
            Sensor.TYPE_PROXIMITY -> {
                val v = event.values[0]
                val near = v < event.sensor.maximumRange && v < 5f
                val wasGated = engine.isPocketGated
                engine.onProximity(near)
                if (wasGated != engine.isPocketGated && !calibrationActive) {
                    if (engine.isPocketGated) {
                        enterPocketPause()
                    } else if (shouldListenNow()) {
                        enterStage1Watch()
                    } else {
                        publishState(currentMode())
                    }
                } else if (wasGated != engine.isPocketGated) {
                    publishState(currentMode())
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                engine.onGyro(nowMs, event.values[0], event.values[1], event.values[2])
            }
            Sensor.TYPE_ACCELEROMETER -> {
                lastAccelEventAtMs = nowMs
                val detected = engine.onAccel(nowMs, event.values[0], event.values[1], event.values[2])
                val sample = engine.lastSample
                if (sample != null) {
                    if (calibrationActive) {
                        _waveform.tryEmit(sample)
                    }
                    if (stage == 1 && !calibrationActive && engine.shouldWakeBurst(sample.zImpulse, sample.chopAccel)) {
                        enterStage2Burst()
                    } else if (stage == 2 && !calibrationActive && engine.shouldWakeBurst(sample.zImpulse, sample.chopAccel)) {
                        burstEndAtMs = nowMs + BURST_DURATION_MS
                    }
                }
                if (detected != null) {
                    handleGestureDetected(detected)
                } else if (engine.enableTripleTapWait) {
                    mainHandler.removeCallbacks(tripleTickRunnable)
                    mainHandler.postDelayed(tripleTickRunnable, 440L)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun handleHardwareChop(event: SensorEvent) {
        val values = event.values.joinToString(",")
        Log.i(TAG, "qti.sensor.chop fired name=" + event.sensor.name + " values=" + values + " pocket=" + engine.isPocketGated + " stage=" + stage)
        if (calibrationActive) return
        if (!shouldListenNow()) return
        if (engine.isPocketGated) return
        if (settings.actionFor(GestureType.CHOP_CHOP) == GestureActionType.NONE) return
        acquireStandbyWakeLock()
        handleGestureDetected(GestureType.CHOP_CHOP)
    }

    private fun handleGestureDetected(gesture: GestureType) {
        val nowMs = SystemClock.elapsedRealtime()
        if (gesture == GestureType.CHOP_CHOP) {
            if (lastChopHandledAtMs != 0L && nowMs - lastChopHandledAtMs < settings.cooldownMs) {
                Log.i(TAG, "drop duplicate chop within cooldown")
                return
            }
            lastChopHandledAtMs = nowMs
        }
        val nowWall = System.currentTimeMillis()
        val prev = _state.value
        _state.value = prev.copy(
            lastGesture = gesture,
            lastGestureAtMs = nowWall,
            hitCount = prev.hitCount + 1,
        )

        if (calibrationActive && calibrationDryRun) {
            executor.vibrateSuccess()
            return
        }

        val action = settings.actionFor(gesture)
        if (action == GestureActionType.NONE) return

        executor.execute(
            action = action,
            webhook = settings.webhook,
            onBeforeRecordingStart = { promoteForeground(withMic = true) },
            onResult = { res ->
                if (!res.recordingActive) {
                    promoteForeground(withMic = false)
                }
                _state.value = _state.value.copy(
                    torchOn = executor.isTorchOn,
                    recording = executor.isRecording,
                    recordingStartedAtMs = executor.recordingStartedAtMs,
                    lastActionSummary = res.summary,
                    lastActionOk = res.ok,
                )
                updateNotification()
            },
        )
    }

    private fun handleStopRecording() {
        val saved = executor.stopRecording()
        promoteForeground(withMic = false)
        _state.value = _state.value.copy(
            recording = false,
            recordingStartedAtMs = 0L,
            lastActionSummary = if (saved != null) "Saved ${saved.name}" else "Stopped",
            lastActionOk = true,
        )
        updateNotification()
        if (!settings.enabled && !calibrationActive) {
            stopSelf()
        }
    }

    private fun runWebhookTest(cfg: WebhookConfig) {
        executor.fireWebhook(cfg) { res ->
            _state.value = _state.value.copy(
                lastActionSummary = res.summary,
                lastActionOk = res.ok,
            )
        }
    }

    private fun currentMode(): GestureServiceMode = when {
        calibrationActive -> GestureServiceMode.CALIBRATING
        !shouldListenNow() -> GestureServiceMode.SLEEPING_SCREEN_ON
        engine.isPocketGated -> GestureServiceMode.POCKET_PAUSED
        stage == 2 -> GestureServiceMode.BURST_HIGH_FREQ
        stage == 1 -> GestureServiceMode.WATCH_LOW_POWER
        else -> GestureServiceMode.STOPPED
    }

    private fun publishState(mode: GestureServiceMode) {
        _state.value = _state.value.copy(
            running = true,
            mode = mode,
            pocketGated = engine.isPocketGated,
            torchOn = executor.isTorchOn,
            recording = executor.isRecording,
            recordingStartedAtMs = executor.recordingStartedAtMs,
        )
        updateNotification()
    }

    private fun promoteForeground(withMic: Boolean) {
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val type = if (Build.VERSION.SDK_INT >= 34) {
            if (withMic && hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (_: Exception) {
        }
    }

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(): Notification {
        val lc = lctx()
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, GestureActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val statusText = when {
            executor.isRecording -> lc.getString(R.string.gesture_notif_recording)
            calibrationActive -> lc.getString(R.string.gesture_notif_calibrating)
            engine.isPocketGated -> lc.getString(R.string.gesture_notif_pocket)
            !shouldListenNow() -> lc.getString(R.string.gesture_notif_screen_on_sleep)
            else -> lc.getString(R.string.gesture_notif_standby)
        }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(lc.getString(R.string.tool_gesture))
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openPi)
        if (executor.isRecording) {
            val stopPi = PendingIntent.getService(
                this, 1,
                Intent(this, GestureTriggerService::class.java).apply { action = ACTION_STOP_RECORDING },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(null, lc.getString(R.string.gesture_stop_rec), stopPi).build())
        }
        return b.build()
    }
}
