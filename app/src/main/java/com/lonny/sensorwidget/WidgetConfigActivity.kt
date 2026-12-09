package com.lonny.sensorwidget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.isSystemInDarkTheme

class WidgetConfigActivity : LocalizedActivity() {
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        // If the user backs out while the launcher is adding the widget, the add is cancelled.
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }

        val initial = Prefs.widget(this, widgetId)
        setContent {
            AppTheme {
                ConfigScreen(initial, onBack = { finish() }) { cfg ->
                    Prefs.setWidget(this, widgetId, cfg)
                    WidgetProvider.update(this, AppWidgetManager.getInstance(this), widgetId)
                    MonitorService.start(this, reload = true)
                    setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
                    finish()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ConfigScreen(initial: WidgetConfig, onBack: () -> Unit, onSave: (WidgetConfig) -> Unit) {
    var cfg by remember { mutableStateOf(initial) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cfg_title)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                actions = { TextButton(onClick = { onSave(cfg) }) { Text(stringResource(R.string.save)) } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
            SectionTitle(stringResource(R.string.cfg_preview))
            WidgetPreview(cfg)

            Spacer(Modifier.height(12.dp))
            AppCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.secondaryContainer) {
                Row {
                    Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.cfg_size_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }

            SectionTitle(stringResource(R.string.cfg_hero))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Metric.entries.filter { it.heroCapable }.forEach { m ->
                    FilterChip(selected = cfg.hero == m, onClick = { cfg = cfg.copy(hero = m) },
                        label = { Text(stringResource(m.labelRes)) })
                }
            }

            SectionTitle(stringResource(R.string.cfg_metrics))
            Text(stringResource(R.string.cfg_metrics_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
            AppCard(Modifier.fillMaxWidth()) {
                val ordered = cfg.metrics + Metric.entries.filter { it !in cfg.metrics }
                ordered.forEachIndexed { idx, m ->
                    val checked = m in cfg.metrics
                    val pos = cfg.metrics.indexOf(m)
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            cfg = cfg.copy(metrics = if (checked) cfg.metrics - m else cfg.metrics + m)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(m.labelRes), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        if (checked) {
                            IconButton(onClick = { cfg = cfg.copy(metrics = cfg.metrics.swap(pos, pos - 1)) }, enabled = pos > 0) {
                                Icon(Icons.Rounded.KeyboardArrowUp, stringResource(R.string.move_up))
                            }
                            IconButton(onClick = { cfg = cfg.copy(metrics = cfg.metrics.swap(pos, pos + 1)) },
                                enabled = pos < cfg.metrics.size - 1) {
                                Icon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.move_down))
                            }
                        }
                    }
                    if (idx == cfg.metrics.size - 1 && idx < ordered.size - 1) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                }
            }

            SectionTitle(stringResource(R.string.cfg_style))
            AppCard(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cfg_theme), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                val themes = listOf(R.string.theme_auto, R.string.theme_dark, R.string.theme_light)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    themes.forEachIndexed { i, label ->
                        SegmentedButton(selected = cfg.theme == i, onClick = { cfg = cfg.copy(theme = i) },
                            shape = SegmentedButtonDefaults.itemShape(i, themes.size)) { Text(stringResource(label)) }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.cfg_opacity, cfg.opacity), style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = cfg.opacity.toFloat(), onValueChange = { cfg = cfg.copy(opacity = (it / 5).toInt() * 5) },
                    valueRange = 0f..100f,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.cfg_header), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(cfg.showHeader, { cfg = cfg.copy(showHeader = it) })
                }
            }

            Spacer(Modifier.height(20.dp))
            Button(onClick = { onSave(cfg) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.save)) }
            Spacer(Modifier.height(32.dp))
        }
    }
}

private fun <T> List<T>.swap(a: Int, b: Int): List<T> {
    if (a !in indices || b !in indices) return this
    return toMutableList().also { val t = it[a]; it[a] = it[b]; it[b] = t }
}

/** Approximation of the home-screen widget at its default 4×2 size, over a wallpaper-like backdrop. */
@Composable
private fun WidgetPreview(cfg: WidgetConfig) {
    val ctx = LocalContext.current
    val f = Fmt(ctx)
    val battery = rememberBattery()
    val live = Store.live(ctx).copy(battery = battery)
    val dark = when (cfg.theme) { 1 -> true; 2 -> false; else -> isSystemInDarkTheme() }
    val bg = if (dark) Color(0xFF14161A) else Color(0xFFF7F8FA)
    val fg = if (dark) Color.White else Color(0xFF1B1B1F)
    val sub = fg.copy(alpha = 0.6f)

    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF3F51B5), Color(0xFF00BCD4), Color(0xFFFFC107))))
            .padding(16.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(bg.copy(alpha = cfg.opacity / 100f))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val hero = cfg.hero.render(ctx, f, live)
                Column {
                    Text(hero.value, color = hero.color?.let { Color(it) } ?: fg, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Text(hero.label, color = sub, fontSize = 11.sp)
                }
                if (cfg.showHeader) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                        Text("${live.battery.level}%", color = fg, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text(f.state(live.battery), color = if (live.battery.charging) Color(Fmt.CHARGE_BLUE) else sub,
                            fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
            cfg.metrics.take(8).chunked(4).forEach { chunk ->
                Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    chunk.forEach { m ->
                        val s = m.render(ctx, f, live)
                        Column(Modifier.weight(1f)) {
                            Text(s.label, color = sub, fontSize = 10.sp, maxLines = 1)
                            Text(s.value, color = s.color?.let { Color(it) } ?: fg, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                    repeat(4 - chunk.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
