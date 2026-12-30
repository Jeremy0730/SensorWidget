package com.lonny.sensorwidget

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Construction
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight

class MainActivity : LocalizedActivity() {
    /** Bumped on resume / permission results so screens re-read system state. */
    private val resumeTick = mutableIntStateOf(0)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val need = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        MonitorService.start(this)
        Updater.autoCheck(this)

        setContent {
            AppTheme {
                var tab by rememberSaveable { mutableIntStateOf(0) }
                val tabs = listOf(
                    Triple(R.string.tab_dashboard, Icons.Rounded.Dashboard, 0),
                    Triple(R.string.tab_sensors, Icons.Rounded.Sensors, 1),
                    Triple(R.string.tab_tools, Icons.Rounded.Construction, 2),
                    Triple(R.string.tab_settings, Icons.Rounded.Settings, 3),
                )
                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Column {
                                Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold)
                                Text("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}",
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        })
                    },
                    bottomBar = {
                        NavigationBar {
                            tabs.forEach { (label, icon, i) ->
                                NavigationBarItem(
                                    selected = tab == i, onClick = { tab = i },
                                    icon = { Icon(icon, null) }, label = { Text(stringResource(label)) },
                                )
                            }
                        }
                    },
                ) { padding ->
                    val tick = resumeTick.intValue
                    when (tab) {
                        0 -> DashboardScreen(padding, tick, { requestSteps() }, { requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), 3) })
                        1 -> SensorsScreen(padding)
                        2 -> ToolsScreen(padding)
                        else -> SettingsScreen(padding, tick, this@MainActivity)
                    }
                    UpdateDialog()
                }
            }
        }
    }

    private fun requestSteps() {
        if (Build.VERSION.SDK_INT >= 29) requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), 2)
    }

    override fun onResume() {
        super.onResume()
        Updater.onResume(this)
        resumeTick.intValue++
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (permissions.contains(Manifest.permission.READ_PHONE_STATE)) {
            SignalReader.clearSubscriptionCache()
        }
        MonitorService.start(this, reload = true)
        GestureTriggerService.syncWithPrefs(this)
        resumeTick.intValue++
    }
}
