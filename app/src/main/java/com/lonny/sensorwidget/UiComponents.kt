package com.lonny.sensorwidget

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs

// ---------- live data ----------

@Composable
fun rememberBattery(periodMs: Long = 1000): BatterySnap {
    val ctx = LocalContext.current.applicationContext
    var snap by remember { mutableStateOf(BatteryReader.read(ctx)) }
    LaunchedEffect(Unit) {
        while (true) {
            val b = BatteryReader.read(ctx)
            Store.battery = b
            Store.addHistory(b.time, b.tempC)
            snap = b
            delay(periodMs)
        }
    }
    return snap
}

@Stable
class EnvState {
    var lux by mutableFloatStateOf(Float.NaN)
    var steps by mutableFloatStateOf(Float.NaN)
    var azimuth by mutableFloatStateOf(Float.NaN)
}

fun stepsPermitted(ctx: android.content.Context) = Build.VERSION.SDK_INT < 29 ||
    ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

/** Light, steps and compass while the composable is on screen. [key] re-registers (e.g. after a permission grant). */
@Composable
fun rememberEnvironment(key: Any): EnvState {
    val ctx = LocalContext.current
    val env = remember { EnvState() }
    DisposableEffect(key) {
        val sm = ctx.getSystemService(SensorManager::class.java)
        val g = FloatArray(3); val m = FloatArray(3)
        var hasG = false; var hasM = false
        if (stepsPermitted(ctx)) DaySteps.shown(ctx).takeUnless { it.isNaN() }?.let { env.steps = it }
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                when (e.sensor.type) {
                    Sensor.TYPE_LIGHT -> env.lux = e.values[0]
                    Sensor.TYPE_STEP_COUNTER -> env.steps = DaySteps.observe(ctx, e.values[0])
                    Sensor.TYPE_ACCELEROMETER -> { Compass.lowPass(e.values, g, 0.1f); hasG = true }
                    Sensor.TYPE_MAGNETIC_FIELD -> { Compass.lowPass(e.values, m, 0.1f); hasM = true }
                }
                if (hasG && hasM && (e.sensor.type == Sensor.TYPE_ACCELEROMETER || e.sensor.type == Sensor.TYPE_MAGNETIC_FIELD)) {
                    Compass.azimuth(g, m)?.let { a ->
                        val old = env.azimuth
                        if (old.isNaN() || abs(((a - old + 540) % 360) - 180) > 1f) env.azimuth = a
                    }
                }
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        val types = mutableListOf(Sensor.TYPE_LIGHT, Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_MAGNETIC_FIELD)
        if (stepsPermitted(ctx)) types += Sensor.TYPE_STEP_COUNTER
        types.mapNotNull { sm.getDefaultSensor(it) }.forEach { sm.registerListener(l, it, SensorManager.SENSOR_DELAY_UI) }
        onDispose { sm.unregisterListener(l) }
    }
    LaunchedEffect(key) {
        if (!stepsPermitted(ctx)) return@LaunchedEffect
        while (true) {
            delay(30_000)
            DaySteps.shown(ctx).takeUnless { it.isNaN() }?.let { env.steps = it }
        }
    }
    return env
}

// ---------- building blocks ----------

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 4.dp, top = 20.dp, bottom = 8.dp),
    )
}

@Composable
fun AppCard(modifier: Modifier = Modifier, container: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = container ?: MaterialTheme.colorScheme.surfaceContainerLow),
    ) { Column(Modifier.padding(18.dp), content = content) }
}

@Composable
fun IconBadge(icon: ImageVector, tint: Color, size: Int = 36) {
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(tint.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = tint, modifier = Modifier.size((size * 0.55f).dp)) }
}

@Composable
fun StatTile(
    icon: ImageVector, label: String, value: String, modifier: Modifier = Modifier,
    accent: Color = MaterialTheme.colorScheme.primary, valueColor: Color = MaterialTheme.colorScheme.onSurface,
    footer: String? = null, progress: Float? = null,
) {
    AppCard(modifier) {
        IconBadge(icon, accent)
        Spacer(Modifier.height(12.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = valueColor, maxLines = 1)
        if (progress != null) {
            Spacer(Modifier.height(8.dp))
            Bar(progress, accent)
        }
        if (footer != null) {
            Spacer(Modifier.height(4.dp))
            Text(footer, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun Bar(fraction: Float, color: Color, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(color.copy(alpha = 0.18f))) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).height(6.dp).clip(CircleShape).background(color))
    }
}

/** 240° arc gauge for battery temperature (20–50 °C). */
@Composable
fun TempGauge(tempC: Float, text: String, caption: String, modifier: Modifier = Modifier) {
    val color = Color(Fmt.tempColor(tempC))
    val track = MaterialTheme.colorScheme.surfaceVariant
    val frac = ((tempC - 20f) / 30f).coerceIn(0f, 1f)
    Box(modifier.size(150.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(150.dp)) {
            val stroke = 14.dp.toPx()
            val inset = stroke / 2
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(track, 150f, 240f, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            drawArc(
                // Sweep gradients start at 3 o'clock; the arc runs from 150° to 390°, so map stops to those angles.
                Brush.sweepGradient(
                    0f to Color(0xFFFF9500), 30f / 360 to Color(0xFFFF3B30), 150f / 360 to Color(0xFF34C759),
                    270f / 360 to Color(0xFFFFC107), 1f to Color(0xFFFF9500),
                ),
                150f, 240f * frac, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = color)
            Text(caption, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Area chart of temperature history. */
@Composable
fun TempChart(points: List<Pair<Long, Float>>, label: (Float) -> String, emptyText: String, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val grid = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val line = if (points.isEmpty()) MaterialTheme.colorScheme.primary else Color(Fmt.tempColor(points.last().second))
    Canvas(modifier.fillMaxWidth().height(160.dp)) {
        if (points.size < 2) {
            drawText(measurer, emptyText, Offset(0f, size.height / 2 - 8.dp.toPx()), labelStyle)
            return@Canvas
        }
        val left = 44.dp.toPx(); val top = 6.dp.toPx(); val bottom = size.height - 6.dp.toPx(); val right = size.width
        val temps = points.map { it.second }
        var lo = temps.min(); var hi = temps.max()
        if (hi - lo < 1f) { val mid = (hi + lo) / 2; lo = mid - 0.5f; hi = mid + 0.5f }
        val t0 = points.first().first; val t1 = points.last().first
        fun x(t: Long) = left + (right - left) * (t - t0) / (t1 - t0).coerceAtLeast(1).toFloat()
        fun y(v: Float) = bottom - (bottom - top) * (v - lo) / (hi - lo)
        for (k in 0..2) {
            val v = lo + (hi - lo) * k / 2f
            drawLine(grid, Offset(left, y(v)), Offset(right, y(v)), strokeWidth = 1.dp.toPx())
            drawText(measurer, label(v), Offset(0f, y(v) - 7.dp.toPx()), labelStyle)
        }
        val path = Path()
        points.forEachIndexed { i, (t, v) -> if (i == 0) path.moveTo(x(t), y(v)) else path.lineTo(x(t), y(v)) }
        val area = Path().apply {
            addPath(path); lineTo(x(t1), bottom); lineTo(x(t0), bottom); close()
        }
        drawPath(area, Brush.verticalGradient(listOf(line.copy(alpha = 0.35f), line.copy(alpha = 0f)), top, bottom))
        drawPath(path, line, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
        drawCircle(line, 4.dp.toPx(), Offset(x(t1), y(points.last().second)))
    }
}

@Composable
fun CompassDial(azimuth: Float, modifier: Modifier = Modifier) {
    val ring = MaterialTheme.colorScheme.outlineVariant
    val north = Color(0xFFFF3B30)
    val south = MaterialTheme.colorScheme.onSurfaceVariant
    Box(modifier.size(72.dp)) {
        Canvas(Modifier.size(72.dp)) {
            drawCircle(ring, style = Stroke(2.dp.toPx()))
            for (i in 0 until 12) {
                val a = Math.toRadians(i * 30.0)
                val r1 = size.minDimension / 2 - 2.dp.toPx(); val r0 = r1 - (if (i % 3 == 0) 7.dp else 4.dp).toPx()
                val c = center
                drawLine(ring, Offset(c.x + (r0 * Math.sin(a)).toFloat(), c.y - (r0 * Math.cos(a)).toFloat()),
                    Offset(c.x + (r1 * Math.sin(a)).toFloat(), c.y - (r1 * Math.cos(a)).toFloat()), 1.5.dp.toPx())
            }
        }
        // The needle points to magnetic north: rotate opposite to the device heading.
        Canvas(Modifier.size(72.dp).rotate(if (azimuth.isNaN()) 0f else -azimuth)) {
            val c = center; val r = size.minDimension / 2 - 12.dp.toPx(); val w = 5.dp.toPx()
            drawPath(Path().apply { moveTo(c.x, c.y - r); lineTo(c.x - w, c.y); lineTo(c.x + w, c.y); close() }, north)
            drawPath(Path().apply { moveTo(c.x, c.y + r); lineTo(c.x - w, c.y); lineTo(c.x + w, c.y); close() }, south.copy(alpha = 0.6f))
        }
    }
}

@Composable
fun KeyValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun TwoUp(content: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        content(Modifier.weight(1f)); second(Modifier.weight(1f))
    }
}
