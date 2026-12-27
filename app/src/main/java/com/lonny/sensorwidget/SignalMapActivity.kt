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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.ZoomIn
import androidx.compose.material.icons.rounded.ZoomOut
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

    fun recenter() {
        scale = 1f
        panX = 0f
        panY = 0f
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.signalmap_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (s.rootActive) {
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.signalmap_root_on),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF2E7D32),
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = s.filter == HeatFilter.STRONGEST_WIFI,
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) {
                        putExtra("filter", HeatFilter.STRONGEST_WIFI.name)
                    }
                },
                label = { Text(stringResource(R.string.signalmap_f_strongest), maxLines = 1) },
            )
            FilterChip(
                selected = s.filter == HeatFilter.CONNECTED_WIFI,
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) {
                        putExtra("filter", HeatFilter.CONNECTED_WIFI.name)
                    }
                },
                label = { Text(stringResource(R.string.signalmap_f_connected), maxLines = 1) },
            )
            FilterChip(
                selected = s.filter == HeatFilter.BAND_24,
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) {
                        putExtra("filter", HeatFilter.BAND_24.name)
                    }
                },
                label = { Text("2.4G", maxLines = 1) },
            )
            FilterChip(
                selected = s.filter == HeatFilter.BAND_5,
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) {
                        putExtra("filter", HeatFilter.BAND_5.name)
                    }
                },
                label = { Text("5G", maxLines = 1) },
            )
            FilterChip(
                selected = s.filter == HeatFilter.BAND_6,
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) {
                        putExtra("filter", HeatFilter.BAND_6.name)
                    }
                },
                label = { Text("6G", maxLines = 1) },
            )
            FilterChip(
                selected = s.filter == HeatFilter.CELLULAR,
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_FILTER) {
                        putExtra("filter", HeatFilter.CELLULAR.name)
                    }
                },
                label = { Text(stringResource(R.string.signalmap_f_cell), maxLines = 1) },
            )
        }

        Spacer(Modifier.height(12.dp))
        val wifi = s.filter != HeatFilter.CELLULAR
        val grid = remember(s.samples, s.filter, s.filterKey) {
            SignalMapService.grid.interpolate(s.filter, s.filterKey)
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 1.dp,
        ) {
            Column(Modifier.padding(12.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(0.5f, 6f)
                                panX += pan.x
                                panY += pan.y
                            }
                        },
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawHeatmap(grid, s.samples, s.x, s.y, scale, panX, panY, wifi)
                    }
                    Column(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                    ) {
                        MapControlButton(Icons.Rounded.ZoomIn, stringResource(R.string.signalmap_recenter)) {
                            scale = (scale * 1.25f).coerceAtMost(6f)
                        }
                        Spacer(Modifier.height(6.dp))
                        MapControlButton(Icons.Rounded.ZoomOut, stringResource(R.string.signalmap_recenter)) {
                            scale = (scale / 1.25f).coerceAtLeast(0.5f)
                        }
                        Spacer(Modifier.height(6.dp))
                        MapControlButton(Icons.Rounded.CenterFocusStrong, stringResource(R.string.signalmap_recenter)) {
                            recenter()
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                LegendBar(wifi)
            }
        }

        Spacer(Modifier.height(12.dp))
        val st = s.stats
        AppCard(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SummaryMetric(
                    stringResource(R.string.signalmap_metric_min),
                    st?.let { "%.0f".format(it.minDbm) } ?: "—",
                    "dBm",
                    Modifier.weight(1f),
                )
                SummaryMetric(
                    stringResource(R.string.signalmap_metric_avg),
                    st?.let { "%.0f".format(it.avgDbm) } ?: "—",
                    "dBm",
                    Modifier.weight(1f),
                )
                SummaryMetric(
                    stringResource(R.string.signalmap_metric_max),
                    st?.let { "%.0f".format(it.maxDbm) } ?: "—",
                    "dBm",
                    Modifier.weight(1f),
                )
                SummaryMetric(
                    stringResource(R.string.signalmap_metric_samples),
                    "${s.samples.size}",
                    "",
                    Modifier.weight(1f),
                )
            }
            if (st != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    stringResource(R.string.signalmap_samples, s.samples.size, s.steps),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.signalmap_weakest, st.weakX, st.weakY),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.signalmap_tiers, st.excellent, st.good, st.fair, st.weak),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.signalmap_no_data),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!s.running) {
                FilledTonalButton(
                    onClick = { start() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.signalmap_start), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                FilledTonalButton(
                    onClick = { SignalMapService.send(ctx, SignalMapService.ACTION_STOP) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.signalmap_stop), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            FilledTonalButton(
                onClick = {
                    exportMsg = exportSession(ctx, s)
                },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.Share, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.signalmap_export), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            FilledTonalButton(
                onClick = {
                    SignalMapService.send(ctx, SignalMapService.ACTION_CLEAR)
                    recenter()
                },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.signalmap_clear), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (exportMsg != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                exportMsg!!,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun MapControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        tonalElevation = 2.dp,
        shadowElevation = 1.dp,
        modifier = Modifier.size(40.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun SummaryMetric(label: String, value: String, unit: String, modifier: Modifier = Modifier) {
    Column(
        modifier.padding(horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            if (unit.isNotEmpty()) {
                Spacer(Modifier.width(2.dp))
                Text(
                    unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun LegendBar(wifi: Boolean) {
    val labels = if (wifi) listOf("-30", "-65", "-80", "-95") else listOf("-70", "-90", "-105", "-120")
    val colors = labels.map { Color(SignalHeatmapGrid.colorArgb(it.toDouble(), wifi)) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "dBm",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.widthIn(min = 28.dp),
            )
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .weight(1f)
                    .height(12.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                colors.first(),
                                colors.getOrElse(1) { colors.first() },
                                colors.getOrElse(2) { colors.last() },
                                colors.last(),
                            ),
                        ),
                    ),
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            labels.forEach {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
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
