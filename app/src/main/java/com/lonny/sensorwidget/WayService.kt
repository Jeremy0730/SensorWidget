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
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

private fun sq(a: Double) = a * a

enum class WayMode { IDLE, RECORDING, RETURNING }
enum class ReturnKind { BACKTRACK, SHORTEST }

/**
 * What the heading pipeline sees, for the 3D debug page. Bearings are degrees clockwise from north in the walking
 * frame (true north once the heading is absolute); [rot] is the attitude (device → game frame, row-major) and
 * [off] turns game-frame bearings into that frame.
 */
class WayDebug(
    val t: Long,
    val rot: FloatArray,
    val off: Double,
    val absolute: Boolean,
    val pointing: Double,
    val walk: Double,
    val grip: Double,
    val accel: Double?,
    val accelQuality: Double,
    val gps: Double?,
    val gpsSpeed: Float,
    val gpsAcc: Float?,
    val compass: Double?,
    val viewing: Boolean,
    val regripping: Boolean,
    val relocks: Int,
    val lastRelockAgoS: Double?,
    val gaps: Int,
    val steps: Int,
    val ownSteps: Int,
    val bias: Double,
)

data class WayState(
    val mode: WayMode = WayMode.IDLE,
    val steps: Int = 0,
    val distance: Double = 0.0,
    val x: Double = 0.0,
    val y: Double = 0.0,
    val floor: Int = 0,
    /** Where the top of the phone points, in the track frame (degrees from north once the compass was trusted). */
    val heading: Double = 0.0,
    val compassOk: Boolean = false,
    val absolute: Boolean = false,
    val gpsAccuracy: Float? = null,
    val hasBaro: Boolean = false,
    val trail: List<WPt> = emptyList(),
    val note: String = "",
    val photo: String? = null,
    val started: Long = 0L,
    val kind: ReturnKind = ReturnKind.BACKTRACK,
    val route: List<RPt> = emptyList(),
    val instrs: List<Instr> = emptyList(),
    val progress: Progress? = null,
    val arrived: Boolean = false,
    val planning: Boolean = false,
    /** Last automatic floor change, so the UI can ask for confirmation. */
    val floorEvent: Pair<Int, FloorVia>? = null,
    val marks: List<Mark> = emptyList(),
    /** Loop-closure accuracy test: walk a loop and tell the app when you are back at the start. */
    val test: Boolean = false,
    val gridAxis: Double? = null,
    /** Learned gyro drift, degrees per minute. */
    val driftPerMin: Double = 0.0,
    val stepLen: Double = 0.68,
    val still: Boolean = false,
    /** 1-σ uncertainty of the walking direction, degrees. */
    val headingSigma: Double = 8.0,
    /** GPS is currently good enough to steer by (outdoors). */
    val outdoors: Boolean = false,
    /** Where the walker actually went on the way back (the route need not be followed). */
    val back: List<WPt> = emptyList(),
    /** Left the route on purpose (outdoors): guiding in a straight line to the start instead. */
    val direct: Boolean = false,
    /** Ties the track frame to the map, once it is north-up and GPS has been seen. */
    val geo: GeoRef? = null,
    /** Started by itself after parking ([ParkWatch]). */
    val auto: Boolean = false,
    /** Root Enhanced Mode is armed for this session (toggle on + root available). */
    val rootActive: Boolean = false,
    /** Outbound Wi‑Fi fingerprint anchors collected this session. */
    val wifiAnchors: Int = 0,
    /** High-confidence Wi‑Fi matches applied while returning. */
    val wifiMatches: Int = 0,
)

/** Local track frame (metres, north-up) ↔ latitude / longitude: track point ([ax0], [ay0]) is at ([lat0], [lon0]). */
data class GeoRef(val lat0: Double, val lon0: Double, val ax0: Double, val ay0: Double) {
    fun lat(y: Double) = lat0 + (y - ay0) / 110_540.0
    fun lon(x: Double) = lon0 + (x - ax0) / (111_320.0 * kotlin.math.cos(Math.toRadians(lat0)))
}

/** A user-marked landmark ("lift lobby", "pillar C-12") at its recorded position. */
data class Mark(val id: Int, val x: Double, val y: Double, val floor: Int, val label: String, val t: Long)

data class ClosureResult(val errorM: Double, val walkedM: Double, val steps: Int, val floorOff: Int, val t: Long) {
    val percent get() = WayCalib.closurePercent(errorM, walkedM)
}

object WayPrefs {
    private fun p(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun heightCm(c: Context) = p(c).getInt("way_height", 0)
    fun k(c: Context) = p(c).getFloat("way_k", 0f).toDouble().takeIf { it > 0 } ?: heightCm(c).takeIf { it > 0 }?.let { WayCalib.kForHeight(it) } ?: 0.48
    /** How K was last set: "", "height", "walk" or "gps". */
    /** Earth's field strength (µT) where the user last had GPS; 0 if unknown. */
    fun field(c: Context) = p(c).getFloat("way_field", 0f).toDouble()
    fun setField(c: Context, uT: Double) { p(c).edit().putFloat("way_field", uT.toFloat()).apply() }
    /** What [GyroBias] learned, for this phone only (settings may be restored from a backup of another one). */
    fun gyroBias(c: Context): DoubleArray? = p(c).getString("way_gyro_bias", null)?.split('|')?.takeIf { it.size == 2 && it[0] == Build.MODEL }
        ?.let { s -> runCatching { s[1].split(',').map { it.toDouble() }.toDoubleArray() }.getOrNull() }
    fun setGyroBias(c: Context, a: DoubleArray) { p(c).edit().putString("way_gyro_bias", Build.MODEL + "|" + a.joinToString(",")).apply() }
    fun kSource(c: Context) = p(c).getString("way_k_src", "").orEmpty()
    fun setK(c: Context, k: Double, src: String) { p(c).edit().putFloat("way_k", k.toFloat()).putString("way_k_src", src).apply() }
    fun setHeight(c: Context, cm: Int) { p(c).edit().putInt("way_height", cm).apply(); setK(c, WayCalib.kForHeight(cm), "height") }

    fun tests(c: Context): List<ClosureResult> = runCatching {
        val a = JSONArray(p(c).getString("way_tests", "[]"))
        (0 until a.length()).map { a.getJSONArray(it).let { r -> ClosureResult(r.getDouble(0), r.getDouble(1), r.getInt(2), r.getInt(3), r.getLong(4)) } }
    }.getOrDefault(emptyList())

    fun addTest(c: Context, r: ClosureResult) {
        val all = (listOf(r) + tests(c)).take(20)
        val a = JSONArray(); all.forEach { a.put(JSONArray().put(it.errorM).put(it.walkedM).put(it.steps).put(it.floorOff).put(it.t)) }
        p(c).edit().putString("way_tests", a.toString()).apply()
    }
    fun clearTests(c: Context) { p(c).edit().remove("way_tests").apply() }

    /** Opt-in Root Enhanced Mode for Way (Wi‑Fi anchors, scan throttle off, full GNSS, keep-alive). */
    fun rootEnhanced(c: Context) = p(c).getBoolean("way_root", false)
    fun setRootEnhanced(c: Context, v: Boolean) = p(c).edit().putBoolean("way_root", v).apply()
}

/**
 * "Find my way back": pedestrian dead reckoning (steps × step length along the fused heading), fused with GPS when
 * it is good, plus floor tracking (barometer if present, otherwise lift detection from vertical acceleration).
 * Records a trail from the start point and guides back along it (backtrack) or along the shortest walked route.
 */
class WayService : Service(), SensorEventListener {
    companion object {
        private const val CHANNEL = "way"
        private const val NOTIF_ID = 5
        const val ACTION_START = "start"
        const val ACTION_RETURN = "return"
        const val ACTION_PAUSE_RETURN = "pause_return"
        const val ACTION_FINISH = "finish"
        const val ACTION_FLOOR = "floor"
        const val ACTION_NOTE = "note"
        const val ACTION_RESTORE = "restore"
        const val ACTION_FLOOR_OK = "floor_ok"
        const val ACTION_MARK = "mark"
        const val ACTION_AT_MARK = "at_mark"
        const val ACTION_CLOSE_TEST = "close_test"
        const val ACTION_DISCARD = "discard"
        val state = MutableStateFlow(WayState())
        /** Filled only while the debug page is open ([debugOn]). */
        val debug = MutableStateFlow<WayDebug?>(null)
        @Volatile var debugOn = false
        val testResult = MutableStateFlow<ClosureResult?>(null)

        fun send(ctx: Context, action: String, extras: Intent.() -> Unit = {}) {
            val i = Intent(ctx, WayService::class.java).setAction(action).apply(extras)
            if (action == ACTION_START || action == ACTION_RESTORE) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun sessionFile(ctx: Context) = File(ctx.filesDir, "way/session.json")
        fun photoFile(ctx: Context) = File(ctx.filesDir, "way/photo.jpg").also { it.parentFile?.mkdirs() }
        fun hasSession(ctx: Context) = sessionFile(ctx).exists()
        fun historyDir(ctx: Context) = File(ctx.filesDir, "way/history").also { it.mkdirs() }

        /** Set by the running service: the screen reports when it is shown and hidden (logged, to explain sensor gaps). */
        @Volatile var onUi: ((Boolean) -> Unit)? = null

        /** Outdoors (GPS), this far from the route for 20 m of walking means another way home was chosen. */
        private const val OFF_ROUTE_M = 15.0
        /** An automatic recording may run all day: this long without a step GPS and raw logging pause, then all sensors. */
        private const val REST_MS = 5 * 60_000L
        private const val SLEEP_MS = 60 * 60_000L
        /** A gap in the gyro this long is the app being frozen by the system, not sensor batching (at most ~6 s seen). */
        private const val FREEZE_S = 20.0
        /** After a gap this long the heading is checked against the compass ([GapCheck]). */
        private const val GAP_CHECK_S = 2.0
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var sm: SensorManager
    private var locator: Locator? = null

    // ---- session ----
    private var mode = WayMode.IDLE
    private var started = 0L
    private var note = ""
    private var photo: String? = null
    private val trail = ArrayList<WPt>()
    /** The way back as actually walked. */
    private val back = ArrayList<WPt>()
    private var backSnapshot: List<WPt> = emptyList()
    /** Index of the last trail point the GPS agreed with: a large correction is spread over the trail after it. */
    private var trailGood = 0
    private var trailSnapshot: List<WPt> = emptyList()
    private var x = 0.0; private var y = 0.0; private var floor = 0
    private var steps = 0; private var distance = 0.0
    private val marks = ArrayList<Mark>()
    private var test = false
    private var auto = false
    // ---- Root Enhanced Mode (Wi‑Fi fingerprints + system tweaks) ----
    private var rootActive = false
    /** Bumped on disarm so a late [armRootSession] cannot leave global settings unrestored. */
    private var rootGen = 0
    private val wifiAnchors = ArrayList<WifiFp>()
    private var wifiMatches = 0
    private var wifiScanner: WifiScanner? = null
    private var lastWifiScanAt = 0L
    private var lastWifiRecordDist = -1.0
    private var lastWifiMatchAt = 0L
    private var lastWifiMatchIdx = -1
    // Saving power in automatic recordings (see [restCheck]).
    private var activeAt = 0L
    private var resting = false
    private var asleep = false
    private var uiShown = false
    // Frozen by the system: recent hardware step counts, to add what was walked meanwhile.
    private val counts = ArrayDeque<WayFreeze.Count>()
    private var freezes = 0
    private val gapCheck = GapCheck()
    /** Last point known to be right in the recorded frame (start, return start, confirmed landmark). */
    private var anchorX = 0.0; private var anchorY = 0.0; private var anchorFloor = 0
    private val announcedMarks = HashSet<Int>()

    // ---- heading ----
    private val rot = FloatArray(9)
    private var hasRot = false
    private var gameHeading = 0.0
    /** Track-frame bearing = game-frame bearing + frameOffset. */
    private var frameOffset = 0.0
    private var absolute = false
    private var declination: Double? = null
    private var viewing = true
    private val magNorm = ArrayDeque<Float>()
    private var compassOk = false
    private var lastWalkBearing = Double.NaN
    private val prevRot = FloatArray(9)
    /** Walking direction in the game frame: integral of rotation about the vertical axis. */
    private var psi = 0.0
    private var gyroSmooth = 0.0
    private val hist = MotionHistory()
    private var lastStepNs = 0L
    /** Last step from the system detector; when it has been quiet for a while our own peak detector takes over. */
    private var lastSysStepNs = 0L
    private var lastOwnPoll = 0L
    private val swings = SwingMedian()
    /** Large, steady disagreement with GNSS course / compass: the heading is simply that far off. */
    private val gpsWatch = HeadingWatch()
    private val magWatch = HeadingWatch(minDeg = 45.0, spanNs = 10_000_000_000L, maxSpread = 25.0, minCount = 8)
    private var gpsAgreeAt = 0L
    private var lastMagWatch = 0L
    private var attGaps = 0; private var attGapsSeen = 0
    /**
     * Attitude: our own, integrated from the raw gyroscope ([GyroAttitude]); the system rotation vector only supplies
     * the tilt. Without a gyroscope, the system rotation vector is used as it is.
     */
    private var att = GyroAttitude()
    private var useGyro = false
    /** Walking direction from the gait-cycle averaged phone direction, and the grip angle between the two. */
    private var walkDir = WalkDirection()
    private val grip = GripAngle()
    private var expectedField = 0.0
    private val walkAxis = WalkAxis(110) // ~2 s: a full gait cycle (two steps)
    /** Recent attitudes, to rotate each acceleration sample with the attitude of its own moment (sensors arrive in
     *  batches with the screen off, ~0.6 s apart on a Galaxy S23). */
    private val attHist = AttitudeHistory()
    /** Walking direction from acceleration alone, to re-lock the grip angle when the phone was turned in the hand or
     *  put in a pocket without "down" changing (attitude alone cannot tell that from the walker turning). */
    private val stepDir = StepDirection()
    private val relock = GripRelock()
    private var lastEst: StepDirection.Estimate? = null
    private var relocks = 0; private var lastRelockAt = 0L; private var ownCount = 0
    private var lastDebugAt = 0L
    private var gpsCourse = Double.NaN; private var gpsCourseAt = 0L; private var gpsSpeed = 0f
    private var compassPhone = Double.NaN; private var compassAt = 0L
    /** Sensor-clock time the session (or this service instance) started; no steps are recovered from before it. */
    private var startNs = 0L
    private var log: WayLog? = null
    private var rotCount = 0
    private var magCount = 0
    private var loggedViewing = false
    private var loggedStill = false
    private var viewSince = 0L
    /** After a service restart the gyro frame is new: re-align the heading (not the recorded trail) at the next chance. */
    private var reframe = false
    private var lastMagObs = 0L
    // Gyro drift: while the phone lies still any change of yaw is drift; it is cancelled and its rate learned.
    private var gyroMag = 1.0; private var linMag = 1.0
    private var stillSince = 0L
    private var stillTime = 0.0
    private var stillX = 0.0; private var stillY = 0.0; private var stillZ = 0.0 // summed raw gyro while still (rad/s)
    private var stillN = 0
    /** The gyro's own constant error, learned from the compass and from lying still, kept between sessions. */
    private val bias = GyroBias()
    private var lastBiasMag = 0L
    private var lastRotNs = 0L
    // Building grid snapping.
    private val grid = GridHeading()
    private val recentBearings = ArrayDeque<Double>()

    // ---- steps ----
    private var k = 0.48
    private var lastStepAt = 0L
    private var az = 0.0

    // ---- GPS ----
    private var lat0 = Double.NaN; private var lon0 = Double.NaN; private var ax0 = 0.0; private var ay0 = 0.0
    private var gpsAcc: Float? = null
    private var gpsGoodAt = 0L
    private var lastGpsUse = 0L
    private var gpsUsed = false
    /** GPS and dead-reckoned positions at a reference fix, to align a frame the compass never could. */
    private var gpsAlign: DoubleArray? = null
    /** Position / heading-bias / step-scale filter; x and y below mirror its position. */
    private var ekf = PdrEkf()

    // ---- floors ----
    private var hasBaro = false
    private var altSmooth = Double.NaN
    private var floorAlt = Double.NaN
    private var altChangeSince = 0L
    private var stepsAtAltChange = 0
    // Lift detection without a barometer: vertical acceleration resampled to 50 Hz.
    private val liftBuf = ArrayList<Double>()
    private val preBuf = ArrayDeque<Double>()
    private var liftActive = false
    private var liftLastNs = 0L
    private var liftQuiet = 0
    private var liftLastCheck = 0L
    private var floorEvent: Pair<Int, FloorVia>? = null

    // ---- return ----
    private var kind = ReturnKind.BACKTRACK
    private var route: List<RPt> = emptyList()
    private var instrs: List<Instr> = emptyList()
    private var progress: Progress? = null
    private var arrived = false
    private var planning = false
    private var offCount = 0
    private val announced = HashSet<Int>()
    /** Follows the route junction by junction (indoors); null while recording or planning. */
    private var matcher: RouteMatcher? = null
    private var warnedLost = false
    private var warnedMissed = -1
    /** Off the route on purpose (outdoors): straight to the start. Distances walked since leaving / rejoining it. */
    private var direct = false
    private val away = AwayWatch()
    private var offSince = Double.NaN
    private var onSince = Double.NaN

    private var lastPublish = 0L
    private var lastSave = 0L
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { log?.line("SCR", SystemClock.elapsedRealtimeNanos(), i.action?.substringAfterLast('.')) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        sm = getSystemService(SensorManager::class.java)
        k = WayPrefs.k(this)
        expectedField = WayPrefs.field(this)
        WayPrefs.gyroBias(this)?.let { bias.load(it) }
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
        })
        onUi = { shown -> uiShown = shown; if (shown) { activeAt = SystemClock.elapsedRealtime(); wakeUp() }; log?.line("UI", SystemClock.elapsedRealtimeNanos(), if (shown) 1 else 0) }
        // A previous process may have died while holding global Wi‑Fi / GNSS settings.
        scope.launch { RootHelper.recoverIfNeeded(this@WayService) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (asleep && intent != null) wakeUp()
        when (intent?.action) {
            ACTION_START -> if (mode == WayMode.IDLE) begin(intent.getStringExtra("note").orEmpty(), intent.getBooleanExtra("test", false), intent.getBooleanExtra("auto", false))
            // From a notification that may be old: only ever an automatic recording.
            ACTION_DISCARD -> { if (mode == WayMode.IDLE) { if (!hasSession(this)) stopSelf() } else if (auto) finishSession(discard = true); return START_NOT_STICKY }
            ACTION_MARK -> if (mode != WayMode.IDLE) addMark(intent.getStringExtra("label").orEmpty())
            ACTION_AT_MARK -> if (mode != WayMode.IDLE) atMark(intent.getIntExtra("id", -1))
            ACTION_CLOSE_TEST -> if (mode != WayMode.IDLE) { closeTest(); return START_NOT_STICKY }
            ACTION_RETURN -> if (mode != WayMode.IDLE) startReturn(ReturnKind.valueOf(intent.getStringExtra("kind") ?: "BACKTRACK"))
            ACTION_PAUSE_RETURN -> if (mode == WayMode.RETURNING) { mode = WayMode.RECORDING; route = emptyList(); instrs = emptyList(); progress = null; matcher = null; arrived = false; direct = false; save(); publish(true) }
            ACTION_FLOOR -> if (mode != WayMode.IDLE) {
                val d = intent.getIntExtra("delta", 0)
                if (intent.getBooleanExtra("correct", false)) correctFloor(d) else changeFloor(d, FloorVia.MANUAL)
            }
            ACTION_NOTE -> { intent.getStringExtra("note")?.let { note = it }; if (intent.hasExtra("photo")) photo = intent.getStringExtra("photo"); save(); publish(true) }
            ACTION_FINISH -> { finishSession(); return START_NOT_STICKY }
            ACTION_FLOOR_OK -> { floorEvent = null; publish(true) }
            ACTION_RESTORE, null -> if (mode == WayMode.IDLE) restore()
        }
        return START_STICKY
    }

    // ================= lifecycle =================

    private fun begin(n: String, isTest: Boolean, isAuto: Boolean = false) {
        started = System.currentTimeMillis(); note = n; photo = null; test = isTest; auto = isAuto
        marks.clear(); anchorX = 0.0; anchorY = 0.0; anchorFloor = 0
        trail.clear(); x = 0.0; y = 0.0; floor = 0; steps = 0; distance = 0.0
        back.clear(); backSnapshot = emptyList(); direct = false; stepDir.clear(); relock.clear()
        relocks = 0; lastRelockAt = 0L; ownCount = 0; lastEst = null
        clearWifiSession()
        ekf = PdrEkf(); reframe = false; lat0 = Double.NaN; gpsGoodAt = 0L; gpsUsed = false
        trail += WPt(0.0, 0.0, 0, started); trailSnapshot = trail.toList(); trailGood = 0
        mode = WayMode.RECORDING
        if (!startSensors()) { stopSelf(); return }
        log = WayLog(this, started, auto).also { it.line("START", k, if (test) 1 else 0, if (auto) 1 else 0); logDevice(it) }
        startRestCheck()
        armRootSession()
        save(); publish(true)
    }

    private fun restore() {
        val f = sessionFile(this)
        if (!f.exists()) { stopSelf(); return }
        runCatching {
            val o = JSONObject(f.readText())
            started = o.getLong("started"); note = o.optString("note"); photo = o.optString("photo").ifBlank { null }
            frameOffset = o.optDouble("frame", 0.0); absolute = o.optBoolean("abs")
            if (o.has("decl")) declination = o.getDouble("decl")
            if (o.has("lat0")) { lat0 = o.getDouble("lat0"); lon0 = o.getDouble("lon0"); ax0 = o.getDouble("ax0"); ay0 = o.getDouble("ay0") }
            steps = o.optInt("steps"); distance = o.optDouble("dist", 0.0)
            test = o.optBoolean("test"); auto = o.optBoolean("auto")
            o.optJSONArray("ekf")?.let { e -> ekf.load(DoubleArray(8) { e.getDouble(it) }) }
            gpsUsed = o.optBoolean("gpsUsed"); reframe = true
            o.optJSONArray("grid")?.let { g -> grid.restore(DoubleArray(3) { g.getDouble(it) }) }
            anchorX = o.optDouble("anx", 0.0); anchorY = o.optDouble("any", 0.0); anchorFloor = o.optInt("anf", 0)
            marks.clear()
            o.optJSONArray("marks")?.let { m ->
                for (i in 0 until m.length()) m.getJSONArray(i).let { r -> marks += Mark(r.getInt(0), r.getDouble(1), r.getDouble(2), r.getInt(3), r.getString(4), r.getLong(5)) }
            }
            trail.clear(); trail += WayHistory.points(o.getJSONArray("pts"))
            back.clear(); o.optJSONArray("back")?.let { back += WayHistory.points(it) }
            clearWifiSession()
            o.optJSONArray("wifi")?.let { w ->
                for (i in 0 until w.length()) {
                    val r = w.getJSONArray(i)
                    val aps = ArrayList<WifiAp>()
                    val arr = r.getJSONArray(4)
                    for (j in 0 until arr.length()) {
                        val a = arr.getJSONArray(j)
                        aps += WifiAp.of(a.getString(0), a.getInt(1))
                    }
                    wifiAnchors += WifiFp(r.getDouble(0), r.getDouble(1), r.getInt(2), r.getLong(3), aps)
                }
            }
            wifiMatches = o.optInt("wifiMatches", 0)
        }.onFailure { f.delete(); stopSelf(); return }
        trail.lastOrNull()?.let { floor = it.floor; if (ekf.x == 0.0 && ekf.y == 0.0) ekf.reset(it.x, it.y, 1.0) }
        trailGood = (trail.size - 1).coerceAtLeast(0)
        x = ekf.x; y = ekf.y
        trailSnapshot = trail.toList(); backSnapshot = back.toList()
        mode = WayMode.RECORDING
        if (!startSensors()) { stopSelf(); return }
        log = WayLog(this, started, auto).also { it.line("RESTORE", k); logDevice(it) }
        startRestCheck()
        armRootSession()
        publish(true)
    }

    private fun startSensors(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, LocaleHelper.wrap(this).getString(R.string.tool_way), NotificationManager.IMPORTANCE_LOW))
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        } catch (e: Exception) { return false }
        registerSensors()
        return true
    }

    private fun registerSensors() {
        startNs = SystemClock.elapsedRealtimeNanos()
        val rv = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        rv?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        useGyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } == true
        if (stepsPermitted(this)) sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        if (stepsPermitted(this)) sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        // Height: barometer if the phone has one; otherwise lifts are detected from vertical acceleration.
        sm.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { hasBaro = sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        locator = Locator(this, 1000) { onGps(it) }.also { it.start() }
    }

    // ---- automatic recordings: a car parked at work must not cost a day of sensors ----

    private fun startRestCheck() {
        activeAt = SystemClock.elapsedRealtime()
        if (auto) scope.launch { while (true) { delay(60_000); restCheck() } }
    }

    /**
     * Without steps for [REST_MS] GPS and the raw log pause; the gyro keeps the heading for as long as a meal takes.
     * After [SLEEP_MS] all sensors stop until the phone is moved; the heading then starts over from the compass or GPS.
     */
    private fun restCheck() {
        if (mode != WayMode.RECORDING || uiShown || asleep) return
        val idle = SystemClock.elapsedRealtime() - activeAt
        if (idle >= REST_MS && !resting) { log?.line("REST", 1); log?.paused = true; resting = true; locator?.stop(); save() }
        if (idle >= SLEEP_MS) {
            asleep = true
            sm.unregisterListener(this)
            sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.requestTriggerSensor(motion, it) }
            if (stepsPermitted(this)) sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let { sm.registerListener(sleepSteps, it, SensorManager.SENSOR_DELAY_NORMAL) }
            save()
        }
    }

    private fun wakeUp() {
        if (mode == WayMode.IDLE) return
        if (asleep) {
            asleep = false
            sm.unregisterListener(sleepSteps)
            sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.cancelTriggerSensor(motion, it) }
            // The attitude's frame is a new one, as after a restart of the service.
            att = GyroAttitude(); attGaps = 0; attGapsSeen = 0; gapCheck.stop(); walkDir = WalkDirection(); hasRot = false; lastRotNs = 0L
            attHist.clear(); stepDir.clear(); relock.clear(); magWatch.clear(); lastEst = null; bias.reframe()
            lastStepNs = 0L; lastSysStepNs = 0L; stillSince = 0L; reframe = true; gpsAlign = null
            altSmooth = Double.NaN; floorAlt = Double.NaN; altChangeSince = 0L; liftActive = false; liftLastNs = 0L; preBuf.clear()
            log?.paused = false; log?.line("SLEEP", 0)
            // Moved without walking (turned over on the desk): back to sleep soon.
            activeAt = SystemClock.elapsedRealtime() - SLEEP_MS + 3 * 60_000L
            resting = false
            registerSensors()
        } else if (resting) { resting = false; locator?.start(); log?.paused = false; log?.line("REST", 0) }
    }

    private val motion = object : TriggerEventListener() { override fun onTrigger(e: TriggerEvent?) { if (asleep) wakeUp() } }
    private val sleepSteps = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) { if (asleep) wakeUp() }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun finishSession(discard: Boolean = false) {
        // Step length learned against GPS this session: keep it for next time (only once it is well determined).
        if (gpsUsed && ekf.p[3][3] < 0.03 * 0.03 && abs(ekf.scale - 1) > 0.02)
            WayPrefs.setK(this, (k * ekf.scale).coerceIn(0.3, 0.7), "gps")
        stopSensing()
        disarmRootSession()
        getSystemService(NotificationManager::class.java).cancel(ParkWatch.NOTIF_ID)
        log?.paused = false; log?.line("END", steps, distance, x, y, floor, wifiAnchors.size, wifiMatches); log?.close(); log = null
        // Keep the walk (path both ways, landmarks, note, photo) in the history instead of throwing it away.
        // Automatic ones only if somebody really walked off.
        if (!discard && !test && steps > (if (auto && marks.isEmpty() && note.isBlank() && photo == null) 20 else 0)) runCatching { save(); WayHistory.archive(this, sessionFile(this), photoFile(this), System.currentTimeMillis()) }
        sessionFile(this).delete(); photoFile(this).delete()
        mode = WayMode.IDLE
        clearWifiSession()
        state.value = WayState()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopSensing() {
        sm.unregisterListener(this); sm.unregisterListener(sleepSteps); locator?.stop()
        sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)?.let { sm.cancelTriggerSensor(motion, it) }
        asleep = false
    }

    // ================= Root Enhanced Mode =================

    private fun clearWifiSession() {
        wifiAnchors.clear(); wifiMatches = 0; lastWifiRecordDist = -1.0
        lastWifiMatchAt = 0L; lastWifiMatchIdx = -1; rootActive = false
        wifiScanner?.close(); wifiScanner = null
    }

    private fun armRootSession() {
        val want = WayPrefs.rootEnhanced(this)
        val gen = rootGen
        scope.launch {
            val on = RootHelper.startSession(this@WayService, want)
            if (gen != rootGen) {
                // Finished (or destroyed) while probing / applying — undo immediately.
                RootHelper.endSession(this@WayService)
                return@launch
            }
            rootActive = on
            if (on) {
                wifiScanner = WifiScanner(this@WayService)
                log?.line("ROOT", 1, if (RootHelper.isRooted()) 1 else 0)
            } else if (want) {
                log?.line("ROOT", 0, if (RootHelper.isRooted()) 1 else 0)
            }
            publish(true)
        }
    }

    private fun disarmRootSession() {
        rootGen++
        wifiScanner?.close(); wifiScanner = null
        rootActive = false
        // Must complete even when [onDestroy] is about to cancel [scope].
        kotlinx.coroutines.runBlocking(Dispatchers.IO) { RootHelper.endSession(this@WayService) }
    }

    /**
     * While Root Enhanced Mode is active: scan Wi‑Fi every few metres. During recording, store compact fingerprints
     * on the outbound trail; during return, match live scans against those anchors and pull the EKF gently.
     */
    private fun maybeWifiScan(record: Boolean) {
        if (!rootActive) return
        val scanner = wifiScanner ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastWifiScanAt < 3_000) return
        if (record) {
            if (lastWifiRecordDist >= 0 && distance - lastWifiRecordDist < 4.0) return
        } else if (now - lastWifiMatchAt < 4_000) return
        lastWifiScanAt = now
        scanner.scan { aps ->
            if (aps.isEmpty() || mode == WayMode.IDLE) return@scan
            val compact = WifiMatch.compact(aps)
            if (record) {
                if (compact.size < WifiMatch.MIN_SHARED) return@scan
                val fp = WifiFp(x, y, floor, System.currentTimeMillis(), compact)
                wifiAnchors += fp
                lastWifiRecordDist = distance
                log?.line("WIFI", fp.x, fp.y, fp.floor, compact.size, compact.joinToString(";") { "${it.bssid}:${it.rssi}" })
                publish(true)
            } else {
                applyWifiMatch(compact)
            }
        }
    }

    private fun applyWifiMatch(live: List<WifiAp>) {
        if (mode != WayMode.RETURNING || planning || direct) return
        val outdoors = SystemClock.elapsedRealtime() - gpsGoodAt < 5000
        if (outdoors) return // GPS already steers outdoors
        val hit = WifiMatch.findBest(live, wifiAnchors, ekf.x, ekf.y, floor) ?: run {
            log?.line("WIFIMISS", live.size, wifiAnchors.size)
            return
        }
        // Avoid hammering the same anchor repeatedly.
        if (hit.index == lastWifiMatchIdx && SystemClock.elapsedRealtime() - lastWifiMatchAt < 12_000) return
        val sigma = WifiMatch.sigma(hit.score.confidence)
        val ok = ekf.positionBounded(hit.fp.x, hit.fp.y, sigma, maxInnovM = WifiMatch.MAX_HARD_M)
        log?.line(
            if (ok) "WIFIMATCH" else "WIFIREJECT",
            hit.index, hit.score.confidence, hit.score.shared, hit.score.jaccard, hit.score.l1,
            hit.fp.x, hit.fp.y, ekf.x, ekf.y, sigma,
        )
        if (!ok) return
        x = ekf.x; y = ekf.y
        matcher?.relocate(ekf.x, ekf.y, floor)
        wifiMatches++
        lastWifiMatchAt = SystemClock.elapsedRealtime()
        lastWifiMatchIdx = hit.index
        publish(true)
    }

    override fun onDestroy() {
        stopSensing()
        // Always restore global settings even if the session file is kept for crash recovery.
        disarmRootSession()
        runCatching { unregisterReceiver(screenReceiver) }
        onUi = null
        if (mode != WayMode.IDLE) save()
        log?.close()
        scope.cancel()
        super.onDestroy()
    }

    // ================= sensors =================

    override fun onSensorChanged(e: SensorEvent) {
        logRaw(e)
        when (e.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR ->
                if (useGyro) { att.reference(e.values, e.timestamp); logGap() } else { SensorManager.getRotationMatrixFromVector(rot, e.values); onAttitude(e.timestamp) }
            Sensor.TYPE_MAGNETIC_FIELD -> onMag(e)
            Sensor.TYPE_LINEAR_ACCELERATION -> onLinear(e)
            Sensor.TYPE_STEP_DETECTOR -> onStep(e.timestamp)
            Sensor.TYPE_STEP_COUNTER -> {
                counts.addLast(WayFreeze.Count(e.timestamp, e.values[0], steps)); while (counts.size > 600) counts.removeFirst()
                log?.line("SC", e.timestamp, e.values[0], steps)
            }
            Sensor.TYPE_PRESSURE -> onPressure(e)
            Sensor.TYPE_GYROSCOPE -> {
                gyroMag = sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
                if (useGyro) {
                    val b = bias.applied
                    att.gyro(e.timestamp, e.values[0] - Math.toRadians(b[0]), e.values[1] - Math.toRadians(b[1]), e.values[2] - Math.toRadians(b[2]))
                    if (stillSince != 0L) { stillX += e.values[0]; stillY += e.values[1]; stillZ += e.values[2]; stillN++ }
                    logGap()
                    if (att.ready) { att.matrix(rot); onAttitude(e.timestamp) }
                }
            }
        }
    }

    /** The attitude just bridged a gap in the gyro data with the system rotation vector. */
    private fun logGap() {
        if (att.gapsSeen != attGapsSeen) {
            // Seen when the gyro comes back, whether or not the turn across it can be bridged.
            attGapsSeen = att.gapsSeen
            if (!asleep && mode != WayMode.IDLE) {
                if (att.lastGapS >= GAP_CHECK_S) {
                    // The gyro's own frame may have moved: north before and after cannot be compared.
                    bias.reframe()
                    // After the bridge (or giving up on it, 2 s): then the compass says what the gap got wrong.
                    if (absolute) gapCheck.start(att.lastGapToNs, 3_000_000_000L)
                }
                if (att.lastGapS >= FREEZE_S) onFreeze(att.lastGapFromNs, att.lastGapS)
            }
        }
        if (att.gaps == attGaps) return
        attGaps = att.gaps
        log?.line("GAP", SystemClock.elapsedRealtimeNanos(), att.lastGapS, att.lastGapDeg)
    }

    /**
     * The app did not run for [gapS] seconds. The turns made meanwhile are unknown: the heading is checked against
     * the compass ([GapCheck], started by the caller), or, without a trusted compass, left open for GPS to set. The steps are taken from the hardware step counter once it has caught up, along the last walking direction,
     * with an uncertainty to match, and the trail recorded since is moved along with them.
     */
    private fun onFreeze(fromNs: Long, gapS: Double) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val bearing = lastWalkBearing
        val trailFrom = trail.size; val backFrom = back.size; val wallFrom = System.currentTimeMillis()
        freezes++
        log?.line("FREEZE", nowNs, gapS, bearing, if (absolute) 1 else 0)
        // Less sure of the heading, so compass and GPS observations can move it (a lot, without a trusted compass).
        ekf.setBias(ekf.biasDeg, maxOf(ekf.biasSigmaDeg, if (absolute) 30.0 else 60.0))
        magWatch.clear(); relock.clear(); gpsAlign = null; recentBearings.clear(); lastWalkBearing = Double.NaN
        matcher?.resetHeading()
        scope.launch {
            delay(10_000)
            val missed = WayFreeze.missed(counts.toList(), fromNs)
            log?.line("FREEZE_STEPS", SystemClock.elapsedRealtimeNanos(), missed)
            if (missed < 10 || bearing.isNaN() || mode == WayMode.IDLE) return@launch
            val len = missed * WayCalib.typicalStep(k)
            val bx = ekf.x; val by = ekf.y
            // The walker may have turned anywhere: as uncertain as half the distance.
            ekf.step(len, bearing - ekf.biasDeg, posNoise = 0.5 * len * ekf.scale, biasNoiseDeg = 0.0, scaleNoise = 0.0)
            val dx = ekf.x - bx; val dy = ekf.y - by
            for (i in trailFrom until trail.size) trail[i] = trail[i].copy(x = trail[i].x + dx, y = trail[i].y + dy)
            for (i in backFrom until back.size) back[i] = back[i].copy(x = back[i].x + dx, y = back[i].y + dy)
            x = ekf.x; y = ekf.y; steps += missed; distance += len * ekf.scale
            for (i in marks.indices) if (marks[i].t >= wallFrom) marks[i] = marks[i].copy(x = marks[i].x + dx, y = marks[i].y + dy)
            // The unseen walk, as a straight piece of the trail where the freeze was.
            if (mode == WayMode.RECORDING && trailFrom in 1..trail.size) {
                trail.add(trailFrom, WPt(trail[trailFrom - 1].x + dx, trail[trailFrom - 1].y + dy, floor, wallFrom))
                if (trailGood >= trailFrom) trailGood++
            }
            trailSnapshot = trail.toList(); backSnapshot = back.toList()
            save(); publish(true)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        log?.line("ACC", sensor?.type, sensor?.name, accuracy)
    }

    /**
     * Raw sensor data, so a walk can be re-processed offline with different algorithms (e.g. another heading method):
     *   Q  rotation vector (game or geomagnetic) x,y,z,w        W  gyroscope rad/s x,y,z (device frame)
     *   MAG magnetic field µT x,y,z (every 5th)                 P  pressure hPa
     * Floats are written as they come (Float.toString) to keep the cost low at 50 Hz.
     */
    private fun logRaw(e: SensorEvent) {
        val l = log ?: return
        val v = e.values
        when (e.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR ->
                l.line("Q", e.timestamp, v[0], v[1], v[2], if (v.size > 3) v[3] else Float.NaN)
            Sensor.TYPE_GYROSCOPE -> l.line("W", e.timestamp, v[0], v[1], v[2])
            Sensor.TYPE_MAGNETIC_FIELD -> if (++magCount % 5 == 0) l.line("MAG", e.timestamp, v[0], v[1], v[2], if (compassOk) 1 else 0)
            Sensor.TYPE_PRESSURE -> l.line("P", e.timestamp, v[0], altSmooth, floorAlt)
        }
    }

    /** What the log came from: phone, Android, app version and the sensors in use (they differ a lot between phones). */
    private fun logDevice(l: WayLog) {
        val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        l.line("DEV", Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT, ver, WayLog.FORMAT)
        for (t in intArrayOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_STEP_DETECTOR, Sensor.TYPE_PRESSURE)) {
            val sn = sm.getDefaultSensor(t)
            if (sn == null) l.line("SENSOR", t, "none")
            else l.line("SENSOR", t, sn.name.replace(',', ' '), sn.vendor.replace(',', ' '), sn.version, sn.minDelay, sn.resolution, sn.maximumRange)
        }
    }

    /** A new attitude in [rot] (device → world) at sensor time [tNs]. */
    private fun onAttitude(tNs: Long) {
        val dt = if (lastRotNs == 0L) 0.0 else ((tNs - lastRotNs) / 1e9).coerceIn(0.0, 0.5)
        lastRotNs = tNs
        attHist.add(tNs, rot)
        // Turning about the vertical since the last sample: only for gyro drift while the phone lies still (summing
        // it while walking is what drifts with a swinging phone, see WalkDirection).
        val dPsi = if (hasRot) WayYaw.increment(prevRot, rot) else 0.0
        System.arraycopy(rot, 0, prevRot, 0, 9)
        val prevGame = gameHeading
        // Walking direction: where the phone points, averaged over a gait cycle; re-grips are not turns.
        val h = walkDir.update(tNs, rot)
        val pointing = walkDir.pointing
        val fwdOk = !pointing.isNaN()
        if (fwdOk) gameHeading = pointing
        if (h.isNaN()) return
        if (!hasRot) { psi = h; hasRot = true; return }
        psi = h
        if (useGyro) bias.tick(dt, rot[6].toDouble(), rot[7].toDouble(), rot[8].toDouble())
        trackDrift(dPsi, dt)
        // "Viewing": screen up or upright in front of the face, held steadily for a moment (not swinging).
        gyroSmooth = 0.9 * gyroSmooth + 0.1 * gyroMag
        val candidate = fwdOk && (rot[8] > 0.35 || rot[7] > 0.6) && gyroSmooth < 1.2
        val now = SystemClock.elapsedRealtime()
        if (candidate) { if (viewSince == 0L) viewSince = now } else viewSince = 0L
        viewing = candidate && now - viewSince > 800
        if (viewing != loggedViewing) { loggedViewing = viewing; log?.line("V", tNs, "view", if (viewing) 1 else 0) }
        // While you look at the phone it points where you walk: that is the grip angle for this grip.
        if (viewing) grip.viewing(psi, gameHeading)
        hist.addHeading(tNs, psi + frameOffset)
        if (++rotCount % 5 == 0) log?.line("R", tNs, psi, gameHeading, frameOffset, if (viewing) 1 else 0, gyroMag, rot[7], rot[8],
            grip.value, if (walkDir.regripping) 1 else 0)
        if (abs(WayMath.angleDiff(prevGame, gameHeading)) > 0.5) publish()
        if (debugOn) publishDebug()
    }

    private fun publishDebug() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDebugAt < 66) return
        lastDebugAt = now
        val off = frameOffset + ekf.biasDeg
        val est = lastEst?.takeIf { now - lastStepAt < 3000 }
        debug.value = WayDebug(
            t = now, rot = rot.copyOf(), off = off, absolute = absolute,
            pointing = gameHeading + off,
            walk = if (lastWalkBearing.isNaN()) psi + frameOffset + grip.value + ekf.biasDeg else lastWalkBearing,
            grip = grip.value,
            accel = est?.let { it.bearing + off }, accelQuality = est?.quality ?: 0.0,
            gps = gpsCourse.takeIf { !it.isNaN() && now - gpsCourseAt < 3000 }, gpsSpeed = gpsSpeed, gpsAcc = gpsAcc,
            compass = compassPhone.takeIf { !it.isNaN() && now - compassAt < 2000 },
            viewing = viewing, regripping = walkDir.regripping,
            relocks = relocks, lastRelockAgoS = if (lastRelockAt == 0L) null else (now - lastRelockAt) / 1000.0,
            gaps = att.gaps, steps = steps, ownSteps = ownCount, bias = ekf.biasDeg,
        )
    }

    /**
     * Gyro drift. When the phone is truly at rest (tiny rotation rate and acceleration, no steps) the heading cannot
     * really be changing, so any yaw change is drift: cancel it, and what the gyro reads then is its bias ([GyroBias]),
     * which is taken off every sample from then on.
     */
    private fun trackDrift(dYaw: Double, dt: Double) {
        if (dt <= 0) return
        val now = SystemClock.elapsedRealtime()
        val still = gyroMag < 0.015 && linMag < 0.12 && now - lastStepAt > 1500
        if (still) {
            if (stillSince == 0L) { stillSince = now; stillTime = 0.0; stillX = 0.0; stillY = 0.0; stillZ = 0.0; stillN = 0; publish(true) }
            if (!loggedStill) { loggedStill = true; log?.line("V", lastRotNs, "still", 1, bias.applied[2]) }
            if (now - stillSince > 1000) {
                frameOffset -= dYaw // cancel: the phone is not turning
                stillTime += dt
            }
        } else {
            if (useGyro && stillSince != 0L && stillN > 0) {
                fun mean(sum: Double) = Math.toDegrees(sum / stillN)
                if (bias.still(mean(stillX), mean(stillY), mean(stillZ), stillTime)) biasLearned("still")
            }
            if (stillSince != 0L) { stillSince = 0L; publish(true) }
            if (loggedStill) { loggedStill = false; log?.line("V", lastRotNs, "still", 0, bias.applied[2]) }
        }
    }

    private fun biasLearned(from: String) {
        WayPrefs.setGyroBias(this, bias.save())
        val v = bias.value; val a = bias.applied
        log?.line("GB", lastRotNs, from, v[0] * 60, v[1] * 60, v[2] * 60, bias.sigma(0), bias.sigma(1), bias.sigma(2), a[0] * 60, a[1] * 60, a[2] * 60)
    }

    private fun onMag(e: SensorEvent) {
        if (!hasRot) return
        val (mx, my, mz) = Triple(e.values[0], e.values[1], e.values[2])
        val norm = sqrt(mx * mx + my * my + mz * mz)
        magNorm.addLast(norm); while (magNorm.size > 50) magNorm.removeFirst()
        val mean = magNorm.average(); val sd = sqrt(magNorm.map { (it - mean) * (it - mean) }.average())
        // Earth's field is 25–65 µT; steel structures and cars in car parks distort it. Only trust a clean, steady field.
        // With a known local field strength (learned from GPS), anything more than 6 µT off is a disturbed reading.
        val expected = expectedField
        compassOk = magNorm.size >= 25 && sd < 2.5 && (if (expected > 0) abs(mean - expected) < 6 else mean in 22.0..70.0)
        if (!compassOk) return
        val wx = rot[0] * mx + rot[1] * my + rot[2] * mz
        val wy = rot[3] * mx + rot[4] * my + rot[5] * mz
        val northInGame = WayMath.bearing(wx.toDouble(), wy.toDouble())
        val measured = -northInGame + (declination ?: 0.0)
        compassPhone = gameHeading + measured; compassAt = SystemClock.elapsedRealtime()
        if (!reframe && absolute) gapCheck.offer(e.timestamp, WayMath.angleDiff(frameOffset + ekf.biasDeg, measured))?.let { d ->
            log?.line("GAPCHECK", e.timestamp, d)
            if (d != 0.0) { frameOffset += d; magWatch.clear(); recentBearings.clear(); matcher?.resetHeading(); publish(true) }
        }
        // How north turns in the gyro's frame over minutes is the gyro's bias. Only while walking: readings from one spot
        // all share its disturbance.
        if (useGyro && viewing && e.timestamp - lastBiasMag > 2_000_000_000L && compassAt - lastStepAt < 2000) {
            lastBiasMag = e.timestamp
            if (bias.north(e.timestamp, -northInGame)) biasLearned("mag")
        }
        if (reframe) {
            frameOffset = measured - ekf.biasDeg; reframe = false; absolute = true; matcher?.resetHeading()
        } else if (!absolute) {
            magWatch.clear()
            // First trustworthy compass reading: turn everything recorded so far into a north-up frame.
            rotateAll(WayMath.angleDiff(frameOffset, measured))
            frameOffset = measured; absolute = true
        } else if (viewing) {
            val now = SystemClock.elapsedRealtime()
            // Looked at, the phone points where the walker goes, so a steady large disagreement with a clean compass
            // means the heading is wrong (e.g. a turn lost in a sensor gap), unless GNSS course has just confirmed it.
            if (now - lastMagWatch > 500 && now - lastStepAt < 2000) {
                lastMagWatch = now
                val fix = magWatch.offer(e.timestamp, WayMath.angleDiff(frameOffset + ekf.biasDeg, measured))
                if (fix != null && now - gpsAgreeAt > 15_000) fixHeading(fix, "mag")
            }
            // Compass as a (gated) observation of the heading bias, twice a second; a disturbed reading is rejected.
            // Successive compass readings share the same local disturbance, so they are far from independent: use one
            // every 2 s, only while walking (new places), and stop once the heading is already well known.
            if (now - lastMagObs > 2000 && now - lastStepAt < 2000 && ekf.biasSigmaDeg > 3) {
                lastMagObs = now
                val used = ekf.heading(WayMath.angleDiff(frameOffset + ekf.biasDeg, measured), 15.0)
                log?.line("M", e.timestamp, measured, frameOffset, ekf.biasDeg, used, magNorm.average())
            }
        }
    }

    private fun rotateAll(deg: Double) {
        if (abs(deg) < 0.01) return
        for (i in trail.indices) {
            val p = trail[i]; val (rx, ry) = WayMath.rotate(p.x, p.y, deg)
            trail[i] = p.copy(x = rx, y = ry)
        }
        for (i in back.indices) { val p = back[i]; val (rx, ry) = WayMath.rotate(p.x, p.y, deg); back[i] = p.copy(x = rx, y = ry) }
        ekf.rotate(deg); x = ekf.x; y = ekf.y
        if (!lastWalkBearing.isNaN()) lastWalkBearing += deg
        trailSnapshot = trail.toList(); backSnapshot = back.toList()
        if (!lat0.isNaN()) WayMath.rotate(ax0, ay0, deg).let { ax0 = it.first; ay0 = it.second }
        WayMath.rotate(anchorX, anchorY, deg).let { anchorX = it.first; anchorY = it.second }
        for (i in marks.indices) WayMath.rotate(marks[i].x, marks[i].y, deg).let { marks[i] = marks[i].copy(x = it.first, y = it.second) }
        grid.restore(doubleArrayOf(0.0, 0.0, 0.0)); recentBearings.clear() // the learned axis was in the old frame
        matcher?.resetHeading()
    }

    private fun onLinear(e: SensorEvent) {
        if (!hasRot) return
        val (lx, ly, lz) = Triple(e.values[0], e.values[1], e.values[2])
        val q = attHist.at(e.timestamp)
        val wx: Double; val wy: Double
        if (q != null) {
            wx = q[0] * lx + q[1] * ly + q[2] * lz; wy = q[3] * lx + q[4] * ly + q[5] * lz; az = q[6] * lx + q[7] * ly + q[8] * lz
        } else {
            wx = (rot[0] * lx + rot[1] * ly + rot[2] * lz).toDouble(); wy = (rot[3] * lx + rot[4] * ly + rot[5] * lz).toDouble()
            az = (rot[6] * lx + rot[7] * ly + rot[8] * lz).toDouble()
        }
        stepDir.add(e.timestamp, wx, wy, az)
        linMag = 0.8 * linMag + 0.2 * sqrt((lx * lx + ly * ly + lz * lz).toDouble())
        hist.addAccel(e.timestamp, az)
        walkAxis.add(wx, wy)
        log?.line("A", e.timestamp, az, wx, wy, lx, ly, lz)
        if (!hasBaro) liftSample(e.timestamp, az)
        if (e.timestamp - lastOwnPoll > 500_000_000L) { lastOwnPoll = e.timestamp; ownSteps(e.timestamp) }
    }

    /**
     * The system step detector can go quiet for minutes while the walker keeps going (seen with the phone held flat
     * in front after a pause). Then steps are taken from the vertical acceleration directly, by the same peak rules
     * that recover the steps it swallows at the start of a walk (which agree with it step for step when it works).
     */
    private fun ownSteps(tNs: Long) {
        if (stepsPermitted(this) && tNs - lastSysStepNs < WayStepFill.SYSTEM_QUIET_NS) return
        val from = maxOf(lastStepNs, tNs - 8_000_000_000L, startNs)
        val (ts, av) = hist.accelSamples(from - 600_000_000L, tNs)
        for (p in WayStepFill.ownSteps(ts, av, if (lastStepNs >= from) lastStepNs else 0L, tNs))
            if (p.t > startNs) applyStep(p.t, p.max, p.min, filled = true, own = true)
    }

    private fun onStep(tNs: Long) {
        lastSysStepNs = tNs
        // Already counted by our own detector while the system one was quiet (its steps can arrive late).
        if (lastStepNs != 0L && tNs - lastStepNs < 330_000_000L) return
        // After a gap (starting to walk, a tight turn) the system detector has usually swallowed steps: recover them
        // from the acceleration history, each with the heading of its own moment.
        if (lastStepNs == 0L || tNs - lastStepNs > 1_300_000_000L) {
            val from = maxOf(if (lastStepNs == 0L) tNs - 12_000_000_000L else lastStepNs, startNs)
            val (ts, az) = hist.accelSamples(from, tNs)
            for (p in WayStepFill.fill(ts, az, from, tNs)) applyStep(p.t, p.max, p.min, filled = true)
        }
        // Use the step's own time: steps can also arrive late and in bursts.
        val from = if (lastStepNs == 0L || tNs - lastStepNs > 2_000_000_000L) tNs - 700_000_000L else lastStepNs
        val range = hist.accelRange(from, tNs)
        applyStep(tNs, range?.first, range?.second, filled = false)
    }

    private fun applyStep(tNs: Long, aMax: Double?, aMin: Double?, filled: Boolean, own: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val prevT = if (lastStepNs != 0L && tNs - lastStepNs < 2_000_000_000L) lastStepNs else tNs - 600_000_000L
        lastStepNs = tNs
        activeAt = now; if (resting) wakeUp()
        stepDir.step(tNs)
        // Heading over the step: the body turns during it, so use the middle of the step for its direction and the
        // amount of turning to recognise pivots; the acceleration swing recognises weak, hesitant steps.
        val h0 = hist.headingAt(prevT); val h1 = hist.headingAt(tNs)
        val turn = if (h0 != null && h1 != null) h1 - h0 else 0.0
        val swing = if (aMax != null && aMin != null && aMax > aMin) aMax - aMin else null
        val len = WayStep.length(k, swing, swings.median(), turn)
        if (abs(turn) > 20) walkAxis.clear()
        swing?.let { swings.offer(it, turn) }
        val phone = hist.headingAt((prevT + tNs) / 2) ?: (psi + frameOffset)
        // Grip angle from the acceleration axis of clear, straight, real steps (two steps: single ones are noisy).
        // The axis is in the attitude's frame; the phone heading in the track frame (+ frameOffset).
        val ax = if (!filled) walkAxis.axis() else null
        if (ax != null && abs(turn) < 10) grip.axis(phone, ax.first + frameOffset, ax.second)
        // A big, lasting disagreement with the direction of the acceleration: the phone was turned in the hand or put
        // away. Not while looking at it: then it points where you walk, which is the better observation.
        val est = stepDir.estimate(tNs); lastEst = est
        if (own) ownCount++
        if (viewing) relock.clear()
        else if (abs(turn) < 10) est?.takeIf { it.quality >= GripRelock.MIN_QUALITY }?.let { e ->
            relock.offer(tNs, WayMath.angleDiff(phone + grip.value, e.bearing + frameOffset))?.let { mv ->
                log?.line("GFIX", tNs, grip.value, grip.value + mv, e.quality)
                grip.set(grip.value + mv); relocks++; lastRelockAt = now
            }
        }
        val raw = phone + grip.value
        log?.line(if (own) "SO" else if (filled) "SF" else "S", tNs, len, phone, ekf.biasDeg, ekf.x, ekf.y, aMax, aMin, turn, grip.value, ax?.first, ax?.second)
        ekf.step(len, raw, biasNoiseDeg = if (now - gpsGoodAt < 5000) 1.5 else 0.8)
        val bearing = raw + ekf.biasDeg
        lastWalkBearing = bearing
        val outdoors = now - gpsGoodAt < 5000
        recentBearings.addLast(bearing); while (recentBearings.size > 6) recentBearings.removeFirst()
        val straight = recentBearings.size >= 5 && recentBearings.all { abs(WayMath.angleDiff(recentBearings.first(), it)) < 8 }
        // Building grid (indoors): on straight stretches learn the dominant directions; being near one is evidence of drift.
        if (straight && !outdoors) {
            grid.add(bearing, len)
            grid.snap(bearing)?.let { d -> ekf.heading(d, 4.0) }
        }
        // On the way back: follow the route junction by junction; it constrains position and heading.
        if (mode == WayMode.RETURNING) followRoute(len * ekf.scale, raw, bearing, outdoors)
        x = ekf.x; y = ekf.y
        steps++; distance += len * ekf.scale
        lastStepAt = now

        if (mode == WayMode.RECORDING) {
            val last = trail.last()
            if (hypot(x - last.x, y - last.y) >= 1.0) { trail += WPt(x, y, floor, System.currentTimeMillis()); trailSnapshot = trail.toList() }
            maybeWifiScan(record = true)
        } else if (mode == WayMode.RETURNING) {
            addBack(); guide()
            maybeWifiScan(record = false)
        }
        if (now - lastSave > 15_000) save()
        publish(true)
    }

    /**
     * One step of the way back. [raw] is the walking bearing without the filter's bias (only its changes are used to
     * recognise turns, so filter corrections must not show up as turns); [bearing] includes it.
     */
    private fun followRoute(len: Double, raw: Double, bearing: Double, outdoors: Boolean) {
        val m = matcher ?: return
        // Going straight to the start: the old route has no say in where the walker is.
        if (planning || direct) return
        val ev = m.step(len, raw)
        m.progress().let { p -> log?.line("JP", p.seg, m.pos, p.toNext, p.remaining, m.lost, m.scale, m.sinceAnchor, if (m.straight) 1 else 0, raw) }
        when (ev) {
            is MatchEvent.Matched -> {
                log?.line("JM", ev.vertex, ev.turn.angle, ev.turn.atDist, m.scale)
                warnedLost = false
                if (!outdoors) snapToRoute(1.0)
                if (m.scaleLearned) ekf.nudgeScale(m.scale)
            }
            is MatchEvent.Unmatched -> {
                log?.line("JU", ev.turn.angle, ev.turn.atDist)
                if (!outdoors && !warnedLost) { warnedLost = true; say { c -> c.getString(R.string.way_v_not_on_route) } }
            }
            null -> {}
        }
        // Outdoors GPS beats counting steps: keep the matcher where the filter says.
        if (outdoors) {
            m.relocate(ekf.x, ekf.y, floor)
            away.offer(len, bearing, m.point().second)
            if (away.against > AwayWatch.OUTDOORS_M) replanFromWalk()
            return
        }
        if (m.lost > 0) { away.clear(); return }
        // Not following the route: do not hold the position on it, and soon stop asking to.
        // That takes a heading that is still comparable with the recorded one; otherwise only the turns count.
        val here = m.point()
        val fresh = trail.minByOrNull { if (it.floor == floor) hypot(it.x - here.first.x, it.y - here.first.y) else Double.MAX_VALUE }
            ?.let { System.currentTimeMillis() - it.t <= WayMath.FRESH_MS } == true
        val opposed = fresh && away.offer(len, bearing, here.second)
        if (fresh && (away.against > AwayWatch.INDOORS_M || m.wayPast)) { replanFromWalk(); return }
        if (opposed || m.missedTurn) return
        // Along-track uncertainty grows with the distance since the last confirmed junction.
        // Held at an unconfirmed junction: the route point is stuck there, so snapping would pull the EKF backward.
        if (m.progress().toNext > 0.0) snapToRoute(1.5 + 0.05 * m.sinceAnchor)
        val legBearing = m.point().second
        if (m.straight && legBearing != null && m.sinceAnchor > 2 && m.progress().toNext > 3) {
            val d = WayMath.angleDiff(bearing, legBearing)
            if (abs(d) < 30) ekf.heading(d, 8.0)
        }
    }

    /**
     * The walker is plainly going somewhere else than the route says. If that is back along the way they came, guide
     * along what is left of it; otherwise point straight at the start.
     */
    private fun replanFromWalk() {
        log?.line("AWAY", away.against, matcher?.overshoot, x, y)
        plan(kind, rerouted = true, fromWalk = true)
    }

    private fun snapToRoute(sigma: Double) {
        val pt = matcher?.point()?.first ?: return
        if (pt.floor == floor) ekf.position(pt.x, pt.y, sigma, updateScale = false)
    }

    // ================= floors =================

    private fun onPressure(e: SensorEvent) {
        val alt = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, e.values[0]).toDouble()
        altSmooth = if (altSmooth.isNaN()) alt else altSmooth + 0.15 * (alt - altSmooth)
        if (floorAlt.isNaN()) { floorAlt = altSmooth; return }
        val dh = altSmooth - floorAlt
        val now = SystemClock.elapsedRealtime()
        if (abs(dh) > 2.6) {
            if (altChangeSince == 0L) { altChangeSince = now; stepsAtAltChange = steps }
            // Settled on the new level for 4 s.
            if (now - altChangeSince > 4000 && abs(alt - altSmooth) < 0.4) {
                val n = WayMath.floorsFor(dh)
                val via = if (steps - stepsAtAltChange > 8) FloorVia.STAIRS else FloorVia.LIFT
                floorAlt = altSmooth; altChangeSince = 0L
                if (n != 0) changeFloor(n, via, auto = true)
            }
        } else {
            altChangeSince = 0L
            floorAlt += 0.0005 * dh // follow slow weather drift on the same floor
        }
    }

    /**
     * Lift rides without a barometer. Samples are resampled to 50 Hz; a candidate starts on sustained vertical
     * acceleration while not walking (and not outdoors on good GPS: lifts have no sky), and is judged by
     * [WayLift.evaluate], which checks the full physical signature before integrating.
     */
    private fun liftSample(tNs: Long, a: Double) {
        if (liftLastNs != 0L && tNs - liftLastNs < 20_000_000L) return
        val gap = if (liftLastNs == 0L) 1 else ((tNs - liftLastNs) / 20_000_000L).toInt().coerceIn(1, 5)
        liftLastNs = tNs
        val now = SystemClock.elapsedRealtime()
        val walking = now - lastStepAt < 1500
        repeat(gap) { if (liftActive) liftBuf += a else { preBuf.addLast(a); while (preBuf.size > 100) preBuf.removeFirst() } }
        if (!liftActive) {
            val outdoors = now - gpsGoodAt < 10_000
            if (!walking && !outdoors && gyroMag < 0.6 && abs(a) > 0.2 && preBuf.size >= 15 &&
                preBuf.takeLast(15).count { abs(it) > 0.15 && it * a > 0 } >= 12) {
                liftActive = true; liftBuf.clear(); liftBuf.addAll(preBuf); liftQuiet = 0
            }
            return
        }
        if (gyroMag > 1.5 || liftBuf.size > 75 * WayLift.HZ) { liftActive = false; return } // swinging, or far too long
        liftQuiet = if (abs(a) < 0.1) liftQuiet + gap else 0
        val quietEnd = liftQuiet > WayLift.HZ * 3 / 2 && now - liftLastCheck > 500
        if (quietEnd || walking) {
            liftLastCheck = now
            val arr = liftBuf.toDoubleArray()
            // Still cruising (only the first pulse so far): keep waiting unless the person has walked off.
            if (!walking && WayLift.pulses(arr).size < 2) return
            liftActive = false
            val h = WayLift.evaluate(arr) ?: return
            val n = WayLift.floors(h)
            if (n != 0 && abs(floor + n) <= 25) changeFloor(n, FloorVia.LIFT, auto = true)
        }
    }

    private fun changeFloor(delta: Int, via: FloorVia, auto: Boolean = false) {
        if (delta == 0) return
        log?.line("F", delta, via, auto)
        floor += delta
        if (mode == WayMode.RECORDING) { trail += WPt(x, y, floor, System.currentTimeMillis(), via); trailSnapshot = trail.toList() }
        if (auto) { floorEvent = delta to via; buzz() }
        if (mode == WayMode.RETURNING) { matcher?.floorChanged(floor); guide() }
        save(); publish(true)
    }

    /** User says the detected floor change was wrong: adjust the current floor and the trail since that change. */
    private fun correctFloor(delta: Int) {
        floor += delta
        floorEvent = null
        if (mode == WayMode.RECORDING && trail.size > 1) {
            var i = trail.size - 1
            while (i > 0 && trail[i].via == FloorVia.WALK) i--
            for (k in i until trail.size) trail[k] = trail[k].copy(floor = trail[k].floor + delta)
            trailSnapshot = trail.toList()
        }
        if (mode == WayMode.RETURNING) { matcher?.floorChanged(floor); guide() }
        save(); publish(true)
    }

    // ================= GPS =================

    private fun onGps(loc: Location) {
        // Every fix, including those the filter does not use: GNSS course and speed are a heading reference.
        log?.line("GR", loc.elapsedRealtimeNanos, "%.7f".format(java.util.Locale.ROOT, loc.latitude),
            "%.7f".format(java.util.Locale.ROOT, loc.longitude), loc.accuracy, loc.altitude,
            if (loc.hasBearing()) loc.bearing else Float.NaN, if (loc.hasSpeed()) loc.speed else Float.NaN,
            if (Build.VERSION.SDK_INT >= 26 && loc.hasBearingAccuracy()) loc.bearingAccuracyDegrees else Float.NaN,
            if (Build.VERSION.SDK_INT >= 26 && loc.hasSpeedAccuracy()) loc.speedAccuracyMetersPerSecond else Float.NaN,
            loc.extras?.getInt("satellites", -1) ?: -1)
        gpsAcc = loc.accuracy
        if (loc.hasBearing() && loc.hasSpeed() && loc.speed >= 0.9f && loc.accuracy <= 20f) {
            gpsCourse = loc.bearing.toDouble(); gpsCourseAt = SystemClock.elapsedRealtime()
        }
        gpsSpeed = if (loc.hasSpeed()) loc.speed else 0f
        if (loc.accuracy > 20f) { publish(); return }
        watchCourse(loc)
        if (declination == null) {
            val d = GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(), loc.altitude.toFloat(), System.currentTimeMillis()).declination.toDouble()
            declination = d
            runCatching {
                val strength = GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(), loc.altitude.toFloat(), System.currentTimeMillis()).fieldStrength / 1000.0
                WayPrefs.setField(this, strength); expectedField = strength
            }
            if (absolute) { rotateAll(d); frameOffset += d }
        }
        val now = SystemClock.elapsedRealtime()
        if (lat0.isNaN()) {
            if (loc.accuracy > 12f) { publish(); return }
            lat0 = loc.latitude; lon0 = loc.longitude; ax0 = ekf.x; ay0 = ekf.y
            gpsGoodAt = now; publish(); return
        }
        // Successive fixes are strongly correlated; using one every ~2 s keeps the filter honest.
        if (now - lastGpsUse < 1900) return
        lastGpsUse = now
        fun zx() = ax0 + (loc.longitude - lon0) * 111_320.0 * cos(Math.toRadians(lat0))
        fun zy() = ay0 + (loc.latitude - lat0) * 110_540.0
        if (!absolute || reframe) {
            // No trustworthy compass yet: the dead-reckoning frame is not north-up. Align it from the direction of
            // ~25 m of movement as seen by GPS versus by dead reckoning, then let the filter refine it.
            val a = gpsAlign
            if (a == null || loc.accuracy > 12f) { gpsAlign = doubleArrayOf(zx(), zy(), ekf.x, ekf.y); publish(); return }
            val gd = hypot(zx() - a[0], zy() - a[1]); val pd = hypot(ekf.x - a[2], ekf.y - a[3])
            if (gd < 25 || pd < 15) { publish(); return }
            val rot = WayMath.angleDiff(WayMath.bearing(ekf.x - a[2], ekf.y - a[3]), WayMath.bearing(zx() - a[0], zy() - a[1]))
            if (reframe) {
                frameOffset += rot; reframe = false; ekf.reset(zx(), zy(), sq(loc.accuracy.toDouble()))
            } else { rotateAll(rot); frameOffset += rot }
            absolute = true; gpsAlign = null
        }
        val zx = zx(); val zy = zy()
        val bx = ekf.x; val by = ekf.y
        val r = ekf.gps(zx, zy, loc.accuracy.toDouble())
        if (mode == WayMode.RECORDING) repairTrail(ekf.x - bx, ekf.y - by)
        log?.line("G", loc.elapsedRealtimeNanos, "%.7f".format(java.util.Locale.ROOT, loc.latitude),
            "%.7f".format(java.util.Locale.ROOT, loc.longitude), loc.accuracy, zx, zy, r, ekf.x, ekf.y, ekf.biasDeg, ekf.scale)
        if (r != PdrEkf.Gps.REJECTED && loc.accuracy <= 15f) { gpsGoodAt = now; gpsUsed = true }
        if (r != PdrEkf.Gps.REJECTED && loc.accuracy <= 8f) { anchorX = ekf.x; anchorY = ekf.y; anchorFloor = floor }
        x = ekf.x; y = ekf.y
        if (mode == WayMode.RECORDING) {
            val last = trail.last()
            if (hypot(x - last.x, y - last.y) >= 1.0 && now - lastStepAt < 3000) { trail += WPt(x, y, floor, System.currentTimeMillis()); trailSnapshot = trail.toList() }
            if (r == PdrEkf.Gps.ACCEPTED && ekf.lastAgreed) trailGood = trail.size - 1
        } else if (mode == WayMode.RETURNING) { if (now - lastStepAt < 3000) addBack(); guide() }
        publish()
    }

    /**
     * GNSS course (from Doppler, good to a few degrees while walking) against our walking direction. Small
     * differences are the filter's business; a large one that holds while walking straight is an error to remove.
     */
    private fun watchCourse(loc: Location) {
        if (!absolute || reframe || lastWalkBearing.isNaN() || !loc.hasBearing() || !loc.hasSpeed() || loc.speed < 0.9f) return
        if (Build.VERSION.SDK_INT >= 26 && loc.hasBearingAccuracy() && loc.bearingAccuracyDegrees > 30f) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastStepAt > 1500) { gpsWatch.clear(); return }
        val d = WayMath.angleDiff(lastWalkBearing, loc.bearing.toDouble())
        if (abs(d) < 20) gpsAgreeAt = now
        gpsWatch.offer(loc.elapsedRealtimeNanos, d)?.let { fixHeading(it, "gps") }
    }

    /** The walking direction is [deg] off (clockwise +): turn it, and let the filter refine from there. */
    private fun fixHeading(deg: Double, via: String) {
        log?.line("HFIX", SystemClock.elapsedRealtimeNanos(), via, deg, ekf.biasDeg)
        ekf.setBias(ekf.biasDeg + deg, 10.0)
        if (!lastWalkBearing.isNaN()) lastWalkBearing += deg
        recentBearings.clear(); gpsWatch.clear(); magWatch.clear()
        publish(true)
    }

    private fun addBack() {
        val last = back.lastOrNull()
        if (last == null || last.floor != floor || hypot(x - last.x, y - last.y) >= 1.0) {
            back += WPt(x, y, floor, System.currentTimeMillis()); backSnapshot = back.toList()
        }
    }

    /**
     * GPS just moved the position by ([dx], [dy]). If that is a big correction (dead reckoning had drifted, or the
     * filter reset onto GPS), the error built up since the last point GPS agreed with: stretch the trail after that
     * point (and landmarks recorded along it) instead of leaving a straight jump that was never walked.
     */
    private fun repairTrail(dx: Double, dy: Double) {
        if (hypot(dx, dy) < 3.0 || trailGood !in 0 until trail.size - 1) return
        val from = trail[trailGood]
        if (trail.subList(trailGood, trail.size).any { it.floor != from.floor }) return
        log?.line("REPAIR", trailGood, trail.size, dx, dy)
        val frac = WayMath.rubberBand(trail, trailGood, dx, dy)
        for (i in marks.indices) {
            val m = marks[i]
            if (m.t >= from.t && m.floor == from.floor) { val f = frac(m.t); marks[i] = m.copy(x = m.x + dx * f, y = m.y + dy * f) }
        }
        for (i in wifiAnchors.indices) {
            val w = wifiAnchors[i]
            if (w.t >= from.t && w.floor == from.floor) {
                val f = frac(w.t)
                wifiAnchors[i] = w.copy(x = w.x + dx * f, y = w.y + dy * f)
            }
        }
        trailSnapshot = trail.toList()
    }

    // ================= return guidance =================

    // ================= landmarks / accuracy test =================

    private fun addMark(label: String) {
        val id = (marks.maxOfOrNull { it.id } ?: 0) + 1
        val name = label.ifBlank { LocaleHelper.wrap(this).getString(R.string.way_mark_default, id) }
        marks += Mark(id, x, y, floor, name, System.currentTimeMillis())
        log?.line("MARK", id, name.replace(',', ' '), x, y, floor, steps, distance)
        if (mode == WayMode.RECORDING) { trail += WPt(x, y, floor, System.currentTimeMillis()); trailSnapshot = trail.toList() }
        buzz(); save(); publish(true)
    }

    /** The walker confirms they are at a landmark: snap the position there and correct the heading drift. */
    private fun atMark(id: Int) {
        val m = marks.firstOrNull { it.id == id } ?: return
        log?.line("ATMARK", id, x, y, m.x, m.y)
        if (anchorFloor == m.floor && floor == m.floor)
            WayCalib.headingFix(anchorX, anchorY, x, y, m.x, m.y)?.let { ekf.heading(it, 4.0) }
        ekf.reset(m.x, m.y, 0.5)
        x = m.x; y = m.y; floor = m.floor
        anchorX = m.x; anchorY = m.y; anchorFloor = m.floor
        announcedMarks += id
        say { c -> c.getString(R.string.way_v_recalibrated) }
        if (mode == WayMode.RETURNING) { matcher?.relocate(m.x, m.y, m.floor); progress = null; guide() }
        save(); publish(true)
    }

    private fun closeTest() {
        val r = ClosureResult(hypot(x, y), distance, steps, floor, System.currentTimeMillis())
        log?.line("CLOSE", r.errorM, r.walkedM)
        WayPrefs.addTest(this, r)
        testResult.value = r
        finishSession()
    }

    private fun startReturn(k: ReturnKind) {
        log?.line("RETURN", k, x, y, floor)
        kind = k; mode = WayMode.RETURNING; arrived = false; announced.clear(); offCount = 0; announcedMarks.clear()
        direct = false; offSince = Double.NaN; onSince = Double.NaN
        addBack()
        // Where the return starts is by definition on the recorded trail: a known-good point in this frame.
        anchorX = x; anchorY = y; anchorFloor = floor
        plan(k)
    }

    private fun plan(k: ReturnKind, rerouted: Boolean = false, fromWalk: Boolean = false) {
        planning = true; matcher = null; away.clear(); publish(true)
        val snap = if (fromWalk) trail + back else trail.toList()
        val drift = if (SystemClock.elapsedRealtime() - gpsGoodAt < 5000) 0.0 else WayMath.PDR_DRIFT
        val cx = x; val cy = y; val cf = floor
        var trimmed = 0
        scope.launch {
            val r = withContext(Dispatchers.Default) {
                // Already on the way back when asking for it: do not lead back to the turning point first.
                val kept = WayMath.trimRetrace(snap, drift)
                trimmed = snap.size - kept.size
                when {
                    k != ReturnKind.BACKTRACK -> WayMath.shortest(kept, cx, cy, cf)
                    // Starts at the outbound point next to the walker: the few metres between the two passes are
                    // position error, not a leg to walk.
                    trimmed > 0 -> WayMath.backtrack(kept)
                    else -> WayMath.backtrack(snap + WPt(cx, cy, cf, 0))
                }
            }
            if (mode != WayMode.RETURNING) return@launch
            if (trimmed > 0) log?.line("TRIM", snap.size, trimmed, WayMath.length(r))
            if (fromWalk && trimmed == 0) {
                // Neither on the route nor back along the old way. The old route stays, to rejoin if they come back to it.
                matcher = RouteMatcher(route); planning = false
                direct = true; offSince = Double.NaN; onSince = Double.NaN
                log?.line("DIRECT", 1, x, y, -1)
                say { c -> c.getString(R.string.way_v_direct) }; buzz(); save(); publish(true)
                return@launch
            }
            route = r; instrs = WayMath.instructions(r); progress = null; announced.clear(); planning = false
            matcher = RouteMatcher(r); warnedLost = false; warnedMissed = -1
            guide(first = true, rerouted = rerouted)
            save(); publish(true)
        }
    }

    private fun guide(first: Boolean = false, rerouted: Boolean = false) {
        if (route.size < 2 || planning) return
        if (direct) { guideDirect(); return }
        val m = matcher
        // Indoors the junction matcher knows where along the route we are; outdoors GPS geometry does.
        val byJunctions = m != null && SystemClock.elapsedRealtime() - gpsGoodAt >= 5000
        val p = if (byJunctions) m!!.progress() else WayNav.progress(route, x, y, floor, progress?.seg ?: 1)
        progress = p
        val atEnd = if (byJunctions) m!!.arrived && floor == route.last().floor else floor == 0 && hypot(x, y) < 5 && p.remaining < 8
        if (!arrived && atEnd) {
            arrived = true
            say { c -> c.getString(R.string.way_v_arrived) }
            buzz(); publish(true); return
        }
        if (byJunctions) {
            // Turned off the route and kept going: plan again from here (the position was on the route at the turn).
            if (m!!.lost > 20) { plan(kind, rerouted = true); return }
            if (m.missedTurn && warnedMissed != p.seg) { warnedMissed = p.seg; say { c -> c.getString(R.string.way_v_missed_turn) }; buzz() }
        } else if (p.offRoute > OFF_ROUTE_M && route.getOrNull(p.seg)?.floor == floor) {
            // Outdoors, well away from the route and staying away: that is a choice (another street home), not a
            // mistake. Do not pull the walker back to the old path; point straight at the start instead.
            if (offSince.isNaN()) offSince = distance
            if (distance - offSince > 20) {
                direct = true; offSince = Double.NaN; onSince = Double.NaN
                log?.line("DIRECT", 1, x, y, p.offRoute)
                say { c -> c.getString(R.string.way_v_direct) }; buzz(); publish(true); return
            }
        } else offSince = Double.NaN
        marks.firstOrNull { it.floor == floor && it.id !in announcedMarks && hypot(it.x - x, it.y - y) < 6 }?.let { mk ->
            announcedMarks += mk.id
            say { c -> c.getString(R.string.way_v_mark_near, mk.label) }
        }
        val next = instrs.firstOrNull { it.at >= p.seg }
        val dNext = if (next == null) p.remaining else p.toNext + segLen(p.seg, next.at)
        if (first) {
            say { c -> (if (rerouted) c.getString(R.string.way_rerouted) + " " else "") + WayText.spoken(c, next, dNext) }
            next?.let { if (dNext < 10) announced += it.at }
            return
        }
        if (next != null && dNext < 8 && next.at !in announced) {
            announced += next.at
            say { c -> WayText.spoken(c, next, null) }
            buzz()
        }
    }

    /**
     * Going straight to the start (left the route on purpose). Arrives by distance alone; if the walker comes back
     * onto any part of the old route and stays on it, route guidance resumes from there.
     */
    private fun guideDirect() {
        val d = hypot(x, y)
        if (!arrived && floor == 0 && d < 6) {
            arrived = true
            say { c -> c.getString(R.string.way_v_arrived) }
            buzz(); publish(true); return
        }
        val near = WayNav.nearest(route, x, y, floor)
        // On the old route *and going its way*: walking a street of it the other way round (e.g. a second lap of a
        // block) is not rejoining it, and treating it so flipped between the two modes every few tens of metres.
        val along = near != null && !lastWalkBearing.isNaN() && route[near.first - 1].let { a -> route[near.first].let { b ->
            hypot(b.x - a.x, b.y - a.y) < 1 || abs(WayMath.angleDiff(WayMath.bearing(b.x - a.x, b.y - a.y), lastWalkBearing)) < 50 } }
        if (near != null && near.second < 8 && along) {
            if (onSince.isNaN()) onSince = distance
            if (distance - onSince > 10) {
                direct = false; onSince = Double.NaN
                log?.line("DIRECT", 0, x, y, near.second)
                progress = WayNav.progress(route, x, y, floor, near.first); announced.clear()
                matcher?.relocate(x, y, floor); away.clear()
                say { c -> c.getString(R.string.way_v_back_on_route) }; publish(true)
            }
        } else onSince = Double.NaN
    }

    /** Horizontal length between vertices [from] and [to] along the route. */
    private fun segLen(from: Int, to: Int): Double {
        var s = 0.0
        for (i in from + 1..minOf(to, route.size - 1)) if (route[i].floor == route[i - 1].floor) s += WayMath.dist(route[i - 1], route[i])
        return s
    }

    private fun say(text: (Context) -> String) {
        Speaker.speak(this, onFail = null, text = text)
    }

    private fun buzz() {
        val vib = if (Build.VERSION.SDK_INT >= 31) getSystemService(android.os.VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 80, 120), -1))
    }

    // ================= state / persistence =================

    private fun publish(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastPublish < 80) return
        lastPublish = now
        state.value = WayState(
            mode, steps, distance, x, y, floor, ((gameHeading + frameOffset + ekf.biasDeg) % 360 + 360) % 360,
            compassOk, absolute, gpsAcc, hasBaro,
            trailSnapshot, note, photo, started, kind, route, instrs, progress, arrived, planning, floorEvent,
            marks.toList(), test, grid.axis(), bias.applied[2] * 60, WayCalib.typicalStep(k) * ekf.scale, stillSince != 0L,
            ekf.biasSigmaDeg, now - gpsGoodAt < 5000,
            backSnapshot, direct, if (absolute && !reframe && !lat0.isNaN()) GeoRef(lat0, lon0, ax0, ay0) else null, auto,
            rootActive, wifiAnchors.size, wifiMatches,
        )
        if (force) getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun save() {
        lastSave = SystemClock.elapsedRealtime()
        if (mode == WayMode.IDLE) return
        val o = JSONObject()
            .put("started", started).put("note", note).put("photo", photo ?: "")
            .put("frame", frameOffset).put("abs", absolute).put("steps", steps).put("dist", distance)
            .put("test", test).put("auto", auto).put("grid", JSONArray().apply { grid.state().forEach { put(it) } })
            .put("anx", anchorX).put("any", anchorY).put("anf", anchorFloor)
            .put("ekf", JSONArray().apply { ekf.save().forEach { put(it) } }).put("gpsUsed", gpsUsed)
            .put("marks", JSONArray().apply { marks.forEach { m -> put(JSONArray().put(m.id).put(m.x).put(m.y).put(m.floor).put(m.label).put(m.t)) } })
            .put("wifiMatches", wifiMatches)
            .put("wifi", JSONArray().apply {
                wifiAnchors.forEach { w ->
                    put(JSONArray().put(w.x).put(w.y).put(w.floor).put(w.t).put(JSONArray().apply {
                        w.aps.forEach { a -> put(JSONArray().put(a.bssid).put(a.rssi)) }
                    }))
                }
            })
        declination?.let { o.put("decl", it) }
        if (!lat0.isNaN()) o.put("lat0", lat0).put("lon0", lon0).put("ax0", ax0).put("ay0", ay0)
        val arr = JSONArray()
        for (p in trail) arr.put(JSONArray().put(p.x).put(p.y).put(p.floor).put(p.t).put(p.via.ordinal))
        o.put("pts", arr)
        o.put("back", JSONArray().apply { for (p in back) put(JSONArray().put(p.x).put(p.y).put(p.floor).put(p.t).put(p.via.ordinal)) })
        o.put("kind", kind.name).put("absNow", absolute && !reframe)
        val f = sessionFile(this); f.parentFile?.mkdirs()
        runCatching { File(f.path + ".tmp").apply { writeText(o.toString()) }.renameTo(f) }
    }

    private fun notification(): Notification {
        val l = LocaleHelper.wrap(this)
        val text = when (mode) {
            WayMode.RETURNING -> l.getString(R.string.way_returning)
            else -> l.getString(R.string.way_recording)
        } + " · %.0f m · ".format(distance) + WayText.floor(l, floor)
        val pi = PendingIntent.getActivity(this, 5, Intent(this, WayActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(l.getString(R.string.tool_way))
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}

/** Human-readable instructions (screen and voice). */
object WayText {
    fun floor(c: Context, f: Int) = when {
        f == 0 -> c.getString(R.string.way_floor_start)
        f > 0 -> c.getString(R.string.way_floor_above, f)
        else -> c.getString(R.string.way_floor_below, -f)
    }

    fun turn(c: Context, t: Turn) = c.getString(when (t) {
        Turn.STRAIGHT -> R.string.turn_straight
        Turn.SLIGHT_LEFT -> R.string.turn_slight_left
        Turn.LEFT -> R.string.turn_left
        Turn.SHARP_LEFT -> R.string.turn_sharp_left
        Turn.SLIGHT_RIGHT -> R.string.turn_slight_right
        Turn.RIGHT -> R.string.turn_right
        Turn.SHARP_RIGHT -> R.string.turn_sharp_right
        Turn.UTURN -> R.string.turn_uturn
    })

    fun floorChange(c: Context, delta: Int, via: FloorVia): String {
        val n = abs(delta)
        return when (via) {
            FloorVia.LIFT -> c.getString(if (delta > 0) R.string.way_lift_up else R.string.way_lift_down, n)
            FloorVia.STAIRS -> c.getString(if (delta > 0) R.string.way_stairs_up else R.string.way_stairs_down, n)
            else -> c.getString(if (delta > 0) R.string.way_go_up else R.string.way_go_down, n)
        }
    }

    /** The action itself, e.g. "Turn right" / "Take the lift down 1 level". */
    fun action(c: Context, i: Instr) = if (i.floorDelta != 0) floorChange(c, i.floorDelta, i.via) else turn(c, i.turn)

    /** "In 20 m, turn right" (or just the action when [dist] is null); null instruction = walk to the start. */
    fun spoken(c: Context, i: Instr?, dist: Double?): String = when {
        i == null -> c.getString(R.string.way_v_to_start, (dist ?: 0.0).toInt())
        dist == null || dist < 6 -> action(c, i)
        else -> c.getString(R.string.way_in_m, dist.toInt(), action(c, i))
    }
}
