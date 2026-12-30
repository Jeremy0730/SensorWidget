package com.lonny.sensorwidget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Opens OEM “auto-start / associated start / battery unrestricted” screens when possible.
 * ColorOS (OPPO / OnePlus / realme) aggressively blocks BOOT_COMPLETED and kills FGS
 * unless the user allows 自启动 + 关联启动 + 耗电不限制.
 */
object OemBackground {
    data class Target(val titleRes: Int, val intent: Intent)

    fun isColorOsFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        val d = Build.DISPLAY.lowercase()
        return m in listOf("oppo", "oneplus", "realme") ||
            b in listOf("oppo", "oneplus", "realme") ||
            m.contains("oplus") || b.contains("oplus") ||
            d.contains("coloros") || d.contains("oxygenos")
    }

    fun autostartTargets(ctx: Context): List<Target> {
        val candidates = buildList {
            // ColorOS / OxygenOS / realme UI variants across versions
            add(cmp("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"))
            add(cmp("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"))
            add(cmp("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"))
            add(cmp("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"))
            add(cmp("com.oplus.battery", "com.oplus.powermanager.fuelgauger.PowerUsageModelActivity"))
            add(cmp("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgauger.PowerUsageModelActivity"))
            // Fallbacks: app details + ignore-battery request
            add(
                Target(
                    R.string.bg_open_app_details,
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                ),
            )
        }
        return candidates.filter { canHandle(ctx, it.intent) }
            .distinctBy { it.intent.component?.className ?: it.intent.action }
    }

    private fun cmp(pkg: String, cls: String) = Target(
        R.string.bg_open_autostart,
        Intent().setComponent(ComponentName(pkg, cls)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    private fun canHandle(ctx: Context, intent: Intent): Boolean {
        return ctx.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
    }

    fun open(ctx: Context, target: Target): Boolean = try {
        ctx.startActivity(target.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }
}
