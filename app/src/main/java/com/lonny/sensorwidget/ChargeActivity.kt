package com.lonny.sensorwidget

import android.os.BatteryManager
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeviceThermostat
import androidx.compose.material.icons.rounded.Power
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    var manualBypass by remember { mutableStateOf(ChargePrefs.manualBypass(ctx)) }
    var usbBypass by remember { mutableStateOf(ChargePrefs.usbDebugBypass(ctx)) }
    var thermal by remember { mutableFloatStateOf(ChargePrefs.thermalC(ctx)) }
    var night by remember { mutableStateOf(ChargePrefs.nightCap(ctx)) }
    var nightPct by remember { mutableIntStateOf(ChargePrefs.nightPercent(ctx)) }
    var preAlarm by remember { mutableIntStateOf(ChargePrefs.preAlarmMin(ctx)) }
    var rooted by remember { mutableStateOf(RootHelper.rootedOrNull()) }
    LaunchedEffect(Unit) { rooted = RootHelper.probe() }

    fun apply(reloadOnly: Boolean = false) {
        ChargePrefs.setEnabled(ctx, enabled)
        ChargePrefs.setManualBypass(ctx, manualBypass)
        ChargePrefs.setUsbDebugBypass(ctx, usbBypass)
        ChargePrefs.setThermalC(ctx, thermal)
        ChargePrefs.setNightCap(ctx, night)
        ChargePrefs.setNightPercent(ctx, nightPct)
        ChargePrefs.setPreAlarmMin(ctx, preAlarm)
        when {
            enabled && (!s.running || !reloadOnly) -> ChargeService.send(ctx, ChargeService.ACTION_START)
            !enabled && s.running -> ChargeService.send(ctx, ChargeService.ACTION_STOP)
            else -> ChargeService.send(ctx, ChargeService.ACTION_RELOAD)
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.charge_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        HeroStatusCard(s, enabled)

        Spacer(Modifier.height(12.dp))
        SectionTitle(stringResource(R.string.charge_section_bypass))
        AppCard(Modifier.fillMaxWidth()) {
            SettingRow(
                Icons.Rounded.Bolt,
                stringResource(R.string.charge_enable),
                stringResource(R.string.charge_enable_hint),
            ) {
                Switch(enabled, {
                    enabled = it
                    apply()
                })
            }
            if (enabled && rooted == false) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.charge_need_root),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (enabled && rooted == true) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.charge_boot_persist_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            SettingRow(
                Icons.Rounded.Power,
                stringResource(R.string.charge_manual_bypass),
                stringResource(R.string.charge_manual_bypass_hint),
            ) {
                Switch(manualBypass, {
                    manualBypass = it
                    apply(reloadOnly = true)
                }, enabled = enabled)
            }
            Spacer(Modifier.height(4.dp))
            val usbLabel = stringResource(
                if (s.pluggedUsb) R.string.charge_usb_adb_detected else R.string.charge_usb_adb_absent,
            )
            val adbLabel = stringResource(
                if (s.adbEnabled) R.string.charge_usb_adb_detected else R.string.charge_usb_adb_absent,
            )
            SettingRow(
                Icons.Rounded.BugReport,
                stringResource(R.string.charge_usb_bypass),
                stringResource(R.string.charge_usb_bypass_hint) + "\n" +
                    stringResource(R.string.charge_usb_adb_live, usbLabel, adbLabel),
            ) {
                Switch(usbBypass, {
                    usbBypass = it
                    apply(reloadOnly = true)
                }, enabled = enabled)
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle(stringResource(R.string.charge_section_protect))
        AppCard(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconBadge(Icons.Rounded.DeviceThermostat, MaterialTheme.colorScheme.primary, 34)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(stringResource(R.string.charge_thermal), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.charge_thermal_hint, thermal),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusPill(
                    stringResource(R.string.charge_thermal_live, thermal),
                    MaterialTheme.colorScheme.tertiaryContainer,
                    MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
            Slider(
                value = thermal,
                onValueChange = { thermal = (it * 2).toInt() / 2f },
                valueRange = 35f..45f,
                steps = 19,
                onValueChangeFinished = { apply(reloadOnly = true) },
                enabled = enabled,
            )
            SettingRow(
                Icons.Rounded.DarkMode,
                stringResource(R.string.charge_night),
                stringResource(R.string.charge_night_hint, nightPct),
            ) {
                Switch(night, { night = it; apply(reloadOnly = true) }, enabled = enabled)
            }
            if (night) {
                Text(
                    stringResource(R.string.charge_night_pct, nightPct),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = nightPct.toFloat(),
                    onValueChange = { nightPct = it.toInt() },
                    valueRange = 60f..95f,
                    steps = 6,
                    onValueChangeFinished = { apply(reloadOnly = true) },
                    enabled = enabled,
                )
            }
            SettingRow(
                Icons.Rounded.Schedule,
                stringResource(R.string.charge_prealarm),
                stringResource(R.string.charge_prealarm_hint, preAlarm),
            ) {}
            Slider(
                value = preAlarm.toFloat(),
                onValueChange = { preAlarm = it.toInt() },
                valueRange = 10f..60f,
                steps = 9,
                onValueChangeFinished = { apply(reloadOnly = true) },
                enabled = enabled,
            )
        }

        if (s.log.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            SectionTitle(stringResource(R.string.charge_log))
            AppCard(Modifier.fillMaxWidth()) {
                s.log.take(12).forEach { e ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(
                            DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(e.t)),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(72.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            e.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun HeroStatusCard(s: ChargeState, enabled: Boolean) {
    val (badgeText, badgeBg, badgeFg) = statusBadge(s, enabled)
    AppCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StatusPill(badgeText, badgeBg, badgeFg)
            Spacer(Modifier.weight(1f))
            Text(
                policyLabel(s),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            MetricCell(
                stringResource(R.string.charge_temp),
                if (s.tempC.isNaN()) "—" else "%.1f".format(s.tempC),
                "°C",
                Modifier.weight(1f),
            )
            MetricCell(
                stringResource(R.string.charge_level),
                if (s.level < 0) "—" else "${s.level}",
                "%",
                Modifier.weight(1f),
            )
            MetricCell(
                stringResource(R.string.charge_current),
                s.currentMa?.let { "%+d".format(it) } ?: "—",
                "mA",
                Modifier.weight(1f),
            )
            MetricCell(
                stringResource(R.string.charge_plug),
                plugLabel(s.plugSource, s.plugged),
                "",
                Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                when (s.rooted) {
                    true -> stringResource(R.string.charge_root_ok)
                    false -> stringResource(R.string.charge_root_no)
                    null -> "…"
                },
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = when (s.rooted) {
                    true -> Color(0xFF2E7D32)
                    false -> MaterialTheme.colorScheme.error
                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text("  ·  ", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                s.nodePath ?: stringResource(R.string.charge_node_none),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (s.readOnly && enabled) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.charge_readonly),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String, unit: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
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
private fun StatusPill(text: String, bg: Color, fg: Color) {
    Box(
        Modifier
            .heightIn(min = 28.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun statusBadge(s: ChargeState, enabled: Boolean): Triple<String, Color, Color> {
    val scheme = MaterialTheme.colorScheme
    if (!enabled || !s.running) {
        return Triple(stringResource(R.string.charge_badge_idle), scheme.surfaceVariant, scheme.onSurfaceVariant)
    }
    if (s.readOnly) {
        return Triple(stringResource(R.string.charge_badge_readonly), scheme.secondaryContainer, scheme.onSecondaryContainer)
    }
    return when {
        s.reason == ChargeReason.USB_DEBUG_BYPASS ->
            Triple(stringResource(R.string.charge_badge_usb_debug), Color(0xFF1B5E20).copy(alpha = 0.18f), Color(0xFF1B5E20))
        s.reason == ChargeReason.MANUAL_BYPASS ->
            Triple(stringResource(R.string.charge_badge_bypass), Color(0xFF1565C0).copy(alpha = 0.18f), Color(0xFF1565C0))
        s.reason == ChargeReason.THERMAL ->
            Triple(stringResource(R.string.charge_badge_thermal), Color(0xFFE65100).copy(alpha = 0.18f), Color(0xFFE65100))
        s.reason == ChargeReason.NIGHT_CAP ->
            Triple(stringResource(R.string.charge_badge_night), Color(0xFF4527A0).copy(alpha = 0.16f), Color(0xFF4527A0))
        s.mode == ChargeMode.SUSPEND ->
            Triple(stringResource(R.string.charge_badge_bypass), Color(0xFF1565C0).copy(alpha = 0.18f), Color(0xFF1565C0))
        else ->
            Triple(stringResource(R.string.charge_badge_normal), Color(0xFF2E7D32).copy(alpha = 0.16f), Color(0xFF2E7D32))
    }
}

@Composable
private fun SettingRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBadge(icon, MaterialTheme.colorScheme.primary, 34)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing()
    }
}

@Composable
private fun plugLabel(source: Int, plugged: Boolean): String {
    if (!plugged || source == 0) return "—"
    return when {
        source == BatteryManager.BATTERY_PLUGGED_USB ||
            (source and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> stringResource(R.string.plug_usb)
        source == BatteryManager.BATTERY_PLUGGED_AC ||
            (source and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> stringResource(R.string.plug_ac)
        source == BatteryManager.BATTERY_PLUGGED_WIRELESS ||
            (source and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> stringResource(R.string.plug_wireless)
        else -> stringResource(R.string.plug_other)
    }
}

@Composable
private fun policyLabel(s: ChargeState): String = when (s.reason) {
    ChargeReason.THERMAL -> stringResource(R.string.charge_reason_thermal)
    ChargeReason.NIGHT_CAP -> stringResource(R.string.charge_reason_night)
    ChargeReason.PRE_ALARM -> stringResource(R.string.charge_reason_prealarm)
    ChargeReason.LOW_BATTERY_FLOOR -> stringResource(R.string.charge_reason_floor)
    ChargeReason.UNPLUGGED -> stringResource(R.string.charge_reason_unplug)
    ChargeReason.MANUAL_BYPASS -> stringResource(R.string.charge_reason_manual)
    ChargeReason.USB_DEBUG_BYPASS -> stringResource(R.string.charge_reason_usb_debug)
    ChargeReason.NONE -> if (s.mode == ChargeMode.ALLOW) stringResource(R.string.charge_allowing) else stringResource(R.string.charge_suspended)
}
