package com.lonny.sensorwidget

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.LocalParking
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** The switch for recording by itself after parking, with whatever it still needs. [tick] changes on resume. */
@Composable
fun ParkSettingCard(tick: Int) {
    val ctx = LocalContext.current
    var on by remember(tick) { mutableStateOf(ParkPrefs.enabled(ctx)) }
    var carOnly by remember(tick) { mutableStateOf(ParkPrefs.carOnly(ctx)) }
    var asked by remember { mutableIntStateOf(0) }
    fun changed() { MonitorService.start(ctx, reload = true); asked++ }

    fun details() = ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
    // Once refused for good, Android answers at once without asking: the app's settings page is the only way left.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.any { (p, ok) -> !ok && p != Manifest.permission.POST_NOTIFICATIONS }) details()
        changed()
    }
    val basic = remember(tick, asked) { Locator.hasPermission(ctx) && stepsPermitted(ctx) }
    val background = remember(tick, asked) { Locator.hasBackground(ctx) }
    val battery = remember(tick, asked) { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }

    fun askBasic() = ask.launch(buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray())

    AppCard(Modifier.fillMaxWidth()) {
        SettingRow(Icons.Rounded.LocalParking, stringResource(R.string.park_title), stringResource(R.string.park_desc)) {
            Switch(on, { on = it; ParkPrefs.setEnabled(ctx, it); changed(); if (it && !basic) askBasic() })
        }
        if (on) {
            SettingRow(Icons.Rounded.DirectionsCar, stringResource(R.string.park_car_only), stringResource(R.string.park_car_only_desc)) {
                Switch(carOnly, { carOnly = it; ParkPrefs.setCarOnly(ctx, it); changed() })
            }
            // One thing at a time: Android refuses to ask for background location together with the others.
            when {
                !basic -> Missing(R.string.park_need_basic) { askBasic() }
                !background -> Missing(R.string.park_need_background) { ask.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) }
                !battery -> Missing(R.string.park_need_battery) { ignoreBattery(ctx) }
            }
        }
    }
}

@Composable
private fun Missing(text: Int, fix: () -> Unit) {
    Spacer(Modifier.height(8.dp))
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    Spacer(Modifier.height(6.dp))
    Button(fix, Modifier.fillMaxWidth()) { Text(stringResource(R.string.park_fix)) }
}

@Suppress("BatteryLife")
private fun ignoreBattery(ctx: Context) = ctx.startActivity(
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
