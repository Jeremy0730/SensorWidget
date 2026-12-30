package com.lonny.sensorwidget

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

enum class SensorCategory(val labelRes: Int, val icon: ImageVector, val color: Color) {
    MOTION(R.string.cat_motion, Icons.Rounded.Vibration, Color(0xFF5E97F6)),
    ORIENTATION(R.string.cat_orientation, Icons.Rounded.Explore, Color(0xFFEF5350)),
    LIGHT(R.string.cat_light, Icons.Rounded.LightMode, Color(0xFFFFB300)),
    ENVIRONMENT(R.string.cat_environment, Icons.Rounded.Thermostat, Color(0xFF26A69A)),
    ACTIVITY(R.string.cat_activity, Icons.AutoMirrored.Rounded.DirectionsRun, Color(0xFF66BB6A)),
    GESTURE(R.string.cat_gesture, Icons.Rounded.TouchApp, Color(0xFFAB47BC)),
    OTHER(R.string.cat_other, Icons.Rounded.Sensors, Color(0xFF90A4AE)),
}

object SensorCatalog {
    fun category(s: Sensor): SensorCategory {
        when (s.type) {
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION,
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> return SensorCategory.MOTION
            Sensor.TYPE_MAGNETIC_FIELD, @Suppress("DEPRECATION") Sensor.TYPE_ORIENTATION, Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR, Sensor.TYPE_POSE_6DOF -> return SensorCategory.ORIENTATION
            Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY -> return SensorCategory.LIGHT
            Sensor.TYPE_PRESSURE, Sensor.TYPE_RELATIVE_HUMIDITY, Sensor.TYPE_AMBIENT_TEMPERATURE,
            @Suppress("DEPRECATION") Sensor.TYPE_TEMPERATURE -> return SensorCategory.ENVIRONMENT
            Sensor.TYPE_STEP_COUNTER, Sensor.TYPE_STEP_DETECTOR, Sensor.TYPE_SIGNIFICANT_MOTION,
            Sensor.TYPE_STATIONARY_DETECT, Sensor.TYPE_MOTION_DETECT, Sensor.TYPE_HEART_RATE, Sensor.TYPE_HEART_BEAT -> return SensorCategory.ACTIVITY
        }
        // Vendor sensors: classify by name.
        val n = (s.name + " " + s.stringType).lowercase()
        fun has(vararg k: String) = k.any { it in n }
        return when {
            has("prox", "lux", "als", "cct", "flicker", "spectral", "rgb", "light") -> SensorCategory.LIGHT
            has("pickup", "pocket", "shak", "chop", "free_fall", "freefall", "lay", "rotation_detect", "gesture", "flip", "tilt", "wake") -> SensorCategory.GESTURE
            has("step", "pedo", "act", "sleep", "elevator", "flight", "car", "hill", "stationary", "motion", "significant") -> SensorCategory.ACTIVITY
            has("acc", "gyro", "gravity") -> SensorCategory.MOTION
            has("mag", "orient", "rot", "compass") -> SensorCategory.ORIENTATION
            has("press", "baro", "humid", "temp") -> SensorCategory.ENVIRONMENT
            else -> SensorCategory.OTHER
        }
    }

    fun descRes(s: Sensor): Int = when (s.type) {
        Sensor.TYPE_ACCELEROMETER -> R.string.desc_accel
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> R.string.desc_accel_uncal
        Sensor.TYPE_GYROSCOPE -> R.string.desc_gyro
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> R.string.desc_gyro_uncal
        Sensor.TYPE_MAGNETIC_FIELD -> R.string.desc_mag
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> R.string.desc_mag_uncal
        @Suppress("DEPRECATION") Sensor.TYPE_ORIENTATION -> R.string.desc_orientation
        Sensor.TYPE_GRAVITY -> R.string.desc_gravity
        Sensor.TYPE_LINEAR_ACCELERATION -> R.string.desc_linear
        Sensor.TYPE_ROTATION_VECTOR -> R.string.desc_rotvec
        Sensor.TYPE_GAME_ROTATION_VECTOR -> R.string.desc_game_rotvec
        Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> R.string.desc_geo_rotvec
        Sensor.TYPE_LIGHT -> R.string.desc_light
        Sensor.TYPE_PROXIMITY -> R.string.desc_proximity
        Sensor.TYPE_PRESSURE -> R.string.desc_pressure
        Sensor.TYPE_RELATIVE_HUMIDITY -> R.string.desc_humidity
        Sensor.TYPE_AMBIENT_TEMPERATURE -> R.string.desc_ambient_temp
        Sensor.TYPE_STEP_COUNTER -> R.string.desc_step_counter
        Sensor.TYPE_STEP_DETECTOR -> R.string.desc_step_detector
        Sensor.TYPE_SIGNIFICANT_MOTION -> R.string.desc_significant
        Sensor.TYPE_HEART_RATE -> R.string.desc_heart_rate
        else -> R.string.desc_vendor
    }

    fun format(ctx: Context, s: Sensor, v: FloatArray): String {
        fun g(i: Int) = v.getOrElse(i) { 0f }
        fun xyz(unit: String) = "X %7.2f  Y %7.2f  Z %7.2f  %s".format(g(0), g(1), g(2), unit)
        return when (s.type) {
            Sensor.TYPE_LIGHT -> "%.1f lx".format(g(0))
            Sensor.TYPE_PRESSURE -> "%.1f hPa".format(g(0))
            Sensor.TYPE_PROXIMITY -> "%.1f cm".format(g(0)) + if (g(0) < s.maximumRange) "  · " + ctx.getString(R.string.proximity_near) else ""
            Sensor.TYPE_AMBIENT_TEMPERATURE -> "%.1f °C".format(g(0))
            Sensor.TYPE_RELATIVE_HUMIDITY -> "%.1f %%".format(g(0))
            Sensor.TYPE_HEART_RATE -> "%.0f bpm".format(g(0))
            Sensor.TYPE_STEP_COUNTER -> ctx.getString(R.string.since_boot_steps, g(0))
            Sensor.TYPE_STEP_DETECTOR -> ctx.getString(R.string.step_detected)
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION,
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> xyz("m/s²")
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> xyz("rad/s")
            Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> xyz("µT")
            @Suppress("DEPRECATION") Sensor.TYPE_ORIENTATION -> "%.0f°   %.0f°   %.0f°".format(g(0), g(1), g(2))
            else -> v.take(6).joinToString("  ") { "%.3f".format(it) }
        }
    }
}

@Composable
fun SensorsScreen(padding: PaddingValues) {
    val ctx = LocalContext.current
    val sm = remember { ctx.getSystemService(SensorManager::class.java) }
    val sensors = remember { sm.getSensorList(Sensor.TYPE_ALL) }
    val grouped = remember { sensors.groupBy { SensorCatalog.category(it) }.toSortedMap(compareBy { it.ordinal }) }
    val latest = remember { HashMap<Sensor, FloatArray>() }
    var tick by remember { mutableIntStateOf(0) }
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var collapsed by remember { mutableStateOf(prefs.getStringSet("collapsed", emptySet())!!.toSet()) }
    fun toggle(cat: SensorCategory) {
        collapsed = if (cat.name in collapsed) collapsed - cat.name else collapsed + cat.name
        prefs.edit().putStringSet("collapsed", collapsed).apply()
    }

    DisposableEffect(Unit) {
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { synchronized(latest) { latest[e.sensor] = e.values.clone() } }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        val steps = stepsPermitted(ctx)
        sensors.filter { it.reportingMode != Sensor.REPORTING_MODE_ONE_SHOT }
            // Step sensors need ACTIVITY_RECOGNITION and heart-rate sensors need BODY_SENSORS (not requested);
            // registering them without permission fails (or throws on some builds), so skip them.
            .filter { steps || (it.type != Sensor.TYPE_STEP_COUNTER && it.type != Sensor.TYPE_STEP_DETECTOR) }
            .filter { it.type != Sensor.TYPE_HEART_RATE && it.type != Sensor.TYPE_HEART_BEAT }
            .forEach { runCatching { sm.registerListener(l, it, SensorManager.SENSOR_DELAY_NORMAL) } }
        onDispose { sm.unregisterListener(l) }
    }
    LaunchedEffect(Unit) { while (true) { delay(300); tick++ } }

    LazyColumn(contentPadding = padding, modifier = Modifier.padding(horizontal = 16.dp)) {
        item {
            Text(stringResource(R.string.sensors_count, sensors.size), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
        }
        grouped.forEach { (cat, list) ->
            val open = cat.name !in collapsed
            item(key = "h_${cat.name}") {
                val rot by animateFloatAsState(if (open) 0f else -90f, label = "chevron")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.animateItem().fillMaxWidth().padding(top = 12.dp, bottom = 4.dp)
                        .clip(RoundedCornerShape(16.dp)).clickable { toggle(cat) }.padding(vertical = 8.dp, horizontal = 4.dp),
                ) {
                    IconBadge(cat.icon, cat.color, 28)
                    Spacer(Modifier.width(10.dp))
                    Text("${stringResource(cat.labelRes)} · ${list.size}", style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                    Icon(Icons.Rounded.ExpandMore, null, Modifier.rotate(rot), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (open) items(list, key = { "${it.type}_${it.name}_${it.vendor}_${it.hashCode()}" }) { s ->
                @Suppress("UNUSED_EXPRESSION") tick
                val v = synchronized(latest) { latest[s] }
                Column(Modifier.animateItem()) {
                    SensorCard(s, cat, v)
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SensorCard(s: Sensor, cat: SensorCategory, v: FloatArray?) {
    val ctx = LocalContext.current
    AppCard(Modifier.fillMaxWidth()) {
        Text(s.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text("${s.stringType.substringAfterLast('.')} · ${s.vendor}", style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        val value = when {
            v != null -> SensorCatalog.format(ctx, s, v)
            s.reportingMode == Sensor.REPORTING_MODE_ONE_SHOT -> stringResource(R.string.one_shot)
            else -> stringResource(R.string.waiting)
        }
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace,
            color = if (v != null) cat.color else MaterialTheme.colorScheme.outline)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(SensorCatalog.descRes(s)), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
