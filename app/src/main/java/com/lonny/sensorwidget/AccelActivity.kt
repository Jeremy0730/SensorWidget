package com.lonny.sensorwidget

import android.Manifest
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.GpsFixed
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.DateFormat
import java.util.Date
import kotlin.math.sqrt

enum class AccelPhase { NO_PERMISSION, WAITING_GPS, MOVING, READY, RUNNING, DONE, ABORTED }

/** kind 0: speed range start -> end km/h (start 0 = standing start, otherwise rolling). kind 1: distance from a standstill. */
data class PerfConfig(val kind: Int = 0, val start: Int = 0, val end: Int = 100, val dist: Int = 402) {
    val rolling get() = kind == 0 && start > 0
    val label get() = if (kind == 0) "$start–$end km/h" else "$dist m"
    companion object {
        val STARTS = listOf(0, 20, 40, 60, 80, 100)
        val ENDS = listOf(50, 60, 80, 100, 120, 150, 200)
        val DISTS = listOf(100, 201, 400, 402, 805, 1000)
        private val SPEED_MARKS = listOf(30, 50, 60, 80, 100, 120, 150, 200)
        private val DIST_MARKS = listOf(60, 100, 201, 402, 805)
        fun load(ctx: Context) = PerfConfig(PerfPrefs.kind(ctx), PerfPrefs.start(ctx), PerfPrefs.end(ctx), PerfPrefs.distance(ctx))
    }
    /** Intermediate speed checkpoints (km/h) to record, including the target in speed mode. */
    fun speedMarks() = if (kind == 0) SPEED_MARKS.filter { it in (start + 1) until end } + end else SPEED_MARKS
    fun distMarks() = if (kind == 1) DIST_MARKS.filter { it < dist } else emptyList()
}

data class AccelUi(
    val phase: AccelPhase = AccelPhase.WAITING_GPS,
    val speedKmh: Float = 0f,
    val accuracy: Float = 0f,
    val gpsHz: Double = 0.0,
    /** Elapsed-realtime nanos of the start. */
    val t0: Long = 0L,
    val meters: Double = 0.0,
    val result: PerfRun? = null,
)

/**
 * Acceleration timer. Standing starts take the launch instant from the linear-acceleration sensor (high rate);
 * rolling starts take it from the interpolated crossing of the start speed. Speed and distance checkpoints are
 * interpolated between GNSS fixes using their own timestamps, assuming constant acceleration within each interval.
 */
class AccelEngine(private val ctx: Context) : SensorEventListener {
    val ui = MutableStateFlow(AccelUi())
    var cfg = PerfConfig.load(ctx); private set

    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val locator = Locator(ctx, 0) { onFix(it) }
    private val fixTimes = ArrayDeque<Long>()
    private var stillSince = 0L
    private val accelBuf = ArrayDeque<Pair<Long, Float>>() // (nanos, |a|) ~1.5 s history
    private var accelSmooth = 0f
    private var aboveSince = 0L
    private var peak = 0f
    private var prev: Pair<Long, Float>? = null // (nanos, m/s) last integrated point
    private var lastFix: Pair<Long, Float>? = null // last fix while waiting (rolling start)
    private var dist = 0.0
    private val splits = ArrayList<PerfSplit>()
    private var lastGood: Location? = null

    fun start(): Boolean {
        if (!Locator.hasPermission(ctx)) { ui.value = AccelUi(AccelPhase.NO_PERMISSION); return false }
        locator.start()
        (sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
            ?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        return true
    }

    fun stop() { locator.stop(); sm.unregisterListener(this) }

    fun configure(c: PerfConfig) {
        cfg = c; PerfPrefs.save(ctx, c.kind, c.start, c.end, c.dist); reset()
    }

    fun reset() {
        stillSince = 0; aboveSince = 0; peak = 0f; prev = null; lastFix = null; dist = 0.0; splits.clear()
        ui.value = ui.value.copy(phase = AccelPhase.WAITING_GPS, t0 = 0L, meters = 0.0, result = null)
    }

    override fun onSensorChanged(e: SensorEvent) {
        val raw = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).let {
            if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) kotlin.math.abs(it - SensorManager.GRAVITY_EARTH) else it
        }
        accelSmooth += 0.15f * (raw - accelSmooth) // damp engine/road vibration
        accelBuf.addLast(e.timestamp to accelSmooth)
        while (accelBuf.isNotEmpty() && e.timestamp - accelBuf.first().first > 1_500_000_000L) accelBuf.removeFirst()

        val u = ui.value
        when (u.phase) {
            AccelPhase.READY -> if (!cfg.rolling) {
                // Launch = smoothed acceleration above 1.2 m/s² (~0.12 g) for 150 ms.
                if (accelSmooth > 1.2f) {
                    if (aboveSince == 0L) aboveSince = e.timestamp
                    if (e.timestamp - aboveSince > 150_000_000L) launch(backdate(), 0f)
                } else aboveSince = 0L
            }
            AccelPhase.RUNNING -> if (accelSmooth / SensorManager.GRAVITY_EARTH > peak) peak = accelSmooth / SensorManager.GRAVITY_EARTH
            else -> {}
        }
    }

    /** Walk back through the buffer to where acceleration first rose above the noise floor. */
    private fun backdate(): Long {
        var t = aboveSince
        for ((ts, a) in accelBuf.reversed()) { if (ts > aboveSince) continue; if (a < 0.4f) break; t = ts }
        return t
    }

    private fun launch(t0: Long, v0: Float) {
        prev = t0 to v0; dist = 0.0; peak = 0f; splits.clear()
        ui.value = ui.value.copy(phase = AccelPhase.RUNNING, t0 = t0, meters = 0.0)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun onFix(loc: Location) {
        val now = SystemClock.elapsedRealtime()
        fixTimes.addLast(now)
        while (fixTimes.isNotEmpty() && now - fixTimes.first() > 5000) fixTimes.removeFirst()
        val hz = if (fixTimes.size > 1) (fixTimes.size - 1) * 1000.0 / (fixTimes.last() - fixTimes.first()).coerceAtLeast(1) else 0.0
        val v = if (loc.hasSpeed()) loc.speed else 0f
        val kmh = v * 3.6f
        val u = ui.value
        ui.value = u.copy(speedKmh = kmh, accuracy = loc.accuracy, gpsHz = hz)

        when (u.phase) {
            AccelPhase.WAITING_GPS, AccelPhase.MOVING, AccelPhase.READY ->
                if (cfg.rolling) waitRolling(loc, v, u.phase) else waitStanding(loc, kmh, now, u.phase)
            AccelPhase.RUNNING -> onRunningFix(loc)
            else -> {}
        }
    }

    private fun waitStanding(loc: Location, kmh: Float, now: Long, phase: AccelPhase) {
        val good = loc.accuracy <= 10f
        val still = kmh < 1.5f
        val next = when {
            !good -> AccelPhase.WAITING_GPS
            !still -> {
                // GPS saw motion before the accelerometer trigger: start from the last stationary fix.
                if (phase == AccelPhase.READY && kmh < 15f) {
                    launch(lastGood?.elapsedRealtimeNanos ?: loc.elapsedRealtimeNanos, 0f); onRunningFix(loc); return
                }
                stillSince = 0; AccelPhase.MOVING
            }
            else -> {
                if (stillSince == 0L) stillSince = now
                if (now - stillSince > 2000) AccelPhase.READY else phase
            }
        }
        if (still && good) lastGood = loc
        ui.value = ui.value.copy(phase = next)
    }

    /** Rolling start: arm below (start - 3) km/h, start the clock at the interpolated upward crossing of start. */
    private fun waitRolling(loc: Location, v: Float, phase: AccelPhase) {
        val t = loc.elapsedRealtimeNanos
        val startMs = cfg.start / 3.6f
        val p = lastFix
        lastFix = t to v
        if (loc.accuracy > 15f) { ui.value = ui.value.copy(phase = AccelPhase.WAITING_GPS); return }
        when {
            phase == AccelPhase.READY && p != null && p.second < startMs && v >= startMs && t > p.first -> {
                val tc = p.first + ((startMs - p.second) / (v - p.second) * (t - p.first)).toLong()
                launch(tc, startMs); onRunningFix(loc)
            }
            v * 3.6f < cfg.start - 3 -> ui.value = ui.value.copy(phase = AccelPhase.READY)
            phase != AccelPhase.READY -> ui.value = ui.value.copy(phase = AccelPhase.MOVING)
        }
    }

    /**
     * Solve for the time offset (s) within an interval of length T where distance r is covered,
     * given speeds v0 -> v1 with constant acceleration.
     */
    private fun timeForDistance(v0: Double, v1: Double, T: Double, r: Double): Double {
        val a = (v1 - v0) / T
        if (kotlin.math.abs(a) < 1e-6) return if (v0 > 0) r / v0 else T
        val disc = v0 * v0 + 2 * a * r
        return if (disc < 0) T else ((-v0 + sqrt(disc)) / a).coerceIn(0.0, T)
    }

    private fun onRunningFix(loc: Location) {
        val t = loc.elapsedRealtimeNanos
        val v = if (loc.hasSpeed()) loc.speed else 0f
        val p = prev ?: (t to v)
        val t0 = ui.value.t0
        var done = false
        if (t > p.first) {
            val T = (t - p.first) / 1e9
            val v0 = p.second.toDouble(); val v1 = v.toDouble()
            val d0 = dist
            val d1 = d0 + (v0 + v1) / 2.0 * T
            // Speed checkpoints (upward crossings).
            for (mark in cfg.speedMarks()) {
                val ms = mark / 3.6
                if (splits.none { it.name == "$mark" } && v0 < ms && v1 >= ms) {
                    val tau = (ms - v0) / (v1 - v0) * T
                    splits += PerfSplit("$mark", (p.first - t0) / 1e9 + tau, mark.toDouble(), d0 + (v0 + ms) / 2.0 * tau)
                    if (cfg.kind == 0 && mark == cfg.end) done = true
                }
            }
            // Distance checkpoints and the distance target.
            val dMarks = cfg.distMarks() + if (cfg.kind == 1) listOf(cfg.dist) else emptyList()
            for (m in dMarks) {
                if (splits.none { it.name == "${m}m" } && d0 < m && d1 >= m) {
                    val tau = timeForDistance(v0, v1, T, m - d0)
                    val vc = v0 + (v1 - v0) * tau / T
                    splits += PerfSplit("${m}m", (p.first - t0) / 1e9 + tau, vc * 3.6, m.toDouble())
                    if (cfg.kind == 1 && m == cfg.dist) done = true
                }
            }
            dist = d1
        }
        prev = t to v
        ui.value = ui.value.copy(meters = dist)
        val elapsed = (t - t0) / 1e9
        val abortBelow = if (cfg.rolling) cfg.start - 10f else 3f
        when {
            done -> finish(true)
            v * 3.6f < abortBelow && elapsed > 2 -> finish(false)  // slowed down / gave up
            elapsed > (if (cfg.kind == 1) 90 else 60) -> finish(false)
            loc.accuracy > 25 -> finish(false)
        }
    }

    private fun finish(ok: Boolean) {
        val targetName = if (cfg.kind == 0) "${cfg.end}" else "${cfg.dist}m"
        val end = splits.firstOrNull { it.name == targetName }
        val run = PerfRun(0, System.currentTimeMillis(), cfg.kind, if (cfg.kind == 0) cfg.start else 0,
            if (cfg.kind == 0) cfg.end else cfg.dist, end?.seconds ?: 0.0, end?.meters ?: dist, end?.kmh ?: (ui.value.speedKmh.toDouble()),
            peak.toDouble(), ui.value.gpsHz, splits.sortedBy { it.seconds }.filter { it.name != targetName })
        if (ok) {
            Db.get(ctx).addPerf(run)
            val secs = "%.2f".format(run.seconds)
            Speaker.speak(ctx) { c ->
                if (run.kind == 0) c.getString(R.string.voice_accel, run.startKmh, run.target, secs)
                else c.getString(R.string.voice_accel_dist, run.target, secs, run.endKmh.toInt())
            }
        }
        ui.value = ui.value.copy(phase = if (ok) AccelPhase.DONE else AccelPhase.ABORTED, result = if (ok) run else null)
    }
}

class AccelActivity : LocalizedActivity() {
    private val permTick = mutableIntStateOf(0)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!Locator.hasPermission(this)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        }
        setContent {
            AppTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.tool_accel)) },
                        navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                    )
                }) { padding ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
                        AccelScreen(permTick.intValue)
                    }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        permTick.intValue++
    }
}

private fun splitName(s: PerfSplit) = if (s.name.endsWith("m")) s.name.dropLast(1) + " m" else s.name + " km/h"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccelScreen(permTick: Int) {
    val ctx = LocalContext.current
    val engine = remember { AccelEngine(ctx) }
    DisposableEffect(permTick) {
        engine.start()
        onDispose { engine.stop() }
    }
    val u by engine.ui.collectAsState()
    var cfg by remember { mutableStateOf(engine.cfg) }
    fun apply(c: PerfConfig) { cfg = c; engine.configure(c) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
    LaunchedEffect(u.phase) { while (u.phase == AccelPhase.RUNNING) { now = SystemClock.elapsedRealtimeNanos(); delay(33) } }
    var history by remember(u.phase) { mutableStateOf(Db.get(ctx).perfRuns()) }

    // ---------- mode ----------
    Spacer(Modifier.height(8.dp))
    val locked = u.phase == AccelPhase.RUNNING
    AppCard(Modifier.fillMaxWidth()) {
        val modes = listOf(R.string.accel_mode_speed, R.string.accel_mode_distance)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            modes.forEachIndexed { i, r ->
                SegmentedButton(cfg.kind == i, { if (!locked) apply(cfg.copy(kind = i)) }, SegmentedButtonDefaults.itemShape(i, modes.size), enabled = !locked) {
                    Text(stringResource(r), maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (cfg.kind == 0) {
            Text(stringResource(R.string.accel_from), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PerfConfig.STARTS.forEach { v ->
                    FilterChip(cfg.start == v, enabled = !locked, onClick = {
                        apply(cfg.copy(start = v, end = if (cfg.end > v) cfg.end else PerfConfig.ENDS.first { it > v }))
                    }, label = { Text("$v") })
                }
            }
            Text(stringResource(R.string.accel_to), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PerfConfig.ENDS.filter { it > cfg.start }.forEach { v ->
                    FilterChip(cfg.end == v, enabled = !locked, onClick = { apply(cfg.copy(end = v)) }, label = { Text("$v") })
                }
            }
        } else {
            Text(stringResource(R.string.accel_dist_label), style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PerfConfig.DISTS.forEach { v ->
                    FilterChip(cfg.dist == v, enabled = !locked, onClick = { apply(cfg.copy(dist = v)) }, label = { Text("$v m") })
                }
            }
        }
    }

    val (statusText, statusColor) = when (u.phase) {
        AccelPhase.NO_PERMISSION -> stringResource(R.string.need_location) to MaterialTheme.colorScheme.error
        AccelPhase.WAITING_GPS -> stringResource(R.string.accel_wait_gps) to Color(0xFFFF9500)
        AccelPhase.MOVING -> (if (cfg.rolling) stringResource(R.string.accel_slow_below, cfg.start - 3)
            else stringResource(R.string.accel_stop_first)) to Color(0xFFFF9500)
        AccelPhase.READY -> (if (cfg.rolling) stringResource(R.string.accel_ready_rolling, cfg.start)
            else stringResource(R.string.accel_ready)) to Color(0xFF34C759)
        AccelPhase.RUNNING -> stringResource(R.string.accel_running) to MaterialTheme.colorScheme.primary
        AccelPhase.DONE -> stringResource(R.string.accel_done) to Color(0xFF34C759)
        AccelPhase.ABORTED -> stringResource(R.string.accel_aborted) to MaterialTheme.colorScheme.error
    }

    Spacer(Modifier.height(10.dp))
    AppCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.surfaceContainer) {
        Text(cfg.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(statusText, style = MaterialTheme.typography.titleMedium, color = statusColor, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        val big = when (u.phase) {
            AccelPhase.RUNNING -> "%.2f".format((now - u.t0) / 1e9)
            AccelPhase.DONE -> "%.2f".format(u.result?.seconds ?: 0.0)
            else -> "0.00"
        }
        Text(big + " s", fontSize = 72.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.CenterHorizontally))
        val sub = if (cfg.kind == 1 && (u.phase == AccelPhase.RUNNING || u.phase == AccelPhase.DONE))
            "%.0f km/h · %.0f m".format(u.speedKmh, u.meters) else "%.0f km/h".format(u.speedKmh)
        Text(sub, style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(10.dp))
        val progress = if (cfg.kind == 1) (u.meters / cfg.dist).toFloat() else u.speedKmh / cfg.end
        Bar(progress.coerceIn(0f, 1f), MaterialTheme.colorScheme.primary)
    }

    Spacer(Modifier.height(10.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip(onClick = {}, label = { Text("GPS ±%.0f m".format(u.accuracy)) }, leadingIcon = { Icon(Icons.Rounded.GpsFixed, null, Modifier.size(18.dp)) })
        AssistChip(onClick = {}, label = { Text("%.1f Hz".format(u.gpsHz)) }, leadingIcon = { Icon(Icons.Rounded.Speed, null, Modifier.size(18.dp)) })
    }

    u.result?.let { r ->
        SectionTitle(stringResource(R.string.accel_result) + " · " + r.label)
        AppCard(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                KeyValue(stringResource(R.string.accel_time), "%.2f s".format(r.seconds))
                if (r.kind == 1) KeyValue(stringResource(R.string.accel_trap), "%.1f km/h".format(r.endKmh))
                else KeyValue(stringResource(R.string.accel_distance), "%.0f m".format(r.meters))
                KeyValue(stringResource(R.string.accel_peak_g), "%.2f g".format(r.peakG))
            }
            if (r.splits.isNotEmpty()) {
                Spacer(Modifier.height(10.dp)); HorizontalDivider(); Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.accel_splits), style = MaterialTheme.typography.labelLarge)
                r.splits.forEach { sp ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(splitName(sp), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text("%.2f s".format(sp.seconds), Modifier.width(80.dp), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                        Text(if (sp.name.endsWith("m")) "%.0f km/h".format(sp.kmh) else "%.0f m".format(sp.meters),
                            Modifier.width(90.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Text("GPS %.1f Hz".format(r.gpsHz), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
    }
    if (u.phase == AccelPhase.DONE || u.phase == AccelPhase.ABORTED) {
        Button(onClick = { engine.reset() }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(stringResource(R.string.accel_again)) }
    }

    Spacer(Modifier.height(12.dp))
    AppCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.errorContainer) {
        Row {
            Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.accel_how), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }

    SectionTitle(stringResource(R.string.history))
    if (history.isEmpty()) Text(stringResource(R.string.no_history), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
    val df = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val bestIds = remember(history) { history.groupBy { it.key }.values.mapNotNull { g -> g.minByOrNull { it.seconds }?.id }.toSet() }
    history.forEach { r ->
        AppCard(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.label + "  " + "%.2f s".format(r.seconds) + if (r.id in bestIds) "  🏆" else "",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    val extra = if (r.kind == 1) stringResource(R.string.accel_trap) + " %.0f km/h".format(r.endKmh) else "%.0f m".format(r.meters)
                    Text(df.format(Date(r.time)) + " · " + extra + " · " + "%.2f g".format(r.peakG), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { Db.get(ctx).deletePerf(r.id); history = Db.get(ctx).perfRuns() }) {
                    Icon(Icons.Rounded.Delete, stringResource(R.string.delete))
                }
            }
        }
    }
    Spacer(Modifier.height(32.dp))
}
