package com.lonny.sensorwidget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow

data class DriveState(
    val running: Boolean = false,
    val speedKmh: Float = 0f,
    val hasFix: Boolean = false,
    val accuracy: Float = 0f,
    val limit: Limit = Limit(null, LimitSource.NONE, null),
    val over: Boolean = false,      // above the limit
    val alerting: Boolean = false,  // reached limit + tolerance (may be below the limit when tolerance < 0)
    val dataError: Boolean = false,
)

class DriveService : Service() {
    companion object {
        private const val CHANNEL = "drive"
        private const val NOTIF_ID = 3
        val state = MutableStateFlow(DriveState())
        @Volatile var autoStarted = false; private set

        /**
         * Alert threshold = limit + tolerance. Negative tolerance alerts at/above the threshold (70, -10 -> 60);
         * zero/positive alerts once strictly above it (70, 0 -> above 70).
         */
        fun reachesAlert(kmh: Float, limit: Int, tol: Int): Boolean =
            if (tol < 0) kmh >= limit + tol else kmh > limit + tol

        fun start(ctx: Context, manual: Boolean = false): Boolean = try {
            autoStarted = !manual
            ctx.startForegroundService(Intent(ctx, DriveService::class.java)); true
        } catch (_: Exception) { false }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, DriveService::class.java)) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var limits: SpeedLimits
    private var locator: Locator? = null
    private var overCount = 0
    private var lastAlertAt = 0L
    private var lastAlertLimit: Int? = null
    private var lastAnnouncedLimit: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        limits = SpeedLimits(this, scope)
        val l = LocaleHelper.wrap(this)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, l.getString(R.string.tool_drive), NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, NOTIF_ID, notification(l.getString(R.string.waiting_gps)),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        state.value = DriveState(running = true)
        locator = Locator(this, 1000) { onLocation(it) }.also { if (!it.start()) stopSelf() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        locator?.stop()
        scope.cancel()
        state.value = DriveState(running = false)
        autoStarted = false
        super.onDestroy()
    }

    private fun onLocation(loc: Location) {
        val kmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
        val manual = DrivePrefs.manualLimit(this)
        val limit = if (manual > 0) Limit(manual, LimitSource.MANUAL, null) else limits.lookup(loc)
        val tol = DrivePrefs.tolerance(this)
        val alertable = limit.kmh != null && (limit.source != LimitSource.ESTIMATED || DrivePrefs.alertEstimated(this))
        val over = alertable && loc.accuracy < 30 && reachesAlert(kmh, limit.kmh!!, tol)
        val aboveLimit = limit.kmh != null && kmh > limit.kmh
        overCount = if (over) overCount + 1 else 0

        // Alert after 2 consecutive fixes over; repeat every 30 s while still over, or when the limit changes.
        val now = SystemClock.elapsedRealtime()
        if (overCount >= 2 && (lastAlertAt == 0L || now - lastAlertAt > 30_000 || lastAlertLimit != limit.kmh)) {
            alert(limit.kmh!!, kmh.toInt(), aboveLimit)
            lastAlertAt = now; lastAlertLimit = limit.kmh
        }
        if (!over && overCount == 0 && now - lastAlertAt > 5000) lastAlertLimit = null

        if (DrivePrefs.announceLimit(this) && limit.kmh != null && limit.source == LimitSource.OSM && limit.kmh != lastAnnouncedLimit) {
            if (lastAnnouncedLimit != null && !over && AlertSound.voiceAllowed(this)) Speaker.speak(this) { c -> c.getString(R.string.voice_limit_change, limit.kmh) }
            lastAnnouncedLimit = limit.kmh
        }

        state.value = DriveState(true, kmh, true, loc.accuracy, limit, over && aboveLimit, over, limits.lastError != null && manual == 0)
        val l = LocaleHelper.wrap(this)
        val limTxt = limit.kmh?.toString() ?: "--"
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, notification(l.getString(R.string.drive_notif, kmh.toInt(), limTxt)))
    }

    private fun alert(limit: Int, speed: Int, above: Boolean) = AlertSound.play(this, limit, speed, above)

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 2, Intent(this, DriveActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(LocaleHelper.wrap(this).getString(R.string.tool_drive))
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
