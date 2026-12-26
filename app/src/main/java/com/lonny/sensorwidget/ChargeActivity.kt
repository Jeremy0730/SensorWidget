package com.lonny.sensorwidget

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeviceThermostat
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

class ChargeActivity : LocalizedActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.tool_charge)) },
                        navigationIcon = {
                            IconButton(onClick = { finish() }) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, null)
                            }
                        },
                    )
                }) { padding ->
                    ChargeScreen(Modifier.padding(padding))
                }
            }
        }
    }
}

@Composable
private fun ChargeScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val s by ChargeService.state.collectAsState()
    var enabled by remember { mutableStateOf(ChargePrefs.enabled(ctx)) }
    var thermal by remember { mutableFloatStateOf(ChargePrefs.thermalC(ctx)) }
    var night by remember { mutableStateOf(ChargePrefs.nightCap(ctx)) }
    var nightPct by remember { mutableIntStateOf(ChargePrefs.nightPercent(ctx)) }
    var preAlarm by remember { mutableIntStateOf(ChargePrefs.preAlarmMin(ctx)) }
    var rooted by remember { mutableStateOf(RootHelper.rootedOrNull()) }
    LaunchedEffect(Unit) { rooted = RootHelper.probe() }

    fun apply() {
        ChargePrefs.setEnabled(ctx, enabled)
        ChargePrefs.setThermalC(ctx, thermal)
        ChargePrefs.setNightCap(ctx, night)
        ChargePrefs.setNightPercent(ctx, nightPct)
        ChargePrefs.setPreAlarmMin(ctx, preAlarm)
        if (enabled) ChargeService.send(ctx, ChargeService.ACTION_START)
        else if (s.running) ChargeService.send(ctx, ChargeService.ACTION_STOP)
        else ChargeService.send(ctx, ChargeService.ACTION_RELOAD)
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.charge_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(12.dp))

        AppCard(Modifier.fillMaxWidth()) {
            SettingRow(Icons.Rounded.Bolt, stringResource(R.string.charge_enable), stringResource(R.string.charge_enable_hint)) {
                Switch(enabled, {
                    enabled = it
                    apply()
                })
            }
            if (enabled && rooted == false) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.charge_need_root), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }

        Spacer(Modifier.height(12.dp))
        AppCard(Modifier.fillMaxWidth()) {
            SettingRow(Icons.Rounded.DeviceThermostat, stringResource(R.string.charge_thermal), stringResource(R.string.charge_thermal_hint, thermal)) {}
            Slider(value = thermal, onValueChange = { thermal = (it * 2).toInt() / 2f }, valueRange = 35f..45f, steps = 19,
                onValueChangeFinished = { apply() })
            SettingRow(Icons.Rounded.DarkMode, stringResource(R.string.charge_night), stringResource(R.string.charge_night_hint, nightPct)) {
                Switch(night, { night = it; apply() })
            }
            if (night) {
                Text(stringResource(R.string.charge_night_pct, nightPct), style = MaterialTheme.typography.labelMedium)
                Slider(value = nightPct.toFloat(), onValueChange = { nightPct = it.toInt() }, valueRange = 60f..95f, steps = 6,
                    onValueChangeFinished = { apply() })
            }
            SettingRow(Icons.Rounded.Schedule, stringResource(R.string.charge_prealarm), stringResource(R.string.charge_prealarm_hint, preAlarm)) {}
            Slider(value = preAlarm.toFloat(), onValueChange = { preAlarm = it.toInt() }, valueRange = 10f..60f, steps = 9,
                onValueChangeFinished = { apply() })
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle(stringResource(R.string.charge_status))
        AppCard(Modifier.fillMaxWidth()) {
            StatusLine(stringResource(R.string.charge_temp), if (s.tempC.isNaN()) "—" else "%.1f °C".format(s.tempC))
            StatusLine(stringResource(R.string.charge_level), if (s.level < 0) "—" else "${s.level}%")
            StatusLine(stringResource(R.string.charge_current), s.currentMa?.let { "%+d mA".format(it) } ?: "—")
            StatusLine(stringResource(R.string.charge_plugged), yesNo(s.plugged))
            StatusLine(stringResource(R.string.charge_still), yesNo(s.still))
            StatusLine(stringResource(R.string.charge_flat), yesNo(s.flat))
            StatusLine(stringResource(R.string.charge_lux), if (s.lux.isNaN()) "—" else "%.1f".format(s.lux))
            StatusLine(stringResource(R.string.charge_policy), policyLabel(s))
            StatusLine(stringResource(R.string.charge_node), s.nodePath ?: stringResource(R.string.charge_node_none))
            if (s.readOnly && enabled) {
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.charge_readonly), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (s.log.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            SectionTitle(stringResource(R.string.charge_log))
            AppCard(Modifier.fillMaxWidth()) {
                s.log.take(12).forEach { e ->
                    Text(
                        DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(e.t)) + " · " + e.text,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun StatusLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun yesNo(v: Boolean) = stringResource(if (v) R.string.way_debug_yes else R.string.way_debug_no)

@Composable
private fun policyLabel(s: ChargeState): String = when (s.reason) {
    ChargeReason.THERMAL -> stringResource(R.string.charge_reason_thermal)
    ChargeReason.NIGHT_CAP -> stringResource(R.string.charge_reason_night)
    ChargeReason.PRE_ALARM -> stringResource(R.string.charge_reason_prealarm)
    ChargeReason.LOW_BATTERY_FLOOR -> stringResource(R.string.charge_reason_floor)
    ChargeReason.UNPLUGGED -> stringResource(R.string.charge_reason_unplug)
    ChargeReason.NONE -> if (s.mode == ChargeMode.ALLOW) stringResource(R.string.charge_allowing) else stringResource(R.string.charge_suspended)
}
