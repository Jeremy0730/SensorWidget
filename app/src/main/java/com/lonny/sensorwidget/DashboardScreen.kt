package com.lonny.sensorwidget

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.log10

@Composable
fun DashboardScreen(padding: PaddingValues, resumeTick: Int, requestSteps: () -> Unit, requestPhone: () -> Unit) {
    val ctx = LocalContext.current
    val f = remember(resumeTick) { Fmt(ctx) }
    val b = rememberBattery()
    val env = rememberEnvironment(resumeTick)
    val history = remember(b.time) { Store.historySnapshot() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        HeroCard(b, f)
        Spacer(Modifier.height(12.dp))
        PowerCard(b, f)

        Spacer(Modifier.height(12.dp))
        TwoUp({ m ->
            StatTile(
                Icons.Rounded.LocalFireDepartment, stringResource(R.string.m_thermal), f.thermal(b.thermalStatus), m,
                accent = if (b.thermalStatus >= 0) Color(Fmt.thermalColor(b.thermalStatus)) else MaterialTheme.colorScheme.outline,
            )
        }, { m ->
            StatTile(
                Icons.Rounded.Speed, stringResource(R.string.m_headroom),
                if (b.headroom.isNaN()) stringResource(R.string.na) else "%.2f".format(b.headroom), m,
                accent = MaterialTheme.colorScheme.tertiary,
                progress = if (b.headroom.isNaN()) null else b.headroom,
                footer = stringResource(R.string.headroom_hint),
            )
        })
        if (b.cycleCount >= 0) {
            Spacer(Modifier.height(12.dp))
            StatTile(
                Icons.Rounded.Autorenew, stringResource(R.string.m_cycles), stringResource(R.string.cycles_value, b.cycleCount),
                Modifier.fillMaxWidth(), accent = MaterialTheme.colorScheme.secondary,
            )
        }

        SectionTitle(stringResource(R.string.chart_title))
        AppCard(Modifier.fillMaxWidth()) {
            if (history.size >= 2) {
                val temps = history.map { it.second }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    KeyValue(stringResource(R.string.chart_min), f.temp(temps.min()))
                    KeyValue(stringResource(R.string.chart_avg), f.temp(temps.average().toFloat()))
                    KeyValue(stringResource(R.string.chart_max), f.temp(temps.max()))
                }
                Spacer(Modifier.height(12.dp))
            }
            TempChart(history, { f.temp(it) }, stringResource(R.string.chart_collecting))
        }

        SectionTitle(stringResource(R.string.env_title))
        TwoUp({ m ->
            StatTile(
                Icons.Rounded.WbSunny, stringResource(R.string.m_lux),
                if (env.lux.isNaN()) "--" else "%.0f lx".format(env.lux), m,
                accent = Color(0xFFFFB300),
                progress = if (env.lux.isNaN()) null else (log10(env.lux + 1) / 5f),
            )
        }, { m ->
            AppCard(m) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CompassDial(env.azimuth)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.m_heading), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(f.heading(env.azimuth), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        })
        Spacer(Modifier.height(12.dp))
        if (stepsPermitted(ctx)) {
            StatTile(
                Icons.AutoMirrored.Rounded.DirectionsWalk, stringResource(R.string.m_steps),
                if (env.steps.isNaN()) "--" else "%.0f".format(env.steps), Modifier.fillMaxWidth(),
                accent = MaterialTheme.colorScheme.secondary, footer = stringResource(R.string.steps_today),
            )
        } else {
            AppCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.AutoMirrored.Rounded.DirectionsWalk, MaterialTheme.colorScheme.secondary)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.steps_permission), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    FilledTonalButton(onClick = requestSteps) { Text(stringResource(R.string.grant)) }
                }
            }
        }
        SectionTitle(stringResource(R.string.signal_title))
        SignalSection(resumeTick, requestPhone)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun HeroCard(b: BatterySnap, f: Fmt) {
    val levelColor = when {
        b.charging -> Color(Fmt.CHARGE_BLUE)
        b.level <= 15 -> Color(0xFFFF3B30)
        b.level <= 30 -> Color(0xFFFF9500)
        else -> Color(0xFF34C759)
    }
    AppCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.surfaceContainer) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TempGauge(b.tempC, f.temp(b.tempC), stringResource(R.string.battery_temp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("${b.level}%", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Bar(b.level / 100f, levelColor)
                Spacer(Modifier.height(10.dp))
                Text(f.state(b), style = MaterialTheme.typography.bodyMedium, color = if (b.charging) levelColor else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.health, f.health(b.health)), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun PowerCard(b: BatterySnap, f: Fmt) {
    val accent = if (b.charging) Color(Fmt.CHARGE_BLUE) else MaterialTheme.colorScheme.tertiary
    AppCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBadge(if (b.charging) Icons.Rounded.Bolt else Icons.Rounded.BatteryStd, accent, 44)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (b.charging) R.string.charging_title else R.string.discharging_title),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(f.power(b), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold, color = accent)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            KeyValue(stringResource(R.string.m_current), f.current(b))
            KeyValue(stringResource(R.string.m_voltage), f.voltage(b))
        }
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.battery_side), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (b.charging && b.maxChargeW > 0) {
            Text(stringResource(R.string.charger_max, b.maxChargeV, b.maxChargeA), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
