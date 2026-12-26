package com.lonny.sensorwidget

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * Developer view of the heading pipeline: the phone's attitude in 3D over a compass rose, with the directions the
 * service works with (where the phone points, the walking direction it uses, the walking direction from acceleration
 * alone, GNSS course and compass), and how far each has been from the GNSS course over the last two minutes. Turning
 * the phone in the hand or putting it in a pocket should show the pointing arrow moving while the others stay.
 */
class WayDebugActivity : LocalizedActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            AppTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.way_debug_title)) },
                        navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                    )
                }) { padding ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
                        WayDebugScreen()
                        Spacer(Modifier.height(32.dp))
                    }
                }
            }
        }
    }

    override fun onStart() { super.onStart(); WayService.debugOn = true }
    override fun onStop() { WayService.debugOn = false; super.onStop() }
}

private val CPointing = Color(0xFF64748B)
private val CWalk = Color(0xFF00A3A3)
private val CAccel = Color(0xFFF97316)
private val CGps = Color(0xFF22C55E)
private val CCompass = Color(0xFFA855F7)

private class DebugSample(val t: Long, val walk: Double?, val accel: Double?, val pointing: Double?, val compass: Double?)

@Composable
private fun WayDebugScreen() {
    val d by WayService.debug.collectAsState()
    val mode by WayService.state.collectAsState()
    var follow by remember { mutableStateOf(true) }
    var yawAdj by remember { mutableStateOf(0.0) }
    var elev by remember { mutableStateOf(60.0) }
    val history = remember { mutableStateListOf<DebugSample>() }
    LaunchedEffect(d?.t) {
        val x = d ?: return@LaunchedEffect
        if (history.isNotEmpty() && x.t - history.last().t < 500) return@LaunchedEffect
        val g = x.gps
        fun err(v: Double?) = if (g == null || v == null) null else WayMath.angleDiff(g, v)
        history += DebugSample(x.t, err(x.walk), err(x.accel), err(x.pointing), err(x.compass))
        while (history.isNotEmpty() && x.t - history.first().t > 120_000) history.removeAt(0)
    }

    Spacer(Modifier.height(8.dp))
    val live = d?.takeIf { mode.mode != WayMode.IDLE && SystemClock.elapsedRealtime() - it.t < 5000 }
    if (live == null) {
        AppCard(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.way_debug_none), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilterChip(follow, { follow = true; yawAdj = 0.0 }, { Text(stringResource(R.string.way_debug_follow)) })
        FilterChip(!follow, { follow = false; yawAdj = 0.0 }, { Text(stringResource(R.string.way_debug_north_up)) })
        Spacer(Modifier.weight(1f))
        Text(stringResource(R.string.way_debug_drag), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(8.dp))
    AppCard(Modifier.fillMaxWidth()) {
        val dark = MaterialTheme.colorScheme.background.let { it.red + it.green + it.blue < 1.5f }
        val ink = MaterialTheme.colorScheme.onSurface
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(1f).pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    yawAdj -= drag.x * 0.4
                    elev = (elev + drag.y * 0.3).coerceIn(5.0, 90.0)
                }
            }
        ) {
            val yaw = (if (follow) live.walk else 0.0) + yawAdj
            drawScene(live, Cam(Math.toRadians(yaw), Math.toRadians(elev), size.width / 2, size.height * 0.56f, size.minDimension * 0.4f), ink, dark)
        }
        Legend(live)
    }
    Spacer(Modifier.height(12.dp))
    SectionTitle(stringResource(R.string.way_debug_chart))
    AppCard(Modifier.fillMaxWidth()) {
        val ink = MaterialTheme.colorScheme.onSurfaceVariant
        Canvas(Modifier.fillMaxWidth().height(180.dp)) { drawChart(history.toList(), ink) }
        Spacer(Modifier.height(8.dp))
        if (live.gps == null) Text(stringResource(R.string.way_debug_no_gps), style = MaterialTheme.typography.bodySmall, color = ink)
    }
    Spacer(Modifier.height(12.dp))
    AppCard(Modifier.fillMaxWidth()) { Numbers(live) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend(d: WayDebug) {
    @Composable fun item(c: Color, label: Int, v: Double?, extra: String = "") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(c, CircleShape))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(label) + " " + (v?.let { "%.0f°".format(norm(it)) } ?: "—") + extra, style = MaterialTheme.typography.labelMedium)
        }
    }
    Spacer(Modifier.height(8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item(CWalk, R.string.way_debug_walk, d.walk)
        item(CPointing, R.string.way_debug_pointing, d.pointing)
        item(CAccel, R.string.way_debug_accel, d.accel, d.accel?.let { " (q %.2f)".format(d.accelQuality) } ?: "")
        item(CGps, R.string.way_debug_gps, d.gps)
        item(CCompass, R.string.way_debug_compass, d.compass)
    }
}

@Composable
private fun Numbers(d: WayDebug) {
    @Composable fun row(a: Pair<Int, String>, b: Pair<Int, String>) {
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
            KeyValue(stringResource(a.first), a.second, Modifier.weight(1f))
            KeyValue(stringResource(b.first), b.second, Modifier.weight(1f))
        }
    }
    val yes = stringResource(R.string.way_debug_yes); val no = stringResource(R.string.way_debug_no)
    row(R.string.way_debug_grip to "%+.0f°".format(d.grip), R.string.way_debug_bias to "%+.1f°".format(d.bias))
    row(R.string.way_debug_relocks to (d.relocks.toString() + (d.lastRelockAgoS?.let { " · %.0f s".format(it) } ?: "")),
        R.string.way_debug_gaps to d.gaps.toString())
    row(R.string.way_debug_steps to "${d.steps} (${d.ownSteps})",
        R.string.way_debug_gps_q to (d.gpsAcc?.let { "±%.0f m · %.1f m/s".format(it, d.gpsSpeed) } ?: "—"))
    row(R.string.way_debug_viewing to (if (d.viewing) yes else no), R.string.way_debug_regrip to (if (d.regripping) yes else no))
    row(R.string.way_debug_absolute to (if (d.absolute) yes else no),
        R.string.way_debug_tilt to tiltOf(d.rot))
    val s by WayService.state.collectAsState()
    row(
        R.string.way_debug_root to (if (s.rootActive) yes else no),
        R.string.way_debug_wifi to "${s.wifiAnchors} / ${s.wifiMatches}",
    )
}

/** World "up" in device axes: (0, 0, 1) flat screen up, (0, 1, 0) upright, (0, -1, 0) top edge down (pocket). */
private fun tiltOf(r: FloatArray): String {
    val ux = r[6]; val uy = r[7]; val uz = r[8]
    return "(%.2f, %.2f, %.2f)".format(ux, uy, uz)
}

private fun norm(b: Double) = ((b % 360) + 360) % 360

/** Camera: [yaw] is the bearing shown straight up the screen, [elev] how far above the horizon we look from. */
private class Cam(yaw: Double, elev: Double, val cx: Float, val cy: Float, val scale: Float) {
    private val c = cos(yaw); private val s = sin(yaw); private val se = sin(elev); private val ce = cos(elev)
    /** World (x east, y north, z up) → screen x, y and depth (larger = farther). */
    fun project(x: Double, y: Double, z: Double): Triple<Float, Float, Double> {
        val xr = x * c - y * s; val yr = x * s + y * c
        val sy = yr * se + z * ce; val depth = yr * ce - z * se
        val f = 3.5 / (3.5 + depth)
        return Triple(cx + (xr * f * scale).toFloat(), cy - (sy * f * scale).toFloat(), depth)
    }
    fun offset(x: Double, y: Double, z: Double) = project(x, y, z).let { Offset(it.first, it.second) }
}

private fun DrawScope.drawScene(d: WayDebug, cam: Cam, ink: Color, dark: Boolean) {
    // Compass rose on the ground.
    for ((r, a) in listOf(1.0 to 0.45f, 0.5 to 0.2f)) {
        val p = Path()
        for (k in 0..72) {
            val b = Math.toRadians(k * 5.0); val o = cam.offset(r * sin(b), r * cos(b), 0.0)
            if (k == 0) p.moveTo(o.x, o.y) else p.lineTo(o.x, o.y)
        }
        drawPath(p, ink.copy(alpha = a), style = Stroke(1.5.dp.toPx()))
    }
    for (k in 0 until 12) {
        val b = Math.toRadians(k * 30.0); val r0 = if (k % 3 == 0) 0.9 else 0.95
        drawLine(ink.copy(alpha = 0.4f), cam.offset(r0 * sin(b), r0 * cos(b), 0.0), cam.offset(sin(b), cos(b), 0.0), 1.5.dp.toPx())
    }
    val paint = Paint().apply {
        isAntiAlias = true; textAlign = Paint.Align.CENTER; textSize = 14.dp.toPx(); typeface = Typeface.DEFAULT_BOLD
    }
    for ((k, label) in listOf("N", "E", "S", "W").withIndex()) {
        val b = Math.toRadians(k * 90.0); val o = cam.offset(1.14 * sin(b), 1.14 * cos(b), 0.0)
        paint.color = (if (k == 0) Color(0xFFEF4444) else ink).toArgb()
        drawContext.canvas.nativeCanvas.drawText(label, o.x, o.y + paint.textSize / 3, paint)
    }

    // Direction arrows on the ground, drawn under the phone.
    fun arrow(b: Double?, c: Color, len: Double, width: Float) {
        b ?: return
        val r = Math.toRadians(b)
        val tip = cam.offset(len * sin(r), len * cos(r), 0.0)
        drawLine(c, cam.offset(0.0, 0.0, 0.0), tip, width, StrokeCap.Round)
        for (side in listOf(-1, 1)) {
            val rb = r + Math.PI + side * 0.45
            drawLine(c, tip, cam.offset(len * sin(r) + 0.16 * sin(rb), len * cos(r) + 0.16 * cos(rb), 0.0), width, StrokeCap.Round)
        }
    }
    val w = 5.dp.toPx()
    arrow(d.compass, CCompass, 0.8, w * 0.7f)
    arrow(d.gps, CGps, 1.0, w)
    arrow(d.accel, CAccel.copy(alpha = (0.35 + 0.65 * d.accelQuality.coerceIn(0.0, 1.0)).toFloat()), 0.9, w)
    arrow(d.pointing, CPointing, 0.7, w * 0.8f)
    arrow(d.walk, CWalk, 1.05, w * 1.2f)

    // The phone: device axes (x right, y top, z out of the screen) → game frame (rot) → walking frame (off).
    val hw = 0.14; val hh = 0.29; val hd = 0.025; val lift = 0.3
    val off = Math.toRadians(d.off); val co = cos(off); val so = sin(off)
    val m = d.rot
    fun world(x: Double, y: Double, z: Double): DoubleArray {
        val gx = m[0] * x + m[1] * y + m[2] * z; val gy = m[3] * x + m[4] * y + m[5] * z; val gz = m[6] * x + m[7] * y + m[8] * z
        return doubleArrayOf(gx * co + gy * so, -gx * so + gy * co, gz)
    }
    val corners = listOf(
        doubleArrayOf(-hw, -hh, -hd), doubleArrayOf(hw, -hh, -hd), doubleArrayOf(hw, hh, -hd), doubleArrayOf(-hw, hh, -hd),
        doubleArrayOf(-hw, -hh, hd), doubleArrayOf(hw, -hh, hd), doubleArrayOf(hw, hh, hd), doubleArrayOf(-hw, hh, hd),
    ).map { world(it[0], it[1], it[2]) }
    // Shadow straight below.
    val shadow = Path()
    listOf(0, 1, 2, 3).forEachIndexed { i, k -> val o = cam.offset(corners[k][0], corners[k][1], 0.0); if (i == 0) shadow.moveTo(o.x, o.y) else shadow.lineTo(o.x, o.y) }
    shadow.close()
    drawPath(shadow, Color.Black.copy(alpha = if (dark) 0.35f else 0.15f))
    drawLine(ink.copy(alpha = 0.3f), cam.offset(0.0, 0.0, 0.0), cam.offset(0.0, 0.0, lift), 1.dp.toPx())

    val pts = corners.map { cam.project(it[0], it[1], it[2] + lift) }
    class Face(val i: IntArray, val fill: Color, val screen: Boolean)
    val faces = listOf(
        Face(intArrayOf(0, 1, 2, 3), Color(0xFF475569), false),
        Face(intArrayOf(4, 5, 6, 7), Color(0xFF38BDF8), true),
        Face(intArrayOf(0, 4, 7, 3), Color(0xFF94A3B8), false),
        Face(intArrayOf(1, 5, 6, 2), Color(0xFF94A3B8), false),
        Face(intArrayOf(3, 2, 6, 7), Color(0xFFE2E8F0), false), // top edge: light, to tell it from the bottom
        Face(intArrayOf(0, 1, 5, 4), Color(0xFF334155), false),
    )
    for (f in faces.sortedByDescending { f -> f.i.sumOf { pts[it].third } }) {
        val p = Path()
        f.i.forEachIndexed { n, k -> if (n == 0) p.moveTo(pts[k].first, pts[k].second) else p.lineTo(pts[k].first, pts[k].second) }
        p.close()
        drawPath(p, f.fill.copy(alpha = 0.8f)) // see-through: the arrows below stay visible
        drawPath(p, Color(0xFF1E293B), style = Stroke(1.dp.toPx()))
        if (f.screen) {
            // Camera notch near the top edge.
            val n = world(0.0, hh * 0.8, hd)
            drawCircle(Color(0xFF0F172A), 3.dp.toPx(), cam.offset(n[0], n[1], n[2] + lift))
        }
    }
}

private fun DrawScope.drawChart(h: List<DebugSample>, ink: Color) {
    val left = 34.dp.toPx(); val wPx = size.width - left; val hPx = size.height
    fun y(v: Double) = (hPx / 2 - v.coerceIn(-180.0, 180.0) / 180.0 * hPx / 2).toFloat()
    val paint = Paint().apply { isAntiAlias = true; textSize = 10.dp.toPx(); color = ink.toArgb(); textAlign = Paint.Align.RIGHT }
    for (v in listOf(-180, -90, -45, 0, 45, 90, 180)) {
        drawLine(ink.copy(alpha = if (v == 0) 0.6f else 0.18f), Offset(left, y(v.toDouble())), Offset(size.width, y(v.toDouble())), 1.dp.toPx())
        if (v % 90 == 0) drawContext.canvas.nativeCanvas.drawText("%+d°".format(v), left - 4.dp.toPx(), y(v.toDouble()) + paint.textSize / 3, paint)
    }
    val end = h.lastOrNull()?.t ?: return
    fun x(t: Long) = left + (wPx * (1 - (end - t) / 120_000.0)).toFloat()
    for ((sel, c) in listOf<Pair<(DebugSample) -> Double?, Color>>(
        { s: DebugSample -> s.compass } to CCompass, { s: DebugSample -> s.pointing } to CPointing,
        { s: DebugSample -> s.accel } to CAccel, { s: DebugSample -> s.walk } to CWalk,
    )) {
        var prev: Pair<Long, Double>? = null
        for (s in h) {
            val v = sel(s)
            if (v == null) { prev = null; continue }
            val p = prev
            // No line across a gap, or across the ±180° wrap.
            if (p != null && s.t - p.first < 2000 && kotlin.math.abs(v - p.second) < 180)
                drawLine(c, Offset(x(p.first), y(p.second)), Offset(x(s.t), y(v)), 2.dp.toPx(), StrokeCap.Round)
            else drawCircle(c, 1.5.dp.toPx(), Offset(x(s.t), y(v)))
            prev = s.t to v
        }
    }
}
