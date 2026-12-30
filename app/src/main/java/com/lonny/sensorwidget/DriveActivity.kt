package com.lonny.sensorwidget

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.GpsFixed
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class DriveActivity : LocalizedActivity() {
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
                        title = { Text(stringResource(R.string.tool_drive)) },
                        navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                    )
                }) { padding ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
                        DriveScreen(permTick.intValue, ::requestLocation, ::requestBackground)
                    }
                }
            }
        }
    }

    private fun requestLocation() {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(p.toTypedArray(), 1)
    }

    /** "Allow all the time" is needed so the monitor can start by itself when Android Auto connects. */
    private fun requestBackground() {
        if (Build.VERSION.SDK_INT >= 29) requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        permTick.intValue++
    }

    override fun onResume() { super.onResume(); permTick.intValue++ }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun DriveScreen(permTick: Int, requestLocation: () -> Unit, requestBackground: () -> Unit) {
    val ctx = LocalContext.current
    val st by DriveService.state.collectAsState()
    val car by CarState.connected.collectAsState()
    val hasPerm = remember(permTick) { Locator.hasPermission(ctx) }
    val hasBg = remember(permTick) { Locator.hasBackground(ctx) }

    Spacer(Modifier.height(8.dp))
    val bg by animateColorAsState(when { st.over -> Color(0xFFB3261E); st.alerting -> Color(0xFFE8710A); else -> MaterialTheme.colorScheme.surfaceContainer }, label = "bg")
    val hot = st.over || st.alerting
    AppCard(Modifier.fillMaxWidth(), container = bg) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LimitSign(st.limit)
            Spacer(Modifier.width(20.dp))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                Text(if (st.running && st.hasFix) "%.0f".format(st.speedKmh) else "--",
                    fontSize = 88.sp, fontWeight = FontWeight.Bold, lineHeight = 88.sp,
                    color = if (hot) Color.White else MaterialTheme.colorScheme.onSurface)
                Text("km/h", style = MaterialTheme.typography.titleMedium,
                    color = if (hot) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        val road = st.limit.road ?: if (st.running) stringResource(R.string.road_unknown) else ""
        Text(road, style = MaterialTheme.typography.titleMedium, color = if (hot) Color.White else MaterialTheme.colorScheme.onSurface)
        val srcText = when (st.limit.source) {
            LimitSource.OSM -> stringResource(R.string.src_osm)
            LimitSource.ESTIMATED -> stringResource(R.string.src_estimated)
            LimitSource.MANUAL -> stringResource(R.string.src_manual)
            LimitSource.NONE -> stringResource(if (st.dataError) R.string.src_error else R.string.src_none)
        }
        if (st.running) Text(srcText, style = MaterialTheme.typography.bodySmall,
            color = if (hot) Color.White.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant)
    }

    Spacer(Modifier.height(10.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AssistChip(onClick = {}, label = { Text(if (st.hasFix) "GPS ±%.0f m".format(st.accuracy) else stringResource(R.string.waiting_gps)) },
            leadingIcon = { Icon(Icons.Rounded.GpsFixed, null, Modifier.size(18.dp)) })
        AssistChip(onClick = {}, label = { Text(stringResource(if (car) R.string.aa_connected else R.string.aa_disconnected)) },
            leadingIcon = { Icon(Icons.Rounded.DirectionsCar, null, Modifier.size(18.dp),
                tint = if (car) Color(0xFF34C759) else MaterialTheme.colorScheme.outline) })
        AssistChip(onClick = {}, label = { Text("OpenStreetMap") }, leadingIcon = { Icon(Icons.Rounded.Map, null, Modifier.size(18.dp)) })
    }

    Spacer(Modifier.height(12.dp))
    if (!hasPerm) {
        Button(onClick = requestLocation, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(R.string.need_location)) }
    } else if (!st.running) {
        Button(onClick = { DriveService.start(ctx, manual = true) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.drive_start))
        }
    } else {
        Button(onClick = { DriveService.stop(ctx) }, modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
            Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.drive_stop))
        }
    }

    // ---------- settings ----------
    SectionTitle(stringResource(R.string.drive_alerts))
    AppCard(Modifier.fillMaxWidth()) {
        var tol by remember { mutableIntStateOf(DrivePrefs.tolerance(ctx)) }
        Text(stringResource(R.string.tolerance, (if (tol > 0) "+" else "") + tol), style = MaterialTheme.typography.titleSmall)
        Slider(tol.toFloat(), { tol = Math.round(it); DrivePrefs.setTolerance(ctx, tol) }, valueRange = -10f..10f, steps = 19)
        Text(stringResource(R.string.tolerance_example, 70 + tol + (if (tol >= 0) 1 else 0)), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)

        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.voice_mode), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        var vm by remember { mutableIntStateOf(DrivePrefs.voiceMode(ctx)) }
        val modes = listOf(R.string.voice_always, R.string.voice_aa, R.string.voice_off)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            modes.forEachIndexed { i, r ->
                SegmentedButton(vm == i, { vm = i; DrivePrefs.setVoiceMode(ctx, i) }, SegmentedButtonDefaults.itemShape(i, modes.size)) {
                    Text(stringResource(r), maxLines = 1)
                }
            }
        }
        Text(stringResource(R.string.voice_mode_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        // Plays exactly what a real alert would right now (voice or beeps, depending on mode and car connection).
        TextButton(onClick = { AlertSound.play(ctx, 60, 72, true) }) {
            Text(stringResource(R.string.test_voice))
        }
        if (remember(permTick) { AlertSound.mediaMuted(ctx) }) Text(stringResource(R.string.media_muted),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 6.dp))
        HorizontalDivider()
        var ann by remember { mutableStateOf(DrivePrefs.announceLimit(ctx)) }
        SwitchRow(stringResource(R.string.announce_limit), null, ann) { ann = it; DrivePrefs.setAnnounceLimit(ctx, it) }
        var est by remember { mutableStateOf(DrivePrefs.alertEstimated(ctx)) }
        SwitchRow(stringResource(R.string.alert_estimated), stringResource(R.string.alert_estimated_hint), est) {
            est = it; DrivePrefs.setAlertEstimated(ctx, it)
        }
    }

    SectionTitle(stringResource(R.string.android_auto))
    AppCard(Modifier.fillMaxWidth()) {
        var auto by remember { mutableStateOf(DrivePrefs.autoStart(ctx)) }
        SwitchRow(stringResource(R.string.auto_start_aa), stringResource(R.string.auto_start_aa_hint), auto) {
            auto = it; DrivePrefs.setAutoStart(ctx, it)
            if (it && !hasBg) requestBackground()
        }
        if (auto && !hasBg) {
            Text(stringResource(R.string.need_bg_location), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = requestBackground) { Text(stringResource(R.string.grant)) }
        }
    }

    SectionTitle(stringResource(R.string.manual_limit))
    AppCard(Modifier.fillMaxWidth()) {
        var manual by remember { mutableIntStateOf(DrivePrefs.manualLimit(ctx)) }
        Text(stringResource(R.string.manual_limit_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (listOf(0) + listOf(40, 50, 60, 70, 80, 90, 100, 110, 130)).forEach { v ->
                FilterChip(manual == v, { manual = v; DrivePrefs.setManualLimit(ctx, v) },
                    label = { Text(if (v == 0) stringResource(R.string.manual_off) else v.toString()) })
            }
        }
    }

    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.drive_disclaimer), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
    Spacer(Modifier.height(32.dp))
}

@Composable
private fun LimitSign(limit: Limit) {
    Box(
        Modifier.size(118.dp).background(Color.White, CircleShape).border(13.dp, Color(0xFFD32F2F), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            (limit.kmh?.toString() ?: "--") + if (limit.source == LimitSource.ESTIMATED) "?" else "",
            color = Color.Black, fontWeight = FontWeight.Bold,
            fontSize = if ((limit.kmh ?: 0) >= 100) 36.sp else 44.sp,
        )
    }
}

@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, onChange)
    }
}
