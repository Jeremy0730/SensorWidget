package com.lonny.sensorwidget

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Http
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

class GestureActivity : LocalizedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppTheme {
                GestureScreen(onBack = { finish() })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        GestureTriggerService.syncWithPrefs(this)
    }

    override fun onStop() {
        super.onStop()
        if (GestureTriggerService.calibrationActive) {
            GestureTriggerService.setCalibration(this, active = false)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun GestureScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val live by GestureTriggerService.state.collectAsState()
    var settings by remember { mutableStateOf(GesturePrefs.load(ctx)) }
    var calibrating by remember { mutableStateOf(GestureTriggerService.calibrationActive) }
    var dryRun by remember { mutableStateOf(true) }
    var showWebhookDialog by remember { mutableStateOf(false) }
    var hasMicPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var recordings by remember { mutableStateOf(GestureActionExecutor.listRecordings(ctx)) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val samples = remember { mutableStateListOf<GestureWaveformSample>() }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMicPerm = granted
    }

    fun updateSettings(next: GestureSettings) {
        settings = next
        GesturePrefs.save(ctx, next)
        GestureTriggerService.syncWithPrefs(ctx)
    }

    LaunchedEffect(live.recording) {
        recordings = GestureActionExecutor.listRecordings(ctx)
        while (live.recording) {
            nowMs = System.currentTimeMillis()
            delay(500L)
        }
    }

    LaunchedEffect(calibrating) {
        if (!calibrating) return@LaunchedEffect
        GestureTriggerService.waveform.collect { s ->
            samples.add(s)
            if (samples.size > 140) {
                samples.removeAt(0)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (GestureTriggerService.calibrationActive) {
                GestureTriggerService.setCalibration(ctx, active = false)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tool_gesture), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            // 1. Master Control & Gates
            AppCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconBadge(Icons.Rounded.Bolt, Color(0xFFAF52DE))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.gesture_enable), fontWeight = FontWeight.SemiBold)
                        val statusLabel = when {
                            live.recording -> stringResource(R.string.gesture_status_recording)
                            live.mode == GestureServiceMode.CALIBRATING -> stringResource(R.string.gesture_status_calibrating)
                            live.mode == GestureServiceMode.POCKET_PAUSED -> stringResource(R.string.gesture_status_pocket)
                            live.mode == GestureServiceMode.SLEEPING_SCREEN_ON -> stringResource(R.string.gesture_status_screen_on)
                            live.mode == GestureServiceMode.BURST_HIGH_FREQ -> stringResource(R.string.gesture_status_burst)
                            live.mode == GestureServiceMode.WATCH_LOW_POWER -> stringResource(R.string.gesture_status_standby)
                            else -> stringResource(R.string.gesture_status_off)
                        }
                        Text(
                            statusLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (live.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.enabled,
                        onCheckedChange = { on -> updateSettings(settings.copy(enabled = on)) },
                    )
                }
                if (settings.enabled) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.gesture_lock_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(Modifier.height(12.dp))

                // Pocket Guard
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.gesture_pocket_guard), fontWeight = FontWeight.Medium)
                        Text(
                            stringResource(R.string.gesture_pocket_guard_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = settings.pocketGuard,
                        onCheckedChange = { on -> updateSettings(settings.copy(pocketGuard = on)) },
                    )
                }

                Spacer(Modifier.height(12.dp))

                // Screen-off only vs Always
                Text(
                    stringResource(R.string.gesture_active_when),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = settings.screenOffOnly,
                        onClick = { updateSettings(settings.copy(screenOffOnly = true)) },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text(stringResource(R.string.gesture_screen_off_only)) }
                    SegmentedButton(
                        selected = !settings.screenOffOnly,
                        onClick = { updateSettings(settings.copy(screenOffOnly = false)) },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text(stringResource(R.string.gesture_always_active)) }
                }

                Spacer(Modifier.height(12.dp))

                // Cooldown slider
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.gesture_cooldown), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "%.1f s".format(settings.cooldownMs / 1000f),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = settings.cooldownMs.toFloat(),
                    onValueChange = { v ->
                        val snapped = ((v / 200f).toInt() * 200L).coerceIn(1000L, 4000L)
                        updateSettings(settings.copy(cooldownMs = snapped))
                    },
                    valueRange = 1000f..4000f,
                )
            }

            // 2. Gesture -> Action Bindings
            SectionTitle(stringResource(R.string.gesture_bindings_title))
            AppCard {
                GestureBindingRow(
                    title = stringResource(R.string.gesture_chop_chop),
                    desc = stringResource(R.string.gesture_chop_chop_desc),
                    selected = settings.actionFor(GestureType.CHOP_CHOP),
                    onSelect = { act ->
                        updateSettings(settings.copy(bindings = settings.bindings + (GestureType.CHOP_CHOP to act)))
                    },
                )
                HorizontalDivider(
                    Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                GestureBindingRow(
                    title = stringResource(R.string.gesture_back_double),
                    desc = stringResource(R.string.gesture_back_double_desc),
                    selected = settings.actionFor(GestureType.BACK_DOUBLE_TAP),
                    onSelect = { act ->
                        updateSettings(settings.copy(bindings = settings.bindings + (GestureType.BACK_DOUBLE_TAP to act)))
                    },
                )
                HorizontalDivider(
                    Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                GestureBindingRow(
                    title = stringResource(R.string.gesture_back_triple),
                    desc = stringResource(R.string.gesture_back_triple_desc),
                    selected = settings.actionFor(GestureType.BACK_TRIPLE_TAP),
                    onSelect = { act ->
                        updateSettings(settings.copy(bindings = settings.bindings + (GestureType.BACK_TRIPLE_TAP to act)))
                    },
                )

                val usesMic = settings.bindings.values.any { it == GestureActionType.TOGGLE_RECORDING }
                if (usesMic && !hasMicPerm) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { micPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Mic, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.gesture_grant_mic))
                    }
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(Modifier.height(10.dp))

                // Webhook Config Row
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Http, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.gesture_webhook_title), fontWeight = FontWeight.Medium)
                        Text(
                            settings.webhook.url.ifBlank { stringResource(R.string.gesture_webhook_not_set) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = { showWebhookDialog = true }) {
                        Text(stringResource(R.string.gesture_webhook_config))
                    }
                }

                if (live.lastActionSummary.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${stringResource(R.string.gesture_last_result)}: ${live.lastActionSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (live.lastActionOk) Color(0xFF34C759) else Color(0xFFFF3B30),
                    )
                }
            }

            // 3. Live Waveform & Sensitivity Calibration
            SectionTitle(stringResource(R.string.gesture_calibration_title))
            AppCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.gesture_calibration_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val next = !calibrating
                            calibrating = next
                            if (next) samples.clear()
                            GestureTriggerService.setCalibration(ctx, active = next, dryRun = dryRun)
                        },
                        colors = if (calibrating) ButtonDefaults.buttonColors(containerColor = Color(0xFFFF3B30)) else ButtonDefaults.buttonColors(),
                    ) {
                        Icon(if (calibrating) Icons.Rounded.Stop else Icons.Rounded.Sensors, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(if (calibrating) R.string.gesture_cal_stop else R.string.gesture_cal_start))
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.gesture_cal_dry_run), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(
                        checked = dryRun,
                        onCheckedChange = {
                            dryRun = it
                            if (calibrating) GestureTriggerService.setCalibration(ctx, active = true, dryRun = it)
                        },
                    )
                }

                Spacer(Modifier.height(8.dp))

                // Live Hit Banner
                if (live.lastGesture != null && live.hitCount > 0) {
                    val gName = gestureLabel(live.lastGesture!!)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF34C759).copy(alpha = 0.14f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.CheckCircle, null, tint = Color(0xFF34C759), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.gesture_cal_hit, gName, live.hitCount),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF34C759),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }

                // Live Waveform Canvas
                WaveformChart(
                    samples = samples,
                    tapThreshold = GestureDetectorEngine.tapThresholdFor(settings.tapSensitivity),
                    chopThreshold = GestureDetectorEngine.chopAccelThresholdFor(settings.chopSensitivity),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp),
                )

                val latest = samples.lastOrNull()
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    LegendDot(Color(0xFF00B4D8), "Z-Tap: ${"%.1f".format(latest?.zImpulse ?: 0f)}")
                    LegendDot(Color(0xFFFF9500), "Chop: ${"%.1f".format(latest?.chopAccel ?: 0f)}")
                    LegendDot(
                        if (latest?.pocketGated == true) Color(0xFFFF3B30) else Color(0xFF34C759),
                        "Gyro: ${"%.1f".format(latest?.gyroMag ?: 0f)}",
                    )
                }

                Spacer(Modifier.height(14.dp))

                // Back-Tap Sensitivity Slider
                val tapT = GestureDetectorEngine.tapThresholdFor(settings.tapSensitivity)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.gesture_tap_sens), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${(settings.tapSensitivity * 100).toInt()}% (${"%.1f".format(tapT)} m/s²)",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF00B4D8),
                    )
                }
                Slider(
                    value = settings.tapSensitivity,
                    onValueChange = { updateSettings(settings.copy(tapSensitivity = it)) },
                    valueRange = 0.10f..1.00f,
                )

                // Chop-Chop Sensitivity Slider
                val chopT = GestureDetectorEngine.chopAccelThresholdFor(settings.chopSensitivity)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.gesture_chop_sens), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${(settings.chopSensitivity * 100).toInt()}% (${"%.1f".format(chopT)} m/s²)",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFFF9500),
                    )
                }
                Slider(
                    value = settings.chopSensitivity,
                    onValueChange = { updateSettings(settings.copy(chopSensitivity = it)) },
                    valueRange = 0.10f..1.00f,
                )
            }

            // 4. Silent Recordings
            if (live.recording || recordings.isNotEmpty()) {
                SectionTitle(stringResource(R.string.gesture_recordings_title))
                AppCard {
                    if (live.recording) {
                        val elapsedSec = ((nowMs - live.recordingStartedAtMs).coerceAtLeast(0L)) / 1000L
                        val mm = elapsedSec / 60L
                        val ss = elapsedSec % 60L
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFFFF3B30).copy(alpha = 0.12f))
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFFF3B30)))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${stringResource(R.string.gesture_status_recording)} %02d:%02d".format(mm, ss),
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFFF3B30),
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { GestureTriggerService.stopRecording(ctx) }) {
                                Text(stringResource(R.string.gesture_stop_rec), color = Color(0xFFFF3B30))
                            }
                        }
                        if (recordings.isNotEmpty()) Spacer(Modifier.height(8.dp))
                    }

                    recordings.take(8).forEachIndexed { idx, rec ->
                        if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(rec.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val kb = (rec.sizeBytes / 1024L).coerceAtLeast(1L)
                                val timeStr = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(rec.modifiedMs))
                                Text(
                                    "$timeStr · $kb KB",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { GestureActionExecutor.openRecording(ctx, rec.file) }) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            }
                            IconButton(onClick = {
                                rec.file.delete()
                                recordings = GestureActionExecutor.listRecordings(ctx)
                            }) {
                                Icon(Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(28.dp))
        }
    }

    if (showWebhookDialog) {
        WebhookConfigDialog(
            initial = settings.webhook,
            onDismiss = { showWebhookDialog = false },
            onTest = { cfg -> GestureTriggerService.testWebhook(ctx, cfg) },
            onSave = { cfg ->
                updateSettings(settings.copy(webhook = cfg))
                showWebhookDialog = false
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GestureBindingRow(
    title: String,
    desc: String,
    selected: GestureActionType,
    onSelect: (GestureActionType) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(title, fontWeight = FontWeight.SemiBold)
        Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ActionChip(GestureActionType.NONE, stringResource(R.string.gesture_act_none), selected, onSelect)
            ActionChip(GestureActionType.TOGGLE_TORCH, stringResource(R.string.gesture_act_torch), selected, onSelect)
            ActionChip(GestureActionType.TOGGLE_RECORDING, stringResource(R.string.gesture_act_record), selected, onSelect)
            ActionChip(GestureActionType.HTTP_WEBHOOK, stringResource(R.string.gesture_act_webhook), selected, onSelect)
        }
    }
}

@Composable
private fun ActionChip(
    type: GestureActionType,
    label: String,
    selected: GestureActionType,
    onSelect: (GestureActionType) -> Unit,
) {
    FilterChip(
        selected = selected == type,
        onClick = { onSelect(type) },
        label = { Text(label, fontSize = 12.sp) },
    )
}

@Composable
private fun LegendDot(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    }
}

@Composable
private fun WaveformChart(
    samples: List<GestureWaveformSample>,
    tapThreshold: Float,
    chopThreshold: Float,
    modifier: Modifier = Modifier,
) {
    val bg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    val grid = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    val tapColor = Color(0xFF00B4D8)
    val chopColor = Color(0xFFFF9500)
    val yMax = maxOf(25f, chopThreshold * 1.25f)

    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg),
    ) {
        Canvas(Modifier.fillMaxSize().padding(8.dp)) {
            val w = size.width
            val h = size.height
            fun yFor(v: Float) = h - (v.coerceIn(0f, yMax) / yMax) * h

            for (g in listOf(5f, 10f, 15f, 20f)) {
                val y = yFor(g)
                drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            }

            val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
            val tapY = yFor(tapThreshold)
            drawLine(tapColor.copy(alpha = 0.7f), Offset(0f, tapY), Offset(w, tapY), strokeWidth = 2f, pathEffect = dash)
            val chopY = yFor(chopThreshold)
            drawLine(chopColor.copy(alpha = 0.7f), Offset(0f, chopY), Offset(w, chopY), strokeWidth = 2f, pathEffect = dash)

            if (samples.size >= 2) {
                val step = w / 139f
                val startX = w - (samples.size - 1) * step
                val tapPath = Path()
                val chopPath = Path()
                samples.forEachIndexed { i, s ->
                    val x = startX + i * step
                    val yt = yFor(s.zImpulse)
                    val yc = yFor(s.chopAccel)
                    if (i == 0) {
                        tapPath.moveTo(x, yt)
                        chopPath.moveTo(x, yc)
                    } else {
                        tapPath.lineTo(x, yt)
                        chopPath.lineTo(x, yc)
                    }
                }
                drawPath(chopPath, chopColor, style = Stroke(width = 2.5f, cap = StrokeCap.Round))
                drawPath(tapPath, tapColor, style = Stroke(width = 3f, cap = StrokeCap.Round))
            }
        }
    }
}

@Composable
private fun WebhookConfigDialog(
    initial: WebhookConfig,
    onDismiss: () -> Unit,
    onTest: (WebhookConfig) -> Unit,
    onSave: (WebhookConfig) -> Unit,
) {
    var url by remember { mutableStateOf(initial.url) }
    var method by remember { mutableStateOf(if (initial.method.equals("GET", ignoreCase = true)) "GET" else "POST") }
    var headers by remember { mutableStateOf(initial.headers) }
    var body by remember { mutableStateOf(initial.body) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.gesture_webhook_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("URL (http:// / https://)") },
                    placeholder = { Text("http://192.168.1.10:8080/hook") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = method == "GET",
                        onClick = { method = "GET" },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("GET") }
                    SegmentedButton(
                        selected = method == "POST",
                        onClick = { method = "POST" },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("POST") }
                }
                OutlinedTextField(
                    value = headers,
                    onValueChange = { headers = it },
                    label = { Text(stringResource(R.string.gesture_webhook_headers)) },
                    placeholder = { Text("Authorization: Bearer token") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (method == "POST") {
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text(stringResource(R.string.gesture_webhook_body)) },
                        placeholder = { Text("{\"action\": \"toggle\"}") },
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedButton(
                    onClick = { onTest(WebhookConfig(url.trim(), method, headers, body)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.gesture_webhook_test))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(WebhookConfig(url.trim(), method, headers, body)) }) {
                Text(stringResource(R.string.gesture_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
private fun gestureLabel(type: GestureType): String = when (type) {
    GestureType.CHOP_CHOP -> stringResource(R.string.gesture_chop_chop)
    GestureType.BACK_DOUBLE_TAP -> stringResource(R.string.gesture_back_double)
    GestureType.BACK_TRIPLE_TAP -> stringResource(R.string.gesture_back_triple)
}
