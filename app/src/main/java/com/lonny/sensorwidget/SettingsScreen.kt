package com.lonny.sensorwidget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun SettingRow(icon: ImageVector, title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconBadge(icon, MaterialTheme.colorScheme.primary, 34)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(padding: PaddingValues, resumeTick: Int, activity: Activity) {
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    fun applied() {
        WidgetProvider.updateAll(ctx)
        MonitorService.start(ctx, reload = true)
        refresh++
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
        // ---------- appearance ----------
        SectionTitle(stringResource(R.string.set_appearance))
        AppCard(Modifier.fillMaxWidth()) {
            SettingRow(Icons.Rounded.Language, stringResource(R.string.set_language))
            val langs = listOf("system" to R.string.lang_system, "en" to R.string.lang_en, "zh-CN" to R.string.lang_zh)
            val cur = remember(resumeTick, refresh) { LocaleHelper.current(ctx) }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                langs.forEachIndexed { i, (tag, label) ->
                    SegmentedButton(
                        selected = cur == tag,
                        onClick = {
                            LocaleHelper.set(ctx, tag)
                            applied()
                            // Android 13+ recreates the activity itself when the app locale changes.
                            if (Build.VERSION.SDK_INT < 33) activity.recreate()
                        },
                        shape = SegmentedButtonDefaults.itemShape(i, langs.size),
                    ) { Text(stringResource(label)) }
                }
            }
            Spacer(Modifier.height(14.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            SettingRow(Icons.Rounded.Thermostat, stringResource(R.string.set_unit))
            val fahrenheit = remember(refresh) { Prefs.fahrenheit(ctx) }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(false to "°C", true to "°F").forEachIndexed { i, (v, label) ->
                    SegmentedButton(
                        selected = fahrenheit == v,
                        onClick = { Prefs.setFahrenheit(ctx, v); applied() },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
        }

        // ---------- refresh ----------
        SectionTitle(stringResource(R.string.set_refresh))
        AppCard(Modifier.fillMaxWidth()) {
            SettingRow(Icons.Rounded.Timer, stringResource(R.string.set_interval), stringResource(R.string.interval_hint))
            val interval = remember(refresh) { Prefs.intervalSec(ctx) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Prefs.INTERVALS.forEach { s ->
                    FilterChip(
                        selected = interval == s,
                        onClick = { Prefs.setIntervalSec(ctx, s); applied() },
                        label = { Text(stringResource(R.string.seconds, s)) },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            val pause = remember(refresh) { Prefs.pauseScreenOff(ctx) }
            SettingRow(Icons.Rounded.BatterySaver, stringResource(R.string.set_pause), stringResource(R.string.set_pause_hint)) {
                Switch(pause, { Prefs.setPauseScreenOff(ctx, it); applied() })
            }
        }

        // ---------- widgets ----------
        SectionTitle(stringResource(R.string.set_widgets))
        AppCard(Modifier.fillMaxWidth()) {
            val mgr = AppWidgetManager.getInstance(ctx)
            if (mgr.isRequestPinAppWidgetSupported) {
                Button(
                    onClick = { mgr.requestPinAppWidget(ComponentName(ctx, WidgetProvider::class.java), null, null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.add_widget))
                }
                Spacer(Modifier.height(8.dp))
            }
            val ids = remember(resumeTick, refresh) { WidgetProvider.ids(ctx).toList() }
            if (ids.isEmpty()) {
                Text(stringResource(R.string.no_widgets), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ids.forEach { id ->
                val cfg = Prefs.widget(ctx, id)
                SettingRow(
                    Icons.Rounded.Widgets, stringResource(R.string.widget_n, id),
                    stringResource(R.string.widget_summary, stringResource(cfg.hero.labelRes), cfg.metrics.size),
                ) {
                    TextButton(onClick = {
                        ctx.startActivity(Intent(ctx, WidgetConfigActivity::class.java)
                            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                    }) { Text(stringResource(R.string.customize)) }
                }
            }
        }

        // ---------- parking / Root Enhanced Mode ----------
        SectionTitle(stringResource(R.string.tool_way))
        ParkSettingCard(resumeTick)
        Spacer(Modifier.height(12.dp))
        RootSettingCard(resumeTick)

        // ---------- background ----------
        SectionTitle(stringResource(R.string.set_background))
        AppCard(Modifier.fillMaxWidth()) {
            val ignoring = remember(resumeTick) {
                ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
            }
            val good = Color(0xFF34C759); val warn = Color(0xFFFF9500)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (ignoring) Icons.Rounded.CheckCircle else Icons.Rounded.Warning, null, tint = if (ignoring) good else warn)
                Spacer(Modifier.width(10.dp))
                Text(stringResource(if (ignoring) R.string.bg_ok else R.string.bg_bad), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium)
                if (!ignoring) {
                    TextButton(onClick = {
                        @Suppress("BatteryLife")
                        ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                    }) { Text(stringResource(R.string.bg_fix)) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.bg_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (OemBackground.isColorOsFamily()) {
                val scope = rememberCoroutineScope()
                var showManual by remember { mutableStateOf(false) }
                var opening by remember { mutableStateOf(false) }
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.bg_coloros_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        if (opening) return@OutlinedButton
                        opening = true
                        scope.launch {
                            val res = OemBackground.openAutostart(ctx)
                            showManual = !res.ok || res.showManualHint
                            opening = false
                        }
                    },
                    enabled = !opening,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.bg_open_autostart)) }
                if (showManual) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.bg_coloros_open_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(OemBackground.manualAutostartPathRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(OemBackground.manualAutostartPathRes()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = {
                ctx.startActivity(OemBackground.appDetailsIntent(ctx))
            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.app_details)) }
        }

        SectionTitle(stringResource(R.string.about))
        UpdateSection()
        Spacer(Modifier.height(32.dp))
    }
}

