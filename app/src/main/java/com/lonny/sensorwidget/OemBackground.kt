package com.lonny.sensorwidget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.net.Uri

/**
 * Opens OEM “auto-start / associated start / battery unrestricted” screens when possible.
 * ColorOS (OPPO / OnePlus / realme) aggressively blocks BOOT_COMPLETED and kills FGS
 * unless the user allows 自启动 + 关联启动 + 耗电不限制.
 *
 * Package visibility: the ColorOS packages must be listed in the manifest `<queries>` block
 * or [PackageManager.resolveActivity] returns null on Android 11+.
 */
object OemBackground {
    data class Target(val titleRes: Int, val intent: Intent)

    /** OEM auto-start / battery components. Not including app-details (SettingsScreen has that). */
    val OEM_COMPONENTS: List<Pair<String, String>> = listOf(
        "com.oplus.safecenter" to "com.oplus.safecenter.startupapp.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.oplus.battery" to "com.oplus.powermanager.fuelgauger.PowerUsageModelActivity",
        "com.coloros.oppoguardelf" to "com.coloros.powermanager.fuelgauger.PowerUsageModelActivity",
    )

    fun isColorOsFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        val d = Build.DISPLAY.lowercase()
        return m in listOf("oppo", "oneplus", "realme") ||
            b in listOf("oppo", "oneplus", "realme") ||
            m.contains("oplus") || b.contains("oplus") ||
            d.contains("coloros") || d.contains("oxygenos")
    }

    fun appDetailsIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    fun isAppDetailsTarget(target: Target): Boolean =
        target.intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS

    fun autostartTargets(ctx: Context): List<Target> {
        return OEM_COMPONENTS.map { (pkg, cls) ->
            Target(
                R.string.bg_open_autostart,
                Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.filter { canHandle(ctx, it.intent) }
            .distinctBy { it.intent.component?.flattenToString() }
    }

    private fun canHandle(ctx: Context, intent: Intent): Boolean {
        val pm = ctx.packageManager
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0)) != null
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, 0) != null
        }
    }

    fun open(ctx: Context, target: Target): Boolean = try {
        ctx.startActivity(target.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        // Last resort: app details (never shown as a duplicate button in the ColorOS list).
        try {
            ctx.startActivity(appDetailsIntent(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }
}
