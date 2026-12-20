package com.lonny.sensorwidget

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

class TrackDetailActivity : LocalizedActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val db = Db.get(this)
        val s = db.session(intent.getLongExtra("id", -1)) ?: run { finish(); return }
        val pts = db.points(s.id)

        setContent {
            AppTheme {
                var confirmDelete by remember { mutableStateOf(false) }
                var fullscreen by remember { mutableStateOf(false) }
                if (fullscreen) FullscreenTrackMap(pts, follow = false, onDismiss = { fullscreen = false })
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(s.type.labelRes)) },
                        navigationIcon = { IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, null) } },
                        actions = {
                            IconButton(onClick = {
                                val uri = Gpx.export(this@TrackDetailActivity, s, pts)
                                val send = Intent(Intent.ACTION_SEND).setType("application/gpx+xml")
                                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                send.clipData = android.content.ClipData.newRawUri("GPX", uri)
                                startActivity(Intent.createChooser(send, "GPX").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            }) { Icon(Icons.Rounded.Share, stringResource(R.string.export_gpx)) }
                            IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Rounded.Delete, stringResource(R.string.delete)) }
                        },
                    )
                }) { padding ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(horizontal = 16.dp)) {
                        Text(DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.SHORT).format(Date(s.start)),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 12.dp))
                        if (pts.isNotEmpty()) {
                            TrackMap(pts, follow = false, modifier = Modifier.fillMaxWidth().height(360.dp).clip(RoundedCornerShape(24.dp)),
                                onFullscreen = { fullscreen = true })
                            Spacer(Modifier.height(12.dp))
                        }
                        AppCard(Modifier.fillMaxWidth(), container = MaterialTheme.colorScheme.surfaceContainer) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceEvenly) {
                                BigStat(SportFormat.km(s.distanceM), stringResource(R.string.unit_km))
                                BigStat(SportFormat.duration(s.movingMs), stringResource(R.string.moving_time))
                                BigStat(SportFormat.speedOrPace(s.type, s.avgSpeedMs),
                                    stringResource(if (s.type.showPace) R.string.avg_pace else R.string.avg_speed))
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        TwoUp({ m -> MiniStat(stringResource(R.string.max_speed), SportFormat.kmh(s.maxSpeedMs.toDouble()) + " km/h", m) },
                            { m -> MiniStat(stringResource(R.string.ascent), "%.0f m".format(s.ascentM), m) })
                        Spacer(Modifier.height(12.dp))
                        TwoUp({ m -> MiniStat(stringResource(R.string.calories), "%.0f kcal".format(s.kcal), m) },
                            { m -> MiniStat(stringResource(R.string.steps_total), if (s.steps > 0) s.steps.toString() else "--", m) })

                        // splits from points (moving time per km)
                        val splits = remember { computeSplits(pts) }
                        if (splits.isNotEmpty()) {
                            SectionTitle(stringResource(R.string.splits))
                            AppCard(Modifier.fillMaxWidth()) {
                                val fastest = splits.min()
                                splits.forEachIndexed { i, ms ->
                                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text("${i + 1}", Modifier.width(28.dp), style = MaterialTheme.typography.labelLarge)
                                        val frac = (fastest.toFloat() / ms).coerceIn(0.1f, 1f)
                                        Bar(frac, if (ms == fastest) Color(0xFF34C759) else MaterialTheme.colorScheme.primary,
                                            Modifier.weight(1f))
                                        Spacer(Modifier.width(12.dp))
                                        Text(if (s.type.showPace) SportFormat.pace(1000.0 / (ms / 1000.0)) else
                                            SportFormat.kmh(1000.0 / (ms / 1000.0)) + " km/h",
                                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }

                        if (pts.size > 2) {
                            val t0 = pts.first().t
                            SectionTitle(stringResource(R.string.speed_chart))
                            AppCard(Modifier.fillMaxWidth()) {
                                val sm = smooth(pts.map { it.speed * 3.6 })
                                SeriesChart(pts.map { (it.t - t0) / 1000.0 }, sm, MaterialTheme.colorScheme.primary, { "%.0f".format(it) })
                            }
                            SectionTitle(stringResource(R.string.elevation_chart))
                            AppCard(Modifier.fillMaxWidth()) {
                                SeriesChart(pts.map { (it.t - t0) / 1000.0 }, smooth(pts.map { it.alt }), Color(0xFF26A69A), { "%.0f m".format(it) })
                            }
                        }
                        Spacer(Modifier.height(32.dp))
                    }
                }
                if (confirmDelete) {
                    AlertDialog(
                        onDismissRequest = { confirmDelete = false },
                        title = { Text(stringResource(R.string.delete_confirm)) },
                        confirmButton = { TextButton(onClick = { db.deleteSession(s.id); finish() }) { Text(stringResource(R.string.delete)) } },
                        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
                    )
                }
            }
        }
    }

    private fun smooth(v: List<Double>, w: Int = 5): List<Double> =
        v.indices.map { i -> v.subList((i - w).coerceAtLeast(0), (i + w + 1).coerceAtMost(v.size)).average() }

    /** Elapsed time per full kilometre, counting only time between consecutive points in the same segment. */
    private fun computeSplits(pts: List<TrackPoint>): List<Long> {
        val out = ArrayList<Long>(); var dist = 0.0; var t = 0L; var next = 1000.0
        for (i in 1 until pts.size) {
            val a = pts[i - 1]; val b = pts[i]
            if (a.segment != b.segment) continue
            val d = Geo.distance(a.lat, a.lon, b.lat, b.lon); val dt = b.t - a.t
            if (dt <= 0 || dt > 30_000) continue
            if (b.speed < 0.3f && d < 2) continue // stationary
            dist += d; t += dt
            if (dist >= next) { out += t; t = 0; next += 1000.0 }
        }
        return out
    }
}
