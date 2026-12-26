package com.lonny.sensorwidget

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Paint
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class SignalMapActivity : LocalizedActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.tool_signalmap)) },
                        navigationIcon = {
                            IconButton(onClick = { finish() }) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, null)
                            }
                        },
                    )
                }) { padding ->
                    SignalMapScreen(Modifier.padding(padding))
                }
            }
        }
    }
}

@Composable
private fun SignalMapScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val s by SignalMapService.state.collectAsState()
    var scale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var exportMsg by remember { mutableStateOf<String?>(null) }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { ok ->
        if (ok.values.all { it }) SignalMapService.send(ctx, SignalMapService.ACTION_START)
    }

    fun start() {
        val need = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (android.os.Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) ask.launch(need.toTypedArray())
        else SignalMapService.send(ctx, SignalMapService.ACTION_START)
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.signalmap_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!s.running) {
                FilledTonalButton(onClick = { start() }) {
                    Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.signalmap_start))
                }
            } else {
                FilledTonalButton(onClick = { SignalMapService.send(ctx, SignalMapService.ACTION_STOP) }) {
                    Icon(Icons.Rounded.Stop, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.signalmap_stop))
                }
            }
            FilledTonalButton(onClick = {
                SignalMapService.send(ctx, SignalMapService.ACTION_CLEAR)
                scale = 1f; panX = 0f; panY = 0f
            }) {
                Icon(Icons.Rounded.Delete, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.signalmap_clear))
            }
            FilledTonalButton(onClick = {
                exportMsg = exportSession(ctx, s)
            }) {
                Icon(Icons.Rounded.Share, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.signalmap_export))
            }
        }
        if (exportMsg != null) {
            Spacer(Modifier.height(6.dp))
            Text(exportMsg!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        if (s.rootActive) {
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.signalmap_root_on), style = MaterialTheme.typography.labelSmall, color = Color(0xFF34C759))
        }

        Spacer(Modifier.height(10.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(s.filter == HeatFilter.STRONGEST_WIFI, {
                SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) { putExtra("filter", HeatFilter.STRONGEST_WIFI.name) }
            }, { Text(stringResource(R.string.signalmap_f_strongest)) })
            FilterChip(s.filter == HeatFilter.CONNECTED_WIFI, {
                SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) { putExtra("filter", HeatFilter.CONNECTED_WIFI.name) }
            }, { Text(stringResource(R.string.signalmap_f_connected)) })
            FilterChip(s.filter == HeatFilter.BAND_24, {
                SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) { putExtra("filter", HeatFilter.BAND_24.name) }
            }, { Text("2.4G") })
            FilterChip(s.filter == HeatFilter.BAND_5, {
                SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) { putExtra("filter", HeatFilter.BAND_5.name) }
            }, { Text("5G") })
            FilterChip(s.filter == HeatFilter.BAND_6, {
                SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) { putExtra("filter", HeatFilter.BAND_6.name) }
            }, { Text("6G") })
            FilterChip(s.filter == HeatFilter.CELLULAR, {
                SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) { putExtra("filter", HeatFilter.CELLULAR.name) }
            }, { Text(stringResource(R.string.signalmap_f_cell)) })
        }

        Spacer(Modifier.height(10.dp))
        AppCard(Modifier.fillMaxWidth()) {
            val wifi = s.filter != HeatFilter.CELLULAR
            val grid = remember(s.samples, s.filter, s.filterKey) {
                SignalMapService.grid.interpolate(s.filter, s.filterKey)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.5f, 6f)
                            panX += pan.x; panY += pan.y
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawHeatmap(grid, s.samples, s.x, s.y, scale, panX, panY, wifi)
                }
            }
            Spacer(Modifier.height(8.dp))
            LegendBar(wifi)
        }

        Spacer(Modifier.height(12.dp))
        val st = s.stats
        AppCard(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.signalmap_stats), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.signalmap_samples, s.samples.size, s.steps), style = MaterialTheme.typography.bodySmall)
            if (st != null) {
                Text(stringResource(R.string.signalmap_range, st.minDbm, st.maxDbm, st.avgDbm), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.signalmap_weakest, st.weakX, st.weakY), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.signalmap_tiers, st.excellent, st.good, st.fair, st.weak), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.signalmap_no_data), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun LegendBar(wifi: Boolean) {
    val labels = if (wifi) listOf("-30", "-65", "-80", "-95") else listOf("-70", "-90", "-105", "-120")
    val colors = labels.map { SignalHeatmapGrid.colorArgb(it.toDouble(), wifi) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("dBm", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(32.dp))
        Box(Modifier.weight(1f).height(14.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width / (colors.size - 1)
                for (i in 0 until colors.lastIndex) {
                    drawRect(Color(colors[i]), Offset(i * w, 0f), Size(w + 1f, size.height))
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        labels.forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHeatmap(
    grid: HeatGrid,
    samples: List<HeatSample>,
    curX: Double,
    curY: Double,
    scale: Float,
    panX: Float,
    panY: Float,
    wifi: Boolean,
) {
    if (grid.cols == 0 || grid.rows == 0) {
        val paint = Paint().apply {
            color = android.graphics.Color.GRAY
            textAlign = Paint.Align.CENTER
            textSize = 36f
            isAntiAlias = true
        }
        drawContext.canvas.nativeCanvas.drawText("—", size.width / 2, size.height / 2, paint)
        return
    }
    var minX = grid.originX; var maxX = grid.originX + grid.cols * grid.cellSize
    var maxY = grid.originY; var minY = grid.originY - grid.rows * grid.cellSize
    for (s in samples) {
        minX = min(minX, s.x); maxX = max(maxX, s.x)
        minY = min(minY, s.y); maxY = max(maxY, s.y)
    }
    val worldW = (maxX - minX).coerceAtLeast(4.0)
    val worldH = (maxY - minY).coerceAtLeast(4.0)
    val base = min(size.width / worldW, size.height / worldH).toFloat() * 0.85f * scale
    val cx = size.width / 2 + panX
    val cy = size.height / 2 + panY
    fun sx(x: Double) = cx + ((x - (minX + maxX) / 2) * base).toFloat()
    fun sy(y: Double) = cy - ((y - (minY + maxY) / 2) * base).toFloat()

    val cellPx = (grid.cellSize * base).toFloat().coerceAtLeast(2f)
    for (r in 0 until grid.rows) for (c in 0 until grid.cols) {
        val v = grid.at(r, c)
        if (v.isNaN()) continue
        val color = Color(SignalHeatmapGrid.colorArgb(v, wifi)).copy(alpha = 0.7f)
        val x = sx(grid.worldX(c)) - cellPx / 2
        val y = sy(grid.worldY(r)) - cellPx / 2
        drawRect(color, Offset(x, y), Size(cellPx + 1f, cellPx + 1f))
    }

    if (samples.size >= 2) {
        val path = Path()
        path.moveTo(sx(samples[0].x), sy(samples[0].y))
        for (i in 1 until samples.size) path.lineTo(sx(samples[i].x), sy(samples[i].y))
        drawPath(path, Color(0xFF1A73E8), style = Stroke(width = 3f))
    }
    for (s in samples) {
        drawCircle(Color.White.copy(alpha = 0.9f), 3.5f, Offset(sx(s.x), sy(s.y)))
        drawCircle(Color(0xFF1A73E8), 2.2f, Offset(sx(s.x), sy(s.y)))
    }
    if (samples.isNotEmpty()) {
        drawCircle(Color(0xFF34C759), 8f, Offset(sx(samples.first().x), sy(samples.first().y)))
    }
    drawCircle(Color(0xFFFF3B30), 9f, Offset(sx(curX), sy(curY)))
    drawCircle(Color.White, 4f, Offset(sx(curX), sy(curY)))
}

private fun exportSession(ctx: android.content.Context, s: SignalMapState): String {
    val dir = File(ctx.getExternalFilesDir(null), "signalmap").apply { mkdirs() }
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val csv = File(dir, "signal-$stamp.csv")
    csv.printWriter().use { w ->
        w.println("t,x,y,cell_dbm,cell_type,connected_bssid,connected_ssid,wifi_count,wifi")
        for (p in s.samples) {
            val wifi = p.wifi.joinToString(";") { "${it.bssid}|${it.ssid.replace(',', ' ')}|${it.rssi}|${it.freqMHz}" }
            w.println("${p.t},${"%.3f".format(p.x)},${"%.3f".format(p.y)},${p.cellDbm ?: ""},${p.cellType ?: ""},${p.connectedBssid ?: ""},${p.connectedSsid ?: ""},${p.wifi.size},$wifi")
        }
    }
    // Lightweight PNG: encode grid as a simple PPM-like then skip — write a summary JSON instead for portability.
    val json = File(dir, "signal-$stamp.json")
    json.writeText(buildString {
        append("{\"samples\":").append(s.samples.size)
        append(",\"filter\":\"").append(s.filter.name).append("\"")
        s.stats?.let {
            append(",\"min\":").append(it.minDbm).append(",\"max\":").append(it.maxDbm).append(",\"avg\":").append(it.avgDbm)
        }
        append(",\"csv\":\"").append(csv.name).append("\"}")
    })
    return ctx.getString(R.string.signalmap_exported, csv.name)
}
