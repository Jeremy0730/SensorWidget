package com.lonny.sensorwidget

import android.Manifest
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.runtime.DisposableEffect
import kotlin.math.sqrt
import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Route
import androidx.compose.material.icons.rounded.SatelliteAlt
import androidx.compose.material.icons.rounded.Stairs
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import java.text.DateFormat
import java.util.Date
import kotlin.math.hypot

class WayActivity : LocalizedActivity() {
    private val permTick = mutableIntStateOf(0)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The service was killed with the app: pick the saved session up again.
        if (WayService.state.value.mode == WayMode.IDLE && WayService.hasSession(this) && Locator.hasPermission(this))
            WayService.send(this, WayService.ACTION_RESTORE)
        setContent {
            AppTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.tool_way)) },
                        navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                        actions = {
                            val st by WayService.state.collectAsState()
                            if (st.mode != WayMode.IDLE) IconButton(onClick = {
                                startActivity(android.content.Intent(this@WayActivity, WayDebugActivity::class.java))
                            }) { Icon(Icons.Rounded.ViewInAr, stringResource(R.string.way_debug_title)) }
                        },
                    )
                }) { padding ->
                    val s by WayService.state.collectAsState()
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
                        Spacer(Modifier.height(8.dp))
                        when (s.mode) {
                            WayMode.IDLE -> WayIdle(permTick.intValue) { requestPerms() }
                            WayMode.RECORDING -> WayRecording(s)
                            WayMode.RETURNING -> WayReturning(s)
                        }
                        Spacer(Modifier.height(32.dp))
                    }
                }
            }
        }
    }

    private fun requestPerms() {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 29) p += Manifest.permission.ACTIVITY_RECOGNITION
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(p.toTypedArray(), 1)
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        permTick.intValue++
    }

    override fun onResume() { super.onResume(); permTick.intValue++ }
    override fun onStart() { super.onStart(); WayService.onUi?.invoke(true) }
    override fun onStop() { WayService.onUi?.invoke(false); super.onStop() }
}

private val Teal = Color(0xFF00A3A3)

@Composable
private fun WayIdle(permTick: Int, requestPerms: () -> Unit) {
    val ctx = LocalContext.current
    val hasLoc = remember(permTick) { Locator.hasPermission(ctx) }
    val hasSteps = remember(permTick) { stepsPermitted(ctx) }
    var note by remember { mutableStateOf("") }
    AppCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(Icons.Rounded.Explore, Teal, 44)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.way_intro), style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(R.string.way_note)) }, placeholder = { Text(stringResource(R.string.way_note_hint)) })
        Spacer(Modifier.height(20.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Button(
                onClick = { if (!hasLoc || !hasSteps) requestPerms() else WayService.send(ctx, WayService.ACTION_START) { putExtra("note", note.trim()) } },
                shape = CircleShape, modifier = Modifier.size(132.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Teal, contentColor = Color.White),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(40.dp))
                    Text(stringResource(R.string.way_start), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
            }
        }
        if (!hasLoc || !hasSteps) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.way_need_perm), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
    Spacer(Modifier.height(12.dp))
    ParkSettingCard(permTick)
    HistorySection()
    AccuracySection(hasLoc && hasSteps, requestPerms)
    SectionTitle(stringResource(R.string.way_tips_title))
    AppCard(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.way_tips), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WayRecording(s: WayState) {
    val ctx = LocalContext.current
    var confirmFinish by remember { mutableStateOf(false) }
    if (s.test) {
        AppCard(Modifier.fillMaxWidth(), container = Color(0xFF5E97F6).copy(alpha = 0.15f)) {
            Text(stringResource(R.string.way_test_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.way_test_howto), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(10.dp))
            Button({ WayService.send(ctx, WayService.ACTION_CLOSE_TEST) }, Modifier.fillMaxWidth().height(56.dp), enabled = s.steps > 0) {
                Text(stringResource(R.string.way_test_back))
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    if (s.auto) {
        AppCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.park_auto_note), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton({ WayService.send(ctx, WayService.ACTION_DISCARD) }) { Text(stringResource(R.string.park_discard)) }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    Stats(s)
    Spacer(Modifier.height(12.dp))
    FloorCard(s)
    Spacer(Modifier.height(12.dp))
    AppCard(Modifier.fillMaxWidth()) {
        MapPanel(s)
        Spacer(Modifier.height(8.dp))
        MarkButton()
    }
    if (s.test) {
        Spacer(Modifier.height(12.dp))
        OutlinedButton({ WayService.send(ctx, WayService.ACTION_FINISH) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.way_test_cancel)) }
        return
    }
    Spacer(Modifier.height(12.dp))
    ParkingCard(s)
    SectionTitle(stringResource(R.string.way_go_back))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button({ WayService.send(ctx, WayService.ACTION_RETURN) { putExtra("kind", ReturnKind.BACKTRACK.name) } },
            Modifier.weight(1f).height(64.dp), enabled = s.trail.size > 1, shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Teal, contentColor = Color.White)) {
            Icon(Icons.AutoMirrored.Rounded.Undo, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.way_backtrack))
        }
        Button({ WayService.send(ctx, WayService.ACTION_RETURN) { putExtra("kind", ReturnKind.SHORTEST.name) } },
            Modifier.weight(1f).height(64.dp), enabled = s.trail.size > 1, shape = RoundedCornerShape(20.dp)) {
            Icon(Icons.Rounded.Route, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.way_shortest))
        }
    }
    Spacer(Modifier.height(12.dp))
    OutlinedButton({ confirmFinish = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.way_finish)) }
    if (confirmFinish) FinishDialog { confirmFinish = false }
}

@Composable
private fun FinishDialog(dismiss: () -> Unit) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.way_finish)) },
        text = { Text(stringResource(R.string.way_finish_confirm)) },
        confirmButton = { TextButton({ dismiss(); WayService.send(ctx, WayService.ACTION_FINISH) }) { Text(stringResource(R.string.way_finish)) } },
        dismissButton = { TextButton(dismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun Stats(s: WayState) {
    AppCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            KeyValue(stringResource(R.string.way_walked), "%.0f m".format(s.distance), Modifier.weight(1f))
            KeyValue(stringResource(R.string.way_steps), s.steps.toString(), Modifier.weight(1f))
            KeyValue(stringResource(R.string.way_to_start), "%.0f m".format(hypot(s.x, s.y)), Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Explore, null, Modifier.size(16.dp), tint = if (s.compassOk) Color(0xFF34C759) else Color(0xFFFF9500))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(if (s.compassOk) R.string.way_compass_ok else R.string.way_compass_bad), style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.width(12.dp))
            Icon(Icons.Rounded.SatelliteAlt, null, Modifier.size(16.dp), tint = if ((s.gpsAccuracy ?: 99f) <= 15f) Color(0xFF34C759) else MaterialTheme.colorScheme.outline)
            Spacer(Modifier.width(4.dp))
            Text(s.gpsAccuracy?.let { "GPS ±%.0f m".format(it) } ?: stringResource(R.string.way_no_gps), style = MaterialTheme.typography.labelSmall)
        }
        Text(
            listOfNotNull(
                stringResource(R.string.way_step_len, s.stepLen),
                stringResource(R.string.way_heading_sigma, s.headingSigma),
                if (s.outdoors) stringResource(R.string.way_gps_calibrating) else null,
                s.gridAxis?.let { stringResource(R.string.way_grid_on) },
                if (abs(s.driftPerMin) >= 0.05) stringResource(R.string.way_drift, s.driftPerMin) else null,
                if (s.still) stringResource(R.string.way_still) else null,
                if (s.rootActive) stringResource(R.string.way_root_on) else null,
                if (s.rootActive && (s.wifiAnchors > 0 || s.wifiMatches > 0))
                    stringResource(R.string.way_root_wifi, s.wifiAnchors, s.wifiMatches) else null,
            ).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (s.started > 0) Text(stringResource(R.string.way_since, DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.started))),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun FloorCard(s: WayState) {
    val ctx = LocalContext.current
    AppCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(Icons.Rounded.Stairs, Color(0xFF8E6CEF), 40)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(WayText.floor(ctx, s.floor), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(stringResource(if (s.hasBaro) R.string.way_floor_baro else R.string.way_floor_nobaro),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FilledTonalIconButton({ WayService.send(ctx, WayService.ACTION_FLOOR) { putExtra("delta", 1) } }) { Icon(Icons.Rounded.KeyboardArrowUp, null) }
            FilledTonalIconButton({ WayService.send(ctx, WayService.ACTION_FLOOR) { putExtra("delta", -1) } }) { Icon(Icons.Rounded.KeyboardArrowDown, null) }
        }
        s.floorEvent?.let { (delta, via) ->
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.way_floor_detected, WayText.floorChange(ctx, delta, via)), style = MaterialTheme.typography.bodyMedium)
            Row {
                TextButton({ WayService.send(ctx, WayService.ACTION_FLOOR_OK) }) { Text(stringResource(R.string.way_correct)) }
                TextButton({ WayService.send(ctx, WayService.ACTION_FLOOR) { putExtra("delta", -delta); putExtra("correct", true) } }) {
                    Text(stringResource(R.string.way_wrong))
                }
            }
        }
    }
}

@Composable
private fun ParkingCard(s: WayState) {
    val ctx = LocalContext.current
    var note by remember(s.note) { mutableStateOf(s.note) }
    val photoFile = remember { WayService.photoFile(ctx) }
    var photoVer by remember { mutableIntStateOf(0) }
    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) { photoVer++; WayService.send(ctx, WayService.ACTION_NOTE) { putExtra("photo", photoFile.path) } }
    }
    AppCard(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.way_parking), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(note, { note = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text(stringResource(R.string.way_note_hint)) })
            if (note != s.note) TextButton({ WayService.send(ctx, WayService.ACTION_NOTE) { putExtra("note", note.trim()) } }) { Text(stringResource(R.string.save)) }
        }
        Spacer(Modifier.height(8.dp))
        FilledTonalButton({
            take.launch(FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", photoFile))
        }) { Icon(Icons.Rounded.CameraAlt, null); Spacer(Modifier.width(6.dp)); Text(stringResource(if (s.photo != null) R.string.way_retake else R.string.way_photo)) }
        s.photo?.let { Spacer(Modifier.height(8.dp)); Photo(it, photoVer) }
    }
}

@Composable
private fun Photo(path: String, ver: Int) {
    val bmp = remember(path, ver) {
        runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, o)
            var sample = 1; while (o.outWidth / sample > 1200) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }
    bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 260.dp).clip(RoundedCornerShape(16.dp)), contentScale = ContentScale.Crop) }
}

@Composable
private fun WayReturning(s: WayState) {
    val ctx = LocalContext.current
    var confirmFinish by remember { mutableStateOf(false) }
    if (s.arrived) {
        AppCard(Modifier.fillMaxWidth(), container = Color(0xFF34C759).copy(alpha = 0.15f)) {
            Text(stringResource(R.string.way_arrived), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (s.note.isNotBlank()) { Spacer(Modifier.height(6.dp)); Text(s.note, style = MaterialTheme.typography.titleMedium) }
            s.photo?.let { Spacer(Modifier.height(10.dp)); Photo(it, 0) }
            Spacer(Modifier.height(12.dp))
            Button({ WayService.send(ctx, WayService.ACTION_FINISH) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.way_done)) }
            TextButton({ WayService.send(ctx, WayService.ACTION_PAUSE_RETURN) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.way_keep_recording)) }
        }
        Spacer(Modifier.height(12.dp))
    }

    Finder(s)
    AtMarkChips(s)
    Spacer(Modifier.height(12.dp))
    FloorCard(s)
    Spacer(Modifier.height(12.dp))
    AppCard(Modifier.fillMaxWidth()) { MapPanel(s) }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val other = if (s.kind == ReturnKind.BACKTRACK) ReturnKind.SHORTEST else ReturnKind.BACKTRACK
        FilledTonalButton({ WayService.send(ctx, WayService.ACTION_RETURN) { putExtra("kind", other.name) } }, Modifier.weight(1f)) {
            Text(stringResource(if (other == ReturnKind.BACKTRACK) R.string.way_backtrack else R.string.way_shortest))
        }
        OutlinedButton({ WayService.send(ctx, WayService.ACTION_PAUSE_RETURN) }, Modifier.weight(1f)) { Text(stringResource(R.string.way_stop_guide)) }
    }
    Spacer(Modifier.height(8.dp))
    OutlinedButton({ confirmFinish = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.way_finish)) }
    if (confirmFinish) FinishDialog { confirmFinish = false }
}

private fun segLen(route: List<RPt>, from: Int, to: Int): Double {
    var d = 0.0
    for (i in from + 1..minOf(to, route.size - 1)) if (route[i].floor == route[i - 1].floor) d += WayMath.dist(route[i - 1], route[i])
    return d
}

private enum class Facing { AHEAD, SLIGHT_LEFT, SLIGHT_RIGHT, LEFT, RIGHT, BEHIND }

private fun facingFor(diff: Double, wasAhead: Boolean): Facing {
    val a = abs(diff)
    return when {
        a < (if (wasAhead) 25.0 else 15.0) -> Facing.AHEAD // hysteresis so it does not flicker at the edge
        a > 150 -> Facing.BEHIND
        a < 60 -> if (diff < 0) Facing.SLIGHT_LEFT else Facing.SLIGHT_RIGHT
        else -> if (diff < 0) Facing.LEFT else Facing.RIGHT
    }
}

private val FinderDark = Color(0xFF1E2124)
private val FinderGreen = Color(0xFF2FB55D)
private val FinderPurple = Color(0xFF6E56CF)

/**
 * Precision-finding style guidance: a big distance read-out, a plain direction ("ahead", "to your left"), one large
 * arrow that turns smoothly, the whole panel turning green while you face the right way, a haptic tick when you
 * line up, and pulses that speed up as you get close to the start.
 */
@Composable
private fun Finder(s: WayState) {
    val ctx = LocalContext.current
    val p = s.progress
    val nextInstr = p?.let { pr -> s.instrs.firstOrNull { it.at >= pr.seg } }
    val distToInstr = if (p != null && nextInstr != null) p.toNext + segLen(s.route, p.seg, nextInstr.at) else null
    // Left the route on purpose: straight to the start, no route instructions.
    val direct = s.direct
    val floorStep = if (direct) null else nextInstr?.takeIf { it.floorDelta != 0 && s.route.getOrNull(it.at - 1)?.floor == s.floor && (distToInstr ?: 99.0) < 6 }
    val toStart = hypot(s.x, s.y)
    val near = s.floor == 0 && toStart < 4 && (direct || (p?.remaining ?: 99.0) < 8)
    val aim = when {
        direct -> RPt(0.0, 0.0, s.floor)
        p == null || s.planning -> null
        else -> WayNav.aim(s.route, s.x, s.y, s.floor, p)
    }
    val diff = aim?.let { WayMath.angleDiff(s.heading, WayMath.bearing(it.x - s.x, it.y - s.y)) }

    var facing by remember { mutableStateOf(Facing.BEHIND) }
    if (diff != null) facing = facingFor(diff, facing == Facing.AHEAD)
    val aligned = diff != null && facing == Facing.AHEAD && floorStep == null

    // Haptics: one tick when the arrow lines up; near the start, pulses whose rate rises as the distance falls.
    val view = LocalView.current
    LaunchedEffect(aligned) { if (aligned) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
    val latest by rememberUpdatedState(s)
    LaunchedEffect(Unit) {
        while (true) {
            val st = latest
            val d = hypot(st.x, st.y)
            if (st.mode == WayMode.RETURNING && !st.arrived && st.floor == 0 && d < 12 && (st.progress?.remaining ?: 99.0) < 15) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                delay((150 + d * 90).toLong())
            } else delay(400)
        }
    }

    val bg by animateColorAsState(
        when { floorStep != null -> FinderPurple; aligned || near -> FinderGreen; else -> FinderDark }, tween(350), label = "bg",
    )
    // Unwrap the angle so the arrow turns the short way across north instead of spinning round.
    var cum by remember { mutableFloatStateOf(0f) }
    if (diff != null) cum += WayMath.angleDiff(cum.toDouble(), diff).toFloat()
    val angle by animateFloatAsState(cum, spring(dampingRatio = 0.85f, stiffness = 120f), label = "arrow")

    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(bg).padding(24.dp)) {
        Column(Modifier.fillMaxWidth()) {
            Text(stringResource(if (direct) R.string.way_direct else if (s.kind == ReturnKind.BACKTRACK) R.string.way_backtrack else R.string.way_shortest),
                style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.7f))
            Spacer(Modifier.height(4.dp))
            val big = when {
                direct || near -> "%.0f".format(toStart)
                p == null || s.planning -> "…"
                floorStep != null -> WayText.action(ctx, floorStep)
                else -> "%.0f".format(p.remaining)
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(big, color = Color.White, fontWeight = FontWeight.Bold,
                    style = if (floorStep != null) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.displayLarge.copy(fontSize = 72.sp))
                if (floorStep == null && (direct || (p != null && !s.planning)))
                    Text(" " + stringResource(R.string.way_unit_m), color = Color.White, style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.padding(bottom = 10.dp))
            }
            val dirText = when {
                near -> stringResource(R.string.way_dir_near)
                !direct && (s.planning || p == null) -> stringResource(R.string.way_planning)
                floorStep != null -> WayText.floor(ctx, s.floor + floorStep.floorDelta)
                else -> stringResource(when (facing) {
                    Facing.AHEAD -> R.string.way_dir_ahead
                    Facing.SLIGHT_LEFT -> R.string.way_dir_slight_left
                    Facing.SLIGHT_RIGHT -> R.string.way_dir_slight_right
                    Facing.LEFT -> R.string.way_dir_left
                    Facing.RIGHT -> R.string.way_dir_right
                    Facing.BEHIND -> R.string.way_dir_behind
                })
            }
            Text(dirText, color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)

            Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.Center) {
                when {
                    near -> NearPulse(toStart)
                    floorStep != null -> Icon(if (floorStep.floorDelta > 0) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        null, Modifier.size(200.dp), tint = Color.White)
                    diff != null -> FinderArrow(angle, aligned)
                }
            }

            if (direct && !near) Text(stringResource(R.string.way_direct_hint), color = Color.White, style = MaterialTheme.typography.titleMedium)
            // Next manoeuvre and the straight-line hint, small, at the bottom.
            if (!direct && p != null && !s.planning && !near) {
                val next = when {
                    floorStep != null -> stringResource(R.string.way_then_floor)
                    nextInstr != null -> WayText.spoken(ctx, nextInstr, distToInstr)
                    else -> stringResource(R.string.way_then_start)
                }
                Text(next, color = Color.White, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Navigation, null, Modifier.size(16.dp).rotate((WayMath.bearing(-s.x, -s.y) - s.heading).toFloat()),
                        tint = Color.White.copy(alpha = 0.7f))
                    Text(" " + stringResource(R.string.way_straight_to_start, toStart.toInt()) + " · " + WayText.floor(ctx, s.floor),
                        color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                }
                if (p.offRoute > 8) Text(stringResource(R.string.way_off_route, p.offRoute.toInt()), color = Color(0xFFFFB74D), style = MaterialTheme.typography.bodySmall)
            }
            if (!s.compassOk) Text(stringResource(R.string.way_compass_hint), color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** One large arrow inside a ring of dots; the dots in the pointing direction light up. */
@Composable
private fun FinderArrow(angle: Float, aligned: Boolean) {
    val scale by animateFloatAsState(if (aligned) 1.08f else 1f, spring(dampingRatio = 0.5f), label = "scale")
    Canvas(Modifier.size(260.dp)) {
        val c = center
        val ringR = size.minDimension / 2 - 6.dp.toPx()
        for (i in 0 until 48) {
            val a = i * 7.5f
            val off = abs(((a - angle) % 360 + 540) % 360 - 180) // angular distance from the arrow
            val glow = (1f - off / 40f).coerceIn(0f, 1f)
            val r = Math.toRadians(a.toDouble())
            drawCircle(Color.White.copy(alpha = 0.18f + 0.82f * glow), (2.dp.toPx() + 2.5.dp.toPx() * glow),
                Offset(c.x + (ringR * kotlin.math.sin(r)).toFloat(), c.y - (ringR * kotlin.math.cos(r)).toFloat()))
        }
        rotate(angle) {
            val r = (ringR - 34.dp.toPx()) * scale
            val w = r * 0.62f
            val path = Path().apply {
                moveTo(c.x, c.y - r)
                lineTo(c.x + w, c.y + r * 0.05f)
                lineTo(c.x + w * 0.36f, c.y + r * 0.05f)
                lineTo(c.x + w * 0.36f, c.y + r * 0.8f)
                lineTo(c.x - w * 0.36f, c.y + r * 0.8f)
                lineTo(c.x - w * 0.36f, c.y + r * 0.05f)
                lineTo(c.x - w, c.y + r * 0.05f)
                close()
            }
            drawPath(path, Color.White, style = androidx.compose.ui.graphics.drawscope.Fill)
            drawPath(path, Color.White, style = Stroke(10.dp.toPx(), join = StrokeJoin.Round))
        }
    }
}

/** Close to the start: a solid circle that grows as you get closer, with a breathing halo. */
@Composable
private fun NearPulse(dist: Double) {
    val t = rememberInfiniteTransition(label = "pulse")
    val halo by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1200), RepeatMode.Restart), label = "halo")
    val size by animateFloatAsState((1f - (dist / 4.0).toFloat()).coerceIn(0f, 1f), tween(400), label = "size")
    Canvas(Modifier.size(260.dp)) {
        val maxR = this.size.minDimension / 2
        val r = maxR * (0.35f + 0.5f * size)
        drawCircle(Color.White.copy(alpha = 0.35f * (1 - halo)), r + (maxR - r) * halo)
        drawCircle(Color.White, r)
    }
}

/** North-up sketch of the walk: current floor solid, other floors faint, route highlighted, start as a flag. */
@Composable
private fun WayMap(s: WayState, modifier: Modifier, showMe: Boolean = true) {
    val trailColor = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.outlineVariant
    val routeColor = Teal
    val me = Color(0xFFFF3B30)
    val start = Color(0xFF34C759)
    val markColor = Color(0xFFFF9500)
    Canvas(modifier) {
        val xs = s.trail.map { it.x } + s.back.map { it.x } + s.x + s.route.map { it.x } + s.marks.map { it.x } + 0.0
        val ys = s.trail.map { it.y } + s.back.map { it.y } + s.y + s.route.map { it.y } + s.marks.map { it.y } + 0.0
        val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
        val span = maxOf(maxX - minX, maxY - minY, 20.0)
        val pad = 16.dp.toPx()
        val scale = (minOf(size.width, size.height) - 2 * pad) / span
        val cx = (minX + maxX) / 2; val cy = (minY + maxY) / 2
        fun o(x: Double, y: Double) = Offset((size.width / 2 + (x - cx) * scale).toFloat(), (size.height / 2 - (y - cy) * scale).toFloat())

        fun polyline(pts: List<Pair<Double, Double>>, color: Color, width: Float) {
            if (pts.size < 2) return
            val path = Path(); pts.forEachIndexed { i, (x, y) -> val q = o(x, y); if (i == 0) path.moveTo(q.x, q.y) else path.lineTo(q.x, q.y) }
            drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        // Trail split into runs per floor.
        var run = ArrayList<Pair<Double, Double>>(); var runFloor = s.trail.firstOrNull()?.floor
        for (p in s.trail) {
            if (p.floor != runFloor) {
                polyline(run, if (runFloor == s.floor) trailColor.copy(alpha = 0.5f) else faint, 3.dp.toPx())
                run = ArrayList(); runFloor = p.floor
            }
            run += p.x to p.y
        }
        polyline(run, if (runFloor == s.floor) trailColor.copy(alpha = 0.5f) else faint, 3.dp.toPx())
        if (s.route.size > 1) {
            var r = ArrayList<Pair<Double, Double>>(); var rf = s.route.first().floor
            for (p in s.route) {
                if (p.floor != rf) { polyline(r, if (rf == s.floor) routeColor else routeColor.copy(alpha = 0.3f), 5.dp.toPx()); r = ArrayList(); rf = p.floor }
                r += p.x to p.y
            }
            polyline(r, if (rf == s.floor) routeColor else routeColor.copy(alpha = 0.3f), 5.dp.toPx())
        }
        // The way back as actually walked.
        var bRun = ArrayList<Pair<Double, Double>>(); var bFloor = s.back.firstOrNull()?.floor
        for (p in s.back) {
            if (p.floor != bFloor) { polyline(bRun, if (bFloor == s.floor) WayBackColor else WayBackColor.copy(alpha = 0.3f), 3.dp.toPx()); bRun = ArrayList(); bFloor = p.floor }
            bRun += p.x to p.y
        }
        polyline(bRun, if (bFloor == s.floor) WayBackColor else WayBackColor.copy(alpha = 0.3f), 3.dp.toPx())
        // Floor changes as small purple dots.
        for (i in 1 until s.trail.size) if (s.trail[i].floor != s.trail[i - 1].floor) drawCircle(Color(0xFF8E6CEF), 5.dp.toPx(), o(s.trail[i].x, s.trail[i].y))
        for (m in s.marks) {
            val q = o(m.x, m.y); val r = 6.dp.toPx()
            drawPath(Path().apply { moveTo(q.x, q.y - r); lineTo(q.x + r, q.y); lineTo(q.x, q.y + r); lineTo(q.x - r, q.y); close() },
                if (m.floor == s.floor) markColor else markColor.copy(alpha = 0.35f))
        }
        drawCircle(start, 8.dp.toPx(), o(0.0, 0.0))
        drawCircle(Color.White, 3.dp.toPx(), o(0.0, 0.0))
        if (!showMe) return@Canvas
        val m = o(s.x, s.y)
        rotate(s.heading.toFloat(), m) {
            val r = 14.dp.toPx()
            drawPath(Path().apply { moveTo(m.x, m.y - r); lineTo(m.x + r * 0.5f, m.y + r * 0.4f); lineTo(m.x, m.y + r * 0.1f); lineTo(m.x - r * 0.5f, m.y + r * 0.4f); close() }, me)
        }
    }
}

/** The walk on a street map once GPS has placed it (with a switch back to the plain sketch), else the sketch. */
@Composable
private fun MapPanel(s: WayState) {
    val geo = s.geo
    var sketch by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (geo != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(!sketch, { sketch = false }, label = { Text(stringResource(R.string.way_view_map)) })
            FilterChip(sketch, { sketch = true }, label = { Text(stringResource(R.string.way_view_sketch)) })
            Spacer(Modifier.weight(1f))
            Legend(s.back.isNotEmpty(), s.route.size > 1)
        }
        Spacer(Modifier.height(6.dp))
    }
    if (geo != null && !sketch)
        WayGeoMap(WayGeoData(geo, s.trail, s.back, s.route, s.marks, s.x to s.y), live = true,
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)))
    else WayMap(s, Modifier.fillMaxWidth().aspectRatio(1.2f))
}

@Composable
private fun Legend(back: Boolean, route: Boolean) {
    @Composable fun item(c: Color, label: Int) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(c)); Spacer(Modifier.width(3.dp))
        Text(stringResource(label), style = MaterialTheme.typography.labelSmall); Spacer(Modifier.width(8.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        item(WayOutColor, R.string.way_legend_out)
        if (back) item(WayBackColor, R.string.way_legend_back)
        if (route) item(WayRouteColor, R.string.way_legend_route)
    }
}

// ================= history =================

@Composable
private fun HistorySection() {
    val ctx = LocalContext.current
    var ver by remember { mutableIntStateOf(0) }
    var records by remember { mutableStateOf<List<WayRecord>>(emptyList()) }
    LaunchedEffect(ver) { records = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { WayHistory.list(ctx) } }
    var open by remember { mutableStateOf<WayRecord?>(null) }
    if (records.isEmpty()) return
    SectionTitle(stringResource(R.string.way_history))
    AppCard(Modifier.fillMaxWidth()) {
        val df = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
        records.forEach { r ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { open = r }.padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Route, null, tint = Teal, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(r.note.ifBlank { stringResource(R.string.way_no_note) }, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Text(df.format(Date(r.started)) + " · " + stringResource(R.string.way_history_row, r.distance, ((r.ended - r.started) / 60_000).toInt()),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    open?.let { r -> HistoryDialog(r, onDismiss = { open = null }, onDelete = { WayHistory.delete(r.file); open = null; ver++ }) }
}

@Composable
private fun HistoryDialog(r: WayRecord, onDismiss: () -> Unit, onDelete: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    androidx.compose.ui.window.Dialog(onDismiss, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onDismiss) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) }
                    Column(Modifier.weight(1f)) {
                        Text(r.note.ifBlank { stringResource(R.string.way_no_note) }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(r.started)),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(12.dp))
                val end = r.back.lastOrNull() ?: r.trail.lastOrNull()
                val st = WayState(trail = r.trail, back = r.back, marks = r.marks, x = end?.x ?: 0.0, y = end?.y ?: 0.0, floor = end?.floor ?: 0, geo = r.geo)
                Row(Modifier.fillMaxWidth()) {
                    KeyValue(stringResource(R.string.way_walked), "%.0f m".format(r.distance), Modifier.weight(1f))
                    KeyValue(stringResource(R.string.way_steps), r.steps.toString(), Modifier.weight(1f))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { Legend(r.back.isNotEmpty(), false) }
                }
                Spacer(Modifier.height(12.dp))
                if (r.geo != null) WayGeoMap(WayGeoData(r.geo, r.trail, r.back, emptyList(), r.marks, null), live = false,
                    Modifier.fillMaxWidth().aspectRatio(0.85f).clip(RoundedCornerShape(16.dp)))
                else WayMap(st, Modifier.fillMaxWidth().aspectRatio(1f), showMe = false)
                r.photo?.let { Spacer(Modifier.height(12.dp)); Photo(it, 0) }
                Spacer(Modifier.height(16.dp))
                OutlinedButton({ confirm = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.way_history_delete)) }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.way_history_delete_confirm)) },
        confirmButton = { TextButton({ confirm = false; onDelete() }) { Text(stringResource(R.string.way_history_delete)) } },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
}

// ================= landmarks =================

@Composable
private fun MarkButton() {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    FilledTonalButton({ open = true }, Modifier.fillMaxWidth()) {
        Icon(Icons.Rounded.Flag, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.way_mark_here))
    }
    if (open) {
        var label by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.way_mark_here)) },
            text = {
                Column {
                    Text(stringResource(R.string.way_mark_hint), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(label, { label = it }, singleLine = true, placeholder = { Text(stringResource(R.string.way_mark_placeholder)) })
                }
            },
            confirmButton = { TextButton({ open = false; WayService.send(ctx, WayService.ACTION_MARK) { putExtra("label", label.trim()) } }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ open = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

/** While guiding: "I'm at <landmark>" for the nearest landmarks on this floor; tapping re-anchors the position. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AtMarkChips(s: WayState) {
    val ctx = LocalContext.current
    val near = s.marks.filter { it.floor == s.floor }.sortedBy { hypot(it.x - s.x, it.y - s.y) }.filter { hypot(it.x - s.x, it.y - s.y) < 40 }.take(4)
    if (near.isEmpty()) return
    Spacer(Modifier.height(12.dp))
    AppCard(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.way_at_mark_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.way_at_mark_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            near.forEach { m ->
                AssistChip({ WayService.send(ctx, WayService.ACTION_AT_MARK) { putExtra("id", m.id) } },
                    label = { Text(stringResource(R.string.way_at_mark, m.label, hypot(m.x - s.x, m.y - s.y).toInt())) },
                    leadingIcon = { Icon(Icons.Rounded.Flag, null, Modifier.size(18.dp), tint = Color(0xFFFF9500)) })
            }
        }
    }
}

// ================= accuracy: step length, calibration, loop test =================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccuracySection(permitted: Boolean, requestPerms: () -> Unit) {
    val ctx = LocalContext.current
    var height by remember { mutableIntStateOf(WayPrefs.heightCm(ctx)) }
    var kVer by remember { mutableIntStateOf(0) }
    val k = remember(kVer) { WayPrefs.k(ctx) }
    val src = remember(kVer) { WayPrefs.kSource(ctx) }
    var calib by remember { mutableStateOf(false) }
    val result by WayService.testResult.collectAsState()
    var tests by remember(result) { mutableStateOf(WayPrefs.tests(ctx)) }

    SectionTitle(stringResource(R.string.way_accuracy))
    AppCard(Modifier.fillMaxWidth()) {
        Text(if (height > 0) stringResource(R.string.way_height, height) else stringResource(R.string.way_height_unset), style = MaterialTheme.typography.titleSmall)
        Slider(if (height > 0) height.toFloat() else 170f, { height = it.toInt() }, valueRange = 140f..210f,
            onValueChangeFinished = { WayPrefs.setHeight(ctx, height); kVer++ })
        Text(stringResource(R.string.way_step_now, WayCalib.typicalStep(k)) + " · " + stringResource(when (src) {
            "walk" -> R.string.way_k_walk; "gps" -> R.string.way_k_gps; "height" -> R.string.way_k_height; else -> R.string.way_k_default
        }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton({ if (permitted) calib = true else requestPerms() }, Modifier.weight(1f)) { Text(stringResource(R.string.way_calibrate)) }
            FilledTonalButton({ if (permitted) WayService.send(ctx, WayService.ACTION_START) { putExtra("test", true) } else requestPerms() },
                Modifier.weight(1f)) { Text(stringResource(R.string.way_test_start)) }
        }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.way_test_explain), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (tests.isNotEmpty()) {
        SectionTitle(stringResource(R.string.way_test_history))
        AppCard(Modifier.fillMaxWidth()) {
            val df = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
            tests.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.way_test_row, r.errorM, r.walkedM), style = MaterialTheme.typography.bodyMedium)
                        Text(df.format(Date(r.t)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("%.1f%%".format(r.percent), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = percentColor(r.percent))
                }
            }
            TextButton({ WayPrefs.clearTests(ctx); tests = emptyList() }) { Text(stringResource(R.string.way_test_clear)) }
        }
    }
    if (calib) CalibDialog { calib = false; kVer++ }
    result?.let { r ->
        AlertDialog(
            onDismissRequest = { WayService.testResult.value = null },
            title = { Text(stringResource(R.string.way_test_result)) },
            text = {
                Column {
                    Text("%.1f%%".format(r.percent), style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold, color = percentColor(r.percent))
                    Text(stringResource(R.string.way_test_row, r.errorM, r.walkedM))
                    if (r.floorOff != 0) Text(stringResource(R.string.way_test_floor_off, r.floorOff))
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(when { r.percent < 2 -> R.string.way_test_great; r.percent < 5 -> R.string.way_test_ok; else -> R.string.way_test_bad }),
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton({ WayService.testResult.value = null }) { Text(stringResource(android.R.string.ok)) } },
        )
    }
}

private fun percentColor(p: Double) = when { p < 2 -> Color(0xFF34C759); p < 5 -> Color(0xFFE8A00A); else -> Color(0xFFFF3B30) }

/**
 * Step-length calibration: walk a known distance; K = distance / Σ (a_max − a_min)^¼ over the steps, where a is the
 * vertical acceleration (linear acceleration projected on gravity).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CalibDialog(dismiss: () -> Unit) {
    val ctx = LocalContext.current
    var meters by remember { mutableIntStateOf(20) }
    var running by remember { mutableStateOf(false) }
    var stepCount by remember { mutableIntStateOf(0) }
    var resultK by remember { mutableStateOf<Double?>(null) }
    var failed by remember { mutableStateOf(false) }
    val sumRoots = remember { doubleArrayOf(0.0) }
    val sm = remember { ctx.getSystemService(SensorManager::class.java) }
    val listener = remember {
        object : SensorEventListener {
            val g = FloatArray(3); var aMax = -99.0; var aMin = 99.0
            val hist = MotionHistory(1000); var lastStep = 0L; var started = 0L
            override fun onSensorChanged(e: SensorEvent) {
                when (e.sensor.type) {
                    Sensor.TYPE_GRAVITY -> System.arraycopy(e.values, 0, g, 0, 3)
                    Sensor.TYPE_LINEAR_ACCELERATION -> {
                        val gn = sqrt((g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).toDouble()); if (gn < 1) return
                        val a = (e.values[0] * g[0] + e.values[1] * g[1] + e.values[2] * g[2]) / gn
                        if (a > aMax) aMax = a; if (a < aMin) aMin = a
                        hist.addAccel(e.timestamp, a.toDouble())
                        if (started == 0L) started = e.timestamp
                    }
                    Sensor.TYPE_STEP_DETECTOR -> {
                        // The system detector stays silent for the first few steps: recover them, or the step length
                        // would come out too long.
                        if (lastStep == 0L || e.timestamp - lastStep > 1_300_000_000L) {
                            val from = if (lastStep == 0L) started else lastStep
                            val (ts, av) = hist.accelSamples(from, e.timestamp)
                            WayStepFill.fill(ts, av, from, e.timestamp).forEach { p -> sumRoots[0] += Math.pow(p.max - p.min, 0.25); stepCount++ }
                        }
                        lastStep = e.timestamp
                        if (aMax > aMin) sumRoots[0] += Math.pow(aMax - aMin, 0.25)
                        aMax = -99.0; aMin = 99.0; stepCount++
                    }
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
    }
    DisposableEffect(running) {
        if (running) { listener.lastStep = 0L; listener.started = 0L; listener.aMax = -99.0; listener.aMin = 99.0 }
        if (running) listOf(Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_STEP_DETECTOR).forEach { t ->
            sm.getDefaultSensor(t)?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        }
        onDispose { sm.unregisterListener(listener) }
    }
    AlertDialog(
        onDismissRequest = { if (!running) dismiss() },
        title = { Text(stringResource(R.string.way_calibrate)) },
        text = {
            Column {
                when {
                    resultK != null -> Text(stringResource(R.string.way_calib_done, WayCalib.typicalStep(resultK!!), stepCount), style = MaterialTheme.typography.bodyLarge)
                    running -> {
                        Text(stringResource(R.string.way_calib_walking, meters), style = MaterialTheme.typography.bodyMedium)
                        Text(stringResource(R.string.way_calib_steps, stepCount), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    }
                    else -> {
                        Text(stringResource(R.string.way_calib_howto), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(10, 20, 30, 50).forEach { m -> FilterChip(meters == m, { meters = m }, label = { Text("$m m") }) }
                        }
                        if (failed) Text(stringResource(R.string.way_calib_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            when {
                resultK != null -> TextButton(dismiss) { Text(stringResource(android.R.string.ok)) }
                running -> TextButton({
                    running = false
                    val kk = WayCalib.kFromWalk(meters.toDouble(), sumRoots[0])
                    if (kk != null) { WayPrefs.setK(ctx, kk, "walk"); resultK = kk } else failed = true
                }) { Text(stringResource(R.string.way_calib_arrived)) }
                else -> TextButton({ stepCount = 0; sumRoots[0] = 0.0; failed = false; running = true }) { Text(stringResource(R.string.start)) }
            }
        },
        dismissButton = { if (resultK == null) TextButton({ running = false; dismiss() }) { Text(stringResource(android.R.string.cancel)) } },
    )
}
