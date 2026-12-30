package com.lonny.sensorwidget

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Hiking
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

fun SportType.icon(): ImageVector = when (this) {
    SportType.RUN -> Icons.AutoMirrored.Rounded.DirectionsRun
    SportType.WALK -> Icons.AutoMirrored.Rounded.DirectionsWalk
    SportType.CYCLE -> Icons.AutoMirrored.Rounded.DirectionsBike
    SportType.HIKE -> Icons.Rounded.Hiking
}

class TrackerActivity : LocalizedActivity() {
    private val permTick = mutableIntStateOf(0)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            AppTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.tool_tracker)) },
                        navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                    )
                }) { padding ->
                    val live by TrackLive.state.collectAsState()
                    val finished by TrackLive.finished.collectAsState()
                    LaunchedEffect(finished) {
                        finished?.let { id ->
                            TrackLive.finished.value = null
                            startActivity(Intent(this@TrackerActivity, TrackDetailActivity::class.java).putExtra("id", id))
                        }
                    }
                    val s = live
                    // Live: no page scroll, the map takes every pixel the figures and buttons leave.
                    if (s != null) Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) { LiveView(s) }
                    else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
                        IdleView(permTick.intValue) { requestPerms() }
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IdleView(permTick: Int, requestPerms: () -> Unit) {
    val ctx = LocalContext.current
    var type by remember { mutableStateOf(TrackPrefs.lastType(ctx)) }
    val hasPerm = remember(permTick) { Locator.hasPermission(ctx) }
    val gpsOn = remember(permTick) { Locator(ctx, 1000) {}.gpsEnabled }
    var history by remember(permTick) { mutableStateOf(Db.get(ctx).sessions()) }

    Spacer(Modifier.height(8.dp))
    AppCard(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.sport_type), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SportType.entries.forEach { t ->
                FilterChip(selected = type == t, onClick = { type = t; TrackPrefs.setLastType(ctx, t) },
                    leadingIcon = { Icon(t.icon(), null, Modifier.size(18.dp)) }, label = { Text(stringResource(t.labelRes)) })
            }
        }
        Spacer(Modifier.height(20.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Button(
                onClick = { if (!hasPerm) requestPerms() else TrackService.start(ctx, type) },
                enabled = gpsOn || !hasPerm,
                shape = CircleShape,
                modifier = Modifier.size(132.dp),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(40.dp))
                    Text(stringResource(R.string.start), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        if (!hasPerm) Hint(stringResource(R.string.need_location))
        else if (!gpsOn) Hint(stringResource(R.string.gps_off))
    }

    SectionTitle(stringResource(R.string.track_settings))
    AppCard(Modifier.fillMaxWidth()) {
        var weight by remember { mutableIntStateOf(TrackPrefs.weightKg(ctx)) }
        Text(stringResource(R.string.weight_kg, weight), style = MaterialTheme.typography.titleSmall)
        Slider(weight.toFloat(), { weight = it.toInt(); TrackPrefs.setWeightKg(ctx, weight) }, valueRange = 30f..150f)
        var voice by remember { mutableStateOf(TrackPrefs.voiceKm(ctx)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.voice_km_setting), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.voice_km_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(voice, { voice = it; TrackPrefs.setVoiceKm(ctx, it) })
        }
    }

    SectionTitle(stringResource(R.string.history))
    if (history.isEmpty()) {
        Text(stringResource(R.string.no_history), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
    }
    val df = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    history.forEach { s ->
        AppCard(Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(24.dp)).clickable {
            ctx.startActivity(Intent(ctx, TrackDetailActivity::class.java).putExtra("id", s.id))
        }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge(s.type.icon(), MaterialTheme.colorScheme.primary, 40)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("${SportFormat.km(s.distanceM)} km", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(df.format(Date(s.start)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(SportFormat.duration(s.movingMs), style = MaterialTheme.typography.titleSmall)
                    Text(SportFormat.speedOrPace(s.type, s.avgSpeedMs) + if (s.type.showPace) " /km" else " km/h",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Spacer(Modifier.height(12.dp))
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun ColumnScope.LiveView(s: TrackLiveState) {
    val ctx = LocalContext.current
    var confirmStop by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    val avg = if (s.movingMs > 0) s.distanceM / (s.movingMs / 1000.0) else 0.0
    val pausedAny = s.paused || s.autoPaused
    val status = when {
        !s.hasFix -> stringResource(R.string.waiting_gps)
        s.paused -> stringResource(R.string.paused)
        s.autoPaused -> stringResource(R.string.auto_paused)
        else -> stringResource(R.string.recording)
    }
    val statusColor = if (pausedAny || !s.hasFix) Color(0xFFFF9500) else Color(0xFF34C759)

    Spacer(Modifier.height(4.dp))
    AppCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.surfaceContainer) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(s.type.icon(), null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(s.type.labelRes), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (s.hasFix) {
                Text("GPS ±%.0f m".format(s.accuracy), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
            }
            Text(status, style = MaterialTheme.typography.labelLarge, color = statusColor)
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Bottom) {
            BigStat(SportFormat.duration(s.movingMs), stringResource(R.string.moving_time))
            BigStat(SportFormat.km(s.distanceM), stringResource(R.string.unit_km))
            BigStat(SportFormat.speedOrPace(s.type, s.speedMs.toDouble()),
                stringResource(if (s.type.showPace) R.string.cur_pace else R.string.cur_speed))
        }
    }
    Spacer(Modifier.height(10.dp))
    TrackMap(s.points, follow = true,
        modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(24.dp)),
        onFullscreen = { fullscreen = true })
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth()) {
        SmallStat(stringResource(if (s.type.showPace) R.string.avg_pace else R.string.avg_speed), SportFormat.speedOrPace(s.type, avg))
        SmallStat(stringResource(R.string.max_speed), SportFormat.kmh(s.maxSpeedMs.toDouble()))
        SmallStat(stringResource(R.string.cadence), if (s.cadence > 0) "%.0f".format(s.cadence) else "--")
        SmallStat(stringResource(R.string.ascent), "%.0f m".format(s.ascentM))
        SmallStat(stringResource(R.string.calories), "%.0f".format(s.kcal))
    }
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(
            onClick = { if (s.paused) TrackService.resume(ctx) else TrackService.pause(ctx) },
            modifier = Modifier.weight(1f).height(56.dp),
        ) {
            Icon(if (s.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (s.paused) R.string.resume else R.string.pause))
        }
        Button(
            onClick = { confirmStop = true }, modifier = Modifier.weight(1f).height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
        ) {
            Icon(Icons.Rounded.Stop, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.finish))
        }
    }
    Spacer(Modifier.height(12.dp))
    if (fullscreen) FullscreenTrackMap(s.points, follow = true, onDismiss = { fullscreen = false }) {
        // Key figures stay readable over the map.
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(statusColor))
                Spacer(Modifier.width(8.dp))
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceEvenly) {
                    OverlayStat(SportFormat.duration(s.movingMs), stringResource(R.string.moving_time))
                    OverlayStat(SportFormat.km(s.distanceM), stringResource(R.string.unit_km))
                    OverlayStat(SportFormat.speedOrPace(s.type, s.speedMs.toDouble()),
                        stringResource(if (s.type.showPace) R.string.cur_pace else R.string.cur_speed))
                }
            }
        }
    }
    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(stringResource(R.string.finish_confirm)) },
            confirmButton = { TextButton(onClick = { confirmStop = false; TrackService.stop(ctx) }) { Text(stringResource(R.string.finish)) } },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun RowScope.SmallStat(label: String, value: String) {
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun OverlayStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun BigStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun MiniStat(label: String, value: String, modifier: Modifier = Modifier) {
    AppCard(modifier) { KeyValue(label, value) }
}
