package com.lonny.sensorwidget

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun ToolsScreen(padding: PaddingValues) {
    val ctx = LocalContext.current
    val track by TrackLive.state.collectAsState()
    val drive by DriveService.state.collectAsState()
    val way by WayService.state.collectAsState()
    val charge by ChargeService.state.collectAsState()
    val signal by SignalMapService.state.collectAsState()
    val gesture by GestureTriggerService.state.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        ToolCard(Icons.AutoMirrored.Rounded.DirectionsRun, Color(0xFF34C759), stringResource(R.string.tool_tracker), stringResource(R.string.tool_tracker_desc),
            track?.let { "${stringResource(R.string.recording)} · ${SportFormat.km(it.distanceM)} km · ${SportFormat.duration(it.movingMs)}" }) {
            ctx.startActivity(Intent(ctx, TrackerActivity::class.java))
        }
        Spacer(Modifier.height(12.dp))
        ToolCard(Icons.Rounded.Speed, Color(0xFFFF3B30), stringResource(R.string.tool_drive), stringResource(R.string.tool_drive_desc),
            if (drive.running) stringResource(R.string.drive_running) else null) {
            ctx.startActivity(Intent(ctx, DriveActivity::class.java))
        }
        Spacer(Modifier.height(12.dp))
        ToolCard(Icons.Rounded.Timer, Color(0xFF5E97F6), stringResource(R.string.tool_accel), stringResource(R.string.tool_accel_desc), null) {
            ctx.startActivity(Intent(ctx, AccelActivity::class.java))
        }
        Spacer(Modifier.height(12.dp))
        ToolCard(Icons.Rounded.Explore, Color(0xFF00A3A3), stringResource(R.string.tool_way), stringResource(R.string.tool_way_desc),
            when (way.mode) {
                WayMode.RECORDING -> "${stringResource(R.string.way_recording)} · ${"%.0f".format(way.distance)} m"
                WayMode.RETURNING -> stringResource(R.string.way_returning)
                WayMode.IDLE -> null
            }) {
            ctx.startActivity(Intent(ctx, WayActivity::class.java))
        }
        Spacer(Modifier.height(12.dp))
        ToolCard(Icons.Rounded.Bolt, Color(0xFFFF9500), stringResource(R.string.tool_charge), stringResource(R.string.tool_charge_desc),
            when {
                charge.running && charge.mode == ChargeMode.SUSPEND -> stringResource(R.string.charge_suspended)
                charge.running -> stringResource(R.string.charge_allowing)
                else -> null
            }) {
            ctx.startActivity(Intent(ctx, ChargeActivity::class.java))
        }
        Spacer(Modifier.height(12.dp))
        ToolCard(Icons.Rounded.WifiTethering, Color(0xFF5856D6), stringResource(R.string.tool_signalmap), stringResource(R.string.tool_signalmap_desc),
            if (signal.running) stringResource(R.string.signalmap_notif, signal.samples.size, signal.steps) else null) {
            ctx.startActivity(Intent(ctx, SignalMapActivity::class.java))
        }
        Spacer(Modifier.height(12.dp))
        ToolCard(Icons.Rounded.Bolt, Color(0xFFAF52DE), stringResource(R.string.tool_gesture), stringResource(R.string.tool_gesture_desc),
            when {
                gesture.recording -> stringResource(R.string.gesture_status_recording)
                gesture.running -> stringResource(R.string.gesture_status_standby)
                else -> null
            }) {
            ctx.startActivity(Intent(ctx, GestureActivity::class.java))
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ToolCard(icon: ImageVector, color: Color, title: String, desc: String, active: String?, onClick: () -> Unit) {
    AppCard(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).clickable(onClick = onClick)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(icon, color, 52)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (active != null) Text(active, style = MaterialTheme.typography.labelMedium, color = Color(0xFF34C759),
                    modifier = Modifier.padding(top = 4.dp))
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
