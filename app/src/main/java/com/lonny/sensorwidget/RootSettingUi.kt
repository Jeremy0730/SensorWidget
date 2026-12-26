package com.lonny.sensorwidget

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp

/** Settings card for opt-in Root Enhanced Mode on Way recordings. */
@Composable
fun RootSettingCard(tick: Int) {
    val ctx = LocalContext.current
    var on by remember(tick) { mutableStateOf(WayPrefs.rootEnhanced(ctx)) }
    var rooted by remember { mutableStateOf(RootHelper.rootedOrNull()) }
    LaunchedEffect(tick) {
        rooted = RootHelper.probe()
    }
    AppCard(Modifier.fillMaxWidth()) {
        SettingRow(Icons.Rounded.Security, stringResource(R.string.way_root_title), stringResource(R.string.way_root_desc)) {
            Switch(on, {
                on = it
                WayPrefs.setRootEnhanced(ctx, it)
            })
        }
        if (on && rooted == false) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.way_root_need_root),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
